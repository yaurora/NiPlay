package com.shilapi.xcertplay.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class CarPlayBonjourEndpoint(
    val serviceName: String,
    val host: String,
    val port: Int,
    val bluetoothId: String?,
)

sealed interface CarPlayBonjourEvent {
    data class Discovery(val stage: Stage, val ipv4Count: Int = 0, val ipv6Count: Int = 0) : CarPlayBonjourEvent {
        enum class Stage { ADDED, NO_MATCHING_ADDRESS, INVALID_PORT }
    }
    data class Resolved(val endpoint: CarPlayBonjourEndpoint) : CarPlayBonjourEvent

    data class Probed(
        val endpoint: CarPlayBonjourEndpoint,
        val attempts: Int,
        val statusLine: String?,
        val error: IOException?,
    ) : CarPlayBonjourEvent

    data class ProbeProgress(val stage: Stage, val attempt: Int, val ipv6: Boolean) : CarPlayBonjourEvent {
        enum class Stage { CONNECTING, TCP_CONNECTED, REQUEST_SENT }
    }
    data class ProbeFailed(val stage: ProbeProgress.Stage, val attempt: Int, val error: IOException) : CarPlayBonjourEvent
}

/** Saved reports need discovery outcomes without phone names, addresses, or pairing identifiers. */
fun CarPlayBonjourEvent.diagnosticSummary(): String = when (this) {
    is CarPlayBonjourEvent.Discovery -> "control discovery stage=$stage ipv4=$ipv4Count ipv6=$ipv6Count"
    is CarPlayBonjourEvent.Resolved ->
        "control resolved family=${if (':' in endpoint.host) "IPv6" else "IPv4"} port=${endpoint.port}"
    is CarPlayBonjourEvent.Probed -> {
        val status = statusLine?.let { Regex("^HTTP/\\d(?:\\.\\d)? (\\d{3})(?: |$)").find(it)?.groupValues?.get(1) }
        "control probe attempts=$attempts status=${status ?: "none"} error=${error?.javaClass?.simpleName ?: "none"}"
    }
    is CarPlayBonjourEvent.ProbeProgress ->
        "control probe stage=$stage attempt=$attempt family=${if (ipv6) "IPv6" else "IPv4"}"
    is CarPlayBonjourEvent.ProbeFailed ->
        "control probe failed after=$stage attempt=$attempt failureClass=${error.javaClass.simpleName}"
}

/** Pure protocol values shared by the Android runtime and JVM tests. */
object CarPlayBonjourProtocol {
    internal fun featuresTxt(features: Long): String {
        val low = "0x${(features and 0xffffffffL).toString(16)}"
        val high = features ushr 32
        return if (high == 0L) low else "$low,0x${high.toString(16)}"
    }

    fun airPlayTxtRecords(
        config: AirPlayConfig,
        identity: AirPlayIdentity,
    ): Map<String, String> = linkedMapOf(
        "deviceid" to config.deviceId,
        "features" to featuresTxt(AirPlayInfoPlist.features(config)),
        "flags" to "0x4",
        "model" to config.model,
        "srcvers" to config.sourceVersion,
        "protovers" to "1.1",
        "pi" to identity.pairingId,
        "pk" to identity.publicKeyHex,
    )

    fun connectProbeRequest(
        host: String,
        port: Int,
        sourceVersion: String,
        deviceId: String,
    ): String {
        val unbracketedHost = host.removeSurrounding("[", "]").substringBefore('%')
        require(unbracketedHost.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port must be in 1..65535" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion must not be empty" }
        require('\r' !in sourceVersion && '\n' !in sourceVersion) {
            "sourceVersion must not contain a line break"
        }
        require('\r' !in unbracketedHost && '\n' !in unbracketedHost) {
            "host must not contain a line break"
        }
        val receiverDeviceId = deviceId.replace(":", "")
        require(receiverDeviceId.isNotEmpty()) { "deviceId must contain a hexadecimal value" }
        require('\r' !in receiverDeviceId && '\n' !in receiverDeviceId) {
            "deviceId must not contain a line break"
        }
        val hostHeader = if (':' in unbracketedHost) {
            "[$unbracketedHost]:$port"
        } else {
            "$unbracketedHost:$port"
        }
        return "GET /ctrl-int/1/connect HTTP/1.1\r\n" +
            "Host: $hostHeader\r\n" +
            "User-Agent: AirPlay/$sourceVersion\r\n" +
            "AirPlay-Receiver-Device-ID: $receiverDeviceId\r\n" +
            "Connection: close\r\n" +
            "\r\n"
    }
}

/**
 * Publishes the accessory AirPlay service and discovers the iPhone's CarPlay control service.
 *
 * The NSD callbacks only enqueue work. Resolution, probing, and [onEvent] all run on the worker
 * started by [start], so a blocking consumer callback never runs on the caller or main thread.
 */
class CarPlayBonjour(
    context: Context,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val advertisedHost: String? = null,
    private val useInterfaceMdns: Boolean = false,
    private val onEvent: (CarPlayBonjourEvent) -> Unit = {},
    additionalAddresses: List<InetAddress> = emptyList(),
    private val mdnsBackend: CarPlayMdnsBackend? = null,
) : Closeable {
    init {
        require(mdnsBackend == null || useInterfaceMdns) {
            "Custom mdnsBackend requires useInterfaceMdns = true"
        }
    }
    // Interface-bound mDNS does not need Android's NSD service, which may be absent on some head units.
    private val nsdManager: NsdManager by lazy {
        (context.applicationContext ?: context)
            .getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: throw IOException("Android NSD service is unavailable")
    }
    private val services = LinkedBlockingQueue<NsdServiceInfo>()
    private val interfaceServices = LinkedBlockingQueue<Pair<CarPlayBonjourEndpoint, InetAddress>>()
    private val discoveryEvents = LinkedBlockingQueue<CarPlayBonjourEvent.Discovery>(32)
    private val seenServices = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val lifecycleLock = Any()
    private val localAdvertisedAddress = advertisedHostAddress()
    private val advertisedAddresses = (listOfNotNull(localAdvertisedAddress) + additionalAddresses).distinct()
    @Volatile private var publishedFamilies = "none"
    private val addedCount = AtomicInteger()
    private val resolvedCount = AtomicInteger()
    private val addressMismatchCount = AtomicInteger()
    private val probeCount = AtomicInteger()
    private val successfulProbeCount = AtomicInteger()
    private val lastProbe = AtomicReference("not_started")

    /** Includes zero counts so a silent discovery interval is visible in exported reports. */
    fun diagnosticSnapshot(): String =
        "bonjourAdded=${addedCount.get()} bonjourResolved=${resolvedCount.get()} " +
            "bonjourAddressMismatch=${addressMismatchCount.get()} connectProbes=${probeCount.get()} " +
            "connectProbe2xx=${successfulProbeCount.get()} lastProbe=${lastProbe.get()} " +
            "mdnsFamilies=$publishedFamilies"
    private val multicastLock = (context.applicationContext ?: context).let { owner ->
        val manager = if (Build.VERSION.SDK_INT >= 23) {
            owner.getSystemService(WifiManager::class.java)
        } else {
            owner.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } ?: throw IOException("Wi-Fi service is unavailable")
        manager.createMulticastLock("carplay-bonjour").apply { setReferenceCounted(false) }
    }

    private var started = false
    @Volatile
    private var closed = false
    private val listeningReadySignaled = AtomicBoolean(false)
    private var registrationRequested = false
    private var discoveryRequested = false
    @Volatile
    private var worker: Thread? = null
    @Volatile
    private var startingThread: Thread? = null
    private var closeInterruptedStart = false
    @Volatile
    private var activeSocket: Socket? = null
    private var activeBackend: CarPlayMdnsBackend? = null

    private fun createMdnsListener(onListeningReady: () -> Unit): CarPlayMdnsListener =
        object : CarPlayMdnsListener {
            override fun onListeningReady(publishedAddresses: List<InetAddress>) {
                signalListeningReady(publishedAddresses, onListeningReady)
            }

            override fun onPublished(publishedAddresses: List<InetAddress>) {
                if (closed) return
                Log.d(TAG, "AirPlay mDNS advertisement announced count=${publishedAddresses.size}")
            }

            override fun onPublishFailed(address: InetAddress, error: Throwable) {
                if (closed) return
                val family = if (address is Inet4Address) "IPv4" else "IPv6"
                Log.w(TAG, "AirPlay mDNS advertisement failed family=$family failureClass=${error.javaClass.simpleName}")
            }

            override fun onServiceAdded(serviceName: String) {
                if (closed) return
                discoveryEvents.offer(CarPlayBonjourEvent.Discovery(CarPlayBonjourEvent.Discovery.Stage.ADDED))
            }

            override fun onServiceRemoved(serviceName: String) {
                if (closed) return
                val prefix = "$serviceName|"
                val iter = seenServices.iterator()
                while (iter.hasNext()) {
                    if (iter.next().startsWith(prefix)) iter.remove()
                }
            }

            override fun onServiceResolved(service: CarPlayMdnsResolvedService) {
                if (closed) return
                val address = service.addresses.firstOrNull {
                    (it is Inet4Address) == (service.registryAddress is Inet4Address)
                }?.let(::applyLocalScope)
                if (address == null || service.port !in 1..65535) {
                    discoveryEvents.offer(
                        CarPlayBonjourEvent.Discovery(
                            if (address == null) CarPlayBonjourEvent.Discovery.Stage.NO_MATCHING_ADDRESS
                            else CarPlayBonjourEvent.Discovery.Stage.INVALID_PORT,
                            service.addresses.count { it is Inet4Address },
                            service.addresses.count { it is Inet6Address },
                        ),
                    )
                    return
                }
                val host = address.hostAddress ?: return
                // Include host and port so a re-announced endpoint or failed probe can be retried cleanly.
                if (!seenServices.add("${service.serviceName}|$host|${service.port}")) return
                val endpoint = CarPlayBonjourEndpoint(
                    service.serviceName,
                    host,
                    service.port,
                    service.bluetoothId,
                )
                interfaceServices.offer(endpoint to address)
            }
        }

    private val registrationListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit

        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "AirPlay NSD registration failed code=$errorCode")
        }

        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "AirPlay NSD unregistration failed code=$errorCode")
        }
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "CarPlay control discovery failed code=$errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "CarPlay control discovery stop failed code=$errorCode")
        }

        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (closed) return
            val name = serviceInfo.serviceName ?: return
            val type = serviceInfo.serviceType ?: CARPLAY_CONTROL_SERVICE_TYPE
            val key = "$type|$name"
            if (!seenServices.add(key)) return
            services.offer(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val name = serviceInfo.serviceName ?: return
            val type = serviceInfo.serviceType ?: CARPLAY_CONTROL_SERVICE_TYPE
            seenServices.remove("$type|$name")
        }
    }

    /**
     * Starts publication and discovery. Calling this more than once is harmless.
     *
     * [onListeningReady] is invoked once responder socket(s) and `_carplay-ctrl._tcp` discovery
     * are ready (Phase 1), without waiting for slow background mDNS announcements.
     */
    @JvmOverloads
    fun start(onListeningReady: () -> Unit = {}) {
        val alreadyReady = synchronized(lifecycleLock) {
            check(!closed) { "CarPlayBonjour is closed" }
            if (started) {
                listeningReadySignaled.get()
            } else {
                started = true
                startingThread = Thread.currentThread()
                null
            }
        }
        if (alreadyReady != null) {
            if (alreadyReady && !closed) onListeningReady()
            return
        }
        try {
            drainPendingCloses()
            val backendToStart: CarPlayMdnsBackend? = synchronized(lifecycleLock) {
                if (closed) return
                multicastLock.acquire()
                if (useInterfaceMdns) {
                    requireNotNull(localAdvertisedAddress) {
                        "Interface mDNS requires a local advertised address"
                    }
                    (mdnsBackend ?: defaultInterfaceMdnsBackend()).also { activeBackend = it }
                } else {
                    null
                }
            }
            if (backendToStart != null) {
                val hostName = "carplay-${config.deviceId.replace(":", "")}"
                val request = CarPlayMdnsRequest(
                    serviceType = AIRPLAY_SERVICE_TYPE,
                    browseServiceType = CARPLAY_CONTROL_SERVICE_TYPE,
                    serviceName = config.deviceName,
                    hostName = hostName,
                    port = config.port,
                    txtRecords = CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
                    advertisedAddresses = advertisedAddresses,
                )
                backendToStart.start(request, createMdnsListener(onListeningReady))
                signalListeningReady(advertisedAddresses, onListeningReady)
            } else {
                synchronized(lifecycleLock) {
                    if (closed) return
                    registerAirPlay()
                    registrationRequested = true
                    nsdManager.discoverServices(
                        CARPLAY_CONTROL_SERVICE_TYPE,
                        NsdManager.PROTOCOL_DNS_SD,
                        discoveryListener,
                    )
                    discoveryRequested = true
                }
                signalListeningReady(emptyList(), onListeningReady)
            }
        } catch (error: Throwable) {
            val backendToClose: CarPlayMdnsBackend?
            synchronized(lifecycleLock) {
                closed = true
                if (registrationRequested) {
                    registrationRequested = false
                    runCatching { nsdManager.unregisterService(registrationListener) }
                }
                if (discoveryRequested) {
                    discoveryRequested = false
                    runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
                }
                worker?.interrupt()
                worker = null
                backendToClose = activeBackend
                activeBackend = null
                publishedFamilies = "none"
                if (multicastLock.isHeld) multicastLock.release()
            }
            if (backendToClose != null) {
                closeBackendAsync(backendToClose)
            }
            throw error
        } finally {
            var shouldClearInterrupt = false
            synchronized(lifecycleLock) {
                if (startingThread === Thread.currentThread()) {
                    startingThread = null
                    shouldClearInterrupt = closeInterruptedStart
                }
            }
            if (shouldClearInterrupt) {
                Thread.interrupted()
            }
        }
    }

    override fun close() {
        val workerToJoin: Thread?
        val backendToClose: CarPlayMdnsBackend?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            if (registrationRequested) {
                registrationRequested = false
                runCatching { nsdManager.unregisterService(registrationListener) }
            }
            if (discoveryRequested) {
                discoveryRequested = false
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
            activeSocket?.let { socket -> runCatching { socket.close() } }
            activeSocket = null
            services.clear()
            interfaceServices.clear()
            discoveryEvents.clear()
            seenServices.clear()
            backendToClose = activeBackend
            activeBackend = null
            publishedFamilies = "none"
            workerToJoin = worker
            worker = null
            workerToJoin?.interrupt()
            if (startingThread != null) {
                closeInterruptedStart = true
                startingThread?.interrupt()
            }
            if (multicastLock.isHeld) multicastLock.release()
        }
        if (backendToClose != null) {
            closeBackendAsync(backendToClose)
        }
        workerToJoin?.let(::joinWorker)
    }

    private fun signalListeningReady(
        publishedAddresses: List<InetAddress>,
        onListeningReady: () -> Unit,
    ) {
        val shouldNotify = synchronized(lifecycleLock) {
            if (closed || !listeningReadySignaled.compareAndSet(false, true)) {
                false
            } else {
                if (useInterfaceMdns) {
                    publishedFamilies = publishedAddresses.joinToString(",") {
                        if (it is Inet4Address) "IPv4" else "IPv6"
                    }
                }
                if (worker == null) {
                    worker = Thread(::runWorker, WORKER_NAME).apply {
                        isDaemon = true
                        start()
                    }
                }
                true
            }
        }
        if (shouldNotify) {
            onListeningReady()
        }
    }

    private fun drainPendingCloses() {
        val previousCloses = synchronized(pendingCloseLock) { pendingCloseThreads.toList() }
        if (previousCloses.isEmpty()) return
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLOSE_JOIN_TIMEOUT_MILLIS)
        for (thread in previousCloses) {
            if (closed) return
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            if (remainingMillis <= 0L) break
            try {
                thread.join(remainingMillis)
            } catch (_: InterruptedException) {
                if (!closed) Thread.currentThread().interrupt()
                return
            }
            if (!thread.isAlive) {
                synchronized(pendingCloseLock) {
                    pendingCloseThreads.remove(thread)
                }
            }
        }
    }

    private fun closeBackendAsync(backend: CarPlayMdnsBackend) {
        val closeThread = Thread(
            {
                try {
                    runCatching { backend.close() }
                } finally {
                    synchronized(pendingCloseLock) {
                        pendingCloseThreads.remove(Thread.currentThread())
                    }
                }
            },
            "carplay-bonjour-close",
        ).apply {
            isDaemon = true
        }
        synchronized(pendingCloseLock) {
            pendingCloseThreads.add(closeThread)
        }
        closeThread.start()
    }

    @Suppress("DEPRECATION")
    private fun registerAirPlay() {
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = config.deviceName
            serviceType = AIRPLAY_SERVICE_TYPE
            port = config.port
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                CarPlayBonjourProtocol.airPlayTxtRecords(config, identity).forEach { (key, value) ->
                    setAttribute(key, value)
                }
            }
            localAdvertisedAddress?.let(::setHost)
        }
        nsdManager.registerService(
            serviceInfo,
            NsdManager.PROTOCOL_DNS_SD,
            registrationListener,
        )
    }

    private fun advertisedHostAddress(): InetAddress? {
        val value = advertisedHost?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val address = try {
            InetAddress.getByName(value.removeSurrounding("[", "]"))
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid advertised host: $value", error)
        }
        require(!address.isLoopbackAddress) {
            "advertisedHost must not be a loopback address"
        }
        require(address !is Inet6Address || address.isLinkLocalAddress) {
            "advertisedHost must be link-local IPv6 or IPv4"
        }
        return address
    }

    private fun runWorker() {
        while (!closed) {
            if (useInterfaceMdns) {
                try {
                    while (true) emit(discoveryEvents.poll() ?: break)
                    val (endpoint, address) = interfaceServices.poll(
                        WORKER_POLL_MILLIS, TimeUnit.MILLISECONDS,
                    ) ?: continue
                    while (true) emit(discoveryEvents.poll() ?: break)
                    val key = "${endpoint.serviceName}|${endpoint.host}|${endpoint.port}"
                    emit(CarPlayBonjourEvent.Resolved(endpoint))
                    val probed = probe(endpoint, address)
                    if (probed == null || probed.error != null) {
                        seenServices.remove(key)
                    }
                    probed?.let(::emit)
                } catch (_: InterruptedException) {
                    return
                } catch (error: Exception) {
                    if (!closed) Log.w(TAG, "Interface CarPlay service handling failed", error)
                }
                continue
            }
            val service = try {
                services.poll(WORKER_POLL_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            } ?: continue
            if (closed) return
            try {
                handleService(service)
            } catch (_: InterruptedException) {
                return
            } catch (error: Exception) {
                if (!closed) Log.w(TAG, "CarPlay control service handling failed", error)
            }
        }
    }

    private fun handleService(service: NsdServiceInfo) {
        val initialName = service.serviceName ?: return
        val key = "${service.serviceType ?: CARPLAY_CONTROL_SERVICE_TYPE}|$initialName"
        var succeeded = false
        try {
            val resolved = resolveWithRetry(service) ?: return
            val address = preferredAddress(resolved) ?: return
            val port = resolved.port
            if (port !in 1..65535) return
            val serviceName = resolved.serviceName ?: initialName
            val host = address.hostAddress ?: return
            val bluetoothId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                resolved.attributes
                    ?.get("id")
                    ?.let(::decodeTxtValue)
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val endpoint = CarPlayBonjourEndpoint(
                serviceName = serviceName,
                host = host,
                port = port,
                bluetoothId = bluetoothId,
            )
            emit(CarPlayBonjourEvent.Resolved(endpoint))
            val probed = probe(endpoint, address)
            if (probed != null && probed.error == null) succeeded = true
            probed?.let(::emit)
        } finally {
            if (!succeeded) seenServices.remove(key)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveWithRetry(service: NsdServiceInfo): NsdServiceInfo? {
        repeat(RESOLVE_ATTEMPTS) { attempt ->
            if (closed) return null
            val latch = CountDownLatch(1)
            val resolved = AtomicReference<NsdServiceInfo?>()
            val failure = AtomicInteger(FAILURE_NONE)
            val listener = object : NsdManager.ResolveListener {
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    resolved.set(serviceInfo)
                    latch.countDown()
                }

                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    failure.set(errorCode)
                    latch.countDown()
                }
            }
            val submitted = try {
                synchronized(lifecycleLock) {
                    if (closed) {
                        false
                    } else {
                        nsdManager.resolveService(service, listener)
                        true
                    }
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "CarPlay control service resolution failed", error)
                false
            }
            if (!submitted) return null
            val completed = try {
                latch.await(RESOLVE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                throw error
            }
            if (!completed) {
                Log.w(TAG, "CarPlay control service resolution timed out")
                return null
            }
            resolved.get()?.let { return it }
            if (failure.get() != NsdManager.FAILURE_ALREADY_ACTIVE) {
                Log.w(TAG, "CarPlay control service resolution failed code=${failure.get()}")
                return null
            }
            if (!closed && attempt + 1 < RESOLVE_ATTEMPTS) {
                Thread.sleep(RESOLVE_RETRY_DELAY_MILLIS)
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun preferredAddress(serviceInfo: NsdServiceInfo): InetAddress? {
        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceInfo.hostAddresses.orEmpty()
        } else {
            listOfNotNull(serviceInfo.host)
        }
        return addresses.firstOrNull { it is Inet6Address && it.isLinkLocalAddress }
            ?.let(::applyLocalScope)
            ?: addresses.firstOrNull { it is Inet4Address }
            ?: addresses.firstOrNull { it is Inet6Address }
            ?: addresses.firstOrNull()
    }

    private fun applyLocalScope(address: InetAddress): InetAddress {
        val scope = advertisedAddresses.filterIsInstance<Inet6Address>()
            .firstOrNull { it.scopeId != 0 }?.scopeId ?: return address
        if (address !is Inet6Address || address.scopeId != 0) return address
        return try {
            Inet6Address.getByAddress(null, address.address, scope)
        } catch (_: Exception) {
            address
        }
    }

    private fun probe(
        endpoint: CarPlayBonjourEndpoint,
        address: InetAddress,
    ): CarPlayBonjourEvent.Probed? {
        var lastError: IOException? = null
        repeat(MAX_PROBE_ATTEMPTS) { attempt ->
            if (closed) return null
            try {
                val statusLine = probeOnce(address, endpoint.port, attempt + 1)
                return CarPlayBonjourEvent.Probed(
                    endpoint = endpoint,
                    attempts = attempt + 1,
                    statusLine = statusLine,
                    error = null,
                )
            } catch (error: IOException) {
                lastError = error
            } catch (error: RuntimeException) {
                lastError = IOException("AirPlay control probe failed", error)
            }
            if (closed) return null
            if (attempt + 1 < MAX_PROBE_ATTEMPTS) {
                Thread.sleep(PROBE_RETRY_DELAY_MILLIS)
            }
        }
        return CarPlayBonjourEvent.Probed(
            endpoint = endpoint,
            attempts = MAX_PROBE_ATTEMPTS,
            statusLine = null,
            error = lastError,
        )
    }

    private fun probeOnce(address: InetAddress, port: Int, attempt: Int): String {
        val socket = Socket()
        var stage = CarPlayBonjourEvent.ProbeProgress.Stage.CONNECTING
        synchronized(lifecycleLock) {
            check(!closed) { "CarPlayBonjour is closed" }
            activeSocket = socket
        }
        try {
            emit(CarPlayBonjourEvent.ProbeProgress(CarPlayBonjourEvent.ProbeProgress.Stage.CONNECTING, attempt, address is Inet6Address))
            sourceAddressFor(address)?.let { socket.bind(InetSocketAddress(it, 0)) }
            socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MILLIS)
            stage = CarPlayBonjourEvent.ProbeProgress.Stage.TCP_CONNECTED
            emit(CarPlayBonjourEvent.ProbeProgress(CarPlayBonjourEvent.ProbeProgress.Stage.TCP_CONNECTED, attempt, address is Inet6Address))
            socket.soTimeout = READ_TIMEOUT_MILLIS
            val host = address.hostAddress
                ?: throw IOException("AirPlay control service has no host address")
            val request = CarPlayBonjourProtocol.connectProbeRequest(
                host = host,
                port = port,
                sourceVersion = config.sourceVersion,
                deviceId = config.deviceId,
            )
            val output = socket.getOutputStream()
            output.write(request.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            stage = CarPlayBonjourEvent.ProbeProgress.Stage.REQUEST_SENT
            emit(CarPlayBonjourEvent.ProbeProgress(CarPlayBonjourEvent.ProbeProgress.Stage.REQUEST_SENT, attempt, address is Inet6Address))
            return readStatusLine(socket.getInputStream())
                ?: throw IOException("AirPlay control probe returned no status line")
        } catch (error: IOException) {
            if (!closed) emit(CarPlayBonjourEvent.ProbeFailed(stage, attempt, error))
            throw error
        } finally {
            synchronized(lifecycleLock) {
                if (activeSocket === socket) activeSocket = null
            }
            runCatching { socket.close() }
        }
    }

    /** Reads up to the first newline. Fails when the host sends more than [MAX_STATUS_LINE_BYTES] without one. */
    private fun readStatusLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        val buffered = BufferedInputStream(input)
        while (true) {
            val next = buffered.read()
            if (next < 0) return if (line.size() == 0) null else line.toString(StandardCharsets.US_ASCII.name())
            if (next == '\n'.code) break
            if (line.size() >= MAX_STATUS_LINE_BYTES) throw IOException("AirPlay control probe status line over $MAX_STATUS_LINE_BYTES bytes")
            line.write(next)
        }
        return line.toString(StandardCharsets.US_ASCII.name()).removeSuffix("\r")
    }

    private fun sourceAddressFor(target: InetAddress): InetAddress? =
        advertisedAddresses.firstOrNull { (it is Inet4Address) == (target is Inet4Address) }

    private fun emit(event: CarPlayBonjourEvent) {
        if (closed) return
        when (event) {
            is CarPlayBonjourEvent.Discovery -> when (event.stage) {
                CarPlayBonjourEvent.Discovery.Stage.ADDED -> addedCount.incrementAndGet()
                CarPlayBonjourEvent.Discovery.Stage.NO_MATCHING_ADDRESS -> addressMismatchCount.incrementAndGet()
                else -> Unit
            }
            is CarPlayBonjourEvent.Resolved -> resolvedCount.incrementAndGet()
            is CarPlayBonjourEvent.ProbeProgress -> {
                if (event.stage == CarPlayBonjourEvent.ProbeProgress.Stage.CONNECTING) probeCount.incrementAndGet()
                lastProbe.set(event.stage.name)
            }
            is CarPlayBonjourEvent.ProbeFailed -> lastProbe.set("failed_after_${event.stage}_${event.error.javaClass.simpleName}")
            is CarPlayBonjourEvent.Probed -> {
                val status = event.statusLine?.let { Regex("^HTTP/\\d(?:\\.\\d)? (\\d{3})(?: |$)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                if (status != null && status in 200..299) successfulProbeCount.incrementAndGet()
                if (event.error == null) lastProbe.set("status_${status ?: "unknown"}")
            }
        }
        try {
            onEvent(event)
        } catch (error: RuntimeException) {
            Log.w(TAG, "CarPlay Bonjour event callback failed", error)
        }
    }

    private fun decodeTxtValue(value: ByteArray): String =
        String(value, StandardCharsets.UTF_8).trimEnd('\u0000')

    private fun defaultInterfaceMdnsBackend(): CarPlayMdnsBackend = Rfc6762MdnsBackend()

    private fun joinWorker(worker: Thread) {
        if (worker === Thread.currentThread()) return
        try {
            worker.join(JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "xcertplay-bonjour"
        const val WORKER_NAME = "carplay-bonjour"
        const val AIRPLAY_SERVICE_TYPE = "_airplay._tcp"
        const val CARPLAY_CONTROL_SERVICE_TYPE = "_carplay-ctrl._tcp"
        const val WORKER_POLL_MILLIS = 500L
        const val RESOLVE_ATTEMPTS = 3
        const val RESOLVE_TIMEOUT_MILLIS = 10_000L
        const val RESOLVE_RETRY_DELAY_MILLIS = 250L
        const val MAX_PROBE_ATTEMPTS = 7
        const val PROBE_RETRY_DELAY_MILLIS = 1_500L
        const val CONNECT_TIMEOUT_MILLIS = 3_000
        const val READ_TIMEOUT_MILLIS = 3_000
        const val MAX_STATUS_LINE_BYTES = 8 * 1024
        const val JOIN_TIMEOUT_MILLIS = 100L
        const val CLOSE_JOIN_TIMEOUT_MILLIS = 1_500L
        const val FAILURE_NONE = -1

        private val pendingCloseLock = Any()
        private val pendingCloseThreads = mutableListOf<Thread>()
    }
}

/**
 * Starts [CarPlayBonjour] on a daemon thread and unblocks [awaitReady] as soon as Phase 1
 * listening and `_carplay-ctrl._tcp` discovery are ready, while propagating any Phase 1 startup
 * failure loudly to the caller waiting before `0x4301 CarPlayStartSession`.
 */
internal class CarPlayBonjourStartGate(
    private val bonjour: CarPlayBonjour,
    private val onListeningReady: (elapsedMillis: Long) -> Unit = {},
    private val onStarted: (elapsedMillis: Long) -> Unit = {},
    private val onPostReadyFailure: (Throwable) -> Unit = {},
) {
    private val listeningReady = AtomicBoolean(false)
    private val readyLatch = CountDownLatch(1)
    private val startError = AtomicReference<Throwable?>()
    private val started = AtomicBoolean(false)

    fun startAsync(): CarPlayBonjourStartGate {
        if (!started.compareAndSet(false, true)) return this
        Thread(
            {
                val startedAtNanos = System.nanoTime()
                try {
                    bonjour.start(
                        onListeningReady = {
                            if (listeningReady.compareAndSet(false, true)) {
                                runCatching { onListeningReady(elapsedMillis(startedAtNanos)) }
                                readyLatch.countDown()
                            }
                        },
                    )
                    if (listeningReady.get()) {
                        runCatching { onStarted(elapsedMillis(startedAtNanos)) }
                    }
                } catch (error: Throwable) {
                    if (!listeningReady.get()) {
                        startError.compareAndSet(null, error)
                    } else {
                        runCatching { onPostReadyFailure(error) }
                    }
                } finally {
                    readyLatch.countDown()
                }
            },
            "carplay-bonjour-start",
        ).apply {
            isDaemon = true
            start()
        }
        return this
    }

    fun awaitReady(timeoutMillis: Long) {
        if (!readyLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
            throw IOException("Timed out waiting for Bonjour advertisement")
        }
        startError.get()?.let { throw it }
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)
}
