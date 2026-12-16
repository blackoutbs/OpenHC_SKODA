/* ARM Android USBDEVFS_SETINTERFACE, struct usbdevfs_setinterface.
 * Use the already authorized UsbDeviceConnection fd. No device is opened here.
 * Avoid the API 21 UsbDeviceConnection.setInterface dependency on Jelly Bean. */
extern int ioctl(int fd, int request, ...);
extern int *__errno(void);
struct usbdevfs_setinterface { unsigned int interface_number, altsetting; };
#define USBDEVFS_SETINTERFACE 0x80085504u /* _IOR('U',4,struct usbdevfs_setinterface) */
__attribute__((visibility("default"))) int
Java_io_github_gcbond_openhc_platform_usb_HaokeUsb_setAlternate(
        void *env, void *owner, int fd, int number, int alternate) {
    (void)env; (void)owner;
    if (fd < 0 || (unsigned)number > 255 || (unsigned)alternate > 255) return -22;
    struct usbdevfs_setinterface arg = {(unsigned)number, (unsigned)alternate};
    int rc = ioctl(fd, (int)USBDEVFS_SETINTERFACE, &arg);
    return rc < 0 ? -*__errno() : rc;
}
