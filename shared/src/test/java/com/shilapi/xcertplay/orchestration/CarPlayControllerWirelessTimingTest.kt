package com.shilapi.xcertplay.orchestration

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerWirelessTimingTest {

    private val ms = 1_000_000L

    @Test
    fun directBluetoothGateFailureEmitsRedactedTimingSummaryWithBlockedAtBtGate() {
        val clock = AtomicLong(1_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val failed = CountDownLatch(1)

        val controller = buildController(
            timings = timings,
            debugLogs = debugLogs,
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String {
                    clock.addAndGet(85L * ms)
                    throw IOException(
                        "ANW bluetooth off ssid=MyHome passphrase=secret 192.168.49.1 aa:bb:cc:dd:ee:ff",
                    )
                }
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream =
                    throw AssertionError("connect must not run")
                override fun close() {}
            },
            hotspotManagerFactory = { _, _ -> throw AssertionError("hotspot must not run") },
            reportStatus = { if (it is CarPlayStatus.Failed) failed.countDown() },
        )
        try {
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { failed.count == 0L }

            val summary = debugLogs.firstOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            requireNotNull(summary) { "Expected WIRELESS_TIMING summary in $debugLogs" }
            assertTrue(summary, summary.contains("outcome=failed"))
            assertTrue(summary, summary.contains("lastStage=none"))
            assertTrue(summary, summary.contains("blockedAt=bt_gate"))
            assertTrue(summary, summary.contains("totalMs=85"))
            assertFalse(summary, summary.contains("MyHome"))
            assertFalse(summary, summary.contains("secret"))
            assertFalse(summary, summary.contains("192.168.49.1"))
            assertFalse(summary, summary.contains("aa:bb:cc:dd:ee:ff"))
            assertEquals(summary, controller.latestWirelessTimingSummary())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun hotspotFailurePreservesPreStartSeedStagesAndReportsBlockedAtHotspotReady() {
        val clock = AtomicLong(5_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val failed = CountDownLatch(1)

        val origin = clock.get()
        clock.addAndGet(140L * ms)
        val btGateAt = clock.get()
        clock.addAndGet(40L * ms)
        val sessionInitAt = clock.get()
        clock.addAndGet(110L * ms)
        val vendorSeamsAt = clock.get()

        val controller = buildController(
            timings = timings,
            debugLogs = debugLogs,
            directBluetooth = cancellableDirectBluetooth(
                onSelect = { "11:22:33:44:55:66" },
            ),
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        clock.addAndGet(310L * ms)
                        throw IOException("p2p group rejected")
                    }
                    override fun close() {}
                }
            },
            reportStatus = { if (it is CarPlayStatus.Failed) failed.countDown() },
        )
        try {
            controller.seedNextWirelessAttempt(
                WirelessBringupTimings.PreStartSeed(
                    originNanos = origin,
                    stages = mapOf(
                        WirelessBringupTimings.Stage.BT_GATE to btGateAt,
                        WirelessBringupTimings.Stage.SESSION_INIT to sessionInitAt,
                        WirelessBringupTimings.Stage.VENDOR_SEAMS to vendorSeamsAt,
                    ),
                ),
            )
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { failed.count == 0L }

            val summary = debugLogs.firstOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            requireNotNull(summary) { "Expected WIRELESS_TIMING summary in $debugLogs" }
            assertTrue(summary, summary.contains("outcome=failed"))
            assertTrue(summary, summary.contains("lastStage=vendor_seams"))
            assertTrue(summary, summary.contains("blockedAt=hotspot_ready"))
            assertTrue(summary, summary.contains("totalMs=600"))
            assertTrue(summary, summary.contains("bt_gate=140(+140)"))
            assertTrue(summary, summary.contains("session_init=180(+40)"))
            assertTrue(summary, summary.contains("vendor_seams=290(+110)"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun rfcommFailureRecordsHotspotVpnAndAnwSlotsClearedBeforeBlockedAtRfcommReady() {
        val clock = AtomicLong(10_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val failed = CountDownLatch(1)
        val vpnAttached = CountDownLatch(1)
        val fakeVpn = mockVpnService { vpnAttached.countDown() }
        val slotsClearedListener = AtomicReference<(() -> Unit)?>(null)

        val controller = buildController(
            context = contextBindingVpn(fakeVpn),
            timings = timings,
            debugLogs = debugLogs,
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String {
                    clock.addAndGet(50L * ms)
                    return "11:22:33:44:55:66"
                }
                override fun setSlotsClearedListener(listener: (() -> Unit)?) {
                    slotsClearedListener.set(listener)
                }
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    // Synchronize the deterministic mock clock after hotspot + VPN_ATTACHED recording finish.
                    assertTrue(vpnAttached.await(3, TimeUnit.SECONDS))
                    val vpnStageDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (System.nanoTime() < vpnStageDeadline) {
                        val recorded = synchronized(debugLogs) {
                            debugLogs.any { it.startsWith("wireless AirPlay listener attached") }
                        }
                        if (recorded) break
                        Thread.sleep(1)
                    }
                    assertTrue(synchronized(debugLogs) {
                        debugLogs.any { it.startsWith("wireless AirPlay listener attached") }
                    })
                    clock.addAndGet(120L * ms)
                    slotsClearedListener.get()?.invoke()
                    clock.addAndGet(400L * ms)
                    throw IOException("RFCOMM connect failed")
                }
                override fun close() {}
            },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        clock.addAndGet(300L * ms)
                        return testHotspotInfo()
                    }
                    override fun close() {}
                }
            },
            reportStatus = { if (it is CarPlayStatus.Failed) failed.countDown() },
        )
        try {
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { failed.count == 0L }

            val summary = debugLogs.firstOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            requireNotNull(summary) { "Expected WIRELESS_TIMING summary in $debugLogs" }
            assertTrue(summary, summary.contains("outcome=failed"))
            assertTrue(summary, summary.contains("blockedAt=rfcomm_ready"))
            assertTrue(summary, summary.contains("bt_gate=50(+50)"))
            assertTrue(summary, summary.contains("hotspot_ready=350(+300)"))
            assertTrue(summary, summary.contains("vpn_attached=350(+0)"))
            assertTrue(summary, summary.contains("anw_slots_cleared=470(+120)"))
            assertTrue(summary, summary.contains("totalMs=870"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun autoReconnectEmitsAutoReconnectSummaryAndResetsClockForNextGeneration() {
        val clock = AtomicLong(20_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val hotspotAttempts = AtomicInteger(0)
        val terminalFailure = CountDownLatch(1)

        val controller = buildController(
            timings = timings,
            debugLogs = debugLogs,
            maxAutomaticWirelessRestarts = 1,
            wirelessRestartBackoffMillis = longArrayOf(10L),
            directBluetooth = cancellableDirectBluetooth(
                onSelect = {
                    clock.addAndGet(40L * ms)
                    "11:22:33:44:55:66"
                },
            ),
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        val attempt = hotspotAttempts.incrementAndGet()
                        clock.addAndGet(if (attempt == 1) 200L * ms else 90L * ms)
                        throw IOException("hotspot attempt $attempt failed")
                    }
                    override fun close() {}
                }
            },
            reportStatus = { if (it is CarPlayStatus.Failed) terminalFailure.countDown() },
        )
        try {
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { terminalFailure.count == 0L }

            val summaries = debugLogs.filter { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            assertEquals("Expected auto_reconnect summary then final failed summary: $summaries", 2, summaries.size)
            assertTrue(summaries[0], summaries[0].contains("outcome=auto_reconnect"))
            assertTrue(summaries[0], summaries[0].contains("totalMs=240"))
            assertTrue(summaries[0], summaries[0].contains("blockedAt=hotspot_ready"))

            assertTrue(summaries[1], summaries[1].contains("outcome=failed"))
            assertTrue(summaries[1], summaries[1].contains("totalMs=130"))
            assertTrue(summaries[1], summaries[1].contains("bt_gate=40(+40)"))
            assertTrue(summaries[1], summaries[1].contains("blockedAt=hotspot_ready"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun manualReconnectMidBringupEmitsCancelledSummaryAndResetsClockForReplacementGeneration() {
        val clock = AtomicLong(25_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val hotspotEntered = CountDownLatch(1)
        val releaseFirstHotspot = CountDownLatch(1)
        val hotspotAttempts = AtomicInteger(0)
        val secondFailed = CountDownLatch(1)

        val controller = buildController(
            timings = timings,
            debugLogs = debugLogs,
            directBluetooth = cancellableDirectBluetooth(
                onSelect = {
                    clock.addAndGet(30L * ms)
                    "11:22:33:44:55:66"
                },
            ),
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        val attempt = hotspotAttempts.incrementAndGet()
                        if (attempt == 1) {
                            clock.addAndGet(170L * ms)
                            hotspotEntered.countDown()
                            releaseFirstHotspot.await(2, TimeUnit.SECONDS)
                            throw IOException("cancelled attempt 1")
                        }
                        clock.addAndGet(60L * ms)
                        throw IOException("failed attempt 2")
                    }
                    override fun close() {
                        releaseFirstHotspot.countDown()
                    }
                }
            },
            reportStatus = { if (it is CarPlayStatus.Failed) secondFailed.countDown() },
        )
        try {
            startWirelessWithMockMfi(controller)
            assertTrue(hotspotEntered.await(3, TimeUnit.SECONDS))

            // Manual reconnect cancels generation 1 and starts generation 2 cleanly.
            controller.reconnectIphone()
            awaitMainLoopUntil { secondFailed.count == 0L }

            val summaries = debugLogs.filter { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            assertEquals("Expected cancelled summary then failed summary: $summaries", 2, summaries.size)
            assertTrue(summaries[0], summaries[0].contains("outcome=cancelled"))
            assertTrue(summaries[0], summaries[0].contains("blockedAt=hotspot_ready"))
            assertTrue(summaries[0], summaries[0].contains("bt_gate=30(+30)"))
            assertTrue(summaries[0], summaries[0].contains("totalMs=200"))

            assertTrue(summaries[1], summaries[1].contains("outcome=failed"))
            assertTrue(summaries[1], summaries[1].contains("blockedAt=hotspot_ready"))
            assertTrue(summaries[1], summaries[1].contains("bt_gate=30(+30)"))
            assertTrue(summaries[1], summaries[1].contains("totalMs=90"))
        } finally {
            releaseFirstHotspot.countDown()
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun closeMidBringupEmitsTeardownSummaryAndActiveVideoAudioEmitCompleteSummary() {
        val clock = AtomicLong(30_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val inHotspot = CountDownLatch(1)
        val releaseHotspot = CountDownLatch(1)

        val closingController = buildController(
            timings = timings,
            debugLogs = debugLogs,
            directBluetooth = cancellableDirectBluetooth(
                onSelect = {
                    clock.addAndGet(35L * ms)
                    "11:22:33:44:55:66"
                },
            ),
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        clock.addAndGet(165L * ms)
                        inHotspot.countDown()
                        releaseHotspot.await(2, TimeUnit.SECONDS)
                        throw IOException("interrupted")
                    }
                    override fun close() {
                        releaseHotspot.countDown()
                    }
                }
            },
        )
        try {
            startWirelessWithMockMfi(closingController)
            assertTrue(inHotspot.await(3, TimeUnit.SECONDS))
            closingController.close()
            assertTrue(closingController.awaitClosed(2_000))

            val teardownSummary = debugLogs.firstOrNull {
                it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ")
            }
            requireNotNull(teardownSummary) { "Expected teardown summary in $debugLogs" }
            assertTrue(teardownSummary, teardownSummary.contains("outcome=teardown"))
            assertTrue(teardownSummary, teardownSummary.contains("blockedAt=hotspot_ready"))
            assertTrue(teardownSummary, teardownSummary.contains("bt_gate=35(+35)"))
            assertTrue(teardownSummary, teardownSummary.contains("totalMs=200"))
        } finally {
            releaseHotspot.countDown()
        }

        // Now verify active + video first frame + audio first PCM completion path.
        val activeClock = AtomicLong(40_000L * ms)
        val activeTimings = WirelessBringupTimings(nanoTime = activeClock::get)
        val activeLogs = Collections.synchronizedList(mutableListOf<String>())
        val audioListenerRef = AtomicReference<(() -> Unit)?>(null)
        val activeStatuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val fakeMedia = object : AirPlayMediaHandler {
            override fun setFirstAudioPcmListener(listener: (() -> Unit)?) {
                audioListenerRef.set(listener)
            }
        }
        val activeController = buildController(
            timings = activeTimings,
            debugLogs = activeLogs,
            media = fakeMedia,
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream =
                    throw IOException("not used")
                override fun close() {}
            },
            hotspotManagerFactory = { _, _ -> throw AssertionError("not used") },
            reportStatus = { activeStatuses += it },
        )
        val session = AirPlaySession(
            Socket(),
            AirPlayConfig("NiPlay", "00:11:22:33:44:55", "", "1", AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity.generate(),
            PairingStore(),
            null,
            object : AirPlaySessionListener {},
            fakeMedia,
        )
        try {
            // Prepare generation 1 active state cleanly via controller's wireless listener seam.
            val phaseField = activeController.javaClass.getDeclaredField("phase").apply { isAccessible = true }
            phaseField.set(activeController, phaseField.type.enumConstants?.first { it.toString() == "WIRELESS" })
            val genField = activeController.javaClass.getDeclaredField("wirelessGeneration").apply { isAccessible = true }
            (genField.get(activeController) as AtomicInteger).set(1)
            activeTimings.beginGeneration(1)
            val listenerMethod = activeController.javaClass.getDeclaredMethod(
                "wirelessSessionListener",
                Int::class.javaPrimitiveType,
                FirstTcpWatchdog::class.java,
            ).apply { isAccessible = true }
            val watchdog = FirstTcpWatchdog(
                listener = AirPlayListenerIdentity(1),
                schedule = { _, _ -> {} },
                onTimeout = {},
                log = {},
            )
            val wirelessListener = listenerMethod.invoke(activeController, 1, watchdog) as AirPlaySessionListener
            val bindAudioMethod = activeController.javaClass.getDeclaredMethod(
                "registerWirelessAudioFirstPcmListener",
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            bindAudioMethod.invoke(activeController, 1)

            activeClock.addAndGet(500L * ms)
            wirelessListener.onSessionActive(session)
            activeClock.addAndGet(180L * ms)
            wirelessListener.onVideoFrameRendered(session)
            activeClock.addAndGet(70L * ms)
            assertNotNull("Expected first-audio-PCM listener registered on media handler", audioListenerRef.get())
            audioListenerRef.get()!!.invoke()

            val handoffRequested = activeController.javaClass.getDeclaredField("wirelessHandoffRequested")
                .apply { isAccessible = true }.get(activeController) as java.util.concurrent.atomic.AtomicBoolean
            handoffRequested.set(true)
            activeClock.addAndGet(150L * ms)
            activeController.javaClass.getDeclaredMethod("onWirelessTunnelReady", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activeController, 1)

            awaitMainLoopUntil { activeStatuses.contains(CarPlayStatus.WirelessActive) }
            val summary = activeLogs.lastOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            requireNotNull(summary) { "Expected active timing summary in $activeLogs" }
            assertTrue(summary, summary.contains("gen=1 outcome=active totalMs=900"))
            assertTrue(summary, summary.contains("airplay_active=500(+500)"))
            assertTrue(summary, summary.contains("video_first_frame=680(+180)"))
            assertTrue(summary, summary.contains("audio_first_pcm=750(+70)"))
            assertTrue(summary, summary.contains("wireless_active=900(+150)"))
        } finally {
            activeController.close()
            assertTrue(activeController.awaitClosed(2_000))
            session.close()
        }
    }

    private fun startWirelessWithMockMfi(controller: CarPlayController) {
        val mfiField = controller.javaClass.getDeclaredField("mfiSession").apply { isAccessible = true }
        mfiField.set(controller, MfiSession(mock(MfiAuthenticator::class.java), null))
        controller.reconnectIphone()
    }

    private fun awaitMainLoopUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Condition timed out", condition())
    }

    private fun cancellableDirectBluetooth(
        onSelect: () -> String,
    ): DirectBluetoothBackend = object : DirectBluetoothBackend {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var activeLatch: CountDownLatch? = null

        override fun localAddress(): String = "AA:BB:CC:DD:EE:01"

        override fun selectRemoteAddress(): String = onSelect()

        override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
            val latch = CountDownLatch(1)
            activeLatch = latch
            try {
                if (!closed.get()) latch.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                if (activeLatch === latch) activeLatch = null
            }
            throw java.io.InterruptedIOException("cancelled")
        }

        override fun cancelBootstrap() {
            activeLatch?.countDown()
        }

        override fun releaseBootstrap() {
            activeLatch?.countDown()
        }

        override fun close() {
            closed.set(true)
            activeLatch?.countDown()
        }
    }

    private fun mockVpnService(onAttach: () -> Unit = {}): CarPlayVpnService = mock(CarPlayVpnService::class.java) { invocation ->
        when (invocation.method.name) {
            "attachWireless" -> {
                onAttach()
                CarPlayVpnService.AttachResult.Started
            }
            "boundPort" -> 7000
            else -> null
        }
    }

    private fun contextBindingVpn(service: CarPlayVpnService): Context {
        val binder = mock(CarPlayVpnService.LocalBinder::class.java)
        `when`(binder.service).thenReturn(service)
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                conn.onServiceConnected(ComponentName(this, CarPlayVpnService::class.java), binder)
                return true
            }
            override fun unbindService(conn: ServiceConnection) {}
        }
    }

    private fun testHotspotInfo(): WirelessHotspotInfo = WirelessHotspotInfo(
        ssid = "DIRECT-XY-NiPlay",
        passphrase = "secret-password",
        bandLabel = "5 GHz",
        channel = 36,
        frequencyMHz = 5180,
        bssid = "02:11:22:33:44:55",
        hostAddress = InetAddress.getByName("192.168.49.1"),
        hostAddresses = listOf(InetAddress.getByName("192.168.49.1")),
        interfaceName = null,
        security = Iap2WirelessSecurity.WPA_WPA2,
        backend = WirelessHotspotBackend.WIFI_P2P,
    )

    private fun buildController(
        context: Context = RuntimeEnvironment.getApplication(),
        timings: WirelessBringupTimings,
        debugLogs: MutableList<String>,
        directBluetooth: DirectBluetoothBackend,
        hotspotManagerFactory: (WirelessHotspotMode, Int) -> WirelessHotspotManager,
        media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
        maxAutomaticWirelessRestarts: Int = 0,
        wirelessRestartBackoffMillis: LongArray = longArrayOf(10L),
        reportStatus: (CarPlayStatus) -> Unit = {},
    ) = CarPlayController(
        context = context,
        config = CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRELESS,
            wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
            maxAutomaticWirelessRestarts = maxAutomaticWirelessRestarts,
            automaticWirelessRecoveryEnabled = maxAutomaticWirelessRestarts > 0,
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
        listener = object : AirPlaySessionListener {
            override fun onDebugLog(message: String) {
                debugLogs += message
            }
        },
        media = media,
        reportStatus = reportStatus,
        directBluetooth = directBluetooth,
        hotspotManagerFactory = hotspotManagerFactory,
        wirelessRestartBackoffMillis = wirelessRestartBackoffMillis,
        wirelessTimings = timings,
    )
}
