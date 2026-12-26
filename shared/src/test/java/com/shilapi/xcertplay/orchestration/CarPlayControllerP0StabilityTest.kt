package com.shilapi.xcertplay.orchestration

import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.mfi.MfiCertificateType
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LinkConfig
import com.shilapi.xcertplay.transport.Iap2LinkEngine
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import com.shilapi.xcertplay.transport.Iap2WirelessCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WirelessIdentification
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerP0StabilityTest {
    @Test
    fun setNightModeDispatchesOffCallerThreadAndGuardsClosedOrReplacedSession() {
        val debugLogs = Collections.synchronizedList(mutableListOf<String>())
        val controller = wiredController(listener = object : AirPlaySessionListener {
            override fun onDebugLog(message: String) {
                debugLogs += message
            }
        })
        try {
            assertFalse(controller.setNightMode(true))

            val session = mock(AirPlaySession::class.java)
            `when`(session.setNightMode(true)).thenReturn(true)
            `when`(session.setNightMode(false)).thenReturn(true)
            setField(controller, "activeSession", session)

            val touchExecutor = getField(controller, "touchExecutor") as ExecutorService
            val gate = CountDownLatch(1)
            val ran = CountDownLatch(1)
            touchExecutor.execute {
                gate.await(2, TimeUnit.SECONDS)
            }

            assertTrue(controller.setNightMode(true))
            touchExecutor.execute { ran.countDown() }
            // Must not invoke AirPlaySession.setNightMode synchronously on the caller thread.
            verify(session, never()).setNightMode(true)
            gate.countDown()
            assertTrue(ran.await(2, TimeUnit.SECONDS))
            verify(session).setNightMode(true)
            assertTrue(debugLogs.any { it.contains("Night mode true sent=true") })

            val replaced = mock(AirPlaySession::class.java)
            val block2 = CountDownLatch(1)
            val ran2 = CountDownLatch(1)
            touchExecutor.execute { block2.await(2, TimeUnit.SECONDS) }
            assertTrue(controller.setNightMode(false))
            setField(controller, "activeSession", replaced)
            touchExecutor.execute { ran2.countDown() }
            block2.countDown()
            assertTrue(ran2.await(2, TimeUnit.SECONDS))
            verify(session, never()).setNightMode(false)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
        assertFalse(controller.setNightMode(true))
    }

    @Test
    fun sessionListenerDebugLogAvoidsDoubleLogInfoAndUsesVerboseForTrace() {
        val forwarded = Collections.synchronizedList(mutableListOf<String>())
        val controller = wiredController(listener = object : AirPlaySessionListener {
            override fun onDebugLog(message: String) {
                forwarded += message
            }
        })
        try {
            ShadowLog.clear()
            val listener = getField(controller, "sessionListener") as AirPlaySessionListener
            listener.onDebugLog("airplay event rx POST /feedback cseq=1 body=0")
            listener.onDebugLog("TRACE airplay event rsp status=200")

            assertEquals(
                listOf(
                    "airplay event rx POST /feedback cseq=1 body=0",
                    "TRACE airplay event rsp status=200",
                ),
                forwarded,
            )
            val logs = ShadowLog.getLogsForTag(IphoneCarPlayConfiguration.TAG)
            assertFalse(
                "sessionListener.onDebugLog must not re-log non-TRACE lines at Log.INFO",
                logs.any { it.type == Log.INFO && it.msg.contains("airplay event rx POST /feedback") },
            )
            assertTrue(
                "TRACE lines should be logged at Log.VERBOSE",
                logs.any { it.type == Log.VERBOSE && it.msg == "TRACE airplay event rsp status=200" },
            )
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun manualReconnectIphoneStartsWirelessImmediatelyEvenWhenAutoRestartsZero() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val controller = wirelessController(maxAutomaticWirelessRestarts = 0) {
            statuses += it.javaClass.simpleName
        }
        setField(controller, "mfiSession", MfiSession(mock(MfiAuthenticator::class.java), null))
        try {
            val startedAtNanos = System.nanoTime()
            controller.reconnectIphone()
            awaitStatusCount(statuses, "StartingHotspot", 1, timeoutMillis = 2_000)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)
            assertTrue("manual reconnectIphone() took ${elapsedMs}ms", elapsedMs < 2_000)

            // Automatic recovery remains blocked when maxAutomaticWirelessRestarts == 0.
            awaitStatusCount(statuses, "Failed", 1, timeoutMillis = 2_000)
            controller.javaClass.getDeclaredMethod("restartWireless")
                .apply { isAccessible = true }
                .invoke(controller)
            Thread.sleep(250)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, synchronized(statuses) { statuses.count { it == "StartingHotspot" } })
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun replacingType130TunnelClosesPreviousWithoutStoppingLocationOrFailingSession() {
        val locationStops = AtomicInteger(0)
        val locationProvider = object : Iap2LocationProvider {
            override fun start(): Boolean = true
            override fun stop() {
                locationStops.incrementAndGet()
            }

            override fun latestNmea(): String? = null
        }
        val statuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val controller = wirelessController(locationProvider = locationProvider) {
            statuses += it
        }
        val mfiAuth = mock(MfiAuthenticator::class.java).apply {
            `when`(certificateType).thenReturn(MfiCertificateType.MFI)
            `when`(readCertificate(anyInt())).thenReturn(ByteArray(16) { 1 })
        }
        setField(controller, "mfiSession", MfiSession(mfiAuth, null))
        setField(
            controller,
            "wirelessRuntimeIdentification",
            Iap2IdentificationConfig(
                name = "test",
                modelIdentifier = "test",
                manufacturer = "test",
                serialNumber = "test",
                firmwareVersion = "1",
                hardwareVersion = "1",
                wireless = Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "DiPlay"),
            ),
        )
        setField(
            controller,
            "wirelessAirPlayEndpoint",
            Iap2WirelessCarPlayEndpoint(
                ssid = "DiPlay",
                passphrase = "password123",
                channel = 36,
                security = Iap2WirelessSecurity.WPA_WPA2,
                ipAddresses = listOf("192.168.49.1"),
                airPlayPort = 7000,
                deviceIdentifier = "dev-1",
                publicKey = "abcd",
                sourceVersion = "1.0",
            ),
        )
        val stream1 = NegotiatingTunnelStream()
        val stream2 = NegotiatingTunnelStream()
        try {
            val startTunnel = controller.javaClass.getDeclaredMethod(
                "startWirelessTunnelControl",
                BlockingDuplexByteStream::class.java,
            ).apply { isAccessible = true }

            assertTrue(startTunnel.invoke(controller, stream1) as Boolean)
            assertTrue("tunnel #1 must reach authenticated control loop", stream1.awaitAuthenticated(2_000))
            val firstChannel = getNullableField(controller, "wirelessTunnelChannel")
            assertNotNull(firstChannel)

            assertTrue(startTunnel.invoke(controller, stream2) as Boolean)
            assertTrue("replaced tunnel stream must close immediately", stream1.awaitClosed(2_000))
            assertTrue("tunnel #2 must reach authenticated control loop", stream2.awaitAuthenticated(2_000))

            assertEquals(0, locationStops.get())
            assertFalse(
                "superseded tunnel must not fail the controller: $statuses",
                synchronized(statuses) { statuses.any { it is CarPlayStatus.Failed } },
            )
            assertNotNull(getNullableField(controller, "wirelessTunnelChannel"))

            // Closing the active tunnel #2 drains tunnelExecutor (proving both #1 and #2 finished)
            // and stops locationProvider exactly once (for #2, never for superseded #1).
            stream2.close()
            assertTrue(stream2.awaitClosed(2_000))
            val tunnelExecutor = getField(controller, "tunnelExecutor") as ExecutorService
            val flushed2 = CountDownLatch(1)
            tunnelExecutor.execute { flushed2.countDown() }
            assertTrue(flushed2.await(2, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, locationStops.get())
            assertNull(getNullableField(controller, "wirelessTunnelChannel"))
        } finally {
            stream1.close()
            stream2.close()
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private class NegotiatingTunnelStream : BlockingDuplexByteStream {
        private val closed = AtomicBoolean(false)
        private val closeLatch = CountDownLatch(1)
        private val authenticatedLatch = CountDownLatch(1)
        private val lock = Object()
        private val peer = Iap2LinkEngine(
            Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2, zeroAcknowledgements = true),
        ).apply { start(wiredInitiator = false, nowMillis = 1L) }
        private val rxQueue = ArrayDeque<ByteArray>()
        private var sentStartId = false
        private var sentAuthSuccess = false

        init {
            drainPeerOutput()
        }

        override fun send(data: ByteArray) {
            synchronized(lock) {
                if (closed.get()) return
                val now = System.nanoTime() / 1_000_000L
                peer.feed(data, now)
                while (true) {
                    when (val event = peer.pollEvent()) {
                        null -> break
                        is Iap2LinkEngine.Event.Writable -> {
                            if (event.value && !sentStartId) {
                                sentStartId = true
                                peer.sendSession(
                                    Iap2LinkEngine.CONTROL_SESSION_ID,
                                    Iap2Frame(0x1d00, ByteArray(0)).encodedFrame(),
                                    now,
                                )
                            }
                        }
                        is Iap2LinkEngine.Event.Control -> {
                            if (event.bytes.size >= 6) {
                                val msgId = ((event.bytes[4].toInt() and 0xff) shl 8) or
                                    (event.bytes[5].toInt() and 0xff)
                                if (msgId == 0x1d01 && !sentAuthSuccess) {
                                    sentAuthSuccess = true
                                    peer.sendSession(
                                        Iap2LinkEngine.CONTROL_SESSION_ID,
                                        Iap2Frame(0x1d02, ByteArray(0)).encodedFrame(),
                                        now,
                                    )
                                    peer.sendSession(
                                        Iap2LinkEngine.CONTROL_SESSION_ID,
                                        Iap2Frame(0xaa05, ByteArray(0)).encodedFrame(),
                                        now,
                                    )
                                } else if (msgId in setOf(0x5000, 0x5200, 0xae00, 0x4157, 0x4154)) {
                                    authenticatedLatch.countDown()
                                }
                            }
                        }
                        else -> Unit
                    }
                }
                drainPeerOutput()
                lock.notifyAll()
            }
        }

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            synchronized(lock) {
                if (rxQueue.isEmpty() && !closed.get()) {
                    lock.wait(timeoutMillis)
                }
                if (rxQueue.isNotEmpty()) return rxQueue.removeFirst()
                return if (closed.get()) ByteArray(0) else null
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                synchronized(lock) { lock.notifyAll() }
                closeLatch.countDown()
            }
        }

        fun awaitAuthenticated(timeoutMillis: Long): Boolean =
            authenticatedLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)

        fun awaitClosed(timeoutMillis: Long): Boolean = closeLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)

        private fun drainPeerOutput() {
            val out = peer.takeOutput()
            if (out.isNotEmpty()) rxQueue.addLast(out)
        }
    }

    private fun awaitStatusCount(
        statuses: List<String>,
        wanted: String,
        count: Int,
        timeoutMillis: Long,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (synchronized(statuses) { statuses.count { it == wanted } } >= count) return
            Thread.sleep(15)
        }
        fail("status $wanted x$count not seen within ${timeoutMillis}ms; got $statuses")
    }

    private fun wiredController(listener: AirPlaySessionListener) = CarPlayController(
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
        listener,
        object : AirPlayMediaHandler {},
        {},
    )

    private fun wirelessController(
        maxAutomaticWirelessRestarts: Int = 1,
        locationProvider: Iap2LocationProvider? = null,
        reportStatus: (CarPlayStatus) -> Unit,
    ) = CarPlayController(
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
            maxAutomaticWirelessRestarts = maxAutomaticWirelessRestarts,
        ),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity.generate(),
        PairingStore(),
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
        reportStatus,
        locationProvider = locationProvider,
    )

    private fun setField(controller: CarPlayController, name: String, value: Any?) {
        controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    }

    private fun getField(controller: CarPlayController, name: String): Any =
        controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(controller)

    private fun getNullableField(controller: CarPlayController, name: String): Any? =
        controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(controller)
}
