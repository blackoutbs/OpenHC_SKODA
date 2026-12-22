package io.github.gcbond.openhc.platform.bluetooth;

import android.os.Build;
import android.os.IBinder;
import dalvik.system.PathClassLoader;
import android.bluetooth.BluetoothServerSocket;

import java.io.IOException;
import java.io.Closeable;
import java.util.WeakHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** AC822X 专用。只查询开关、连接与通话标志，不接管 IVT 串口。 */
public final class HaokeBluetooth {
    private HaokeBluetooth() {}

    private static final String DESCRIPTOR = "com.haokegroup.android.hkserver.aidl.IHKService";
    private static Class<?> vendorApi;
    public static final int UNKNOWN = -1, OFF = 0, ON = 1, CONNECTED = 2;
    public static final String MANUAL_DIAL = "AC822X 手动连接";

    /** 基础适配只看平台。USB、按键、音视频均不依赖原厂蓝牙服务。 */
    public static boolean supported() {
        return matchesDevice(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT);
    }

    // The normal window reserves 53 px. FLAG_FULLSCREEN gives projection all 600 px.
    public static int fixedStatusBarPx(boolean fullScreen) { return !fullScreen && supported() ? 53 : 0; }

    static int classify(int enabled, int connected) {
        if (enabled == 0) return OFF;
        if (enabled != 1) return UNKNOWN;
        return connected == 1 ? CONNECTED : connected == 0 ? ON : UNKNOWN;
    }

    // 只缓存接口类，服务重启后重新获取 Binder。只读取系统类路径或固定的原厂框架。
    private static synchronized Class<?> interfaceType() {
        if (vendorApi == null) {
            try {
                ClassLoader system = ClassLoader.getSystemClassLoader();
                try {
                    vendorApi = Class.forName(DESCRIPTOR, false, system);
                } catch (ClassNotFoundException absent) {
                    ClassLoader vendor = new PathClassLoader("/vendor/framework/hkmanager.jar", system);
                    vendorApi = Class.forName(DESCRIPTOR, false, vendor);
                }
            } catch (Exception unavailable) {
                vendorApi = Void.TYPE;
            } catch (LinkageError incompatible) {
                vendorApi = Void.TYPE;
            }
        }
        return vendorApi;
    }

    // 让当前固件的 AIDL 代理选择事务编号，不向未知版本发送固定编号的请求。
    private static Object service(Class<?> api) throws Exception {
        if (!api.isInterface() || !android.os.IInterface.class.isAssignableFrom(api)) return null;
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("checkService", String.class).invoke(null, "haoke.service");
        if (binder == null || !DESCRIPTOR.equals(binder.getInterfaceDescriptor())) return null;
        Class<?> stub = Class.forName(DESCRIPTOR + "$Stub", false, api.getClassLoader());
        Method factory = stub.getMethod("asInterface", IBinder.class);
        if (!Modifier.isStatic(factory.getModifiers()) || factory.getReturnType() != api) return null;
        return api.cast(factory.invoke(null, binder));
    }

    static int readFlag(Class<?> api, Object proxy, String name) throws Exception {
        if (proxy == null || !api.isInterface() || !api.isInstance(proxy)) return UNKNOWN;
        boolean enabled = "getBtEnable".equals(name);
        if (!enabled && !"isBtConnected".equals(name) && !"isBtCalling".equals(name)) return UNKNOWN;
        Method getter;
        try {
            getter = api.getMethod(name);
        } catch (NoSuchMethodException absent) {
            return UNKNOWN;
        }
        if (Modifier.isStatic(getter.getModifiers()) ||
                getter.getReturnType() != (enabled ? Integer.TYPE : Boolean.TYPE)) return UNKNOWN;
        Object value = getter.invoke(proxy);
        if (!enabled) return Boolean.TRUE.equals(value) ? 1 : 0;
        int flag = (Integer) value;
        return flag == 0 || flag == 1 ? flag : UNKNOWN;
    }

    /** 状态查询仅在工作线程进行。未知状态不代表蓝牙关闭或通话结束。 */
    private static int queryStatus(boolean call) {
        if (!supported()) return UNKNOWN;
        try {
            Class<?> api = interfaceType();
            Object proxy = service(api);
            if (call) return readFlag(api, proxy, "isBtCalling");
            int enabled = readFlag(api, proxy, "getBtEnable");
            return classify(enabled, enabled == 1 ? readFlag(api, proxy, "isBtConnected") : UNKNOWN);
        } catch (Exception unavailable) {
            return UNKNOWN;
        } catch (LinkageError incompatible) {
            return UNKNOWN;
        }
    }

    public static int calling() { return queryStatus(true); }

    public static int readState() { return queryStatus(false); }

    public static String status(int state) {
        switch (state) {
            case CONNECTED: return "原厂蓝牙已连接设备";
            case ON: return "原厂蓝牙已开启，未连接设备";
            case OFF: return "原厂蓝牙已关闭";
            default: return "原厂蓝牙状态未知，可使用 USB 有线";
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
}
