package com.shilapi.xcertplay.orchestration

import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class TicketSm05CarPlayControllerStateMachineTest {
    @Test
    fun manualWirelessReconnectResetsFailureCounterToZero() {
        val controller = newController(CarPlayTransport.WIRELESS) {}
        try {
            setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
            val failures = getField(controller, "wirelessRestartFailures") as AtomicInteger
            failures.set(1)
            assertTrue(controller.isAutomaticWirelessRestartExhausted())
            controller.reconnectIphone()
            assertEquals(0, failures.get())
            assertFalse(controller.isAutomaticWirelessRestartExhausted())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun staleGenerationOnStatusIsIgnored() {
        val statuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val controller = newController(CarPlayTransport.WIRELESS) { statuses += it }
        try {
            val gen = getField(controller, "wirelessGeneration") as AtomicInteger
            gen.set(5)
            val onStatus = CarPlayController::class.java.getDeclaredMethod(
                "onStatus", CarPlayStatus::class.java, Integer::class.java,
            ).apply { isAccessible = true }
            onStatus.invoke(controller, CarPlayStatus.ConnectingBluetooth, 4)
            onStatus.invoke(controller, CarPlayStatus.RunningWireless, 5)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf<CarPlayStatus>(CarPlayStatus.RunningWireless), statuses.toList())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun restartWiredIncrementsWiredGenerationAndStartAfterCloseIsNoOp() {
        val controller = newController(CarPlayTransport.WIRED) {}
        try {
            val gen = getField(controller, "wiredGeneration") as AtomicInteger
            val before = gen.get()
            CarPlayController::class.java.getDeclaredMethod("restartWired")
                .apply { isAccessible = true }.invoke(controller)
            assertTrue("restartWired must bump wiredGeneration", gen.get() > before)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
        // Calling start() after close() must not leak videoGate or receivers.
        controller.start()
        assertEquals(null, getFieldOrNull(controller, "videoGate"))
        assertEquals(null, getFieldOrNull(controller, "permissionCloseable"))
        assertEquals(null, getFieldOrNull(controller, "attachCloseable"))
    }

    @Test
    fun tunnelCleanupMarksFailureViaFailPath() {
        val statuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val controller = newController(CarPlayTransport.WIRELESS) { statuses += it }
        try {
            val gen = (getField(controller, "wirelessGeneration") as AtomicInteger).get()
            val fail = CarPlayController::class.java.getDeclaredMethod(
                "fail", Throwable::class.java, Integer::class.java,
            ).apply { isAccessible = true }
            fail.invoke(controller, java.io.IOException("Wireless iAP2 tunnel closed"), gen)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline && statuses.isEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue(statuses.any { it is CarPlayStatus.Failed })
            val cleanup = CarPlayController::class.java.getDeclaredMethod(
                "scheduleWirelessTunnelCleanup", Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            cleanup.invoke(controller, gen)
            Thread.sleep(50)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun newController(transport: CarPlayTransport, reportStatus: (CarPlayStatus) -> Unit) =
        CarPlayController(
            RuntimeEnvironment.getApplication(),
            CarPlayRuntimeConfig(
                mfiTarget = MfiTarget.LOCAL,
                transport = transport,
                maxAutomaticWirelessRestarts = 1,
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
            reportStatus,
        )

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)!!

    private fun getFieldOrNull(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
}
