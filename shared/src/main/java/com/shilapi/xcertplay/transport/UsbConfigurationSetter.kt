package com.shilapi.xcertplay.transport

import android.os.Build

/** Uses the platform API when it exists and the USB device fd ioctl before API 21. */
internal class UsbConfigurationSetter(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val nativeInterfaceSetter: (fd: Int, interfaceId: Int, altSetting: Int) -> Int = { fd, interfaceId, altSetting ->
        UsbConfigurationNative.setInterface(fd, interfaceId, altSetting)
    },
    private val nativeSetter: (fd: Int, configuration: Int) -> Int = { fd, configuration ->
        UsbConfigurationNative.setConfiguration(fd, configuration)
    },
) {
    var lastError: Int? = null
        private set

    /** Called once per selection sequence so a late failure still reports the first errno. */
    fun reset() {
        lastError = null
    }

    fun set(fd: Int, configuration: Int, platform: () -> Boolean): Boolean {
        if (sdkInt >= 21) {
            lastError = null
            return platform()
        }
        val status = nativeSetter(fd, configuration)
        lastError = status.takeUnless { it == 0 } ?: lastError
        return status == 0
    }

    /**
     * USBDEVFS_SETINTERFACE. The platform setInterface call exists only from API 21, so callers
     * use it there directly and reach this ioctl only on the API 19 path.
     */
    fun setInterface(fd: Int, interfaceId: Int, altSetting: Int): Boolean {
        val status = nativeInterfaceSetter(fd, interfaceId, altSetting)
        lastError = status.takeUnless { it == 0 }
        return status == 0
    }
}
