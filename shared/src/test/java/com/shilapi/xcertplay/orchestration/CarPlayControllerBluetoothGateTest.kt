package com.shilapi.xcertplay.orchestration

import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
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
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class CarPlayControllerBluetoothGateTest {

    @Test
    fun directBluetoothGateRunsOnceBeforePrepareWifiP2pAndHotspotStart() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val hotspotStarted = CountDownLatch(1)
        val selectCalls = AtomicInteger(0)
        val controller = buildController(
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String {
                    events += "bt-local"
                    return "AA:BB:CC:DD:EE:01"
                }

                override fun selectRemoteAddress(): String {
                    val count = selectCalls.incrementAndGet()
                    events += "bt-select-$count"
                    return "11:22:33:44:55:66"
                }

                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    // Parallel bring-up launches connect() alongside prepareWifiP2p + hotspot start;
                    // wait until hotspot start has been observed before stopping so the network branch
                    // is not cancelled before recording its events.
                    hotspotStarted.await(3, TimeUnit.SECONDS)
                    throw IOException("stop after hotspot")
                }

                override fun close() {}
            },
            prepareWifiP2p = { _, _ -> events += "p2p-prepare" },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        events += "hotspot-start"
                        hotspotStarted.countDown()
                        throw IOException("stop after hotspot start")
                    }

                    override fun close() {}
                }
            },
        )
        try {
            startWirelessWithMockMfi(controller)
            assertTrue("hotspot start must be reached", hotspotStarted.await(3, TimeUnit.SECONDS))
            assertEquals(1, selectCalls.get())
            assertEquals(
                listOf("bt-select-1", "bt-local", "p2p-prepare", "hotspot-start"),
                events.toList(),
            )
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun directBluetoothGateFailureAbortsBeforeTouchingWifiP2pOrHotspot() {
        val p2pCalls = AtomicInteger(0)
        val hotspotCalls = AtomicInteger(0)
        val failures = Collections.synchronizedList(mutableListOf<CarPlayStatus.Failed>())
        val failedLatch = CountDownLatch(1)
        val controller = buildController(
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String {
                    throw IOException("ANW bluetooth is not on (powerStatus=0)")
                }

                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream =
                    throw AssertionError("connect must not be called")

                override fun close() {}
            },
            prepareWifiP2p = { _, _ -> p2pCalls.incrementAndGet() },
            hotspotManagerFactory = { _, _ ->
                hotspotCalls.incrementAndGet()
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo =
                        throw AssertionError("hotspot must not start")

                    override fun close() {}
                }
            },
            reportStatus = { status ->
                if (status is CarPlayStatus.Failed) {
                    failures += status
                    failedLatch.countDown()
                }
            },
        )
        try {
            startWirelessWithMockMfi(controller)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (failures.isEmpty() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue("failure status expected", failures.isNotEmpty())
            assertEquals(0, p2pCalls.get())
            assertEquals(0, hotspotCalls.get())
            assertTrue(failures.first().message.contains("ANW bluetooth is not on"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun startWirelessWithMockMfi(controller: CarPlayController) {
        val mfiField = controller.javaClass.getDeclaredField("mfiSession").apply { isAccessible = true }
        mfiField.set(controller, MfiSession(mock(MfiAuthenticator::class.java), null))
        controller.reconnectIphone()
    }

    private fun buildController(
        directBluetooth: DirectBluetoothBackend,
        prepareWifiP2p: (isCancelled: () -> Boolean, diagnostic: (String) -> Unit) -> Unit,
        hotspotManagerFactory: (WirelessHotspotMode, Int) -> WirelessHotspotManager,
        reportStatus: (CarPlayStatus) -> Unit = {},
    ) = CarPlayController(
        context = RuntimeEnvironment.getApplication(),
        config = CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRELESS,
            wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
            maxAutomaticWirelessRestarts = 0,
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
        directBluetooth = directBluetooth,
        prepareWifiP2p = prepareWifiP2p,
        hotspotManagerFactory = hotspotManagerFactory,
    )
}
