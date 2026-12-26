package com.shilapi.xcertplay.airplay

import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SetupMediaPrewarmEngineTest {
    private val key = ByteArray(32) { (it + 1).toByte() }

    @Before
    fun setUp() {
        ShadowMediaCodecList.reset()
    }

    @After
    fun tearDown() {
        ShadowMediaCodecList.reset()
    }

    @Test
    fun audioSetupTriggersOnAudioPreparedBeforeAnyRtpPacketAndTeardownStopsIt() {
        val prepared = CopyOnWriteArrayList<Pair<AudioStreamId, AudioFormat>>()
        val started = CopyOnWriteArrayList<AudioStreamId>()
        val stopped = CopyOnWriteArrayList<AudioStreamId>()
        val sink = object : MediaSink {
            override fun onAudioPrepared(id: AudioStreamId, format: AudioFormat) {
                prepared += id to format
            }

            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
                started += id
            }

            override fun onAudioStopped(id: AudioStreamId) {
                stopped += id
            }
        }
        val engine = CarPlayMediaEngine(sink)
        val session = testSession()
        try {
            assertNotNull(engine.onAudio(session, 100, audioSetup("media", formatBits = 0x8000L)))
            assertNotNull(engine.onAudio(session, 100, audioSetup("telephony", formatBits = 0x10L)))
            assertNotNull(engine.onAudio(session, 101, audioSetup("default", formatBits = 0x800L)))
            assertNotNull(engine.onAudio(session, 102, audioSetup("media", formatBits = 0x00800000L)))

            assertTrue("onAudioStarted must not fire during SETUP: $started", started.isEmpty())
            assertEquals(4, prepared.size)
            assertEquals(AudioStreamId(100, "media"), prepared[0].first)
            assertEquals(AudioCodecKind.LPCM, prepared[0].second.codec)
            assertEquals(48_000, prepared[0].second.sampleRate)
            assertEquals(AudioStreamId(100, "telephony"), prepared[1].first)
            assertEquals(AudioCodecKind.LPCM, prepared[1].second.codec)
            assertEquals(16_000, prepared[1].second.sampleRate)
            assertEquals(AudioStreamId(101, "default"), prepared[2].first)
            assertEquals(44_100, prepared[2].second.sampleRate)
            assertEquals(AudioStreamId(102, "media"), prepared[3].first)
            assertEquals(AudioCodecKind.AAC_LC, prepared[3].second.codec)
            assertEquals(48_000, prepared[3].second.sampleRate)

            // Tearing down before any RTP arrives must still notify sink to release prewarmed renderers.
            engine.onTeardown(session, 100)
            assertEquals(
                setOf(AudioStreamId(100, "media"), AudioStreamId(100, "telephony")),
                stopped.toSet(),
            )
            engine.onSessionClosed(session)
            assertEquals(
                setOf(
                    AudioStreamId(100, "media"),
                    AudioStreamId(100, "telephony"),
                    AudioStreamId(101, "default"),
                    AudioStreamId(102, "media"),
                ),
                stopped.toSet(),
            )
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun bufferedAudioSetupPreparesAndTeardownWithoutPlaybackCleansUp() {
        val events = CopyOnWriteArrayList<String>()
        val sink = object : MediaSink {
            override fun onAudioPrepared(id: AudioStreamId, format: AudioFormat) {
                events += "prepare:${id.type}:${id.audioType}:${format.codec}:${format.sampleRate}"
            }

            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
                events += "start:$firstSample"
            }

            override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
                events += "rtp:$sample"
            }

            override fun onAudioStopped(id: AudioStreamId) {
                events += "stop:${id.type}:${id.audioType}"
            }
        }
        val engine = CarPlayMediaEngine(sink)
        val earlyTeardownSession = testSession()
        try {
            assertNotNull(engine.onBufferedAudio(earlyTeardownSession, bufferedSetup()))
            assertEquals(listOf("prepare:103:media:AAC_LC:48000"), events.toList())

            engine.onTeardown(earlyTeardownSession, BufferedAudioStream.STREAM_TYPE)
            assertEquals(
                listOf("prepare:103:media:AAC_LC:48000", "stop:103:media"),
                events.toList(),
            )
        } finally {
            engine.onSessionClosed(earlyTeardownSession)
            earlyTeardownSession.close()
        }

        // Normal playback: SETRATE(1) must keep the prewarmed renderer alive until onAudioStarted reuses it.
        events.clear()
        val playSession = testSession()
        try {
            val reply = engine.onBufferedAudio(playSession, bufferedSetup())!!
            assertEquals(listOf("prepare:103:media:AAC_LC:48000"), events.toList())
            Socket("127.0.0.1", reply["dataPort"] as Int).use { socket ->
                sendBufferedFrame(socket, sequence = 0, timestamp = 1024)
                engine.onBufferedAudioControl(playSession, "SETRATE", mapOf("rate" to 1, "rtpTime" to 1024))
                waitFor { events.contains("rtp:1024") }
            }
            val startIdx = events.indexOf("start:1024")
            assertTrue("expected onAudioStarted after prepare: $events", startIdx > 0)
            assertFalse(
                "SETRATE(1) must not tear down the prewarmed renderer before onAudioStarted: $events",
                events.subList(0, startIdx).any { it.startsWith("stop:") },
            )
        } finally {
            engine.onSessionClosed(playSession)
            playSession.close()
        }
    }

    @Test
    fun screenSetupTriggersOnVideoPreparedWithH264DefaultAndNegotiatedHevc() {
        val prepared = CopyOnWriteArrayList<Pair<Int, VideoCodec>>()
        val activeEvents = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                activeEvents += type to active
            }

            override fun onVideoPrepared(type: Int, codec: VideoCodec) {
                prepared += type to codec
            }
        }
        val engine = CarPlayMediaEngine(sink)
        val h264Session = testSession(hevc = false)
        try {
            assertNotNull(engine.onScreen(h264Session, 110, mapOf("streamConnectionID" to 1L)))
            assertNotNull(engine.onScreen(h264Session, 111, mapOf("streamConnectionID" to 2L)))

            assertEquals(
                listOf(110 to VideoCodec.H264, 111 to VideoCodec.H264),
                prepared.toList(),
            )
            assertEquals(listOf(110 to true, 111 to true), activeEvents.toList())

            engine.onTeardown(h264Session, 110)
            assertTrue(activeEvents.contains(110 to false))
        } finally {
            engine.onSessionClosed(h264Session)
            h264Session.close()
        }

        // Negotiate HEVC during initial SETUP, then open screen stream.
        ShadowMediaCodecList.reset()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("c2.test.hevc.decoder")
                .setCapabilities(
                    MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1280, 720))
                        .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface))
                        .setProfileLevels(emptyArray())
                        .build(),
                )
                .build(),
        )
        prepared.clear()
        val hevcSession = testSession(hevc = true, media = engine)
        try {
        val handleSetup = AirPlaySession::class.java.getDeclaredMethod("handleSetup", RtspMessage.Request::class.java)
            .apply { isAccessible = true }
        val setupReq = RtspMessage.Request(
            method = "SETUP",
            path = "rtsp://localhost/1",
            protocol = "RTSP/1.0",
            headers = mapOf("content-type" to "application/x-apple-binary-plist"),
            body = BplistCodec.encode(
                mapOf(
                    "deviceID" to "AA:BB:CC:DD:EE:FF",
                    "timingPort" to 0L,
                    "features" to listOf("hevc"),
                ),
            ),
        )
            val response = handleSetup.invoke(hevcSession, setupReq) as RtspMessage.Response
            assertEquals(200, response.status ?: 200)

            assertNotNull(engine.onScreen(hevcSession, 110, mapOf("streamConnectionID" to 3L)))
            assertEquals(listOf(110 to VideoCodec.H265), prepared.toList())
        } finally {
            engine.onSessionClosed(hevcSession)
            hevcSession.close()
        }
    }

    @Test
    fun midPrewarmTeardownNotifiesSinkCleanupForAudioAndVideo() {
        val events = CopyOnWriteArrayList<String>()
        lateinit var engine: CarPlayMediaEngine
        lateinit var session: AirPlaySession
        val sink = object : MediaSink {
            override fun onAudioPrepared(id: AudioStreamId, format: AudioFormat) {
                events += "audioPrepare:${id.type}:${id.audioType}"
                engine.onTeardown(session, id.type)
            }

            override fun onAudioStopped(id: AudioStreamId) {
                events += "audioStop:${id.type}:${id.audioType}"
            }

            override fun onScreenStreamActive(type: Int, active: Boolean) {
                events += "screen:$type:$active"
            }

            override fun onVideoPrepared(type: Int, codec: VideoCodec) {
                events += "videoPrepare:$type"
                engine.onTeardown(session, type)
            }
        }
        engine = CarPlayMediaEngine(sink)
        session = testSession()
        try {
            assertNotNull(engine.onAudio(session, 100, audioSetup("media", formatBits = 0x8000L)))
            assertTrue(
                "teardown racing onAudioPrepared must clean up prepared audio: $events",
                events.last() == "audioStop:100:media",
            )
            events.clear()
            assertNotNull(engine.onScreen(session, 110, mapOf("streamConnectionID" to 9L)))
            assertTrue(
                "teardown racing onVideoPrepared must deactivate prepared screen: $events",
                events.last() == "screen:110:false",
            )
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    private fun audioSetup(audioType: String, formatBits: Long): Map<String, Any?> = mapOf(
        "audioType" to audioType,
        "audioFormat" to formatBits,
        "streamConnectionID" to 42L,
    )

    private fun bufferedSetup(): Map<String, Any?> = mapOf(
        "type" to 103L,
        "audioFormat" to 0x00800000L,
        "ct" to 4L,
        "spf" to 1024L,
        "shk" to key,
        "streamConnectionID" to 77L,
    )

    private fun sendBufferedFrame(socket: Socket, sequence: Int, timestamp: Int) {
        val header = ByteBuffer.allocate(12).apply {
            put(0x80.toByte()); put(0x60.toByte())
            putShort(sequence.toShort())
            putInt(timestamp)
            putInt(1)
        }.array()
        val nonceTail = ByteBuffer.allocate(8).putLong(sequence.toLong()).array()
        val nonce = ByteArray(12).also { nonceTail.copyInto(it, 4) }
        val sealed = AirPlayCrypto.chachaSeal(key, nonce, byteArrayOf(0x21, 0x00, 0x01, 0x02), header.copyOfRange(4, 12))
        val body = header + sealed + nonceTail
        DataOutputStream(socket.getOutputStream()).apply {
            writeShort(2 + body.size)
            write(body)
            flush()
        }
    }

    private fun testSession(
        hevc: Boolean = false,
        media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
    ): AirPlaySession {
        val peerSocket = object : Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
            override fun getRemoteSocketAddress(): SocketAddress =
                InetSocketAddress(InetAddress.getLoopbackAddress(), 7000)
        }
        val session = AirPlaySession(
            socket = peerSocket,
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0",
                main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
                hevc = hevc,
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = media,
        )
        val secret = ByteArray(32).also(SecureRandom()::nextBytes)
        session.pairVerify.installVerifiedSecretForTest(secret)
        return session
    }

    private fun waitFor(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }
}
