package com.shilapi.niplay.ntda3

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3OtaUpdateTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: Ntda3OtaStore
    private val servers = mutableListOf<HttpServer>()
    private val tempDirs = mutableListOf<File>()

    @Before
    fun setUp() {
        store = Ntda3OtaStore(context)
        store.clearAllForTest()
    }

    @After
    fun tearDown() {
        store.clearAllForTest()
        servers.forEach { it.stop(0) }
        tempDirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun configRequiresHttpsAndToken() {
        assertFalse(Ntda3OtaConfig("", "abc").isConfigured)
        assertFalse(Ntda3OtaConfig("http://ota.example.com", "abc").isConfigured)
        assertFalse(Ntda3OtaConfig("https://ota.example.com", "  ").isConfigured)
        val valid = Ntda3OtaConfig("https://ota.example.com/", "secret-token")
        assertTrue(valid.isConfigured)
        assertEquals("https://ota.example.com", valid.normalizedBaseUrl)
    }

    @Test
    fun parseManifestRejectsUnsafePathsAndInvalidHashes() {
        val validJson = manifestJson(
            versionCode = 10,
            gitStamp = "abc1234",
            apkFilename = "ntda3-abc1234.apk",
            apkPath = "/ntda3/releases/ntda3-abc1234.apk",
            apkSize = 1234L,
            sha256 = "a".repeat(64),
        )
        val parsed = Ntda3OtaClient.parseManifest(validJson)
        assertEquals(10, parsed.versionCode)
        assertEquals("abc1234", parsed.gitStamp)

        val badCases = listOf(
            manifestJson(0, "abc1234", "ntda3-abc1234.apk", "/ntda3/releases/ntda3-abc1234.apk", 10, "a".repeat(64)),
            manifestJson(10, "abc1234", "../evil.apk", "/ntda3/releases/../evil.apk", 10, "a".repeat(64)),
            manifestJson(10, "abc1234", "ntda3-abc1234.txt", "/ntda3/releases/ntda3-abc1234.txt", 10, "a".repeat(64)),
            manifestJson(10, "abc1234", "ntda3-abc1234.apk", "/other/ntda3-abc1234.apk", 10, "a".repeat(64)),
            manifestJson(10, "abc1234", "ntda3-abc1234.apk", "/ntda3/releases/ntda3-abc1234.apk", 0, "a".repeat(64)),
            manifestJson(10, "abc1234", "ntda3-abc1234.apk", "/ntda3/releases/ntda3-abc1234.apk", 10, "not-sha256"),
        )
        badCases.forEach { bad ->
            try {
                Ntda3OtaClient.parseManifest(bad)
                fail("Expected IOException for invalid manifest: $bad")
            } catch (_: IOException) {
                // expected
            }
        }
    }

    @Test
    fun isNewerComparesVersionCodeThenGitStamp() {
        val remote = Ntda3OtaClient.parseManifest(
            manifestJson(50, "def5678", "ntda3-def5678.apk", "/ntda3/releases/ntda3-def5678.apk", 100L, "b".repeat(64)),
        )
        assertTrue(Ntda3OtaClient.isNewer(remote, 49, "def5678"))
        assertFalse(Ntda3OtaClient.isNewer(remote, 51, "aaa1111"))
        assertTrue(Ntda3OtaClient.isNewer(remote, 50, "aaa1111"))
        assertFalse(Ntda3OtaClient.isNewer(remote, 50, "DEF5678"))
        assertFalse(Ntda3OtaClient.isNewer(remote, 50, "local"))
    }

    @Test
    fun clientChecksManifestAndDownloadsVerifiedApk() {
        val apkBytes = "fake-signed-apk-payload-0123456789".toByteArray()
        val sha256 = sha256Hex(apkBytes)
        val capturedToken = AtomicReference<String?>()
        val capturedUa = AtomicReference<String?>()

        val server = startServer { exchange ->
            capturedToken.set(exchange.requestHeaders.getFirst("X-NiPlay-Token"))
            capturedUa.set(exchange.requestHeaders.getFirst("User-Agent"))
            if (capturedToken.get() != "my-secret-token") {
                val body = """{"error":"unauthorized"}""".toByteArray()
                exchange.sendResponseHeaders(401, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
                return@startServer
            }
            when (exchange.requestURI.path) {
                "/ntda3/latest.json" -> {
                    val body = manifestJson(
                        versionCode = 200,
                        gitStamp = "fedcba9",
                        apkFilename = "ntda3-fedcba9.apk",
                        apkPath = "/ntda3/releases/ntda3-fedcba9.apk",
                        apkSize = apkBytes.size.toLong(),
                        sha256 = sha256,
                    ).toByteArray()
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "/ntda3/releases/ntda3-fedcba9.apk" -> {
                    exchange.sendResponseHeaders(200, apkBytes.size.toLong())
                    exchange.responseBody.use { it.write(apkBytes) }
                }
                else -> {
                    exchange.sendResponseHeaders(404, 0)
                    exchange.responseBody.close()
                }
            }
        }

        val client = Ntda3OtaClient(allowCleartextForTest = true)
        val config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "my-secret-token")
        val release = client.checkLatest(context, config, currentVersionCode = 199, currentGitStamp = "1111111")
        assertNotNull(release)
        assertEquals("fedcba9", release!!.gitStamp)
        assertEquals("my-secret-token", capturedToken.get())
        assertTrue(capturedUa.get()?.startsWith("NiPlay-NTDA3/") == true)

        val dir = tempDir()
        val stale = File(dir, "ntda3-old.apk").apply { writeText("old") }
        val progressEvents = mutableListOf<Pair<Long, Long?>>()
        val downloaded = client.downloadAndVerify(
            context = context,
            config = config,
            release = release,
            onProgress = { written, total -> progressEvents += written to total },
            targetDirOverride = dir,
        )
        assertEquals("ntda3-fedcba9.apk", downloaded.name)
        assertTrue(downloaded.isFile)
        assertFalse(stale.exists())
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(apkBytes.size.toLong(), progressEvents.last().first)

        val badConfig = config.copy(token = "wrong")
        try {
            client.checkLatest(context, badConfig, currentVersionCode = 199, currentGitStamp = "1111111")
            fail("Expected Ntda3OtaAuthException")
        } catch (_: Ntda3OtaAuthException) {
            // expected
        }
    }

    @Test
    fun downloadDeletesPartialFileWhenChecksumMismatches() {
        val apkBytes = "corrupted-apk".toByteArray()
        val server = startServer { exchange ->
            when (exchange.requestURI.path) {
                "/ntda3/releases/ntda3-bad.apk" -> {
                    exchange.sendResponseHeaders(200, apkBytes.size.toLong())
                    exchange.responseBody.use { it.write(apkBytes) }
                }
                else -> {
                    exchange.sendResponseHeaders(404, 0)
                    exchange.responseBody.close()
                }
            }
        }
        val client = Ntda3OtaClient(allowCleartextForTest = true)
        val release = Ntda3OtaRelease(
            versionCode = 200,
            versionName = "0.1",
            gitStamp = "bad1234",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-05T12:00:00Z",
            commitSubject = "test",
            apkFilename = "ntda3-bad.apk",
            apkPath = "/ntda3/releases/ntda3-bad.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = "f".repeat(64),
        )
        val dir = tempDir()
        try {
            client.downloadAndVerify(
                context = context,
                config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "tok"),
                release = release,
                targetDirOverride = dir,
            )
            fail("Expected IOException on checksum mismatch")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("SHA-256 mismatch") == true)
        }
        assertFalse(File(dir, ".ntda3-bad.apk.part").exists())
        assertFalse(File(dir, "ntda3-bad.apk").exists())
    }

    @Test
    fun launchInstallerFailsLoudlyWhenMissingAndStartsWhenPresent() {
        val dir = tempDir()
        val apk = File(dir, "ntda3-test.apk").apply { writeText("apk-bytes") }
        try {
            Ntda3OtaClient.launchInstaller(context, apk)
            fail("Expected IOException when no package installer exists")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("No package installer") == true)
        }

        val intent = Ntda3OtaClient.buildInstallIntent(apk)
        val shadowPm = shadowOf(context.packageManager)
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.android.packageinstaller"
                name = "com.android.packageinstaller.PackageInstallerActivity"
            }
        }
        @Suppress("DEPRECATION")
        shadowPm.addResolveInfoForIntent(intent, resolveInfo)

        assertTrue(Ntda3OtaClient.launchInstaller(context, apk))
        val started = shadowOf(context).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("application/vnd.android.package-archive", started.type)
    }

    @Test
    fun storePersistsIntervalClearsStaleAndRedactsToken() {
        val now = 100_000_000L
        assertTrue(store.shouldAutoCheck(now))
        store.recordCheckOutcome(now, "up-to-date")
        assertFalse(store.shouldAutoCheck(now + Ntda3OtaStore.AUTO_CHECK_INTERVAL_MILLIS - 1L))
        assertTrue(store.shouldAutoCheck(now + Ntda3OtaStore.AUTO_CHECK_INTERVAL_MILLIS))

        store.autoCheckEnabled = false
        assertFalse(store.shouldAutoCheck(now + Ntda3OtaStore.AUTO_CHECK_INTERVAL_MILLIS * 2))

        val release = Ntda3OtaRelease(
            versionCode = 10,
            versionName = "0.1",
            gitStamp = "abc9999",
            sha = "a".repeat(40),
            builtAtUtc = "2026-12-05T12:00:00Z",
            commitSubject = "subject",
            apkFilename = "ntda3-abc9999.apk",
            apkPath = "/ntda3/releases/ntda3-abc9999.apk",
            apkSize = 1024L,
            sha256 = "c".repeat(64),
        )
        store.saveAvailableRelease(release)
        assertEquals("abc9999", store.loadAvailableRelease(currentVersionCode = 9, currentGitStamp = "111")?.gitStamp)
        assertNull(store.loadAvailableRelease(currentVersionCode = 10, currentGitStamp = "abc9999"))

        val summary = store.diagnosticSummary(now + 120_000L)
        assertTrue(summary.contains("auto=off"))
        assertTrue(summary.contains("lastResult=up-to-date"))
        assertFalse(summary.contains("https://"))
    }

    @Test
    fun bundledRootCaResourcesLoadIntoTlsSocketFactory() {
        val factory = Ntda3OtaTls.socketFactory(context)
        assertNotNull(factory)
        assertTrue(factory.supportedCipherSuites.isNotEmpty())
        val socket = factory.createSocket() as javax.net.ssl.SSLSocket
        socket.use { ssl ->
            if ("TLSv1.2" in (ssl.supportedProtocols ?: emptyArray())) {
                val enabled = ssl.enabledProtocols?.toSet().orEmpty()
                assertTrue("Expected TLSv1.2 enabled: $enabled", "TLSv1.2" in enabled)
                assertFalse("TLSv1.1 must be excluded: $enabled", "TLSv1.1" in enabled)
                assertFalse("TLSv1 must be excluded: $enabled", "TLSv1" in enabled)
                assertFalse("SSLv3 must be excluded: $enabled", "SSLv3" in enabled)
            }
        }
    }

    @Test
    fun downloadResumesViaHttpRangeAfterMidStreamDropAndAcrossCalls() {
        val apkBytes = ByteArray(12_000) { index -> ((index * 31) and 0xFF).toByte() }
        val expectedSha = sha256Hex(apkBytes)
        val seenRanges = mutableListOf<String?>()
        val requestCount = AtomicInteger(0)

        val serverSocket = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                socket.use { client ->
                    val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    reader.readLine() // request line
                    var rangeHeader: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0 && line.substring(0, idx).equals("Range", ignoreCase = true)) {
                            rangeHeader = line.substring(idx + 1).trim()
                        }
                    }
                    seenRanges += rangeHeader
                    val out = client.getOutputStream()
                    when (requestCount.incrementAndGet()) {
                        1 -> {
                            val header = "HTTP/1.1 200 OK\r\nContent-Length: ${apkBytes.size}\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.ISO_8859_1))
                            out.write(apkBytes, 0, 4096)
                            out.flush()
                        }
                        2 -> {
                            val start = Regex("^bytes=(\\d+)-$").matchEntire(rangeHeader ?: "")!!.groupValues[1].toInt()
                            val end = apkBytes.size - 1
                            val remaining = apkBytes.size - start
                            val header = "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Range: bytes $start-$end/${apkBytes.size}\r\n" +
                                "Content-Length: $remaining\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.ISO_8859_1))
                            out.write(apkBytes, start, 2048)
                            out.flush()
                        }
                        else -> {
                            val start = Regex("^bytes=(\\d+)-$").matchEntire(rangeHeader ?: "")!!.groupValues[1].toInt()
                            val end = apkBytes.size - 1
                            val remaining = apkBytes.size - start
                            val header = "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Range: bytes $start-$end/${apkBytes.size}\r\n" +
                                "Content-Length: $remaining\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.ISO_8859_1))
                            out.write(apkBytes, start, remaining)
                            out.flush()
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val release = Ntda3OtaRelease(
            versionCode = 301,
            versionName = "0.1",
            gitStamp = "res301",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-05T12:00:00Z",
            commitSubject = "resume",
            apkFilename = "ntda3-res301.apk",
            apkPath = "/ntda3/releases/ntda3-res301.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = expectedSha,
        )
        val dir = tempDir()
        val config = Ntda3OtaConfig("http://127.0.0.1:${serverSocket.localPort}", "tok")

        try {
            // First invocation allows 2 attempts: attempt 1 drops at 4096, attempt 2 drops at 6144 and stops.
            val twoAttemptClient = Ntda3OtaClient(allowCleartextForTest = true, maxDownloadAttempts = 2)
            try {
                twoAttemptClient.downloadAndVerify(
                    context = context,
                    config = config,
                    release = release,
                    targetDirOverride = dir,
                )
                fail("Expected IOException after exhausting 2 attempts")
            } catch (_: IOException) {
                // Expected transient failure.
            }
            val partFile = File(dir, ".ntda3-res301.apk.part")
            assertTrue("Partial file must be preserved for manual retry", partFile.isFile)
            assertEquals(6144L, partFile.length())

            // Second invocation resumes from 6144 via Range and finishes cleanly.
            val finalProgress = AtomicReference<Pair<Long, Long?>>()
            val resumeClient = Ntda3OtaClient(allowCleartextForTest = true, maxDownloadAttempts = 3)
            val downloaded = resumeClient.downloadAndVerify(
                context = context,
                config = config,
                release = release,
                targetDirOverride = dir,
                onProgress = { bytes, total -> finalProgress.set(bytes to total) },
            )
            assertTrue(downloaded.isFile)
            assertFalse(partFile.exists())
            assertEquals(apkBytes.size.toLong() to apkBytes.size.toLong(), finalProgress.get())
            assertEquals(expectedSha, sha256Hex(downloaded.readBytes()))
            assertEquals(listOf(null, "bytes=4096-", "bytes=6144-"), seenRanges)
        } finally {
            serverSocket.close()
            serverThread.join(2000)
        }
    }

    @Test
    fun downloadOverwritesPartFileWhenServerIgnoresRangeWith200() {
        val apkBytes = ByteArray(4096) { index -> (index and 0xFF).toByte() }
        val expectedSha = sha256Hex(apkBytes)
        val seenRange = AtomicReference<String?>()

        val server = startServer { exchange ->
            seenRange.set(exchange.requestHeaders.getFirst("Range"))
            exchange.sendResponseHeaders(200, apkBytes.size.toLong())
            exchange.responseBody.use { it.write(apkBytes) }
        }

        val dir = tempDir()
        File(dir, ".ntda3-200fallback.apk.part").writeBytes(ByteArray(512) { 0x7F })
        val client = Ntda3OtaClient(allowCleartextForTest = true)
        val release = Ntda3OtaRelease(
            versionCode = 302,
            versionName = "0.1",
            gitStamp = "fb302",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-05T12:00:00Z",
            commitSubject = "fallback",
            apkFilename = "ntda3-200fallback.apk",
            apkPath = "/ntda3/releases/ntda3-200fallback.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = expectedSha,
        )

        val downloaded = client.downloadAndVerify(
            context = context,
            config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "tok"),
            release = release,
            targetDirOverride = dir,
        )
        assertEquals("bytes=512-", seenRange.get())
        assertEquals(expectedSha, sha256Hex(downloaded.readBytes()))
    }

    @Test
    fun downloadResetsPartFileAndRetriesOnHttp416() {
        val apkBytes = ByteArray(2048) { index -> ((index + 7) and 0xFF).toByte() }
        val expectedSha = sha256Hex(apkBytes)
        val seenRanges = mutableListOf<String?>()
        val calls = AtomicInteger(0)

        val server = startServer { exchange ->
            val rangeHeader = exchange.requestHeaders.getFirst("Range")
            seenRanges += rangeHeader
            if (calls.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Content-Range", "bytes */${apkBytes.size}")
                exchange.sendResponseHeaders(416, -1)
                exchange.responseBody.close()
            } else {
                assertNull(rangeHeader)
                exchange.sendResponseHeaders(200, apkBytes.size.toLong())
                exchange.responseBody.use { it.write(apkBytes) }
            }
        }

        val dir = tempDir()
        // Corrupt partial file smaller than apkSize so Range triggers, but server rejects with 416.
        File(dir, ".ntda3-416reset.apk.part").writeBytes(ByteArray(1024) { 0x11 })
        val client = Ntda3OtaClient(allowCleartextForTest = true, maxDownloadAttempts = 2)
        val release = Ntda3OtaRelease(
            versionCode = 303,
            versionName = "0.1",
            gitStamp = "rst303",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-05T12:00:00Z",
            commitSubject = "416",
            apkFilename = "ntda3-416reset.apk",
            apkPath = "/ntda3/releases/ntda3-416reset.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = expectedSha,
        )

        val downloaded = client.downloadAndVerify(
            context = context,
            config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "tok"),
            release = release,
            targetDirOverride = dir,
        )
        assertEquals(listOf("bytes=1024-", null), seenRanges)
        assertEquals(expectedSha, sha256Hex(downloaded.readBytes()))
    }

    @Test
    fun downloadParallelChunksFetchesConcurrentRangesAndVerifiesSha256() {
        val apkBytes = ByteArray(6000) { index -> ((index * 17 + 3) and 0xFF).toByte() }
        val expectedSha = sha256Hex(apkBytes)
        val seenRanges = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val progressValues = java.util.Collections.synchronizedList(mutableListOf<Long>())

        val server = startServer(pool = java.util.concurrent.Executors.newFixedThreadPool(4)) { exchange ->
            val rangeHeader = exchange.requestHeaders.getFirst("Range")
            seenRanges += rangeHeader
            val match = Regex("^bytes=(\\d+)-(\\d+)$").matchEntire(rangeHeader.orEmpty())
            if (match == null) {
                exchange.sendResponseHeaders(400, -1)
                exchange.responseBody.close()
                return@startServer
            }
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt().coerceAtMost(apkBytes.size - 1)
            val len = end - start + 1
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${apkBytes.size}")
            exchange.sendResponseHeaders(206, len.toLong())
            exchange.responseBody.use { it.write(apkBytes, start, len) }
        }

        val dir = tempDir()
        val client = Ntda3OtaClient(
            allowCleartextForTest = true,
            parallelWorkers = 4,
            chunkSizeBytes = 1024L,
            parallelMinBytes = 2048L,
        )
        val release = Ntda3OtaRelease(
            versionCode = 401,
            versionName = "0.1",
            gitStamp = "par401",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-06T12:00:00Z",
            commitSubject = "parallel",
            apkFilename = "ntda3-par401.apk",
            apkPath = "/ntda3/releases/ntda3-par401.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = expectedSha,
        )

        val downloaded = client.downloadAndVerify(
            context = context,
            config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "tok"),
            release = release,
            onProgress = { written, total ->
                assertEquals(apkBytes.size.toLong(), total)
                progressValues += written
            },
            targetDirOverride = dir,
        )

        assertTrue(downloaded.isFile)
        assertFalse(File(dir, ".ntda3-par401.apk.part").exists())
        assertFalse(File(dir, ".ntda3-par401.apk.chunks").exists())
        assertEquals(expectedSha, sha256Hex(downloaded.readBytes()))
        assertEquals(6, seenRanges.size)
        assertTrue(seenRanges.contains("bytes=0-1023"))
        assertTrue(seenRanges.contains("bytes=5120-5999"))
        assertEquals(apkBytes.size.toLong(), progressValues.last())
        for (i in 1 until progressValues.size) {
            assertTrue(progressValues[i] >= progressValues[i - 1])
        }
    }

    @Test
    fun downloadParallelRetriesDroppedChunkAndResumesMissingChunksAcrossCalls() {
        val apkBytes = ByteArray(4096) { index -> ((index * 13 + 5) and 0xFF).toByte() }
        val expectedSha = sha256Hex(apkBytes)
        val chunkRequests = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val failChunk2Permanently = java.util.concurrent.atomic.AtomicBoolean(true)

        val serverSocket = ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val serverPool = java.util.concurrent.Executors.newCachedThreadPool()
        val acceptThread = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                serverPool.execute {
                    socket.use { client ->
                        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        reader.readLine()
                        var rangeHeader = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0 && line.substring(0, idx).equals("Range", ignoreCase = true)) {
                                rangeHeader = line.substring(idx + 1).trim()
                            }
                        }
                        val count = chunkRequests.computeIfAbsent(rangeHeader) { AtomicInteger(0) }.incrementAndGet()
                        val match = Regex("^bytes=(\\d+)-(\\d+)$").matchEntire(rangeHeader)!!
                        val start = match.groupValues[1].toInt()
                        val end = match.groupValues[2].toInt()
                        val len = end - start + 1
                        val out = client.getOutputStream()
                        val header = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Range: bytes $start-$end/${apkBytes.size}\r\n" +
                            "Content-Length: $len\r\nConnection: close\r\n\r\n"
                        out.write(header.toByteArray(Charsets.ISO_8859_1))
                        if (rangeHeader == "bytes=3072-4095" && failChunk2Permanently.get()) {
                            // Truncate chunk 3 so first call exhausts attempts on that chunk only.
                            out.write(apkBytes, start, 256)
                            out.flush()
                        } else if (rangeHeader == "bytes=1024-2047" && count == 1) {
                            // Transient single drop on chunk 1: retries and succeeds cleanly.
                            out.write(apkBytes, start, 300)
                            out.flush()
                        } else {
                            out.write(apkBytes, start, len)
                            out.flush()
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val dir = tempDir()
        val config = Ntda3OtaConfig("http://127.0.0.1:${serverSocket.localPort}", "tok")
        val release = Ntda3OtaRelease(
            versionCode = 402,
            versionName = "0.1",
            gitStamp = "par402",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-06T12:00:00Z",
            commitSubject = "parallel-resume",
            apkFilename = "ntda3-par402.apk",
            apkPath = "/ntda3/releases/ntda3-par402.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = expectedSha,
        )

        try {
            val client = Ntda3OtaClient(
                allowCleartextForTest = true,
                maxDownloadAttempts = 2,
                parallelWorkers = 2,
                chunkSizeBytes = 1024L,
                parallelMinBytes = 2048L,
            )
            try {
                client.downloadAndVerify(context, config, release, targetDirOverride = dir)
                fail("Expected IOException when chunk 2 permanently truncated")
            } catch (_: IOException) {
                // Expected.
            }
            val partFile = File(dir, ".ntda3-par402.apk.part")
            val chunksFile = File(dir, ".ntda3-par402.apk.chunks")
            assertTrue(partFile.isFile)
            assertTrue(chunksFile.isFile)
            val recordedDone = chunksFile.readLines()
                .getOrNull(1)
                ?.split(',')
                ?.mapNotNull { it.trim().toIntOrNull() }
                ?.toSet()
                .orEmpty()
            assertTrue("Expected completed chunks persisted before abort", recordedDone.isNotEmpty())
            assertFalse(3 in recordedDone)
            val expectedRemainingRanges = (0..3)
                .filterNot { it in recordedDone }
                .map { idx -> "bytes=${idx * 1024}-${idx * 1024 + 1023}" }
                .toSet()

            chunkRequests.clear()
            failChunk2Permanently.set(false)

            val downloaded = client.downloadAndVerify(context, config, release, targetDirOverride = dir)
            assertEquals(expectedSha, sha256Hex(downloaded.readBytes()))
            assertEquals(expectedRemainingRanges, chunkRequests.keys)
            assertFalse(chunksFile.exists())
        } finally {
            serverSocket.close()
            serverPool.shutdownNow()
            acceptThread.join(2000)
        }
    }

    @Test
    fun downloadParallelFallsBackToSingleStreamWhenServerIgnoresRangeWith200() {
        val apkBytes = ByteArray(3072) { index -> ((index * 29) and 0xFF).toByte() }
        val expectedSha = sha256Hex(apkBytes)
        val requests = AtomicInteger(0)

        val server = startServer(pool = java.util.concurrent.Executors.newFixedThreadPool(4)) { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(200, apkBytes.size.toLong())
            exchange.responseBody.use { it.write(apkBytes) }
        }

        val dir = tempDir()
        val client = Ntda3OtaClient(
            allowCleartextForTest = true,
            parallelWorkers = 4,
            chunkSizeBytes = 1024L,
            parallelMinBytes = 2048L,
        )
        val release = Ntda3OtaRelease(
            versionCode = 403,
            versionName = "0.1",
            gitStamp = "par403",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-06T12:00:00Z",
            commitSubject = "fallback-200",
            apkFilename = "ntda3-par403.apk",
            apkPath = "/ntda3/releases/ntda3-par403.apk",
            apkSize = apkBytes.size.toLong(),
            sha256 = expectedSha,
        )

        val downloaded = client.downloadAndVerify(
            context = context,
            config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "tok"),
            release = release,
            targetDirOverride = dir,
        )
        assertEquals(expectedSha, sha256Hex(downloaded.readBytes()))
        assertFalse(File(dir, ".ntda3-par403.apk.chunks").exists())
        assertTrue(requests.get() >= 2)
    }

    @Test
    fun downloadParallelAbortsPromptlyOnHttp401() {
        val calls = AtomicInteger(0)
        val server = startServer(pool = java.util.concurrent.Executors.newFixedThreadPool(4)) { exchange ->
            calls.incrementAndGet()
            exchange.sendResponseHeaders(401, -1)
            exchange.responseBody.close()
        }

        val dir = tempDir()
        val client = Ntda3OtaClient(
            allowCleartextForTest = true,
            maxDownloadAttempts = 5,
            parallelWorkers = 4,
            chunkSizeBytes = 1024L,
            parallelMinBytes = 2048L,
        )
        val release = Ntda3OtaRelease(
            versionCode = 404,
            versionName = "0.1",
            gitStamp = "par404",
            sha = "0".repeat(40),
            builtAtUtc = "2026-12-06T12:00:00Z",
            commitSubject = "auth-fail",
            apkFilename = "ntda3-par404.apk",
            apkPath = "/ntda3/releases/ntda3-par404.apk",
            apkSize = 8192L,
            sha256 = "a".repeat(64),
        )

        try {
            client.downloadAndVerify(
                context = context,
                config = Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "bad-tok"),
                release = release,
                targetDirOverride = dir,
            )
            fail("Expected Ntda3OtaAuthException")
        } catch (_: Ntda3OtaAuthException) {
            // expected
        }
        assertTrue("401 must abort without retrying 5x per chunk (got ${calls.get()})", calls.get() <= 4)
    }

    private fun startServer(
        pool: java.util.concurrent.ExecutorService? = null,
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
    ): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        if (pool != null) {
            server.executor = pool
        }
        server.createContext("/") { exchange -> handler(exchange) }
        server.start()
        servers += server
        return server
    }

    private fun tempDir(): File = File(context.cacheDir, "ota-test-${System.nanoTime()}").apply {
        mkdirs()
        tempDirs += this
    }

    private fun manifestJson(
        versionCode: Int,
        gitStamp: String,
        apkFilename: String,
        apkPath: String,
        apkSize: Long,
        sha256: String,
    ): String = """
        {
          "channel": "ntda3",
          "versionCode": $versionCode,
          "versionName": "0.1",
          "gitStamp": "$gitStamp",
          "sha": "${"0".repeat(40)}",
          "builtAtUtc": "2026-12-05T12:00:00Z",
          "commitSubject": "test commit",
          "apkFilename": "$apkFilename",
          "apkPath": "$apkPath",
          "apkSize": $apkSize,
          "sha256": "$sha256"
        }
    """.trimIndent()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
