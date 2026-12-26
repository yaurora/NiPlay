package com.shilapi.xcertplay.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbConfigurationSetterTest {
    @Test
    fun api19UsesNativeIoctlInsteadOfThePlatformCall() {
        var nativeFd: Int? = null
        var nativeConfiguration: Int? = null
        val setter = UsbConfigurationSetter(19) { fd, configuration ->
            nativeFd = fd
            nativeConfiguration = configuration
            0
        }

        val selected = setter.set(7, 6) {
            throw AssertionError("API 19 must not call setConfiguration")
        }

        assertTrue(selected)
        assertEquals(7, nativeFd)
        assertEquals(6, nativeConfiguration)
        assertNull(setter.lastError)
    }

    @Test
    fun api21KeepsUsingThePlatformCall() {
        var platformCalls = 0
        val setter = UsbConfigurationSetter(21) { _, _ ->
            throw AssertionError("API 21+ must not use the native ioctl")
        }

        val selected = setter.set(7, 6) {
            platformCalls++
            true
        }

        assertTrue(selected)
        assertEquals(1, platformCalls)
        assertNull(setter.lastError)
    }

    @Test
    fun nativeFailureReturnsFalseAndKeepsErrnoForDiagnostics() {
        val setter = UsbConfigurationSetter(19) { _, _ -> 16 }

        assertFalse(setter.set(7, 6) { false })
        assertEquals(16, setter.lastError)
    }

    @Test
    fun setInterfaceUsesTheNativeIoctl() {
        var captured: Triple<Int, Int, Int>? = null
        val setter = UsbConfigurationSetter(19, { fd, interfaceId, altSetting ->
            captured = Triple(fd, interfaceId, altSetting)
            0
        }) { _, _ -> 0 }

        assertTrue(setter.setInterface(7, 3, 1))
        assertEquals(Triple(7, 3, 1), captured)
        assertNull(setter.lastError)
    }

    @Test
    fun setInterfaceFailureKeepsErrnoForDiagnostics() {
        val setter = UsbConfigurationSetter(19, { _, _, _ -> 16 }) { _, _ -> 0 }

        assertFalse(setter.setInterface(7, 3, 1))
        assertEquals(16, setter.lastError)
    }
}
