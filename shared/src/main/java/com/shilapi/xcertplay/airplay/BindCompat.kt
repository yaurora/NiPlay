package com.shilapi.xcertplay.airplay

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException

/**
 * API 19's libcore refuses to bind the IPv6 wildcard literal: "Can't bind to a link-local address
 * without a scope id: /::" (seen on the NTDA3 bench in AirPlay SETUP). Asking for the family-agnostic
 * wildcard is still the right thing on modern devices, so try IPv6 first and fall back to IPv4
 * instead of hard-coding one family.
 */
internal object BindCompat {

    fun datagramAnyPort(): DatagramSocket = try {
        boundDatagram("::")
    } catch (_: SocketException) {
        // The platform refused the IPv6 wildcard; the IPv4 wildcard is the next candidate.
        boundDatagram("0.0.0.0")
    }

    /** One bound UDP socket. A socket whose bind failed is closed here, not left to the caller. */
    private fun boundDatagram(address: String): DatagramSocket {
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(address), 0))
            return socket
        } catch (error: Throwable) {
            runCatching { socket.close() }
            throw error
        }
    }

    /**
     * A TCP listener that comes up on a platform-accepted wildcard.
     *
     * API 19 refuses one of them, so the listener is tried on IPv6 first and only then on IPv4. A
     * listener that came up on IPv6 is not retried: it already accepts both families. The failed
     * attempt always closes its socket, and a failure other than [SocketException] is rethrown as-is
     * instead of silently changing family.
     */
    fun serverAnyPort(backlog: Int, newServer: () -> ServerSocket = { ServerSocket() }): ServerSocket {
        val ipv6 = newServer()
        try {
            bindWildcard(ipv6, "::", backlog)
            return ipv6
        } catch (_: SocketException) {
            // The platform refused the IPv6 wildcard; the IPv4 wildcard is the next candidate.
        }
        val ipv4 = newServer()
        bindWildcard(ipv4, "0.0.0.0", backlog)
        return ipv4
    }

    private fun bindWildcard(socket: ServerSocket, address: String, backlog: Int) {
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(address), 0), backlog)
        } catch (error: Throwable) {
            runCatching { socket.close() }
            throw error
        }
    }

    /**
     * The wildcard address this platform will actually accept, taken from a real UDP bind.
     *
     * Returning `::` just because the probe socket bound somewhere is wrong: [datagramAnyPort] may have
     * fallen back to IPv4, and the caller then binds `::` and fails ("secondary listener failed
     * address=/::" on the NTDA3 bench). It is not a TCP bind address: a TCP listener uses
     * [serverAnyPort].
     */
    fun wildcardAddress(): InetAddress = try {
        boundDatagram("::").close()
        InetAddress.getByName("::")
    } catch (_: Exception) {
        InetAddress.getByName("0.0.0.0")
    }
}
