package io.github.gcbond.openhc.platform.bluetooth;

import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.bluetooth.BluetoothServerSocket;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.Closeable;
import java.util.WeakHashMap;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.security.MessageDigest;

/** AC822X 专用。只查询开关、连接与通话标志，不接管 IVT 串口。 */
public final class HaokeBluetooth {
    private HaokeBluetooth() {}

    // 这版 IHKService 的无参数 getter。其他固件的事务编号可能有不同含义。
    private static final int GET_BT_ENABLE = 84;
    private static final int IS_BT_CONNECTED = 91;
    private static final int IS_BT_CALLING = 92;
    private static final String DESCRIPTOR = "com.haokegroup.android.hkserver.aidl.IHKService";
    private static final String KNOWN_SHA256 =
            "d66ee46b7f2ea44d415e053c91fad83007d9a9f8bdab12cb63dfb11eb89f3ab7";

    private static volatile Boolean verified;
    public static final int UNKNOWN = -1, OFF = 0, ON = 1, CONNECTED = 2;
    public static final String MANUAL_DIAL = "AC822X 手动连接";

    public static boolean supported() {
        if (!matchesDevice(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT)) return false;
        Boolean cached = verified;
        if (cached != null) return cached;
        try {
            verified = KNOWN_SHA256.equals(interfaceHash());
            return verified;
        } catch (Exception e) {
            return false;
        }
    }

    // AC822X, Android 4.2.2: WindowManager reports a permanent [0,0][1024,53]
    // StatusBar even in immersive mode. The normal app window already reserves it.
    public static int fixedStatusBarPx() { return supported() ? 53 : 0; }
    public static boolean useImmersive() { return fixedStatusBarPx() == 0; }

    static int classify(int enabled, int connected) {
        if (enabled == 0) return OFF;
        if (enabled != 1) return UNKNOWN;
        return connected == 1 ? CONNECTED : connected == 0 ? ON : UNKNOWN;
    }

    private static IBinder service() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("checkService", String.class).invoke(null, "haoke.service");
        return binder != null && DESCRIPTOR.equals(binder.getInterfaceDescriptor()) ? binder : null;
    }

    /** IHKService.isBtCalling()，只在连接工作线程读取，不获取通话详情。 */
    public static int calling() {
        if (!supported()) return UNKNOWN;
        try {
            IBinder binder = service();
            int flag = binder == null ? UNKNOWN : readFlag(binder, IS_BT_CALLING);
            return flag == 0 || flag == 1 ? flag : UNKNOWN;
        } catch (Exception unavailable) {
            return UNKNOWN;
        }
    }

    /** 调用者必须使用后台线程。 */
    public static int readState() {
        if (!supported()) return UNKNOWN;
        try {
            IBinder service = service();
            if (service == null) return UNKNOWN;
            int enabled = readFlag(service, GET_BT_ENABLE);
            return classify(enabled, enabled == 1 ? readFlag(service, IS_BT_CONNECTED) : -1);
        } catch (Exception unavailable) {
            return UNKNOWN;
        }
    }

    public static String status(int state) {
        switch (state) {
            case CONNECTED: return "原厂蓝牙已连接设备";
            case ON: return "原厂蓝牙已开启，未连接设备";
            case OFF: return "原厂蓝牙已关闭";
            default: return "暂时读不到原厂蓝牙状态";
        }
    }

    static boolean canAttempt(String kind, int state) {
        return (state == ON || state == CONNECTED)
                && ("MANUAL".equals(kind) || "RECONNECT".equals(kind));
    }

    // 允许用户发起一次真实建链。只有 socket 回调能报告通道建立。
    public static boolean permit(Enum<?> kind) {
        if (!supported() || "AUTO".equals(kind.name())) return false;
        int state = readState();
        android.util.Log.i("OpenHC-Haoke", status(state) + "，无线请求 " + kind.name());
        return canAttempt(kind.name(), state);
    }

    public static String failure(String detail) {
        if (!supported()) return null;
        String reason = "开监听失败：车机未建立 HiCar 蓝牙通道，" + detail;
        android.util.Log.w("OpenHC-Haoke", reason);
        return reason;
    }

    static boolean validChannel(int port) { return port >= 1 && port <= 30; }
    // The MTK socket service maps requested channels to real ones. Track the real port
    // until its listener is closed, including while the control connection is active.
    private static final WeakHashMap<Closeable,Integer> ports = new WeakHashMap<Closeable,Integer>();
    static synchronized boolean reserve(Closeable socket, int port) {
        if (!validChannel(port) || ports.containsValue(port) || ports.containsKey(socket)) return false;
        ports.put(socket, port);
        return true;
    }

    public static void releaseSocket(Closeable socket) throws IOException {
        try {
            socket.close();
        } finally {
            synchronized (HaokeBluetooth.class) { ports.remove(socket); }
        }
    }

    // 此 ROM 的 JSR82 bindListen 在底层返回 -1 后仍可能返回 0，并把 -1 写入 mPort。
    // 不能让失效的 socket 进入等扫码阶段。抛出 IOException 后继续下一种监听方式。
    static BluetoothServerSocket checked(BluetoothServerSocket server) throws IOException {
        if (server == null || !supported()) return server;
        int port;
        try {
            Field socket = server.getClass().getDeclaredField("mSocket");
            socket.setAccessible(true);
            Object inner = socket.get(server);
            Field channel = inner.getClass().getDeclaredField("mPort");
            channel.setAccessible(true);
            port = channel.getInt(inner);
        } catch (Exception unavailable) {
            // 字段读不到时交回原通道读取逻辑，不能把反射失败当作绑定失败。
            return server;
        }
        if (reserve(server, port)) return server;
        try { server.close(); } catch (IOException ignored) {}
        if (validChannel(port)) throw new IOException("MTK 重复分配 RFCOMM 通道 " + port + "，重新申请");
        throw new IOException("MTK JSR82 未分配 RFCOMM 通道，mPort=" + port);
    }

    static String diagnose(boolean missingAdapter) {
        if (!supported()) return null;
        return status(readState()) + "。\n" +
                (missingAdapter ? "Android 未提供蓝牙适配器。" : "Android 蓝牙服务未就绪。") +
                "\n原厂通话和音乐连接不代表 HiCar 已连接。请回首页测试无线扫码，或用 USB 有线连接。";
    }

    static boolean matchesDevice(String manufacturer, String model, int sdk) {
        return sdk == 17 && "haoke".equalsIgnoreCase(manufacturer) && "AC822X".equalsIgnoreCase(model);
    }

    private static String interfaceHash() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        FileInputStream input = new FileInputStream("/vendor/framework/hkmanager.jar");
        try {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        } finally {
            input.close();
        }
        return new BigInteger(1, digest.digest()).toString(16);
    }

    private static int readFlag(IBinder service, int code) throws Exception {
        Parcel request = Parcel.obtain();
        Parcel response = Parcel.obtain();
        try {
            request.writeInterfaceToken(DESCRIPTOR);
            if (!service.transact(code, request, response, 0)) return -1;
            response.readException();
            return response.dataAvail() == 4 ? response.readInt() : -1;
        } finally {
            response.recycle();
            request.recycle();
        }
    }
}
