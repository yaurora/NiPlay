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
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.iap2.wire.Iap2CsmFramer
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LinkEngine
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class CarPlayControllerParallelBringupTest {

    @Test
    fun overlapsHotspotStartVpnBindAndBluetoothRfcommConcurrentlyAfterBtPreGate() {
        val btPreGateDone = AtomicBoolean(false)
        val preGateViolations = CopyOnWriteArrayList<String>()
        val threeWayBarrier = CyclicBarrier(3)
        val allThreeOverlapped = AtomicBoolean(false)
        val reachedPreWifiValidation = CountDownLatch(1)
        val validationCount = AtomicInteger(0)
        val fakeVpn = mockVpnService()
        val peer = ScriptedIap2PeerStream(failAfterMessages = false)
        val btConnected = AtomicBoolean(false)
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())

        val context = contextBindingVpn(fakeVpn) {
            if (!btPreGateDone.get()) preGateViolations += "vpn-before-bt-gate"
            threeWayBarrier.await(3, TimeUnit.SECONDS)
        }

        val controller = buildController(
            context = context,
            debugLogs = debugLogs,
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String {
                    btPreGateDone.set(true)
                    return "11:22:33:44:55:66"
                }

                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    if (!btPreGateDone.get()) preGateViolations += "bt-connect-before-bt-gate"
                    threeWayBarrier.await(3, TimeUnit.SECONDS)
                    allThreeOverlapped.set(true)
                    btConnected.set(true)
                    return peer
                }

                override fun releaseBootstrap() {
                    if (btConnected.get()) peer.close()
                }

                override fun close() {
                    peer.close()
                }
            },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        if (!btPreGateDone.get()) preGateViolations += "hotspot-before-bt-gate"
                        threeWayBarrier.await(3, TimeUnit.SECONDS)
                        return testHotspotInfo()
                    }

                    override fun validateReady() {
                        validationCount.incrementAndGet()
                        reachedPreWifiValidation.countDown()
                        // Stop cleanly right at the pre-0x5703 gate after verifying overlap.
                        throw IOException("stop after join verification")
                    }

                    override fun close() {}
                }
            },
        )
        try {
            startWirelessWithMockMfi(controller)
            val reached = reachedPreWifiValidation.await(5, TimeUnit.SECONDS)
            assertTrue(
                "Hotspot, VPN bind, and BT RFCOMM did not overlap and reach join gate in time; " +
                    "overlapped=${allThreeOverlapped.get()} logs=$debugLogs",
                reached,
            )
            assertTrue("Expected all three branches to clear barrier concurrently", allThreeOverlapped.get())
            assertTrue("F62 pre-gate ordering violated: $preGateViolations", preGateViolations.isEmpty())
            assertEquals("Only the pre-0x5703 validateReady gate should run before control loop", 1, validationCount.get())
        } finally {
            peer.close()
            controller.close()
            assertTrue(controller.awaitClosed(3_000))
        }
    }

    @Test
    fun hotspotFailureCancelsInFlightBluetoothConnectAndReportsHotspotError() {
        val btInFlight = AtomicBoolean(false)
        val btEntered = CountDownLatch(1)
        val btCancelObserved = CountDownLatch(1)
        val cancelBootstrapCalled = AtomicBoolean(false)
        val btExited = CountDownLatch(1)
        val failedStatus = AtomicReference<CarPlayStatus.Failed?>()
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val fakeVpn = mockVpnService()

        val controller = buildController(
            context = contextBindingVpn(fakeVpn),
            debugLogs = debugLogs,
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    btInFlight.set(true)
                    btEntered.countDown()
                    try {
                        if (!btCancelObserved.await(5, TimeUnit.SECONDS)) {
                            throw IOException("bt connect was not cancelled")
                        }
                        throw InterruptedIOException("bt cancelled")
                    } catch (interrupted: InterruptedException) {
                        btCancelObserved.countDown()
                        throw InterruptedIOException("bt interrupted")
                    } finally {
                        btInFlight.set(false)
                        btExited.countDown()
                    }
                }

                override fun cancelBootstrap() {
                    if (btInFlight.get()) {
                        cancelBootstrapCalled.set(true)
                        btCancelObserved.countDown()
                    }
                }

                override fun releaseBootstrap() {
                    if (btInFlight.get()) {
                        btCancelObserved.countDown()
                    }
                }

                override fun close() {
                    btCancelObserved.countDown()
                }
            },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        assertTrue("BT connect should start in parallel with hotspot", btEntered.await(3, TimeUnit.SECONDS))
                        throw IOException("p2p group rejected")
                    }

                    override fun close() {}
                }
            },
            reportStatus = { status ->
                if (status is CarPlayStatus.Failed) failedStatus.set(status)
            },
        )
        try {
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { failedStatus.get() != null }
            assertTrue("In-flight BT connect must be cancelled when hotspot fails", btCancelObserved.await(2, TimeUnit.SECONDS))
            assertTrue("cancelBootstrap() must be invoked on sibling hotspot failure", cancelBootstrapCalled.get())
            assertTrue("Cancelled BT worker thread must exit cleanly", btExited.await(2, TimeUnit.SECONDS))
            assertTrue(
                "Expected hotspot primary failure, got ${failedStatus.get()?.message}",
                failedStatus.get()?.message?.contains("p2p group rejected") == true,
            )
            val summary = debugLogs.lastOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            assertTrue("Expected blockedAt=hotspot_ready in $summary", summary?.contains("blockedAt=hotspot_ready") == true)
        } finally {
            btCancelObserved.countDown()
            controller.close()
            assertTrue(controller.awaitClosed(3_000))
        }
    }

    @Test
    fun bluetoothFailureCancelsInFlightHotspotAndReportsBluetoothError() {
        val hotspotEntered = CountDownLatch(1)
        val hotspotClosed = CountDownLatch(1)
        val hotspotExited = CountDownLatch(1)
        val failedStatus = AtomicReference<CarPlayStatus.Failed?>()
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val fakeVpn = mockVpnService()

        val controller = buildController(
            context = contextBindingVpn(fakeVpn),
            debugLogs = debugLogs,
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    assertTrue("Hotspot should start in parallel with BT connect", hotspotEntered.await(3, TimeUnit.SECONDS))
                    throw IOException("RFCOMM link refused")
                }

                override fun close() {}
            },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        hotspotEntered.countDown()
                        try {
                            if (!hotspotClosed.await(5, TimeUnit.SECONDS)) {
                                throw IOException("hotspot was not cancelled")
                            }
                            throw InterruptedIOException("hotspot cancelled")
                        } catch (interrupted: InterruptedException) {
                            throw InterruptedIOException("hotspot interrupted")
                        } finally {
                            hotspotExited.countDown()
                        }
                    }

                    override fun close() {
                        hotspotClosed.countDown()
                    }
                }
            },
            reportStatus = { status ->
                if (status is CarPlayStatus.Failed) failedStatus.set(status)
            },
        )
        try {
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { failedStatus.get() != null }
            assertTrue("In-flight hotspot must be closed when BT fails", hotspotClosed.await(2, TimeUnit.SECONDS))
            assertTrue("Cancelled hotspot worker must exit cleanly", hotspotExited.await(2, TimeUnit.SECONDS))
            assertTrue(
                "Expected Bluetooth primary failure, got ${failedStatus.get()?.message}",
                failedStatus.get()?.message?.contains("RFCOMM link refused") == true,
            )
            val summary = debugLogs.lastOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            assertTrue("Expected blockedAt=rfcomm_ready in $summary", summary?.contains("blockedAt=rfcomm_ready") == true)
        } finally {
            hotspotClosed.countDown()
            controller.close()
            assertTrue(controller.awaitClosed(3_000))
        }
    }

    @Test
    fun closeAndManualReconnectCancelBothInFlightParallelBranchesCleanly() {
        val hotspotEntered = CountDownLatch(1)
        val btEntered = CountDownLatch(1)
        val btInFlight = AtomicBoolean(false)
        val hotspotClosed = CountDownLatch(1)
        val btCancelled = CountDownLatch(1)
        val hotspotAttempts = AtomicInteger(0)
        val btAttempts = AtomicInteger(0)
        val secondBtReached = CountDownLatch(1)
        val secondHotspotReached = CountDownLatch(1)
        val fakeVpn = mockVpnService()

        val controller = buildController(
            context = contextBindingVpn(fakeVpn),
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    val attempt = btAttempts.incrementAndGet()
                    if (attempt == 1) {
                        btInFlight.set(true)
                        btEntered.countDown()
                        try {
                            btCancelled.await(5, TimeUnit.SECONDS)
                        } catch (_: InterruptedException) {
                            btCancelled.countDown()
                        } finally {
                            btInFlight.set(false)
                        }
                        throw InterruptedIOException("gen1 bt cancelled")
                    }
                    secondBtReached.countDown()
                    secondHotspotReached.await(2, TimeUnit.SECONDS)
                    throw IOException("gen2 done")
                }

                override fun releaseBootstrap() {
                    if (btInFlight.get()) btCancelled.countDown()
                }

                override fun close() {
                    btCancelled.countDown()
                }
            },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    private val attempt = hotspotAttempts.incrementAndGet()
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        if (attempt == 1) {
                            hotspotEntered.countDown()
                            try {
                                hotspotClosed.await(5, TimeUnit.SECONDS)
                            } catch (_: InterruptedException) {
                                hotspotClosed.countDown()
                            }
                            throw InterruptedIOException("gen1 hotspot cancelled")
                        }
                        secondHotspotReached.countDown()
                        secondBtReached.await(2, TimeUnit.SECONDS)
                        throw IOException("gen2 hotspot stop")
                    }

                    override fun close() {
                        if (attempt == 1) hotspotClosed.countDown()
                    }
                }
            },
        )
        try {
            startWirelessWithMockMfi(controller)
            assertTrue("Gen1 hotspot should enter", hotspotEntered.await(3, TimeUnit.SECONDS))
            assertTrue("Gen1 BT should enter concurrently", btEntered.await(3, TimeUnit.SECONDS))

            controller.reconnectIphone()
            assertTrue("Gen1 hotspot must close on reconnect", hotspotClosed.await(2, TimeUnit.SECONDS))
            assertTrue("Gen1 BT must cancel on reconnect", btCancelled.await(2, TimeUnit.SECONDS))
            assertTrue("Gen2 BT must start cleanly after Gen1 cancellation", secondBtReached.await(3, TimeUnit.SECONDS))
            assertTrue("Gen2 hotspot must start cleanly after Gen1 cancellation", secondHotspotReached.await(3, TimeUnit.SECONDS))
        } finally {
            hotspotClosed.countDown()
            btCancelled.countDown()
            secondBtReached.countDown()
            secondHotspotReached.countDown()
            controller.close()
            assertTrue(controller.awaitClosed(3_000))
        }
    }

    @Test
    fun btPreGateFailureFailsFastBeforeTouchingHotspotVpnOrRfcomm() {
        val hotspotStarts = AtomicInteger(0)
        val vpnBinds = AtomicInteger(0)
        val btConnects = AtomicInteger(0)
        val failed = CountDownLatch(1)
        val fakeVpn = mockVpnService()

        val controller = buildController(
            context = contextBindingVpn(fakeVpn) { vpnBinds.incrementAndGet() },
            directBluetooth = object : DirectBluetoothBackend {
                override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                override fun selectRemoteAddress(): String = throw IOException("ANW bluetooth is not on (powerStatus=0)")
                override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                    btConnects.incrementAndGet()
                    throw AssertionError("connect must not run after pre-gate failure")
                }

                override fun close() {}
            },
            hotspotManagerFactory = { _, _ ->
                object : WirelessHotspotManager {
                    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
                        hotspotStarts.incrementAndGet()
                        throw AssertionError("hotspot must not run after pre-gate failure")
                    }

                    override fun close() {}
                }
            },
            reportStatus = { if (it is CarPlayStatus.Failed) failed.countDown() },
        )
        try {
            startWirelessWithMockMfi(controller)
            awaitMainLoopUntil { failed.count == 0L }
            assertEquals(0, hotspotStarts.get())
            assertEquals(0, vpnBinds.get())
            assertEquals(0, btConnects.get())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(3_000))
        }
    }

    @Test
    fun validateReadyRunsOnlyAtPreWifiPublishAndPreStartSessionGatesAndBlocksDrops() {
        // 1. Happy path through 0x5703 and 0x4301: exactly 2 validateReady calls (0 after attach/Bonjour,
        //    1 before 0x5703, 1 before 0x4301).
        run {
            val validationCount = AtomicInteger(0)
            val validationsObservedBeforeBtReturns = AtomicInteger(-1)
            val attachDone = CountDownLatch(1)
            val startSessionSent = CountDownLatch(1)
            val btConnected = AtomicBoolean(false)
            val debugLogs = Collections.synchronizedList(mutableListOf<String>())
            val fakeVpn = mockVpnService { attachDone.countDown() }
            val peer = ScriptedIap2PeerStream(onStartSessionSeen = { startSessionSent.countDown() })

            val controller = buildController(
                context = contextBindingVpn(fakeVpn),
                debugLogs = debugLogs,
                directBluetooth = object : DirectBluetoothBackend {
                    override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                    override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                    override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                        assertTrue("VPN attach should finish in parallel", attachDone.await(3, TimeUnit.SECONDS))
                        // Give network branch a brief window to finish Bonjour startAsync too.
                        Thread.sleep(50)
                        validationsObservedBeforeBtReturns.set(validationCount.get())
                        btConnected.set(true)
                        return peer
                    }

                    override fun releaseBootstrap() {
                        if (btConnected.get()) peer.close()
                    }

                    override fun close() {
                        peer.close()
                    }
                },
                hotspotManagerFactory = { _, _ ->
                    object : WirelessHotspotManager {
                        override fun start(timeoutMillis: Long): WirelessHotspotInfo = testHotspotInfo()
                        override fun validateReady() {
                            validationCount.incrementAndGet()
                        }

                        override fun close() {}
                    }
                },
            )
            try {
                startWirelessWithMockMfi(controller)
                val sent = startSessionSent.await(5, TimeUnit.SECONDS)
                assertTrue(
                    "Expected 0x4301 CarPlayStartSession to be sent; validations=${validationCount.get()} logs=$debugLogs",
                    sent,
                )
                assertEquals(
                    "No redundant validateReady() may run after attach/Bonjour before BT join",
                    0,
                    validationsObservedBeforeBtReturns.get(),
                )
                assertEquals(
                    "Expected exactly 2 F59 validateReady() calls (pre-0x5703 and pre-0x4301)",
                    2,
                    validationCount.get(),
                )
            } finally {
                peer.close()
                controller.close()
                assertTrue(controller.awaitClosed(3_000))
            }
        }

        // 2. Hotspot drops before 0x5703 gate: blocks Wi-Fi credential publish completely.
        run {
            val wifiConfigSent = AtomicBoolean(false)
            val btConnected = AtomicBoolean(false)
            val failedStatus = AtomicReference<CarPlayStatus.Failed?>()
            val fakeVpn = mockVpnService()
            val peer = ScriptedIap2PeerStream(onWifiConfigSeen = { wifiConfigSent.set(true) })

            val controller = buildController(
                context = contextBindingVpn(fakeVpn),
                directBluetooth = object : DirectBluetoothBackend {
                    override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                    override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                    override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                        btConnected.set(true)
                        return peer
                    }

                    override fun releaseBootstrap() {
                        if (btConnected.get()) peer.close()
                    }

                    override fun close() {
                        peer.close()
                    }
                },
                hotspotManagerFactory = { _, _ ->
                    object : WirelessHotspotManager {
                        override fun start(timeoutMillis: Long): WirelessHotspotInfo = testHotspotInfo()
                        override fun validateReady() {
                            throw IOException("P2P lost before 0x5703")
                        }

                        override fun close() {}
                    }
                },
                reportStatus = { if (it is CarPlayStatus.Failed) failedStatus.set(it) },
            )
            try {
                startWirelessWithMockMfi(controller)
                awaitMainLoopUntil { failedStatus.get() != null }
                assertFalse("0x5703 must not be sent when pre-0x5703 validateReady fails", wifiConfigSent.get())
                assertTrue(failedStatus.get()?.message?.contains("P2P lost before 0x5703") == true)
            } finally {
                peer.close()
                controller.close()
                assertTrue(controller.awaitClosed(3_000))
            }
        }

        // 3. Hotspot drops after 0x5703 but before 0x4301 gate: blocks CarPlayStartSession completely.
        run {
            val validationCount = AtomicInteger(0)
            val wifiConfigSent = AtomicBoolean(false)
            val startSessionSent = AtomicBoolean(false)
            val btConnected = AtomicBoolean(false)
            val failedStatus = AtomicReference<CarPlayStatus.Failed?>()
            val fakeVpn = mockVpnService()
            val peer = ScriptedIap2PeerStream(
                onWifiConfigSeen = { wifiConfigSent.set(true) },
                onStartSessionSeen = { startSessionSent.set(true) },
            )

            val controller = buildController(
                context = contextBindingVpn(fakeVpn),
                directBluetooth = object : DirectBluetoothBackend {
                    override fun localAddress(): String = "AA:BB:CC:DD:EE:01"
                    override fun selectRemoteAddress(): String = "11:22:33:44:55:66"
                    override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
                        btConnected.set(true)
                        return peer
                    }

                    override fun releaseBootstrap() {
                        if (btConnected.get()) peer.close()
                    }

                    override fun close() {
                        peer.close()
                    }
                },
                hotspotManagerFactory = { _, _ ->
                    object : WirelessHotspotManager {
                        override fun start(timeoutMillis: Long): WirelessHotspotInfo = testHotspotInfo()
                        override fun validateReady() {
                            if (validationCount.incrementAndGet() >= 2) {
                                throw IOException("P2P lost before 0x4301")
                            }
                        }

                        override fun close() {}
                    }
                },
                reportStatus = { if (it is CarPlayStatus.Failed) failedStatus.set(it) },
            )
            try {
                startWirelessWithMockMfi(controller)
                awaitMainLoopUntil { failedStatus.get() != null }
                assertTrue("0x5703 should have been sent before 2nd gate", wifiConfigSent.get())
                assertFalse("0x4301 must not be sent when pre-0x4301 validateReady fails", startSessionSent.get())
                assertTrue(failedStatus.get()?.message?.contains("P2P lost before 0x4301") == true)
            } finally {
                peer.close()
                controller.close()
                assertTrue(controller.awaitClosed(3_000))
            }
        }
    }

    private fun startWirelessWithMockMfi(controller: CarPlayController) {
        val mfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = byteArrayOf(1, 2, 3, 4)
            override fun signChallenge(challenge: ByteArray): ByteArray = byteArrayOf(5, 6, 7, 8)
        }
        val mfiField = controller.javaClass.getDeclaredField("mfiSession").apply { isAccessible = true }
        mfiField.set(controller, MfiSession(mfi, null))
        controller.reconnectIphone()
    }

    private fun awaitMainLoopUntil(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Condition timed out after ${timeoutMillis}ms", condition())
    }

    private fun mockVpnService(onAttach: () -> Unit = {}): CarPlayVpnService =
        mock(CarPlayVpnService::class.java) { invocation ->
            when (invocation.method.name) {
                "attachWireless" -> {
                    onAttach()
                    CarPlayVpnService.AttachResult.Started
                }

                "boundPort" -> 7000
                else -> null
            }
        }

    private fun contextBindingVpn(
        service: CarPlayVpnService,
        onBindService: () -> Unit = {},
    ): Context {
        val binder = mock(CarPlayVpnService.LocalBinder::class.java)
        `when`(binder.service).thenReturn(service)
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                onBindService()
                conn.onServiceConnected(ComponentName(this, CarPlayVpnService::class.java), binder)
                return true
            }

            override fun unbindService(conn: ServiceConnection) {}
        }
    }

    private fun testHotspotInfo(): WirelessHotspotInfo {
        val address = nonLoopbackLocalIpv4() ?: InetAddress.getByName("192.168.49.1")
        return WirelessHotspotInfo(
            ssid = "DIRECT-XY-NiPlay",
            passphrase = "secret-password",
            bandLabel = "5 GHz",
            channel = 36,
            frequencyMHz = 5180,
            bssid = "02:11:22:33:44:55",
            hostAddress = address,
            hostAddresses = listOf(address),
            interfaceName = null,
            security = Iap2WirelessSecurity.WPA_WPA2,
            backend = WirelessHotspotBackend.WIFI_P2P,
        )
    }

    private fun nonLoopbackLocalIpv4(): InetAddress? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isAnyLocalAddress }
    }.getOrNull()

    private fun buildController(
        context: Context,
        debugLogs: MutableList<String> = Collections.synchronizedList(mutableListOf()),
        directBluetooth: DirectBluetoothBackend,
        hotspotManagerFactory: (WirelessHotspotMode, Int) -> WirelessHotspotManager,
        reportStatus: (CarPlayStatus) -> Unit = {},
    ) = CarPlayController(
        context = context,
        config = CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRELESS,
            wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
            maxAutomaticWirelessRestarts = 0,
            automaticWirelessRecoveryEnabled = false,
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
        media = object : AirPlayMediaHandler {},
        reportStatus = reportStatus,
        directBluetooth = directBluetooth,
        hotspotManagerFactory = hotspotManagerFactory,
        wirelessRestartBackoffMillis = longArrayOf(10L),
    )

    /**
     * Minimal real iAP2 link + CSM peer stream that negotiates link SYN/ACK, responds to
     * Identification / MFi / 0x5703 / 0x4301, and supports instant wakeRecv/close.
     */
    private class ScriptedIap2PeerStream(
        private val onWifiConfigSeen: () -> Unit = {},
        private val onStartSessionSeen: () -> Unit = {},
        private val failAfterMessages: Boolean = false,
    ) : BlockingDuplexByteStream {
        private val lock = Object()
        private val inbound = ArrayDeque<ByteArray>()
        private val framer = Iap2CsmFramer()
        private var peerSequence = 1
        private var peerAck = 99
        private var linkSynced = false
        private var wakePending = false
        private var closed = false
        private var readOffset = 0

        override fun send(data: ByteArray) {
            synchronized(lock) {
                if (closed) throw IOException("peer closed")
                for (packet in splitLinkFrames(data)) {
                    handleAccessoryPacketLocked(packet)
                }
            }
        }

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0L))
            synchronized(lock) {
                while (inbound.isEmpty() && !closed && !wakePending) {
                    val remainingNs = deadline - System.nanoTime()
                    if (remainingNs <= 0L) return null
                    val ms = remainingNs / 1_000_000L
                    val ns = (remainingNs % 1_000_000L).toInt()
                    try {
                        lock.wait(ms, ns)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                if (inbound.isEmpty()) {
                    if (wakePending) {
                        wakePending = false
                        return null
                    }
                    throw IOException("peer closed")
                }
                wakePending = false
                val head = inbound.first()
                val take = minOf(maxBytes, head.size - readOffset)
                val out = head.copyOfRange(readOffset, readOffset + take)
                readOffset += take
                if (readOffset >= head.size) {
                    inbound.removeFirst()
                    readOffset = 0
                }
                return out
            }
        }

        override fun wakeRecv() {
            synchronized(lock) {
                wakePending = true
                lock.notifyAll()
            }
        }

        override fun close() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }

        private fun handleAccessoryPacketLocked(packet: ByteArray) {
            if (packet.contentEquals(IAP2_MARKER)) {
                enqueueLocked(IAP2_MARKER)
                return
            }
            if (packet.size < 9 || packet[0] != 0xff.toByte() || packet[1] != 0x5a.toByte()) return
            val control = packet[4].toInt() and 0xff
            val seq = packet[5].toInt() and 0xff
            val sessionId = packet[7].toInt() and 0xff
            if ((control and 0x80) != 0 && !linkSynced) {
                linkSynced = true
                peerAck = seq
                enqueueLocked(syncAckPacket(acknowledgement = peerAck))
                // Send StartIdentification (0x1D00) right after link sync.
                enqueueCsmFrameLocked(Iap2Frame(0x1d00, ByteArray(0)))
                return
            }
            if (sessionId == Iap2LinkEngine.CONTROL_SESSION_ID && packet.size > 10) {
                peerAck = seq
                enqueueLocked(ackPacket(sequence = peerSequence, acknowledgement = peerAck))
                val payload = packet.copyOfRange(9, packet.size - 1)
                for (frame in framer.offer(payload)) {
                    when (frame.messageId) {
                        0x1d01 -> {
                            enqueueCsmFrameLocked(Iap2Frame(0x1d02, ByteArray(0)))
                            enqueueCsmFrameLocked(Iap2Frame(0xaa00, ByteArray(0)))
                        }

                        0xaa01 -> {
                            enqueueCsmFrameLocked(
                                Iap2Messages.buildRaw(0xaa02) { bytes(0, byteArrayOf(9, 8, 7)) },
                            )
                        }

                        0xaa03 -> {
                            enqueueCsmFrameLocked(Iap2Frame(0xaa05, ByteArray(0)))
                            enqueueCsmFrameLocked(Iap2Frame(0x5702, ByteArray(0)))
                        }

                        0x5703 -> {
                            onWifiConfigSeen()
                            enqueueCsmFrameLocked(Iap2Frame(0x4300, ByteArray(0)))
                        }

                        0x4301 -> {
                            onStartSessionSeen()
                            if (failAfterMessages) closed = true
                        }
                    }
                }
            }
        }

        private fun enqueueCsmFrameLocked(frame: Iap2Frame) {
            peerSequence = (peerSequence + 1) and 0xff
            val csmPayload = Iap2CsmFramer.splitForLink(frame, 4096).single()
            enqueueLocked(
                linkPacket(
                    control = 0x40,
                    sequence = peerSequence,
                    acknowledgement = peerAck,
                    sessionId = Iap2LinkEngine.CONTROL_SESSION_ID,
                    payload = csmPayload,
                ),
            )
        }

        private fun enqueueLocked(bytes: ByteArray) {
            inbound.addLast(bytes)
            lock.notifyAll()
        }

        private companion object {
            val IAP2_MARKER = byteArrayOf(0xff.toByte(), 0x55, 0x02, 0x00, 0xee.toByte(), 0x10)

            fun syncAckPacket(acknowledgement: Int): ByteArray {
                val sync = Iap2LinkEngine.SynchronizationPayload(
                    maxOutgoing = 4,
                    maxLength = 4096,
                    retransmissionTimeoutMillis = 2_000,
                    acknowledgementTimeoutMillis = 500,
                    maxRetransmissions = 4,
                    maxAcknowledgements = 3,
                    sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)),
                )
                return linkPacket(
                    control = 0xc0,
                    sequence = 1,
                    acknowledgement = acknowledgement,
                    sessionId = 0,
                    payload = sync.encode(),
                )
            }

            fun ackPacket(sequence: Int, acknowledgement: Int): ByteArray =
                linkPacket(
                    control = 0x40,
                    sequence = sequence,
                    acknowledgement = acknowledgement,
                    sessionId = 0,
                    payload = null,
                )

            fun linkPacket(
                control: Int,
                sequence: Int,
                acknowledgement: Int,
                sessionId: Int,
                payload: ByteArray?,
            ): ByteArray {
                val length = 9 + (payload?.let { it.size + 1 } ?: 0)
                val header = byteArrayOf(
                    0xff.toByte(), 0x5a, (length ushr 8).toByte(), length.toByte(),
                    control.toByte(), sequence.toByte(), acknowledgement.toByte(), sessionId.toByte(), 0,
                )
                header[8] = checksum(header.copyOf(8)).toByte()
                return if (payload == null) header else header + payload + checksum(payload).toByte()
            }

            fun splitLinkFrames(bytes: ByteArray): List<ByteArray> {
                val frames = mutableListOf<ByteArray>()
                var offset = 0
                while (offset < bytes.size) {
                    if (offset + 6 <= bytes.size &&
                        bytes.copyOfRange(offset, offset + 6).contentEquals(IAP2_MARKER)
                    ) {
                        frames += IAP2_MARKER
                        offset += 6
                        continue
                    }
                    if (offset + 4 > bytes.size) break
                    if (bytes[offset] != 0xff.toByte() || bytes[offset + 1] != 0x5a.toByte()) {
                        offset++
                        continue
                    }
                    val length = ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
                    if (length < 9 || offset + length > bytes.size) break
                    frames += bytes.copyOfRange(offset, offset + length)
                    offset += length
                }
                return frames
            }

            fun checksum(bytes: ByteArray): Int = (-bytes.sumOf { it.toInt() and 0xff }) and 0xff
        }
    }
}
