package com.shilapi.ntda3widi

import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.BindException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class ArpNeighbor(
    val ipAddress: String,
    val macAddress: String,
    val flags: String,
    val device: String,
)

internal data class ProbeHit(
    val remoteIp: String,
    val remotePort: Int,
    val requestSummary: String,
    val timestampMillis: Long,
    val totalHits: Int,
)

private val WHITESPACE_REGEX = Regex("\\s+")
private const val ZERO_MAC = "00:00:00:00:00:00"

internal fun parseArpNeighbors(lines: List<String>, interfaceName: String): List<ArpNeighbor> {
    if (interfaceName.isBlank() || lines.size <= 1) return emptyList()
    val result = mutableListOf<ArpNeighbor>()
    for (rawLine in lines.drop(1)) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        val columns = line.split(WHITESPACE_REGEX)
        if (columns.size < 6) continue
        val ip = columns[0]
        val flags = columns[2]
        val mac = columns[3]
        val device = columns[5]
        if (device != interfaceName) continue
        if (flags.equals("0x0", ignoreCase = true)) continue
        if (mac == ZERO_MAC) continue
        result += ArpNeighbor(
            ipAddress = ip,
            macAddress = mac,
            flags = flags,
            device = device,
        )
    }
    return result
}

internal fun readArpNeighbors(
    interfaceName: String,
    arpFile: File = File("/proc/net/arp"),
): List<ArpNeighbor> {
    if (interfaceName.isBlank() || !arpFile.isFile) return emptyList()
    val lines = runCatching { arpFile.readLines() }.getOrDefault(emptyList())
    return parseArpNeighbors(lines, interfaceName)
}

internal fun readInterfaceIpv4Addresses(interfaceName: String): List<Inet4Address> {
    if (interfaceName.isBlank()) return emptyList()
    return runCatching {
        val nif = NetworkInterface.getByName(interfaceName) ?: return emptyList()
        Collections.list(nif.inetAddresses)
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress }
    }.getOrDefault(emptyList())
}

internal fun redactPassphrase(passphrase: String?): String =
    if (passphrase.isNullOrEmpty()) "<empty>" else "<redacted len=${passphrase.length}>"

internal fun redactMac(mac: String?): String {
    if (mac.isNullOrBlank()) return "<none>"
    val parts = mac.trim().split(':')
    return if (parts.size == 6) {
        "xx:xx:xx:xx:${parts[4]}:${parts[5]}"
    } else {
        "<redacted>"
    }
}

/**
 * Minimal TCP/HTTP probe listener bound strictly to the active P2P group's live IPv4 address.
 * Counts both full browser HTTP requests and bare TCP connect/close handshakes without ever
 * echoing passphrases or secrets.
 */
internal class WidiProbeServer(
    val bindAddress: Inet4Address,
    preferredPort: Int = DEFAULT_PORT,
    private val statusSupplier: () -> String,
    private val onHit: (ProbeHit) -> Unit,
) : Closeable {

    private val serverSocket: ServerSocket = openServerSocket(bindAddress, preferredPort)
    private val closed = AtomicBoolean(false)
    private val hitCounter = AtomicInteger(0)
    private val clientExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "widi-probe-client").apply { isDaemon = true }
    }
    private val acceptThread: Thread = Thread(
        { runAcceptLoop() },
        "widi-probe-${bindAddress.hostAddress}:${serverSocket.localPort}",
    ).apply {
        isDaemon = true
        start()
    }

    val port: Int
        get() = serverSocket.localPort

    val hits: Int
        get() = hitCounter.get()

    private fun runAcceptLoop() {
        while (!closed.get() && !serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            if (closed.get()) {
                runCatching { socket.close() }
                break
            }
            runCatching {
                clientExecutor.execute { handleClient(socket) }
            }.onFailure {
                runCatching { socket.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = CLIENT_READ_TIMEOUT_MS
            val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
            val remotePort = socket.port
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val firstLine = try {
                reader.readLine()
            } catch (_: SocketTimeoutException) {
                null
            } catch (_: IOException) {
                null
            }
            val requestSummary = firstLine?.trim()?.takeIf { it.isNotEmpty() } ?: "<tcp-connect-only>"
            val totalHits = hitCounter.incrementAndGet()
            val hit = ProbeHit(
                remoteIp = remoteIp,
                remotePort = remotePort,
                requestSummary = requestSummary,
                timestampMillis = System.currentTimeMillis(),
                totalHits = totalHits,
            )
            onHit(hit)

            val nonSecretStatus = escapeHtml(statusSupplier())
            val html = buildString {
                append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
                append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                append("<title>NTDA3 Wi-Di Probe</title></head><body style=\"font-family:sans-serif;padding:16px;\">")
                append("<h2>NTDA3 Wi-Di 连接测试成功 / Link Verified</h2>")
                append("<p>Server: ").append(escapeHtml(bindAddress.hostAddress ?: "")).append(':').append(port).append("</p>")
                append("<p>Client: ").append(escapeHtml(remoteIp)).append(':').append(remotePort).append("</p>")
                append("<p>Hit #: ").append(totalHits).append("</p>")
                append("<p>Request: <code>").append(escapeHtml(requestSummary)).append("</code></p>")
                append("<pre>").append(nonSecretStatus).append("</pre>")
                append("</body></html>")
            }
            val bodyBytes = html.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n\r\n"
            runCatching {
                val out = socket.getOutputStream()
                out.write(headers.toByteArray(Charsets.US_ASCII))
                out.write(bodyBytes)
                out.flush()
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        acceptThread.interrupt()
        clientExecutor.shutdownNow()
    }

    companion object {
        const val DEFAULT_PORT = 8899
        private const val CLIENT_READ_TIMEOUT_MS = 1_500

        private fun openServerSocket(bindAddress: Inet4Address, preferredPort: Int): ServerSocket {
            val primary = ServerSocket()
            return try {
                primary.reuseAddress = true
                primary.bind(InetSocketAddress(bindAddress, preferredPort), 8)
                primary
            } catch (error: BindException) {
                runCatching { primary.close() }
                if (preferredPort == 0) throw error
                val fallback = ServerSocket()
                try {
                    fallback.reuseAddress = true
                    fallback.bind(InetSocketAddress(bindAddress, 0), 8)
                    fallback
                } catch (fallbackError: Throwable) {
                    runCatching { fallback.close() }
                    throw fallbackError
                }
            } catch (error: Throwable) {
                runCatching { primary.close() }
                throw error
            }
        }

        private fun escapeHtml(text: String): String = buildString(text.length) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }
    }
}
