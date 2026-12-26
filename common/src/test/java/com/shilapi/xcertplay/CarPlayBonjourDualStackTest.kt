package com.shilapi.xcertplay

import android.content.Context
import android.net.wifi.WifiManager
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.network.CarPlayBonjour
import com.shilapi.xcertplay.network.CarPlayBonjourEvent
import com.shilapi.xcertplay.network.CarPlayMdnsBackend
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.network.DnsMessage
import com.shilapi.xcertplay.network.DnsName
import com.shilapi.xcertplay.network.DnsRdata
import com.shilapi.xcertplay.network.DnsRecord
import com.shilapi.xcertplay.network.MdnsReceivedPacket
import com.shilapi.xcertplay.network.MdnsSocketTransport
import com.shilapi.xcertplay.network.MdnsTransportFactory
import com.shilapi.xcertplay.network.Rfc6762DnsCodec
import com.shilapi.xcertplay.network.Rfc6762MdnsBackend
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayBonjourDualStackTest {
    private val context = mock(Context::class.java)
    private val wifi = mock(WifiManager::class.java)
    private val lock = mock(WifiManager.MulticastLock::class.java)
    private val ipv4 = InetAddress.getByName("192.0.2.10") as Inet4Address
    private val ipv6 = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1234").address, 7)
    private val config = AirPlayConfig(deviceName = "DiPlay", deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02", sourceVersion = "366.0",
        main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720))
    private val identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test-pairing")

    private fun setup() {
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.getSystemService(WifiManager::class.java)).thenReturn(wifi)
        `when`(wifi.createMulticastLock("carplay-bonjour")).thenReturn(lock)
        `when`(lock.isHeld).thenReturn(true)
    }

    private class FakeTransport(
        override val localAddress: InetAddress,
    ) : MdnsSocketTransport {
        override val multicastGroup: InetAddress = if (localAddress is Inet6Address) {
            Inet6Address.getByAddress(null, Rfc6762DnsCodec.MDNS_IPV6_GROUP_BYTES, localAddress.scopeId)
        } else {
            InetAddress.getByAddress(Rfc6762DnsCodec.MDNS_IPV4_GROUP_BYTES)
        }
        override val multicastPort: Int = Rfc6762DnsCodec.MDNS_PORT
        override val networkInterface: NetworkInterface? = null

        val sent = CopyOnWriteArrayList<ByteArray>()
        val closed = AtomicBoolean(false)
        val closeLatch = CountDownLatch(1)
        private val incoming = LinkedBlockingQueue<Any>()

        fun inject(payload: ByteArray, source: InetAddress) {
            incoming.offer(MdnsReceivedPacket(payload.copyOf(), payload.size, source, multicastPort))
        }

        override fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int) {
            sent.add(payload.copyOf())
        }

        override fun receive(buffer: ByteArray): MdnsReceivedPacket? {
            while (!closed.get()) {
                val item = try {
                    incoming.take()
                } catch (_: InterruptedException) {
                    return null
                }
                if (item === POISON) return null
                val pkt = item as MdnsReceivedPacket
                val len = minOf(pkt.length, buffer.size)
                System.arraycopy(pkt.data, 0, buffer, 0, len)
                return MdnsReceivedPacket(buffer, len, pkt.sourceAddress, pkt.sourcePort)
            }
            return null
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                incoming.offer(POISON)
                closeLatch.countDown()
            }
        }

        private companion object {
            val POISON = Any()
        }
    }

    @Test fun dualStackAnnouncementsEncodeLocalHostNameAndPreserveIpv6ScopeForBothFamilies() {
        setup()
        val received = CopyOnWriteArrayList<InetAddress>()
        val transports = CopyOnWriteArrayList<FakeTransport>()
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport {
                    received.add(localAddress)
                    return FakeTransport(localAddress).also { transports.add(it) }
                }
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        CarPlayBonjour(context, config, identity, ipv4.hostAddress, true,
            additionalAddresses = listOf(ipv6), mdnsBackend = backend).use { it.start() }
        assertEquals(setOf(ipv4, ipv6), received.toSet())
        assertEquals(ipv6.scopeId, received.filterIsInstance<Inet6Address>().single().scopeId)
        for (transport in transports) {
            val announcement = transport.sent.map { Rfc6762DnsCodec.decode(it) }.first { it.isResponse }
            val srv = announcement.answers.single { it.type == Rfc6762DnsCodec.TYPE_SRV }.rdata as DnsRdata.Srv
            assertEquals(listOf("carplay-020000000002", "local"), srv.target.labels)
        }
    }

    @Test fun publishesAndBrowsesBothFamiliesAndClosesBothTransports() {
        setup()
        val v4 = FakeTransport(ipv4)
        val v6 = FakeTransport(ipv6)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = when (localAddress) {
                    ipv6 -> v6
                    ipv4 -> v4
                    else -> error("Unexpected address: $localAddress")
                }
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        val bonjour = CarPlayBonjour(context, config, identity, ipv6.hostAddress, true,
            additionalAddresses = listOf(ipv4), mdnsBackend = backend)
        bonjour.start()
        assertTrue(bonjour.diagnosticSnapshot().contains("mdnsFamilies=IPv6,IPv4"))
        listOf(v6, v4).forEach { transport ->
            val messages = transport.sent.map { Rfc6762DnsCodec.decode(it) }
            assertTrue(messages.any { !it.isResponse && it.questions.any { q -> q.name.labels.first() == "_carplay-ctrl" } })
            assertTrue(messages.any { it.isResponse && it.answers.any { r -> r.type == Rfc6762DnsCodec.TYPE_PTR } })
        }
        bonjour.close()
        bonjour.close()
        assertTrue(v6.closeLatch.await(2, TimeUnit.SECONDS))
        assertTrue(v4.closeLatch.await(2, TimeUnit.SECONDS))
        assertTrue(Rfc6762DnsCodec.decode(v6.sent.last()).answers.all { it.ttl == 0L })
        assertTrue(Rfc6762DnsCodec.decode(v4.sent.last()).answers.all { it.ttl == 0L })
        verify(lock).release()
    }

    @Test fun registryAddressControlsFamilyWhenPeerAnnouncesBothFamilies() {
        setup()
        val v4Transport = FakeTransport(ipv4)
        val resolved = CountDownLatch(1)
        val resolvedEndpoint = CopyOnWriteArrayList<CarPlayBonjourEvent.Resolved>()
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = v4Transport
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        CarPlayBonjour(
            context, config, identity, ipv4.hostAddress, true,
            onEvent = {
                if (it is CarPlayBonjourEvent.Resolved) {
                    resolvedEndpoint.add(it)
                    resolved.countDown()
                }
            },
            mdnsBackend = backend,
        ).use { bonjour ->
            bonjour.start()
            val peerV4 = InetAddress.getByName("192.0.2.20") as Inet4Address
            val peerV6 = InetAddress.getByName("fe80::20") as Inet6Address
            val ctrlType = DnsName(listOf("_carplay-ctrl", "_tcp", "local"))
            val instance = DnsName(listOf("test-phone", "_carplay-ctrl", "_tcp", "local"))
            val host = DnsName(listOf("test-phone", "local"))
            val wire = Rfc6762DnsCodec.encode(
                DnsMessage(
                    flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                    answers = listOf(
                        DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 4500L, rdata = DnsRdata.Ptr(instance)),
                    ),
                    additional = listOf(
                        DnsRecord(instance, Rfc6762DnsCodec.TYPE_SRV, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.Srv(0, 0, 7000, host)),
                        // Place IPv6 before IPv4 to prove CarPlayBonjour filters by IPv4 registryAddress.
                        DnsRecord(host, Rfc6762DnsCodec.TYPE_AAAA, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.Aaaa(peerV6)),
                        DnsRecord(host, Rfc6762DnsCodec.TYPE_A, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.A(peerV4)),
                    ),
                ),
            )
            v4Transport.inject(wire, peerV4)
            assertTrue(resolved.await(2, TimeUnit.SECONDS))
            assertEquals("192.0.2.20", resolvedEndpoint.single().endpoint.host)
        }
    }

    @Test fun dualLanThenSingleP2pThenDualLanServesAirPlayInfo() {
        val controller = Robolectric.buildService(CarPlayVpnService::class.java).create()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        var activeSessions = 0
        try {
            val service = controller.get()
            for (extras in listOf(listOf(InetAddress.getByName("127.0.0.1")), emptyList(),
                                  listOf(InetAddress.getByName("127.0.0.1")))) {
                assertEquals(CarPlayVpnService.AttachResult.Started, service.attachWireless(
                    InetAddress.getByName("::1"), config.copy(port = 0), identity, PairingStore(), null,
                    object : AirPlaySessionListener {
                        override fun onDebugLog(message: String) { events.add(message) }
                        override fun onSessionActive(session: com.shilapi.xcertplay.airplay.AirPlaySession) { activeSessions++ }
                    }, object : AirPlayMediaHandler {}, extras))
                for (address in listOf(InetAddress.getByName("::1")) + extras) {
                    java.net.Socket(address, service.boundPort()!!).use { socket ->
                        socket.soTimeout = 3000
                        socket.getOutputStream().write("GET /info HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
                        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        assertEquals("HTTP/1.1 200 OK", input.readLine())
                        var length = 0
                        while (true) {
                            val line = input.readLine()
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:")) length = line.substringAfter(':').trim().toInt()
                        }
                        val body = CharArray(length)
                        var offset = 0
                        while (offset < length) { val read = input.read(body, offset, length - offset); assertTrue(read > 0); offset += read }
                        assertTrue(String(body).startsWith("bplist00"))
                    }
                }
                assertTrue(service.isAttached())
                service.detach()
            }
            assertEquals(0, activeSessions)
            assertEquals(5, events.count { it.startsWith("airplay rx GET /info") })
        } finally { controller.destroy() }
    }

    @Test fun probesSelectMatchingLocalFamilyAndApplyIpv6InterfaceScope() {
        setup()
        val bonjour = CarPlayBonjour(context, config, identity, ipv6.hostAddress, true,
            additionalAddresses = listOf(ipv4))
        fun invoke(name: String, target: InetAddress): InetAddress = ReflectionHelpers.callInstanceMethod(
            bonjour, name, ClassParameter.from(InetAddress::class.java, target))
        assertEquals(ipv4, invoke("sourceAddressFor", InetAddress.getByName("192.0.2.20")))
        assertEquals(ipv6, invoke("sourceAddressFor", InetAddress.getByName("fe80::20")))
        assertEquals(7, (invoke("applyLocalScope", InetAddress.getByName("fe80::20")) as Inet6Address).scopeId)
        bonjour.close()
    }

    @Test fun defaultSingleAddressPublicationUsesRfc6762BackendWithoutNsd() {
        setup()
        val defaultBonjour = CarPlayBonjour(context, config, identity, ipv6.hostAddress, true)
        val defaultBackend: CarPlayMdnsBackend = ReflectionHelpers.callInstanceMethod(
            defaultBonjour,
            "defaultInterfaceMdnsBackend",
        )
        assertTrue("default interface mDNS backend must be Rfc6762MdnsBackend", defaultBackend is Rfc6762MdnsBackend)
        defaultBonjour.close()

        val opened = CopyOnWriteArrayList<InetAddress>()
        val transport = FakeTransport(ipv6)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport {
                    opened.add(localAddress)
                    return transport
                }
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        CarPlayBonjour(context, config, identity, ipv6.hostAddress, true, mdnsBackend = backend).use {
            it.start()
            assertTrue(it.diagnosticSnapshot().contains("mdnsFamilies=IPv6"))
            assertTrue(transport.sent.size >= 2)
        }
        assertEquals(listOf(ipv6), opened)
        assertTrue(transport.closeLatch.await(2, TimeUnit.SECONDS))
        verify(context, never()).getSystemService(Context.NSD_SERVICE)
    }

    @Test fun serviceDetachesBothSamePortListenersOnAndroid10() {
        val controller = Robolectric.buildService(CarPlayVpnService::class.java).create()
        try {
            val service = controller.get()
            assertEquals(CarPlayVpnService.AttachResult.Started, service.attachWireless(
                InetAddress.getByName("::1"), config.copy(port = 0), identity, PairingStore(), null,
                object : AirPlaySessionListener {}, object : AirPlayMediaHandler {},
                listOf(InetAddress.getByName("127.0.0.1"))))
            val primary = ReflectionHelpers.getField<ServerSocket>(service, "serverSocket")
            val extra = ReflectionHelpers.getField<List<ServerSocket>>(service, "additionalServers").single()
            assertEquals(primary.localPort, extra.localPort)
            service.detach()
            assertTrue(primary.isClosed)
            assertTrue(extra.isClosed)
            assertFalse(service.isAttached())
            service.detach()
        } finally { controller.destroy() }
    }

    @Test fun secondTransportFailureCleansUpTheFirstAndMulticastLock() {
        setup()
        val first = FakeTransport(ipv6)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = when (localAddress) {
                    ipv6 -> first
                    ipv4 -> throw IOException("bind failed")
                    else -> error("Unexpected address: $localAddress")
                }
            },
        )
        val bonjour = CarPlayBonjour(context, config, identity, ipv6.hostAddress, true,
            additionalAddresses = listOf(ipv4), mdnsBackend = backend)
        assertThrows(IOException::class.java) { bonjour.start() }
        assertTrue(first.closed.get())
        verify(lock).release()
    }
}
