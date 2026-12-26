package com.shilapi.niplay.ntda3

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class Ntda3VideoProxyServerTest {

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    @Test
    fun servesCustomSchemeViaIphoneLoaderWithStatusZeroHeadAndByteRanges() {
        val payload = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray(Charsets.US_ASCII)
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { url ->
                if (url == "appvid://clip/alpha.mp4") {
                    Ntda3VideoInCar.LoadedUrl(
                        status = 0,
                        data = payload,
                        location = null,
                        contentType = "video/mp4",
                    )
                } else {
                    null
                }
            },
        )
        try {
            val playbackUrl = proxy.buildPlaybackUrl("appvid://clip/alpha.mp4", streaming = false)
            assertNotNull(playbackUrl)
            assertTrue(playbackUrl!!.startsWith("http://127.0.0.1:${proxy.port}/"))
            assertTrue(playbackUrl.contains("/media?u="))

            // Full GET (iPhone status == 0 is treated as success).
            val full = request(playbackUrl, "GET")
            assertEquals(200, full.statusCode)
            assertEquals("video/mp4", full.headers["content-type"])
            assertEquals("bytes", full.headers["accept-ranges"])
            assertArrayEquals(payload, full.body)

            // HEAD returns metadata without body.
            val head = request(playbackUrl, "HEAD")
            assertEquals(200, head.statusCode)
            assertEquals(payload.size.toString(), head.headers["content-length"])
            assertEquals(0, head.body.size)

            // Explicit byte range -> 206 Partial Content.
            val partial = request(playbackUrl, "GET", mapOf("Range" to "bytes=4-9"))
            assertEquals(206, partial.statusCode)
            assertEquals("bytes 4-9/26", partial.headers["content-range"])
            assertEquals("EFGHIJ", String(partial.body, Charsets.US_ASCII))

            // Suffix range -> last 5 bytes.
            val suffix = request(playbackUrl, "GET", mapOf("Range" to "bytes=-5"))
            assertEquals(206, suffix.statusCode)
            assertEquals("bytes 21-25/26", suffix.headers["content-range"])
            assertEquals("VWXYZ", String(suffix.body, Charsets.US_ASCII))

            // Unsatisfiable range -> 416.
            val oob = request(playbackUrl, "GET", mapOf("Range" to "bytes=100-200"))
            assertEquals(416, oob.statusCode)
            assertEquals("bytes */26", oob.headers["content-range"])
        } finally {
            proxy.close()
        }
    }

    @Test
    fun followsCustomSchemeRedirectToHttpUpstreamForwardsRangeAndCapsLoops() {
        val observedRange = AtomicReference<String?>(null)
        val upstreamBytes = "0123456789abcdef".toByteArray(Charsets.US_ASCII)
        val upstream = startUpstreamFixture { path, headers ->
            when (path) {
                "/hop1" -> "HTTP/1.1 302 Found\r\nLocation: /final/stream\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" to ByteArray(0)
                "/final/stream" -> {
                    observedRange.set(headers["range"])
                    if (headers["range"] == "bytes=4-7") {
                        val slice = upstreamBytes.copyOfRange(4, 8)
                        ("HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n" +
                            "Content-Range: bytes 4-7/16\r\nAccept-Ranges: bytes\r\n" +
                            "Content-Length: ${slice.size}\r\nConnection: close\r\n\r\n") to slice
                    } else {
                        ("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\n" +
                            "Content-Length: ${upstreamBytes.size}\r\nConnection: close\r\n\r\n") to upstreamBytes
                    }
                }
                "/loop" -> "HTTP/1.1 302 Found\r\nLocation: /loop\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" to ByteArray(0)
                else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" to ByteArray(0)
            }
        }

        val failures = Collections.synchronizedList(mutableListOf<Ntda3VideoFailureReason>())
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { url ->
                when (url) {
                    "appvid://redirect-me" -> Ntda3VideoInCar.LoadedUrl(
                        status = 302,
                        data = null,
                        location = "http://127.0.0.1:${upstream.port}/hop1",
                    )
                    else -> null
                }
            },
            onFailure = { reason, _ -> failures += reason },
            allowLoopbackUpstreamForTest = true,
        )
        try {
            // Custom scheme -> 302 -> relative /final/stream -> serves full body.
            val playbackUrl = proxy.buildPlaybackUrl("appvid://redirect-me", streaming = true)!!
            assertTrue(playbackUrl.contains("/playlist.m3u8?u="))
            val full = request(playbackUrl, "GET")
            assertEquals(200, full.statusCode)
            assertArrayEquals(upstreamBytes, full.body)

            // Even with streaming=true (/playlist.m3u8 endpoint), a Range seek on an extensionless
            // progressive stream forwards Range and streams 206 Partial Content cleanly.
            val seek = request(playbackUrl, "GET", mapOf("Range" to "bytes=4-7"))
            assertEquals(206, seek.statusCode)
            assertEquals("bytes=4-7", observedRange.get())
            assertEquals("4567", String(seek.body, Charsets.US_ASCII))

            // Redirect loop (>5 hops) fails cleanly with 502 and UPSTREAM_HTTP.
            val loopUrl = proxy.buildPlaybackUrl("http://127.0.0.1:${upstream.port}/loop", streaming = false)!!
            val loopRes = request(loopUrl, "GET")
            assertEquals(502, loopRes.statusCode)
            assertTrue(failures.contains(Ntda3VideoFailureReason.UPSTREAM_HTTP))
        } finally {
            proxy.close()
            upstream.close()
        }
    }

    @Test
    fun rewritesHlsPlaylistsIncludingCustomSchemeAesKeysAndServesThem() {
        val aesKey = ByteArray(16) { (it + 1).toByte() }
        val master = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-KEY:METHOD=AES-128,URI="appkey://keys.local/k1.key"
            #EXT-X-MAP:URI="init/segment0.mp4"
            #EXT-X-STREAM-INF:BANDWIDTH=1200000
            sub/720p.m3u8
            seg001.ts
            https://cdn.example/video/seg002.ts
        """.trimIndent()

        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { url ->
                when (url) {
                    "mainm3u8://stream.local/live/master.m3u8" -> Ntda3VideoInCar.LoadedUrl(
                        status = 200,
                        data = master.toByteArray(Charsets.UTF_8),
                        location = null,
                        contentType = "application/vnd.apple.mpegurl",
                    )
                    "appkey://keys.local/k1.key" -> Ntda3VideoInCar.LoadedUrl(
                        status = 0,
                        data = aesKey,
                        location = null,
                        contentType = "application/octet-stream",
                    )
                    else -> null
                }
            },
        )
        try {
            val playlistUrl = proxy.buildPlaybackUrl("mainm3u8://stream.local/live/master.m3u8", streaming = true)!!
            val rsp = request(playlistUrl, "GET")
            assertEquals(200, rsp.statusCode)
            assertEquals("application/vnd.apple.mpegurl", rsp.headers["content-type"])

            val text = String(rsp.body, Charsets.UTF_8)
            val lines = text.lines()

            val keyLine = lines.first { it.startsWith("#EXT-X-KEY:") }
            val rewrittenKeyUrl = keyLine.substringAfter("URI=\"").substringBefore("\"")
            assertTrue("key URI should route through local proxy: $keyLine",
                rewrittenKeyUrl.startsWith("http://127.0.0.1:${proxy.port}/") && rewrittenKeyUrl.contains("/media?u="))

            // Fetching the rewritten AES-128 key URL serves the raw 16-byte key from iPhone.
            val keyRsp = request(rewrittenKeyUrl, "GET")
            assertEquals(200, keyRsp.statusCode)
            assertArrayEquals(aesKey, keyRsp.body)

            val mapLine = lines.first { it.startsWith("#EXT-X-MAP:") }
            assertTrue(mapLine.contains(URLEncoder.encode("mainm3u8://stream.local/live/init/segment0.mp4", "UTF-8")))

            val variantLine = lines.first { it.contains("720p.m3u8") }
            assertTrue("sub-playlist must use /playlist.m3u8 endpoint: $variantLine",
                variantLine.contains("/playlist.m3u8?u="))
            assertTrue(variantLine.contains(URLEncoder.encode("mainm3u8://stream.local/live/sub/720p.m3u8", "UTF-8")))

            val relSegLine = lines.first { it.contains("seg001.ts") }
            assertTrue(relSegLine.contains("/media?u="))
            assertTrue(relSegLine.contains(URLEncoder.encode("mainm3u8://stream.local/live/seg001.ts", "UTF-8")))

            val absSegLine = lines.first { it.contains("seg002.ts") }
            assertTrue(absSegLine.contains("/media?u="))
            assertTrue(absSegLine.contains(URLEncoder.encode("https://cdn.example/video/seg002.ts", "UTF-8")))
        } finally {
            proxy.close()
        }
    }

    @Test
    fun detectsFairPlayDrmPlaylistsWith415AndReason() {
        val playlists = listOf(
            "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"https://drm.example/k\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\nseg.ts",
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"skd://asset-key-1\"\nseg.ts",
            "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"https://drm.example/k\"\nseg.ts",
        )
        playlists.forEachIndexed { idx, playlist ->
            val reasons = Collections.synchronizedList(mutableListOf<Ntda3VideoFailureReason>())
            val proxy = Ntda3VideoProxyServer(
                resolveOnIphone = {
                    Ntda3VideoInCar.LoadedUrl(200, playlist.toByteArray(Charsets.UTF_8), null, "application/vnd.apple.mpegurl")
                },
                onFailure = { reason, _ -> reasons += reason },
            )
            try {
                val url = proxy.buildPlaybackUrl("drmapp://play/$idx.m3u8", streaming = true)!!
                val rsp = request(url, "GET")
                assertEquals("case $idx must return 415", 415, rsp.statusCode)
                assertTrue("case $idx must report FAIRPLAY_DRM", reasons.contains(Ntda3VideoFailureReason.FAIRPLAY_DRM))
            } finally {
                proxy.close()
            }
        }
    }

    @Test
    fun enforcesTokenMethodSchemeAndLoopbackSsrfBoundaries() {
        val reasons = Collections.synchronizedList(mutableListOf<Ntda3VideoFailureReason>())
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { Ntda3VideoInCar.LoadedUrl(200, byteArrayOf(1, 2, 3), null) },
            onFailure = { reason, _ -> reasons += reason },
            allowLoopbackUpstreamForTest = false,
        )
        try {
            val valid = proxy.buildPlaybackUrl("appvid://clip/1.mp4", streaming = false)!!
            val token = valid.substringAfter("http://127.0.0.1:${proxy.port}/").substringBefore("/")

            // Wrong token -> 403.
            val badTokenUrl = valid.replace(token, "00000000000000000000000000000000")
            assertEquals(403, request(badTokenUrl, "GET").statusCode)

            // Non-GET/HEAD -> 405.
            assertEquals(405, request(valid, "POST").statusCode)

            // Unsafe / local schemes blocked -> 403.
            for (blocked in listOf(
                "file:///etc/hosts",
                "content://media/external/video/1",
                "asset:///clip.mp4",
                "skd://fairplay-key",
                "http://127.0.0.1:8080/internal.mp4",
                "http://localhost/internal.mp4",
                "http://[::1]:9000/internal.mp4",
                "http://0.0.0.0/internal.mp4",
            )) {
                val encoded = URLEncoder.encode(blocked, "UTF-8")
                val reqUrl = "http://127.0.0.1:${proxy.port}/$token/media?u=$encoded"
                assertEquals("must block $blocked", 403, request(reqUrl, "GET").statusCode)
            }
            assertTrue(reasons.contains(Ntda3VideoFailureReason.FAIRPLAY_DRM))
            assertTrue(reasons.contains(Ntda3VideoFailureReason.UNSUPPORTED_SCHEME))
        } finally {
            proxy.close()
        }
    }

    @Test
    fun classifiesNetworkTlsAndIphoneTimeoutFailures() {
        val reasons = Collections.synchronizedList(mutableListOf<Ntda3VideoFailureReason>())
        val mode = AtomicInteger(0)
        val publicAddr = arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { null },
            onFailure = { reason, _ -> reasons += reason },
            openConnection = { url ->
                when (mode.get()) {
                    1 -> throw UnknownHostException("cdn.example")
                    2 -> throw SSLException("handshake failed")
                    else -> url.openConnection() as HttpURLConnection
                }
            },
            resolveHostAddresses = { host ->
                if (mode.get() == 3) throw UnknownHostException(host) else publicAddr
            },
        )
        try {
            // UnknownHostException during connect -> 502 + NO_NETWORK.
            mode.set(1)
            val httpUrl = proxy.buildPlaybackUrl("https://cdn.example/video.mp4", streaming = false)!!
            assertEquals(502, request(httpUrl, "GET").statusCode)
            assertEquals(Ntda3VideoFailureReason.NO_NETWORK, reasons.last())

            // UnknownHostException during DNS pre-resolution -> 502 + NO_NETWORK (not 403).
            mode.set(3)
            assertEquals(502, request(httpUrl, "GET").statusCode)
            assertEquals(Ntda3VideoFailureReason.NO_NETWORK, reasons.last())

            // SSLException -> 502 + TLS_ERROR.
            mode.set(2)
            assertEquals(502, request(httpUrl, "GET").statusCode)
            assertEquals(Ntda3VideoFailureReason.TLS_ERROR, reasons.last())

            // resolveOnIphone == null -> 504 + IPHONE_TIMEOUT.
            val customUrl = proxy.buildPlaybackUrl("myapp://video/timeout", streaming = false)!!
            assertEquals(504, request(customUrl, "GET").statusCode)
            assertEquals(Ntda3VideoFailureReason.IPHONE_TIMEOUT, reasons.last())
        } finally {
            proxy.close()
        }
    }

    @Test
    fun servesConcurrentRequestsWithoutHeadOfLineBlocking() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { url ->
                when (url) {
                    "appvid://slow" -> {
                        firstEntered.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                        Ntda3VideoInCar.LoadedUrl(200, "SLOW".toByteArray(Charsets.US_ASCII), null, "video/mp4")
                    }
                    "appvid://fast" -> Ntda3VideoInCar.LoadedUrl(200, "FAST".toByteArray(Charsets.US_ASCII), null, "video/mp4")
                    else -> null
                }
            },
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val slowUrl = proxy.buildPlaybackUrl("appvid://slow", streaming = false)!!
            val fastUrl = proxy.buildPlaybackUrl("appvid://fast", streaming = false)!!
            val firstFuture = pool.submit<RawHttpResponse> { request(slowUrl, "GET") }
            assertTrue("first request should enter loader", firstEntered.await(2, TimeUnit.SECONDS))

            // Second request must complete concurrently while first is still blocked in-flight.
            val second = pool.submit<RawHttpResponse> { request(fastUrl, "GET") }.get(2, TimeUnit.SECONDS)
            assertEquals(200, second.statusCode)
            assertEquals("FAST", String(second.body, Charsets.US_ASCII))

            releaseFirst.countDown()
            val first = firstFuture.get(2, TimeUnit.SECONDS)
            assertEquals(200, first.statusCode)
            assertEquals("SLOW", String(first.body, Charsets.US_ASCII))
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
            proxy.close()
        }
    }

    @Test
    fun clientAbortDoesNotPolluteFailureStatePostHeaderErrorsDoNotWrite502AndCrlfHeadersAreStripped() {
        val failures = Collections.synchronizedList(mutableListOf<Ntda3VideoFailureReason>())
        val streamClosed = AtomicBoolean(false)
        val abortMode = AtomicInteger(0)
        val publicAddr = arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))

        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { url ->
                if (url == "appvid://crlf") {
                    Ntda3VideoInCar.LoadedUrl(
                        status = 200,
                        data = "OK".toByteArray(Charsets.US_ASCII),
                        location = null,
                        contentType = "video/mp4\r\nX-Injected: evil",
                    )
                } else {
                    null
                }
            },
            onFailure = { reason, _ -> failures += reason },
            resolveHostAddresses = { publicAddr },
            openConnection = { url ->
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy(): Boolean = false
                    override fun getResponseCode(): Int = 200
                    override fun getContentType(): String = "video/mp4\r\nX-Upstream-Injected: bad"
                    override fun getHeaderField(name: String?): String? = when (name?.lowercase()) {
                        "content-length" -> if (abortMode.get() == 1) "4194304" else null
                        else -> null
                    }
                    override fun getInputStream(): InputStream = object : InputStream() {
                        private var reads = 0
                        override fun read(): Int = -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            reads++
                            return if (abortMode.get() == 1) {
                                // Emit large chunks so client closing early triggers Broken pipe on write.
                                if (reads > 512) -1 else {
                                    for (i in 0 until len) b[off + i] = 'A'.code.toByte()
                                    len
                                }
                            } else {
                                if (reads == 1) {
                                    val chunk = "ABCD".toByteArray(Charsets.US_ASCII)
                                    System.arraycopy(chunk, 0, b, off, chunk.size)
                                    chunk.size
                                } else {
                                    throw IOException("upstream dropped mid-stream")
                                }
                            }
                        }

                        override fun close() {
                            streamClosed.set(true)
                        }
                    }
                }
            },
        )
        try {
            // A. Client closes socket mid-stream -> must NOT call onFailure(NO_NETWORK) and must close upstream inputStream.
            abortMode.set(1)
            val streamUrl = proxy.buildPlaybackUrl("https://cdn.example/big.mp4", streaming = false)!!
            val parsed = URL(streamUrl)
            Socket("127.0.0.1", parsed.port).use { sock ->
                sock.soTimeout = 3_000
                val req = "GET ${parsed.path}?${parsed.query} HTTP/1.1\r\nHost: 127.0.0.1:${parsed.port}\r\nConnection: close\r\n\r\n"
                sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                sock.getOutputStream().flush()
                val tiny = ByteArray(128)
                assertTrue(sock.getInputStream().read(tiny) > 0)
            }
            // Wait briefly for proxy worker to observe closed client socket and close upstream stream.
            val deadline = System.currentTimeMillis() + 2_000L
            while (!streamClosed.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue("upstream inputStream must be explicitly closed", streamClosed.get())
            assertTrue("client disconnect must never record NO_NETWORK: $failures", failures.isEmpty())

            // B. Upstream drops AFTER 200 headers were flushed -> body must NOT contain appended HTTP 502 text.
            abortMode.set(2)
            streamClosed.set(false)
            val midDrop = request(streamUrl, "GET")
            assertEquals(200, midDrop.statusCode)
            assertEquals("ABCD", String(midDrop.body, Charsets.US_ASCII))
            assertFalse("must strip CRLF from upstream Content-Type", midDrop.headers.containsKey("x-upstream-injected"))
            assertTrue(streamClosed.get())
            assertEquals(listOf(Ntda3VideoFailureReason.NO_NETWORK), failures)

            // C. CRLF in iPhone Content-Type header is stripped.
            val crlfUrl = proxy.buildPlaybackUrl("appvid://crlf", streaming = false)!!
            val crlfRsp = request(crlfUrl, "GET")
            assertEquals(200, crlfRsp.statusCode)
            assertFalse("must strip CRLF from iPhone Content-Type", crlfRsp.headers.containsKey("x-injected"))
            assertEquals("OK", String(crlfRsp.body, Charsets.US_ASCII))
        } finally {
            proxy.close()
        }
    }

    @Test
    fun blocksAlternateIpNotationsAndDnsResolvingToLocalAddresses() {
        val openCalls = AtomicInteger(0)
        val reasons = Collections.synchronizedList(mutableListOf<Ntda3VideoFailureReason>())
        val dnsResult = AtomicReference<Array<InetAddress>>(
            arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))),
        )
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { null },
            onFailure = { reason, _ -> reasons += reason },
            openConnection = { url ->
                openCalls.incrementAndGet()
                url.openConnection() as HttpURLConnection
            },
            resolveHostAddresses = { dnsResult.get() },
            allowLoopbackUpstreamForTest = false,
        )
        try {
            val valid = proxy.buildPlaybackUrl("appvid://seed", streaming = false)!!
            val token = valid.substringAfter("http://127.0.0.1:${proxy.port}/").substringBefore("/")

            // Alternate IP encodings blocked before any DNS or connect attempt.
            for (target in listOf(
                "http://2130706433/secret.mp4",
                "http://0x7f000001/secret.mp4",
                "http://127.1/secret.mp4",
                "http://0177.0.0.1/secret.mp4",
                "http://0/secret.mp4",
                "http://169.254.169.254/latest/meta-data",
                "http://[::ffff:127.0.0.1]/secret.mp4",
                "http://[fe80::1]/secret.mp4",
            )) {
                val encoded = URLEncoder.encode(target, "UTF-8")
                val reqUrl = "http://127.0.0.1:${proxy.port}/$token/media?u=$encoded"
                assertEquals("must block alternate IP $target", 403, request(reqUrl, "GET").statusCode)
            }

            // DNS resolving to loopback (127.0.0.1), link-local (169.254.1.1), or IPv6 loopback (::1) -> 403.
            for (addr in listOf(
                InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
                InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 1, 1)),
                InetAddress.getByName("::1"),
            )) {
                dnsResult.set(arrayOf(addr))
                val url = proxy.buildPlaybackUrl("http://rebind.example/video.mp4", streaming = false)!!
                assertEquals("must block DNS->$addr", 403, request(url, "GET").statusCode)
            }
            assertEquals("openConnection must never be reached for blocked addresses", 0, openCalls.get())
            assertTrue(reasons.all { it == Ntda3VideoFailureReason.UNSUPPORTED_SCHEME })
        } finally {
            proxy.close()
        }
    }

    @Test
    fun rewritesExtensionlessHlsVariantPlaylistAfterStreamInfAndMediaTags() {
        val masterBody = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",URI="/audio-manifest?id=1"
            #EXT-X-STREAM-INF:BANDWIDTH=800000
            /variant?bitrate=800
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val variantBody = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            /chunks/seg01.ts
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val segBytes = "TS-SEGMENT-BYTES".toByteArray(Charsets.US_ASCII)

        val upstream = startUpstreamFixture { path, _ ->
            when (path) {
                "/master" -> ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                    "Content-Length: ${masterBody.size}\r\nConnection: close\r\n\r\n") to masterBody
                "/variant?bitrate=800" -> ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                    "Content-Length: ${variantBody.size}\r\nConnection: close\r\n\r\n") to variantBody
                "/chunks/seg01.ts" -> ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n" +
                    "Content-Length: ${segBytes.size}\r\nConnection: close\r\n\r\n") to segBytes
                else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" to ByteArray(0)
            }
        }
        val proxy = Ntda3VideoProxyServer(
            resolveOnIphone = { null },
            allowLoopbackUpstreamForTest = true,
        )
        try {
            val masterUrl = proxy.buildPlaybackUrl("http://127.0.0.1:${upstream.port}/master", streaming = true)!!
            val masterRsp = request(masterUrl, "GET")
            assertEquals(200, masterRsp.statusCode)
            val masterLines = String(masterRsp.body, Charsets.UTF_8).lines()

            val audioLine = masterLines.first { it.startsWith("#EXT-X-MEDIA:") }
            assertTrue("extensionless #EXT-X-MEDIA URI must use /playlist.m3u8: $audioLine",
                audioLine.contains("/playlist.m3u8?u="))

            val variantLine = masterLines.last { it.isNotBlank() && !it.startsWith("#") }
            assertTrue("extensionless #EXT-X-STREAM-INF variant must use /playlist.m3u8: $variantLine",
                variantLine.contains("/playlist.m3u8?u="))

            // Fetching the rewritten variant URL (even served as text/plain) must detect #EXTM3U and rewrite seg01.ts!
            val variantRsp = request(variantLine, "GET")
            assertEquals(200, variantRsp.statusCode)
            assertEquals("application/vnd.apple.mpegurl", variantRsp.headers["content-type"])
            val segLine = String(variantRsp.body, Charsets.UTF_8).lines().last { it.isNotBlank() && !it.startsWith("#") }
            assertTrue("segment inside extensionless variant must route through local proxy: $segLine",
                segLine.startsWith("http://127.0.0.1:${proxy.port}/") && segLine.contains("/media?u="))

            val segRsp = request(segLine, "GET")
            assertEquals(200, segRsp.statusCode)
            assertArrayEquals(segBytes, segRsp.body)
        } finally {
            proxy.close()
            upstream.close()
        }
    }

    private fun request(
        urlString: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
    ): RawHttpResponse {
        val url = URL(urlString)
        val pathAndQuery = buildString {
            append(url.path.ifEmpty { "/" })
            if (!url.query.isNullOrEmpty()) append('?').append(url.query)
        }
        Socket("127.0.0.1", url.port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            val req = buildString {
                append(method).append(' ').append(pathAndQuery).append(" HTTP/1.1\r\n")
                append("Host: 127.0.0.1:").append(url.port).append("\r\n")
                headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()

            val input = BufferedInputStream(socket.getInputStream())
            val headerBytes = ByteArrayOutputStream()
            var matched = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                headerBytes.write(b)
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
            val headerText = String(headerBytes.toByteArray(), Charsets.US_ASCII)
            val lines = headerText.split("\r\n")
            val statusCode = lines.first().split(" ")[1].toInt()
            val parsedHeaders = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    parsedHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val bodyOut = ByteArrayOutputStream()
            if (method != "HEAD") {
                val buf = ByteArray(4096)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    bodyOut.write(buf, 0, read)
                }
            }
            return RawHttpResponse(statusCode, parsedHeaders, bodyOut.toByteArray())
        }
    }

    private class UpstreamFixture(
        val port: Int,
        private val socket: ServerSocket,
        private val stopped: AtomicBoolean,
    ) : AutoCloseable {
        override fun close() {
            stopped.set(true)
            runCatching { socket.close() }
        }
    }

    private fun startUpstreamFixture(
        handler: (String, Map<String, String>) -> Pair<String, ByteArray>,
    ): UpstreamFixture {
        val stopped = AtomicBoolean(false)
        val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        Thread({
            while (!stopped.get()) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                Thread {
                    client.use { sock ->
                        sock.soTimeout = 3_000
                        val input = BufferedInputStream(sock.getInputStream())
                        val raw = ByteArrayOutputStream()
                        var matched = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) return@use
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
                        val lines = String(raw.toByteArray(), Charsets.US_ASCII).split("\r\n")
                        val path = lines.first().split(" ")[1]
                        val headers = HashMap<String, String>()
                        for (i in 1 until lines.size) {
                            val line = lines[i]
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                            }
                        }
                        val (head, body) = handler(path, headers)
                        val out = sock.getOutputStream()
                        out.write(head.toByteArray(Charsets.US_ASCII))
                        if (body.isNotEmpty()) out.write(body)
                        out.flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "test-upstream-http").apply { isDaemon = true; start() }
        return UpstreamFixture(server.localPort, server, stopped)
    }
}
