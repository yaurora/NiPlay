package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import android.os.Looper
import com.shilapi.xcertplay.transport.IphoneUsbException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerReconnectTest {
    @Test
    fun wiredFailureStopsWorkerAndAllowsSecondConnection() {
        val controller = controller()
        val session = Iap2Session.open(FakeStream())
        val workerFinished = CountDownLatch(1)
        val workerActuallyFinished = CountDownLatch(1)
        setField(controller, "wiredWorkerFinished", workerFinished)
        setField(controller, "csm", session)
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        val executor = getField(controller, "executor") as ExecutorService
        executor.execute {
            try {
                while (!session.isClosed) session.recv(50)
            } catch (_: Exception) {
            } finally {
                workerFinished.countDown()
                workerActuallyFinished.countDown()
            }
        }

        try {
            val fail = controller.javaClass.getDeclaredMethod(
                "fail",
                Throwable::class.java,
                Integer::class.java,
            ).apply { isAccessible = true }
            fail.invoke(controller, IphoneUsbException.TimedOut("test timeout"), null)

            assertTrue("the failed wired worker must exit", workerActuallyFinished.await(2, TimeUnit.SECONDS))
            controller.reconnectIphone()
            awaitPhase(controller, "IPHONE")
            executor.submit { }.get(2, TimeUnit.SECONDS)
        } finally {
            session.close()
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun awaitPhase(controller: CarPlayController, expected: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (getField(controller, "phase").toString() == expected) return
            Thread.sleep(10)
        }
        fail("controller did not reach phase $expected")
    }

    private fun setField(controller: CarPlayController, name: String, value: Any?) {
        controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    }

    private fun getField(controller: CarPlayController, name: String): Any =
        controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(controller)

    private fun controller() = CarPlayController(
        RuntimeEnvironment.getApplication(),
        CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRED,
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
    )

    @Test
    fun aFailedWirelessBringUpGetsOneAutomaticRestartAndNoMore() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val controller = wirelessController { statuses += it.javaClass.simpleName }
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        try {
            controller.simulateNetworkChangeRestart()
            awaitStatusCount(statuses, "StartingHotspot", 1)
            // The failure is past every bring-up stage, so the budget must already be spent.
            awaitStatusCount(statuses, "Failed", 1)

            controller.simulateNetworkChangeRestart()

            assertStatusCountAfter(statuses, "StartingHotspot", 1, windowMillis = 8_000)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun aDriverReconnectAfterTheRestartCapBuysOneMoreBringUp() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val controller = wirelessController { statuses += it.javaClass.simpleName }
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        try {
            controller.simulateNetworkChangeRestart()
            awaitStatusCount(statuses, "StartingHotspot", 1)
            awaitStatusCount(statuses, "Failed", 1)

            // A driver reconnect resets the automatic retry budget: manual bring-up #2 does not consume cap=1.
            controller.reconnectIphone()
            awaitStatusCount(statuses, "StartingHotspot", 2)
            assertFalse(controller.isAutomaticWirelessRestartExhausted())

            // First transient failure after manual reconnect still gets 1 automatic restart (bring-up #3).
            controller.simulateNetworkChangeRestart()
            awaitStatusCount(statuses, "StartingHotspot", 3, timeoutMillis = 15_000)
            awaitStatusCount(statuses, "Failed", 3, timeoutMillis = 10_000)
            assertTrue(controller.isAutomaticWirelessRestartExhausted())

            // Budget of 1 is now exhausted again: next network change is refused.
            controller.simulateNetworkChangeRestart()
            assertStatusCountAfter(statuses, "StartingHotspot", 3, windowMillis = 8_000)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun automaticRecoveryRespectsTheWirelessRestartCap() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val controller = wirelessController { statuses += it.javaClass.simpleName }
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        try {
            controller.simulateNetworkChangeRestart()
            awaitStatusCount(statuses, "StartingHotspot", 1)
            awaitStatusCount(statuses, "Failed", 1)

            // Automatic recovery does not refund the budget: still capped at 1 bring-up.
            controller.recoverIphoneAutomatically()
            assertStatusCountAfter(statuses, "StartingHotspot", 1, windowMillis = 6_000)

            // Manual driver reconnect afterward buys one more bring-up.
            controller.reconnectIphone()
            awaitStatusCount(statuses, "StartingHotspot", 2)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    /** The same entry the hotspot's network-change callback uses, driven directly by the test. */
    private fun CarPlayController.simulateNetworkChangeRestart() {
        javaClass.getDeclaredMethod("restartWireless").apply { isAccessible = true }.invoke(this)
    }

    private fun awaitStatusCount(statuses: List<String>, wanted: String, count: Int, timeoutMillis: Long = 10_000) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (synchronized(statuses) { statuses.count { it == wanted } } >= count) return
            Thread.sleep(25)
        }
        fail("status $wanted x$count not seen within ${timeoutMillis}ms; got $statuses")
    }

    private fun assertStatusCountAfter(statuses: List<String>, wanted: String, expected: Int, windowMillis: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMillis)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(50)
        }
        assertEquals("statuses: $statuses", expected, synchronized(statuses) { statuses.count { it == wanted } })
    }

    @Test
    fun configuredWirelessRestartCapHonorsTwoAutomaticRecoveriesAndTracksExhaustion() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val controller = wirelessController(maxAutomaticWirelessRestarts = 2) { statuses += it.javaClass.simpleName }
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        try {
            assertFalse(controller.isAutomaticWirelessRestartExhausted())

            controller.simulateNetworkChangeRestart()
            awaitStatusCount(statuses, "StartingHotspot", 1)
            awaitStatusCount(statuses, "Failed", 1)
            assertFalse(controller.isAutomaticWirelessRestartExhausted())

            controller.recoverIphoneAutomatically()
            awaitStatusCount(statuses, "StartingHotspot", 2, timeoutMillis = 25_000)
            awaitStatusCount(statuses, "Failed", 2, timeoutMillis = 10_000)
            assertTrue(controller.isAutomaticWirelessRestartExhausted())

            // Budget of 2 is now exhausted: another automatic recovery must not start a 3rd bring-up.
            controller.recoverIphoneAutomatically()
            assertStatusCountAfter(statuses, "StartingHotspot", 2, windowMillis = 2_000)
            assertTrue(controller.isAutomaticWirelessRestartExhausted())

            // Manual driver reconnect resets the budget and starts bring-up #3.
            controller.reconnectIphone()
            awaitStatusCount(statuses, "StartingHotspot", 3)
            assertFalse(controller.isAutomaticWirelessRestartExhausted())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun closeBluetoothBootstrapTransportReleasesDirectBackendLinksWithoutClosingBinder() {
        val released = java.util.concurrent.atomic.AtomicInteger()
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val directBackend = object : com.shilapi.xcertplay.transport.DirectBluetoothBackend {
            override fun localAddress() = "11:22:33:44:55:66"
            override fun selectRemoteAddress() = "AA:BB:CC:DD:EE:FF"
            override fun connect(address: String, uuid: java.util.UUID) = FakeStream()
            override fun releaseBootstrap() {
                released.incrementAndGet()
            }
            override fun close() {
                closed.incrementAndGet()
            }
        }
        val controller = CarPlayController(
            RuntimeEnvironment.getApplication(),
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
            directBluetooth = directBackend,
        )
        try {
            controller.javaClass.getDeclaredMethod("closeBluetoothBootstrapTransport")
                .apply { isAccessible = true }.invoke(controller)
            assertEquals(1, released.get())
            assertEquals(0, closed.get())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
        assertEquals(1, closed.get())
    }

    @Test
    fun resolveEndpointChannelFallsBackToLegacyIap2HintWhenVerifiedChannelIsZero() {
        val legacy = com.shilapi.xcertplay.network.WirelessHotspotInfo(
            ssid = "DIRECT-test",
            passphrase = "secret",
            security = com.shilapi.xcertplay.transport.Iap2WirelessSecurity.WPA_WPA2,
            channel = 0,
            frequencyMHz = null,
            bssid = null,
            interfaceName = "p2p-wlan0-0",
            hostAddress = null,
            bandLabel = "Unknown",
            backend = com.shilapi.xcertplay.network.WirelessHotspotBackend.WIFI_P2P,
            iap2ChannelHint = 36,
        )
        assertEquals(36, CarPlayController.resolveEndpointChannel(legacy))

        val verified = com.shilapi.xcertplay.network.WirelessHotspotInfo(
            ssid = "DIRECT-test",
            passphrase = "secret",
            security = com.shilapi.xcertplay.transport.Iap2WirelessSecurity.WPA_WPA2,
            channel = 149,
            frequencyMHz = 5745,
            bssid = null,
            interfaceName = "p2p-wlan0-0",
            hostAddress = null,
            bandLabel = "5 GHz",
            backend = com.shilapi.xcertplay.network.WirelessHotspotBackend.WIFI_P2P,
            iap2ChannelHint = 36,
        )
        assertEquals(149, CarPlayController.resolveEndpointChannel(verified))

        val unpinned = com.shilapi.xcertplay.network.WirelessHotspotInfo(
            ssid = "DIRECT-test",
            passphrase = "secret",
            security = com.shilapi.xcertplay.transport.Iap2WirelessSecurity.WPA_WPA2,
            channel = 0,
            frequencyMHz = null,
            bssid = null,
            interfaceName = "p2p-wlan0-0",
            hostAddress = null,
            bandLabel = "Unknown",
            backend = com.shilapi.xcertplay.network.WirelessHotspotBackend.WIFI_P2P,
            iap2ChannelHint = 0,
        )
        assertEquals(0, CarPlayController.resolveEndpointChannel(unpinned))
    }

    @Test
    fun prepareWifiP2pRunsOnWirelessBringUpAndSurfacesResetRequiredFailure() {
        val statuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val prepareCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val btCancelLatch = CountDownLatch(1)
        val controller = CarPlayController(
            RuntimeEnvironment.getApplication(),
            CarPlayRuntimeConfig(
                mfiTarget = MfiTarget.LOCAL,
                transport = CarPlayTransport.WIRELESS,
                wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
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
            { statuses += it },
            directBluetooth = object : com.shilapi.xcertplay.transport.DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                override fun connect(address: String, uuid: java.util.UUID): BlockingDuplexByteStream {
                    try {
                        btCancelLatch.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    throw java.io.InterruptedIOException("cancelled")
                }

                override fun cancelBootstrap() {
                    btCancelLatch.countDown()
                }

                override fun close() {
                    btCancelLatch.countDown()
                }
            },
            prepareWifiP2p = { _, _ ->
                prepareCalls.incrementAndGet()
                throw java.io.IOException(
                    "Wi-Fi P2P remained disabled",
                    com.shilapi.xcertplay.network.P2pResetRequiredException(),
                )
            },
        )
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        try {
            controller.simulateNetworkChangeRestart()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                if (synchronized(statuses) { statuses.any { it is CarPlayStatus.Failed } }) break
                Thread.sleep(25)
            }
            assertEquals(1, prepareCalls.get())
            val failed = synchronized(statuses) { statuses.filterIsInstance<CarPlayStatus.Failed>().single() }
            assertTrue(failed.wifiResetRequired)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun wirelessController(
        maxAutomaticWirelessRestarts: Int = CarPlayRuntimeConfig.DEFAULT_MAX_AUTOMATIC_WIRELESS_RESTARTS,
        reportStatus: (CarPlayStatus) -> Unit,
    ) = CarPlayController(
        RuntimeEnvironment.getApplication(),
        CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRELESS,
            maxAutomaticWirelessRestarts = maxAutomaticWirelessRestarts,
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

    private class FakeStream : BlockingDuplexByteStream {
        private val lock = Object()
        private var closed = false

        override fun send(data: ByteArray) = Unit

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            synchronized(lock) {
                if (!closed) lock.wait(timeoutMillis)
                return null
            }
        }

        override fun close() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }
    }
}
