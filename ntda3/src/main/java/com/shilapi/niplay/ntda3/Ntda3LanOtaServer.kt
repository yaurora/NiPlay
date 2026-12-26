package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.pm.PackageManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import org.json.JSONObject

internal data class ValidatedLanApk(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
)

internal data class LanOtaPackage(
    val file: File,
    val versionCode: Int,
    val versionName: String,
    val sha256: String,
)

/**
 * Lightweight local HTTP push server for updating NiPlay from an iPhone Safari browser over the
 * active Wireless CarPlay Wi-Fi Direct link (`192.168.49.1:8787`) or personal hotspot / LAN.
 *
 * Only accepts connections from private RFC1918 / loopback addresses and verifies that every
 * uploaded APK matches the current package name and signing certificate before marking it ready.
 */
internal class Ntda3LanOtaServer(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val targetDirOverride: File? = null,
    private val apkValidator: (File) -> ValidatedLanApk = { file -> validateSignedApk(context, file) },
    private val currentVersionProvider: () -> Triple<Int, String, String> = {
        Triple(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, BuildConfig.GIT_BUILD_STAMP)
    },
    private val onApkReady: (LanOtaPackage) -> Unit = {},
    private val onInstallRequested: (LanOtaPackage) -> Unit = {},
    private val canInstallProvider: () -> Boolean = { true },
) {
    private val lock = Any()
    private val secureRandom = SecureRandom()
    private val connectionPermits = Semaphore(MAX_CONCURRENT_CLIENTS)
    private val uploadInProgress = AtomicBoolean(false)
    private val failedPinAttempts = AtomicInteger(0)
    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var readyPackage: LanOtaPackage? = null
    private var acceptThread: Thread? = null
    private var clientExecutor: ThreadPoolExecutor? = null

    @Volatile var sessionPin: String = ""
        private set

    val isRunning: Boolean
        get() = running

    val listeningPort: Int
        get() = serverSocket?.localPort ?: port

    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            val bound = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            } catch (_: IOException) {
                return false
            }
            val nextPin = String.format(Locale.US, "%06d", 100_000 + secureRandom.nextInt(900_000))
            val threadIndex = AtomicInteger(1)
            val executor = ThreadPoolExecutor(
                0,
                MAX_CONCURRENT_CLIENTS,
                30L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { runnable ->
                    Thread(runnable, "niplay-lan-ota-req-${threadIndex.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
            )
            sessionPin = nextPin
            failedPinAttempts.set(0)
            serverSocket = bound
            clientExecutor = executor
            running = true
            val worker = Thread({
                acceptLoop(bound, executor)
            }, "niplay-lan-ota").apply {
                isDaemon = true
            }
            acceptThread = worker
            worker.start()
            return true
        }
    }

    fun stop() {
        val toClose: ServerSocket?
        val executorToStop: ThreadPoolExecutor?
        synchronized(lock) {
            running = false
            sessionPin = ""
            toClose = serverSocket
            serverSocket = null
            executorToStop = clientExecutor
            clientExecutor = null
        }
        try {
            toClose?.close()
        } catch (_: IOException) {
            // Best-effort close on teardown.
        }
        executorToStop?.shutdownNow()
    }

    private fun acceptLoop(socketServer: ServerSocket, executor: ThreadPoolExecutor) {
        while (running && !socketServer.isClosed) {
            val client = try {
                socketServer.accept()
            } catch (_: IOException) {
                break
            }
            if (!connectionPermits.tryAcquire()) {
                runCatching {
                    client.soTimeout = 1_000
                    writeJsonError(client.getOutputStream(), 503, "Service Unavailable", "Too many concurrent requests")
                }
                runCatching { client.close() }
                continue
            }
            val dispatched = try {
                executor.execute {
                    try {
                        handleClient(client)
                    } finally {
                        connectionPermits.release()
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
            if (!dispatched) {
                connectionPermits.release()
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                val remoteAddr = client.inetAddress
                val output = client.getOutputStream()
                if (remoteAddr == null || !isPrivateLanAddress(remoteAddr)) {
                    writeJsonError(output, 403, "Forbidden", "Only private LAN or Wi-Di clients are allowed")
                    return
                }

                val input = BufferedInputStream(client.getInputStream(), IO_BUFFER_BYTES)
                val head = readHttpHead(input) ?: return
                val path = head.target.substringBefore('?')
                if (head.headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }

                when {
                    head.method == "GET" && path == "/" -> serveUploadHtml(output)
                    head.method == "GET" && path == "/ntda3/status" -> serveStatusJson(output)
                    head.method == "POST" && path == "/ntda3/upload" -> handleUpload(head, input, output)
                    head.method == "POST" && path == "/ntda3/install" -> handleInstall(head, output)
                    else -> writeJsonError(output, 404, "Not Found", "Unknown endpoint: ${head.method} $path")
                }
            } catch (_: HeaderTooLargeException) {
                runCatching {
                    writeJsonError(
                        client.getOutputStream(),
                        431,
                        "Request Header Fields Too Large",
                        "HTTP request headers exceed $MAX_HEADER_BYTES bytes",
                    )
                }
            } catch (_: IOException) {
                // Client disconnected or timed out cleanly.
            }
        }
    }

    private fun serveUploadHtml(output: OutputStream) {
        val (verCode, verName, gitStamp) = currentVersionProvider()
        val html = buildUploadPageHtml(verName, verCode, gitStamp)
        val bytes = html.toByteArray(Charsets.UTF_8)
        writeResponse(
            output = output,
            statusCode = 200,
            reason = "OK",
            contentType = "text/html; charset=utf-8",
            body = bytes,
        )
    }

    private fun serveStatusJson(output: OutputStream) {
        val (verCode, verName, gitStamp) = currentVersionProvider()
        val ready = readyPackage?.takeIf { it.file.isFile }
        val json = JSONObject().apply {
            put("versionCode", verCode)
            put("versionName", verName)
            put("gitStamp", gitStamp)
            put("ready", ready != null)
            if (ready != null) {
                put("readyVersionCode", ready.versionCode)
                put("readyVersionName", ready.versionName)
                put("readyFilename", ready.file.name)
                put("readySha256", ready.sha256)
            }
        }.toString()
        writeResponse(
            output = output,
            statusCode = 200,
            reason = "OK",
            contentType = "application/json; charset=utf-8",
            body = json.toByteArray(Charsets.UTF_8),
        )
    }

    private fun handleUpload(head: HttpHead, input: InputStream, output: OutputStream) {
        if (!authorizeMutatingRequest(head, output)) return
        if (!uploadInProgress.compareAndSet(false, true)) {
            writeJsonError(output, 409, "Conflict", "Another APK upload is already in progress")
            return
        }
        try {
            val contentType = head.headers["content-type"].orEmpty()
            if (contentType.startsWith("multipart/", ignoreCase = true)) {
                writeJsonError(output, 400, "Bad Request", "Send raw binary APK body instead of multipart form data")
                return
            }
            val contentLength = head.headers["content-length"]?.trim()?.toLongOrNull()
            if (contentLength == null || contentLength <= 0L || contentLength > Ntda3OtaClient.MAXIMUM_DOWNLOAD_BYTES) {
                writeJsonError(
                    output,
                    400,
                    "Bad Request",
                    "Invalid Content-Length: must be between 1 and ${Ntda3OtaClient.MAXIMUM_DOWNLOAD_BYTES} bytes",
                )
                return
            }

            val directory = resolveOtaDirectory()
            val partFile = File(directory, ".lan-upload.apk.part")
            partFile.delete()
            val sha256: String
            val validated: ValidatedLanApk
            try {
                sha256 = streamExactToFileAndHash(input, contentLength, partFile)
                verifyZipMagic(partFile)
                validated = apkValidator(partFile)
                if (validated.packageName != context.packageName) {
                    throw IllegalArgumentException(
                        "Unexpected package ${validated.packageName}; expected ${context.packageName}",
                    )
                }
                val installedCode = currentVersionProvider().first
                if (validated.versionCode < installedCode) {
                    throw IllegalArgumentException(
                        "APK versionCode ${validated.versionCode} is older than current $installedCode",
                    )
                }
            } catch (error: Exception) {
                partFile.delete()
                writeJsonError(output, 400, "Bad Request", error.message ?: "Invalid APK upload")
                return
            }

            val finalFile = File(directory, "ntda3-lan-${validated.versionCode}.apk")
            directory.listFiles()?.forEach { existing ->
                if (!existing.isFile || existing == partFile) return@forEach
                if (existing.name.endsWith(".apk") ||
                    existing.name.endsWith(".apk.part") ||
                    existing.name.endsWith(".apk.chunks")
                ) {
                    existing.delete()
                }
            }
            if (finalFile.exists() && !finalFile.delete()) {
                partFile.delete()
                writeJsonError(output, 500, "Internal Server Error", "Failed to replace existing APK")
                return
            }
            if (!partFile.renameTo(finalFile)) {
                partFile.delete()
                writeJsonError(output, 500, "Internal Server Error", "Failed to finalize uploaded APK")
                return
            }
            val cacheRoot = context.cacheDir.canonicalFile
            var dirCursor: File? = directory.canonicalFile
            if (dirCursor != null && dirCursor.path.startsWith(cacheRoot.path + File.separator)) {
                dirCursor.setReadable(true, false)
                while (dirCursor != null && dirCursor != cacheRoot) {
                    dirCursor.setExecutable(true, false)
                    dirCursor = dirCursor.parentFile
                }
            } else if (directory.absolutePath.startsWith(context.cacheDir.absolutePath)) {
                directory.setExecutable(true, false)
                directory.setReadable(true, false)
            }
            finalFile.setReadable(true, false)

            val pkg = LanOtaPackage(
                file = finalFile,
                versionCode = validated.versionCode,
                versionName = validated.versionName,
                sha256 = sha256,
            )
            readyPackage = pkg
            onApkReady(pkg)

            val responseJson = JSONObject().apply {
                put("ok", true)
                put("filename", finalFile.name)
                put("versionCode", pkg.versionCode)
                put("versionName", pkg.versionName)
                put("size", finalFile.length())
                put("sha256", pkg.sha256)
            }.toString()
            writeResponse(
                output = output,
                statusCode = 200,
                reason = "OK",
                contentType = "application/json; charset=utf-8",
                body = responseJson.toByteArray(Charsets.UTF_8),
            )
        } finally {
            uploadInProgress.set(false)
        }
    }

    private fun handleInstall(head: HttpHead, output: OutputStream) {
        if (!authorizeMutatingRequest(head, output)) return
        val pkg = readyPackage?.takeIf { it.file.isFile }
        if (pkg == null) {
            writeJsonError(output, 404, "Not Found", "No verified update package ready")
            return
        }
        if (!canInstallProvider()) {
            writeJsonError(output, 409, "Conflict", "Vehicle must be parked before installing update")
            return
        }
        onInstallRequested(pkg)
        val json = JSONObject().apply {
            put("ok", true)
            put("versionCode", pkg.versionCode)
        }.toString()
        writeResponse(
            output = output,
            statusCode = 200,
            reason = "OK",
            contentType = "application/json; charset=utf-8",
            body = json.toByteArray(Charsets.UTF_8),
        )
    }

    private fun authorizeMutatingRequest(head: HttpHead, output: OutputStream): Boolean {
        if (!isAllowedSameOrigin(head)) {
            writeJsonError(output, 403, "Forbidden", "Cross-origin request rejected")
            return false
        }
        if (failedPinAttempts.get() >= MAX_FAILED_PIN_ATTEMPTS) {
            writeJsonError(output, 429, "Too Many Requests", "Too many invalid PIN attempts")
            return false
        }
        val expectedPin = sessionPin
        val suppliedPin = head.headers["x-niplay-pin"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: queryParam(head.target, "pin")?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedPin.isEmpty() ||
            suppliedPin == null ||
            !MessageDigest.isEqual(
                suppliedPin.toByteArray(Charsets.UTF_8),
                expectedPin.toByteArray(Charsets.UTF_8),
            )
        ) {
            val attempts = failedPinAttempts.incrementAndGet()
            if (attempts >= MAX_FAILED_PIN_ATTEMPTS) {
                writeJsonError(output, 429, "Too Many Requests", "Too many invalid PIN attempts")
            } else {
                writeJsonError(output, 403, "Forbidden", "Invalid or missing session PIN")
            }
            return false
        }
        failedPinAttempts.set(0)
        return true
    }

    private fun isAllowedSameOrigin(head: HttpHead): Boolean {
        val originRaw = head.headers["origin"]?.trim() ?: return true
        if (originRaw.isEmpty() || originRaw.equals("null", ignoreCase = true)) return false
        val originUri = runCatching { URI(originRaw) }.getOrNull() ?: return false
        val originScheme = originUri.scheme?.lowercase(Locale.US) ?: return false
        if (originScheme != "http" && originScheme != "https") return false
        val originHost = originUri.host?.lowercase(Locale.US)?.trim('[', ']') ?: return false
        val originPort = if (originUri.port != -1) originUri.port else defaultPortForScheme(originScheme)

        val hostHeader = head.headers["host"]?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val hostUri = runCatching { URI("$originScheme://$hostHeader") }.getOrNull() ?: return false
        val hostName = hostUri.host?.lowercase(Locale.US)?.trim('[', ']') ?: return false
        val hostPort = if (hostUri.port != -1) hostUri.port else defaultPortForScheme(originScheme)

        if (originPort != hostPort) return false
        if (originHost == hostName) return true
        return isLoopbackHost(originHost) && isLoopbackHost(hostName)
    }

    private fun resolveOtaDirectory(): File {
        val dir = targetDirOverride
            ?: File(context.getExternalFilesDir("ota") ?: File(context.cacheDir, "ota"), "lan")
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("OTA directory unavailable: ${dir.absolutePath}")
        }
        return dir
    }

    private class HeaderTooLargeException : IOException("Request header size exceeded")

    private data class HttpHead(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
    )

    private fun readHttpHead(input: InputStream): HttpHead? {
        val buf = ByteArrayOutputStream()
        var state = 0
        var foundEnd = false
        while (buf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> {
                    foundEnd = true
                    break
                }
                b == '\r'.code -> 1
                else -> 0
            }
        }
        if (!foundEnd) {
            throw HeaderTooLargeException()
        }
        val raw = buf.toString("UTF-8")
        val lines = raw.split("\r\n")
        val requestParts = lines.firstOrNull()?.trim()?.split(' ') ?: return null
        if (requestParts.size < 2) return null
        val method = requestParts[0].uppercase(Locale.US)
        val target = requestParts[1]
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }
        return HttpHead(method = method, target = target, headers = headers)
    }

    private fun streamExactToFileAndHash(
        input: InputStream,
        expectedLength: Long,
        partFile: File,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = expectedLength
        FileOutputStream(partFile, false).use { output ->
            val buffer = ByteArray(IO_BUFFER_BYTES)
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read < 0) {
                    throw IOException("Truncated upload: expected $expectedLength bytes, got ${expectedLength - remaining}")
                }
                output.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                remaining -= read.toLong()
            }
            output.fd.sync()
        }
        return toHexLower(digest.digest())
    }

    private fun verifyZipMagic(file: File) {
        val header = ByteArray(4)
        file.inputStream().use { input ->
            if (input.read(header) != 4 ||
                header[0] != 0x50.toByte() ||
                header[1] != 0x4B.toByte() ||
                header[2] != 0x03.toByte() ||
                header[3] != 0x04.toByte()
            ) {
                throw IllegalArgumentException("Uploaded file is not a valid APK archive")
            }
        }
    }

    private fun writeJsonError(output: OutputStream, statusCode: Int, reason: String, message: String) {
        val json = JSONObject().apply {
            put("ok", false)
            put("error", message)
        }.toString()
        writeResponse(
            output = output,
            statusCode = statusCode,
            reason = reason,
            contentType = "application/json; charset=utf-8",
            body = json.toByteArray(Charsets.UTF_8),
        )
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
    ) {
        val headers = "HTTP/1.1 $statusCode $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    companion object {
        const val DEFAULT_PORT = 8787
        private const val MAX_CONCURRENT_CLIENTS = 4
        private const val MAX_FAILED_PIN_ATTEMPTS = 5
        private const val SOCKET_READ_TIMEOUT_MILLIS = 30_000
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val IO_BUFFER_BYTES = 64 * 1024
        private val REQUIRED_MFI_ASSETS = listOf(
            "assets/offline-mfi/identity.pk8",
            "assets/offline-mfi/certificate.p7b",
        )

        private fun defaultPortForScheme(scheme: String): Int =
            if (scheme.equals("https", ignoreCase = true)) 443 else 80

        private fun isLoopbackHost(host: String): Boolean =
            host == "127.0.0.1" || host == "localhost" || host == "::1"

        private fun queryParam(target: String, key: String): String? {
            val query = target.substringAfter('?', "")
            if (query.isEmpty()) return null
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                val name = if (eq >= 0) pair.substring(0, eq) else pair
                if (name == key) {
                    val raw = if (eq >= 0) pair.substring(eq + 1) else ""
                    return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                }
            }
            return null
        }

        internal fun isPrivateLanAddress(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) {
                return true
            }
            val raw = address.address
            if (raw.size == 4) {
                val b0 = raw[0].toInt() and 0xFF
                val b1 = raw[1].toInt() and 0xFF
                if (b0 == 10 || b0 == 127) return true
                if (b0 == 172 && b1 in 16..31) return true
                if (b0 == 192 && b1 == 168) return true
                if (b0 == 169 && b1 == 254) return true
            }
            return false
        }

        internal fun listReachableLanUrls(port: Int = DEFAULT_PORT): List<String> {
            val addresses = mutableListOf<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val inetAddresses = iface.inetAddresses
                    while (inetAddresses.hasMoreElements()) {
                        val addr = inetAddresses.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && isPrivateLanAddress(addr)) {
                            addr.hostAddress?.let { addresses += it }
                        }
                    }
                }
            } catch (_: Exception) {
                return emptyList()
            }
            return addresses.distinct()
                .sortedWith(compareBy<String>(
                    { if (it == "192.168.49.1") 0 else 1 },
                    { if (it.startsWith("192.168.49.")) 0 else 1 },
                    { if (it.startsWith("172.20.10.")) 0 else 1 },
                    { it },
                ))
                .map { ip -> "http://$ip:$port/" }
        }

        @Suppress("DEPRECATION")
        internal fun validateSignedApk(context: Context, apkFile: File): ValidatedLanApk {
            val pm = context.packageManager
            val archiveInfo = pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_SIGNATURES,
            ) ?: throw IllegalArgumentException("Unparseable Android APK package")
            val packageName = archiveInfo.packageName
                ?: throw IllegalArgumentException("APK manifest missing package name")
            if (packageName != context.packageName) {
                throw IllegalArgumentException("APK package $packageName does not match ${context.packageName}")
            }
            val installedInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            val expectedSigs = installedInfo.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
            val actualSigs = archiveInfo.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
            if (expectedSigs.isEmpty() || actualSigs != expectedSigs) {
                throw IllegalArgumentException("APK signing certificate does not match installed app")
            }
            ZipFile(apkFile).use { zip ->
                for (assetPath in REQUIRED_MFI_ASSETS) {
                    val entry = zip.getEntry(assetPath)
                    if (entry == null || entry.size <= 0L) {
                        throw IllegalArgumentException("APK missing required MFi asset: $assetPath")
                    }
                }
            }
            return ValidatedLanApk(
                packageName = packageName,
                versionCode = archiveInfo.versionCode,
                versionName = archiveInfo.versionName ?: "0.1",
            )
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

        // Omit `accept` on <input type="file"> because iOS Safari lacks a UTI for `.apk` /
        // `application/vnd.android.package-archive` and grays out `.apk` files in iCloud Drive.
        private fun buildUploadPageHtml(versionName: String, versionCode: Int, gitStamp: String): String {
            val safeVer = escapeHtml("$versionName ($gitStamp #$versionCode)")
            return """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
                  <title>NiPlay Wi-Di 更新 / Update</title>
                  <style>
                    body{margin:0;padding:24px;font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#090E17;color:#F8FAFC}
                    .card{max-width:460px;margin:0 auto;background:#111927;border:1px solid #243247;border-radius:16px;padding:22px}
                    h1{margin:0 0 8px;font-size:20px}
                    p{margin:0 0 16px;color:#94A3B8;font-size:14px;line-height:1.5}
                    input[type=file]{width:100%;margin:8px 0 16px;color:#E2E8F0}
                    input[type=text]{width:100%;box-sizing:border-box;padding:10px 12px;margin:8px 0 10px;border:1px solid #334155;border-radius:10px;background:#0F172A;color:#F8FAFC;font-size:15px}
                    button{width:100%;padding:13px 16px;border:0;border-radius:12px;background:#3B8DF8;color:#fff;font-size:16px;font-weight:600}
                    button:disabled{opacity:.45}
                    .btn-ok{margin-top:12px;background:#22C55E;display:none}
                    .bar{height:8px;background:#1E293B;border-radius:999px;overflow:hidden;margin:14px 0 8px;display:none}
                    .fill{height:100%;width:0;background:#3B8DF8;transition:width .1s}
                    .msg{font-size:13px;color:#CBD5E1;margin-top:8px;word-break:break-word}
                  </style>
                </head>
                <body>
                  <div class="card">
                    <h1>NiPlay 车机直传更新</h1>
                    <p>当前车机版本：$safeVer<br/>选择 iCloud 云盘/NiPlayOTA 中的 .apk 安装包，经 Wi-Di 5GHz 通道 1 秒传至车机。</p>
                    <input id="pin" type="text" inputmode="numeric" maxlength="6" placeholder="车机屏幕 6 位 PIN / 6-digit PIN" />
                    <input id="apk" type="file" />
                    <button id="sendBtn">上传安装包 / Upload APK</button>
                    <div id="bar" class="bar"><div id="fill" class="fill"></div></div>
                    <div id="msg" class="msg"></div>
                    <button id="installBtn" class="btn-ok">在车机上打开安装界面 / Install Now</button>
                  </div>
                  <script>
                    const pinEl = document.getElementById('pin');
                    const pinMatch = /[?&]pin=([^&]+)/.exec(window.location.search);
                    if (pinMatch) { pinEl.value = decodeURIComponent(pinMatch[1]); }
                    const apkEl = document.getElementById('apk');
                    const sendBtn = document.getElementById('sendBtn');
                    const installBtn = document.getElementById('installBtn');
                    const bar = document.getElementById('bar');
                    const fill = document.getElementById('fill');
                    const msg = document.getElementById('msg');
                    sendBtn.onclick = () => {
                      const pin = (pinEl.value || '').trim();
                      if (!pin) { msg.textContent = '请输入车机屏幕上显示的 6 位 PIN'; return; }
                      const file = apkEl.files && apkEl.files[0];
                      if (!file) { msg.textContent = '请先选择 .apk 文件'; return; }
                      if (!/\.apk$/i.test(file.name)) { msg.textContent = '请选择 .apk 格式的安装包'; return; }
                      sendBtn.disabled = true;
                      installBtn.style.display = 'none';
                      bar.style.display = 'block';
                      fill.style.width = '0%';
                      msg.textContent = '正在传输 ' + (file.size / 1048576).toFixed(2) + ' MB…';
                      const xhr = new XMLHttpRequest();
                      xhr.open('POST', '/ntda3/upload', true);
                      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
                      xhr.setRequestHeader('X-NiPlay-Filename', encodeURIComponent(file.name));
                      xhr.setRequestHeader('X-NiPlay-Pin', pin);
                      xhr.upload.onprogress = (e) => {
                        if (e.lengthComputable) {
                          const p = Math.min(100, Math.round(e.loaded * 100 / e.total));
                          fill.style.width = p + '%';
                          msg.textContent = '传输中 ' + p + '%';
                        }
                      };
                      xhr.onload = () => {
                        sendBtn.disabled = false;
                        try {
                          const res = JSON.parse(xhr.responseText || '{}');
                          if (xhr.status === 200 && res.ok) {
                            fill.style.width = '100%';
                            msg.textContent = '已校验就绪：#' + res.versionCode + '（车机端可直接安装）';
                            installBtn.style.display = 'block';
                          } else {
                            msg.textContent = '失败：' + (res.error || xhr.status);
                          }
                        } catch (err) {
                          msg.textContent = '失败：HTTP ' + xhr.status;
                        }
                      };
                      xhr.onerror = () => {
                        sendBtn.disabled = false;
                        msg.textContent = '传输中断，请确认已连上 CarPlay 或车机 Wi-Fi';
                      };
                      xhr.send(file);
                    };
                    installBtn.onclick = async () => {
                      installBtn.disabled = true;
                      try {
                        const pin = (pinEl.value || '').trim();
                        const r = await fetch('/ntda3/install', {
                          method: 'POST',
                          headers: { 'X-NiPlay-Pin': pin },
                        });
                        const d = await r.json();
                        msg.textContent = d.ok ? '已在车机调起安装界面' : ('安装失败：' + (d.error || r.status));
                      } catch (e) {
                        msg.textContent = '请求车机安装失败';
                      } finally {
                        installBtn.disabled = false;
                      }
                    };
                  </script>
                </body>
                </html>
            """.trimIndent()
        }

        private fun escapeHtml(text: String): String =
            text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
    }
}
