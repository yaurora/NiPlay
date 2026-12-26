package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONException
import org.json.JSONObject

internal data class Ntda3OtaConfig(
    val baseUrl: String,
    val token: String,
) {
    val normalizedBaseUrl: String
        get() = baseUrl.trim().trimEnd('/')

    val isConfigured: Boolean
        get() = normalizedBaseUrl.startsWith("https://", ignoreCase = true) && token.isNotBlank()

    companion object {
        fun fromBuildConfig(): Ntda3OtaConfig = Ntda3OtaConfig(
            baseUrl = BuildConfig.OTA_BASE_URL.trim().trimEnd('/'),
            token = BuildConfig.OTA_TOKEN.trim(),
        )
    }
}

internal data class Ntda3OtaRelease(
    val versionCode: Int,
    val versionName: String,
    val gitStamp: String,
    val sha: String,
    val builtAtUtc: String,
    val commitSubject: String,
    val apkFilename: String,
    val apkPath: String,
    val apkSize: Long,
    val sha256: String,
)

internal class Ntda3OtaAuthException(message: String) : IOException(message)

internal class Ntda3OtaClient(
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val allowCleartextForTest: Boolean = false,
    private val maxDownloadAttempts: Int = MAX_DOWNLOAD_ATTEMPTS,
    private val parallelWorkers: Int = DEFAULT_PARALLEL_WORKERS,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    private val parallelMinBytes: Long = DEFAULT_PARALLEL_MIN_BYTES,
    private val chunkReadTimeoutMillis: Int = CHUNK_READ_TIMEOUT_MILLIS,
) {
    fun isConfigured(config: Ntda3OtaConfig): Boolean {
        val base = config.normalizedBaseUrl
        val validScheme = base.startsWith("https://", ignoreCase = true) ||
            (allowCleartextForTest && base.startsWith("http://", ignoreCase = true))
        return validScheme && config.token.isNotBlank()
    }
    fun checkLatest(
        context: Context,
        config: Ntda3OtaConfig,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentGitStamp: String = BuildConfig.GIT_BUILD_STAMP,
        userAgent: String = defaultUserAgent(),
    ): Ntda3OtaRelease? {
        requireConfigured(config)
        val url = "${config.normalizedBaseUrl}/ntda3/latest.json"
        val connection = openGet(context, url, config.token, "application/json", userAgent)
        try {
            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readUtf8Limited(url, it) }.orEmpty()
            handleNon200(url, statusCode)
            val release = parseManifest(body)
            return if (isNewer(release, currentVersionCode, currentGitStamp)) release else null
        } finally {
            connection.disconnect()
        }
    }

    fun downloadAndVerify(
        context: Context,
        config: Ntda3OtaConfig,
        release: Ntda3OtaRelease,
        userAgent: String = defaultUserAgent(),
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
        targetDirOverride: File? = null,
    ): File {
        requireConfigured(config)
        validateRelease(release)
        val url = "${config.normalizedBaseUrl}${release.apkPath}"
        val directory = targetDirOverride
            ?: context.getExternalFilesDir("ota")
            ?: File(context.cacheDir, "ota")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("OTA download directory unavailable: ${directory.absolutePath}")
        }
        val partFile = File(directory, ".${release.apkFilename}.part")
        val chunksFile = File(directory, ".${release.apkFilename}.chunks")
        val finalFile = File(directory, release.apkFilename)
        cleanupStalePartFiles(directory, keepPartName = partFile.name, keepChunksName = chunksFile.name)

        if (partFile.isFile) {
            val existingLength = partFile.length()
            if (existingLength > MAXIMUM_DOWNLOAD_BYTES ||
                (release.apkSize > 0L && existingLength > release.apkSize)
            ) {
                partFile.delete()
                chunksFile.delete()
            }
        }

        val initialLength = if (partFile.isFile) partFile.length() else 0L
        val useParallel = parallelWorkers > 1 &&
            release.apkSize >= parallelMinBytes &&
            release.apkSize > chunkSizeBytes
        val needsDownload = release.apkSize <= 0L || initialLength != release.apkSize || chunksFile.isFile
        if (needsDownload) {
            if (useParallel) {
                downloadParallelChunks(
                    context = context,
                    url = url,
                    token = config.token,
                    release = release,
                    userAgent = userAgent,
                    partFile = partFile,
                    chunksFile = chunksFile,
                    onProgress = onProgress,
                )
            } else {
                if (chunksFile.exists()) {
                    chunksFile.delete()
                }
                downloadWithResumeRetries(
                    context = context,
                    url = url,
                    token = config.token,
                    release = release,
                    userAgent = userAgent,
                    partFile = partFile,
                    onProgress = onProgress,
                )
            }
        } else {
            onProgress(initialLength, release.apkSize)
        }

        val finalSize = partFile.length()
        if (release.apkSize > 0L && finalSize != release.apkSize) {
            partFile.delete()
            chunksFile.delete()
            throw IOException("Downloaded size mismatch: expected ${release.apkSize}, got $finalSize")
        }
        val actualSha256 = sha256Hex(partFile)
        if (!actualSha256.equals(release.sha256, ignoreCase = true)) {
            partFile.delete()
            chunksFile.delete()
            throw IOException("SHA-256 mismatch for ${release.apkFilename}")
        }

        directory.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.name.endsWith(".apk") && existing.name != finalFile.name) {
                existing.delete()
            }
        }
        if (finalFile.exists() && !finalFile.delete()) {
            throw IOException("Failed to replace existing APK ${finalFile.name}")
        }
        if (!partFile.renameTo(finalFile)) {
            throw IOException("Failed to finalize downloaded APK ${finalFile.name}")
        }
        chunksFile.delete()
        // PackageInstaller runs as another UID and needs world-readable access when stored under cacheDir.
        if (directory.absolutePath.startsWith(context.cacheDir.absolutePath)) {
            directory.setExecutable(true, false)
            directory.setReadable(true, false)
        }
        finalFile.setReadable(true, false)
        return finalFile
    }

    private fun downloadWithResumeRetries(
        context: Context,
        url: String,
        token: String,
        release: Ntda3OtaRelease,
        userAgent: String,
        partFile: File,
        onProgress: (Long, Long?) -> Unit,
    ) {
        val totalAttempts = maxDownloadAttempts.coerceAtLeast(1)
        var lastError: IOException? = null
        for (attempt in 1..totalAttempts) {
            val resumeOffset = if (partFile.isFile) partFile.length() else 0L
            if (release.apkSize > 0L && resumeOffset == release.apkSize) {
                onProgress(resumeOffset, release.apkSize)
                return
            }
            if (release.apkSize > 0L && resumeOffset > release.apkSize) {
                partFile.delete()
                continue
            }
            try {
                val connection = openGet(
                    context = context,
                    url = url,
                    token = token,
                    accept = "application/vnd.android.package-archive",
                    userAgent = userAgent,
                    rangeStart = if (resumeOffset > 0L) resumeOffset else null,
                )
                try {
                    val statusCode = connection.responseCode
                    if (statusCode == 416) {
                        partFile.delete()
                        throw RetryableOtaException("OTA range not satisfiable (HTTP 416); resetting partial download")
                    }
                    if (statusCode == 206) {
                        if (resumeOffset <= 0L) {
                            throw RetryableOtaException("Unexpected HTTP 206 without active Range offset")
                        }
                        val contentRangeHeader = connection.getHeaderField("Content-Range")
                        val contentRange = contentRangeHeader?.let(::parseContentRange)
                        if (contentRangeHeader != null && contentRange == null) {
                            partFile.delete()
                            throw RetryableOtaException("Invalid Content-Range header: $contentRangeHeader")
                        }
                        if (contentRange != null && contentRange.start != resumeOffset) {
                            partFile.delete()
                            throw RetryableOtaException(
                                "Content-Range offset mismatch: expected $resumeOffset, got ${contentRange.start}",
                            )
                        }
                        val segmentHeaderLength = parseContentLength(connection)
                        val expectedTotal = release.apkSize.takeIf { it > 0L }
                            ?: contentRange?.total
                            ?: segmentHeaderLength?.plus(resumeOffset)
                        streamToPartFile(
                            input = connection.inputStream,
                            partFile = partFile,
                            append = true,
                            startOffset = resumeOffset,
                            expectedTotal = expectedTotal,
                            expectedSegmentLength = segmentHeaderLength,
                            expectedCompleteSize = release.apkSize.takeIf { it > 0L },
                            onProgress = onProgress,
                        )
                        return
                    }
                    if (statusCode == 200) {
                        val headerLength = parseContentLength(connection)
                        if (headerLength != null && headerLength > MAXIMUM_DOWNLOAD_BYTES) {
                            throw NonRetryableOtaException("OTA package exceeds maximum allowed size")
                        }
                        val expectedTotal = headerLength ?: release.apkSize.takeIf { it > 0L }
                        streamToPartFile(
                            input = connection.inputStream,
                            partFile = partFile,
                            append = false,
                            startOffset = 0L,
                            expectedTotal = expectedTotal,
                            expectedSegmentLength = headerLength,
                            expectedCompleteSize = release.apkSize.takeIf { it > 0L },
                            onProgress = onProgress,
                        )
                        return
                    }
                    if (statusCode == 401 || statusCode == 403 || statusCode == 404 || statusCode in 300..399) {
                        handleNon200(url, statusCode)
                    }
                    throw RetryableOtaException("OTA request to $url failed: HTTP $statusCode")
                } finally {
                    connection.disconnect()
                }
            } catch (error: Ntda3OtaAuthException) {
                throw error
            } catch (error: NonRetryableOtaException) {
                partFile.delete()
                throw error
            } catch (error: IOException) {
                lastError = error
                if (attempt >= totalAttempts || !isRetryable(error)) {
                    throw error
                }
            }
        }
        throw lastError ?: IOException("OTA download failed")
    }

    private fun streamToPartFile(
        input: InputStream,
        partFile: File,
        append: Boolean,
        startOffset: Long,
        expectedTotal: Long?,
        expectedSegmentLength: Long?,
        expectedCompleteSize: Long?,
        onProgress: (Long, Long?) -> Unit,
    ) {
        var segmentWritten = 0L
        var totalWritten = startOffset
        input.use { stream ->
            FileOutputStream(partFile, append).use { output ->
                try {
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        segmentWritten += read
                        totalWritten += read
                        if (totalWritten > MAXIMUM_DOWNLOAD_BYTES) {
                            throw NonRetryableOtaException("OTA package exceeds maximum allowed size")
                        }
                        onProgress(totalWritten, expectedTotal)
                    }
                } finally {
                    try {
                        output.fd.sync()
                    } catch (_: IOException) {
                        // Best-effort flush of partial bytes prior to closing on transient stream drop.
                    }
                }
            }
        }
        if (expectedSegmentLength != null && segmentWritten != expectedSegmentLength) {
            throw RetryableOtaException(
                "Incomplete download segment: expected $expectedSegmentLength, got $segmentWritten",
            )
        }
        if (expectedCompleteSize != null && totalWritten < expectedCompleteSize) {
            throw RetryableOtaException(
                "Incomplete download: expected $expectedCompleteSize, got $totalWritten",
            )
        }
    }

    private fun downloadParallelChunks(
        context: Context,
        url: String,
        token: String,
        release: Ntda3OtaRelease,
        userAgent: String,
        partFile: File,
        chunksFile: File,
        onProgress: (Long, Long?) -> Unit,
    ) {
        val totalSize = release.apkSize
        val totalChunks = ((totalSize + chunkSizeBytes - 1L) / chunkSizeBytes).toInt()
        val expectedHeader = "v1:$totalSize:$chunkSizeBytes:${release.sha256}"
        val completedChunks = LinkedHashSet<Int>()

        if (chunksFile.isFile && partFile.isFile && partFile.length() == totalSize) {
            val loaded = loadCompletedChunks(chunksFile, expectedHeader, totalChunks)
            if (loaded != null) {
                completedChunks.addAll(loaded)
            } else {
                chunksFile.delete()
                preparePreallocatedPart(partFile, chunksFile, totalSize, expectedHeader)
            }
        } else {
            chunksFile.delete()
            preparePreallocatedPart(partFile, chunksFile, totalSize, expectedHeader)
        }

        val queue = ConcurrentLinkedQueue<Int>()
        var initialBytes = 0L
        for (index in 0 until totalChunks) {
            if (index in completedChunks) {
                initialBytes += chunkByteLength(index, totalSize)
            } else {
                queue.add(index)
            }
        }

        val liveBytes = AtomicLong(initialBytes)
        val maxReportedBytes = AtomicLong(initialBytes)
        val reportMonotonicProgress: (Long) -> Unit = { rawBytes ->
            val clamped = rawBytes.coerceIn(0L, totalSize)
            while (true) {
                val prev = maxReportedBytes.get()
                if (clamped <= prev) break
                if (maxReportedBytes.compareAndSet(prev, clamped)) {
                    onProgress(clamped, totalSize)
                    break
                }
            }
        }
        if (initialBytes > 0L) {
            onProgress(initialBytes, totalSize)
        }
        if (queue.isEmpty()) {
            onProgress(totalSize, totalSize)
            return
        }

        val workerCount = minOf(parallelWorkers, queue.size).coerceAtLeast(1)
        val threadCounter = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "niplay-ota-chunk-${threadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
        val abortSignal = AtomicBoolean(false)
        val rangeUnsupported = AtomicBoolean(false)
        val fatalError = AtomicReference<IOException?>(null)
        val fileLock = Any()
        val doneLatch = CountDownLatch(workerCount)
        val totalAttempts = maxDownloadAttempts.coerceAtLeast(1)

        RandomAccessFile(partFile, "rw").use { raf ->
            try {
                for (w in 0 until workerCount) {
                    pool.execute {
                        try {
                            while (!abortSignal.get()) {
                                val chunkIndex = queue.poll() ?: break
                                val chunkStart = chunkIndex.toLong() * chunkSizeBytes
                                val chunkEnd = minOf(chunkStart + chunkSizeBytes - 1L, totalSize - 1L)
                                val expectedLen = (chunkEnd - chunkStart + 1L).toInt()
                                val chunkData = downloadSingleChunk(
                                    context = context,
                                    url = url,
                                    token = token,
                                    userAgent = userAgent,
                                    chunkStart = chunkStart,
                                    chunkEnd = chunkEnd,
                                    expectedLen = expectedLen,
                                    totalSize = totalSize,
                                    totalAttempts = totalAttempts,
                                    abortSignal = abortSignal,
                                    rangeUnsupported = rangeUnsupported,
                                    onChunkBytes = { delta ->
                                        reportMonotonicProgress(liveBytes.addAndGet(delta))
                                    },
                                    onChunkRollback = { delta ->
                                        liveBytes.addAndGet(-delta)
                                    },
                                )
                                if (chunkData == null) {
                                    break
                                }
                                synchronized(fileLock) {
                                    raf.seek(chunkStart)
                                    raf.write(chunkData, 0, expectedLen)
                                    completedChunks.add(chunkIndex)
                                    writeCompletedChunks(chunksFile, expectedHeader, completedChunks)
                                }
                            }
                        } catch (error: IOException) {
                            fatalError.compareAndSet(null, error)
                            abortSignal.set(true)
                        } catch (error: RuntimeException) {
                            fatalError.compareAndSet(null, IOException("OTA chunk worker failed", error))
                            abortSignal.set(true)
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                }
                try {
                    doneLatch.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    abortSignal.set(true)
                    fatalError.compareAndSet(null, IOException("OTA parallel download interrupted"))
                }
            } finally {
                pool.shutdownNow()
                try {
                    raf.fd.sync()
                } catch (_: IOException) {
                    // Best-effort flush of completed chunks prior to retry or cleanup.
                }
            }
        }

        if (rangeUnsupported.get()) {
            chunksFile.delete()
            partFile.delete()
            downloadWithResumeRetries(
                context = context,
                url = url,
                token = token,
                release = release,
                userAgent = userAgent,
                partFile = partFile,
                onProgress = onProgress,
            )
            return
        }

        fatalError.get()?.let { error ->
            if (error is NonRetryableOtaException || !isRetryable(error)) {
                chunksFile.delete()
                partFile.delete()
            }
            throw error
        }
    }

    private fun downloadSingleChunk(
        context: Context,
        url: String,
        token: String,
        userAgent: String,
        chunkStart: Long,
        chunkEnd: Long,
        expectedLen: Int,
        totalSize: Long,
        totalAttempts: Int,
        abortSignal: AtomicBoolean,
        rangeUnsupported: AtomicBoolean,
        onChunkBytes: (Long) -> Unit,
        onChunkRollback: (Long) -> Unit,
    ): ByteArray? {
        var lastError: IOException? = null
        for (attempt in 1..totalAttempts) {
            if (abortSignal.get()) return null
            var chunkReadThisAttempt = 0L
            try {
                val connection = openGet(
                    context = context,
                    url = url,
                    token = token,
                    accept = "application/vnd.android.package-archive",
                    userAgent = userAgent,
                    rangeStart = chunkStart,
                    rangeEnd = chunkEnd,
                    readTimeoutMillis = chunkReadTimeoutMillis,
                )
                try {
                    val statusCode = connection.responseCode
                    if (statusCode == 200) {
                        rangeUnsupported.set(true)
                        abortSignal.set(true)
                        return null
                    }
                    if (statusCode == 401 || statusCode == 403 || statusCode == 404 || statusCode in 300..399) {
                        handleNon200(url, statusCode)
                    }
                    if (statusCode != 206) {
                        throw RetryableOtaException("OTA chunk request to $url failed: HTTP $statusCode")
                    }
                    val contentRangeHeader = connection.getHeaderField("Content-Range")
                    val contentRange = contentRangeHeader?.let(::parseContentRange)
                    if (contentRangeHeader != null &&
                        (contentRange == null ||
                            contentRange.start != chunkStart ||
                            contentRange.end != chunkEnd ||
                            (contentRange.total != null && contentRange.total != totalSize))
                    ) {
                        throw RetryableOtaException("Unexpected chunk Content-Range: $contentRangeHeader")
                    }
                    val segmentLength = parseContentLength(connection)
                    if (segmentLength != null && segmentLength != expectedLen.toLong()) {
                        throw RetryableOtaException(
                            "Unexpected chunk Content-Length: expected $expectedLen, got $segmentLength",
                        )
                    }
                    val buffer = ByteArray(expectedLen)
                    var readTotal = 0
                    connection.inputStream.use { stream ->
                        while (readTotal < expectedLen) {
                            if (abortSignal.get()) {
                                if (chunkReadThisAttempt > 0L) onChunkRollback(chunkReadThisAttempt)
                                return null
                            }
                            val toRead = minOf(BUFFER_BYTES, expectedLen - readTotal)
                            val read = stream.read(buffer, readTotal, toRead)
                            if (read < 0) break
                            readTotal += read
                            chunkReadThisAttempt += read
                            onChunkBytes(read.toLong())
                        }
                        if (readTotal != expectedLen) {
                            throw RetryableOtaException(
                                "Incomplete chunk $chunkStart-$chunkEnd: expected $expectedLen, got $readTotal",
                            )
                        }
                        if (stream.read() >= 0) {
                            throw RetryableOtaException(
                                "Unexpected trailing bytes in chunk $chunkStart-$chunkEnd",
                            )
                        }
                    }
                    return buffer
                } finally {
                    connection.disconnect()
                }
            } catch (error: Ntda3OtaAuthException) {
                if (chunkReadThisAttempt > 0L) onChunkRollback(chunkReadThisAttempt)
                throw error
            } catch (error: NonRetryableOtaException) {
                if (chunkReadThisAttempt > 0L) onChunkRollback(chunkReadThisAttempt)
                throw error
            } catch (error: IOException) {
                if (chunkReadThisAttempt > 0L) onChunkRollback(chunkReadThisAttempt)
                lastError = error
                if (abortSignal.get()) return null
                if (attempt >= totalAttempts || !isRetryable(error)) {
                    throw error
                }
            }
        }
        throw lastError ?: IOException("OTA chunk download failed")
    }

    private fun preparePreallocatedPart(
        partFile: File,
        chunksFile: File,
        totalSize: Long,
        expectedHeader: String,
    ) {
        RandomAccessFile(partFile, "rw").use { it.setLength(totalSize) }
        writeCompletedChunks(chunksFile, expectedHeader, emptySet())
    }

    private fun loadCompletedChunks(
        chunksFile: File,
        expectedHeader: String,
        totalChunks: Int,
    ): Set<Int>? {
        return try {
            val lines = chunksFile.readLines(Charsets.UTF_8)
            if (lines.isEmpty() || lines[0] != expectedHeader) return null
            val done = LinkedHashSet<Int>()
            val raw = lines.getOrNull(1)?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                for (token in raw.split(',')) {
                    val idx = token.trim().toIntOrNull() ?: return null
                    if (idx !in 0 until totalChunks) return null
                    done.add(idx)
                }
            }
            done
        } catch (_: IOException) {
            null
        }
    }

    private fun writeCompletedChunks(
        chunksFile: File,
        expectedHeader: String,
        completedChunks: Set<Int>,
    ) {
        val sorted = completedChunks.sorted().joinToString(",")
        chunksFile.writeText("$expectedHeader\n$sorted\n", Charsets.UTF_8)
    }

    private fun chunkByteLength(index: Int, totalSize: Long): Long {
        val start = index.toLong() * chunkSizeBytes
        val end = minOf(start + chunkSizeBytes - 1L, totalSize - 1L)
        return (end - start + 1L).coerceAtLeast(0L)
    }

    private fun parseContentLength(connection: HttpURLConnection): Long? =
        connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }

    private fun isRetryable(error: IOException): Boolean {
        if (error is RetryableOtaException) return true
        val message = error.message.orEmpty()
        return !(message.contains("HTTP 404") || message.contains("Unexpected redirect"))
    }

    private fun cleanupStalePartFiles(directory: File, keepPartName: String, keepChunksName: String) {
        directory.listFiles()?.forEach { existing ->
            if (!existing.isFile || !existing.name.startsWith(".")) return@forEach
            val isStalePart = existing.name.endsWith(".apk.part") && existing.name != keepPartName
            val isStaleChunks = existing.name.endsWith(".apk.chunks") && existing.name != keepChunksName
            if (isStalePart || isStaleChunks) {
                existing.delete()
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return toHexLower(digest.digest())
    }

    private data class ContentRangeInfo(
        val start: Long,
        val end: Long,
        val total: Long?,
    )

    private fun parseContentRange(header: String): ContentRangeInfo? {
        val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalRaw = match.groupValues[3]
        val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return null
        if (start < 0L || end < start || (total != null && end >= total)) {
            return null
        }
        return ContentRangeInfo(start = start, end = end, total = total)
    }

    private class RetryableOtaException(message: String) : IOException(message)

    private class NonRetryableOtaException(message: String) : IOException(message)

    private fun requireConfigured(config: Ntda3OtaConfig) {
        if (!isConfigured(config)) {
            throw IOException("OTA endpoint is not configured")
        }
    }

    private fun openGet(
        context: Context,
        url: String,
        token: String,
        accept: String,
        userAgent: String,
        rangeStart: Long? = null,
        rangeEnd: Long? = null,
        readTimeoutMillis: Int = READ_TIMEOUT_MILLIS,
    ): HttpURLConnection {
        val connection = connectionFactory(URL(url))
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = readTimeoutMillis
        connection.useCaches = false
        connection.setRequestProperty("X-NiPlay-Token", token)
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("User-Agent", userAgent)
        if (rangeStart != null && rangeEnd != null) {
            connection.setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
        } else if (rangeStart != null && rangeStart > 0L) {
            connection.setRequestProperty("Range", "bytes=$rangeStart-")
        }
        Ntda3OtaTls.configure(connection, context)
        return connection
    }

    private fun handleNon200(url: String, statusCode: Int) {
        when {
            statusCode == 200 -> return
            statusCode == 401 || statusCode == 403 ->
                throw Ntda3OtaAuthException("OTA authorization rejected (HTTP $statusCode)")
            statusCode == 404 ->
                throw IOException("No OTA release published (HTTP 404)")
            statusCode in 300..399 ->
                throw IOException("Unexpected redirect from OTA endpoint (HTTP $statusCode)")
            else ->
                throw IOException("OTA request to $url failed: HTTP $statusCode")
        }
    }

    private fun readUtf8Limited(url: String, stream: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAXIMUM_MANIFEST_BYTES) {
                throw IOException("Manifest from $url exceeds maximum allowed size")
            }
            output.write(buffer, 0, read)
        }
        return output.toString("UTF-8")
    }

    companion object {
        internal const val CONNECT_TIMEOUT_MILLIS = 10_000
        internal const val READ_TIMEOUT_MILLIS = 45_000
        internal const val CHUNK_READ_TIMEOUT_MILLIS = 15_000
        internal const val MAX_DOWNLOAD_ATTEMPTS = 6
        internal const val DEFAULT_PARALLEL_WORKERS = 6
        internal const val DEFAULT_CHUNK_SIZE_BYTES = 256L * 1024L
        internal const val DEFAULT_PARALLEL_MIN_BYTES = 512L * 1024L
        internal const val MAXIMUM_MANIFEST_BYTES = 256 * 1024
        internal const val MAXIMUM_DOWNLOAD_BYTES = 64L * 1024 * 1024
        private const val BUFFER_BYTES = 64 * 1024

        private val APK_FILENAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*\\.apk$")
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)

        fun defaultUserAgent(): String =
            "NiPlay-NTDA3/${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_BUILD_STAMP})"

        internal fun parseManifest(json: String): Ntda3OtaRelease {
            val obj = try {
                JSONObject(json)
            } catch (error: JSONException) {
                throw IOException("Invalid OTA manifest JSON", error)
            }
            val release = Ntda3OtaRelease(
                versionCode = obj.optInt("versionCode", -1),
                versionName = obj.optString("versionName", "").trim(),
                gitStamp = obj.optString("gitStamp", "").trim(),
                sha = obj.optString("sha", "").trim(),
                builtAtUtc = obj.optString("builtAtUtc", "").trim(),
                commitSubject = obj.optString("commitSubject", "").trim(),
                apkFilename = obj.optString("apkFilename", "").trim(),
                apkPath = obj.optString("apkPath", "").trim(),
                apkSize = obj.optLong("apkSize", -1L),
                sha256 = obj.optString("sha256", "").trim().lowercase(Locale.US),
            )
            validateRelease(release)
            return release
        }

        internal fun validateRelease(release: Ntda3OtaRelease) {
            if (release.versionCode <= 0) {
                throw IOException("Invalid OTA manifest versionCode")
            }
            if (release.gitStamp.isBlank()) {
                throw IOException("Invalid OTA manifest gitStamp")
            }
            if (release.apkFilename.contains("..") || !APK_FILENAME_REGEX.matches(release.apkFilename)) {
                throw IOException("Invalid OTA manifest apkFilename")
            }
            if (!release.apkPath.startsWith("/ntda3/releases/") ||
                release.apkPath.contains("..") ||
                !release.apkPath.endsWith("/${release.apkFilename}")
            ) {
                throw IOException("Invalid OTA manifest apkPath")
            }
            if (release.apkSize <= 0L || release.apkSize > MAXIMUM_DOWNLOAD_BYTES) {
                throw IOException("Invalid OTA manifest apkSize")
            }
            if (!SHA256_REGEX.matches(release.sha256)) {
                throw IOException("Invalid OTA manifest sha256")
            }
        }

        internal fun isNewer(
            remote: Ntda3OtaRelease,
            currentVersionCode: Int,
            currentGitStamp: String,
        ): Boolean {
            if (remote.versionCode < currentVersionCode) return false
            if (remote.versionCode > currentVersionCode) return true
            return currentGitStamp.isNotBlank() &&
                currentGitStamp != "local" &&
                !remote.gitStamp.equals(currentGitStamp, ignoreCase = true)
        }

        fun buildInstallIntent(apkFile: File): Intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.fromFile(apkFile), "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        fun launchInstaller(context: Context, apkFile: File): Boolean {
            if (!apkFile.isFile || apkFile.length() <= 0L) {
                throw IOException("OTA APK file is missing or empty")
            }
            val intent = buildInstallIntent(apkFile)
            val handlers = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            if (handlers.isEmpty()) {
                throw IOException("No package installer available on this unit")
            }
            context.startActivity(intent)
            return true
        }

        private fun toHexLower(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            val hex = "0123456789abcdef"
            for (i in bytes.indices) {
                val value = bytes[i].toInt() and 0xFF
                chars[i * 2] = hex[value ushr 4]
                chars[i * 2 + 1] = hex[value and 0x0F]
            }
            return String(chars)
        }
    }
}

internal class Ntda3OtaStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    var autoCheckEnabled: Boolean
        get() = preferences.getBoolean(KEY_AUTO_CHECK, true)
        set(value) = preferences.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    val lastCheckMillis: Long
        get() = preferences.getLong(KEY_LAST_CHECK_MILLIS, 0L)

    val lastResult: String?
        get() = preferences.getString(KEY_LAST_RESULT, null)

    fun shouldAutoCheck(nowMillis: Long): Boolean {
        if (!autoCheckEnabled) return false
        val last = lastCheckMillis
        return last <= 0L || nowMillis < last || nowMillis - last >= AUTO_CHECK_INTERVAL_MILLIS
    }

    fun recordCheckOutcome(nowMillis: Long, result: String) {
        preferences.edit()
            .putLong(KEY_LAST_CHECK_MILLIS, nowMillis)
            .putString(KEY_LAST_RESULT, result)
            .apply()
    }

    fun saveAvailableRelease(release: Ntda3OtaRelease) {
        preferences.edit()
            .putInt(KEY_REL_VERSION_CODE, release.versionCode)
            .putString(KEY_REL_VERSION_NAME, release.versionName)
            .putString(KEY_REL_GIT_STAMP, release.gitStamp)
            .putString(KEY_REL_SHA, release.sha)
            .putString(KEY_REL_BUILT_AT, release.builtAtUtc)
            .putString(KEY_REL_SUBJECT, release.commitSubject)
            .putString(KEY_REL_APK_FILENAME, release.apkFilename)
            .putString(KEY_REL_APK_PATH, release.apkPath)
            .putLong(KEY_REL_APK_SIZE, release.apkSize)
            .putString(KEY_REL_SHA256, release.sha256)
            .apply()
    }

    fun loadAvailableRelease(
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentGitStamp: String = BuildConfig.GIT_BUILD_STAMP,
    ): Ntda3OtaRelease? {
        val versionCode = preferences.getInt(KEY_REL_VERSION_CODE, -1)
        if (versionCode <= 0) return null
        val release = Ntda3OtaRelease(
            versionCode = versionCode,
            versionName = preferences.getString(KEY_REL_VERSION_NAME, null).orEmpty(),
            gitStamp = preferences.getString(KEY_REL_GIT_STAMP, null) ?: return null,
            sha = preferences.getString(KEY_REL_SHA, null).orEmpty(),
            builtAtUtc = preferences.getString(KEY_REL_BUILT_AT, null).orEmpty(),
            commitSubject = preferences.getString(KEY_REL_SUBJECT, null).orEmpty(),
            apkFilename = preferences.getString(KEY_REL_APK_FILENAME, null) ?: return null,
            apkPath = preferences.getString(KEY_REL_APK_PATH, null) ?: return null,
            apkSize = preferences.getLong(KEY_REL_APK_SIZE, -1L),
            sha256 = preferences.getString(KEY_REL_SHA256, null) ?: return null,
        )
        val valid = try {
            Ntda3OtaClient.validateRelease(release)
            true
        } catch (_: IOException) {
            false
        }
        if (!valid || !Ntda3OtaClient.isNewer(release, currentVersionCode, currentGitStamp)) {
            clearAvailableRelease()
            return null
        }
        return release
    }

    fun clearAvailableRelease() {
        preferences.edit()
            .remove(KEY_REL_VERSION_CODE)
            .remove(KEY_REL_VERSION_NAME)
            .remove(KEY_REL_GIT_STAMP)
            .remove(KEY_REL_SHA)
            .remove(KEY_REL_BUILT_AT)
            .remove(KEY_REL_SUBJECT)
            .remove(KEY_REL_APK_FILENAME)
            .remove(KEY_REL_APK_PATH)
            .remove(KEY_REL_APK_SIZE)
            .remove(KEY_REL_SHA256)
            .apply()
    }

    /** Redacted single-line summary for diagnostic export; never exposes token or URL credentials. */
    fun diagnosticSummary(nowMillis: Long): String {
        val age = lastCheckMillis.takeIf { it > 0L }
            ?.let { "${((nowMillis - it).coerceAtLeast(0L)) / 60_000L} min ago" }
            ?: "never"
        val cachedStamp = preferences.getString(KEY_REL_GIT_STAMP, null) ?: "none"
        val result = lastResult ?: "none"
        return "ota: auto=${if (autoCheckEnabled) "on" else "off"}; lastCheck=$age; cachedStamp=$cachedStamp; lastResult=$result"
    }

    fun clearAllForTest() {
        preferences.edit().clear().commit()
    }

    companion object {
        internal const val PREFERENCES_NAME = "niplay_ota"
        internal const val AUTO_CHECK_INTERVAL_MILLIS = 6L * 60 * 60 * 1000
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_LAST_CHECK_MILLIS = "last_check_millis"
        private const val KEY_LAST_RESULT = "last_result"
        private const val KEY_REL_VERSION_CODE = "rel_version_code"
        private const val KEY_REL_VERSION_NAME = "rel_version_name"
        private const val KEY_REL_GIT_STAMP = "rel_git_stamp"
        private const val KEY_REL_SHA = "rel_sha"
        private const val KEY_REL_BUILT_AT = "rel_built_at"
        private const val KEY_REL_SUBJECT = "rel_subject"
        private const val KEY_REL_APK_FILENAME = "rel_apk_filename"
        private const val KEY_REL_APK_PATH = "rel_apk_path"
        private const val KEY_REL_APK_SIZE = "rel_apk_size"
        private const val KEY_REL_SHA256 = "rel_sha256"
    }
}
