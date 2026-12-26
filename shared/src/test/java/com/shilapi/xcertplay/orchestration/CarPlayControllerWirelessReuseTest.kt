package com.shilapi.xcertplay.orchestration

import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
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
class CarPlayControllerWirelessReuseTest {

    private class FakeHotspotManager(
        private val healthy: AtomicBoolean,
        private val starts: AtomicInteger,
        private val closes: AtomicInteger,
        private val validations: AtomicInteger = AtomicInteger(0),
    ) : WirelessHotspotManager {
        override fun start(timeoutMillis: Long): WirelessHotspotInfo {
            starts.incrementAndGet()
            return testHotspotInfo()
        }

        override fun validateReady() {
            validations.incrementAndGet()
            if (!healthy.get()) throw IOException("P2P group lost")
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    @Test
    fun transientTeardownOfProvenActiveSessionReusesHealthyWifiP2pGroup() {
        val healthy = AtomicBoolean(true)
        val hotspotStarts = AtomicInteger(0)
        val hotspotCloses = AtomicInteger(0)
        val hotspotValidations = AtomicInteger(0)
        val controller = buildController(
            maxRestarts = 2,
            hotspotFactory = { FakeHotspotManager(healthy, hotspotStarts, hotspotCloses, hotspotValidations) },
            onBtSelect = { "11:22:33:44:55:66" },
        )
        try {
            val hotspot = FakeHotspotManager(healthy, hotspotStarts, hotspotCloses, hotspotValidations)
            val info = hotspot.start(1000)
            seedProvenActiveWirelessState(controller, hotspot, info)

            val listener = invokeWirelessSessionListener(controller)
            listener.onSessionEnded(mock(AirPlaySession::class.java))

            // 1: preserve check, 2: restart thread re-validation, 3: runWireless re-validation
            awaitCondition { hotspotValidations.get() >= 3 }
            assertEquals("healthy P2P group must not be closed on transient teardown", 0, hotspotCloses.get())
            assertEquals("healthy P2P group must not be recreated", 1, hotspotStarts.get())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
            assertEquals("close() must release the preserved hotspot", 1, hotspotCloses.get())
        }
    }

    @Test
    fun unhealthyWifiP2pGroupFallsBackToFullTeardownAndRebuild() {
        val healthy = AtomicBoolean(false)
        val hotspotStarts = AtomicInteger(0)
        val hotspotCloses = AtomicInteger(0)
        val controller = buildController(
            maxRestarts = 2,
            hotspotFactory = { FakeHotspotManager(healthy, hotspotStarts, hotspotCloses) },
            onBtSelect = { "11:22:33:44:55:66" },
        )
        try {
            val hotspot = FakeHotspotManager(healthy, hotspotStarts, hotspotCloses)
            val info = hotspot.start(1000)
            seedProvenActiveWirelessState(controller, hotspot, info)

            val listener = invokeWirelessSessionListener(controller)
            listener.onSessionEnded(mock(AirPlaySession::class.java))

            awaitCondition { hotspotStarts.get() >= 2 }
            assertTrue("unhealthy P2P group must be closed before rebuild", hotspotCloses.get() >= 1)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun failedReuseAttemptFallsBackToFullRebuildOnNextRetry() {
        val healthy = AtomicBoolean(true)
        val hotspotStarts = AtomicInteger(0)
        val hotspotCloses = AtomicInteger(0)
        val btSelects = AtomicInteger(0)
        val controller = buildController(
            maxRestarts = 2,
            hotspotFactory = { FakeHotspotManager(healthy, hotspotStarts, hotspotCloses) },
            onBtSelect = {
                btSelects.incrementAndGet()
                if (btSelects.get() == 1) {
                    throw IOException("first transient retry fails")
                }
                "11:22:33:44:55:66"
            },
        )
        try {
            val hotspot = FakeHotspotManager(healthy, hotspotStarts, hotspotCloses)
            val info = hotspot.start(1000)
            seedProvenActiveWirelessState(controller, hotspot, info)

            val listener = invokeWirelessSessionListener(controller)
            listener.onSessionEnded(mock(AirPlaySession::class.java))

            awaitCondition { hotspotStarts.get() >= 2 }
            assertTrue("second retry after failed reuse must rebuild hotspot", hotspotCloses.get() >= 1)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun manualReconnectAlwaysClosesPreservedHotspotBeforeRebuild() {
        val healthy = AtomicBoolean(true)
        val hotspotStarts = AtomicInteger(0)
        val hotspotCloses = AtomicInteger(0)
        val controller = buildController(
            maxRestarts = 2,
            hotspotFactory = { FakeHotspotManager(healthy, hotspotStarts, hotspotCloses) },
            onBtSelect = { "11:22:33:44:55:66" },
        )
        try {
            val hotspot = FakeHotspotManager(healthy, hotspotStarts, hotspotCloses)
            val info = hotspot.start(1000)
            seedProvenActiveWirelessState(controller, hotspot, info)

            controller.reconnectIphone()
            awaitCondition { hotspotCloses.get() >= 1 && hotspotStarts.get() >= 2 }
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun seedProvenActiveWirelessState(
        controller: CarPlayController,
        hotspot: WirelessHotspotManager,
        info: WirelessHotspotInfo,
    ) {
        val cls = controller.javaClass
        cls.getDeclaredField("mfiSession").apply { isAccessible = true }
            .set(controller, MfiSession(mock(MfiAuthenticator::class.java), null))
        cls.getDeclaredField("hotspot").apply { isAccessible = true }.set(controller, hotspot)
        cls.getDeclaredField("wirelessHotspotInfo").apply { isAccessible = true }.set(controller, info)
        val activeReported = cls.getDeclaredField("wirelessActiveReported").apply { isAccessible = true }
            .get(controller) as AtomicBoolean
        activeReported.set(true)
        val phaseEnum = cls.declaredClasses.first { it.simpleName == "Phase" }
        val wirelessPhase = phaseEnum.enumConstants.first { (it as Enum<*>).name == "WIRELESS" }
        cls.getDeclaredField("phase").apply { isAccessible = true }.set(controller, wirelessPhase)
    }

    private fun invokeWirelessSessionListener(controller: CarPlayController): AirPlaySessionListener {
        val gen = (controller.javaClass.getDeclaredField("wirelessGeneration").apply { isAccessible = true }
            .get(controller) as AtomicInteger).get()
        val watchdog = FirstTcpWatchdog(
            listener = com.shilapi.xcertplay.airplay.AirPlayListenerIdentity(gen),
            schedule = { _, _ -> ({}) },
            onTimeout = {},
            log = {},
        )
        val method = controller.javaClass.getDeclaredMethod(
            "wirelessSessionListener",
            Int::class.javaPrimitiveType,
            FirstTcpWatchdog::class.java,
        ).apply { isAccessible = true }
        return method.invoke(controller, gen, watchdog) as AirPlaySessionListener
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
        hotspotFactory: () -> WirelessHotspotManager,
        onBtSelect: () -> String,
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
        reportStatus = {},
        directBluetooth = object : DirectBluetoothBackend {
            private val cancelLatch = java.util.concurrent.CountDownLatch(1)
            override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
            override fun selectRemoteAddress(): String = onBtSelect()
            override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                try {
                    cancelLatch.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                throw java.io.InterruptedIOException("cancelled")
            }

            override fun close() {
                cancelLatch.countDown()
            }
        },
        hotspotManagerFactory = { _, _ -> hotspotFactory() },
        wirelessRestartBackoffMillis = longArrayOf(0L, 0L),
    )

    companion object {
        private fun testHotspotInfo() = WirelessHotspotInfo(
            ssid = "DIRECT-test",
            passphrase = "password123",
            security = Iap2WirelessSecurity.WPA_WPA2,
            channel = 36,
            frequencyMHz = 5180,
            bssid = "02:00:00:00:00:01",
            interfaceName = "lo",
            hostAddress = InetAddress.getLoopbackAddress(),
            bandLabel = "5 GHz",
            backend = WirelessHotspotBackend.WIFI_P2P,
        )
    }
}
