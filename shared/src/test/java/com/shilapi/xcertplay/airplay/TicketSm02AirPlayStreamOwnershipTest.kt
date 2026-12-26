package com.shilapi.xcertplay.airplay

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
class TicketSm02AirPlayStreamOwnershipTest {
    @Test
    fun pipelinedPlaintextAfterPairVerifyM3IsRejectedAndDoesNotExecute() {
        val identity = AirPlayIdentity.generate()
        val controllerKeys = AirPlayCrypto.ed25519Generate()
        val controllerId = "ctrl-sm02".toByteArray(Charsets.UTF_8)
        val pairings = PairingStore().apply { save(String(controllerId, Charsets.UTF_8), controllerKeys.publicKey) }
        val activeCalls = AtomicInteger(0)

        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            client.soTimeout = 3_000
            val accepted = server.accept()
            val session = AirPlaySession(
                socket = accepted,
                config = testConfig(),
                identity = identity,
                pairings = pairings,
                mfi = null,
                listener = object : AirPlaySessionListener {
                    override fun onSessionActive(session: AirPlaySession) {
                        activeCalls.incrementAndGet()
                    }
                },
                media = object : AirPlayMediaHandler {},
            )
            try {
                session.start()
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                val eph = AirPlayCrypto.x25519Generate()
                val m1 = Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)), Tlv8Item(0x03, eph.publicKey)))
                out.write(buildRtsp("POST", "/pair-verify", 1, m1))
                out.flush()
                val m2Resp = readOnePlainRtspResponse(inp)
                val serverPub = Tlv8Codec.decode(m2Resp)[0x03]!!
                val shared = AirPlayCrypto.x25519Shared(eph.privateKey, serverPub)
                val encKey = AirPlayCrypto.hkdfSha512(
                    shared,
                    "Pair-Verify-Encrypt-Salt".toByteArray(Charsets.US_ASCII),
                    "Pair-Verify-Encrypt-Info".toByteArray(Charsets.US_ASCII),
                )
                val sig = AirPlayCrypto.ed25519Sign(controllerKeys.privateKey, eph.publicKey + controllerId + serverPub)
                val sub = Tlv8Codec.encode(listOf(Tlv8Item(0x01, controllerId), Tlv8Item(0x0a, sig)))
                val m3 = Tlv8Codec.encode(
                    listOf(
                        Tlv8Item(0x06, byteArrayOf(3)),
                        Tlv8Item(0x05, AirPlayCrypto.chachaSeal(encKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub)),
                    ),
                )
                // Pipeline a forged plaintext RECORD + padding past its 'RE' (17746 B) length prefix so decrypt fails immediately.
                val combined = buildRtsp("POST", "/pair-verify", 2, m3) +
                    buildRtsp("RECORD", "rtsp://test/1", 3, ByteArray(0)) +
                    ByteArray(18_000)
                out.write(combined)
                out.flush()
                val m4Resp = readOnePlainRtspResponse(inp)
                assertEquals(4, Tlv8Codec.decode(m4Resp)[0x06]!!.single().toInt())

                // Session must close on decrypt failure rather than execute pipelined plaintext RECORD.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!session.isClosed && System.nanoTime() < deadline) Thread.sleep(10)
                assertTrue("session must close after forged plaintext pipeline", session.isClosed)
                assertEquals(0, activeCalls.get())
            } finally {
                session.close()
                client.close()
            }
        }
    }

    @Test
    fun pipelinedCiphertextAfterM3AndReverifyKeyRotationBothDecrypt() {
        val identity = AirPlayIdentity.generate()
        val controllerKeys = AirPlayCrypto.ed25519Generate()
        val controllerId = "ctrl-sm02-rot".toByteArray(Charsets.UTF_8)
        val pairings = PairingStore().apply { save(String(controllerId, Charsets.UTF_8), controllerKeys.publicKey) }
        val activeCalls = AtomicInteger(0)

        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            client.soTimeout = 3_000
            val accepted = server.accept()
            val session = AirPlaySession(
                socket = accepted,
                config = testConfig(),
                identity = identity,
                pairings = pairings,
                mfi = null,
                listener = object : AirPlaySessionListener {
                    override fun onSessionActive(session: AirPlaySession) {
                        activeCalls.incrementAndGet()
                    }
                },
                media = object : AirPlayMediaHandler {},
            )
            try {
                session.start()
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                fun clientCipherFor(shared: ByteArray) = ControlCipher(
                    readKey = AirPlayCrypto.hkdfSha512(
                        shared,
                        "Control-Salt".toByteArray(Charsets.US_ASCII),
                        "Control-Read-Encryption-Key".toByteArray(Charsets.US_ASCII),
                        32,
                    ),
                    writeKey = AirPlayCrypto.hkdfSha512(
                        shared,
                        "Control-Salt".toByteArray(Charsets.US_ASCII),
                        "Control-Write-Encryption-Key".toByteArray(Charsets.US_ASCII),
                        32,
                    ),
                )

                val eph1 = AirPlayCrypto.x25519Generate()
                out.write(buildRtsp("POST", "/pair-verify", 1, Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)), Tlv8Item(0x03, eph1.publicKey)))))
                out.flush()
                val pub1 = Tlv8Codec.decode(readOnePlainRtspResponse(inp))[0x03]!!
                val shared1 = AirPlayCrypto.x25519Shared(eph1.privateKey, pub1)
                val encKey1 = AirPlayCrypto.hkdfSha512(shared1, "Pair-Verify-Encrypt-Salt".toByteArray(Charsets.US_ASCII), "Pair-Verify-Encrypt-Info".toByteArray(Charsets.US_ASCII))
                val sig1 = AirPlayCrypto.ed25519Sign(controllerKeys.privateKey, eph1.publicKey + controllerId + pub1)
                val sub1 = Tlv8Codec.encode(listOf(Tlv8Item(0x01, controllerId), Tlv8Item(0x0a, sig1)))
                val m3_1 = Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(3)), Tlv8Item(0x05, AirPlayCrypto.chachaSeal(encKey1, AirPlayCrypto.nonceLabel("PV-Msg03"), sub1))))
                val cipher1 = clientCipherFor(shared1)

                // Pipeline legitimate encrypted RECORD right after plaintext M3.
                out.write(buildRtsp("POST", "/pair-verify", 2, m3_1) + cipher1.encrypt(buildRtsp("RECORD", "rtsp://test/1", 3, ByteArray(0))))
                out.flush()
                assertEquals(4, Tlv8Codec.decode(readOnePlainRtspResponse(inp))[0x06]!!.single().toInt())
                val encBuf = CompactingByteBuffer()
                val plainBuf = CompactingByteBuffer()
                val recResp = readOneEncryptedRtspResponse(inp, cipher1, encBuf, plainBuf)
                assertTrue(recResp.startsWith("RTSP/1.0 200 OK"))
                assertEquals(1, activeCalls.get())

                // Re-verify over encrypted channel and pipeline RECORD under the rotated key.
                val eph2 = AirPlayCrypto.x25519Generate()
                out.write(cipher1.encrypt(buildRtsp("POST", "/pair-verify", 4, Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)), Tlv8Item(0x03, eph2.publicKey))))))
                out.flush()
                val m2_2 = readOneEncryptedRtspResponse(inp, cipher1, encBuf, plainBuf)
                val pub2 = Tlv8Codec.decode(rtspBody(m2_2))[0x03]!!
                val shared2 = AirPlayCrypto.x25519Shared(eph2.privateKey, pub2)
                val encKey2 = AirPlayCrypto.hkdfSha512(shared2, "Pair-Verify-Encrypt-Salt".toByteArray(Charsets.US_ASCII), "Pair-Verify-Encrypt-Info".toByteArray(Charsets.US_ASCII))
                val sig2 = AirPlayCrypto.ed25519Sign(controllerKeys.privateKey, eph2.publicKey + controllerId + pub2)
                val sub2 = Tlv8Codec.encode(listOf(Tlv8Item(0x01, controllerId), Tlv8Item(0x0a, sig2)))
                val m3_2 = Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(3)), Tlv8Item(0x05, AirPlayCrypto.chachaSeal(encKey2, AirPlayCrypto.nonceLabel("PV-Msg03"), sub2))))
                val cipher2 = clientCipherFor(shared2)
                out.write(
                    cipher1.encrypt(buildRtsp("POST", "/pair-verify", 5, m3_2)) +
                        cipher2.encrypt(buildRtsp("RECORD", "rtsp://test/1", 6, ByteArray(0))),
                )
                out.flush()
                val m4_2 = readOneEncryptedRtspResponse(inp, cipher1, encBuf, plainBuf)
                assertEquals(4, Tlv8Codec.decode(rtspBody(m4_2))[0x06]!!.single().toInt())
                val plainBuf2 = CompactingByteBuffer()
                val rec2 = readOneEncryptedRtspResponse(inp, cipher2, encBuf, plainBuf2)
                assertTrue(rec2.startsWith("RTSP/1.0 200 OK"))
                assertEquals(2, activeCalls.get())
            } finally {
                session.close()
                client.close()
            }
        }
    }

    @Test
    fun failedSetupDoesNotNotifySetupResponseSent() {
        val setupNotified = AtomicInteger(0)
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            client.soTimeout = 3_000
            val accepted = server.accept()
            val session = AirPlaySession(
                socket = accepted,
                config = testConfig(),
                identity = AirPlayIdentity.generate(),
                pairings = PairingStore(),
                mfi = null,
                listener = object : AirPlaySessionListener {},
                media = object : AirPlayMediaHandler {
                    override fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? {
                        throw IllegalStateException("boom")
                    }

                    override fun onSetupResponseSent(session: AirPlaySession) {
                        setupNotified.incrementAndGet()
                    }
                },
            )
            try {
                session.markAuthenticatedForTest(ByteArray(32) { 9 })
                val clientCipher = ControlCipher(ByteArray(32) { 9 }, ByteArray(32) { 9 })
                session.start()
                val body = BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 130L))))
                client.getOutputStream().write(clientCipher.encrypt(buildRtsp("SETUP", "rtsp://test/1", 1, body)))
                client.getOutputStream().flush()
                val resp = readOneEncryptedRtspResponse(client.getInputStream(), clientCipher, CompactingByteBuffer(), CompactingByteBuffer())
                assertTrue(resp.startsWith("RTSP/1.0 500"))
                assertEquals(0, setupNotified.get())
            } finally {
                session.close()
                client.close()
            }
        }
    }

    @Test
    fun overlappingSessionTeardownAndUnduckDoNotAffectNewOwnerAndClosedSessionCannotRegister() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) { events += "screen:$type:$active" }
            override fun onAudioStopped(id: AudioStreamId) { events += "audioStop:${id.type}:${id.audioType}" }
            override fun onMicrophoneStopped(id: AudioStreamId) { events += "micStop:${id.type}:${id.audioType}" }
            override fun onAudioDuck(ducked: Boolean) { events += "duck:$ducked" }
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val s1 = testSession()
        val s2 = testSession()
        try {
            val screenSetup = mapOf("type" to 110L, "streamConnectionID" to 10L)
            val micSetup = mapOf(
                "type" to 100L,
                "audioType" to "speechrecognition",
                "audioFormat" to 0x800L,
                "shk" to ByteArray(32) { 7 },
                "dataPort" to 5000L,
                "streamConnectionID" to 123L,
            )
            assertNotNull(engine.onScreen(s1, 110, screenSetup))
            assertNotNull(engine.onAudio(s1, 100, micSetup))
            engine.onAudioDuck(s1, true)

            assertNotNull(engine.onScreen(s2, 110, screenSetup))
            assertNotNull(engine.onAudio(s2, 100, micSetup))
            engine.onAudioDuck(s2, true)
            events.clear()

            engine.onAudioDuck(s1, false)
            s1.close()
            engine.onSessionClosed(s1)
            assertTrue("old session must not tear down new owner: $events", events.isEmpty())

            // Closed session s1 must reject new streams and duck requests.
            assertNull(engine.onScreen(s1, 110, screenSetup))
            assertNull(engine.onAudio(s1, 100, micSetup))
            engine.onAudioDuck(s1, true)
            assertTrue(events.isEmpty())

            // Closing s2 DOES release sink state.
            engine.onSessionClosed(s2)
            assertTrue("duck:false" in events)
            assertTrue("screen:110:false" in events)
            assertTrue("micStop:100:speechrecognition" in events)
            assertTrue("audioStop:100:speechrecognition" in events)
        } finally {
            s1.close()
            s2.close()
        }
    }

    @Test
    fun invalidAudioSetupPreservesHealthyExistingStream() {
        val stopped = AtomicInteger(0)
        val engine = CarPlayMediaEngine(
            object : MediaSink {
                override fun onAudioStopped(id: AudioStreamId) {
                    stopped.incrementAndGet()
                }
            },
        )
        val session = testSession()
        try {
            val validSetup = mapOf(
                "type" to 100L,
                "audioType" to "media",
                "audioFormat" to 0x800L,
                "shk" to ByteArray(32) { 7 },
                "streamConnectionID" to 123L,
            )
            assertNotNull(engine.onAudio(session, 100, validSetup))
            assertNull(engine.onAudio(session, 100, mapOf("audioType" to "media", "audioFormat" to 0x800L)))
            assertEquals(0, stopped.get())
            assertNotNull(engine.onFeedback(session))
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun streamAndSessionTeardownCloseVideoSettingsChannel() {
        val engine = CarPlayMediaEngine(object : MediaSink {})
        val session = testSession()
        try {
            val setup = mapOf(
                "type" to 130L,
                "clientTypeUUID" to VideoInCar.SETTINGS_CHANNEL_UUID,
                "seed" to 42L,
                "streamConnectionID" to 99L,
            )
            val reply1 = engine.onDataStream(session, setup)
            assertNotNull(reply1)
            assertEquals(2L, reply1!!["streamID"])
            assertEquals(listOf(2L), teardownDataStreamIds(mapOf("streams" to listOf(mapOf("type" to 130L, "streamID" to 2L)))))

            val channels = CarPlayMediaEngine::class.java.getDeclaredField("videoSettingsChannels")
                .apply { isAccessible = true }
                .get(engine) as Map<*, *>
            assertEquals(1, channels.size)
            engine.onDataStreamTeardown(session, 2L)
            assertEquals(0, channels.size)

            assertNotNull(engine.onDataStream(session, setup))
            assertEquals(1, channels.size)
            engine.onTeardown(session, 130)
            assertEquals(0, channels.size)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun screenStreamClosedBeforeAcceptDoesNotInvokeListenerAndIapTunnelAwaitReturnsFalseOnClose() {
        val stream = ScreenStream(ByteArray(32) { 1 }, InetAddress.getLoopbackAddress())
        stream.close()
        val threw = runCatching { stream.listen(object : ScreenStream.Listener {}) }.isFailure
        assertTrue(threw)

        val tunnel = IapTunnel(ByteArray(32) { 2 }, InetAddress.getLoopbackAddress())
        tunnel.listen(object : IapTunnel.Listener {})
        tunnel.close()
        assertFalse(tunnel.awaitPeerConnection(100))

        // Verify superseded socket closing does not emit onClosed.
        val closedCause = AtomicReference<Throwable?>(null)
        val tunnel2 = IapTunnel(ByteArray(32) { 3 }, InetAddress.getLoopbackAddress())
        try {
            val port = tunnel2.listen(object : IapTunnel.Listener {
                override fun onClosed(cause: Throwable?) {
                    closedCause.set(cause)
                }
            })
            val sock1 = Socket(InetAddress.getLoopbackAddress(), port)
            Thread.sleep(50)
            val sock2 = Socket(InetAddress.getLoopbackAddress(), port)
            Thread.sleep(100)
            assertNull("superseded socket must not fire onClosed", closedCause.get())
            sock1.close()
            sock2.close()
        } finally {
            tunnel2.close()
        }
    }

    private fun testConfig() = AirPlayConfig(
        deviceName = "test",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:01",
        sourceVersion = "1.0",
        main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
        videoInCar = true,
    )

    private fun testSession(): AirPlaySession {
        val peerSocket = object : Socket() {
            override fun getRemoteSocketAddress(): SocketAddress =
                InetSocketAddress(InetAddress.getLoopbackAddress(), 7000)
        }
        return AirPlaySession(
            socket = peerSocket,
            config = testConfig(),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = object : AirPlayMediaHandler {},
        ).also {
            it.pairVerify.installVerifiedSecretForTest(ByteArray(32) { 5 })
        }
    }

    private fun buildRtsp(method: String, path: String, cseq: Int, body: ByteArray): ByteArray {
        val head = "$method $path RTSP/1.0\r\nCSeq: $cseq\r\nContent-Length: ${body.size}\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        return head + body
    }

    private fun readOnePlainRtspResponse(input: java.io.InputStream): ByteArray {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            check(b >= 0) { "EOF reading RTSP header" }
            buf.write(b)
            val bytes = buf.toByteArray()
            val text = String(bytes, Charsets.US_ASCII)
            val idx = text.indexOf("\r\n\r\n")
            if (idx >= 0) {
                val len = text.substring(0, idx).lineSequence()
                    .firstOrNull { it.lowercase().startsWith("content-length:") }
                    ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                val body = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(body, read, len - read)
                    check(n >= 0) { "EOF reading RTSP body" }
                    read += n
                }
                return body
            }
        }
    }

    private fun readOneEncryptedRtspResponse(
        input: java.io.InputStream,
        cipher: ControlCipher,
        encBuf: CompactingByteBuffer,
        plainBuf: CompactingByteBuffer,
    ): String {
        val tmp = ByteArray(4096)
        while (true) {
            if (plainBuf.size > 0) {
                val text = String(plainBuf.data, plainBuf.head, plainBuf.size, Charsets.ISO_8859_1)
                val idx = text.indexOf("\r\n\r\n")
                if (idx >= 0) {
                    val len = text.substring(0, idx).lineSequence()
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                    val total = idx + 4 + len
                    if (plainBuf.size >= total) {
                        val out = text.substring(0, total)
                        plainBuf.consume(total)
                        return out
                    }
                }
            }
            if (encBuf.size > 0) {
                val consumed = cipher.decryptInto(encBuf.data, encBuf.head, encBuf.size, plainBuf, maxFrames = 1)
                if (consumed > 0) {
                    encBuf.consume(consumed)
                    continue
                }
            }
            val n = input.read(tmp)
            check(n >= 0) { "EOF reading encrypted RTSP response" }
            encBuf.append(tmp, 0, n)
        }
    }

    private fun rtspBody(message: String): ByteArray {
        val idx = message.indexOf("\r\n\r\n")
        return message.substring(idx + 4).toByteArray(Charsets.ISO_8859_1)
    }
}
