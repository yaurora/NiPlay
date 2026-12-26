package com.shilapi.xcertplay.airplay

import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlaySessionAuthGateTest {
    @Test
    fun unauthenticatedRequestsAreRejectedEvenAfterPairVerifyM1() {
        val activeCalls = AtomicInteger()
        val setupCalls = AtomicInteger()
        val commandCalls = AtomicInteger()
        val feedbackCalls = AtomicInteger()
        val bufferedCalls = AtomicInteger()
        val identity = AirPlayIdentity.generate()
        val session = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(800, 480),
                mainBufferedAudio = true,
            ),
            identity = identity,
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {
                override fun onSessionActive(session: AirPlaySession) { activeCalls.incrementAndGet() }
                override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) { commandCalls.incrementAndGet() }
            },
            media = object : AirPlayMediaHandler {
                override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
                    setupCalls.incrementAndGet()
                    return 12345
                }
                override fun onBufferedAudioControl(session: AirPlaySession, method: String, body: Map<String, Any?>): Map<String, Any?>? {
                    bufferedCalls.incrementAndGet()
                    return null
                }
                override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
                    feedbackCalls.incrementAndGet()
                    return null
                }
            },
        )
        try {
            // /info and /pair-verify M1 stay reachable before authentication.
            assertEquals(200, invokeHandle(session, RtspMessage.Request("GET", "/info", "RTSP/1.0", emptyMap(), ByteArray(0))).status ?: 200)
            val clientEphemeral = AirPlayCrypto.x25519Generate()
            val m1 = Tlv8Codec.encode(
                listOf(
                    Tlv8Item(0x06, byteArrayOf(1)),
                    Tlv8Item(0x03, clientEphemeral.publicKey),
                ),
            )
            assertEquals(200, invokeHandle(session, RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), m1)).status ?: 200)
            assertFalse(session.isAuthenticated)
            assertNull(session.sharedSecret)

            val setupBody = BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 110))))
            val cmdBody = BplistCodec.encode(mapOf("type" to "requestUI"))
            val blocked = listOf(
                RtspMessage.Request("SETUP", "rtsp://test/1", "RTSP/1.0", emptyMap(), setupBody),
                RtspMessage.Request("SETUP", "rtsp://test/info", "RTSP/1.0", emptyMap(), setupBody),
                RtspMessage.Request("RECORD", "rtsp://test/1", "RTSP/1.0", emptyMap(), ByteArray(0)),
                RtspMessage.Request("SET_PARAMETER", "rtsp://test/1", "RTSP/1.0", emptyMap(), ByteArray(0)),
                RtspMessage.Request("TEARDOWN", "rtsp://test/1", "RTSP/1.0", emptyMap(), ByteArray(0)),
                RtspMessage.Request("SETRATE", "rtsp://test/1", "RTSP/1.0", emptyMap(), BplistCodec.encode(mapOf("rate" to 1))),
                RtspMessage.Request("GETANCHOR", "rtsp://test/1", "RTSP/1.0", emptyMap(), ByteArray(0)),
                RtspMessage.Request("POST", "/auth-setup", "RTSP/1.0", emptyMap(), ByteArray(33) { 1 }),
                RtspMessage.Request("POST", "/command", "RTSP/1.0", emptyMap(), cmdBody),
                RtspMessage.Request("POST", "/feedback", "RTSP/1.0", emptyMap(), ByteArray(0)),
                RtspMessage.Request("GET", "/unknown", "RTSP/1.0", emptyMap(), ByteArray(0)),
            )
            for (req in blocked) {
                val rsp = invokeHandle(session, req)
                assertEquals("expected 403 for ${req.method} ${req.path}", 403, rsp.status)
            }
            assertEquals(0, activeCalls.get())
            assertEquals(0, setupCalls.get())
            assertEquals(0, commandCalls.get())
            assertEquals(0, feedbackCalls.get())
            assertEquals(0, bufferedCalls.get())
        } finally {
            session.close()
        }
    }

    @Test
    fun authenticatedSessionAllowsPostPairingMethods() {
        val activeCalls = AtomicInteger()
        val commandCalls = AtomicInteger()
        val identity = AirPlayIdentity.generate()
        val controllerKeys = AirPlayCrypto.ed25519Generate()
        val controllerId = "paired-iphone".toByteArray(Charsets.UTF_8)
        val pairings = PairingStore().apply { save("paired-iphone", controllerKeys.publicKey) }
        val session = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(800, 480),
            ),
            identity = identity,
            pairings = pairings,
            mfi = null,
            listener = object : AirPlaySessionListener {
                override fun onSessionActive(session: AirPlaySession) { activeCalls.incrementAndGet() }
                override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) { commandCalls.incrementAndGet() }
            },
            media = object : AirPlayMediaHandler {},
        )
        try {
            // Complete real pair-verify M1-M4.
            val clientEphemeral = AirPlayCrypto.x25519Generate()
            val m1 = Tlv8Codec.encode(
                listOf(
                    Tlv8Item(0x06, byteArrayOf(1)),
                    Tlv8Item(0x03, clientEphemeral.publicKey),
                ),
            )
            val m2 = Tlv8Codec.decode(invokeHandle(session, RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), m1)).body)
            val serverEphemeralPub = m2[0x03]!!
            val shared = AirPlayCrypto.x25519Shared(clientEphemeral.privateKey, serverEphemeralPub)
            val encKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Pair-Verify-Encrypt-Salt".toByteArray(Charsets.US_ASCII),
                "Pair-Verify-Encrypt-Info".toByteArray(Charsets.US_ASCII),
            )
            val sig = AirPlayCrypto.ed25519Sign(controllerKeys.privateKey, clientEphemeral.publicKey + controllerId + serverEphemeralPub)
            val sub = Tlv8Codec.encode(listOf(Tlv8Item(0x01, controllerId), Tlv8Item(0x0a, sig)))
            val m3 = Tlv8Codec.encode(
                listOf(
                    Tlv8Item(0x06, byteArrayOf(3)),
                    Tlv8Item(0x05, AirPlayCrypto.chachaSeal(encKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub)),
                ),
            )
            val m4 = Tlv8Codec.decode(invokeHandle(session, RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), m3)).body)
            assertEquals(4, m4[0x06]!!.single().toInt())
            assertNull("M4 error unexpected", m4[0x07])
            assertTrue(session.pairVerify.isVerified)
            assertNotNull(session.sharedSecret)
            // Control loop installs cipher right after writing M4 response.
            val keys = session.pairVerify.controlKeys!!
            session.cipher = ControlCipher(keys.readKey, keys.writeKey)
            assertTrue(session.isAuthenticated)

            assertEquals(200, invokeHandle(session, RtspMessage.Request("RECORD", "rtsp://test/1", "RTSP/1.0", emptyMap(), ByteArray(0))).status ?: 200)
            assertEquals(200, invokeHandle(session, RtspMessage.Request("POST", "/command", "RTSP/1.0", emptyMap(), BplistCodec.encode(mapOf("type" to "requestUI")))).status ?: 200)
            assertEquals(1, activeCalls.get())
            assertEquals(1, commandCalls.get())
        } finally {
            session.close()
        }
    }

    private fun invokeHandle(session: AirPlaySession, request: RtspMessage.Request): RtspMessage.Response =
        AirPlaySession::class.java.getDeclaredMethod("handle", RtspMessage.Request::class.java)
            .apply { isAccessible = true }
            .invoke(session, request) as RtspMessage.Response
}
