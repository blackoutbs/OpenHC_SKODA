package io.github.gcbond.openhc.platform.media;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Region;
import android.media.MediaCodec;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.compat.DiagLog;

/** AC822X shares its video overlay with the stock camera. Never start or control the camera. */
public final class HaokePlayback {
    private HaokePlayback() {}
    private static final boolean ENABLED = HaokeBluetooth.supported();
    private static WeakReference<Activity> foreground = new WeakReference<Activity>(null);
    private static WeakReference<View> current = new WeakReference<View>(null);
    private static final int SETTLE_MS = 450;
    public static boolean legacyDisplay() { return ENABLED; }

    // Android 4.2.2: use the same per-window policy as the stock map. UI thread only.
    private static final WeakHashMap<Window, Boolean> fullscreenWindows = new WeakHashMap<Window, Boolean>();
    public static boolean hideProjectionBar(Window window, boolean fullScreen) {
        if (!ENABLED) return false;
        if (!fullScreen) return showProjectionBar(window);
        int flag = WindowManager.LayoutParams.FLAG_FULLSCREEN;
        if ((window.getAttributes().flags & flag) == 0) {
            fullscreenWindows.put(window, Boolean.TRUE);
            window.addFlags(flag);
        }
        return true;
    }

    public static boolean showProjectionBar(Window window) {
        if (!ENABLED) return false;
        if (fullscreenWindows.remove(window) != null)
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        return true;
    }

    public static AudioTuning forUsage(AudioUsage usage, AudioTuning tuning) {
        return MusicPolicy.tune(ENABLED, usage, tuning);
    }

    // AC822X mixes 2048 frames at 44.1 kHz per period. Its 92.9 ms minimum
    // leaves little scheduling margin for the 48 kHz stereo music track.
    public static int musicBuffer(AudioUsage usage, int rate, int frameBytes, int requested) {
        return MusicPolicy.capacity(ENABLED, usage, rate, frameBytes, requested);
    }

    static final class MusicPolicy {
        // A prompt can arrive in a single burst. Do not trim its first syllables
        // in the startup window. Keep the normal start threshold and bounded queue.
        static AudioTuning tune(boolean enabled, AudioUsage usage, AudioTuning t) {
            if (!enabled || usage != AudioUsage.NAVIGATION) return t;
            return new AudioTuning(t.getStartMillis(), Math.max(320, t.getTargetMillis()),
                    Math.max(800, t.getMaxMillis()), t.getTrimHoldMillis(), t.getTrimSpacingMillis(),
                    t.getTrimStepMillis(), 0, Math.max(160, t.getTrackMillis()), t.getExtraDelayMillis(),
                    t.getCushionMillis(), t.getLowLatency(), t.getMediaStream(), t.getNavigationStream());
        }

        static int capacity(boolean enabled, AudioUsage usage, int rate, int frameBytes, int requested) {
            if (!enabled || usage != AudioUsage.MEDIA || rate != 48000 || frameBytes != 4) return requested;
            return Math.max(requested, 216 * 48 * 4);
        }
    }

    // The listener is the stream object used by AudioOutput. Never retain the player.
    private static final WeakHashMap<Object, MusicProgress> music = new WeakHashMap<Object, MusicProgress>();
    private static long nextMusicRepair;

    static final class MusicProgress {
        private long sampled = -1, lastPacket = -1, since;
        private long moved = -1;
        private int head;
        private boolean running, observedMovement, reportedIdle;

        boolean sample(int position, boolean audible, long now) {
            if (sampled >= 0 && position != head) moved = now;
            if (!audible || !running || now - sampled > 1000) {
                observedMovement = false;
                since = now;
            } else if (position != head) {
                observedMovement = true;
                since = now;
            }
            head = position;
            running = audible;
            sampled = now;
            if (!reportedIdle && lastPacket >= 0 && now - lastPacket >= 5000) {
                reportedIdle = true;
                return true;
            }
            return false;
        }

        String snapshot(long now) {
            return " sampleAgeMs=" + (now - sampled) +
                    " packetAgeMs=" + (lastPacket < 0 ? -1 : now - lastPacket) +
                    " headAgeMs=" + (moved < 0 ? -1 : now - moved) + " playingUnmuted=" + running;
        }

        boolean packet(long now) {
            // Silence, pauses and starting again must never count as continuous input.
            if (lastPacket < 0 || now - lastPacket > 500) since = now;
            lastPacket = now;
            reportedIdle = false;
            return running && observedMovement && now - sampled <= 750 && now - since >= 4000;
        }
    }

    // Main thread only. A results broadcast marks delivery, not the start of a radio scan.
    private static WifiTrace trace;
    private static final class WifiTrace extends BroadcastReceiver {
        private long lastScan = -1;
        private String lastState;

        void start(Activity activity) {
            IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            try {
                activity.getApplicationContext().registerReceiver(this, filter);
                trace = this;
            } catch (RuntimeException e) {
                DiagLog.INSTANCE.i("OpenHC-Wifi", "无法监听 Wi-Fi 状态 " + e.getClass().getSimpleName());
                return;
            }
            record(activity, false);
        }

        static void stop(Activity activity) {
            if (trace == null) return;
            try { activity.getApplicationContext().unregisterReceiver(trace); }
            catch (IllegalArgumentException ignored) {}
            trace = null;
        }

        @Override public void onReceive(Context context, Intent intent) {
            if (trace == this) record(context, WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(intent.getAction()));
        }

        private void record(Context context, boolean results) {
            long now = SystemClock.elapsedRealtime();
            String state = "未知";
            try {
                WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (manager != null) {
                    if (!manager.isWifiEnabled()) state = "关闭";
                    else {
                        android.net.wifi.WifiInfo info = manager.getConnectionInfo();
                        state = info == null ? "开启" : String.valueOf(info.getSupplicantState());
                    }
                }
            } catch (RuntimeException ignored) {}
            if (!results && state.equals(lastState)) return;
            lastState = state;
            String event = results ? "扫描结果广播 intervalMs=" + (lastScan < 0 ? -1 : now - lastScan) : "状态";
            if (results) lastScan = now;
            String audio;
            synchronized (music) {
                MusicProgress latest = null;
                for (MusicProgress p : music.values())
                    if (latest == null || p.sampled > latest.sampled) latest = p;
                audio = latest == null ? " 无媒体采样" : latest.snapshot(SystemClock.elapsedRealtime());
            }
            DiagLog.INSTANCE.i("OpenHC-Wifi", event + " Wi-Fi=" + state + " elapsedMs=" + now + audio);
        }
    }

    /** Invoked on the playback thread at the existing 250 ms latency sample. */
    public static void musicHead(Object stream, AudioUsage usage, int position, boolean playing, float volume) {
        if (!ENABLED || usage != AudioUsage.MEDIA) return;
        boolean audible = playing && volume > 0f && !CallVolumeGate.INSTANCE.active();
        boolean idle;
        synchronized (music) {
            MusicProgress p = music.get(stream);
            if (p == null) {
                p = new MusicProgress();
                music.put(stream, p);
            }
            idle = p.sample(position, audible, SystemClock.elapsedRealtime());
        }
        if (idle) DiagLog.INSTANCE.i("OpenHC-Stability", "媒体已连续 5 秒没有新包，可能已暂停，保留音轨");
    }

    public static boolean stalledMusic(Object owner, Object stream, long now) {
        if (!ENABLED) return false;
        synchronized (music) {
            MusicProgress p = music.get(stream);
            if (p == null) return false;
            boolean stalled = p.packet(now);
            if (p.running && p.observedMovement && now - p.moved <= 1000L) {
                VideoWatch w = videoWatch;
                if (w == null || w.owner.get() != owner) videoWatch = w = new VideoWatch(owner);
                w.audioAt = now;
            }
            if (!stalled || now < nextMusicRepair || CallVolumeGate.INSTANCE.active()) return false;
            nextMusicRepair = now + 60000;
            music.remove(stream);
            return true;
        }
    }

    // 只保留当前音频会话的通话标志。来电、语音轨可分别结束，普通媒体暂停不算通话。
    private static WeakReference<Object> callOwner = new WeakReference<Object>(null);
    private static int callBits;
    private static long endedAt = -1;
    private static volatile PostCall postCall;

    /** A hang-up is not a reason to restart a healthy stream. Only watch the next 25 seconds. */
    static final class PostCall {
        final WeakReference<Object> owner;
        final long ended;
        long initial = -1, observedAt, nextCheck;
        boolean cancelled;
        volatile long focusedAt = -1;
        PostCall(Object owner, long ended) {
            this.owner = new WeakReference<Object>(owner);
            this.ended = ended;
        }
        boolean due(long frames, long now) {
            if (initial < 0) {
                observedAt = now;
                initial = frames;
            }
            if (frames == 0 || frames != initial || now - ended > 25000L) cancelled = true;
            return !cancelled && now - observedAt >= 5000L;
        }
        boolean ready(long now) {
            return !cancelled && focusedAt >= 0 && now >= focusedAt && now - focusedAt <= 500L;
        }
    }

    private static volatile VideoWatch videoWatch;
    private static volatile long submittedAt = -1;
    private static volatile int windowEpoch;

    // API 17 has no frame-rendered callback. A successful release confirms submission
    // to Surface, not that a frame reached the physical panel.
    public static void releaseVideo(MediaCodec codec, int index, boolean render) {
        codec.releaseOutputBuffer(index, render);
        if (render && ENABLED) submittedAt = SystemClock.elapsedRealtime();
    }

    /** USB protocol thread. Only watch established moving video with live music.
     * No fixed timer from connection start: a static page can legitimately stop sending frames. */
    static final class VideoWatch {
        static final int NONE = 0, PLAY = 1, SURFACE = 2;
        final WeakReference<Object> owner;
        volatile long audioAt = -1, focusedAt = -1;
        long nextSample, nextFocus, previous = -1, frames, changedAt, motionStart;
        long lastRender, renderFrames, retryAfter, requestedAt = -1, requestFrames;
        int epoch, changes;
        boolean armed, attempted;
        VideoWatch(Object owner) { this.owner = new WeakReference<Object>(owner); }

        int sample(long now, long count, long render, int generation, boolean musicActive) {
            boolean reset = previous < 0 || now - previous > 2000 || generation != epoch ||
                    !musicActive || count <= 0 || count < frames;
            previous = now;
            epoch = generation;
            if (reset) {
                changes = 0;
                armed = attempted = false;
                focusedAt = -1;
                motionStart = changedAt = lastRender = now;
                frames = renderFrames = count;
                return NONE;
            }
            if (render > lastRender) {
                lastRender = render;
                renderFrames = count;
            }
            if (count != frames) {
                if (now - changedAt > 5000) {
                    changes = 0;
                    motionStart = now;
                    armed = false;
                }
                changes++;
                frames = count;
                changedAt = now;
                if (changes >= 8 && now - motionStart >= 8000 && now - lastRender < 2000) {
                    armed = true;
                    attempted = false;
                }
            }
            if (!armed || attempted || now < retryAfter) return NONE;
            if (now - changedAt >= 20000) return PLAY;
            if (now - changedAt < 1000 && now - lastRender >= 8000 && count - renderFrames >= 16)
                return SURFACE;
            return NONE;
        }

        void attempted(long now) {
            attempted = true;
            retryAfter = now + 120000;
            focusedAt = -1;
            requestedAt = now;
            requestFrames = frames;
        }
        int outcome(long now, long count, long render, int generation) {
            if (requestedAt < 0) return 0;
            if (generation != epoch || count < requestFrames) {
                requestedAt = -1;
                return 0;
            }
            if (count > requestFrames && render > requestedAt) return 1;
            return now - requestedAt >= 10000 ? -1 : 0;
        }
    }

    public static void resetVideoWatch() {
        postCall = null;
        videoWatch = null;
        submittedAt = -1;
    }

    private static Object checkPlayback(final VideoWatch w, long frames) {
        if (w == null) return null;
        long now = SystemClock.elapsedRealtime();
        if (now < w.nextSample) return null;
        w.nextSample = now + 250L;
        final int generation = windowEpoch;
        int outcome = w.outcome(now, frames, submittedAt, generation);
        if (outcome != 0) {
            DiagLog.INSTANCE.i("OpenHC-Resume", (outcome > 0 ? "恢复后已收帧并送显" : "恢复后 10 秒未确认收帧和送显") +
                    " newFrames=" + (frames - w.requestFrames) + " elapsedMs=" + (now - w.requestedAt));
            w.requestedAt = -1;
        }
        long audioAge = now - w.audioAt;
        boolean active = audioAge >= 0 && audioAge < 1000 && !CallVolumeGate.INSTANCE.active();
        int action = w.sample(now, frames, submittedAt, generation, active);
        if (action == VideoWatch.NONE) return null;
        if (w.focusedAt < 0 || now - w.focusedAt > 500) {
            if (now < w.nextFocus) return null;
            w.nextFocus = now + 2000;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    Activity a = foreground.get();
                    if (videoWatch == w && windowEpoch == generation && a != null && wheelBlock(a) == null)
                        w.focusedAt = SystemClock.elapsedRealtime();
                }
            });
            return null;
        }
        if (HaokeBluetooth.calling() != 0 || CallVolumeGate.INSTANCE.active() ||
                videoWatch != w || postCall != null || generation != windowEpoch) {
            w.focusedAt = -1;
            w.nextFocus = now + 10000;
            return null;
        }
        w.attempted(now);
        DiagLog.INSTANCE.i("OpenHC-Resume", "音乐播放中 frames=" + frames +
                " inputIdleMs=" + (now - w.changedAt) + " submitIdleMs=" + (now - w.lastRender) +
                " musicAgeMs=" + audioAge + (action == VideoWatch.PLAY ? " 视频停收" : " 视频送显停滞"));
        if (action == VideoWatch.PLAY) return w.owner.get();
        final long requested = now;
        final long expectedRender = w.lastRender;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                Activity a = foreground.get();
                if (videoWatch != w || generation != windowEpoch || a == null || postCall != null ||
                        SystemClock.elapsedRealtime() - requested > 500 || submittedAt > expectedRender ||
                        wheelBlock(a) != null) return;
                View v = current.get();
                hide(v);
                schedule(v);
                DiagLog.INSTANCE.i("OpenHC-Resume", "继续收帧但未送显，重建视频显示面");
            }
        });
        return null;
    }

    /** Called only from the USB protocol loop. All view checks run on the UI thread. */
    public static Object videoRecoveryOwner(long frames) {
        final PostCall watch = postCall;
        if (watch == null) return checkPlayback(videoWatch, frames);
        long now = SystemClock.elapsedRealtime();
        if (!watch.due(frames, now)) {
            if (watch.cancelled) clearWatch(watch);
            return null;
        }
        if (!watch.ready(now)) {
            if (now >= watch.nextCheck) {
                watch.nextCheck = now + 750L;
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    public void run() {
                        if (watch != postCall) return;
                        Activity a = foreground.get();
                        if (a != null && wheelBlock(a) == null) watch.focusedAt = SystemClock.elapsedRealtime();
                    }
                });
            }
            return null;
        }
        if (CallVolumeGate.INSTANCE.active() || HaokeBluetooth.calling() != 0) {
            watch.focusedAt = -1;
            return null;
        }
        return clearWatch(watch) ? watch.owner.get() : null;
    }
    private static synchronized boolean clearWatch(PostCall watch) {
        if (postCall != watch) return false;
        postCall = null;
        return true;
    }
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
        if (on) postCall = null;
        // Only a real phone call phase transition arms recovery. Ignore initial idle and track changes.
        if (!track && !on && (before & 1) != 0)
            postCall = new PostCall(owner, SystemClock.elapsedRealtime());
        if (before != 0 && callBits == 0) endedAt = SystemClock.elapsedRealtime();
    }

    /** UI thread. CallVolumeGate.clear removes the old connection on teardown.
     * The separate callOwner above is history for reconnection, not a live call flag.
     * Do not hold the playback class monitor while acquiring CallVolumeGate. */
    public static String wheelBlock(Activity activity) {
        if (!ENABLED || foreground.get() != activity || activity.isFinishing()) return "非前台";
        if (!activity.hasWindowFocus()) return "窗口失焦";
        View view = current.get();
        if (view == null || view.getContext() != activity || view.getWindowToken() == null || !view.isShown())
            return "投屏不可见";
        return CallVolumeGate.INSTANCE.active() ? "正在通话" : null;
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
        if (trace == null) new WifiTrace().start(activity);
        schedule(current.get());
    }
    public static void paused(Activity activity) {
        if (!ENABLED || foreground.get() != activity) return;
        windowEpoch++;
        PostCall watch = postCall;
        if (watch != null) watch.focusedAt = -1;
        foreground.clear();
        WifiTrace.stop(activity);
        hide(current.get());
    }
    public static void projectionFocus(ViewGroup projection, boolean focused) {
        if (!ENABLED || projection.getChildAt(0) != current.get()) return;
        windowEpoch++;
        PostCall watch = postCall;
        if (!focused && watch != null) watch.focusedAt = -1;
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
    // With the full 1024x600 window marked transparent SurfaceFlinger drops
    // the UI layer entirely. AC822X can then retain a black frame or the last
    // volume popup. Keep the layer in composition, without resizing the video
    // or covering it: SurfaceView still clears its own pixels to transparent.
    private static final class ProjectionFrame extends FrameLayout {
        ProjectionFrame(Context context) {
            super(context);
        }

        @Override public boolean gatherTransparentRegion(Region region) {
            boolean opaque = super.gatherTransparentRegion(region);
            if (region != null) region.setEmpty();
            return opaque;
        }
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
            if (child instanceof SurfaceView) {
                frame = new ProjectionFrame(frame.getContext());
                frame.setBackgroundColor(android.graphics.Color.BLACK);
            }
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
