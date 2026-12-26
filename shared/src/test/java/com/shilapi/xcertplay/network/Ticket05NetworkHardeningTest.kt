package com.shilapi.xcertplay.network

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class Ticket05NetworkHardeningTest {

    @Test
    fun readPassphraseReturnsNullOnPrematureEofAndAcceptsExactLength() {
        val method = CarHotspotStartMain::class.java.getDeclaredMethod("readPassphrase").apply { isAccessible = true }
        val originalIn = System.`in`
        try {
            System.setIn(ByteArrayInputStream("10\nabcd".toByteArray(Charsets.UTF_8)))
            assertNull(method.invoke(CarHotspotStartMain))

            System.setIn(ByteArrayInputStream("8\n12345678".toByteArray(Charsets.UTF_8)))
            assertEquals("12345678", method.invoke(CarHotspotStartMain))
        } finally {
            System.setIn(originalIn)
        }
    }

    @Test
    fun existingWifiManagerRejectsStartAfterClose() {
        val manager = ExistingWifiManager(
            context = RuntimeEnvironment.getApplication(),
            ssid = "CarWifi",
            passphrase = "password123",
            onNetworkChanged = {},
            sdkInt = 29,
        )
        manager.close()
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            try {
                worker.submit { manager.start(500) }.get(5, java.util.concurrent.TimeUnit.SECONDS)
                fail("Expected IOException after close")
            } catch (error: java.util.concurrent.ExecutionException) {
                if (error.cause !is IOException) throw error
            }
        } finally {
            worker.shutdownNow()
        }
    }
}
