package io.github.gcbond.openhc.connection;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.SupplicantState;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import android.os.SystemClock;
import android.util.Log;
import io.github.gcbond.openhc.core.hisight.HiSightEndReason;
import io.github.gcbond.openhc.core.session.EndReason;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.media.HaokePlayback;
import io.github.gcbond.openhc.platform.usb.HaokeUsb;
import io.github.gcbond.openhc.platform.usb.WiredEndReason;
import io.github.gcbond.openhc.settings.AppSettings;

/** Only applied to the verified AC822X firmware. No Bluetooth profile is disconnected. */
public final class HaokeWired {
    private HaokeWired() {}
    private static final String CALLS = "haoke_prefer_usb_calls";
    private static long lastRecovery = -1;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("openhc-settings", Context.MODE_PRIVATE);
    }

    public static boolean preferCalls(Context context) {
        return HaokeBluetooth.supported() && prefs(context).getBoolean(CALLS, true);
    }

    /** Observe association only. Never start a scan, change routes or log network identifiers. */
    public static void wiredStart(Context context) {
        if (!HaokeBluetooth.supported()) return;
        HaokePlayback.resetVideoWatch();
        String wifi = "未知";
        try {
            WifiManager mgr = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (mgr != null) {
                WifiInfo info = mgr.getConnectionInfo();
                wifi = !mgr.isWifiEnabled() ? "关闭" :
                        info != null && info.getSupplicantState() == SupplicantState.COMPLETED ? "已关联" : "未关联";
            }
        } catch (RuntimeException ignored) {}
        DiagLog.INSTANCE.i("OpenHC-Stability", "AC822X 有线适配已启用，保活自动协商，Wi-Fi=" + wifi);
    }

    public static void setPreferCalls(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(CALLS, enabled).apply();
    }

    public static long usbGrace(UsbAutoConnectPolicy policy, boolean enabled, boolean accepted) {
        return graceFor(HaokeUsb.singlePrompt(), enabled, policy.permissionGraceMs(enabled, accepted));
    }

    static long graceFor(boolean haoke, boolean enabled, long original) {
        // The session polls for an existing grant and continues immediately when it arrives.
        return haoke && enabled ? 12000L : original;
    }

    public static boolean permissionDeclined(EndCause cause) {
        if (!(cause instanceof EndCause.Wired) || !HaokeUsb.singlePrompt()) return false;
        WiredEndReason r = ((EndCause.Wired) cause).getReason();
        return r == WiredEndReason.USB_PERMISSION_DENIED || r == WiredEndReason.USB_PERMISSION_TIMEOUT;
    }

    static boolean transientFailure(EndCause cause) {
        if (cause instanceof EndCause.Wired)
            return ((EndCause.Wired) cause).getReason() == WiredEndReason.LINK_LOST;
        if (!(cause instanceof EndCause.Session)) return false;
        EndReason reason = ((EndCause.Session) cause).getReason();
        if (reason instanceof EndReason.ProjectionEnded) {
            HiSightEndReason end = ((EndReason.ProjectionEnded) reason).getReason();
            return end == HiSightEndReason.CONTROL_CLOSED || end == HiSightEndReason.VIDEO_CLOSED
                    || end == HiSightEndReason.REMOTE_CONTROL_CLOSED;
        }
        return reason instanceof EndReason.PeerClosed || reason instanceof EndReason.NetworkError
                || reason instanceof EndReason.KeepAliveTimeout;
    }

    static boolean canResume(boolean recent, boolean attached, int port, long now, long last) {
        return recent && attached && port > 0 && port <= 65535 && (last < 0 || now - last >= 60000L);
    }

    // Only the wired controller worker accesses pending. No Activity, audio or transport is retained.
    private static volatile Pending pending;
    public static boolean waitingForCall() { return pending != null; }
    public static void cancelRecovery() { pending = null; }

    static final class Pending {
        final Context app;
        final String network;
        final int port;
        final long expires;
        private long idleSince = -1;

        Pending(Context app, String network, int port, long now) {
            this.app = app;
            this.network = network;
            this.port = port;
            expires = now + 30 * 60 * 1000L;
        }

        boolean idle(int calling, long now) {
            if (calling != 0) idleSince = -1;
            else if (idleSince < 0) idleSince = now;
            return idleSince >= 0 && now - idleSince >= 1500L && now < expires;
        }
    }

    public static void watchCall(Context app, Object wired, Object audio, EndCause cause) {
        pending = null;
        if (!preferCalls(app) || audio == null || !transientFailure(cause)) return;
        String network = HaokeUsb.networkFor(wired);
        if (network == null) return;
        boolean hicarCall = HaokePlayback.takeRecentCall(audio);
        int callState = HaokeBluetooth.calling();
        // 没有可用的原厂通话查询时，不进入无法自行结束的等待界面。
        if (callState == HaokeBluetooth.UNKNOWN) return;
        boolean stockCall = callState == 1;
        if (!hicarCall && !stockCall) return;
        int port = new AppSettings(app).getPendingControlPort();
        long now = SystemClock.elapsedRealtime();
        if (!canResume(hicarCall || stockCall, HaokeUsb.stillAttached(app, network), port, now, lastRecovery)) return;
        pending = new Pending(app, network, port, now);
        Log.i("OpenHC-Haoke", "等待通话结束，原厂通话=" + stockCall + "，HiCar 通话=" + hicarCall);
    }

    /** Reuse the existing 500 ms replug poll. No second worker or independent start request. */
    public static boolean gateReady(boolean open, boolean wanted, boolean present) {
        Pending p = pending;
        if (p == null) return open;
        long now = SystemClock.elapsedRealtime();
        if (open || !wanted || !present || now >= p.expires || !HaokeUsb.stillAttached(p.app, p.network)) {
            pending = null;
            return open;
        }
        if (!p.idle(HaokeBluetooth.calling(), now)) return false;
        pending = null;
        new AppSettings(p.app).setPendingControlPort(p.port);
        lastRecovery = now;
        Log.i("OpenHC-Haoke", "通话已结束，尝试复用已授权的 USB 网卡和原控制端口");
        return true;
    }
}
