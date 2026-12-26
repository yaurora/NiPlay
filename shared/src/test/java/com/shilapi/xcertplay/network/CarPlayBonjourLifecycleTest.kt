package com.shilapi.xcertplay.network

import android.content.Context
import android.net.wifi.WifiManager
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayBonjourLifecycleTest {
    private lateinit var context: Context
    private lateinit var wifi: WifiManager
    private lateinit var lock: WifiManager.MulticastLock

    private val ipv4 = InetAddress.getByName("192.0.2.10")
    private val ipv6 = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1234").address, 7)
    private val identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test-pairing")

    private fun config(port: Int = 7000) = AirPlayConfig(
        deviceName = "DiPlay",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02",
        sourceVersion = "366.0",
        port = port,
        main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
    )

    @Before
    fun setUp() {
        context = mock(Context::class.java)
        wifi = mock(WifiManager::class.java)
        lock = mock(WifiManager.MulticastLock::class.java)
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.getSystemService(WifiManager::class.java)).thenReturn(wifi)
        `when`(wifi.createMulticastLock("carplay-bonjour")).thenReturn(lock)
        `when`(lock.isHeld).thenReturn(true)
    }

    @After
    fun clearPendingCloseThreads() {
        val pendingLock = CarPlayBonjour::class.java.getDeclaredField("pendingCloseLock")
            .apply { isAccessible = true }
            .get(null)!!
        @Suppress("UNCHECKED_CAST")
        val threads = CarPlayBonjour::class.java.getDeclaredField("pendingCloseThreads")
            .apply { isAccessible = true }
            .get(null) as MutableList<Thread>
        synchronized(pendingLock) { threads.clear() }
    }

    private class FakeMdnsBackend(
        private val onStart: (CarPlayMdnsRequest, CarPlayMdnsListener) -> Unit = { req, listener ->
            listener.onListeningReady(req.advertisedAddresses)
            listener.onPublished(req.advertisedAddresses)
        },
        private val onClose: () -> Unit = {},
    ) : CarPlayMdnsBackend {
        val lastRequest = AtomicReference<CarPlayMdnsRequest?>()
        val lastListener = AtomicReference<CarPlayMdnsListener?>()
        val startCount = java.util.concurrent.atomic.AtomicInteger(0)
        val closeCount = java.util.concurrent.atomic.AtomicInteger(0)

        override fun start(request: CarPlayMdnsRequest, listener: CarPlayMdnsListener) {
            startCount.incrementAndGet()
            lastRequest.set(request)
            lastListener.set(listener)
            onStart(request, listener)
        }

        override fun close() {
            closeCount.incrementAndGet()
            onClose()
        }
    }

    @Test
    fun earlyListeningReadyUnblocksStartGateAndEnablesDiscoveryProbingBeforeSlowAnnouncementFinishes() {
        val allowAnnounceFinish = CountDownLatch(1)
        val announceFinished = CountDownLatch(1)
        val backend = FakeMdnsBackend(
            onStart = { request, listener ->
                listener.onListeningReady(request.advertisedAddresses)
                assertTrue(allowAnnounceFinish.await(5, TimeUnit.SECONDS))
                listener.onPublished(request.advertisedAddresses)
                announceFinished.countDown()
            },
        )
        val events = CopyOnWriteArrayList<CarPlayBonjourEvent>()
        val resolvedLatch = CountDownLatch(1)
        val addedLatch = CountDownLatch(1)

        val bonjour = CarPlayBonjour(
            context = context,
            config = config(port = 7100),
            identity = identity,
            advertisedHost = ipv6.hostAddress,
            useInterfaceMdns = true,
            onEvent = { event ->
                events.add(event)
                if (event is CarPlayBonjourEvent.Discovery &&
                    event.stage == CarPlayBonjourEvent.Discovery.Stage.ADDED
                ) {
                    addedLatch.countDown()
                }
                if (event is CarPlayBonjourEvent.Resolved) resolvedLatch.countDown()
            },
            additionalAddresses = listOf(ipv4),
            mdnsBackend = backend,
        )
        try {
            val readyCallbackCount = java.util.concurrent.atomic.AtomicInteger(0)
            val gateStartedAt = System.nanoTime()
            val gate = CarPlayBonjourStartGate(
                bonjour = bonjour,
                onListeningReady = { readyCallbackCount.incrementAndGet() },
            ).startAsync()

            // Must unblock 0x4301 immediately while slow announcement is still held.
            gate.awaitReady(1_000L)
            val gateElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - gateStartedAt)
            assertTrue("0x4301 gate must unblock promptly before announcement completes ($gateElapsedMs ms)",
                gateElapsedMs < 500L)
            assertEquals(1, readyCallbackCount.get())
            assertFalse("announcement should still be running asynchronously",
                announceFinished.await(50, TimeUnit.MILLISECONDS))
            assertTrue(bonjour.diagnosticSnapshot().contains("mdnsFamilies=IPv6,IPv4"))

            val req = backend.lastRequest.get()
            assertNotNull(req)
            assertEquals("_airplay._tcp", req!!.serviceType)
            assertEquals("_carplay-ctrl._tcp", req.browseServiceType)
            assertEquals("DiPlay", req.serviceName)
            assertEquals("carplay-020000000002", req.hostName)
            assertEquals(7100, req.port)
            assertEquals(listOf(ipv6, ipv4), req.advertisedAddresses)

            // Discovery must already work while announcement is still pending.
            val listener = backend.lastListener.get()!!
            listener.onServiceAdded("iPhone")
            listener.onServiceResolved(
                CarPlayMdnsResolvedService(
                    serviceName = "iPhone",
                    registryAddress = ipv4,
                    addresses = listOf(InetAddress.getByName("192.0.2.25")),
                    port = 7000,
                    bluetoothId = "AA:BB:CC:DD:EE:FF",
                ),
            )
            assertTrue("ADDED discovery event must be emitted promptly", addedLatch.await(2, TimeUnit.SECONDS))
            assertTrue("Resolved event must be emitted before announcement completes",
                resolvedLatch.await(2, TimeUnit.SECONDS))
            assertTrue(events.any {
                it is CarPlayBonjourEvent.Resolved &&
                    it.endpoint.host == "192.0.2.25" &&
                    it.endpoint.port == 7000 &&
                    it.endpoint.bluetoothId == "AA:BB:CC:DD:EE:FF"
            })

            allowAnnounceFinish.countDown()
            assertTrue(announceFinished.await(2, TimeUnit.SECONDS))
        } finally {
            allowAnnounceFinish.countDown()
            bonjour.close()
        }
    }

    @Test
    fun fakeBackendDiscoveryProbesPeerAndHandlesMismatchInvalidPortAndRemovalRetry() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val probeServer = ServerSocket(0, 2, loopback)
        val serverThread = Thread {
            repeat(2) {
                runCatching {
                    probeServer.accept().use { socket ->
                        socket.getInputStream().read(ByteArray(1024))
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        socket.getOutputStream().flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val backend = FakeMdnsBackend()
        val events = CopyOnWriteArrayList<CarPlayBonjourEvent>()
        val firstProbeLatch = CountDownLatch(1)
        val secondProbeLatch = CountDownLatch(2)
        val mismatchLatch = CountDownLatch(1)
        val invalidPortLatch = CountDownLatch(1)
        val bonjour = CarPlayBonjour(
            context = context,
            config = config(port = 7100),
            identity = identity,
            // Advertise IPv6 only so sourceAddressFor(loopback IPv4) is null and loopback TCP probe succeeds.
            advertisedHost = ipv6.hostAddress,
            useInterfaceMdns = true,
            onEvent = { event ->
                events.add(event)
                when (event) {
                    is CarPlayBonjourEvent.Probed -> {
                        firstProbeLatch.countDown()
                        secondProbeLatch.countDown()
                    }
                    is CarPlayBonjourEvent.Discovery -> when (event.stage) {
                        CarPlayBonjourEvent.Discovery.Stage.NO_MATCHING_ADDRESS -> mismatchLatch.countDown()
                        CarPlayBonjourEvent.Discovery.Stage.INVALID_PORT -> invalidPortLatch.countDown()
                        else -> Unit
                    }
                    else -> Unit
                }
            },
            mdnsBackend = backend,
        )
        try {
            bonjour.start()
            val listener = backend.lastListener.get()!!

            // Mismatched address family and invalid port must produce diagnostics without probing.
            listener.onServiceResolved(
                CarPlayMdnsResolvedService("iPhone", ipv4, listOf(ipv6), probeServer.localPort, null),
            )
            listener.onServiceResolved(
                CarPlayMdnsResolvedService("iPhone", ipv4, listOf(loopback), 0, null),
            )
            assertTrue(mismatchLatch.await(2, TimeUnit.SECONDS))
            assertTrue(invalidPortLatch.await(2, TimeUnit.SECONDS))

            // Valid IPv4 service resolves and probes to HTTP 200; duplicate is suppressed.
            val validService = CarPlayMdnsResolvedService("iPhone", ipv4, listOf(loopback), probeServer.localPort, "BT-1")
            listener.onServiceResolved(validService)
            listener.onServiceResolved(validService)
            assertTrue(firstProbeLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, events.count { it is CarPlayBonjourEvent.Probed && it.statusLine == "HTTP/1.1 200 OK" })

            // After onServiceRemoved, re-announcing the same endpoint probes again.
            listener.onServiceRemoved("iPhone")
            listener.onServiceResolved(validService)
            assertTrue(secondProbeLatch.await(2, TimeUnit.SECONDS))
            assertEquals(2, events.count { it is CarPlayBonjourEvent.Probed && it.statusLine == "HTTP/1.1 200 OK" })
            assertTrue(bonjour.diagnosticSnapshot().contains("connectProbe2xx=2"))
        } finally {
            bonjour.close()
            runCatching { probeServer.close() }
            serverThread.join(2_000)
        }
    }

    @Test
    fun startupFailurePropagatesThroughStartGateWithoutSignalingReadyAndReleasesMulticastLock() {
        val readyCalled = AtomicBoolean(false)
        val backend = FakeMdnsBackend(
            onStart = { _, _ -> throw IOException("multicast socket bind failed") },
        )
        val bonjour = CarPlayBonjour(
            context = context,
            config = config(),
            identity = identity,
            advertisedHost = ipv4.hostAddress,
            useInterfaceMdns = true,
            mdnsBackend = backend,
        )
        val gate = CarPlayBonjourStartGate(
            bonjour = bonjour,
            onListeningReady = { readyCalled.set(true) },
        ).startAsync()

        val error = assertThrows(IOException::class.java) {
            gate.awaitReady(2_000L)
        }
        assertEquals("multicast socket bind failed", error.message)
        assertFalse("onListeningReady must never fire on startup failure", readyCalled.get())
        assertTrue(bonjour.diagnosticSnapshot().contains("mdnsFamilies=none"))
        verify(lock).release()
    }

    @Test
    fun slowBackendCloseReturnsPromptlySuppressesLateCallbacksAndAllowsCleanRestart() {
        val closeEntered = CountDownLatch(1)
        val allowFirstClose = CountDownLatch(1)
        val firstCloseCompleted = CountDownLatch(1)
        val firstBackend = FakeMdnsBackend(
            onClose = {
                closeEntered.countDown()
                allowFirstClose.await(5, TimeUnit.SECONDS)
                firstCloseCompleted.countDown()
            },
        )
        val firstEvents = CopyOnWriteArrayList<CarPlayBonjourEvent>()
        val first = CarPlayBonjour(
            context = context,
            config = config(port = 7000),
            identity = identity,
            advertisedHost = ipv4.hostAddress,
            useInterfaceMdns = true,
            onEvent = firstEvents::add,
            mdnsBackend = firstBackend,
        )
        first.start()
        val staleListener = firstBackend.lastListener.get()!!

        val closeStartedAt = System.nanoTime()
        first.close()
        val closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStartedAt)
        assertTrue("close() must not block caller on slow backend teardown ($closeElapsedMs ms)",
            closeElapsedMs < 200L)
        assertTrue("async backend close worker must start promptly",
            closeEntered.await(1, TimeUnit.SECONDS))
        assertFalse("simulated 5s close should still be blocked in background",
            firstCloseCompleted.await(50, TimeUnit.MILLISECONDS))

        // Late callbacks arriving from stale backend must be dropped completely.
        staleListener.onServiceAdded("stale-phone")
        staleListener.onServiceResolved(
            CarPlayMdnsResolvedService(
                serviceName = "stale-phone",
                registryAddress = ipv4,
                addresses = listOf(InetAddress.getByName("192.0.2.50")),
                port = 7000,
                bluetoothId = null,
            ),
        )
        staleListener.onServiceRemoved("stale-phone")
        Thread.sleep(50)
        assertTrue("stale backend callbacks must not emit any events after close()", firstEvents.isEmpty())

        // Fresh reconnect instance on a new port must start cleanly within bounded drain (not 5 s).
        val secondBackend = FakeMdnsBackend()
        val secondEvents = CopyOnWriteArrayList<CarPlayBonjourEvent>()
        val secondResolvedLatch = CountDownLatch(1)
        val second = CarPlayBonjour(
            context = context,
            config = config(port = 7001),
            identity = identity,
            advertisedHost = ipv4.hostAddress,
            useInterfaceMdns = true,
            onEvent = { event ->
                secondEvents.add(event)
                if (event is CarPlayBonjourEvent.Resolved) secondResolvedLatch.countDown()
            },
            mdnsBackend = secondBackend,
        )
        try {
            val restartStartedAt = System.nanoTime()
            second.start()
            val restartElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restartStartedAt)
            assertTrue("fresh restart must not stall for the full 5s old close ($restartElapsedMs ms)",
                restartElapsedMs < 3_000L)
            assertEquals(7001, secondBackend.lastRequest.get()?.port)

            secondBackend.lastListener.get()!!.onServiceResolved(
                CarPlayMdnsResolvedService(
                    serviceName = "new-phone",
                    registryAddress = ipv4,
                    addresses = listOf(InetAddress.getByName("192.0.2.60")),
                    port = 7002,
                    bluetoothId = "11:22:33:44:55:66",
                ),
            )
            assertTrue("new session must deliver discovery events cleanly",
                secondResolvedLatch.await(2, TimeUnit.SECONDS))
            assertTrue(secondEvents.any {
                it is CarPlayBonjourEvent.Resolved && it.endpoint.port == 7002 && it.endpoint.serviceName == "new-phone"
            })
            assertTrue("first session must still have received zero late events", firstEvents.isEmpty())
        } finally {
            allowFirstClose.countDown()
            second.close()
            assertTrue("background close thread should finish cleanly once unblocked",
                firstCloseCompleted.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun closeDuringPendingDrainInterruptsStartWithoutStartingNewBackend() {
        val closeEntered = CountDownLatch(1)
        val allowFirstClose = CountDownLatch(1)
        val firstBackend = FakeMdnsBackend(
            onClose = {
                closeEntered.countDown()
                allowFirstClose.await(5, TimeUnit.SECONDS)
            },
        )
        val first = CarPlayBonjour(
            context = context,
            config = config(port = 7000),
            identity = identity,
            advertisedHost = ipv4.hostAddress,
            useInterfaceMdns = true,
            mdnsBackend = firstBackend,
        )
        first.start()
        first.close()
        assertTrue(closeEntered.await(1, TimeUnit.SECONDS))

        val secondBackend = FakeMdnsBackend()
        val second = CarPlayBonjour(
            context = context,
            config = config(port = 7001),
            identity = identity,
            advertisedHost = ipv4.hostAddress,
            useInterfaceMdns = true,
            mdnsBackend = secondBackend,
        )
        val startThread = Thread { second.start() }.apply { start() }
        Thread.sleep(100)
        assertTrue("second.start() should be draining first's pending close", startThread.isAlive)

        val closeStartedAt = System.nanoTime()
        second.close()
        val closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStartedAt)
        assertTrue("close() must return immediately ($closeElapsedMs ms)", closeElapsedMs < 200L)

        startThread.join(1_000)
        assertFalse("closing second must interrupt its pending drain promptly", startThread.isAlive)
        assertEquals("cancelled start must not invoke backend.start()", 0, secondBackend.startCount.get())
        allowFirstClose.countDown()
    }

    @Test
    fun customBackendWithNsdModeFailsLoudly() {
        assertThrows(IllegalArgumentException::class.java) {
            CarPlayBonjour(
                context = context,
                config = config(),
                identity = identity,
                advertisedHost = ipv4.hostAddress,
                useInterfaceMdns = false,
                mdnsBackend = FakeMdnsBackend(),
            )
        }
    }

    @Test
    fun startGateDoesNotInvokeOnStartedWhenCancelledBeforeListeningReady() {
        val startEntered = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val onReadyCalled = AtomicBoolean(false)
        val onStartedCalled = AtomicBoolean(false)
        val backend = FakeMdnsBackend(
            onStart = { _, _ ->
                startEntered.countDown()
                runCatching { allowReturn.await(3, TimeUnit.SECONDS) }
            },
        )
        val bonjour = CarPlayBonjour(
            context = context,
            config = config(),
            identity = identity,
            advertisedHost = ipv4.hostAddress,
            useInterfaceMdns = true,
            mdnsBackend = backend,
        )
        val gate = CarPlayBonjourStartGate(
            bonjour = bonjour,
            onListeningReady = { onReadyCalled.set(true) },
            onStarted = { onStartedCalled.set(true) },
        ).startAsync()

        assertTrue(startEntered.await(2, TimeUnit.SECONDS))
        bonjour.close()
        allowReturn.countDown()
        gate.awaitReady(2_000L)
        assertFalse("cancelled start must not invoke onListeningReady", onReadyCalled.get())
        assertFalse("cancelled start must not invoke onStarted", onStartedCalled.get())
    }
}
