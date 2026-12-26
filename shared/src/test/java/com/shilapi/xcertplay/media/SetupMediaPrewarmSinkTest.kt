package com.shilapi.xcertplay.media

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Build
import android.os.IBinder
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.VideoCodec
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    manifest = Config.NONE,
    shadows = [
        SetupMediaPrewarmSinkTest.TrackingCodec::class,
        SetupMediaPrewarmSinkTest.TrackingAudioTrack::class,
    ],
)
class SetupMediaPrewarmSinkTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val audioManager get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val avcC = byteArrayOf(
        1, 0x42, 0xC0.toByte(), 0x1E, 0xFF.toByte(), 0xE1.toByte(),
        0, 4, 0x67, 0x42, 0xC0.toByte(), 0x1E,
        1, 0, 2, 0x68, 0xCE.toByte(),
    )
    private val hvcC = byteArrayOf(
        1, 1, 0x60, 0, 0, 0, 0x90.toByte(), 0, 0, 0, 0, 0, 0x78,
        0xF0.toByte(), 0, 0xFC.toByte(), 0xFD.toByte(), 0xF8.toByte(), 0xF8.toByte(), 0, 0, 0x0F, 1,
        0x20, 0, 1, 0, 4, 0x40, 1, 0x0C, 1,
    )
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
    private val freescaleName = "OMX.Freescale.std.video_decoder.avc.v3.hw-based"

    private val passthrough = object : ShadowMediaCodec.CodecConfig.Codec {
        override fun process(input: ByteBuffer, output: ByteBuffer) {
            if (input.hasRemaining()) {
                val n = minOf(input.remaining(), output.remaining())
                val buf = ByteArray(n)
                input.get(buf)
                output.put(buf)
            }
        }
    }

    @Before
    fun setUp() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
        TrackingCodec.reset()
        TrackingAudioTrack.reset()
        shadowOf(audioManager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        ShadowMediaCodec.addDecoder(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, passthrough),
        )
        ShadowMediaCodec.addDecoder(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, passthrough),
        )
        ShadowMediaCodec.addDecoder(
            MediaFormat.MIMETYPE_VIDEO_HEVC,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, passthrough),
        )
    }

    @After
    fun tearDown() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
        TrackingCodec.reset()
        TrackingAudioTrack.reset()
    }

    @Test
    fun audioPrewarmPreparesDecoderAndTrackWithoutAcquiringAudioFocusOrHostSignalsUntilStart() {
        val reports = CopyOnWriteArrayList<String>()
        val mediaReady = CountDownLatch(1)
        val telephonyReady = CountDownLatch(1)
        val navReady = CountDownLatch(1)
        val focusRequested = CountDownLatch(1)
        val firstPcm = CountDownLatch(1)
        val mediaChanges = CopyOnWriteArrayList<Boolean>()
        val telephonyStarts = AtomicInteger()
        val micGateCalls = AtomicInteger()

        val sink = AndroidMediaSink(
            context = context,
            audioFocusEnabled = true,
            mediaBufferMillis = MediaAudioBuffer.DEFAULT_MILLIS,
            onAudioDiagnostic = { msg ->
                reports += msg
                if (msg.startsWith("Audio: ready audioType=media")) mediaReady.countDown()
                if (msg.startsWith("Audio: ready audioType=telephony")) telephonyReady.countDown()
                if (msg.startsWith("Audio: ready audioType=default")) navReady.countDown()
                if (msg.startsWith("Audio: focus requested")) focusRequested.countDown()
            },
            onMediaAudioChanged = { mediaChanges += it },
            onTelephonyAudioStarted = { telephonyStarts.incrementAndGet() },
            beforeMicrophoneStart = { _, _ -> micGateCalls.incrementAndGet(); true },
        )
        sink.setFirstAudioPcmHandler { firstPcm.countDown() }

        val mediaId = AudioStreamId(102, "media")
        val mediaFormat = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 102, "media")
        val telephonyId = AudioStreamId(100, "telephony")
        val telephonyFormat = AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony")
        val navId = AudioStreamId(101, "default")
        val navFormat = AudioFormat(AudioCodecKind.LPCM, 44_100, 2, 101, "default")

        try {
            sink.onAudioPrepared(mediaId, mediaFormat)
            sink.onAudioPrepared(telephonyId, telephonyFormat)
            sink.onAudioPrepared(navId, navFormat)

            assertTrue("AAC media track should prewarm: $reports", mediaReady.await(3, TimeUnit.SECONDS))
            assertTrue("Telephony track should prewarm: $reports", telephonyReady.await(3, TimeUnit.SECONDS))
            assertTrue("Navigation track should prewarm: $reports", navReady.await(3, TimeUnit.SECONDS))

            // Critical F60/F63 + OEM coexistence invariant: ZERO focus, host telephony, media state, mic, or play().
            assertNull("AudioFocus must NOT be requested during SETUP prewarm", shadowOf(audioManager).lastAudioFocusRequest)
            assertTrue("onMediaAudioChanged must NOT fire during prewarm: $mediaChanges", mediaChanges.isEmpty())
            assertEquals("onTelephonyAudioStarted must NOT fire during prewarm", 0, telephonyStarts.get())
            assertEquals("microphone host gate must NOT run during prewarm", 0, micGateCalls.get())
            assertEquals("AudioTrack.play must NOT run during prewarm", 0, TrackingAudioTrack.plays.get())
            assertEquals(1, TrackingCodec.creates.get())
            assertEquals(3, TrackingAudioTrack.creates.get())

            // Verify music keeps jitter buffer threshold while navigation/telephony stays low-latency.
            val prewarmedMedia = audioRenderer(sink, mediaId)
            val prewarmedNav = audioRenderer(sink, navId)
            val mediaStartBytes = field<Int>(prewarmedMedia, "startThresholdBytes")
            val navStartBytes = field<Int>(prewarmedNav, "startThresholdBytes")
            assertTrue(
                "Music jitter buffer start threshold ($mediaStartBytes) must remain substantially larger than low-latency prompt ($navStartBytes)",
                mediaStartBytes >= 40_000 && navStartBytes < mediaStartBytes,
            )

            // Starting playback with matching format must reuse the exact prewarmed renderer & codec/track.
            sink.onAudioStarted(mediaId, mediaFormat, 0)
            assertSame(prewarmedMedia, audioRenderer(sink, mediaId))
            assertTrue("AudioFocus must be requested once playback starts: $reports", focusRequested.await(3, TimeUnit.SECONDS))
            assertNotNull(shadowOf(audioManager).lastAudioFocusRequest)
            assertEquals(AudioManager.AUDIOFOCUS_GAIN, shadowOf(audioManager).lastAudioFocusRequest.durationHint)
            assertEquals(listOf(true), mediaChanges.toList())
            assertEquals("No second AAC codec should be created on matching start", 1, TrackingCodec.creates.get())
            assertEquals("No extra AudioTrack should be created on matching start", 3, TrackingAudioTrack.creates.get())

            // Submit a minimal AAC RTP packet and verify immediate PCM delivery on prewarmed track.
            val rtp = ByteArray(12) + byteArrayOf(0x00, 0x10, 0x00, 0x20, 0x11, 0x22, 0x33, 0x44)
            sink.onAudioRtp(mediaId, mediaFormat, rtp, 0)
            assertTrue("First PCM should be delivered quickly via prewarmed renderer", firstPcm.await(3, TimeUnit.SECONDS))

            // Starting telephony triggers onTelephonyAudioStarted now (and reuses prewarmed telephony renderer).
            val prewarmedTelephony = audioRenderer(sink, telephonyId)
            sink.onAudioStarted(telephonyId, telephonyFormat, 0)
            assertSame(prewarmedTelephony, audioRenderer(sink, telephonyId))
            assertEquals(1, telephonyStarts.get())
        } finally {
            sink.close()
        }
    }

    @Test
    fun audioPrewarmReplacesCleanlyOnFormatChangeAndReleasesOldResources() {
        val ready = CountDownLatch(1)
        val secondReady = CountDownLatch(1)
        val sink = AndroidMediaSink(
            context = context,
            audioFocusEnabled = true,
            onAudioDiagnostic = { msg ->
                if (msg.contains("codec=AAC_LC") && msg.startsWith("Audio: ready")) ready.countDown()
                if (msg.contains("codec=LPCM") && msg.startsWith("Audio: ready")) secondReady.countDown()
            },
        )
        val id = AudioStreamId(100, "media")
        val formatA = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 100, "media")
        val formatB = AudioFormat(AudioCodecKind.LPCM, 44_100, 2, 100, "media")
        try {
            sink.onAudioPrepared(id, formatA)
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            val firstRenderer = audioRenderer(sink, id)
            val firstThread = field<Thread>(firstRenderer, "thread")
            assertNull(shadowOf(audioManager).lastAudioFocusRequest)

            sink.onAudioStarted(id, formatB, 0)
            val secondRenderer = audioRenderer(sink, id)
            assertNotSame(firstRenderer, secondRenderer)
            firstThread.join(3_000)
            assertFalse("Replaced prewarmed renderer thread must exit", firstThread.isAlive)
            assertEquals("Replaced prewarmed AAC codec must be released", 1, TrackingCodec.releases.get())
            assertEquals("Replaced prewarmed AudioTrack must be released", 1, TrackingAudioTrack.releases.get())
            assertTrue(secondReady.await(3, TimeUnit.SECONDS))
        } finally {
            sink.close()
        }
    }

    @Test
    fun audioPrewarmReleasesAllCodecsAndTracksOnStopOrCloseWithZeroPacketsAndNeverTouchesFocus() {
        val readyCount = CountDownLatch(2)
        val sink = AndroidMediaSink(
            context = context,
            audioFocusEnabled = true,
            onAudioDiagnostic = { msg -> if (msg.startsWith("Audio: ready")) readyCount.countDown() },
        )
        val aacId = AudioStreamId(102, "media")
        val aacFormat = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 102, "media")
        val lpcmId = AudioStreamId(101, "default")
        val lpcmFormat = AudioFormat(AudioCodecKind.LPCM, 44_100, 2, 101, "default")
        try {
            sink.onAudioPrepared(aacId, aacFormat)
            sink.onAudioPrepared(lpcmId, lpcmFormat)
            assertTrue(readyCount.await(3, TimeUnit.SECONDS))
            val aacThread = field<Thread>(audioRenderer(sink, aacId), "thread")
            val lpcmThread = field<Thread>(audioRenderer(sink, lpcmId), "thread")

            // Stop AAC before any packet arrives.
            sink.onAudioStopped(aacId)
            aacThread.join(3_000)
            assertFalse(aacThread.isAlive)
            assertEquals(1, TrackingCodec.releases.get())
            assertEquals(1, TrackingAudioTrack.releases.get())
            assertNull(shadowOf(audioManager).lastAudioFocusRequest)
            assertNull(shadowOf(audioManager).lastAbandonedAudioFocusRequest)

            // Close sink before any packet arrives on remaining stream.
            sink.close()
            lpcmThread.join(3_000)
            assertFalse(lpcmThread.isAlive)
            assertEquals(2, TrackingAudioTrack.releases.get())
            assertNull(shadowOf(audioManager).lastAudioFocusRequest)
            assertNull(shadowOf(audioManager).lastAbandonedAudioFocusRequest)

            // Post-close onAudioPrepared must be a no-op.
            sink.onAudioPrepared(aacId, aacFormat)
            assertTrue(field<Map<*, *>>(sink, "audioRenderers").isEmpty())
        } finally {
            sink.close()
        }
    }

    @Test
    fun audioPrewarmTransientFailureRetriesOnceOnAudioStarted() {
        val failed = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val sink = AndroidMediaSink(
            context = context,
            onAudioDiagnostic = { msg ->
                if (msg.startsWith("Audio: renderer failed")) failed.countDown()
                if (msg.startsWith("Audio: ready")) ready.countDown()
            },
        )
        val id = AudioStreamId(102, "media")
        val format = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 102, "media")
        try {
            TrackingCodec.failNextCreate.set(true)
            sink.onAudioPrepared(id, format)
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            val failedRenderer = audioRenderer(sink, id)
            field<Thread>(failedRenderer, "thread").join(3_000)

            sink.onAudioStarted(id, format, 0)
            assertTrue("onAudioStarted should retry after transient prewarm failure", ready.await(3, TimeUnit.SECONDS))
            assertNotSame(failedRenderer, audioRenderer(sink, id))
        } finally {
            sink.close()
        }
    }

    @Test
    fun videoPrewarmReusesCodecOnMatchingConfigAndReleasesOnClose() {
        val prewarmed = CountDownLatch(1)
        val firstFrame = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        val surface = Surface(SurfaceTexture(0))
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(110) { msg ->
            reports += msg
            if (msg.startsWith("decoder prewarmed")) prewarmed.countDown()
            if (msg == "first frame rendered") firstFrame.countDown()
        }
        try {
            sink.setSurface(110, surface)
            sink.onVideoPrepared(110, VideoCodec.H264)
            assertTrue("Expected video prewarm diagnostic: $reports", prewarmed.await(3, TimeUnit.SECONDS))
            assertEquals("Prewarm should create one MediaCodec", 1, TrackingCodec.creates.get())
            assertEquals("Prewarm must leave MediaCodec unconfigured until OP_VIDEO_CONFIG", 0, TrackingCodec.configures.get())
            assertEquals(0, TrackingCodec.releases.get())

            sink.onVideoConfig(110, avcC)
            sink.onVideoFrame(110, idr)
            assertTrue("Expected first frame rendered: $reports", firstFrame.await(3, TimeUnit.SECONDS))
            assertEquals("OP_VIDEO_CONFIG must reuse the prewarmed MediaCodec", 1, TrackingCodec.creates.get())
            assertEquals(1, TrackingCodec.configures.get())
            assertEquals(0, TrackingCodec.releases.get())
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
            surface.release()
        }
        assertEquals(1, TrackingCodec.releases.get())
    }

    @Test
    fun videoPrewarmDiscardsMismatchedCodecCleanlyWhenHevcConfigArrives() {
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
        val prewarmed = CountDownLatch(1)
        val hevcConfigured = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        val surface = Surface(SurfaceTexture(0))
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(110) { msg ->
            reports += msg
            if (msg.startsWith("decoder prewarmed")) prewarmed.countDown()
            if (msg.startsWith("decoder=") && msg.contains("mime=${MediaFormat.MIMETYPE_VIDEO_HEVC}")) {
                hevcConfigured.countDown()
            }
        }
        try {
            sink.setSurface(110, surface)
            sink.onVideoPrepared(110, VideoCodec.H264)
            assertTrue(prewarmed.await(3, TimeUnit.SECONDS))
            assertEquals(1, TrackingCodec.creates.get())
            assertEquals(0, TrackingCodec.releases.get())

            // H.265 arrives instead of prewarmed H.264.
            sink.onVideoCodec(110, VideoCodec.H265)
            sink.onVideoConfig(110, hvcC)
            assertTrue("Expected HEVC configure: $reports", hevcConfigured.await(3, TimeUnit.SECONDS))
            assertEquals("Prewarmed H.264 codec must be released without leaking", 1, TrackingCodec.releases.get())
            assertEquals("Unconfigured prewarmed codec must not have stop() called", 0, TrackingCodec.stopsBeforeConfigure.get())
            assertEquals(2, TrackingCodec.creates.get())
            assertEquals(1, TrackingCodec.configures.get())
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
            surface.release()
        }
        assertEquals(2, TrackingCodec.releases.get())
    }

    @Test
    fun videoPrewarmWaitsForLateSurfaceAndReusesPrewarmedCodecOnceAttached() {
        val prewarmed = CountDownLatch(1)
        val firstFrame = CountDownLatch(1)
        val surface = Surface(SurfaceTexture(0))
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(110) { msg ->
            if (msg.startsWith("decoder prewarmed")) prewarmed.countDown()
            if (msg == "first frame rendered") firstFrame.countDown()
        }
        try {
            // SETUP before Surface is attached: must not create a decoder or MediaCodec yet.
            sink.onVideoPrepared(110, VideoCodec.H264)
            assertTrue(field<Map<*, *>>(sink, "videoDecoders").isEmpty())
            assertEquals(0, TrackingCodec.creates.get())

            // Late Surface arrives before OP_VIDEO_CONFIG: triggers prewarm automatically.
            sink.setSurface(110, surface)
            assertTrue(prewarmed.await(3, TimeUnit.SECONDS))
            assertEquals(1, TrackingCodec.creates.get())
            assertEquals(0, TrackingCodec.configures.get())

            sink.onVideoConfig(110, avcC)
            sink.onVideoFrame(110, idr)
            assertTrue(firstFrame.await(3, TimeUnit.SECONDS))
            assertEquals("Late-surface prewarmed codec must be reused", 1, TrackingCodec.creates.get())
            assertEquals(1, TrackingCodec.configures.get())
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
            surface.release()
        }
        assertEquals(1, TrackingCodec.releases.get())
    }

    @Test
    fun videoPrewarmReleasesCleanlyOnDetachSurfaceSwitchTeardownAndCloseBeforeConfig() {
        // 1. Surface detach & switch before OP_VIDEO_CONFIG: releases prewarmed codec and recreates on demand.
        val surfaceA = Surface(SurfaceTexture(0))
        val surfaceB = Surface(SurfaceTexture(0))
        val prewarmed1 = CountDownLatch(1)
        val firstFrame = CountDownLatch(1)
        val sink1 = AndroidMediaSink(surface = null)
        sink1.setVideoDiagnosticHandler(110) { msg ->
            if (msg.startsWith("decoder prewarmed")) prewarmed1.countDown()
            if (msg == "first frame rendered") firstFrame.countDown()
        }
        try {
            sink1.setSurface(110, surfaceA)
            sink1.onVideoPrepared(110, VideoCodec.H264)
            assertTrue(prewarmed1.await(3, TimeUnit.SECONDS))
            assertEquals(1, TrackingCodec.creates.get())

            // Detaching surfaceA before config releases the unconfigured prewarmed codec cleanly.
            val detach = sink1.beginSurfaceDetach(surfaceA, parkMain = true)
            assertTrue(detach.await())
            assertEquals(DetachOutcome.RELEASED, detach.requests.single().outcome)
            assertEquals(1, TrackingCodec.releases.get())
            assertEquals(0, TrackingCodec.stopsBeforeConfigure.get())

            // Reattaching surfaceB and receiving config degrades safely to on-demand decode.
            sink1.setSurface(110, surfaceB)
            sink1.onVideoConfig(110, avcC)
            sink1.onVideoFrame(110, idr)
            assertTrue(firstFrame.await(3, TimeUnit.SECONDS))
            assertEquals(2, TrackingCodec.creates.get())
            assertEquals(1, TrackingCodec.configures.get())
        } finally {
            sink1.close()
            assertTrue(sink1.awaitVideoReleased(5_000))
            surfaceA.release()
            surfaceB.release()
        }
        assertEquals(2, TrackingCodec.releases.get())

        // 1b. Direct surface switch (A -> B without explicit detach) before OP_VIDEO_CONFIG: releases prewarmed codec
        // and degrades safely to on-demand creation on B.
        TrackingCodec.reset()
        val surfaceSwitchA = Surface(SurfaceTexture(0))
        val surfaceSwitchB = Surface(SurfaceTexture(0))
        val prewarmedSwitch = CountDownLatch(1)
        val switchFirstFrame = CountDownLatch(1)
        val sinkSwitch = AndroidMediaSink(surface = null)
        sinkSwitch.setVideoDiagnosticHandler(110) { msg ->
            if (msg.startsWith("decoder prewarmed")) prewarmedSwitch.countDown()
            if (msg == "first frame rendered") switchFirstFrame.countDown()
        }
        try {
            sinkSwitch.setSurface(110, surfaceSwitchA)
            sinkSwitch.onVideoPrepared(110, VideoCodec.H264)
            assertTrue(prewarmedSwitch.await(3, TimeUnit.SECONDS))
            assertEquals(1, TrackingCodec.creates.get())

            sinkSwitch.setSurface(110, surfaceSwitchB)
            waitFor { TrackingCodec.releases.get() == 1 }
            assertEquals(0, TrackingCodec.stopsBeforeConfigure.get())

            sinkSwitch.onVideoConfig(110, avcC)
            sinkSwitch.onVideoFrame(110, idr)
            assertTrue(switchFirstFrame.await(3, TimeUnit.SECONDS))
            assertEquals(2, TrackingCodec.creates.get())
            assertEquals(1, TrackingCodec.configures.get())
        } finally {
            sinkSwitch.close()
            assertTrue(sinkSwitch.awaitVideoReleased(5_000))
            surfaceSwitchA.release()
            surfaceSwitchB.release()
        }
        assertEquals(2, TrackingCodec.releases.get())

        // 2. TEARDOWN (onScreenStreamActive(false)) and close() before OP_VIDEO_CONFIG: zero leaks.
        TrackingCodec.reset()
        val surfaceC = Surface(SurfaceTexture(0))
        val prewarmed2 = CountDownLatch(1)
        val prewarmed3 = CountDownLatch(1)
        val sink2 = AndroidMediaSink(surface = null)
        sink2.setVideoDiagnosticHandler(110) { msg ->
            if (msg.startsWith("decoder prewarmed")) {
                if (prewarmed2.count > 0) prewarmed2.countDown() else prewarmed3.countDown()
            }
        }
        try {
            sink2.setSurface(110, surfaceC)
            sink2.onVideoPrepared(110, VideoCodec.H264)
            assertTrue(prewarmed2.await(3, TimeUnit.SECONDS))
            assertEquals(1, TrackingCodec.creates.get())

            sink2.onScreenStreamActive(110, false)
            waitFor { TrackingCodec.releases.get() == 1 }
            assertEquals(0, TrackingCodec.stopsBeforeConfigure.get())

            // Subsequent session prewarm + sink.close() without config also releases cleanly.
            sink2.setVideoDiagnosticHandler(110) { msg ->
                if (msg.startsWith("decoder prewarmed")) prewarmed3.countDown()
            }
            sink2.onVideoPrepared(110, VideoCodec.H264)
            assertTrue(prewarmed3.await(3, TimeUnit.SECONDS))
            assertEquals(2, TrackingCodec.creates.get())
        } finally {
            sink2.close()
            assertTrue(sink2.awaitVideoReleased(5_000))
            surfaceC.release()
        }
        assertEquals(2, TrackingCodec.releases.get())
        assertEquals(0, TrackingCodec.stopsBeforeConfigure.get())
    }

    @Test
    fun api19FreescalePrewarmReusesHardwareDecoderAndPreservesDisreorderFallback() {
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName(freescaleName)
                .setCapabilities(
                    MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720))
                        .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface))
                        .setProfileLevels(emptyArray())
                        .build(),
                )
                .build(),
        )
        ShadowMediaCodec.addDecoder(
            freescaleName,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, passthrough),
        )
        val prewarmed = CountDownLatch(1)
        val firstFrame = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        val surface = Surface(SurfaceTexture(0))
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(110) { msg ->
            reports += msg
            if (msg.startsWith("decoder prewarmed")) prewarmed.countDown()
            if (msg == "first frame rendered") firstFrame.countDown()
        }
        val savedSdk = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
            sink.setSurface(110, surface)
            sink.onVideoPrepared(110, VideoCodec.H264)
            assertTrue("Expected API 19 Freescale prewarm: $reports", prewarmed.await(3, TimeUnit.SECONDS))
            assertTrue(reports.any { it.contains("decoder prewarmed name=$freescaleName") })
            assertEquals(1, TrackingCodec.creates.get())

            // Simulate Freescale rejecting disreorder="1" on the prewarmed codec -> must release and fallback cleanly.
            TrackingCodec.failConfigureWhenDisreorder.set(true)
            sink.onVideoConfig(110, avcC)
            sink.onVideoFrame(110, idr)
            assertTrue("Expected fallback render: $reports", firstFrame.await(3, TimeUnit.SECONDS))
            assertEquals(2, TrackingCodec.creates.get())
            assertEquals("Failed prewarmed codec must be released before fallback", 1, TrackingCodec.releases.get())
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", savedSdk)
            surface.release()
        }
        assertEquals(2, TrackingCodec.releases.get())
    }

    @Test
    fun videoPrewarmHandlesUnsupportedHevcTransientCreateFailureAndPostCloseSafely() {
        val surface = Surface(SurfaceTexture(0))
        val firstFrame = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(110) { msg ->
            reports += msg
            if (msg == "first frame rendered") firstFrame.countDown()
        }
        try {
            sink.setSurface(110, surface)

            // 1. Prewarm H.265 when firmware lists no HEVC decoder: must skip silently with zero codecs created.
            sink.onVideoPrepared(110, VideoCodec.H265)

            // 2. Transient create failure during H.264 prewarm must not break subsequent OP_VIDEO_CONFIG.
            TrackingCodec.failNextCreate.set(true)
            sink.onVideoPrepared(110, VideoCodec.H264)

            // Subsequent OP_VIDEO_CONFIG + IDR still creates & renders cleanly on demand.
            sink.onVideoConfig(110, avcC)
            sink.onVideoFrame(110, idr)
            assertTrue("Expected recovery after transient prewarm failure: $reports", firstFrame.await(3, TimeUnit.SECONDS))
            assertFalse("Prewarm failure must not report fatal decoder error: $reports", reports.any { it.startsWith("decoder failed") })
            assertEquals(1, TrackingCodec.creates.get())
            assertEquals(1, TrackingCodec.configures.get())
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
        }
        assertEquals(1, TrackingCodec.releases.get())

        // 3. Post-close onVideoPrepared must be a no-op with zero zombie decoders.
        sink.onVideoPrepared(110, VideoCodec.H264)
        assertTrue(field<Map<*, *>>(sink, "videoDecoders").isEmpty())
        assertEquals(1, TrackingCodec.creates.get())
        surface.release()
    }

    private fun audioRenderer(sink: AndroidMediaSink, id: AudioStreamId): Any =
        checkNotNull(field<Map<AudioStreamId, Any>>(sink, "audioRenderers")[id])

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String): T {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                return type.getDeclaredField(name).apply { isAccessible = true }.get(target) as T
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("no field $name on ${target.javaClass}")
    }

    private fun waitFor(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Implements(MediaCodec::class)
    class TrackingCodec : ShadowMediaCodec() {
        private var configured = false

        @Implementation
        override fun __constructor__(name: String, encoder: Boolean, reclaim: Boolean) {
            if (failNextCreate.compareAndSet(true, false)) {
                throw IllegalStateException("injected transient create failure")
            }
            creates.incrementAndGet()
            super.__constructor__(name, encoder, reclaim)
        }

        private fun handleConfigure(keys: Array<String>?, values: Array<Any>?) {
            configures.incrementAndGet()
            if (failConfigureWhenDisreorder.get() && keys != null && values != null) {
                val idx = keys.indexOf(FreescaleVpuTuning.DISREORDER_KEY)
                if (idx >= 0 && values[idx] == FreescaleVpuTuning.DISREORDER_ENABLE_VALUE) {
                    throw IllegalStateException("simulated disreorder refusal")
                }
            }
            configured = true
        }

        @Implementation
        override fun native_configure(
            keys: Array<String>?, values: Array<Any>?, surface: Surface?, crypto: MediaCrypto?, flags: Int,
        ) {
            handleConfigure(keys, values)
            super.native_configure(keys, values, surface, crypto, flags)
        }

        @Implementation
        override fun native_configure(
            keys: Array<String>?, values: Array<Any>?, surface: Surface?, crypto: MediaCrypto?,
            binder: IBinder?, flags: Int,
        ) {
            handleConfigure(keys, values)
            super.native_configure(keys, values, surface, crypto, binder, flags)
        }

        @Implementation
        override fun native_configure(
            keys: Array<String>?, values: Array<Any>?, surface: Surface?, crypto: MediaCrypto?,
            `object`: Any?, flags: Int,
        ) {
            handleConfigure(keys, values)
            super.native_configure(keys, values, surface, crypto, `object`, flags)
        }

        @Implementation
        fun native_stop() {
            if (!configured) stopsBeforeConfigure.incrementAndGet()
        }

        @Implementation
        fun native_release() {
            releases.incrementAndGet()
        }

        companion object {
            val creates = AtomicInteger()
            val configures = AtomicInteger()
            val releases = AtomicInteger()
            val stopsBeforeConfigure = AtomicInteger()
            val failNextCreate = AtomicBoolean(false)
            val failConfigureWhenDisreorder = AtomicBoolean(false)

            fun reset() {
                creates.set(0)
                configures.set(0)
                releases.set(0)
                stopsBeforeConfigure.set(0)
                failNextCreate.set(false)
                failConfigureWhenDisreorder.set(false)
            }
        }
    }

    @Implements(AudioTrack::class)
    class TrackingAudioTrack {
        private var released = false

        init {
            creates.incrementAndGet()
        }

        @Implementation fun getState(): Int = AudioTrack.STATE_INITIALIZED
        @Implementation fun getSampleRate(): Int = 48_000
        @Implementation fun getBufferSizeInFrames(): Int = 16_384
        @Implementation fun getPlaybackHeadPosition(): Int = 0
        @Implementation fun setStereoVolume(leftGain: Float, rightGain: Float): Int = AudioTrack.SUCCESS
        @Implementation fun play() { plays.incrementAndGet() }
        @Implementation fun pause() = Unit
        @Implementation fun flush() = Unit
        @Implementation fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int = sizeInBytes
        @Implementation fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, writeMode: Int): Int = sizeInBytes
        @Implementation fun release() {
            if (!released) {
                released = true
                releases.incrementAndGet()
            }
        }

        companion object {
            val creates = AtomicInteger()
            val plays = AtomicInteger()
            val releases = AtomicInteger()

            @JvmStatic
            @Implementation
            fun getMinBufferSize(sampleRateInHz: Int, channelConfig: Int, audioFormat: Int): Int = 4096

            fun reset() {
                creates.set(0)
                plays.set(0)
                releases.set(0)
            }
        }
    }
}
