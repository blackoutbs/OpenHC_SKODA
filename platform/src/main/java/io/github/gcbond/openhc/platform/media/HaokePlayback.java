package io.github.gcbond.openhc.platform.media;

import android.app.Activity;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import java.lang.ref.WeakReference;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;

/** AC822X shares its video overlay with the stock camera. Never start or control the camera. */
public final class HaokePlayback {
    private HaokePlayback() {}
    private static final boolean ENABLED = HaokeBluetooth.supported();
    private static WeakReference<Activity> foreground = new WeakReference<Activity>(null);
    private static WeakReference<View> current = new WeakReference<View>(null);
    private static final int SETTLE_MS = 450;
    public static boolean legacyDisplay() { return ENABLED; }

    // AC822X mixes 2048 frames at 44.1 kHz per period. Its 92.9 ms minimum
    // leaves little scheduling margin for the 48 kHz stereo music track.
    public static int musicBuffer(AudioUsage usage, int rate, int frameBytes, int requested) {
        return MusicPolicy.capacity(ENABLED, usage, rate, frameBytes, requested);
    }

    static final class MusicPolicy {
        static int capacity(boolean enabled, AudioUsage usage, int rate, int frameBytes, int requested) {
            if (!enabled || usage != AudioUsage.MEDIA || rate != 48000 || frameBytes != 4) return requested;
            return Math.max(requested, 216 * 48 * 4);
        }
    }

    // 只保留当前音频会话的通话标志。来电、语音轨可分别结束，普通媒体暂停不算通话。
    private static WeakReference<Object> callOwner = new WeakReference<Object>(null);
    private static int callBits;
    private static long endedAt = -1;
    public static synchronized void noteCall(Object owner, boolean on, boolean track) {
        if (!ENABLED || owner == null) return;
        if (owner != callOwner.get()) {
            if (!on) return;
            callOwner = new WeakReference<Object>(owner);
            callBits = 0;
            endedAt = -1;
        }
        int mask = track ? 2 : 1;
        int before = callBits;
        callBits = on ? callBits | mask : callBits & ~mask;
        if (before != 0 && callBits == 0) endedAt = SystemClock.elapsedRealtime();
    }

    /** Only let the stock radio's seek notifications control a focused projection. */
    public static synchronized boolean allowWheel(Activity activity) {
        View view = current.get();
        return ENABLED && foreground.get() == activity && !activity.isFinishing() &&
                activity.hasWindowFocus() && view != null && view.getContext() == activity &&
                view.getWindowToken() != null && view.isShown() && (callOwner.get() == null || callBits == 0);
    }

    public static synchronized boolean takeRecentCall(Object owner) {
        if (owner == null || owner != callOwner.get()) return false;
        callOwner.clear();
        return callBits != 0 || (endedAt >= 0 && SystemClock.elapsedRealtime() - endedAt <= 10000L);
    }

    // UI thread. Hide the SurfaceView itself on Jelly Bean, even before windowStop.
    private static void hide(View child) {
        if (child == null) return;
        child.removeCallbacks(restore);
        if (child.getVisibility() != View.INVISIBLE) {
            child.setVisibility(View.INVISIBLE);
            Log.i("OpenHC-Display","video hidden, yielding surface");
        }
    }
    private static final Runnable restore = new Runnable() {
        public void run() {
            View v = current.get();
            Activity a = foreground.get();
            if (v == null || a == null || v.getContext() != a || a.isFinishing()
                    || !a.hasWindowFocus() || v.getWindowToken() == null || v.getWindowVisibility() != View.VISIBLE) return;
            if (v.getVisibility() != View.VISIBLE) {
                v.setVisibility(View.VISIBLE);
                Log.i("OpenHC-Display","video resumed in focused window");
            }
        }
    };
    private static void schedule(View child) {
        if (child == null || child.getVisibility() == View.VISIBLE) return;
        child.removeCallbacks(restore);
        child.postDelayed(restore, SETTLE_MS);
    }
    public static void resumed(Activity activity) {
        if (!ENABLED) return;
        foreground = new WeakReference<Activity>(activity);
        schedule(current.get());
    }
    public static void paused(Activity activity) {
        if (!ENABLED || foreground.get() != activity) return;
        foreground.clear();
        hide(current.get());
    }
    public static void projectionFocus(ViewGroup projection, boolean focused) {
        if (!ENABLED || projection.getChildAt(0) != current.get()) return;
        if (focused) schedule(current.get()); else hide(current.get());
    }
    public static void prepareFrame(ViewGroup parent, View view) {
        if (!ENABLED || !(parent instanceof FrameLayout) || parent.getChildAt(0) != view) {
            parent.removeView(view);
            return;
        }
        // Only remove old status labels. Reparenting the video destroys its Surface.
        while (parent.getChildCount() > 1) parent.removeViewAt(parent.getChildCount()-1);
    }
    public static FrameLayout mount(FrameLayout frame, View view, ViewGroup.LayoutParams params) {
        if (ENABLED && view instanceof ViewGroup) {
            View child = ((ViewGroup)view).getChildAt(0);
            if (child instanceof SurfaceView) {
                if (child != current.get()) {
                    hide(current.get());
                    current = new WeakReference<View>(child);
                }
                Activity a = foreground.get();
                if (a == null || a != view.getContext() || !a.hasWindowFocus()) hide(child);
                else schedule(child);
            }
            if (view.getParent() instanceof FrameLayout) return (FrameLayout)view.getParent();
        }
        frame.addView(view,params);
        return frame;
    }

    // Called under the decoder lock. Mark frames received while hidden as history
    // immediately before rewind, so they decode in order but only the newest is shown.
    public static void finishHistory(FrameCache cache) {
        if (!cache.getHistoryComplete()) return;
        long now = SystemClock.elapsedRealtime();
        while (cache.getPendingEntries() > 0) cache.markFed(now);
    }

    private static final ThreadLocal<Long> lastStats = new ThreadLocal<Long>();
    public static boolean statsDue() {
        if (!ENABLED) return true;
        long now = SystemClock.elapsedRealtime();
        Long prev = lastStats.get();
        if (prev != null && now - prev < 1000L) return false;
        lastStats.set(now);
        return true;
    }
}
