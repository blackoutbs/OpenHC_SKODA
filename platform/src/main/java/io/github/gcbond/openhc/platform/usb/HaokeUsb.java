package io.github.gcbond.openhc.platform.usb;

import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.content.Context;
import java.lang.ref.WeakReference;
import java.net.NetworkInterface;
import java.net.SocketException;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import android.hardware.usb.UsbInterface;
import android.util.Log;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;

/** Switch the host-side usbfs alternate setting too, so the bulk endpoints exist. */
public final class HaokeUsb {
    private HaokeUsb() {}
    public static boolean singlePrompt() { return HaokeBluetooth.supported(); }

    private static WeakReference<Object> ncmSession = new WeakReference<Object>(null);
    private static String ncmName;

    public static synchronized void rememberNcm(Object session, UsbDevice device) {
        if (!singlePrompt()) return;
        ncmSession = new WeakReference<Object>(session);
        ncmName = device.getDeviceName();
    }

    /** 只接管这次连接原来的、仍有权限的唯一手机网卡，不在后台请求授权。 */
    public static synchronized String networkFor(Object session) {
        return session != null && session == ncmSession.get() ? ncmName : null;
    }

    public static synchronized boolean stillAttached(Context context, String expected) {
        if (expected == null || !expected.equals(ncmName)) return false;
        try {
            UsbManager manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (manager == null) return false;
            boolean found = false;
            for (UsbDevice d : manager.getDeviceList().values()) {
                PhoneUsbMode mode = UsbDescriber.INSTANCE.phoneMode(d);
                if (mode == PhoneUsbMode.NOT_A_PHONE) continue;
                if (found || mode != PhoneUsbMode.NCM || !ncmName.equals(d.getDeviceName())
                        || !manager.hasPermission(d)) return false;
                found = true;
            }
            return found;
        } catch (RuntimeException unavailable) { return false; }
    }
    private static native int setAlternate(int fd, int number, int alternate);
    private static native int currentMhz(int index);

    public static boolean automaticChannel() {
        return HaokeBluetooth.supported();
    }

    private static String lastGroupState;
    public static int directFrequency(String iface, int requested, String ip) {
        if (!automaticChannel()) return requested;
        int mhz = 0;
        boolean inferred = false;
        boolean valid = "wlan0".equals(iface) || "p2p0".equals(iface) ||
                (iface != null && iface.length() <= 15 && iface.matches("p2p-(p2p0|wlan0)-[0-9]+"));
        try {
            if (valid && ip != null) {
                System.loadLibrary("haokeusb");
                NetworkInterface group = NetworkInterface.getByName(iface);
                if (group != null) {
                    mhz = currentMhz(group.getIndex());
                    // MT7601 uses a single channel when STA and GO run together.
                    if (mhz == 0 && !"wlan0".equals(iface)) {
                        NetworkInterface sta = NetworkInterface.getByName("wlan0");
                        if (sta != null && sta.getInetAddresses().hasMoreElements()) {
                            mhz = currentMhz(sta.getIndex());
                            inferred = mhz > 0;
                        }
                    }
                }
            }
        } catch (SocketException unavailable) {
            mhz = 0;
        } catch (LinkageError unavailable) {
            mhz = 0;
        }
        String state = "group=" + (valid ? iface : (iface == null ? "waiting" : "other"))
                + " ipv4=" + (ip != null) + " MHz=" + mhz + " viaSTA=" + inferred;
        if (!state.equals(lastGroupState)) DiagLog.INSTANCE.i("OpenHC-Direct", state);
        lastGroupState = state;
        return mhz;
    }

    public static int selectNcm(UsbDeviceConnection connection, UsbInterface iface, int alt) {
        if (HaokeBluetooth.supported() && iface.getInterfaceClass() == 10) {
            try {
                System.loadLibrary("haokeusb");
                int rc = setAlternate(connection.getFileDescriptor(), iface.getId(), alt);
                Log.i("OpenHC-Usb", "usbfs interface=" + iface.getId() + " alt=" + alt + " rc=" + rc);
                return rc;
            } catch (LinkageError e) {
                Log.e("OpenHC-Usb", "USB library unavailable", e);
                return -1;
            } catch (RuntimeException e) {
                Log.e("OpenHC-Usb", "USB interface unavailable", e);
                return -1;
            }
        }
        return connection.controlTransfer(1, 11, alt, iface.getId(), null, 0, 1000);
    }
}
