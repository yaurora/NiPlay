package com.shilapi.xcertplay.network

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One received mDNS UDP datagram along with its source address and port. */
class MdnsReceivedPacket(
    val data: ByteArray,
    val length: Int,
    val sourceAddress: InetAddress,
    val sourcePort: Int,
)

/**
 * Interface-bound multicast UDP transport seam for [Rfc6762MdnsBackend].
 *
 * Production uses [MulticastMdnsTransport]; unit tests inject deterministic in-memory or loopback
 * transports without requiring OS multicast routing.
 */
interface MdnsSocketTransport : Closeable {
    /** The local advertised address bound to this transport (retains IPv6 scopeId). */
    val localAddress: InetAddress

    /** Destination multicast group (`224.0.0.251` or `ff02::fb[%iface]`). */
    val multicastGroup: InetAddress

    /** Destination mDNS port (`5353` in production; ephemeral port in loopback tests). */
    val multicastPort: Int

    /** Underlying OS network interface when available (used to scope resolved link-local IPv6 peers). */
    val networkInterface: NetworkInterface?

    /** Transmits one UDP datagram to [destinationAddress]:[destinationPort]. */
    fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int)

    /**
     * Blocks until a matching-family UDP datagram arrives into [buffer], or returns `null` when
     * cleanly closed.
     */
    fun receive(buffer: ByteArray): MdnsReceivedPacket?
}

/** Factory opening one [MdnsSocketTransport] per advertised local address. */
interface MdnsTransportFactory {
    fun open(localAddress: InetAddress): MdnsSocketTransport
}

/** Default production [MdnsTransportFactory] backed by interface-scoped [MulticastSocket]s. */
class MulticastMdnsTransportFactory(
    private val port: Int = Rfc6762DnsCodec.MDNS_PORT,
) : MdnsTransportFactory {
    override fun open(localAddress: InetAddress): MdnsSocketTransport =
        MulticastMdnsTransport.open(localAddress, port)
}

/**
 * Interface-scoped [MulticastSocket] transport compatible with Android API 19 through modern
 * dual-stack Android releases.
 *
 * Binds wildcard port `5353` with `SO_REUSEADDR` (required on Linux/Android so incoming multicast
 * datagrams are delivered), pins outgoing multicast to the target [NetworkInterface] with
 * `TTL = 255` per RFC 6762 §11, and filters incoming packets by address family (and IPv6 scopeId)
 * so concurrent IPv4 and IPv6 sockets never cross-deliver traffic.
 */
internal class MulticastMdnsTransport private constructor(
    override val localAddress: InetAddress,
    override val multicastGroup: InetAddress,
    override val multicastPort: Int,
    override val networkInterface: NetworkInterface?,
    private val socket: MulticastSocket,
    private val expectedIpv6ScopeId: Int,
) : MdnsSocketTransport {
    private val closed = AtomicBoolean(false)
    private val sendLock = Any()

    override fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int) {
        if (closed.get()) return
        synchronized(sendLock) {
            if (closed.get()) return
            socket.send(DatagramPacket(payload, payload.size, destinationAddress, destinationPort))
        }
    }

    override fun receive(buffer: ByteArray): MdnsReceivedPacket? {
        val packet = DatagramPacket(buffer, buffer.size)
        while (!closed.get()) {
            packet.length = buffer.size
            try {
                socket.receive(packet)
            } catch (error: SocketException) {
                if (closed.get() || socket.isClosed) return null
                throw error
            }
            val src = packet.address ?: continue
            if (localAddress is Inet4Address && src !is Inet4Address) continue
            if (localAddress is Inet6Address) {
                if (src !is Inet6Address) continue
                if (expectedIpv6ScopeId != 0 && src.scopeId != 0 && src.scopeId != expectedIpv6ScopeId) {
                    continue
                }
            }
            return MdnsReceivedPacket(buffer, packet.length, src, packet.port)
        }
        return null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            val netIf = networkInterface
            if (netIf != null) {
                socket.leaveGroup(InetSocketAddress(multicastGroup, multicastPort), netIf)
            } else {
                @Suppress("DEPRECATION")
                socket.leaveGroup(multicastGroup)
            }
        }
        runCatching { socket.close() }
    }

    companion object {
        private const val RECEIVE_BUFFER_BYTES = 64 * 1024
        private const val MDNS_MULTICAST_TTL = 255

        fun open(localAddress: InetAddress, port: Int = Rfc6762DnsCodec.MDNS_PORT): MulticastMdnsTransport {
            val netIf = resolveNetworkInterface(localAddress)
            val isIpv6 = localAddress is Inet6Address
            val expectedScopeId = when {
                !isIpv6 -> 0
                localAddress.scopeId != 0 -> localAddress.scopeId
                netIf != null -> runCatching { netIf.index }.getOrDefault(0)
                else -> 0
            }
            val groupAddress: InetAddress = if (isIpv6) {
                when {
                    netIf != null -> Inet6Address.getByAddress(null, Rfc6762DnsCodec.MDNS_IPV6_GROUP_BYTES, netIf)
                    expectedScopeId != 0 -> Inet6Address.getByAddress(
                        null,
                        Rfc6762DnsCodec.MDNS_IPV6_GROUP_BYTES,
                        expectedScopeId,
                    )
                    else -> Inet6Address.getByAddress(null, Rfc6762DnsCodec.MDNS_IPV6_GROUP_BYTES, 0)
                }
            } else {
                InetAddress.getByAddress(Rfc6762DnsCodec.MDNS_IPV4_GROUP_BYTES)
            }

            val socket = MulticastSocket(null)
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port))
                runCatching { socket.receiveBufferSize = RECEIVE_BUFFER_BYTES }
                socket.timeToLive = MDNS_MULTICAST_TTL
                if (netIf != null) {
                    try {
                        socket.networkInterface = netIf
                    } catch (error: SocketException) {
                        if (localAddress is Inet4Address) {
                            @Suppress("DEPRECATION")
                            socket.setInterface(localAddress)
                        } else {
                            throw error
                        }
                    }
                    socket.joinGroup(InetSocketAddress(groupAddress, port), netIf)
                } else if (localAddress is Inet4Address) {
                    @Suppress("DEPRECATION")
                    socket.setInterface(localAddress)
                    @Suppress("DEPRECATION")
                    socket.joinGroup(groupAddress)
                } else {
                    throw IOException("No network interface found for IPv6 address ${localAddress.hostAddress}")
                }
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
            return MulticastMdnsTransport(
                localAddress = localAddress,
                multicastGroup = groupAddress,
                multicastPort = port,
                networkInterface = netIf,
                socket = socket,
                expectedIpv6ScopeId = expectedScopeId,
            )
        }

        private fun resolveNetworkInterface(address: InetAddress): NetworkInterface? {
            if (address is Inet6Address) {
                address.scopedInterface?.let { return it }
                if (address.scopeId != 0) {
                    runCatching { NetworkInterface.getByIndex(address.scopeId) }.getOrNull()?.let { return it }
                }
            }
            return runCatching { NetworkInterface.getByInetAddress(address) }.getOrNull()
        }
    }
}

/**
 * Lightweight, CarPlay-focused RFC 6762 / RFC 6763 mDNS responder and browser replacing JmDNS.
 *
 * Lifecycle:
 * - [start] concurrently binds one interface-scoped multicast transport per advertised address
 *   (IPv4 and/or link-local IPv6), immediately launches receive loop(s) to answer incoming iOS
 *   queries with zero delay, transmits the initial unsolicited announcement + `_carplay-ctrl._tcp`
 *   browse query, fires [CarPlayMdnsListener.onListeningReady], and runs short-spaced repeat
 *   announcements + RFC 6762 §5.2 exponential-backoff browse refreshes asynchronously.
 * - [close] immediately suppresses callbacks, wakes the announcer thread, transmits `TTL = 0`
 *   goodbye packets on every bound transport, closes sockets, and joins all worker threads within
 *   a tight bounded timeout.
 */
class Rfc6762MdnsBackend(
    private val transportFactory: MdnsTransportFactory = MulticastMdnsTransportFactory(),
    private val announceRepeatDelaysMillis: List<Long> = DEFAULT_ANNOUNCE_REPEAT_DELAYS_MILLIS,
    private val browseRefreshInitialDelayMillis: Long = DEFAULT_BROWSE_REFRESH_INITIAL_DELAY_MILLIS,
    private val browseRefreshMaxDelayMillis: Long = DEFAULT_BROWSE_REFRESH_MAX_DELAY_MILLIS,
    private val closeJoinTimeoutMillis: Long = DEFAULT_CLOSE_JOIN_TIMEOUT_MILLIS,
) : CarPlayMdnsBackend {
    private class InterfaceEntry(
        val address: InetAddress,
        val transport: MdnsSocketTransport,
        val cache: PeerDiscoveryCache,
        val anyAnnounceSucceeded: AtomicBoolean = AtomicBoolean(false),
        val lastAnnounceError: AtomicReference<Throwable?> = AtomicReference(null),
    )

    private val stateLock = Any()
    private val closed = AtomicBoolean(false)
    private val closeLatch = CountDownLatch(1)
    private var started = false
    private val inFlightOpenThreads = ArrayList<Thread>()
    private val entries = ArrayList<InterfaceEntry>()
    private val receiveThreads = ArrayList<Thread>()
    private var announcerThread: Thread? = null
    @Volatile
    private var goodbyePacketBytes: ByteArray? = null

    override fun start(request: CarPlayMdnsRequest, listener: CarPlayMdnsListener) {
        val publishedRecords = PublishedServiceRecords.fromRequest(request)
        val browseServiceType = DnsName.localServiceType(request.browseServiceType)
        synchronized(stateLock) {
            check(!closed.get()) { "Rfc6762MdnsBackend is closed" }
            if (started) return
            started = true
        }

        val addresses = request.advertisedAddresses.toList()
        val opened = arrayOfNulls<MdnsSocketTransport>(addresses.size)
        val errors = arrayOfNulls<Throwable>(addresses.size)
        openTransports(addresses, opened, errors)

        val openedTransports = opened.filterNotNull()
        val firstError = errors.firstOrNull { it != null }
        if (closed.get()) {
            closeRawTransports(openedTransports)
            return
        }
        if (firstError != null) {
            closed.set(true)
            closeLatch.countDown()
            closeRawTransports(openedTransports)
            throw firstError
        }

        val announcementBytes = Rfc6762DnsCodec.encode(publishedRecords.buildAnnouncementMessage())
        val browseQueryBytes = Rfc6762DnsCodec.encode(
            PublishedServiceRecords.buildBrowseQueryMessage(browseServiceType),
        )
        goodbyePacketBytes = Rfc6762DnsCodec.encode(publishedRecords.buildGoodbyeMessage())

        val newEntries = ArrayList<InterfaceEntry>(addresses.size)
        for (i in addresses.indices) {
            val transport = checkNotNull(opened[i])
            newEntries.add(
                InterfaceEntry(
                    address = addresses[i],
                    transport = transport,
                    cache = PeerDiscoveryCache(
                        browseServiceType = browseServiceType,
                        ownInstanceName = publishedRecords.instanceName,
                        registryAddress = addresses[i],
                        networkInterface = transport.networkInterface,
                    ),
                ),
            )
        }

        val committed = synchronized(stateLock) {
            if (closed.get()) {
                false
            } else {
                entries.addAll(newEntries)
                for (i in newEntries.indices) {
                    val entry = newEntries[i]
                    val rxThread = Thread(
                        { runReceiveLoop(entry, publishedRecords, listener) },
                        "carplay-mdns-rx-$i",
                    ).apply {
                        isDaemon = true
                        start()
                    }
                    receiveThreads.add(rxThread)
                }
                true
            }
        }
        if (!committed) {
            closeRawTransports(openedTransports)
            return
        }

        // Send immediate initial announcement + browse query before signaling Phase 1 readiness.
        sendAnnounceAndBrowseBurst(newEntries, announcementBytes, browseQueryBytes)

        if (closed.get()) return
        try {
            listener.onListeningReady(addresses)
        } catch (error: Throwable) {
            close()
            throw error
        }

        synchronized(stateLock) {
            if (!closed.get()) {
                val thread = Thread(
                    {
                        runAnnouncerAndBrowser(
                            entries = newEntries,
                            publishedAddresses = addresses,
                            announcementBytes = announcementBytes,
                            browseQueryBytes = browseQueryBytes,
                            listener = listener,
                        )
                    },
                    "carplay-mdns-announce",
                ).apply {
                    isDaemon = true
                    start()
                }
                announcerThread = thread
            }
        }
    }

    override fun close() {
        val wasOpen = closed.compareAndSet(false, true)
        closeLatch.countDown()
        val openThreads: List<Thread>
        val entriesToClose: List<InterfaceEntry>
        val rxThreadsToJoin: List<Thread>
        val announcerToJoin: Thread?
        synchronized(stateLock) {
            openThreads = inFlightOpenThreads.toList()
            entriesToClose = entries.toList()
            entries.clear()
            rxThreadsToJoin = receiveThreads.toList()
            receiveThreads.clear()
            announcerToJoin = announcerThread
            announcerThread = null
        }
        if (!wasOpen && entriesToClose.isEmpty() && rxThreadsToJoin.isEmpty() && announcerToJoin == null) {
            return
        }

        for (thread in openThreads) thread.interrupt()
        announcerToJoin?.interrupt()

        closeEntries(entriesToClose, goodbyePacketBytes)

        for (thread in rxThreadsToJoin) thread.interrupt()
        val threadsToJoin = ArrayList<Thread>(rxThreadsToJoin.size + 1)
        if (announcerToJoin != null) threadsToJoin.add(announcerToJoin)
        threadsToJoin.addAll(rxThreadsToJoin)
        joinThreadsBounded(threadsToJoin, closeJoinTimeoutMillis)
    }

    private fun openTransports(
        addresses: List<InetAddress>,
        opened: Array<MdnsSocketTransport?>,
        errors: Array<Throwable?>,
    ) {
        val current = Thread.currentThread()
        if (addresses.size == 1) {
            synchronized(stateLock) {
                if (closed.get()) return
                inFlightOpenThreads.add(current)
            }
            try {
                opened[0] = transportFactory.open(addresses[0])
            } catch (error: Throwable) {
                errors[0] = error
            } finally {
                synchronized(stateLock) {
                    inFlightOpenThreads.remove(current)
                }
                if (closed.get()) {
                    // Clear close()-induced interrupt so rollback cleanup completes reliably.
                    Thread.interrupted()
                }
            }
            return
        }

        val threads = ArrayList<Thread>(addresses.size)
        for (index in addresses.indices) {
            val address = addresses[index]
            threads.add(
                Thread(
                    {
                        try {
                            opened[index] = transportFactory.open(address)
                        } catch (error: Throwable) {
                            errors[index] = error
                        }
                    },
                    "carplay-mdns-open-$index",
                ).apply {
                    isDaemon = true
                },
            )
        }
        val shouldStart = synchronized(stateLock) {
            if (closed.get()) {
                false
            } else {
                inFlightOpenThreads.addAll(threads)
                true
            }
        }
        if (!shouldStart) return

        for (thread in threads) thread.start()
        var interrupted = false
        try {
            for (thread in threads) {
                while (thread.isAlive) {
                    try {
                        thread.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                        if (closed.get()) {
                            for (t in threads) t.interrupt()
                        }
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                inFlightOpenThreads.removeAll(threads)
            }
            if (interrupted && !closed.get()) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun sendAnnounceAndBrowseBurst(
        targetEntries: List<InterfaceEntry>,
        announcementBytes: ByteArray,
        browseQueryBytes: ByteArray,
    ) {
        for (entry in targetEntries) {
            if (closed.get()) return
            try {
                entry.transport.send(
                    announcementBytes,
                    entry.transport.multicastGroup,
                    entry.transport.multicastPort,
                )
                entry.anyAnnounceSucceeded.set(true)
            } catch (error: Throwable) {
                entry.lastAnnounceError.set(error)
            }
            if (closed.get()) return
            runCatching {
                entry.transport.send(
                    browseQueryBytes,
                    entry.transport.multicastGroup,
                    entry.transport.multicastPort,
                )
            }
        }
    }

    private fun runAnnouncerAndBrowser(
        entries: List<InterfaceEntry>,
        publishedAddresses: List<InetAddress>,
        announcementBytes: ByteArray,
        browseQueryBytes: ByteArray,
        listener: CarPlayMdnsListener,
    ) {
        try {
            for (delayMs in announceRepeatDelaysMillis) {
                if (delayMs > 0L && closeLatch.await(delayMs, TimeUnit.MILLISECONDS)) return
                if (closed.get()) return
                sendAnnounceAndBrowseBurst(entries, announcementBytes, browseQueryBytes)
            }
            if (closed.get()) return

            var anyFailed = false
            for (entry in entries) {
                if (!entry.anyAnnounceSucceeded.get()) {
                    val err = entry.lastAnnounceError.get()
                    if (err != null) {
                        anyFailed = true
                        if (!closed.get()) {
                            runCatching { listener.onPublishFailed(entry.address, err) }
                        }
                    }
                }
            }
            if (!anyFailed && !closed.get()) {
                runCatching { listener.onPublished(publishedAddresses) }
            }

            if (browseRefreshInitialDelayMillis > 0L) {
                var nextDelay = browseRefreshInitialDelayMillis
                val maxDelay = maxOf(browseRefreshInitialDelayMillis, browseRefreshMaxDelayMillis)
                while (!closed.get()) {
                    if (closeLatch.await(nextDelay, TimeUnit.MILLISECONDS)) return
                    if (closed.get()) return
                    for (entry in entries) {
                        if (closed.get()) return
                        runCatching {
                            entry.transport.send(
                                browseQueryBytes,
                                entry.transport.multicastGroup,
                                entry.transport.multicastPort,
                            )
                        }
                    }
                    nextDelay = minOf(nextDelay * 2L, maxDelay)
                }
            }
        } catch (_: InterruptedException) {
            // Shutdown requested via close().
        }
    }

    private fun runReceiveLoop(
        entry: InterfaceEntry,
        publishedRecords: PublishedServiceRecords,
        listener: CarPlayMdnsListener,
    ) {
        val buffer = ByteArray(MAX_MDNS_PACKET_BYTES)
        var consecutiveErrors = 0
        while (!closed.get()) {
            val packet = try {
                entry.transport.receive(buffer)
            } catch (_: IOException) {
                if (closed.get()) return
                consecutiveErrors += 1
                if (consecutiveErrors >= MAX_CONSECUTIVE_RECEIVE_ERRORS) return
                try {
                    if (closeLatch.await(RECEIVE_ERROR_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)) return
                } catch (_: InterruptedException) {
                    return
                }
                continue
            } catch (_: Throwable) {
                if (closed.get()) return
                return
            } ?: return
            consecutiveErrors = 0
            if (closed.get()) return
            handleIncomingPacket(entry, packet, publishedRecords, listener)
        }
    }

    private fun handleIncomingPacket(
        entry: InterfaceEntry,
        packet: MdnsReceivedPacket,
        publishedRecords: PublishedServiceRecords,
        listener: CarPlayMdnsListener,
    ) {
        val message = Rfc6762DnsCodec.decodeOrNull(packet.data, packet.length) ?: return
        // RFC 6762 §18.3 & §18.11: ignore packets with non-zero OPCODE or RCODE.
        if (message.opcode != 0 || message.rcode != 0) return

        if (!message.isResponse) {
            val legacyUnicast = packet.sourcePort != entry.transport.multicastPort
            val plan = publishedRecords.buildQueryResponses(message, legacyUnicast = legacyUnicast)
            val unicast = plan.unicastResponse
            if (unicast != null && !closed.get()) {
                val wire = Rfc6762DnsCodec.encode(unicast)
                runCatching { entry.transport.send(wire, packet.sourceAddress, packet.sourcePort) }
            }
            val multicast = plan.multicastResponse
            if (multicast != null && !closed.get()) {
                val wire = Rfc6762DnsCodec.encode(multicast)
                runCatching {
                    entry.transport.send(
                        wire,
                        entry.transport.multicastGroup,
                        entry.transport.multicastPort,
                    )
                }
            }
            return
        }

        val outcome = entry.cache.processResponse(message, System.nanoTime())
        for (name in outcome.addedServices) {
            if (closed.get()) return
            runCatching { listener.onServiceAdded(name) }
        }
        for (service in outcome.resolvedServices) {
            if (closed.get()) return
            runCatching { listener.onServiceResolved(service) }
        }
        for (name in outcome.removedServices) {
            if (closed.get()) return
            runCatching { listener.onServiceRemoved(name) }
        }
        for (followUp in outcome.followUpQueries) {
            if (closed.get()) return
            val wire = Rfc6762DnsCodec.encode(followUp)
            runCatching {
                entry.transport.send(
                    wire,
                    entry.transport.multicastGroup,
                    entry.transport.multicastPort,
                )
            }
        }
    }

    private fun closeEntries(entriesToClose: List<InterfaceEntry>, goodbyeBytes: ByteArray?) {
        if (entriesToClose.isEmpty()) return
        if (entriesToClose.size == 1) {
            closeSingleEntry(entriesToClose[0], goodbyeBytes)
            return
        }
        val threads = entriesToClose.mapIndexed { index, entry ->
            Thread({ closeSingleEntry(entry, goodbyeBytes) }, "carplay-mdns-close-$index").apply {
                isDaemon = true
                start()
            }
        }
        joinThreadsBounded(threads, closeJoinTimeoutMillis)
    }

    private fun closeSingleEntry(entry: InterfaceEntry, goodbyeBytes: ByteArray?) {
        if (goodbyeBytes != null) {
            runCatching {
                entry.transport.send(
                    goodbyeBytes,
                    entry.transport.multicastGroup,
                    entry.transport.multicastPort,
                )
            }
        }
        runCatching { entry.transport.close() }
    }

    private fun closeRawTransports(transports: List<MdnsSocketTransport>) {
        if (transports.isEmpty()) return
        if (transports.size == 1) {
            runCatching { transports[0].close() }
            return
        }
        val threads = transports.mapIndexed { index, transport ->
            Thread({ runCatching { transport.close() } }, "carplay-mdns-rollback-$index").apply {
                isDaemon = true
                start()
            }
        }
        joinThreadsBounded(threads, ROLLBACK_CLOSE_JOIN_MILLIS)
    }

    private fun joinThreadsBounded(threads: List<Thread>, timeoutMillis: Long) {
        val current = Thread.currentThread()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var interrupted = false
        for (thread in threads) {
            if (thread === current) continue
            while (thread.isAlive) {
                val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (remainingMillis <= 0L) break
                try {
                    thread.join(remainingMillis)
                } catch (_: InterruptedException) {
                    if (!closed.get()) interrupted = true
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Per-interface bounded peer cache correlating PTR, SRV, TXT, A, and AAAA records across
     * single or split mDNS response packets for `_carplay-ctrl._tcp` discovery.
     */
    private class PeerDiscoveryCache(
        private val browseServiceType: DnsName,
        private val ownInstanceName: DnsName,
        private val registryAddress: InetAddress,
        private val networkInterface: NetworkInterface?,
    ) {
        private class HostAddresses {
            val ipv4 = LinkedHashMap<String, Inet4Address>()
            val ipv6 = LinkedHashMap<String, Inet6Address>()

            fun allAddresses(): List<InetAddress> {
                val result = ArrayList<InetAddress>(ipv4.size + ipv6.size)
                result.addAll(ipv4.values)
                result.addAll(ipv6.values)
                return result
            }

            fun isEmpty(): Boolean = ipv4.isEmpty() && ipv6.isEmpty()
        }

        private class PeerInstance(
            val serviceName: String,
            val instanceName: DnsName,
            var port: Int? = null,
            var targetHost: DnsName? = null,
            var targetHostKey: List<String>? = null,
            var bluetoothId: String? = null,
        )

        class ProcessOutcome(
            val addedServices: List<String>,
            val resolvedServices: List<CarPlayMdnsResolvedService>,
            val removedServices: List<String>,
            val followUpQueries: List<DnsMessage>,
        )

        private val lock = Any()
        private val hostAddresses = LinkedHashMap<List<String>, HostAddresses>()
        private val instances = LinkedHashMap<List<String>, PeerInstance>()
        private val lastFollowUpQueryNanos = LinkedHashMap<List<String>, Long>()

        fun processResponse(message: DnsMessage, nowNanos: Long): ProcessOutcome {
            val allRecords = ArrayList<DnsRecord>(message.answers.size + message.additional.size)
            allRecords.addAll(message.answers)
            allRecords.addAll(message.additional)
            if (allRecords.isEmpty()) {
                return ProcessOutcome(emptyList(), emptyList(), emptyList(), emptyList())
            }

            val addedServices = ArrayList<String>()
            val resolvedServices = ArrayList<CarPlayMdnsResolvedService>()
            val removedServices = ArrayList<String>()
            val followUpQueries = ArrayList<DnsMessage>()

            synchronized(lock) {
                // Step 1: Apply all A / AAAA records first (honoring RFC 6762 §10.2 RRSet cache-flush).
                val changedHosts = updateHostAddressesLocked(allRecords)

                // Step 2: Apply PTR records for browseServiceType.
                val touchedInstanceKeys = LinkedHashSet<List<String>>()
                for (record in allRecords) {
                    if (record.type != Rfc6762DnsCodec.TYPE_PTR) continue
                    val ptr = record.rdata as? DnsRdata.Ptr ?: continue
                    if (!record.name.equalsIgnoreCase(browseServiceType)) continue
                    val target = ptr.target
                    if (!isMatchingPeerInstance(target)) continue
                    val key = target.canonicalLabels()
                    if (record.ttl == 0L) {
                        val removed = instances.remove(key)
                        if (removed != null) {
                            removedServices.add(removed.serviceName)
                        }
                        touchedInstanceKeys.remove(key)
                    } else {
                        var instance = instances[key]
                        if (instance == null) {
                            evictOldestIfFull(instances, MAX_CACHED_INSTANCES)
                            instance = PeerInstance(serviceName = target.labels[0], instanceName = target)
                            instances[key] = instance
                            addedServices.add(instance.serviceName)
                        }
                        touchedInstanceKeys.add(key)
                    }
                }

                // Step 3: Apply SRV and TXT records for tracked or matching peer instances.
                for (record in allRecords) {
                    when (record.type) {
                        Rfc6762DnsCodec.TYPE_SRV -> {
                            val srv = record.rdata as? DnsRdata.Srv ?: continue
                            val key = record.name.canonicalLabels()
                            if (record.ttl == 0L) {
                                val removed = instances.remove(key)
                                if (removed != null) {
                                    removedServices.add(removed.serviceName)
                                }
                                touchedInstanceKeys.remove(key)
                            } else {
                                var instance = instances[key]
                                if (instance == null && isMatchingPeerInstance(record.name)) {
                                    evictOldestIfFull(instances, MAX_CACHED_INSTANCES)
                                    instance = PeerInstance(
                                        serviceName = record.name.labels[0],
                                        instanceName = record.name,
                                    )
                                    instances[key] = instance
                                    addedServices.add(instance.serviceName)
                                }
                                if (instance != null) {
                                    instance.port = srv.port
                                    instance.targetHost = srv.target
                                    instance.targetHostKey = srv.target.canonicalLabels()
                                    touchedInstanceKeys.add(key)
                                }
                            }
                        }
                        Rfc6762DnsCodec.TYPE_TXT -> {
                            val txt = record.rdata as? DnsRdata.Txt ?: continue
                            val key = record.name.canonicalLabels()
                            val instance = instances[key]
                            if (instance != null) {
                                instance.bluetoothId = if (record.ttl == 0L) {
                                    null
                                } else {
                                    txt.propertyIgnoreCase("id")?.takeIf { it.isNotBlank() }
                                }
                                touchedInstanceKeys.add(key)
                            }
                        }
                    }
                }

                // Step 4: Mark any tracked instance whose target host addresses updated in this packet.
                if (changedHosts.isNotEmpty()) {
                    for ((key, instance) in instances) {
                        val hostKey = instance.targetHostKey
                        if (hostKey != null && hostKey in changedHosts) {
                            touchedInstanceKeys.add(key)
                        }
                    }
                }

                // Step 5: Emit resolved services or queue follow-up queries for incomplete peers.
                for (key in touchedInstanceKeys) {
                    val instance = instances[key] ?: continue
                    val port = instance.port
                    val targetHost = instance.targetHost
                    val targetHostKey = instance.targetHostKey
                    if (port == null || targetHost == null || targetHostKey == null) {
                        if (shouldSendFollowUpLocked(key, nowNanos)) {
                            followUpQueries.add(
                                PublishedServiceRecords.buildInstanceResolveQueryMessage(instance.instanceName),
                            )
                        }
                        continue
                    }
                    val addresses = hostAddresses[targetHostKey]?.allAddresses().orEmpty()
                    val wantsIpv4 = registryAddress is Inet4Address
                    val hasMatchingFamily = addresses.any { (it is Inet4Address) == wantsIpv4 }
                    if (!hasMatchingFamily && shouldSendFollowUpLocked(targetHostKey, nowNanos)) {
                        followUpQueries.add(
                            PublishedServiceRecords.buildHostAddressQueryMessage(
                                hostName = targetHost,
                                queryIpv4 = wantsIpv4 || addresses.isEmpty(),
                                queryIpv6 = !wantsIpv4 || addresses.isEmpty(),
                            ),
                        )
                    }
                    if (addresses.isEmpty()) continue
                    resolvedServices.add(
                        CarPlayMdnsResolvedService(
                            serviceName = instance.serviceName,
                            registryAddress = registryAddress,
                            addresses = addresses,
                            port = port,
                            bluetoothId = instance.bluetoothId,
                        ),
                    )
                }
            }

            return ProcessOutcome(
                addedServices = addedServices,
                resolvedServices = resolvedServices,
                removedServices = removedServices,
                followUpQueries = followUpQueries,
            )
        }

        private fun updateHostAddressesLocked(records: List<DnsRecord>): Set<List<String>> {
            val changedHosts = HashSet<List<String>>()
            val ipv4Flushed = HashSet<List<String>>()
            val ipv6Flushed = HashSet<List<String>>()

            // Pre-scan cache-flush per (host, RRType) so multiple records of the same RRSet in one
            // packet replace the previous cached set together rather than wiping each other.
            for (record in records) {
                if (record.ttl <= 0L || !record.cacheFlush) continue
                val hostKey = record.name.canonicalLabels()
                when (record.type) {
                    Rfc6762DnsCodec.TYPE_A -> {
                        if (ipv4Flushed.add(hostKey)) {
                            hostAddresses[hostKey]?.ipv4?.clear()
                        }
                    }
                    Rfc6762DnsCodec.TYPE_AAAA -> {
                        if (ipv6Flushed.add(hostKey)) {
                            hostAddresses[hostKey]?.ipv6?.clear()
                        }
                    }
                }
            }

            for (record in records) {
                when (val rdata = record.rdata) {
                    is DnsRdata.A -> {
                        val hostKey = record.name.canonicalLabels()
                        val addrKey = rdata.address.hostAddress ?: continue
                        if (record.ttl == 0L) {
                            val entry = hostAddresses[hostKey]
                            if (entry != null && entry.ipv4.remove(addrKey) != null) {
                                changedHosts.add(hostKey)
                                if (entry.isEmpty()) hostAddresses.remove(hostKey)
                            }
                        } else {
                            val entry = getOrCreateHostEntryLocked(hostKey)
                            entry.ipv4[addrKey] = rdata.address
                            changedHosts.add(hostKey)
                        }
                    }
                    is DnsRdata.Aaaa -> {
                        val hostKey = record.name.canonicalLabels()
                        val scoped = applyReceivingScope(rdata.address)
                        val addrKey = addressBytesKey(scoped.address)
                        if (record.ttl == 0L) {
                            val entry = hostAddresses[hostKey]
                            if (entry != null && entry.ipv6.remove(addrKey) != null) {
                                changedHosts.add(hostKey)
                                if (entry.isEmpty()) hostAddresses.remove(hostKey)
                            }
                        } else {
                            val entry = getOrCreateHostEntryLocked(hostKey)
                            entry.ipv6[addrKey] = scoped
                            changedHosts.add(hostKey)
                        }
                    }
                    else -> Unit
                }
            }
            return changedHosts
        }

        private fun applyReceivingScope(address: Inet6Address): Inet6Address {
            if (!address.isLinkLocalAddress) return address
            if (networkInterface != null) {
                runCatching { Inet6Address.getByAddress(null, address.address, networkInterface) }
                    .getOrNull()
                    ?.let { return it }
            }
            val scopeId = (registryAddress as? Inet6Address)?.scopeId ?: 0
            if (scopeId != 0) {
                runCatching { Inet6Address.getByAddress(null, address.address, scopeId) }
                    .getOrNull()
                    ?.let { return it }
            }
            return address
        }

        private fun getOrCreateHostEntryLocked(hostKey: List<String>): HostAddresses {
            val existing = hostAddresses[hostKey]
            if (existing != null) return existing
            evictOldestIfFull(hostAddresses, MAX_CACHED_HOSTS)
            val created = HostAddresses()
            hostAddresses[hostKey] = created
            return created
        }

        private fun shouldSendFollowUpLocked(queryKey: List<String>, nowNanos: Long): Boolean {
            val last = lastFollowUpQueryNanos[queryKey]
            if (last != null && nowNanos - last < FOLLOW_UP_QUERY_THROTTLE_NANOS) {
                return false
            }
            evictOldestIfFull(lastFollowUpQueryNanos, MAX_CACHED_HOSTS)
            lastFollowUpQueryNanos[queryKey] = nowNanos
            return true
        }

        private fun isMatchingPeerInstance(name: DnsName): Boolean =
            name.labels.size == browseServiceType.labels.size + 1 &&
                name.labels[0].isNotEmpty() &&
                name.endsWithIgnoreCase(browseServiceType) &&
                !name.equalsIgnoreCase(ownInstanceName)

        private fun <K, V> evictOldestIfFull(map: LinkedHashMap<K, V>, maxEntries: Int) {
            while (map.size >= maxEntries) {
                val iter = map.entries.iterator()
                if (!iter.hasNext()) break
                iter.next()
                iter.remove()
            }
        }

        private fun addressBytesKey(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }
    }

    companion object {
        internal val DEFAULT_ANNOUNCE_REPEAT_DELAYS_MILLIS: List<Long> = listOf(250L, 1_000L)
        internal const val DEFAULT_BROWSE_REFRESH_INITIAL_DELAY_MILLIS = 2_000L
        internal const val DEFAULT_BROWSE_REFRESH_MAX_DELAY_MILLIS = 30_000L
        internal const val DEFAULT_CLOSE_JOIN_TIMEOUT_MILLIS = 500L

        private const val ROLLBACK_CLOSE_JOIN_MILLIS = 500L
        private const val MAX_MDNS_PACKET_BYTES = 9_000
        private const val MAX_CONSECUTIVE_RECEIVE_ERRORS = 10
        private const val RECEIVE_ERROR_BACKOFF_MILLIS = 100L
        private const val MAX_CACHED_HOSTS = 64
        private const val MAX_CACHED_INSTANCES = 32
        private const val FOLLOW_UP_QUERY_THROTTLE_NANOS = 500_000_000L
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
