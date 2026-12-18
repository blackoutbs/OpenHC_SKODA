package io.github.gcbond.openhc.connection;

import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import io.github.gcbond.openhc.platform.net.tcp.TcpConnection;
import java.util.WeakHashMap;

/** Stats belong to one USB protocol thread. Never retain packets or log their contents. */
public final class HaokeFlow {
    private HaokeFlow() {}
    private static final boolean ENABLED = HaokeBluetooth.supported();
    private static final ThreadLocal<WeakHashMap<TcpConnection, Stats>> FLOWS =
            new ThreadLocal<WeakHashMap<TcpConnection, Stats>>();

    static final class Stats {
        long sampled, lastData, bytes, maxGap, nextReport;
        int peak;
        boolean fin;
        Stats(long now) {
            lastData = sampled = now;
            nextReport = now + 10000;
        }
        void data(long now, int count) {
            bytes += count;
            maxGap = Math.max(maxGap, now - lastData);
            lastData = now;
        }
    }

    public static void recordFlow(TcpConnection c, byte[] data, long now) {
        if (!ENABLED) return;
        WeakHashMap<TcpConnection, Stats> map = FLOWS.get();
        if (map == null) {
            map = new WeakHashMap<TcpConnection, Stats>();
            FLOWS.set(map);
        }
        Stats s = map.get(c);
        if (s == null) {
            s = new Stats(now);
            map.put(c, s);
        }
        if (data != null) s.data(now, data.length);
        if (now - s.sampled < 25 && now < s.nextReport) return;
        s.sampled = now;
        int held = c.bufferedForWindow();
        s.peak = Math.max(s.peak, held);
        boolean fin = c.getPeerFinReceived();
        if (now < s.nextReport && s.fin == fin) return;
        s.fin = fin;
        long idle = now - s.lastData;
        DiagLog.INSTANCE.i("OpenHC-Flow", "port=" + c.getTuple().getLocalPort() +
                " state=" + c.getState() + " bytes=" + s.bytes + " gapMs=" + Math.max(idle, s.maxGap) +
                " idleMs=" + idle + " tcpIdleMs=" + (now - c.getLastReceiveAtMillis()) +
                " pending=" + held + " peak=" + s.peak);
        s.nextReport = now + 10000;
        s.peak = 0;
        s.bytes = s.maxGap = 0;
    }
}
