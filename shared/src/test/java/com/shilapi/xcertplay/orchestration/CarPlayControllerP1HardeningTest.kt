package com.shilapi.xcertplay.orchestration

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerP1HardeningTest {
    @Test
    fun closeDoesNotBlockCallerOnDirectBluetoothCloseAndAwaitClosedWaitsForIt() {
        val closeEntered = CountDownLatch(1)
        val allowCloseFinish = CountDownLatch(1)
        val closeCount = AtomicInteger(0)
        val directBackend = object : DirectBluetoothBackend {
            override fun localAddress() = "11:22:33:44:55:66"
            override fun selectRemoteAddress() = "AA:BB:CC:DD:EE:FF"
            override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream =
                throw IllegalStateException("unused")

            override fun releaseBootstrap() = Unit

            override fun close() {
                closeEntered.countDown()
                assertTrue(allowCloseFinish.await(3, TimeUnit.SECONDS))
                closeCount.incrementAndGet()
            }
        }
        val controller = newController(RuntimeEnvironment.getApplication(), directBluetooth = directBackend)
        val startedNanos = System.nanoTime()
        controller.close()
        val closeReturnMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)

        assertTrue("controller.close() took ${closeReturnMs}ms", closeReturnMs < 500)
        assertTrue(closeEntered.await(2, TimeUnit.SECONDS))
        assertEquals(0, closeCount.get())
        assertFalse(controller.awaitClosed(50))

        allowCloseFinish.countDown()
        assertTrue(controller.awaitClosed(2_000))
        assertEquals(1, closeCount.get())
    }

    @Test
    fun vpnLatchResetsAcrossBindFailureAndServiceDisconnectAndSkipsBindAfterClose() {
        val allowBind = AtomicBoolean(false)
        val bindCalls = AtomicInteger(0)
        val mockService = mock(CarPlayVpnService::class.java)
        val mockBinder = mock(CarPlayVpnService.LocalBinder::class.java)
        `when`(mockBinder.service).thenReturn(mockService)

        lateinit var capturedConnection: ServiceConnection
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this

            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                bindCalls.incrementAndGet()
                capturedConnection = conn
                return allowBind.get()
            }

            override fun unbindService(conn: ServiceConnection) = Unit
        }
        val controller = newController(context)
        try {
            val awaitMethod = CarPlayController::class.java.getDeclaredMethod("awaitVpnService")
                .apply { isAccessible = true }
            val bindMethod = CarPlayController::class.java.getDeclaredMethod("bindVpn")
                .apply { isAccessible = true }

            // 1. Failed bind wakes awaitVpnService immediately and does not leave a stale zeroed latch.
            val startFail = System.nanoTime()
            assertNull(awaitMethod.invoke(controller))
            val failMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startFail)
            assertTrue("failed bind waited ${failMs}ms", failMs < 500)
            val failedLatch = getField(controller, "vpnLatch") as CountDownLatch

            // 2. Subsequent bind creates a fresh CountDownLatch and receives the connected service.
            allowBind.set(true)
            bindMethod.invoke(controller)
            val activeLatch = getField(controller, "vpnLatch") as CountDownLatch
            assertNotSame(failedLatch, activeLatch)
            capturedConnection.onServiceConnected(ComponentName(context, CarPlayVpnService::class.java), mockBinder)
            assertSame(mockService, awaitMethod.invoke(controller))

            // 3. onServiceDisconnected clears vpnService and installs a fresh CountDownLatch.
            capturedConnection.onServiceDisconnected(ComponentName(context, CarPlayVpnService::class.java))
            val resetLatch = getField(controller, "vpnLatch") as CountDownLatch
            assertNotSame(activeLatch, resetLatch)
            assertEquals(1L, resetLatch.count)
            assertNull(getNullableField(controller, "vpnService"))

            // 4. After close(), bindVpn() must not call bindService.
            val callsBeforeClose = bindCalls.get()
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
            bindMethod.invoke(controller)
            assertEquals(callsBeforeClose, bindCalls.get())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun newController(
        context: Context,
        directBluetooth: DirectBluetoothBackend? = null,
    ) = CarPlayController(
        context,
        CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRELESS,
            identification = Iap2IdentificationConfig(
                name = "test",
                modelIdentifier = "test",
                manufacturer = "test",
                serialNumber = "test",
                firmwareVersion = "1",
                hardwareVersion = "1",
                carPlayUsbInterfaceNumber = 3,
            ),
        ),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity.generate(),
        PairingStore(),
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
        {},
        directBluetooth = directBluetooth,
    )

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun getNullableField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
