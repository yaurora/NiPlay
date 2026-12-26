package com.shilapi.niplay.ntda3

import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3LanOtaServerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val servers = mutableListOf<Ntda3LanOtaServer>()
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
        tempDirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun servesHtmlUploadPageStatusAndAcceptsSignedZipPayload() {
        val dir = tempDir()
        val staleApk = File(dir, "ntda3-old.apk").apply { writeText("old") }
        val readyRef = AtomicReference<LanOtaPackage?>()
        val installRef = AtomicReference<LanOtaPackage?>()

        val server = Ntda3LanOtaServer(
            context = context,
            port = 0,
            targetDirOverride = dir,
            apkValidator = { ValidatedLanApk(context.packageName, 1716, "0.1") },
            currentVersionProvider = { Triple(1715, "0.1", "abc1715") },
            onApkReady = { readyRef.set(it) },
            onInstallRequested = { installRef.set(it) },
        )
        assertTrue(server.start())
        servers += server
        val pin = server.sessionPin
        assertTrue(Regex("^\\d{6}$").matches(pin))
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"

        val htmlConn = (URL("$baseUrl/").openConnection() as HttpURLConnection)
        assertEquals(200, htmlConn.responseCode)
        val html = htmlConn.inputStream.bufferedReader().readText()
        assertTrue(html.contains("abc1715"))
        assertTrue(html.contains("/ntda3/upload"))
        assertTrue(html.contains("<input id=\"apk\" type=\"file\" />"))
        assertTrue(html.contains("id=\"pin\""))
        assertTrue(html.contains("X-NiPlay-Pin"))
        assertFalse(html.contains(pin))
        assertFalse(html.contains("accept="))
        assertTrue(html.contains("application/octet-stream"))

        val statusBefore = JSONObject(URL("$baseUrl/ntda3/status").readText())
        assertEquals(1715, statusBefore.getInt("versionCode"))
        assertFalse(statusBefore.getBoolean("ready"))

        val fakeApk = ByteArray(1024) { idx -> ((idx * 17) and 0xFF).toByte() }.apply {
            this[0] = 0x50
            this[1] = 0x4B
            this[2] = 0x03
            this[3] = 0x04
        }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(fakeApk)
            .joinToString("") { "%02x".format(it) }

        val uploadConn = (URL("$baseUrl/ntda3/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(fakeApk.size)
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("X-NiPlay-Pin", pin)
        }
        uploadConn.outputStream.use { it.write(fakeApk) }
        assertEquals(200, uploadConn.responseCode)
        val uploadResp = JSONObject(uploadConn.inputStream.bufferedReader().readText())
        assertTrue(uploadResp.getBoolean("ok"))
        assertEquals(1716, uploadResp.getInt("versionCode"))
        assertEquals(expectedSha, uploadResp.getString("sha256"))

        assertFalse(staleApk.exists())
        val ready = readyRef.get()
        assertNotNull(ready)
        assertTrue(ready!!.file.isFile)
        assertEquals(fakeApk.size.toLong(), ready.file.length())

        val statusAfter = JSONObject(URL("$baseUrl/ntda3/status").readText())
        assertTrue(statusAfter.getBoolean("ready"))
        assertEquals(1716, statusAfter.getInt("readyVersionCode"))

        val installConn = (URL("$baseUrl/ntda3/install").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(0)
            setRequestProperty("X-NiPlay-Pin", pin)
        }
        assertEquals(200, installConn.responseCode)
        assertEquals(ready.file, installRef.get()?.file)
    }

    @Test
    fun rejectsNonZipAndUntrustedSignatureUploadsAndCleansTempFile() {
        val dir = tempDir()
        val server = Ntda3LanOtaServer(
            context = context,
            port = 0,
            targetDirOverride = dir,
            apkValidator = { throw IllegalArgumentException("Untrusted signature") },
        )
        assertTrue(server.start())
        servers += server
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"

        val badMagic = "NOT_AN_APK_FILE".toByteArray()
        val conn1 = (URL("$baseUrl/ntda3/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(badMagic.size)
            setRequestProperty("X-NiPlay-Pin", server.sessionPin)
        }
        conn1.outputStream.use { it.write(badMagic) }
        assertEquals(400, conn1.responseCode)
        assertFalse(File(dir, ".lan-upload.apk.part").exists())

        val zipMagic = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01)
        val conn2 = (URL("$baseUrl/ntda3/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(zipMagic.size)
            setRequestProperty("X-NiPlay-Pin", server.sessionPin)
        }
        conn2.outputStream.use { it.write(zipMagic) }
        assertEquals(400, conn2.responseCode)
        val errJson = JSONObject(conn2.errorStream.bufferedReader().readText())
        assertFalse(errJson.getBoolean("ok"))
        assertTrue(errJson.getString("error").contains("Untrusted signature"))
        assertFalse(File(dir, ".lan-upload.apk.part").exists())
    }

    @Test
    fun rejectsMissingWrongPinAndCrossOriginRequestsWith403() {
        val dir = tempDir()
        val server = Ntda3LanOtaServer(
            context = context,
            port = 0,
            targetDirOverride = dir,
            apkValidator = { ValidatedLanApk(context.packageName, 1716, "0.1") },
            currentVersionProvider = { Triple(1715, "0.1", "abc1715") },
        )
        assertTrue(server.start())
        servers += server
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"
        val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01)

        val missingPin = (URL("$baseUrl/ntda3/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
        }
        missingPin.outputStream.use { it.write(payload) }
        assertEquals(403, missingPin.responseCode)

        val wrongPin = (URL("$baseUrl/ntda3/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
            setRequestProperty("X-NiPlay-Pin", "000000")
        }
        wrongPin.outputStream.use { it.write(payload) }
        assertEquals(403, wrongPin.responseCode)

        // Cross-origin CSRF with a raw socket (HttpURLConnection restricts Origin header by default).
        Socket("127.0.0.1", server.listeningPort).use { sock ->
            val req = "POST /ntda3/install HTTP/1.1\r\n" +
                "Host: 127.0.0.1:${server.listeningPort}\r\n" +
                "Origin: https://evil.example\r\n" +
                "X-NiPlay-Pin: ${server.sessionPin}\r\n" +
                "Content-Length: 0\r\n\r\n"
            sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            sock.getOutputStream().flush()
            val statusLine = sock.getInputStream().bufferedReader().readLine()
            assertTrue(statusLine.contains("403"))
        }

        val badInstallPin = (URL("$baseUrl/ntda3/install").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(0)
            setRequestProperty("X-NiPlay-Pin", "000000")
        }
        assertEquals(403, badInstallPin.responseCode)
    }

    @Test
    fun rejectsDowngradeMovingInstallOversizedHeadersAndPreservesParentOtaFiles() {
        val externalOta = context.getExternalFilesDir("ota") ?: File(context.cacheDir, "ota")
        externalOta.mkdirs()
        val parentHttpsPart = File(externalOta, "https-download.apk.part").apply { writeText("keep-me") }
        val parked = AtomicReference(true)
        var installedCount = 0

        val server = Ntda3LanOtaServer(
            context = context,
            port = 0,
            targetDirOverride = null,
            apkValidator = { ValidatedLanApk(context.packageName, 1714, "0.1") },
            currentVersionProvider = { Triple(1715, "0.1", "abc1715") },
            onInstallRequested = { installedCount++ },
            canInstallProvider = { parked.get() },
        )
        assertTrue(server.start())
        servers += server
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"
        val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01)

        // Downgrade (1714 < 1715) rejected with 400.
        val downgrade = (URL("$baseUrl/ntda3/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
            setRequestProperty("X-NiPlay-Pin", server.sessionPin)
        }
        downgrade.outputStream.use { it.write(payload) }
        assertEquals(400, downgrade.responseCode)
        assertTrue(parentHttpsPart.isFile)
        server.stop()

        // Valid version + moving vehicle -> 409 Conflict on /ntda3/install, and files land in ota/lan/.
        val server2 = Ntda3LanOtaServer(
            context = context,
            port = 0,
            targetDirOverride = null,
            apkValidator = { ValidatedLanApk(context.packageName, 1716, "0.1") },
            currentVersionProvider = { Triple(1715, "0.1", "abc1715") },
            onInstallRequested = { installedCount++ },
            canInstallProvider = { parked.get() },
        )
        assertTrue(server2.start())
        servers += server2
        val baseUrl2 = "http://127.0.0.1:${server2.listeningPort}"

        val uploadOk = (URL("$baseUrl2/ntda3/upload?pin=${server2.sessionPin}").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
        }
        uploadOk.outputStream.use { it.write(payload) }
        assertEquals(200, uploadOk.responseCode)
        assertTrue(parentHttpsPart.isFile)
        assertTrue(File(File(externalOta, "lan"), "ntda3-lan-1716.apk").isFile)

        parked.set(false)
        val movingInstall = (URL("$baseUrl2/ntda3/install").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(0)
            setRequestProperty("X-NiPlay-Pin", server2.sessionPin)
        }
        assertEquals(409, movingInstall.responseCode)
        assertEquals(0, installedCount)

        // Oversized HTTP headers (>16 KiB) return 431 cleanly.
        Socket("127.0.0.1", server2.listeningPort).use { sock ->
            val hugeHeader = "GET /ntda3/status HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pad: " + "a".repeat(17_000) + "\r\n\r\n"
            sock.getOutputStream().write(hugeHeader.toByteArray(Charsets.US_ASCII))
            sock.getOutputStream().flush()
            val statusLine = sock.getInputStream().bufferedReader().readLine()
            assertTrue(statusLine.contains("431"))
        }

        parentHttpsPart.delete()
        File(externalOta, "lan").deleteRecursively()
    }

    @Test
    @Suppress("DEPRECATION")
    fun validateSignedApkRequiresNonEmptyOfflineMfiAssets() {
        val dir = tempDir()
        val sig = Signature("01020304")
        val pm = mock(PackageManager::class.java)
        val installedInfo = PackageInfo().apply {
            packageName = context.packageName
            signatures = arrayOf(sig)
        }
        val archiveInfo = PackageInfo().apply {
            packageName = context.packageName
            versionCode = 1800
            versionName = "0.1"
            signatures = arrayOf(sig)
        }
        `when`(pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)).thenReturn(installedInfo)
        val wrapped = object : ContextWrapper(context) {
            override fun getPackageManager(): PackageManager = pm
        }

        val noAssetsApk = File(dir, "no-mfi.apk")
        ZipOutputStream(FileOutputStream(noAssetsApk)).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.write("Manifest-Version: 1.0\n".toByteArray())
            zip.closeEntry()
        }
        `when`(pm.getPackageArchiveInfo(noAssetsApk.absolutePath, PackageManager.GET_SIGNATURES)).thenReturn(archiveInfo)
        val err1 = assertThrows(IllegalArgumentException::class.java) {
            Ntda3LanOtaServer.validateSignedApk(wrapped, noAssetsApk)
        }
        assertTrue(err1.message!!.contains("assets/offline-mfi/"))

        val emptyAssetApk = File(dir, "empty-mfi.apk")
        ZipOutputStream(FileOutputStream(emptyAssetApk)).use { zip ->
            zip.putNextEntry(ZipEntry("assets/offline-mfi/identity.pk8"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("assets/offline-mfi/certificate.p7b"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }
        `when`(pm.getPackageArchiveInfo(emptyAssetApk.absolutePath, PackageManager.GET_SIGNATURES)).thenReturn(archiveInfo)
        val err2 = assertThrows(IllegalArgumentException::class.java) {
            Ntda3LanOtaServer.validateSignedApk(wrapped, emptyAssetApk)
        }
        assertTrue(err2.message!!.contains("identity.pk8"))

        val validApk = File(dir, "valid-mfi.apk")
        ZipOutputStream(FileOutputStream(validApk)).use { zip ->
            zip.putNextEntry(ZipEntry("assets/offline-mfi/identity.pk8"))
            zip.write(byteArrayOf(4, 5, 6))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("assets/offline-mfi/certificate.p7b"))
            zip.write(byteArrayOf(7, 8, 9))
            zip.closeEntry()
        }
        `when`(pm.getPackageArchiveInfo(validApk.absolutePath, PackageManager.GET_SIGNATURES)).thenReturn(archiveInfo)
        val validated = Ntda3LanOtaServer.validateSignedApk(wrapped, validApk)
        assertEquals(1800, validated.versionCode)
    }

    @Test
    fun allowsPrivateLanAddressesAndRejectsPublicIps() {
        assertTrue(Ntda3LanOtaServer.isPrivateLanAddress(InetAddress.getByName("192.168.49.63")))
        assertTrue(Ntda3LanOtaServer.isPrivateLanAddress(InetAddress.getByName("172.20.10.2")))
        assertTrue(Ntda3LanOtaServer.isPrivateLanAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(Ntda3LanOtaServer.isPrivateLanAddress(InetAddress.getByName("127.0.0.1")))

        assertFalse(Ntda3LanOtaServer.isPrivateLanAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(Ntda3LanOtaServer.isPrivateLanAddress(InetAddress.getByName("104.21.10.242")))
    }

    private fun tempDir(): File = File(context.cacheDir, "lan-ota-test-${System.nanoTime()}").apply {
        mkdirs()
        tempDirs += this
    }
}
