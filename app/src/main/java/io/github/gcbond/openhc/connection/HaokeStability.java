package io.github.gcbond.openhc.connection;

import android.os.SystemClock;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import io.github.gcbond.openhc.platform.media.HaokePlayback;
import java.util.WeakHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** Per-receiver USB state and per-stream terminal audio failures on the AC822X. */
public final class HaokeStability {
    private HaokeStability() {}
    private static final String TAG = "OpenHC-Stability";
    private static final boolean ENABLED = HaokeBluetooth.supported();
    private static final ThreadLocal<Link> links = new ThreadLocal<Link>();
    private static final Failures failures = new Failures();

    static final class Failures {
        private final WeakHashMap<Object,Long> failed = new WeakHashMap<Object,Long>();
        private volatile boolean pending;

        synchronized void mark(Object stream, long now) {
            if (!failed.containsKey(stream)) failed.put(stream, now);
            pending = true;
        }

        boolean pending() { return pending; }

        synchronized boolean take(Object stream, long now) {
            Long start = failed.get(stream);
            boolean retry = start != null && now - start >= 1500L;
            if (retry) failed.remove(stream);
            pending = !failed.isEmpty();
            return retry;
        }
    }

    public static void failedStream(Object stream) {
        if (ENABLED) failures.mark(stream, SystemClock.elapsedRealtime());
    }

    public static boolean replaceStream(Object owner, Object stream) {
        if (!ENABLED) return false;
        long now = SystemClock.elapsedRealtime();
        if (HaokePlayback.stalledMusic(owner, stream, now)) {
            DiagLog.INSTANCE.i(TAG, "媒体持续收包但播放位置已停 4 秒，只重建该媒体音轨");
            return true;
        }
        if (!failures.pending() || !failures.take(stream, now)) return false;
        DiagLog.INSTANCE.i(TAG, "播放器发生致命错误，后续音频包触发重建");
        return true;
    }

    static final class Link {
        long nextLog;
        int peak, pauses, blocks;
        long lastBlock = -1, longestGap, gapEnd = -1;
        void block(long now) {
            blocks++;
            if (lastBlock >= 0 && now - lastBlock > longestGap) {
                longestGap = now - lastBlock;
                gapEnd = now;
            }
            lastBlock = now;
        }
        void resetWindow() {
            blocks = pauses = peak = 0;
            longestGap = 0;
            gapEnd = -1;
        }
        long healthySince = -1, lastGood = -1;
        int good;

        boolean recovered(long now) {
            if (healthySince < 0 || now - lastGood > 1500L) {
                healthySince = now;
                good = 0;
            }
            lastGood = now;
            if (++good < 64 || now - healthySince < 10000L) return false;
            healthySince = -1;
            return true;
        }
    }

    /** Stop reading new blocks at the high-water mark. No discards and no wait on the protocol/UI thread. */
    static boolean waitForRoom(LinkedBlockingQueue<?> input, AtomicBoolean running) {
        while (input.size() > 128 && running.get()) {
            try {
                Thread.sleep(4);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return running.get();
    }

    public static boolean beforeRead(LinkedBlockingQueue<?> input, LinkedBlockingQueue<?> output, AtomicBoolean running) {
        if (!ENABLED) return true;
        Link state = links.get();
        if (state == null) {
            state = new Link();
            links.set(state);
        }
        int depth = input.size();
        state.peak = Math.max(state.peak, depth);
        long now = SystemClock.elapsedRealtime();
        if (now >= state.nextLog) {
            DiagLog.INSTANCE.i(TAG, "USB 接收块=" + state.blocks + " 入队峰值=" + state.peak +
                    " 出队积压=" + output.size() + " 接收限速次数=" + state.pauses +
                    " maxBlockGapMs=" + state.longestGap + " gapEndElapsedMs=" + state.gapEnd);
            state.nextLog = now + 15000L;
            state.resetWindow();
        }
        if (depth < 256) return true;
        state.pauses++;
        return waitForRoom(input, running);
    }

    /** A second interruption is eligible for recovery only after sustained successful transfers. */
    public static boolean afterBlock(boolean reclaimed) {
        if (!ENABLED) return reclaimed;
        Link state = links.get();
        if (state == null) return reclaimed;
        long now = SystemClock.elapsedRealtime();
        state.block(now);
        if (!reclaimed || !state.recovered(now)) return reclaimed;
        DiagLog.INSTANCE.i(TAG, "USB 接口恢复稳定，可处理下一次独立中断");
        return false;
    }
}
