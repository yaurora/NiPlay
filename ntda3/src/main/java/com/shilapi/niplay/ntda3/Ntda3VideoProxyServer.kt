package com.shilapi.niplay.ntda3

import android.util.Log
import com.shilapi.xcertplay.airplay.VideoInCar
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/** Specific failure classification surfaced to diagnostics and driver toasts. */
internal enum class Ntda3VideoFailureReason {
    FAIRPLAY_DRM,
    NO_NETWORK,
    TLS_ERROR,
    UNSUPPORTED_SCHEME,
    IPHONE_TIMEOUT,
    UPSTREAM_HTTP,
    DECODER,
    UNKNOWN,
}

/**
 * Pure API-19 loopback HTTP proxy for [Ntda3VideoPlayerActivity] (`android.media.MediaPlayer`).
 *
 * Bridges two gaps on Android 4.4 (KitKat) head units without adding ExoPlayer / API 21+ deps:
 * 1. Resolves iOS app custom-scheme media / HLS manifests / AES-128 keys through the iPhone's
 *    `unhandledURL` resource-loader channel ([resolveOnIphone]), matching `:common` `CarPlayVideo`.
 * 2. Routes `https://` streams through [Ntda3OtaTls] (TLSv1.2 + modern public root CAs) and
 *    rewrites HLS `.m3u8` playlists back through `127.0.0.1` so Stagefright / NuPlayer can play
 *    modern streams while detecting FairPlay DRM (`skd://` / `SAMPLE-AES`) cleanly.
 */
internal class Ntda3VideoProxyServer(
    private val resolveOnIphone: (String) -> Ntda3VideoInCar.LoadedUrl?,
    private val onFailure: (Ntda3VideoFailureReason, String) -> Unit = { _, _ -> },
    private val openConnection: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    private val resolveHostAddresses: (String) -> Array<InetAddress> = { host ->
        InetAddress.getAllByName(host)
    },
    private val allowLoopbackUpstreamForTest: Boolean = false,
) : Closeable {
    private class ClientDisconnectedException(cause: IOException) : IOException(cause)

    private val closed = AtomicBoolean(false)
    private val token: String = randomToken()
    private val tokenBytes: ByteArray = token.toByteArray(Charsets.UTF_8)
    private val workerIndex = AtomicInteger(1)
    private val workers = ThreadPoolExecutor(
        MAX_WORKERS,
        MAX_WORKERS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>(MAX_PENDING_REQUESTS),
        ThreadFactory { task ->
            Thread(task, "ntda3-video-proxy-${workerIndex.getAndIncrement()}").apply { isDaemon = true }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile var port: Int = -1
        private set

    fun start(): Int {
        synchronized(this) {
            if (closed.get()) throw IllegalStateException("Ntda3VideoProxyServer is closed")
            if (serverSocket != null && port > 0) return port
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val bound = ServerSocket(0, 16, loopback)
            serverSocket = bound
            port = bound.localPort
            Thread({ acceptLoop(bound) }, "ntda3-video-proxy-accept").apply {
                isDaemon = true
                start()
            }
            return port
        }
    }

    fun buildPlaybackUrl(targetUrl: String, streaming: Boolean): String? {
        if (!VideoInCar.isPlayableUrl(targetUrl, iphoneLoadsAppSchemes = true)) return null
        val localPort = if (port > 0) port else runCatching { start() }.getOrNull() ?: return null
        val suffix = if (streaming || looksLikePlaylistUrl(targetUrl)) PLAYLIST_ENDPOINT else MEDIA_ENDPOINT
        val encoded = URLEncoder.encode(targetUrl, UTF8)
        return "http://127.0.0.1:$localPort/$token/$suffix?u=$encoded"
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val socket = synchronized(this) {
            val s = serverSocket
            serverSocket = null
            port = -1
            s
        }
        runCatching { socket?.close() }
        workers.shutdownNow()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!closed.get()) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                if (closed.get()) return
                continue
            }
            try {
                workers.execute { handleClient(client) }
            } catch (_: Throwable) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MILLIS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val req = readRequest(input) ?: return
            if (req.method != "GET" && req.method != "HEAD") {
                writeSimpleResponse(output, 405, "Method Not Allowed", "method not allowed")
                return
            }
            val parsedTarget = parseAuthorizedTarget(req.pathAndQuery)
            if (parsedTarget == null) {
                writeSimpleResponse(output, 403, "Forbidden", "forbidden")
                return
            }
            val (endpoint, targetUrl) = parsedTarget
            val isPlaylistHint = endpoint == PLAYLIST_ENDPOINT
            serveTarget(
                initialUrl = targetUrl,
                method = req.method,
                rangeHeader = req.headers["range"],
                isPlaylistHint = isPlaylistHint,
                output = output,
            )
        } catch (_: IOException) {
            // Stagefright / MediaPlayer routinely aborts sockets on seek or close.
        } catch (error: Throwable) {
            Log.w(TAG, "Video proxy request failed: ${error.javaClass.simpleName}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private data class HttpRequest(
        val method: String,
        val pathAndQuery: String,
        val headers: Map<String, String>,
    )

    private fun readRequest(input: InputStream): HttpRequest? {
        val raw = ByteArrayOutputStream()
        var matched = 0
        while (raw.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            raw.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null
        val text = String(raw.toByteArray(), Charsets.US_ASCII)
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull()?.split(" ") ?: return null
        if (requestLine.size < 2) return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase(Locale.US)] = line.substring(colon + 1).trim()
        }
        return HttpRequest(
            method = requestLine[0].uppercase(Locale.US),
            pathAndQuery = requestLine[1],
            headers = headers,
        )
    }

    private fun parseAuthorizedTarget(pathAndQuery: String): Pair<String, String>? {
        val qIndex = pathAndQuery.indexOf('?')
        if (qIndex < 0) return null
        val path = pathAndQuery.substring(0, qIndex)
        val query = pathAndQuery.substring(qIndex + 1)
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size != 2) return null
        val reqToken = segments[0]
        val endpoint = segments[1]
        if (!MessageDigest.isEqual(reqToken.toByteArray(Charsets.UTF_8), tokenBytes)) return null
        if (endpoint != MEDIA_ENDPOINT && endpoint != PLAYLIST_ENDPOINT) return null
        val rawUrl = query.split('&')
            .firstOrNull { it.startsWith("u=") }
            ?.substring(2)
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val decoded = runCatching { URLDecoder.decode(rawUrl, UTF8) }.getOrNull() ?: return null
        return endpoint to decoded
    }

    private fun serveTarget(
        initialUrl: String,
        method: String,
        rangeHeader: String?,
        isPlaylistHint: Boolean,
        output: OutputStream,
    ) {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            if (!isAllowedUpstreamUrl(currentUrl)) {
                val scheme = currentUrl.substringBefore(':', "").lowercase(Locale.US)
                val reason = if (scheme == "skd") {
                    Ntda3VideoFailureReason.FAIRPLAY_DRM
                } else {
                    Ntda3VideoFailureReason.UNSUPPORTED_SCHEME
                }
                onFailure(reason, "blocked video URL scheme=$scheme")
                writeSimpleResponse(output, 403, "Forbidden", "unsupported target")
                return
            }
            val scheme = currentUrl.substringBefore(':', "").lowercase(Locale.US)
            if (scheme == "http" || scheme == "https") {
                val redirectNext = serveHttpUpstream(
                    urlString = currentUrl,
                    method = method,
                    rangeHeader = rangeHeader,
                    isPlaylistHint = isPlaylistHint,
                    output = output,
                )
                if (redirectNext == null) return
                currentUrl = redirectNext
                redirects++
                continue
            }
            val loaded = resolveOnIphone(currentUrl)
            if (loaded == null) {
                onFailure(Ntda3VideoFailureReason.IPHONE_TIMEOUT, "iPhone did not resolve $scheme URL")
                writeSimpleResponse(output, 504, "Gateway Timeout", "iphone loader timeout")
                return
            }
            val redirectLocation = loaded.location?.trim()?.takeIf { it.isNotEmpty() }
            if (redirectLocation != null) {
                currentUrl = resolveRelativeUri(currentUrl, redirectLocation)
                redirects++
                continue
            }
            val status = loaded.status
            if (status != null && status != 0 && status !in 200..299) {
                onFailure(Ntda3VideoFailureReason.UPSTREAM_HTTP, "iPhone loader returned HTTP $status")
                writeSimpleResponse(output, 502, "Bad Gateway", "iphone loader status $status")
                return
            }
            val data = loaded.data
            if (data == null) {
                onFailure(Ntda3VideoFailureReason.IPHONE_TIMEOUT, "iPhone returned empty body for $scheme URL")
                writeSimpleResponse(output, 502, "Bad Gateway", "empty iphone body")
                return
            }
            if (looksLikePlaylistBytes(currentUrl, loaded.contentType, data, isPlaylistHint)) {
                servePlaylistText(String(data, Charsets.UTF_8), currentUrl, method, output)
            } else {
                serveBytesWithRange(
                    data = data,
                    contentType = loaded.contentType ?: guessContentType(currentUrl),
                    method = method,
                    rangeHeader = rangeHeader,
                    output = output,
                )
            }
            return
        }
        onFailure(Ntda3VideoFailureReason.UPSTREAM_HTTP, "too many redirects")
        writeSimpleResponse(output, 502, "Bad Gateway", "too many redirects")
    }

    /**
     * Serves an `http://` or `https://` upstream request. Returns a non-null redirect target if the
     * upstream replied with 3xx `Location`, or `null` once a response has been written to [output].
     */
    private fun serveHttpUpstream(
        urlString: String,
        method: String,
        rangeHeader: String?,
        isPlaylistHint: Boolean,
        output: OutputStream,
    ): String? {
        var connection: HttpURLConnection? = null
        var headersSent = false
        try {
            val url = URL(urlString)
            if (!allowLoopbackUpstreamForTest) {
                val resolved = resolveHostAddresses(url.host)
                if (resolved.any(::isDisallowedAddress)) {
                    onFailure(Ntda3VideoFailureReason.UNSUPPORTED_SCHEME, "blocked local address for host")
                    writeSimpleResponse(output, 403, "Forbidden", "unsupported target")
                    return null
                }
            }
            connection = openConnection(url)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            val wantPlaylist = looksLikePlaylistUrl(urlString) || (isPlaylistHint && rangeHeader.isNullOrBlank())
            connection.requestMethod = if (method == "HEAD" && !wantPlaylist) "HEAD" else "GET"
            if (!wantPlaylist && !rangeHeader.isNullOrBlank()) {
                connection.setRequestProperty("Range", rangeHeader)
            }
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code in REDIRECT_CODES) {
                val loc = connection.getHeaderField("Location")?.trim()?.takeIf { it.isNotEmpty() }
                if (loc != null) {
                    return resolveRelativeUri(urlString, loc)
                }
            }
            if (code !in 200..299) {
                onFailure(Ntda3VideoFailureReason.UPSTREAM_HTTP, "upstream HTTP $code")
                writeSimpleResponse(output, 502, "Bad Gateway", "upstream HTTP $code")
                return null
            }
            val contentType = connection.contentType
            val contentLength = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
            val contentRange = connection.getHeaderField("Content-Range")
            val acceptRanges = connection.getHeaderField("Accept-Ranges")
            val isM3u8ByMeta = looksLikePlaylistUrl(urlString) || isM3u8ContentType(contentType)
            if (isM3u8ByMeta || (wantPlaylist && (contentLength == null || contentLength <= MAX_PLAYLIST_BYTES))) {
                BufferedInputStream(connection.inputStream).use { input ->
                    if (isM3u8ByMeta) {
                        val bytes = readBounded(input, MAX_PLAYLIST_BYTES)
                        if (bytes == null) {
                            onFailure(Ntda3VideoFailureReason.UPSTREAM_HTTP, "playlist exceeds $MAX_PLAYLIST_BYTES bytes")
                            writeSimpleResponse(output, 502, "Bad Gateway", "playlist too large")
                            return null
                        }
                        servePlaylistText(String(bytes, Charsets.UTF_8), urlString, method, output) {
                            headersSent = true
                        }
                        return null
                    }
                    // Ambiguous playlist hint (e.g. CarPlay marked mediaType=streaming on an extensionless URL):
                    // peek leading bytes so MP4/TS streams stay zero-buffer while #EXTM3U playlists get rewritten.
                    input.mark(HLS_MAGIC_BYTES.size + 16)
                    val probe = ByteArray(HLS_MAGIC_BYTES.size + 16)
                    val probeRead = readFullyUpTo(input, probe)
                    input.reset()
                    if (startsWithExtM3u(probe, probeRead)) {
                        val bytes = readBounded(input, MAX_PLAYLIST_BYTES)
                        if (bytes == null) {
                            onFailure(Ntda3VideoFailureReason.UPSTREAM_HTTP, "playlist exceeds $MAX_PLAYLIST_BYTES bytes")
                            writeSimpleResponse(output, 502, "Bad Gateway", "playlist too large")
                            return null
                        }
                        servePlaylistText(String(bytes, Charsets.UTF_8), urlString, method, output) {
                            headersSent = true
                        }
                        return null
                    }
                    streamBody(
                        statusCode = code,
                        contentType = contentType ?: guessContentType(urlString),
                        contentLength = contentLength,
                        contentRange = contentRange,
                        acceptRanges = acceptRanges,
                        method = method,
                        input = input,
                        output = output,
                        onHeadersSent = { headersSent = true },
                    )
                }
                return null
            }
            if (method == "HEAD") {
                streamBody(
                    statusCode = code,
                    contentType = contentType ?: guessContentType(urlString),
                    contentLength = contentLength,
                    contentRange = contentRange,
                    acceptRanges = acceptRanges,
                    method = method,
                    input = null,
                    output = output,
                    onHeadersSent = { headersSent = true },
                )
            } else {
                connection.inputStream.use { input ->
                    streamBody(
                        statusCode = code,
                        contentType = contentType ?: guessContentType(urlString),
                        contentLength = contentLength,
                        contentRange = contentRange,
                        acceptRanges = acceptRanges,
                        method = method,
                        input = input,
                        output = output,
                        onHeadersSent = { headersSent = true },
                    )
                }
            }
            return null
        } catch (_: ClientDisconnectedException) {
            // Stagefright / MediaPlayer routinely aborts local sockets on seek, pause, or close.
            return null
        } catch (error: SSLException) {
            if (!closed.get()) {
                onFailure(Ntda3VideoFailureReason.TLS_ERROR, "TLS error: ${error.message ?: error.javaClass.simpleName}")
            }
            if (!headersSent) writeSimpleResponse(output, 502, "Bad Gateway", "tls handshake failed")
            return null
        } catch (error: UnknownHostException) {
            if (!closed.get()) {
                onFailure(Ntda3VideoFailureReason.NO_NETWORK, "no DNS/internet for upstream host")
            }
            if (!headersSent) writeSimpleResponse(output, 502, "Bad Gateway", "host unreachable")
            return null
        } catch (error: NoRouteToHostException) {
            if (!closed.get()) {
                onFailure(Ntda3VideoFailureReason.NO_NETWORK, "no network route to upstream host")
            }
            if (!headersSent) writeSimpleResponse(output, 502, "Bad Gateway", "no route to host")
            return null
        } catch (error: ConnectException) {
            if (!closed.get()) {
                onFailure(Ntda3VideoFailureReason.NO_NETWORK, "upstream connect failed")
            }
            if (!headersSent) writeSimpleResponse(output, 502, "Bad Gateway", "connect failed")
            return null
        } catch (error: SocketTimeoutException) {
            if (!closed.get()) {
                onFailure(Ntda3VideoFailureReason.NO_NETWORK, "upstream timed out")
            }
            if (!headersSent) writeSimpleResponse(output, 504, "Gateway Timeout", "upstream timed out")
            return null
        } catch (error: IOException) {
            if (!closed.get()) {
                onFailure(Ntda3VideoFailureReason.NO_NETWORK, "upstream I/O error: ${error.javaClass.simpleName}")
            }
            if (!headersSent) writeSimpleResponse(output, 502, "Bad Gateway", "upstream io error")
            return null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun servePlaylistText(
        playlist: String,
        baseUrl: String,
        method: String,
        output: OutputStream,
        onHeadersSent: () -> Unit = {},
    ) {
        if (containsFairPlayDrm(playlist)) {
            onFailure(Ntda3VideoFailureReason.FAIRPLAY_DRM, "HLS stream uses FairPlay/SAMPLE-AES DRM")
            writeSimpleResponse(output, 415, "Unsupported Media Type", "fairplay drm unsupported")
            return
        }
        val rewritten = rewriteHlsPlaylist(playlist, baseUrl)
        val bytes = rewritten.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/vnd.apple.mpegurl\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headers.toByteArray(Charsets.US_ASCII))
            onHeadersSent()
            if (method != "HEAD") {
                output.write(bytes)
            }
            output.flush()
        } catch (error: IOException) {
            throw ClientDisconnectedException(error)
        }
    }

    private fun serveBytesWithRange(
        data: ByteArray,
        contentType: String,
        method: String,
        rangeHeader: String?,
        output: OutputStream,
    ) {
        val total = data.size.toLong()
        val range = parseByteRange(rangeHeader, total)
        if (rangeHeader != null && range == null) {
            val head = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                "Content-Range: bytes */$total\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            output.write(head.toByteArray(Charsets.US_ASCII))
            output.flush()
            return
        }
        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1L).coerceAtLeast(0L)
        val length = if (total == 0L) 0L else (end - start + 1L)
        val statusLine = if (range != null) "206 Partial Content" else "200 OK"
        val safeContentType = sanitizeHeaderValue(contentType).ifEmpty { "application/octet-stream" }
        val headers = buildString {
            append("HTTP/1.1 ").append(statusLine).append("\r\n")
            append("Content-Type: ").append(safeContentType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (range != null) {
                append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
            }
            append("Content-Length: ").append(length).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        if (method != "HEAD" && length > 0L) {
            output.write(data, start.toInt(), length.toInt())
        }
        output.flush()
    }

    private fun streamBody(
        statusCode: Int,
        contentType: String,
        contentLength: Long?,
        contentRange: String?,
        acceptRanges: String?,
        method: String,
        input: InputStream?,
        output: OutputStream,
        onHeadersSent: () -> Unit = {},
    ) {
        val reason = if (statusCode == 206) "Partial Content" else "OK"
        val safeContentType = sanitizeHeaderValue(contentType).ifEmpty { "application/octet-stream" }
        val safeContentRange = contentRange?.let(::sanitizeHeaderValue)
        val safeAcceptRanges = acceptRanges?.let(::sanitizeHeaderValue)
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(safeContentType).append("\r\n")
            if (contentLength != null && contentLength >= 0L) {
                append("Content-Length: ").append(contentLength).append("\r\n")
            }
            if (!safeContentRange.isNullOrBlank()) {
                append("Content-Range: ").append(safeContentRange).append("\r\n")
            }
            if (!safeAcceptRanges.isNullOrBlank()) {
                append("Accept-Ranges: ").append(safeAcceptRanges).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.flush()
        } catch (error: IOException) {
            throw ClientDisconnectedException(error)
        }
        onHeadersSent()
        if (method != "HEAD" && input != null) {
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            while (!closed.get()) {
                val read = input.read(buf)
                if (read < 0) break
                try {
                    output.write(buf, 0, read)
                } catch (error: IOException) {
                    throw ClientDisconnectedException(error)
                }
            }
        }
        try {
            output.flush()
        } catch (error: IOException) {
            throw ClientDisconnectedException(error)
        }
    }

    internal fun rewriteHlsPlaylist(playlist: String, baseUrl: String): String {
        val out = StringBuilder(playlist.length + 256)
        val lines = playlist.split('\n')
        var expectVariantPlaylist = false
        for (i in lines.indices) {
            val rawLine = lines[i].trimEnd('\r')
            val trimmed = rawLine.trim()
            val rewrittenLine = when {
                trimmed.isEmpty() -> rawLine
                trimmed.startsWith("#") -> {
                    if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                        expectVariantPlaylist = true
                    }
                    rewriteTagUris(rawLine, baseUrl)
                }
                else -> {
                    val forcePlaylist = expectVariantPlaylist
                    expectVariantPlaylist = false
                    rewriteSingleUri(trimmed, baseUrl, forcePlaylist)
                }
            }
            out.append(rewrittenLine)
            if (i < lines.lastIndex) out.append('\n')
        }
        return out.toString()
    }

    private fun rewriteTagUris(line: String, baseUrl: String): String {
        if (!line.contains("URI=\"")) return line
        val trimmed = line.trimStart()
        val forcePlaylist = trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
            trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)
        val sb = StringBuilder(line.length + 64)
        var cursor = 0
        while (cursor < line.length) {
            val start = line.indexOf("URI=\"", cursor)
            if (start < 0) {
                sb.append(line, cursor, line.length)
                break
            }
            val valueStart = start + 5
            val valueEnd = line.indexOf('"', valueStart)
            if (valueEnd < 0) {
                sb.append(line, cursor, line.length)
                break
            }
            sb.append(line, cursor, valueStart)
            val rawUri = line.substring(valueStart, valueEnd)
            sb.append(rewriteSingleUri(rawUri, baseUrl, forcePlaylist))
            sb.append('"')
            cursor = valueEnd + 1
        }
        return sb.toString()
    }

    private fun rewriteSingleUri(rawUri: String, baseUrl: String, forcePlaylist: Boolean = false): String {
        val resolved = resolveRelativeUri(baseUrl, rawUri)
        return buildPlaybackUrl(resolved, forcePlaylist || looksLikePlaylistUrl(resolved)) ?: rawUri
    }

    internal fun isAllowedUpstreamUrl(url: String): Boolean {
        if (!VideoInCar.isPlayableUrl(url, iphoneLoadsAppSchemes = true)) return false
        val scheme = url.substringBefore(':', "").lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return true
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase(Locale.US)?.trim().orEmpty()
        if (host.isEmpty()) return false
        if (allowLoopbackUpstreamForTest) return true
        if (isLoopbackOrUnspecifiedHost(host)) return false
        return true
    }

    private fun writeSimpleResponse(output: OutputStream, status: Int, reason: String, body: String) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.flush()
        }
    }

    internal companion object {
        private const val TAG = "NiPlay-VideoProxy"
        private const val UTF8 = "UTF-8"
        private const val MEDIA_ENDPOINT = "media"
        private const val PLAYLIST_ENDPOINT = "playlist.m3u8"
        private const val MAX_WORKERS = 6
        private const val MAX_PENDING_REQUESTS = 32
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val MAX_REDIRECTS = 5
        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
        private const val STREAM_CHUNK_BYTES = 16 * 1024
        private const val SOCKET_TIMEOUT_MILLIS = 15_000
        private const val CONNECT_TIMEOUT_MILLIS = 10_000
        private const val READ_TIMEOUT_MILLIS = 15_000
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val HLS_MAGIC_BYTES = "#EXTM3U".toByteArray(Charsets.US_ASCII)

        private fun randomToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val hex = StringBuilder(32)
            for (b in bytes) {
                hex.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
            }
            return hex.toString()
        }

        internal fun containsFairPlayDrm(playlist: String): Boolean {
            val upper = playlist.uppercase(Locale.US)
            if (upper.contains("COM.APPLE.STREAMINGKEYDELIVERY")) return true
            if (upper.contains("URI=\"SKD:")) return true
            if (upper.contains("METHOD=SAMPLE-AES")) return true
            return false
        }

        internal fun looksLikePlaylistUrl(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            return path.endsWith(".m3u8") || path.endsWith(".m3u")
        }

        internal fun isM3u8ContentType(contentType: String?): Boolean {
            val lower = contentType?.lowercase(Locale.US) ?: return false
            return lower.contains("mpegurl") || lower.contains("x-mpegurl")
        }

        private fun looksLikePlaylistBytes(
            url: String,
            contentType: String?,
            data: ByteArray,
            isPlaylistHint: Boolean,
        ): Boolean {
            if (looksLikePlaylistUrl(url) || isM3u8ContentType(contentType)) return true
            if (!isPlaylistHint) return false
            return startsWithExtM3u(data, data.size)
        }

        private fun startsWithExtM3u(data: ByteArray, length: Int): Boolean {
            var offset = 0
            if (length >= 3 && data[0] == 0xEF.toByte() && data[1] == 0xBB.toByte() && data[2] == 0xBF.toByte()) {
                offset = 3
            }
            while (offset < length && (data[offset] == ' '.code.toByte() || data[offset] == '\t'.code.toByte() ||
                    data[offset] == '\r'.code.toByte() || data[offset] == '\n'.code.toByte())
            ) {
                offset++
            }
            if (length - offset < HLS_MAGIC_BYTES.size) return false
            for (i in HLS_MAGIC_BYTES.indices) {
                if (data[offset + i] != HLS_MAGIC_BYTES[i]) return false
            }
            return true
        }

        internal fun resolveRelativeUri(baseUrl: String, ref: String): String {
            val trimmed = ref.trim()
            if (trimmed.contains("://") || trimmed.startsWith("skd:", ignoreCase = true)) return trimmed
            val baseScheme = baseUrl.substringBefore(':', "").lowercase(Locale.US)
            if (baseScheme == "http" || baseScheme == "https") {
                return runCatching { URL(URL(baseUrl), trimmed).toString() }.getOrElse { trimmed }
            }
            return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrElse { trimmed }
        }

        internal fun isDisallowedAddress(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress) return true
            val raw = address.address
            // RFC 1122 0.0.0.0/8 ("this host on this network") and IPv4-mapped loopback/link-local/unspecified.
            if (raw.size == 4) {
                val b0 = raw[0].toInt() and 0xff
                val b1 = raw[1].toInt() and 0xff
                if (b0 == 0 || b0 == 127 || (b0 == 169 && b1 == 254)) return true
            }
            return false
        }

        internal fun isLoopbackOrUnspecifiedHost(rawHost: String): Boolean {
            val host = rawHost.trim().lowercase(Locale.US).removePrefix("[").removeSuffix("]")
            if (host.isEmpty()) return true
            if (host == "localhost" || host.endsWith(".localhost")) return true
            parsePosixIpv4Literal(host)?.let { ipv4 ->
                return isDisallowedAddress(InetAddress.getByAddress(ipv4))
            }
            if (host.contains(':')) {
                val withoutZone = host.substringBefore('%')
                val parsed = runCatching { InetAddress.getByName(withoutZone) }.getOrNull() ?: return true
                return isDisallowedAddress(parsed)
            }
            return false
        }

        /**
         * Parses standard and alternate POSIX `inet_aton` IPv4 host notations (dotted, short `127.1`,
         * single decimal `2130706433`, hex `0x7f000001`, octal `0177.0.0.1`) without DNS lookup.
         */
        private fun parsePosixIpv4Literal(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.isEmpty() || parts.size > 4) return null
            val values = LongArray(parts.size)
            for (i in parts.indices) {
                val part = parts[i]
                if (part.isEmpty()) return null
                val parsed = when {
                    part.startsWith("0x") -> part.substring(2).takeIf { it.isNotEmpty() }?.toLongOrNull(16)
                    part.length > 1 && part.startsWith("0") -> part.substring(1).toLongOrNull(8)
                    else -> part.toLongOrNull(10)
                } ?: return null
                if (parsed < 0L) return null
                values[i] = parsed
            }
            val addrLong = when (values.size) {
                1 -> if (values[0] <= 0xFFFFFFFFL) values[0] else return null
                2 -> if (values[0] <= 0xFFL && values[1] <= 0xFFFFFFL) (values[0] shl 24) or values[1] else return null
                3 -> if (values[0] <= 0xFFL && values[1] <= 0xFFL && values[2] <= 0xFFFFL) {
                    (values[0] shl 24) or (values[1] shl 16) or values[2]
                } else {
                    return null
                }
                else -> if (values[0] <= 0xFFL && values[1] <= 0xFFL && values[2] <= 0xFFL && values[3] <= 0xFFL) {
                    (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
                } else {
                    return null
                }
            }
            return byteArrayOf(
                ((addrLong ushr 24) and 0xFFL).toByte(),
                ((addrLong ushr 16) and 0xFFL).toByte(),
                ((addrLong ushr 8) and 0xFFL).toByte(),
                (addrLong and 0xFFL).toByte(),
            )
        }

        private fun sanitizeHeaderValue(value: String): String =
            value.replace("\r", "").replace("\n", "").trim()

        internal fun parseByteRange(header: String?, totalLength: Long): Pair<Long, Long>? {
            if (header.isNullOrBlank() || totalLength <= 0L) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()
            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull()?.takeIf { it > 0L } ?: return null
                val start = (totalLength - suffix).coerceAtLeast(0L)
                start to (totalLength - 1L)
            } else {
                val start = startStr.toLongOrNull()?.takeIf { it in 0L until totalLength } ?: return null
                val end = if (endStr.isEmpty()) {
                    totalLength - 1L
                } else {
                    endStr.toLongOrNull()?.coerceAtMost(totalLength - 1L) ?: return null
                }
                if (end < start) null else start to end
            }
        }

        private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val read = input.read(buf)
                if (read < 0) return out.toByteArray()
                if (out.size() + read > maxBytes) return null
                out.write(buf, 0, read)
            }
        }

        private fun readFullyUpTo(input: InputStream, target: ByteArray): Int {
            var total = 0
            while (total < target.size) {
                val read = try {
                    input.read(target, total, target.size - total)
                } catch (_: EOFException) {
                    break
                }
                if (read < 0) break
                total += read
            }
            return total
        }

        private fun guessContentType(url: String): String {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            return when {
                path.endsWith(".m3u8") || path.endsWith(".m3u") -> "application/vnd.apple.mpegurl"
                path.endsWith(".ts") -> "video/mp2t"
                path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
                path.endsWith(".m4s") -> "video/iso.segment"
                path.endsWith(".key") -> "application/octet-stream"
                else -> "application/octet-stream"
            }
        }
    }
}
