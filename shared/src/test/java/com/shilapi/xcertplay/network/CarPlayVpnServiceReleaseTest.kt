package com.shilapi.xcertplay.network

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayVpnServiceReleaseTest {
    @Test
    fun releaseLockedClosesTunEvenWhenEarlierResourceClosesThrow() {
        val controller = Robolectric.buildService(CarPlayVpnService::class.java).create()
        val service = controller.get()
        try {
            val serverSocket = mock(ServerSocket::class.java)
            val extraServer = mock(ServerSocket::class.java)
            val bridge = mock(Ipv6NcmBridge::class.java)
            val tun = mock(ParcelFileDescriptor::class.java)

            doThrow(IOException("server close boom")).`when`(serverSocket).close()
            doThrow(IOException("extra close boom")).`when`(extraServer).close()
            doThrow(RuntimeException("bridge close boom")).`when`(bridge).close()

            ReflectionHelpers.setField(service, "serverSocket", serverSocket)
            ReflectionHelpers.setField(service, "additionalServers", listOf(extraServer))
            ReflectionHelpers.setField(service, "bridge", bridge)
            ReflectionHelpers.setField(service, "tun", tun)
            ReflectionHelpers.getField<AtomicBoolean>(service, "active").set(true)

            val releaseLocked = CarPlayVpnService::class.java.getDeclaredMethod("releaseLocked")
                .apply { isAccessible = true }
            synchronized(service) {
                releaseLocked.invoke(service)
            }

            verify(serverSocket).close()
            verify(extraServer).close()
            verify(bridge).close()
            verify(tun).close()

            assertFalse(ReflectionHelpers.getField<AtomicBoolean>(service, "active").get())
            assertNull(ReflectionHelpers.getField<Any?>(service, "serverSocket"))
            assertTrue(ReflectionHelpers.getField<List<*>>(service, "additionalServers").isEmpty())
            assertNull(ReflectionHelpers.getField<Any?>(service, "bridge"))
            assertNull(ReflectionHelpers.getField<Any?>(service, "tun"))
        } finally {
            controller.destroy()
        }
    }
}
