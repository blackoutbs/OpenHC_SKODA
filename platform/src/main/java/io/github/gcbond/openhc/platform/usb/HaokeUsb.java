package io.github.gcbond.openhc.platform.usb;

import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.util.Log;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;

/** Switch the host-side usbfs alternate setting too, so the bulk endpoints exist. */
public final class HaokeUsb {
    private HaokeUsb() {}
    private static native int setAlternate(int fd, int number, int alternate);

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
