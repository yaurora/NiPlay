#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_transport_UsbConfigurationNative_setConfiguration(
    JNIEnv *env,
    jclass type,
    jint fd,
    jint configuration
) {
    (void) env;
    (void) type;

    if (fd < 0 || configuration <= 0 || configuration > 255) return EINVAL;
    unsigned int target = (unsigned int) configuration;
    return ioctl(fd, USBDEVFS_SETCONFIGURATION, &target) == 0 ? 0 : errno;
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_transport_UsbConfigurationNative_setInterface(
    JNIEnv *env,
    jclass type,
    jint fd,
    jint interfaceId,
    jint altSetting
) {
    (void) env;
    (void) type;

    if (fd < 0 || interfaceId < 0 || interfaceId > 255 || altSetting < 0 || altSetting > 255) {
        return EINVAL;
    }
    struct usbdevfs_setinterface request;
    request.interface = (unsigned int) interfaceId;
    request.altsetting = (unsigned int) altSetting;
    return ioctl(fd, USBDEVFS_SETINTERFACE, &request) == 0 ? 0 : errno;
}
