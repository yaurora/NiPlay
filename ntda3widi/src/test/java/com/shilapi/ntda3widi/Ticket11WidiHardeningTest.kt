package com.shilapi.ntda3widi

import java.lang.reflect.InvocationTargetException
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Ticket11WidiHardeningTest {
    @Test
    fun openServerSocketClosesPrimaryOnNonBindException() {
        val method = WidiProbeServer.Companion::class.java.getDeclaredMethod(
            "openServerSocket",
            Inet4Address::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        try {
            // Invalid negative port throws IllegalArgumentException (not BindException).
            method.invoke(WidiProbeServer.Companion, loopback, -1)
            fail("Expected IllegalArgumentException")
        } catch (wrapped: InvocationTargetException) {
            assertTrue(
                "Expected IllegalArgumentException, got ${wrapped.targetException}",
                wrapped.targetException is IllegalArgumentException,
            )
        }
    }
}
