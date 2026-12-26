package com.shilapi.xcertplay.media

import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class Ticket06MediaHardeningTest {

    @Test
    fun audioBufferProgressIgnoresBackwardStepAndResetWhileTrackingRealWrap() {
        val progress = AudioBufferProgress(frameBytes = 4)
        progress.written(400)
        // Normal advance to frame 50 -> 50 * 4 = 200 bytes left.
        assertEquals(200L, progress.queuedBytes(50))
        // Small backward step (50 -> 45): re-anchor without adding ~4.29B phantom frames.
        assertEquals(200L, progress.queuedBytes(45))
        // Reset to 0: still re-anchors cleanly without wiping queued bytes.
        assertEquals(200L, progress.queuedBytes(0))

        // True 32-bit unsigned wrap: 0xffff_fff0 -> 0x0000_0010 = delta 32 frames.
        val wrap = AudioBufferProgress(frameBytes = 4)
        wrap.written(400)
        wrap.queuedBytes(0x7fff_fff0)
        wrap.queuedBytes(0xffff_fff0.toInt())
        val lastHead = AudioBufferProgress::class.java.getDeclaredField("lastHead").apply { isAccessible = true }
        val played = AudioBufferProgress::class.java.getDeclaredField("playedFrames").apply { isAccessible = true }
        lastHead.setLong(wrap, 0xffff_fff0L)
        played.setLong(wrap, 0L)
        // 400 - 32 * 4 = 272 bytes remaining.
        assertEquals(272L, wrap.queuedBytes(0x10))
    }

    @Test
    fun mediaClockTrimNeverCalibratesZeroTargetFrames() {
        val trim = MediaClockTrim(sampleRate = 48_000, targetFrames = 4_800, measuresTarget = true)
        val add = MediaClockTrim::class.java.getDeclaredMethod(
            "addToMeasurement",
            MediaClockTrim::class.java.declaredClasses.first { it.simpleName == "Measuring" },
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Double::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val measuringField = MediaClockTrim::class.java.getDeclaredField("measuring").apply { isAccessible = true }
        val targetField = MediaClockTrim::class.java.getDeclaredField("targetFrames").apply { isAccessible = true }
        val measureCtor = MediaClockTrim::class.java.declaredClasses.first { it.simpleName == "Measuring" }
            .getDeclaredConstructor(Long::class.javaObjectType, Double::class.javaObjectType)
            .apply { isAccessible = true }

        val m = measureCtor.newInstance(0L, 0.0)
        measuringField.set(trim, m)
        add.invoke(trim, m, 10_000_000_000L, 10_000_000_000L, 0.0)
        assertTrue("targetFrames must stay positive, was ${targetField.getLong(trim)}", targetField.getLong(trim) >= 1L)
        assertEquals(null, trim.rateDue(11_000_000_000L))
    }

    @Test
    fun microphoneUplinkClosedBeforeStartNeverStarts() {
        val config = MicrophoneConfig(
            audioType = "speech",
            sampleRate = 16_000,
            channels = 1,
            payloadType = 96,
            frameMillis = 20,
            host = InetAddress.getByName("127.0.0.1"),
            port = 50000,
            key = ByteArray(32),
            codec = AudioCodecKind.LPCM,
        )
        val uplink = MicrophoneUplink(config)
        uplink.close()
        assertFalse(uplink.start())
    }

    @Test
    fun androidMediaSinkDetachesMirrorDecoderAndTracksClosingSet() {
        val sink = AndroidMediaSink(null)
        val mirrorSurface = mock(Surface::class.java)
        try {
            sink.setMirrorSurface(111, "test-mirror", mirrorSurface)
            val mirrorSurfacesField = AndroidMediaSink::class.java.getDeclaredField("mirrorSurfaces").apply { isAccessible = true }
            val mirrorDecodersField = AndroidMediaSink::class.java.getDeclaredField("mirrorDecoders").apply { isAccessible = true }
            val cacheField = AndroidMediaSink::class.java.getDeclaredField("activeMirrorDecodersByType").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            assertEquals(1, (mirrorSurfacesField.get(sink) as Map<*, *>).size)
            @Suppress("UNCHECKED_CAST")
            assertEquals(1, (mirrorDecodersField.get(sink) as Map<*, *>).size)
            @Suppress("UNCHECKED_CAST")
            assertEquals(1, ((cacheField.get(sink) as Map<Int, List<*>>)[111] ?: emptyList<Any>()).size)

            val detach = sink.beginSurfaceDetach(mirrorSurface, parkMain = false)
            assertTrue(detach.await())
            @Suppress("UNCHECKED_CAST")
            assertTrue((mirrorSurfacesField.get(sink) as Map<*, *>).isEmpty())
            @Suppress("UNCHECKED_CAST")
            assertTrue((mirrorDecodersField.get(sink) as Map<*, *>).isEmpty())
            @Suppress("UNCHECKED_CAST")
            assertTrue((cacheField.get(sink) as Map<*, *>).isEmpty())
        } finally {
            sink.close()
            sink.awaitVideoReleased(1_000)
        }
    }

    @Test
    fun opusEncoderReturnsEmptyAfterClose() {
        val encoder = OpusEncoder(bitrate = 24_000)
        encoder.close()
        assertFalse(encoder.available)
        assertTrue(encoder.encode(ByteArray(1_920)).isEmpty())
    }
}
