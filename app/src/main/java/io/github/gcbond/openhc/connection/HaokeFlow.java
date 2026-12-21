package io.github.gcbond.openhc.connection;

import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import io.github.gcbond.openhc.platform.net.HaokeTcp;
import io.github.gcbond.openhc.platform.net.tcp.TcpConnection;
import io.github.gcbond.openhc.platform.net.tcp.TcpState;
import io.github.gcbond.openhc.core.session.SessionAction;
import io.github.gcbond.openhc.core.session.SessionChannel;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

/** Stats belong to one USB protocol thread. Never retain packets or log their contents. */
public final class HaokeFlow {
    private HaokeFlow() {}
    private static final boolean ENABLED = HaokeBluetooth.supported();
    private static final ThreadLocal<WeakHashMap<TcpConnection, Stats>> FLOWS =
            new ThreadLocal<WeakHashMap<TcpConnection, Stats>>();
    private static final ThreadLocal<WeakReference<TcpConnection>> VIDEO =
            new ThreadLocal<WeakReference<TcpConnection>>();

    public static void watchVideo(SessionAction.Connect action, TcpConnection c) {
        if (ENABLED && action.getChannel() == SessionChannel.VIDEO)
            VIDEO.set(new WeakReference<TcpConnection>(c));
    }

    // Runs on the USB loop only when the existing video recovery checks permit PLAY.
    public static void probeVideo() {
        WeakReference<TcpConnection> ref = VIDEO.get();
        TcpConnection c = ref == null ? null : ref.get();
        if (c == null || c.getState() != TcpState.ESTABLISHED || FLOWS.get() == null) return;
        Stats s = FLOWS.get().get(c);
        if (s == null || s.probeAt >= 0 || s.sampled - s.lastData < 4000) return;
        s.probeAt = s.sampled;
        s.probeBaseline = c.getLastReceiveAtMillis();
        c.sendVideoProbe();
        DiagLog.INSTANCE.i("OpenHC-Flow", "视频 TCP 探测 port=" + c.getTuple().getLocalPort() +
                " pending=" + c.bufferedForWindow());
    }

    static final class Stats {
        long sampled, lastData, bytes, maxGap, nextReport;
        int peak, repeats;
        long nextAck = -1;
        long probeAt = -1, probeBaseline;
        boolean fin;
        Stats(long now) {
            lastData = sampled = now;
            nextReport = now + 10000;
        }
        void data(long now, int count) {
            bytes += count;
            maxGap = Math.max(maxGap, now - lastData);
            lastData = now;
            nextAck = -1;
            repeats = 0;
        }

        // USB loop only, no sleeping or periodic traffic on idle/healthy streams.
        boolean remind(long now, int held, boolean established) {
            if (!established || held == 0) {
                nextAck = -1;
                repeats = 0;
            } else if (nextAck < 0) {
                nextAck = now + 250;
            } else if (repeats < 5 && now >= nextAck) {
                nextAck = now + (250L << ++repeats);
                return true;
            }
            return false;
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
        if (data != null) {
            if (s.repeats > 0) DiagLog.INSTANCE.i("OpenHC-Flow", "TCP 恢复交付 port=" +
                    c.getTuple().getLocalPort() + " idleMs=" + (now - s.lastData) + " reminders=" + s.repeats);
            s.data(now, data.length);
        }
        if (now - s.sampled < 25 && now < s.nextReport) return;
        s.sampled = now;
        int held = c.bufferedForWindow();
        if (s.probeAt >= 0) {
            boolean tcpAlive = c.getLastReceiveAtMillis() > s.probeBaseline;
            boolean delivering = s.lastData > s.probeAt;
            if (delivering || now - s.probeAt >= 5000) {
                DiagLog.INSTANCE.i("OpenHC-Flow", "视频探测结果 tcpReceived=" + tcpAlive +
                        " delivered=" + delivering + " pending=" + held);
                s.probeAt = -1;
            }
        }
        if (s.remind(now, held, c.getState() == TcpState.ESTABLISHED)) {
            c.repeatGapAck();
            DiagLog.INSTANCE.i("OpenHC-Flow", "TCP 缺口重发 ACK port=" + c.getTuple().getLocalPort() +
                    " pending=" + held + " reminders=" + s.repeats);
        }
        s.peak = Math.max(s.peak, held);
        boolean fin = c.getPeerFinReceived();
        if (now < s.nextReport && s.fin == fin) return;
        int[] sums = HaokeTcp.takeTcpCounts();
        if (sums != null) DiagLog.INSTANCE.i("OpenHC-Flow", "USB TCP 校验统计 alternateZero=" +
                sums[0] + " invalid=" + sums[1]);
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
