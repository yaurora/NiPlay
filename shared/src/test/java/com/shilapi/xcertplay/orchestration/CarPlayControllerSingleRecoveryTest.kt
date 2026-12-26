package com.shilapi.xcertplay.orchestration

import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.network.P2pResetRequiredException
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.io.IOException
import java.util.Collections
import java.util.UUID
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
class CarPlayControllerSingleRecoveryTest {

    @Test
    fun automaticWirelessRecoveryUsesSingleBackoffAndStopsAtCapWithSingleTerminalFailure() {
        val attempts = AtomicInteger(0)
        val reconnectingCallbacks = Collections.synchronizedList(mutableListOf<Triple<Int, Int, Long>>())
        val terminalFailures = Collections.synchronizedList(mutableListOf<CarPlayStatus.Failed>())
        val controller = buildController(
            maxRestarts = 2,
            backoffMillis = longArrayOf(10L, 20L),
            selectRemote = {
                attempts.incrementAndGet()
                throw IOException("transient BT disconnect")
            },
            onReconnecting = { attempt, max, delay -> reconnectingCallbacks += Triple(attempt, max, delay) },
            reportStatus = { if (it is CarPlayStatus.Failed) terminalFailures += it },
        )
        try {
            startWireless(controller)
            awaitCondition { terminalFailures.isNotEmpty() }
            assertEquals(3, attempts.get())
            assertEquals(
                listOf(Triple(1, 2, 10L), Triple(2, 2, 20L)),
                reconnectingCallbacks.toList(),
            )
            assertEquals(1, terminalFailures.size)
            assertTrue(controller.isAutomaticWirelessRestartExhausted())
            assertFalse(controller.willRecoverWirelessAutomatically())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun nonRecoverableP2pResetFailureFailsImmediatelyWithoutAutomaticRetry() {
        val attempts = AtomicInteger(0)
        val reconnectingCount = AtomicInteger(0)
        val terminalFailures = Collections.synchronizedList(mutableListOf<CarPlayStatus.Failed>())
        val controller = buildController(
            maxRestarts = 2,
            backoffMillis = longArrayOf(0L, 0L),
            selectRemote = {
                attempts.incrementAndGet()
                throw IOException("P2P reset needed", P2pResetRequiredException())
            },
            onReconnecting = { _, _, _ -> reconnectingCount.incrementAndGet() },
            reportStatus = { if (it is CarPlayStatus.Failed) terminalFailures += it },
        )
        try {
            startWireless(controller)
            awaitCondition { terminalFailures.isNotEmpty() }
            assertEquals(1, attempts.get())
            assertEquals(0, reconnectingCount.get())
            assertTrue(terminalFailures.single().wifiResetRequired)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun networkChangeSharesSingleAutomaticWirelessRecoveryBudget() {
        val attempts = AtomicInteger(0)
        val terminalFailures = Collections.synchronizedList(mutableListOf<CarPlayStatus.Failed>())
        val controller = buildController(
            maxRestarts = 2,
            backoffMillis = longArrayOf(0L, 0L),
            selectRemote = {
                attempts.incrementAndGet()
                throw IOException("drop")
            },
            reportStatus = { if (it is CarPlayStatus.Failed) terminalFailures += it },
        )
        try {
            val restartMethod = controller.javaClass.getDeclaredMethod("restartWireless")
                .apply { isAccessible = true }
            controller.javaClass.getDeclaredField("mfiSession").apply { isAccessible = true }
                .set(controller, MfiSession(mock(MfiAuthenticator::class.java), null))
            // Simulate 2 network-change restarts consuming the full budget of 2.
            restartMethod.invoke(controller)
            awaitCondition { attempts.get() >= 1 }
            // Wait until first restart's pending marker clears by observing exhaustion on next failure.
            awaitCondition { terminalFailures.isNotEmpty() }
            assertTrue(controller.isAutomaticWirelessRestartExhausted())
            val countAfterCap = attempts.get()
            restartMethod.invoke(controller)
            Thread.sleep(100)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(countAfterCap, attempts.get())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun startWireless(controller: CarPlayController) {
        controller.javaClass.getDeclaredField("mfiSession").apply { isAccessible = true }
            .set(controller, MfiSession(mock(MfiAuthenticator::class.java), null))
        controller.reconnectIphone()
    }

    private fun awaitCondition(timeoutMillis: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Condition not met within ${timeoutMillis}ms", predicate())
    }

    private fun buildController(
        maxRestarts: Int,
        backoffMillis: LongArray,
        selectRemote: () -> String,
        onReconnecting: ((Int, Int, Long) -> Unit)? = null,
        reportStatus: (CarPlayStatus) -> Unit,
    ) = CarPlayController(
        context = RuntimeEnvironment.getApplication(),
        config = CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRELESS,
            wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
            maxAutomaticWirelessRestarts = maxRestarts,
            automaticWirelessRecoveryEnabled = true,
            identification = Iap2IdentificationConfig(
                name = "NiPlay",
                modelIdentifier = "Ntda3",
                manufacturer = "NiPlay",
                serialNumber = "TEST",
                firmwareVersion = "1",
                hardwareVersion = "1",
                carPlayUsbInterfaceNumber = 3,
            ),
        ),
        airPlayConfig = AirPlayConfig("NiPlay", "00:11:22:33:44:55", "", "1", AirPlayDisplayConfig(800, 480)),
        identity = AirPlayIdentity.generate(),
        pairings = PairingStore(),
        listener = object : AirPlaySessionListener {},
        media = object : AirPlayMediaHandler {},
        reportStatus = reportStatus,
        directBluetooth = object : DirectBluetoothBackend {
            override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
            override fun selectRemoteAddress(): String = selectRemote()
            override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream =
                throw IOException("unused")
            override fun close() {}
        },
        hotspotManagerFactory = { _, _ ->
            object : WirelessHotspotManager {
                override fun start(timeoutMillis: Long) = throw IOException("unused")
                override fun close() {}
            }
        },
        onWirelessAutoReconnecting = onReconnecting,
        wirelessRestartBackoffMillis = backoffMillis,
    )
}
