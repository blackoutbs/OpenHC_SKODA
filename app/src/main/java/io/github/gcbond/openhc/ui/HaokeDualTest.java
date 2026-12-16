package io.github.gcbond.openhc.ui;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.content.Context;
import io.github.gcbond.openhc.OpenHcApp;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.bluetooth.RfcommChannel;
import io.github.gcbond.openhc.platform.bluetooth.RfcommListeners;
import io.github.gcbond.openhc.wireless.WirelessUiState;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;

/** Settings diagnostic. Never accepts a phone or reports that authentication succeeded. */
public final class HaokeDualTest {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    static final UUID CONTROL = UUID.fromString("0000fe35-0000-1000-8000-00805f9b34fb");
    static final UUID AUTH = UUID.fromString("0000fe36-0000-1000-8000-00805f9b34fb");
    private HaokeDualTest() {}

    interface Binding {
        int port();
        void close() throws Exception;
    }
    interface Radio {
        Binding bind(String name, UUID uuid) throws Exception;
    }

    public static String dualTest(final RfcommListeners listeners, final Context context) {
        if (!HaokeBluetooth.supported()) return listeners.selfTest(context);
        if (!BUSY.compareAndSet(false, true)) return "双通道检查正在进行";
        try {
            final OpenHcApp app = (OpenHcApp)context.getApplicationContext();
            if (active(app)) return "请先停止无线连接，再做双通道检查。";
            int state = HaokeBluetooth.readState();
            String title = HaokeBluetooth.status(state) + "。\n";
            final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return title + "没有 Android RFCOMM 适配器，无法注册服务。";
            title += "Android 蓝牙服务状态 " + adapter.getState() + "。\n";
            return title + probe(new Radio() {
                @Override public Binding bind(String name, UUID uuid) throws Exception {
                    if (active(app)) throw new IllegalStateException("无线连接已开始，自检中止");
                    RfcommListeners.Attempt attempt = listeners.openWithServiceRecord(adapter, name, uuid, 1, 0L,
                        new Function1<Long, Unit>() {
                            @Override public Unit invoke(Long ms) { return Unit.INSTANCE; }
                        }, new Function0<Boolean>() {
                            @Override public Boolean invoke() { return active(app); }
                        });
                    final BluetoothServerSocket socket = attempt.getSocket();
                    if (socket == null) throw new java.io.IOException(attempt.getHow());
                    return new Binding() {
                        @Override public int port() { return RfcommChannel.INSTANCE.read(socket); }
                        @Override public void close() throws Exception { HaokeBluetooth.releaseSocket(socket); }
                    };
                }
            });
        } finally { BUSY.set(false); }
    }

    private static boolean active(OpenHcApp app) {
        WirelessUiState s = (WirelessUiState)app.getWireless().getState().getValue();
        return s.getActive();
    }

    static String probe(Radio radio) {
        Binding first = null, second = null;
        StringBuilder log = new StringBuilder();
        String stage = "FE35 控制";
        try {
            first = radio.bind("OpenHC", CONTROL);
            int p = first.port();
            log.append("FE35 控制通道 ").append(p).append("。\n");
            stage = "FE36 默认认证";
            second = radio.bind("OpenHC-Auth", AUTH);
            int q = second.port();
            log.append("FE36 默认认证通道 ").append(q).append("。\n");
            if (p < 1 || p > 30 || q < 1 || q > 30) log.append("未取得两个有效通道号。");
            else if (p == q || first == second) log.append("两个服务占用同一通道，无法独立通信。");
            else if (first.port() != p) log.append("注册认证通道后控制通道已改变。");
            else log.append("本机双监听通过。手机收发和认证仍需实测。");
        } catch (Exception e) {
            log.append(stage).append("监听失败：").append(e.getMessage());
            if (first == null) log.append("\n未继续注册认证服务。");
        } finally {
            release(second, log);
            if (first != second) release(first, log);
        }
        return log.toString();
    }
    private static void release(Binding b, StringBuilder log) {
        if (b == null) return;
        try { b.close(); }
        catch (Exception e) { log.append("\n撤销监听异常：").append(e.getClass().getSimpleName()); }
    }
}
