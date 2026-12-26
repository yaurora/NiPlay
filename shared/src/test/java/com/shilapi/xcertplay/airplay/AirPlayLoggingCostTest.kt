package com.shilapi.xcertplay.airplay

import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayLoggingCostTest {
    @Test
    fun event200ResponsesDoNotDecodeOrLogWithoutTrace() {
        val body = BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 110))))
        val raw = ("RTSP/1.0 200 OK\r\nCSeq: 7\r\nContent-Length: ${body.size}\r\n\r\n")
            .toByteArray(Charsets.US_ASCII) + body

        val logsWithoutTrace = Collections.synchronizedList(mutableListOf<String>())
        ShadowLog.clear()
        runEventStream(raw, wantsTrace = false) { logsWithoutTrace += it }

        assertFalse(
            "200 OK event response must not emit debugLog when wantsTrace=false: $logsWithoutTrace",
            logsWithoutTrace.any { it.contains("airplay event rsp") },
        )
        assertFalse(
            "200 OK event response must not emit Log.INFO when wantsTrace=false",
            ShadowLog.getLogsForTag("xcertplay-usb")
                .any { it.type == Log.INFO && it.msg.contains("airplay event rsp") },
        )

        val logsWithTrace = Collections.synchronizedList(mutableListOf<String>())
        runEventStream(raw, wantsTrace = true) { logsWithTrace += it }
        assertTrue(
            "200 OK event response should emit TRACE when wantsTrace=true: $logsWithTrace",
            logsWithTrace.any {
                it.startsWith("TRACE airplay event rsp proto=RTSP/1.0 status=200") &&
                    it.contains("payloadKeys=[streams]")
            },
        )
    }

    @Test
    fun non200EventResponsesStillLogViaDebugLogWithoutTrace() {
        val raw = ("RTSP/1.0 400 Bad Request\r\nCSeq: 9\r\nContent-Length: 0\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)

        val logs = Collections.synchronizedList(mutableListOf<String>())
        runEventStream(raw, wantsTrace = false) { logs += it }

        assertTrue(
            "Non-200 event response must still call debugLog: $logs",
            logs.any { it.contains("airplay event rsp proto=RTSP/1.0 status=400") },
        )
    }

    @Test
    fun tableDrivenToHexStringMatchesLowercaseHex() {
        assertEquals("", ByteArray(0).toHexString())
        assertEquals("000a7f80ff", byteArrayOf(0x00, 0x0a, 0x7f, 0x80.toByte(), 0xff.toByte()).toHexString())
    }

    private fun runEventStream(
        plaintext: ByteArray,
        wantsTrace: Boolean,
        onLog: (String) -> Unit,
    ) {
        val readKey = ByteArray(32) { 1 }
        val writeKey = ByteArray(32) { 2 }
        val senderCipher = ControlCipher(writeKey, readKey)
        val encrypted = senderCipher.encrypt(plaintext)

        val listener = object : AirPlaySessionListener {
            override val wantsTrace: Boolean get() = wantsTrace
            override fun onDebugLog(message: String) {
                onLog(message)
            }
        }
        val session = AirPlaySession(
            Socket(),
            AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1.0", AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity.generate(),
            PairingStore(),
            null,
            listener,
            object : AirPlayMediaHandler {},
        )
        val fakeSocket = object : Socket() {
            private val input = ByteArrayInputStream(encrypted)
            private val output = ByteArrayOutputStream()
            override fun getInputStream() = input
            override fun getOutputStream() = output
        }
        AirPlaySession::class.java.getDeclaredField("eventSocket").apply { isAccessible = true }.set(session, fakeSocket)
        AirPlaySession::class.java.getDeclaredField("eventCipher").apply { isAccessible = true }
            .set(session, ControlCipher(readKey, writeKey))
        val method = AirPlaySession::class.java.getDeclaredMethod("runEventRead", Socket::class.java)
            .apply { isAccessible = true }
        try {
            method.invoke(session, fakeSocket)
        } finally {
            session.close()
        }
    }
}
