package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.media.MediaCodecInfo
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], manifest = Config.NONE)
class FreescaleVpuTuningTest {
    private val freescaleName = "OMX.Freescale.std.video_decoder.avc.v3.hw-based"
    private val avcC = byteArrayOf(1, 0x42, 0, 0x1e, 0xff.toByte(), 0xe1.toByte(), 0, 4, 0x67, 0x42, 0, 0x1e, 1, 0, 2, 0x68, 0xce.toByte())
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())

    @Before
    fun setUp() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
        RecordedCodec.reset()
    }

    @After
    fun tearDown() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
    }

    @Test
    fun appliesStringDisreorderAnd3MiBInputLimitOnlyOnApi19FreescaleAvc() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        assertTrue(FreescaleVpuTuning.applyLowLatencyFormat(format, freescaleName, MediaFormat.MIMETYPE_VIDEO_AVC, sdkInt = 19))
        assertEquals("1", format.getString(FreescaleVpuTuning.DISREORDER_KEY))
        assertEquals(3 * 1024 * 1024, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
        assertFalse(format.containsKey("operating-rate"))
        assertFalse(format.containsKey("priority"))
        assertFalse(format.containsKey("low-latency"))

        for (sdk in listOf(21, 29, 34)) {
            val untouched = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
            assertFalse(FreescaleVpuTuning.applyLowLatencyFormat(untouched, freescaleName, MediaFormat.MIMETYPE_VIDEO_AVC, sdkInt = sdk))
            assertFalse(untouched.containsKey(FreescaleVpuTuning.DISREORDER_KEY))
            assertFalse(untouched.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
        }
        for (codec in listOf("OMX.google.h264.decoder", "c2.qti.avc.decoder", "c2.mtk.avc.decoder")) {
            val untouched = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
            assertFalse(FreescaleVpuTuning.applyLowLatencyFormat(untouched, codec, MediaFormat.MIMETYPE_VIDEO_AVC, sdkInt = 19))
            assertFalse(untouched.containsKey(FreescaleVpuTuning.DISREORDER_KEY))
        }
        val hevc = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1280, 720)
        assertFalse(FreescaleVpuTuning.applyLowLatencyFormat(hevc, freescaleName, MediaFormat.MIMETYPE_VIDEO_HEVC, sdkInt = 19))
        assertFalse(hevc.containsKey(FreescaleVpuTuning.DISREORDER_KEY))
    }

    @Test
    fun attemptsTryFreescaleDisreorderBeforePlainFallback() {
        val preferred = listOf(freescaleName, "OMX.google.h264.decoder")
        val enabled = videoDecoderAttempts(0, softwareDecoder = null, preferredDecoders = preferred, freescaleLowLatencyEnabled = true)
        assertEquals(freescaleName, enabled[0].codecName)
        assertTrue(enabled[0].freescaleLowLatency)
        assertEquals(freescaleName, enabled[1].codecName)
        assertFalse(enabled[1].freescaleLowLatency)
        assertEquals("OMX.google.h264.decoder", enabled[2].codecName)
        assertFalse(enabled[2].freescaleLowLatency)

        val disabled = videoDecoderAttempts(0, softwareDecoder = null, preferredDecoders = preferred, freescaleLowLatencyEnabled = false)
        assertFalse(disabled.any { it.freescaleLowLatency })
    }

    @Test
    fun sinkFallsBackCleanlyWhenFreescaleRefusesDisreorderAndRendersFirstFrame() {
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
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, RecordedCodec),
        )
        val firstFrame = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(110) { msg ->
            reports += msg
            if (msg == "first frame rendered") firstFrame.countDown()
        }
        val surface = Surface(SurfaceTexture(0))
        val sdkInt = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
            sink.setSurface(110, surface)
            sink.onVideoConfig(110, avcC)
            sink.onVideoFrame(110, idr)
            assertTrue("expected fallback render: $reports", firstFrame.await(5, TimeUnit.SECONDS))
            assertEquals(2, RecordedCodec.attempts.get())
            assertEquals("1", RecordedCodec.seenDisreorderValues[0])
            assertEquals(3 * 1024 * 1024, RecordedCodec.seenMaxInputSizes[0])
            assertEquals(null, RecordedCodec.seenDisreorderValues[1])
            assertTrue(
                "expected refusal diagnostic in $reports",
                reports.any { it == "Freescale VPU disreorder dropped: refused at configure" },
            )
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdkInt)
            surface.release()
        }
    }

    private object RecordedCodec : ShadowMediaCodec.CodecConfig.Codec {
        val attempts = AtomicInteger()
        val seenDisreorderValues = CopyOnWriteArrayList<String?>()
        val seenMaxInputSizes = CopyOnWriteArrayList<Int?>()

        fun reset() {
            attempts.set(0)
            seenDisreorderValues.clear()
            seenMaxInputSizes.clear()
        }

        override fun process(input: ByteBuffer, output: ByteBuffer) = Unit

        override fun onConfigured(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
            attempts.incrementAndGet()
            val disreorder = format?.takeIf { it.containsKey(FreescaleVpuTuning.DISREORDER_KEY) }
                ?.getString(FreescaleVpuTuning.DISREORDER_KEY)
            val maxInput = format?.takeIf { it.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) }
                ?.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            seenDisreorderValues += disreorder
            seenMaxInputSizes += maxInput
            if (disreorder == "1") throw IllegalStateException("simulated disreorder refusal")
        }
    }
}
