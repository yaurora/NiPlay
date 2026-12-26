package com.shilapi.xcertplay.network

import java.io.Closeable
import java.net.InetAddress

/**
 * Service publication and browse configuration passed by [CarPlayBonjour] to a [CarPlayMdnsBackend].
 *
 * Kept independent of Android NSD types so [Rfc6762MdnsBackend] and test fakes share one seam
 * without changing [CarPlayBonjour] or `CarPlayController`.
 */
data class CarPlayMdnsRequest(
    val serviceType: String,
    val browseServiceType: String,
    val serviceName: String,
    val hostName: String,
    val port: Int,
    val txtRecords: Map<String, String>,
    val advertisedAddresses: List<InetAddress>,
)

/** A peer service resolved by a [CarPlayMdnsBackend] on one bound address family. */
data class CarPlayMdnsResolvedService(
    val serviceName: String,
    val registryAddress: InetAddress,
    val addresses: List<InetAddress>,
    val port: Int,
    val bluetoothId: String?,
)

/**
 * Lifecycle and discovery callbacks delivered by a [CarPlayMdnsBackend].
 *
 * Callbacks may arrive on backend worker threads and must stay non-blocking.
 */
interface CarPlayMdnsListener {
    /**
     * Phase 1 readiness: responder socket(s) and browse listener are bound/listening and ready to
     * answer queries and receive discovery events, even while full RFC 6762 probing/announcement
     * continues asynchronously in the background.
     */
    fun onListeningReady(publishedAddresses: List<InetAddress>) {}

    /** Phase 2 completion: service advertisement finished announcing across all addresses. */
    fun onPublished(publishedAddresses: List<InetAddress>) {}

    /** Asynchronous publication error occurring after Phase 1 listening was already ready. */
    fun onPublishFailed(address: InetAddress, error: Throwable) {}

    /** A matching browse service instance was discovered before full address/port resolution. */
    fun onServiceAdded(serviceName: String)

    /** A matching browse service instance resolved to one or more addresses and a port. */
    fun onServiceResolved(service: CarPlayMdnsResolvedService)

    /** A previously discovered browse service instance disappeared. */
    fun onServiceRemoved(serviceName: String)
}

/**
 * Pluggable interface-bound mDNS responder and browser seam used by [CarPlayBonjour].
 *
 * Contract:
 * - [start] binds sockets and attaches discovery for all [CarPlayMdnsRequest.advertisedAddresses]
 *   (concurrently when multiple addresses are supplied), invokes [CarPlayMdnsListener.onListeningReady]
 *   as soon as listening and discovery are ready, and runs slow announcement work asynchronously.
 * - Fatal startup errors (such as bind failures) clean up partially created resources and throw
 *   from [start] without invoking [CarPlayMdnsListener.onListeningReady].
 * - [close] is idempotent, suppresses further listener callbacks immediately, and releases resources.
 */
interface CarPlayMdnsBackend : Closeable {
    fun start(request: CarPlayMdnsRequest, listener: CarPlayMdnsListener)
}
