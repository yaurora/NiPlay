package com.shilapi.xcertplay.transport

internal object UsbConfigurationNative {
    init {
        System.loadLibrary("usb_config")
    }

    /** Returns zero on success or the ioctl errno on failure. */
    @JvmStatic
    external fun setConfiguration(fd: Int, configuration: Int): Int

    /** USBDEVFS_SETINTERFACE; returns zero on success or the ioctl errno on failure. */
    @JvmStatic
    external fun setInterface(fd: Int, interfaceId: Int, altSetting: Int): Int
}
