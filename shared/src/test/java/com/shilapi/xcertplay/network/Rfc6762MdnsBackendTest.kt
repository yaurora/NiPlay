package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Rfc6762MdnsBackendTest {
    private val ipv4 = InetAddress.getByName("192.168.49.1") as Inet4Address
    private val ipv6 = Inet6Address.getByAddress(
        null,
        InetAddress.getByName("fe80::1234").address,
        7,
    )
    private val config = AirPlayConfig(
        deviceName = "DiPlay",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02",
        sourceVersion = "366.0",
        port = 7000,
        main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
        model = "LIVI",
    )
    private val identity = AirPlayIdentity(
        privateKey = ByteArray(32),
        publicKey = ByteArray(32) { i -> (i + 1).toByte() },
        pairingId = "pairing-1",
    )

    private fun sampleRequest(
        addresses: List<InetAddress>,
        port: Int = 7000,
    ): CarPlayMdnsRequest = CarPlayMdnsRequest(
        serviceType = "_airplay._tcp",
        browseServiceType = "_carplay-ctrl._tcp",
        serviceName = config.deviceName,
        hostName = "carplay-${config.deviceId.replace(":", "")}",
        port = port,
        txtRecords = CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
        advertisedAddresses = addresses,
    )

    private data class SentDatagram(
        val payload: ByteArray,
        val destinationAddress: InetAddress,
        val destinationPort: Int,
    ) {
        fun decoded(): DnsMessage = Rfc6762DnsCodec.decode(payload)
    }

    private class FakeMdnsTransport(
        override val localAddress: InetAddress,
        override val multicastPort: Int = Rfc6762DnsCodec.MDNS_PORT,
        private val onSend: ((ByteArray, InetAddress, Int) -> Unit)? = null,
        private val onClose: (() -> Unit)? = null,
    ) : MdnsSocketTransport {
        override val multicastGroup: InetAddress = if (localAddress is Inet6Address) {
            Inet6Address.getByAddress(null, Rfc6762DnsCodec.MDNS_IPV6_GROUP_BYTES, localAddress.scopeId)
        } else {
            InetAddress.getByAddress(Rfc6762DnsCodec.MDNS_IPV4_GROUP_BYTES)
        }
        override val networkInterface: NetworkInterface? = null

        val sent = CopyOnWriteArrayList<SentDatagram>()
        val closed = AtomicBoolean(false)
        private val incoming = LinkedBlockingQueue<Any>()
        private val sentSignals = CopyOnWriteArrayList<() -> Unit>()

        fun injectIncoming(
            payload: ByteArray,
            sourceAddress: InetAddress,
            sourcePort: Int = multicastPort,
        ) {
            incoming.offer(MdnsReceivedPacket(payload.copyOf(), payload.size, sourceAddress, sourcePort))
        }

        fun awaitSentCount(expected: Int, timeoutMillis: Long = 2_000L): Boolean {
            if (sent.size >= expected) return true
            val latch = CountDownLatch(1)
            val callback = {
                if (sent.size >= expected) latch.countDown()
            }
            sentSignals.add(callback)
            if (sent.size >= expected) return true
            return try {
                latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
            } finally {
                sentSignals.remove(callback)
            }
        }

        override fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int) {
            onSend?.invoke(payload, destinationAddress, destinationPort)
            sent.add(SentDatagram(payload.copyOf(), destinationAddress, destinationPort))
            for (cb in sentSignals) cb()
        }

        override fun receive(buffer: ByteArray): MdnsReceivedPacket? {
            while (!closed.get()) {
                val item = try {
                    incoming.take()
                } catch (_: InterruptedException) {
                    return null
                }
                if (item === POISON) return null
                val packet = item as MdnsReceivedPacket
                val copyLen = minOf(packet.length, buffer.size)
                System.arraycopy(packet.data, 0, buffer, 0, copyLen)
                return MdnsReceivedPacket(buffer, copyLen, packet.sourceAddress, packet.sourcePort)
            }
            return null
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                incoming.offer(POISON)
                onClose?.invoke()
            }
        }

        private companion object {
            val POISON = Any()
        }
    }

    @Test
    fun singleStackStartupAnnouncesImmediatelySignalsReadyFastAndSendsRepeatBurst() {
        val transport = FakeMdnsTransport(ipv4)
        val readyLatch = CountDownLatch(1)
        val publishedLatch = CountDownLatch(1)
        val readyAddresses = AtomicReference<List<InetAddress>?>()
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
            },
            announceRepeatDelaysMillis = listOf(40L, 40L),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            val startedAt = System.nanoTime()
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                        readyAddresses.set(publishedAddresses)
                        readyLatch.countDown()
                    }

                    override fun onPublished(publishedAddresses: List<InetAddress>) {
                        publishedLatch.countDown()
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("start() must finish well below 100 ms (took $elapsedMs ms)", elapsedMs < 200L)
            assertTrue(readyLatch.await(100, TimeUnit.MILLISECONDS))
            assertEquals(listOf(ipv4), readyAddresses.get())

            // Initial announcement + browse query must ALREADY be sent before start() returned.
            assertTrue("initial announcement + browse must be sent immediately", transport.sent.size >= 2)
            val initialMessages = transport.sent.take(2).map { it.decoded() }
            val initialAnnouncement = initialMessages.single { it.isResponse }
            val initialBrowse = initialMessages.single { !it.isResponse }
            assertEquals(
                CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
                (initialAnnouncement.answers.single { it.type == Rfc6762DnsCodec.TYPE_TXT }.rdata as DnsRdata.Txt)
                    .toProperties(),
            )
            assertEquals(
                DnsName(listOf("_carplay-ctrl", "_tcp", "local")),
                initialBrowse.questions.single().name,
            )

            assertTrue("onPublished should fire after repeat burst", publishedLatch.await(2, TimeUnit.SECONDS))
            // 1 initial + 2 repeats, each sends announcement + browse = 6 packets total.
            assertEquals(6, transport.sent.size)
        } finally {
            backend.close()
        }

        // close() must have sent a TTL=0 goodbye packet before closing socket.
        val goodbye = transport.sent.last().decoded()
        assertTrue(goodbye.isResponse)
        assertTrue(goodbye.answers.isNotEmpty())
        assertTrue("all goodbye records must have TTL=0", goodbye.answers.all { it.ttl == 0L })
        assertTrue(transport.closed.get())
    }

    @Test
    fun dualStackOpensConcurrentlyAndRespondsToIpv4AndIpv6QueriesInstantly() {
        val openBarrier = CountDownLatch(2)
        val v6Transport = FakeMdnsTransport(ipv6)
        val v4Transport = FakeMdnsTransport(ipv4)
        val readyAddresses = AtomicReference<List<InetAddress>?>()
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport {
                    openBarrier.countDown()
                    assertTrue("dual-stack transports must open concurrently", openBarrier.await(2, TimeUnit.SECONDS))
                    return if (localAddress is Inet6Address) v6Transport else v4Transport
                }
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            backend.start(
                sampleRequest(listOf(ipv6, ipv4)),
                object : CarPlayMdnsListener {
                    override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                        readyAddresses.set(publishedAddresses)
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            assertEquals(listOf(ipv6, ipv4), readyAddresses.get())

            // 1. QM query on IPv4 -> multicast response on 224.0.0.251:5353 with PTR + SRV/TXT/A/AAAA
            val qmPeer = InetAddress.getByName("192.168.49.2")
            val ptrQueryWire = Rfc6762DnsCodec.encode(
                DnsMessage(
                    flags = Rfc6762DnsCodec.QUERY_FLAGS,
                    questions = listOf(
                        DnsQuestion(DnsName(listOf("_AIRPLAY", "_TCP", "LOCAL")), Rfc6762DnsCodec.TYPE_PTR),
                    ),
                ),
            )
            val beforeV4 = v4Transport.sent.size
            v4Transport.injectIncoming(ptrQueryWire, qmPeer, Rfc6762DnsCodec.MDNS_PORT)
            assertTrue(v4Transport.awaitSentCount(beforeV4 + 1))
            val qmReply = v4Transport.sent[beforeV4]
            assertEquals(v4Transport.multicastGroup, qmReply.destinationAddress)
            assertEquals(Rfc6762DnsCodec.MDNS_PORT, qmReply.destinationPort)
            val qmMsg = qmReply.decoded()
            assertEquals(Rfc6762DnsCodec.TYPE_PTR, qmMsg.answers.single().type)
            assertEquals(
                setOf(
                    Rfc6762DnsCodec.TYPE_SRV,
                    Rfc6762DnsCodec.TYPE_TXT,
                    Rfc6762DnsCodec.TYPE_A,
                    Rfc6762DnsCodec.TYPE_AAAA,
                ),
                qmMsg.additional.map { it.type }.toSet(),
            )

            // 2. QU query on IPv6 -> unicast response directly to peer IPv6 address
            val quPeer = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::99").address, 7)
            val quQueryWire = Rfc6762DnsCodec.encode(
                DnsMessage(
                    flags = Rfc6762DnsCodec.QUERY_FLAGS,
                    questions = listOf(
                        DnsQuestion(
                            DnsName(listOf("carplay-020000000002", "local")),
                            Rfc6762DnsCodec.TYPE_AAAA,
                            unicastResponse = true,
                        ),
                    ),
                ),
            )
            val beforeV6 = v6Transport.sent.size
            v6Transport.injectIncoming(quQueryWire, quPeer, Rfc6762DnsCodec.MDNS_PORT)
            assertTrue(v6Transport.awaitSentCount(beforeV6 + 1))
            val quReply = v6Transport.sent[beforeV6]
            assertEquals(quPeer, quReply.destinationAddress)
            assertEquals(Rfc6762DnsCodec.MDNS_PORT, quReply.destinationPort)
            assertArrayEquals(
                ipv6.address,
                (quReply.decoded().answers.single().rdata as DnsRdata.Aaaa).address.address,
            )

            // 3. Legacy unicast query from non-5353 port echoes query ID and caps TTL <= 10s
            val legacyWire = Rfc6762DnsCodec.encode(
                DnsMessage(
                    id = 0x4242,
                    flags = Rfc6762DnsCodec.QUERY_FLAGS,
                    questions = listOf(
                        DnsQuestion(DnsName(listOf("carplay-020000000002", "local")), Rfc6762DnsCodec.TYPE_A),
                    ),
                ),
            )
            val beforeLegacy = v4Transport.sent.size
            v4Transport.injectIncoming(legacyWire, qmPeer, 54321)
            assertTrue(v4Transport.awaitSentCount(beforeLegacy + 1))
            val legacyReply = v4Transport.sent[beforeLegacy]
            assertEquals(qmPeer, legacyReply.destinationAddress)
            assertEquals(54321, legacyReply.destinationPort)
            val legacyMsg = legacyReply.decoded()
            assertEquals(0x4242, legacyMsg.id)
            assertTrue(legacyMsg.answers.all { !it.cacheFlush && it.ttl in 1L..10L })
        } finally {
            backend.close()
        }
        assertTrue(v6Transport.closed.get())
        assertTrue(v4Transport.closed.get())
    }

    @Test
    fun carPlayCtrlDiscoveryResolvesSingleAndSplitPacketsPreservesIpv6ScopeAndHandlesGoodbye() {
        val v6Transport = FakeMdnsTransport(ipv6)
        val v4Transport = FakeMdnsTransport(ipv4)
        val added = CopyOnWriteArrayList<String>()
        val resolved = CopyOnWriteArrayList<CarPlayMdnsResolvedService>()
        val removed = CopyOnWriteArrayList<String>()
        val v6ResolvedLatch = CountDownLatch(1)
        val v4ResolvedLatch = CountDownLatch(1)
        val v4CacheFlushLatch = CountDownLatch(2)
        val removedLatch = CountDownLatch(1)
        val reAddedLatch = CountDownLatch(2)

        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport =
                    if (localAddress is Inet6Address) v6Transport else v4Transport
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            backend.start(
                sampleRequest(listOf(ipv6, ipv4)),
                object : CarPlayMdnsListener {
                    override fun onServiceAdded(serviceName: String) {
                        added.add(serviceName)
                        if (serviceName == "iPhone-v4") reAddedLatch.countDown()
                    }

                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) {
                        resolved.add(service)
                        if (service.serviceName == "iPhone-v6") v6ResolvedLatch.countDown()
                        if (service.serviceName == "iPhone-v4") {
                            v4ResolvedLatch.countDown()
                            v4CacheFlushLatch.countDown()
                        }
                    }

                    override fun onServiceRemoved(serviceName: String) {
                        removed.add(serviceName)
                        if (serviceName == "iPhone-v4") removedLatch.countDown()
                    }
                },
            )

            // 1. Single-packet IPv6 peer announcement must preserve scopeId = 7 from receiving transport.
            val ctrlType = DnsName(listOf("_carplay-ctrl", "_tcp", "local"))
            val v6Instance = DnsName(listOf("iPhone-v6", "_carplay-ctrl", "_tcp", "local"))
            val v6Host = DnsName(listOf("iphone-v6", "local"))
            val peerLinkLocal = InetAddress.getByName("fe80::55") as Inet6Address
            val singlePacket = Rfc6762DnsCodec.encode(
                DnsMessage(
                    flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                    answers = listOf(
                        DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 4500L, rdata = DnsRdata.Ptr(v6Instance)),
                    ),
                    additional = listOf(
                        DnsRecord(v6Instance, Rfc6762DnsCodec.TYPE_SRV, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.Srv(0, 0, 7000, v6Host)),
                        DnsRecord(v6Instance, Rfc6762DnsCodec.TYPE_TXT, cacheFlush = true, ttl = 4500L,
                            rdata = DnsRdata.Txt.fromMap(mapOf("id" to "AA:BB:CC:DD:EE:FF"))),
                        DnsRecord(v6Host, Rfc6762DnsCodec.TYPE_AAAA, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.Aaaa(peerLinkLocal)),
                    ),
                ),
            )
            v6Transport.injectIncoming(singlePacket, peerLinkLocal)
            assertTrue(v6ResolvedLatch.await(2, TimeUnit.SECONDS))
            val resolvedV6 = resolved.first { it.serviceName == "iPhone-v6" }
            assertEquals(ipv6, resolvedV6.registryAddress)
            assertEquals(7000, resolvedV6.port)
            assertEquals("AA:BB:CC:DD:EE:FF", resolvedV6.bluetoothId)
            val scopedAddr = resolvedV6.addresses.single() as Inet6Address
            assertEquals("resolved link-local IPv6 must inherit receiving interface scopeId", 7, scopedAddr.scopeId)
            assertArrayEquals(peerLinkLocal.address, scopedAddr.address)

            // 2. Multi-packet split discovery on IPv4: PTR -> SRV+TXT -> A -> cacheFlush update -> TTL=0 goodbye -> re-add
            val v4Instance = DnsName(listOf("iPhone-v4", "_carplay-ctrl", "_tcp", "local"))
            val v4Host = DnsName(listOf("iphone-v4", "local"))
            val peerV4A = InetAddress.getByName("192.168.49.25") as Inet4Address
            val beforeSplitSends = v4Transport.sent.size

            // Packet 1: PTR only -> should fire onServiceAdded and send SRV/TXT query
            v4Transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                        answers = listOf(
                            DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 4500L, rdata = DnsRdata.Ptr(v4Instance)),
                        ),
                    ),
                ),
                peerV4A,
            )
            assertTrue("PTR without SRV should trigger follow-up instance query",
                v4Transport.awaitSentCount(beforeSplitSends + 1))
            val srvQuery = v4Transport.sent[beforeSplitSends].decoded()
            assertFalse(srvQuery.isResponse)
            assertTrue(srvQuery.questions.any { it.name.equalsIgnoreCase(v4Instance) && it.qType == Rfc6762DnsCodec.TYPE_SRV })

            // Packet 2: SRV + TXT (uppercase ID key) -> should trigger A/AAAA host query
            val beforeHostQuery = v4Transport.sent.size
            v4Transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                        answers = listOf(
                            DnsRecord(v4Instance, Rfc6762DnsCodec.TYPE_SRV, cacheFlush = true, ttl = 120L,
                                rdata = DnsRdata.Srv(0, 0, 7001, v4Host)),
                            DnsRecord(v4Instance, Rfc6762DnsCodec.TYPE_TXT, cacheFlush = true, ttl = 4500L,
                                rdata = DnsRdata.Txt.fromMap(mapOf("ID" to "11:22:33:44:55:66"))),
                        ),
                    ),
                ),
                peerV4A,
            )
            assertTrue("SRV without A/AAAA should trigger follow-up host address query",
                v4Transport.awaitSentCount(beforeHostQuery + 1))
            val hostQuery = v4Transport.sent[beforeHostQuery].decoded()
            assertTrue(hostQuery.questions.any { it.name.equalsIgnoreCase(v4Host) && it.qType == Rfc6762DnsCodec.TYPE_A })

            // Packet 3: A record completes resolution
            v4Transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                        answers = listOf(
                            DnsRecord(v4Host, Rfc6762DnsCodec.TYPE_A, cacheFlush = true, ttl = 120L,
                                rdata = DnsRdata.A(peerV4A)),
                        ),
                    ),
                ),
                peerV4A,
            )
            assertTrue(v4ResolvedLatch.await(2, TimeUnit.SECONDS))
            val firstV4 = resolved.first { it.serviceName == "iPhone-v4" }
            assertEquals(listOf(peerV4A), firstV4.addresses)
            assertEquals(7001, firstV4.port)
            assertEquals("11:22:33:44:55:66", firstV4.bluetoothId)

            // Packet 4: cache-flush RRSet with two A records replaces prior single IP without losing either record
            val peerV4B = InetAddress.getByName("192.168.49.26") as Inet4Address
            val peerV4C = InetAddress.getByName("192.168.49.27") as Inet4Address
            v4Transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                        answers = listOf(
                            DnsRecord(v4Host, Rfc6762DnsCodec.TYPE_A, cacheFlush = true, ttl = 120L, rdata = DnsRdata.A(peerV4B)),
                            DnsRecord(v4Host, Rfc6762DnsCodec.TYPE_A, cacheFlush = true, ttl = 120L, rdata = DnsRdata.A(peerV4C)),
                        ),
                    ),
                ),
                peerV4B,
            )
            assertTrue(v4CacheFlushLatch.await(2, TimeUnit.SECONDS))
            val flushedV4 = resolved.last { it.serviceName == "iPhone-v4" }
            assertEquals(setOf(peerV4B, peerV4C), flushedV4.addresses.toSet())

            // Packet 5: TTL=0 goodbye PTR removes instance
            v4Transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                        answers = listOf(
                            DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 0L, rdata = DnsRdata.Ptr(v4Instance)),
                        ),
                    ),
                ),
                peerV4B,
            )
            assertTrue(removedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("iPhone-v4"), removed)

            // Packet 6: Fresh PTR after goodbye triggers onServiceAdded again
            v4Transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                        answers = listOf(
                            DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 4500L, rdata = DnsRdata.Ptr(v4Instance)),
                        ),
                    ),
                ),
                peerV4B,
            )
            assertTrue(reAddedLatch.await(2, TimeUnit.SECONDS))
        } finally {
            backend.close()
        }
    }

    @Test
    fun malformedIncomingPacketsAreDroppedWithoutBreakingReceiveLoop() {
        val transport = FakeMdnsTransport(ipv4)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            val peer = InetAddress.getByName("192.168.49.99")
            val sentBefore = transport.sent.size

            // Inject truncated, self-looping, huge-count, and non-zero rcode packets.
            transport.injectIncoming(byteArrayOf(1, 2, 3), peer)
            transport.injectIncoming(
                byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0xC0.toByte(), 0x0C, 0, 12, 0, 1),
                peer,
            )
            transport.injectIncoming(
                byteArrayOf(0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0, 0, 0, 0),
                peer,
            )
            transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = 0x0003, // NXDOMAIN rcode != 0 -> must ignore per RFC 6762 §18.11
                        questions = listOf(DnsQuestion(DnsName(listOf("_airplay", "_tcp", "local")), Rfc6762DnsCodec.TYPE_PTR)),
                    ),
                ),
                peer,
            )

            // Valid query immediately following malformed barrage must still be answered.
            transport.injectIncoming(
                Rfc6762DnsCodec.encode(
                    DnsMessage(
                        flags = Rfc6762DnsCodec.QUERY_FLAGS,
                        questions = listOf(DnsQuestion(DnsName(listOf("_airplay", "_tcp", "local")), Rfc6762DnsCodec.TYPE_PTR)),
                    ),
                ),
                peer,
            )
            assertTrue(transport.awaitSentCount(sentBefore + 1))
            assertEquals(sentBefore + 1, transport.sent.size)
            assertEquals(Rfc6762DnsCodec.TYPE_PTR, transport.sent.last().decoded().answers.single().type)
        } finally {
            backend.close()
        }
    }

    @Test
    fun partialBindFailureAndCloseDuringOpenCleanUpWithoutSignalingReady() {
        val v6Transport = FakeMdnsTransport(ipv6)
        val readyCalled = AtomicBoolean(false)
        val failingBackend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport =
                    if (localAddress is Inet6Address) v6Transport else throw IOException("bind failed")
            },
        )
        val error = assertThrows(IOException::class.java) {
            failingBackend.start(
                sampleRequest(listOf(ipv6, ipv4)),
                object : CarPlayMdnsListener {
                    override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                        readyCalled.set(true)
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
        }
        assertEquals("bind failed", error.message)
        assertFalse(readyCalled.get())
        assertTrue("already opened sibling transport must be closed on failure", v6Transport.closed.get())

        // Close racing with non-interruptible transport open must close late transport and clear interrupt.
        val openEntered = CountDownLatch(1)
        val releaseOpen = AtomicBoolean(false)
        val lateTransport = FakeMdnsTransport(ipv4)
        val raceReadyCalled = AtomicBoolean(false)
        val raceBackend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport {
                    openEntered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (!releaseOpen.get() && System.nanoTime() < deadline) {
                        Thread.yield()
                    }
                    return lateTransport
                }
            },
        )
        val startThread = Thread {
            raceBackend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                        raceReadyCalled.set(true)
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            assertFalse("close-induced interrupt flag must not leak", Thread.currentThread().isInterrupted)
        }.apply { start() }

        assertTrue(openEntered.await(2, TimeUnit.SECONDS))
        raceBackend.close()
        releaseOpen.set(true)
        startThread.join(3_000)
        assertFalse(startThread.isAlive)
        assertFalse(raceReadyCalled.get())
        assertTrue("late transport must be closed on rollback", lateTransport.closed.get())
    }

    @Test
    fun reportsAsyncPublishFailureWhenAllAnnouncementSendsFail() {
        val failedAddress = AtomicReference<InetAddress?>()
        val failedError = AtomicReference<Throwable?>()
        val failedLatch = CountDownLatch(1)
        val transport = FakeMdnsTransport(
            localAddress = ipv4,
            onSend = { _, _, _ -> throw IOException("network unreachable") },
        )
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
            },
            announceRepeatDelaysMillis = listOf(10L),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onPublishFailed(address: InetAddress, error: Throwable) {
                        failedAddress.set(address)
                        failedError.set(error)
                        failedLatch.countDown()
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            assertTrue(failedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(ipv4, failedAddress.get())
            assertTrue(failedError.get() is IOException)
        } finally {
            backend.close()
        }
    }

    @Test
    fun rapidStartStopCyclesLeaveZeroLeakedThreadsAndClosePromptly() {
        val beforeCount = activeMdnsThreadCount()
        repeat(20) {
            val transport = FakeMdnsTransport(ipv4)
            val backend = Rfc6762MdnsBackend(
                transportFactory = object : MdnsTransportFactory {
                    override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
                },
                announceRepeatDelaysMillis = listOf(250L, 1_000L),
                browseRefreshInitialDelayMillis = 2_000L,
            )
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            val closeStart = System.nanoTime()
            backend.close()
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart)
            assertTrue("close() must be nearly instantaneous ($closeMs ms)", closeMs < 200L)
            assertTrue(transport.closed.get())
        }
        val afterCount = activeMdnsThreadCount()
        assertEquals("rapid start/stop cycles must not leak mDNS worker threads", beforeCount, afterCount)
    }

    @Test
    fun realUdpLoopbackRoundTripRespondsToQueriesAndSendsAnnouncementAndGoodbye() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        val peerSocket = DatagramSocket(0, loopback).apply { soTimeout = 2_000 }
        val responderSocket = DatagramSocket(0, loopback)
        val transport = object : MdnsSocketTransport {
            override val localAddress: InetAddress = loopback
            override val multicastGroup: InetAddress = loopback
            override val multicastPort: Int = peerSocket.localPort
            override val networkInterface: NetworkInterface? = null
            private val closed = AtomicBoolean(false)

            override fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int) {
                responderSocket.send(DatagramPacket(payload, payload.size, destinationAddress, destinationPort))
            }

            override fun receive(buffer: ByteArray): MdnsReceivedPacket? {
                val packet = DatagramPacket(buffer, buffer.size)
                return try {
                    responderSocket.receive(packet)
                    MdnsReceivedPacket(buffer, packet.length, packet.address, packet.port)
                } catch (_: IOException) {
                    if (closed.get()) null else throw IOException("receive failed")
                }
            }

            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    responderSocket.close()
                }
            }
        }

        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            backend.start(
                sampleRequest(listOf(loopback)),
                object : CarPlayMdnsListener {
                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )

            // Receive initial announcement + browse query sent to peerSocket over real UDP.
            val rxBuf = ByteArray(4096)
            val initialMsgs = mutableListOf<DnsMessage>()
            repeat(2) {
                val p = DatagramPacket(rxBuf, rxBuf.size)
                peerSocket.receive(p)
                initialMsgs.add(Rfc6762DnsCodec.decode(rxBuf, p.length))
            }
            assertTrue(initialMsgs.any { it.isResponse && it.answers.any { r -> r.type == Rfc6762DnsCodec.TYPE_TXT } })
            assertTrue(initialMsgs.any { !it.isResponse && it.questions.any { q -> q.name.labels.first() == "_carplay-ctrl" } })

            // Send a real UDP query from peerSocket to responderSocket and verify immediate response!
            val queryWire = Rfc6762DnsCodec.encode(
                DnsMessage(
                    flags = Rfc6762DnsCodec.QUERY_FLAGS,
                    questions = listOf(
                        DnsQuestion(DnsName(listOf("_airplay", "_tcp", "local")), Rfc6762DnsCodec.TYPE_PTR, unicastResponse = true),
                    ),
                ),
            )
            peerSocket.send(DatagramPacket(queryWire, queryWire.size, loopback, responderSocket.localPort))
            val replyPkt = DatagramPacket(rxBuf, rxBuf.size)
            peerSocket.receive(replyPkt)
            val reply = Rfc6762DnsCodec.decode(rxBuf, replyPkt.length)
            assertTrue(reply.isResponse)
            assertEquals(Rfc6762DnsCodec.TYPE_PTR, reply.answers.single().type)
            assertEquals(
                CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
                (reply.additional.single { it.type == Rfc6762DnsCodec.TYPE_TXT }.rdata as DnsRdata.Txt).toProperties(),
            )

            // Close must transmit TTL=0 goodbye over real UDP before closing socket.
            backend.close()
            val goodbyePkt = DatagramPacket(rxBuf, rxBuf.size)
            peerSocket.receive(goodbyePkt)
            val goodbye = Rfc6762DnsCodec.decode(rxBuf, goodbyePkt.length)
            assertTrue(goodbye.isResponse)
            assertTrue(goodbye.answers.isNotEmpty() && goodbye.answers.all { it.ttl == 0L })
        } finally {
            backend.close()
            peerSocket.close()
            assertTrue(responderSocket.isClosed)
        }
    }

    @Test
    fun peerAnnouncingOnlyOppositeFamilyTriggersMatchingFamilyFollowUpQuery() {
        val v4Transport = FakeMdnsTransport(ipv4)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = v4Transport
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            val sentBefore = v4Transport.sent.size
            val ctrlType = DnsName(listOf("_carplay-ctrl", "_tcp", "local"))
            val instance = DnsName(listOf("iPhone-dual", "_carplay-ctrl", "_tcp", "local"))
            val host = DnsName(listOf("iphone-dual", "local"))
            val peerV6 = InetAddress.getByName("fe80::88") as Inet6Address
            val wire = Rfc6762DnsCodec.encode(
                DnsMessage(
                    flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                    answers = listOf(
                        DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 4500L, rdata = DnsRdata.Ptr(instance)),
                    ),
                    additional = listOf(
                        DnsRecord(instance, Rfc6762DnsCodec.TYPE_SRV, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.Srv(0, 0, 7000, host)),
                        DnsRecord(host, Rfc6762DnsCodec.TYPE_AAAA, cacheFlush = true, ttl = 120L,
                            rdata = DnsRdata.Aaaa(peerV6)),
                    ),
                ),
            )
            v4Transport.injectIncoming(wire, InetAddress.getByName("192.168.49.88"))
            assertTrue(v4Transport.awaitSentCount(sentBefore + 1))
            val followUp = v4Transport.sent[sentBefore].decoded()
            assertFalse(followUp.isResponse)
            assertEquals(listOf(Rfc6762DnsCodec.TYPE_A), followUp.questions.map { it.qType })
            assertEquals(host, followUp.questions.single().name)
        } finally {
            backend.close()
        }
    }

    @Test
    fun exceptionFromOnListeningReadyCleansUpTransportAndThreads() {
        val beforeCount = activeMdnsThreadCount()
        val transport = FakeMdnsTransport(ipv4)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
            },
            announceRepeatDelaysMillis = listOf(250L),
            browseRefreshInitialDelayMillis = 2_000L,
        )
        assertThrows(IllegalStateException::class.java) {
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                        throw IllegalStateException("listener boom")
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
        }
        assertTrue("transport must be closed if onListeningReady throws", transport.closed.get())
        assertEquals("receive threads must be joined on rollback", beforeCount, activeMdnsThreadCount())
    }

    private fun activeMdnsThreadCount(): Int {
        val threads = Thread.getAllStackTraces().keys
        return threads.count { it.isAlive && it.name.startsWith("carplay-mdns-") }
    }
}
