package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.net.Socket
import java.security.SecureRandom
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayAudioStreamIsolationTest {
    @Test fun guidanceSetupAndMediaReplacementKeepTheOtherAudioStreamAlive() {
        val session = session()
        val engine = CarPlayMediaEngine(object : MediaSink {})
        try {
            assertNotNull(engine.onAudio(session, 100, setup("media")))
            val streams = streams(engine)
            val mediaKey = CarPlayMediaEngine.StreamKey(session, 100, "media")
            val firstMedia = streams[mediaKey]
            assertNotNull(engine.onAudio(session, 100, setup("default")))
            val guidanceKey = CarPlayMediaEngine.StreamKey(session, 100, "default")
            val guidance = streams[guidanceKey]
            assertSame(firstMedia, streams[mediaKey])
            assertEquals(2, streams.size)
            assertNotNull(engine.onAudio(session, 100, setup("MEDIA")))
            assertNotSame(firstMedia, streams[mediaKey])
            assertSame(guidance, streams[guidanceKey])
            assertEquals(2, streams.size)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun typeTeardownClosesEveryVariantButKeepsOtherTypes() {
        val stopped = mutableListOf<AudioStreamId>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onAudioStopped(id: AudioStreamId) { stopped.add(id) }
        })
        val session = session()
        try {
            assertNotNull(engine.onAudio(session, 100, setup("media")))
            assertNotNull(engine.onAudio(session, 100, setup("default")))
            assertNotNull(engine.onAudio(session, 102, setup("media")))
            stopped.clear()
            engine.onTeardown(session, 100)
            assertEquals(setOf(AudioStreamId(100, "media"), AudioStreamId(100, "default")), stopped.toSet())
            assertEquals(setOf(CarPlayMediaEngine.StreamKey(session, 102, "media")), streams(engine).keys)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun unknownAudioFormatIsDeclinedBeforeOpeningAStream() {
        val session = session()
        val engine = CarPlayMediaEngine(object : MediaSink {})
        try {
            val setup = setup("media") + ("audioFormat" to 0x02000000L)
            assertNull(engine.onAudio(session, 100, setup))
            assertTrue(streams(engine).isEmpty())
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun opusSetupIsDeclinedBeforeOpeningAStreamWhenTheDecoderIsMissing() {
        val session = session()
        val engine = CarPlayMediaEngine(object : MediaSink {}, opusDecoderAvailable = false)
        try {
            val setup = setup("telephony") + ("audioFormat" to 0x10000000L)
            assertNull(engine.onAudio(session, 100, setup))
            assertTrue(streams(engine).isEmpty())
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun p350ZeroOrMissingMainAudioFormatUsesFactoryPcmFallback() {
        for (setup in listOf(setup("media") - "audioFormat", setup("media") + ("audioFormat" to 0L))) {
            val session = session()
            val engine = CarPlayMediaEngine(object : MediaSink {}, zeroAudioFormatAsPcm = true)
            try {
                assertNotNull(engine.onAudio(session, 100, setup))
                val format = audioFormat(engine, CarPlayMediaEngine.StreamKey(session, 100, "media"))
                assertEquals(AudioCodecKind.LPCM, format.codec)
                assertEquals(44_100, format.sampleRate)
                assertEquals(2, format.channels)
            } finally {
                engine.onSessionClosed(session)
                session.close()
            }
        }
    }

    @Test fun p350AltAudioAlsoUsesTheFactoryPcmFallback() {
        val session = session()
        val engine = CarPlayMediaEngine(object : MediaSink {}, zeroAudioFormatAsPcm = true)
        try {
            assertNotNull(engine.onAudio(session, 101, setup("media") + ("audioFormat" to 0L)))
            assertEquals(44_100, audioFormat(engine,
                CarPlayMediaEngine.StreamKey(session, 101, "media")).sampleRate)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun zeroFormatFallbackIsScopedAwayFromModernDefaultAndHighAudio() {
        val session = session()
        val modern = CarPlayMediaEngine(object : MediaSink {})
        val p350 = CarPlayMediaEngine(object : MediaSink {}, zeroAudioFormatAsPcm = true)
        try {
            assertNull(modern.onAudio(session, 100, setup("media") - "audioFormat"))
            assertNull(p350.onAudio(session, 102, setup("media") - "audioFormat"))
            assertNull(p350.onAudio(session, 100, setup("media") + ("audioFormat" to 0x02000000L)))
        } finally {
            p350.onSessionClosed(session)
            modern.onSessionClosed(session)
            session.close()
        }
    }

    private fun audioFormat(engine: CarPlayMediaEngine, key: CarPlayMediaEngine.StreamKey): AudioFormat {
        val metas = CarPlayMediaEngine::class.java.getDeclaredField("audioMeta").apply { isAccessible = true }
            .get(engine) as Map<*, *>
        val meta = checkNotNull(metas[key])
        return meta.javaClass.getDeclaredField("format").apply { isAccessible = true }.get(meta) as AudioFormat
    }

    private fun setup(audioType: String): Map<String, Any?> = mapOf(
        "audioType" to audioType,
        "audioFormat" to 0x8000L,
        "streamConnectionID" to 42L,
    )

    @Suppress("UNCHECKED_CAST")
    private fun streams(engine: CarPlayMediaEngine): MutableMap<CarPlayMediaEngine.StreamKey, Closeable> =
        CarPlayMediaEngine::class.java.getDeclaredField("streams").apply { isAccessible = true }
            .get(engine) as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>

    private fun session(): AirPlaySession {
        val session = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(), pairings = PairingStore(), mfi = null,
            listener = object : AirPlaySessionListener {}, media = object : AirPlayMediaHandler {},
        )
        val secret = ByteArray(32).also(SecureRandom()::nextBytes)
        session.pairVerify.installVerifiedSecretForTest(secret)
        return session
    }
}
