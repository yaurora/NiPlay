package com.shilapi.xcertplay.network

import java.io.IOException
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayMdnsBackendTest {
    private val ipv4 = InetAddress.getByName("192.0.2.10") as Inet4Address
    private val ipv6 = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1234").address, 7)

    private fun sampleRequest(
        addresses: List<InetAddress>,
        port: Int = 7000,
    ): CarPlayMdnsRequest = CarPlayMdnsRequest(
        serviceType = "_airplay._tcp",
        browseServiceType = "_carplay-ctrl._tcp",
        serviceName = "DiPlay",
        hostName = "carplay-020000000002",
        port = port,
        txtRecords = mapOf("deviceid" to "02:00:00:00:00:02", "flags" to "0x4"),
        advertisedAddresses = addresses,
    )

    private class TestTransport(
        override val localAddress: InetAddress,
        private val onSend: ((ByteArray, InetAddress, Int) -> Unit)? = null,
        private val onClose: (() -> Unit)? = null,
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
        private val incoming = LinkedBlockingQueue<Any>()

        fun inject(payload: ByteArray, source: InetAddress) {
            incoming.offer(MdnsReceivedPacket(payload.copyOf(), payload.size, source, multicastPort))
        }

        override fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int) {
            onSend?.invoke(payload, destinationAddress, destinationPort)
            sent.add(payload.copyOf())
        }

        override fun receive(buffer: ByteArray): MdnsReceivedPacket? {
            while (!closed.get()) {
                val next = try {
                    incoming.take()
                } catch (_: InterruptedException) {
                    return null
                }
                if (next === END) return null
                val packet = next as MdnsReceivedPacket
                val len = minOf(packet.length, buffer.size)
                System.arraycopy(packet.data, 0, buffer, 0, len)
                return MdnsReceivedPacket(buffer, len, packet.sourceAddress, packet.sourcePort)
            }
            return null
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                incoming.offer(END)
                onClose?.invoke()
            }
        }

        private companion object {
            val END = Any()
        }
    }

    @Test
    fun rfc6762BackendStartsDualStackAddressesConcurrentlyWhileSignalingEarlyReadiness() {
        val openBarrier = CountDownLatch(2)
        val allowRepeatFinish = CountDownLatch(1)
        val repeatReached = CountDownLatch(1)
        val openedAddresses = CopyOnWriteArrayList<InetAddress>()
        val v6SendCount = java.util.concurrent.atomic.AtomicInteger(0)

        val transportV6 = TestTransport(
            localAddress = ipv6,
            onSend = { _, _, _ ->
                // Initial burst sends announcement (#1) and browse (#2); hold repeat (#3) to prove async completion.
                if (v6SendCount.incrementAndGet() == 3) {
                    repeatReached.countDown()
                    assertTrue(allowRepeatFinish.await(5, TimeUnit.SECONDS))
                }
            },
        )
        val transportV4 = TestTransport(localAddress = ipv4)

        val readyAddresses = AtomicReference<List<InetAddress>?>()
        val readyLatch = CountDownLatch(1)
        val publishedLatch = CountDownLatch(1)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport {
                    openedAddresses.add(localAddress)
                    openBarrier.countDown()
                    assertTrue(
                        "dual-stack transport opens must run in parallel",
                        openBarrier.await(2, TimeUnit.SECONDS),
                    )
                    return if (localAddress is Inet6Address) transportV6 else transportV4
                }
            },
            announceRepeatDelaysMillis = listOf(10L),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            val startedAt = System.nanoTime()
            backend.start(
                sampleRequest(listOf(ipv6, ipv4)),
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
            val startElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue(
                "start() must return promptly without waiting for repeat announcements ($startElapsedMs ms)",
                startElapsedMs < 200L,
            )
            assertTrue("onListeningReady must fire before start() returns", readyLatch.await(100, TimeUnit.MILLISECONDS))
            assertEquals("published address order must stay deterministic", listOf(ipv6, ipv4), readyAddresses.get())
            assertTrue("repeat burst should start asynchronously", repeatReached.await(2, TimeUnit.SECONDS))
            assertFalse("repeat announcement burst should remain pending while held", publishedLatch.await(30, TimeUnit.MILLISECONDS))

            val openedV6 = openedAddresses.filterIsInstance<Inet6Address>().single()
            assertEquals(7, openedV6.scopeId)
            assertTrue(transportV6.sent.size >= 2)
            assertTrue(transportV4.sent.size >= 2)

            allowRepeatFinish.countDown()
            assertTrue("onPublished must fire once repeat burst completes", publishedLatch.await(2, TimeUnit.SECONDS))
        } finally {
            allowRepeatFinish.countDown()
            backend.close()
        }
        assertTrue(transportV6.closed.get())
        assertTrue(transportV4.closed.get())
    }

    @Test
    fun rfc6762BackendDualStackBindFailureCleansUpSiblingWithoutSignalingReady() {
        val transportV6 = TestTransport(ipv6)
        val readyCalled = AtomicBoolean(false)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport =
                    if (localAddress is Inet6Address) transportV6 else throw IOException("bind failed")
            },
        )
        val error = assertThrows(IOException::class.java) {
            backend.start(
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
        assertFalse("onListeningReady must not fire on startup failure", readyCalled.get())
        assertTrue(transportV6.closed.get())
    }

    @Test
    fun rfc6762BackendCloseDuringInFlightOpenCleansUpLateInstanceWithoutSignalingReady() {
        val openEntered = CountDownLatch(1)
        val allowOpenReturn = CountDownLatch(1)
        val lateTransport = TestTransport(ipv4)
        val readyCalled = AtomicBoolean(false)
        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport {
                    openEntered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (System.nanoTime() < deadline) {
                        try {
                            if (allowOpenReturn.await(100, TimeUnit.MILLISECONDS)) break
                        } catch (_: InterruptedException) {
                            // Simulate non-interruptible MulticastSocket creation returning after close().
                        }
                    }
                    return lateTransport
                }
            },
        )
        val startThread = Thread {
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                        readyCalled.set(true)
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            assertFalse("close()-induced interrupt flag must not leak on return", Thread.currentThread().isInterrupted)
        }.apply { start() }

        assertTrue(openEntered.await(2, TimeUnit.SECONDS))
        backend.close()
        allowOpenReturn.countDown()
        startThread.join(3_000)
        assertFalse("start thread must finish cleanly", startThread.isAlive)
        assertFalse("onListeningReady must not fire if closed mid-start", readyCalled.get())
        assertTrue(lateTransport.closed.get())
        assertTrue("cancelled transport must not send announcements", lateTransport.sent.isEmpty())
    }

    @Test
    fun rfc6762BackendCloseDuringNonInterruptibleOpenStillJoinsRollbackClose() {
        val openEntered = CountDownLatch(1)
        val releaseOpen = AtomicBoolean(false)
        val closeDone = AtomicBoolean(false)
        val lateTransport = TestTransport(
            localAddress = ipv4,
            onClose = {
                Thread.sleep(30)
                closeDone.set(true)
            },
        )

        val backend = Rfc6762MdnsBackend(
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
            backend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
        }.apply { start() }

        assertTrue(openEntered.await(2, TimeUnit.SECONDS))
        backend.close()
        releaseOpen.set(true)
        startThread.join(3_000)
        assertFalse(startThread.isAlive)
        assertTrue("rollback close must complete even when interrupt flag was still set", closeDone.get())
    }

    @Test
    fun rfc6762BackendReportsRegistryAddressAndSuppressesCallbacksAfterClose() {
        val transport = TestTransport(ipv4)
        val added = CopyOnWriteArrayList<String>()
        val resolved = CopyOnWriteArrayList<CarPlayMdnsResolvedService>()
        val removed = CopyOnWriteArrayList<String>()
        val resolvedLatch = CountDownLatch(1)
        val removedLatch = CountDownLatch(1)

        val backend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = transport
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )
        backend.start(
            sampleRequest(listOf(ipv4)),
            object : CarPlayMdnsListener {
                override fun onServiceAdded(serviceName: String) {
                    added.add(serviceName)
                }

                override fun onServiceResolved(service: CarPlayMdnsResolvedService) {
                    resolved.add(service)
                    resolvedLatch.countDown()
                }

                override fun onServiceRemoved(serviceName: String) {
                    removed.add(serviceName)
                    removedLatch.countDown()
                }
            },
        )

        val peerIp = InetAddress.getByName("192.0.2.20") as Inet4Address
        val ctrlType = DnsName(listOf("_carplay-ctrl", "_tcp", "local"))
        val instance = DnsName(listOf("iPhone", "_carplay-ctrl", "_tcp", "local"))
        val host = DnsName(listOf("iphone", "local"))
        val announceWire = Rfc6762DnsCodec.encode(
            DnsMessage(
                flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                answers = listOf(
                    DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 4500L, rdata = DnsRdata.Ptr(instance)),
                ),
                additional = listOf(
                    DnsRecord(instance, Rfc6762DnsCodec.TYPE_SRV, cacheFlush = true, ttl = 120L,
                        rdata = DnsRdata.Srv(0, 0, 7000, host)),
                    DnsRecord(instance, Rfc6762DnsCodec.TYPE_TXT, cacheFlush = true, ttl = 4500L,
                        rdata = DnsRdata.Txt.fromMap(mapOf("id" to "AA:BB:CC:DD:EE:FF"))),
                    DnsRecord(host, Rfc6762DnsCodec.TYPE_A, cacheFlush = true, ttl = 120L,
                        rdata = DnsRdata.A(peerIp)),
                ),
            ),
        )
        val goodbyeWire = Rfc6762DnsCodec.encode(
            DnsMessage(
                flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                answers = listOf(
                    DnsRecord(ctrlType, Rfc6762DnsCodec.TYPE_PTR, ttl = 0L, rdata = DnsRdata.Ptr(instance)),
                ),
            ),
        )

        transport.inject(announceWire, peerIp)
        assertTrue(resolvedLatch.await(2, TimeUnit.SECONDS))
        transport.inject(goodbyeWire, peerIp)
        assertTrue(removedLatch.await(2, TimeUnit.SECONDS))

        assertEquals(listOf("iPhone"), added)
        assertEquals(1, resolved.size)
        assertEquals(ipv4, resolved.single().registryAddress)
        assertEquals(listOf(peerIp), resolved.single().addresses)
        assertEquals(7000, resolved.single().port)
        assertEquals("AA:BB:CC:DD:EE:FF", resolved.single().bluetoothId)
        assertEquals(listOf("iPhone"), removed)

        backend.close()
        assertTrue(transport.closed.get())

        // Late packets arriving after close() must not produce callbacks.
        transport.inject(announceWire, peerIp)
        Thread.sleep(50)
        assertEquals(1, added.size)
        assertEquals(1, resolved.size)
        assertEquals(1, removed.size)
    }

    @Test
    fun rfc6762BackendReportsAsyncPublishFailureAndWakesInFlightAnnouncerOnClose() {
        val publishError = AtomicReference<Throwable?>()
        val publishErrorLatch = CountDownLatch(1)
        val failingTransport = TestTransport(
            localAddress = ipv4,
            onSend = { _, _, _ -> throw IOException("announce failed") },
        )

        val failingBackend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = failingTransport
            },
            announceRepeatDelaysMillis = listOf(10L),
            browseRefreshInitialDelayMillis = 0L,
        )
        try {
            failingBackend.start(
                sampleRequest(listOf(ipv4)),
                object : CarPlayMdnsListener {
                    override fun onPublishFailed(address: InetAddress, error: Throwable) {
                        publishError.set(error)
                        publishErrorLatch.countDown()
                    }

                    override fun onServiceAdded(serviceName: String) = Unit
                    override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                    override fun onServiceRemoved(serviceName: String) = Unit
                },
            )
            assertTrue(publishErrorLatch.await(2, TimeUnit.SECONDS))
            assertTrue(publishError.get() is IOException)
        } finally {
            failingBackend.close()
        }

        // Long repeat delay must wake immediately on close() rather than sleeping 10 seconds.
        val slowTransport = TestTransport(ipv4)
        val slowBackend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = slowTransport
            },
            announceRepeatDelaysMillis = listOf(10_000L),
            browseRefreshInitialDelayMillis = 0L,
        )
        slowBackend.start(
            sampleRequest(listOf(ipv4)),
            object : CarPlayMdnsListener {
                override fun onServiceAdded(serviceName: String) = Unit
                override fun onServiceResolved(service: CarPlayMdnsResolvedService) = Unit
                override fun onServiceRemoved(serviceName: String) = Unit
            },
        )
        val closeStart = System.nanoTime()
        slowBackend.close()
        val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart)
        assertTrue("close() must wake sleeping announcer immediately ($closeMs ms)", closeMs < 300L)
        assertTrue(slowTransport.closed.get())
    }
}
