package com.shilapi.xcertplay.media

import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCrypto
import android.os.IBinder
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE,
    shadows = [AudioRendererStartupTest.FailingCodec::class, AudioRendererStartupTest.StartupTrack::class])
class AudioRendererStartupTest {
    @Before fun setUp() {
        ShadowMediaCodecList.reset()
        ShadowMediaCodec.clearCodecs()
        FailingCodec.stage = ""
        StartupTrack.minBufferSize = 4096
        StartupTrack.trackState = AudioTrack.STATE_INITIALIZED
        StartupTrack.releases = 0
    }

    @After fun tearDown() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
    }

    @Test fun opusWithoutAFirmwareDecoderFallsBackToSoftwareDecoder() {
        val reports = CopyOnWriteArrayList<String>()
        val ready = CountDownLatch(1)
        val sink = AndroidMediaSink(surface = null, onAudioDiagnostic = { message ->
            reports += message
            if (message.startsWith("Audio: ready")) ready.countDown()
        })
        val id = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, "media")
        try {
            sink.onAudioStarted(id, format, 0)
            assertTrue("software Opus renderer should become ready: $reports", ready.await(2, TimeUnit.SECONDS))
            val renderer = renderer(sink, id)
            assertTrue("softwareOpusDecoder should be active", renderer.field<SoftwareOpusDecoder?>("softwareOpusDecoder") != null)
            assertTrue(reports.toString(), reports.any { it.startsWith("Audio: ready audioType=media codec=OPUS") })
        } finally {
            sink.close()
        }
    }

    @Test fun codecCreateConfigureAndStartFailuresTerminateTheRenderer() {
        for (stage in listOf("create", "configure", "start")) {
            FailingCodec.stage = stage
            val result = start(AudioCodecKind.AAC_LC, stage)

            assertTrue(stage, result.reports.any { it.startsWith("Audio: renderer failed") })
        }
    }

    @Test fun unsupportedTrackBufferSizeTerminatesInsteadOfConsumingPackets() {
        StartupTrack.minBufferSize = AudioTrack.ERROR_BAD_VALUE

        val result = start(AudioCodecKind.LPCM)

        assertTrue(result.reports.toString(), result.reports.any { it.contains("minBufferResult=-2") })
        assertTrue(result.reports.toString(), result.reports.any { it.startsWith("Audio: renderer failed") })
    }

    @Test fun uninitializedTrackFailsWithoutReadyOrQueuedPackets() {
        StartupTrack.trackState = AudioTrack.STATE_UNINITIALIZED

        val result = start(AudioCodecKind.LPCM)

        assertTrue(result.reports.toString(), result.reports.any { it.startsWith("Audio: renderer failed") })
        assertFalse(result.reports.toString(), result.reports.any { it.startsWith("Audio: ready") })
        assertNull("no built track may remain: ${result.reports}", result.track)
    }

    @Test fun truncatedRfc3640AccessUnitIsCountedAndReported() {
        val reports = CopyOnWriteArrayList<String>()
        val sink = AndroidMediaSink(surface = null, onAudioDiagnostic = reports::add)
        val id = AudioStreamId(102, "media")
        val format = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 102, "media")
        val rtp = ByteArray(12) + byteArrayOf(0, 16, 0, 32, 0x11, 0x22)
        try {
            sink.onAudioRtp(id, format, rtp, 0)
            val renderer = renderer(sink, id)
            val packetType = Class.forName("com.shilapi.xcertplay.media.AudioRenderer\$AudioPacket")
            val packet = packetType.declaredConstructors.single().apply { isAccessible = true }
                .newInstance(rtp, 0, 0L)
            renderer.javaClass.getDeclaredMethod("handle", packetType).apply { isAccessible = true }
                .invoke(renderer, packet)
            renderer.javaClass.getDeclaredMethod("logStatsIfDue", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(renderer, true)

            assertEquals(1, renderer.field<Int>("invalidAacPackets"))
            assertTrue(reports.toString(), reports.any { it.contains("invalidAacPacketsTotal=1") })
        } finally {
            sink.close()
        }
    }

    private fun start(codec: AudioCodecKind, stage: String = ""): StartResult {
        val reports = CopyOnWriteArrayList<String>()
        val failed = CountDownLatch(1)
        val sink = AndroidMediaSink(surface = null, onAudioDiagnostic = { message ->
            reports += message
            if (message.startsWith("Audio: renderer failed")) failed.countDown()
        })
        val id = AudioStreamId(100, "media")
        val format = AudioFormat(codec, 48_000, if (codec == AudioCodecKind.OPUS) 1 else 2, 100, "media")
        try {
            sink.onAudioStarted(id, format, 0)
            val renderer = renderer(sink, id)
            val thread = renderer.field<Thread>("thread")
            val terminated = failed.await(1, TimeUnit.SECONDS)
            assertTrue("$stage renderer did not fail: state=${thread.state} " +
                "stack=${thread.stackTrace.take(6).toList()} reports=$reports", terminated)
            thread.join(1_000)
            assertFalse("renderer thread must exit", thread.isAlive)
            assertFalse("renderer must reject later packets", renderer.field("running"))
            assertNull("track must be released", renderer.field<AudioTrack?>("track"))
            sink.onAudioRtp(id, format, ByteArray(12) + byteArrayOf(1, 2, 3, 4), 0)
            assertTrue("a terminated renderer must not queue more RTP", renderer.field<java.util.Queue<*>>("queue").isEmpty())
            return StartResult(reports, renderer.field<AudioTrack?>("track"))
        } finally {
            sink.close()
        }
    }

    private fun renderer(sink: AndroidMediaSink, id: AudioStreamId): Any =
        checkNotNull(sink.field<Map<AudioStreamId, Any>>("audioRenderers")[id])

    private data class StartResult(val reports: List<String>, val track: AudioTrack?)

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.field(name: String): T {
        var type: Class<*>? = javaClass
        while (type != null) {
            try {
                return type.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("no field $name on $javaClass")
    }

    @Implements(MediaCodec::class)
    class FailingCodec : ShadowMediaCodec() {
        @Implementation override fun __constructor__(name: String, encoder: Boolean, reclaim: Boolean) {
            if (stage == "create") throw IllegalStateException("injected create failure")
            super.__constructor__(name, encoder, reclaim)
        }

        @Implementation override fun native_configure(
            keys: Array<String>, values: Array<Any>, surface: Surface, crypto: MediaCrypto, flags: Int,
        ) {
            if (stage == "configure") throw IllegalStateException("injected configure failure")
            super.native_configure(keys, values, surface, crypto, flags)
        }

        @Implementation override fun native_configure(
            keys: Array<String>, values: Array<Any>, surface: Surface, crypto: MediaCrypto,
            binder: IBinder, flags: Int,
        ) {
            if (stage == "configure") throw IllegalStateException("injected configure failure")
            super.native_configure(keys, values, surface, crypto, binder, flags)
        }

        @Implementation override fun native_configure(
            keys: Array<String>, values: Array<Any>, surface: Surface, crypto: MediaCrypto,
            `object`: Any, flags: Int,
        ) {
            if (stage == "configure") throw IllegalStateException("injected configure failure")
            super.native_configure(keys, values, surface, crypto, `object`, flags)
        }

        @Implementation override fun native_start() {
            if (stage == "start") throw IllegalStateException("injected start failure")
            super.native_start()
        }

        companion object { var stage = "" }
    }

    @Implements(AudioTrack::class)
    class StartupTrack {
        @Implementation fun getState(): Int = trackState
        @Implementation fun release() { releases++ }

        companion object {
            var minBufferSize = 4096
            var trackState = AudioTrack.STATE_INITIALIZED
            var releases = 0

            @JvmStatic @Implementation
            fun getMinBufferSize(sampleRateInHz: Int, channelConfig: Int, audioFormat: Int): Int = minBufferSize
        }
    }
}
