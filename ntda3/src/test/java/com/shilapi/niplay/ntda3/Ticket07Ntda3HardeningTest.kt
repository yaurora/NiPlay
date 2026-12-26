package com.shilapi.niplay.ntda3

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class Ticket07Ntda3HardeningTest {

    @Test
    fun diagnosticExportRedactsMultilineFailureLineByLine() {
        val context = RuntimeEnvironment.getApplication()
        val failure = "Connect failed at 192.168.49.1\npassword=supersecret\nstage=RTSP"
        val report = Ntda3DiagnosticExport.formatReport(
            context = context,
            status = CarPlayStatus.Failed(failure),
            sessionActive = false,
            reachedStage = 1,
            firstFrame = "ok\nDIRECT-ab-NTDA3",
            transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.WIFI_P2P,
            rawLines = emptyList(),
            nowMillis = 0L,
        )
        assertTrue(report.contains("Connect failed at [ip]"))
        assertTrue(report.contains("[redacted]"))
        assertTrue(report.contains("stage=RTSP"))
        assertFalse(report.contains("supersecret"))
        assertFalse(report.contains("192.168.49.1"))
        assertTrue(report.contains("[wifi-direct-ssid]"))
    }

    @Test
    fun anwLinkAccessQueuesAcrossThreadsClosesCleanlyAndFailsLoudlyOnOverflow() {
        val access = AnwLinkAccess(maxBufferedBytes = 16)
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        access.writeIncoming(payload)
        access.writeIncoming(byteArrayOf(6, 7))
        val buf = ByteArray(7)
        assertEquals(5, access.input.read(buf, 0, 7))
        assertEquals(2, access.input.read(buf, 5, 2))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7), buf)

        // Overflow closes stream and clears queued bytes instead of stalling Binder.
        access.writeIncoming(ByteArray(10))
        access.writeIncoming(ByteArray(10))
        assertEquals(-1, access.input.read(ByteArray(4)))

        // Blocking read wakes with EOF when closePipes() is called.
        val openAccess = AnwLinkAccess(maxBufferedBytes = 64)
        val readResult = AtomicInteger(-99)
        val done = CountDownLatch(1)
        Thread {
            readResult.set(openAccess.input.read(ByteArray(8)))
            done.countDown()
        }.start()
        Thread.sleep(30)
        openAccess.closePipes()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(-1, readResult.get())
    }

    @Test
    fun anwCallbacksIgnoreNullByteArrayWithoutThrowing() {
        val received = AtomicInteger(0)
        val socketCallback = AnwSocketDataCallback(
            activeIndex = { 1 },
            onFrame = { _, _ -> received.incrementAndGet() },
        )
        val sppCallback = AnwSppDataCallback(
            activeIndex = { 1 },
            onFrame = { _, _ -> received.incrementAndGet() },
        )
        socketCallback.SocketDataIND(1, null, 10)
        sppCallback.SPPDataIND(1, null, 10)
        assertEquals(0, received.get())
    }

    @Test
    fun anwSocketClientResetsCallbacksOnDisconnectAndRunsLateSuccessExactlyOnce() {
        var capturedConn: ServiceConnection? = null
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                capturedConn = conn
                conn.onServiceConnected(ComponentName("com.anwsdk.service", "AnwPhoneLink"), mock(IBinder::class.java))
                return true
            }

            override fun unbindService(conn: ServiceConnection) = Unit
        }
        val client = AnwSocketClient(context = context, mode = AnwBluetoothMode.ROLE_LADDER, bindTimeoutMillis = 200L)
        try {
            client.bind()
            val socketField = AnwSocketClient::class.java.getDeclaredField("socketCallback").apply { isAccessible = true }
            val sppField = AnwSocketClient::class.java.getDeclaredField("sppCallback").apply { isAccessible = true }
            val proxyField = AnwSocketClient::class.java.getDeclaredField("cachedAnwProxy").apply { isAccessible = true }
            socketField.set(client, AnwSocketDataCallback({ 0 }, { _, _ -> }))
            sppField.set(client, AnwSppDataCallback({ 0 }, { _, _ -> }))
            proxyField.set(client, Any())

            capturedConn!!.onServiceDisconnected(ComponentName("com.anwsdk.service", "AnwPhoneLink"))
            assertNull(socketField.get(client))
            assertNull(sppField.get(client))
            assertNull(proxyField.get(client))

            val lateCount = AtomicInteger(0)
            val lateValue = AtomicReference<Int?>(null)
            val allowFinish = CountDownLatch(1)
            val finished = CountDownLatch(1)
            var thrown: IOException? = null
            try {
                client.callOnBinderThread(
                    timeoutMillis = 30L,
                    description = "slow-connect",
                    onLateSuccess = { v ->
                        lateCount.incrementAndGet()
                        lateValue.set(v)
                        finished.countDown()
                    },
                ) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (allowFinish.count > 0 && System.nanoTime() < deadline) {
                        try {
                            allowFinish.await(50, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            // Simulate an uninterruptible Binder transact returning after timeout.
                        }
                    }
                    42
                }
            } catch (e: IOException) {
                thrown = e
            }
            assertNotNull(thrown)
            allowFinish.countDown()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            Thread.sleep(20)
            assertEquals(1, lateCount.get())
            assertEquals(42, lateValue.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun hsaeProxyObjectMethodsImplementIdentitySemanticsAndReverseCloseClearsCallbacks() {
        val dummyInterface = Runnable::class.java
        val proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(dummyInterface)) { p, m, a ->
            if (m.declaringClass == Any::class.java) {
                return@newProxyInstance HsaeAutosdk.handleProxyObjectMethod(p, m, a, "TestListener")
            }
            null
        }
        val other = Any()
        assertTrue(proxy == proxy)
        assertFalse(proxy == other)
        assertEquals(System.identityHashCode(proxy), proxy.hashCode())
        assertTrue(proxy.toString().startsWith("TestListener@"))

        var diagCalls = 0
        var stateCalls = 0
        val reverse = HsaeReverseStatus(javaClass.classLoader) { diagCalls++ }
        val diagField = HsaeReverseStatus::class.java.getDeclaredField("diagnosticCallback").apply { isAccessible = true }
        val stateField = HsaeReverseStatus::class.java.getDeclaredField("onStateChange").apply { isAccessible = true }
        stateField.set(reverse, { _: HsaeReverseStatus.State -> stateCalls++ })
        reverse.close()
        assertNull(diagField.get(reverse))
        assertNull(stateField.get(reverse))
        reverse.onReverseStateChanged(true)
        assertEquals(0, diagCalls)
        assertEquals(0, stateCalls)
    }

    @Test
    fun hsaeMicrophoneGateCloseWakesWaitingAcquireThread() {
        val restoreEntered = CountDownLatch(1)
        val allowRestoreExit = CountDownLatch(1)
        val gate = object : HsaeMicrophoneGate(
            classLoader = javaClass.classLoader,
            onDiagnostic = {},
            voiceBinderPublished = { true },
            readCaptureStatus = { "closed" },
            nowMillis = System::currentTimeMillis,
            sleepMillis = { Thread.sleep(5) },
            customRunAsync = { task -> Thread(task).start() },
        ) {
            override fun stopWakeRecord(): Boolean = true
            override fun reStartWakeRecord(): Boolean {
                restoreEntered.countDown()
                allowRestoreExit.await(5, TimeUnit.SECONDS)
                return true
            }
        }
        assertTrue(gate.acquire("s1"))
        gate.release("s1")
        assertTrue(restoreEntered.await(2, TimeUnit.SECONDS))

        val acquireDone = CountDownLatch(1)
        val acquireResult = AtomicReference<Boolean?>(null)
        Thread {
            acquireResult.set(gate.acquire("s2"))
            acquireDone.countDown()
        }.start()
        Thread.sleep(30)
        gate.close()
        assertTrue("acquire() must wake immediately when close() runs", acquireDone.await(1, TimeUnit.SECONDS))
        assertEquals(false, acquireResult.get())
        allowRestoreExit.countDown()
    }

    @Test
    fun lanOtaServerLocksOutAfterFiveInvalidPinsAndSetsCacheDirExecutable() {
        val context = RuntimeEnvironment.getApplication()
        val cacheSubdir = File(context.cacheDir, "ota/lan").apply { mkdirs() }
        val server = Ntda3LanOtaServer(
            context = context,
            port = 0,
            targetDirOverride = cacheSubdir,
            apkValidator = { ValidatedLanApk(context.packageName, 1716, "0.1") },
            currentVersionProvider = { Triple(1715, "0.1", "abc1715") },
        )
        assertTrue(server.start())
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            repeat(4) {
                val conn = (URL("$baseUrl/ntda3/install").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setFixedLengthStreamingMode(0)
                    setRequestProperty("X-NiPlay-Pin", "000000")
                }
                assertEquals(403, conn.responseCode)
            }
            val fifth = (URL("$baseUrl/ntda3/install").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(0)
                setRequestProperty("X-NiPlay-Pin", "000000")
            }
            assertEquals(429, fifth.responseCode)

            // Even the real PIN stays locked out with 429 until restart.
            val sixthWithRealPin = (URL("$baseUrl/ntda3/install").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(0)
                setRequestProperty("X-NiPlay-Pin", server.sessionPin)
            }
            assertEquals(429, sixthWithRealPin.responseCode)

            // Restart resets the lockout and generates a fresh PIN.
            server.stop()
            assertTrue(server.start())
            val validPayload = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01)
            val upload = (URL("http://127.0.0.1:${server.listeningPort}/ntda3/upload").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(validPayload.size)
                setRequestProperty("X-NiPlay-Pin", server.sessionPin)
            }
            upload.outputStream.use { it.write(validPayload) }
            assertEquals(200, upload.responseCode)
            assertTrue(cacheSubdir.canExecute())
            assertTrue(cacheSubdir.parentFile!!.canExecute())
        } finally {
            server.stop()
            File(context.cacheDir, "ota").deleteRecursively()
        }
    }

    @Test
    fun niPlayActivityClearsPendingWiredGenerationWhenVpnAlreadyConsentedAndCoalescesOtaHint() {
        val controller = org.robolectric.Robolectric.buildActivity(NiPlayActivity::class.java).setup()
        val activity = controller.get()
        try {
            val pendingField = NiPlayActivity::class.java.getDeclaredField("pendingWiredGeneration").apply {
                isAccessible = true
            }
            val startWired = NiPlayActivity::class.java.getDeclaredMethod("startWiredCarPlay").apply {
                isAccessible = true
            }
            // Simulate VPN consent already granted (VpnService.prepare returns null).
            org.mockito.Mockito.mockStatic(android.net.VpnService::class.java).use { vpn ->
                vpn.`when`<Intent?> { android.net.VpnService.prepare(activity) }.thenReturn(null)
                startWired.invoke(activity)
            }
            assertEquals(0L, pendingField.getLong(activity))

            val inFlightField = NiPlayActivity::class.java.getDeclaredField("lanOtaHintRefreshInFlight").apply {
                isAccessible = true
            }
            val inFlight = inFlightField.get(activity) as java.util.concurrent.atomic.AtomicBoolean
            inFlight.set(true)
            val refreshUi = NiPlayActivity::class.java.getDeclaredMethod(
                "refreshOtaUi",
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            refreshUi.invoke(activity, false)
            assertTrue(inFlight.get())
            inFlight.set(false)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
