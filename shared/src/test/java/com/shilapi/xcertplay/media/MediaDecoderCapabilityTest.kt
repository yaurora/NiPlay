package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.view.Surface
import com.shilapi.xcertplay.airplay.VideoCodec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MediaDecoderCapabilityTest {
    @Test fun freescaleHardwareIsTriedBeforeTheGoogleSoftwareDecoder() {
        assertEquals(
            listOf(
                "OMX.Freescale.std.video_decoder.avc.v3.hw-based",
                "OMX.google.h264.decoder",
            ),
            preferredLegacyVideoDecoders(listOf(
                "OMX.google.h264.decoder",
                "OMX.Freescale.std.video_decoder.avc.v3.hw-based",
                "vendor.other.avc.decoder",
            )),
        )
        assertTrue(preferredLegacyVideoDecoders(listOf("OMX.google.h264.decoder")).isEmpty())
        assertEquals(
            listOf(
                DecoderAttempt("OMX.Freescale.std.video_decoder.avc.v3.hw-based", tuned = false, freescaleLowLatency = true),
                DecoderAttempt("OMX.Freescale.std.video_decoder.avc.v3.hw-based", tuned = false),
                DecoderAttempt("OMX.google.h264.decoder", tuned = false),
                DecoderAttempt(null, tuned = true),
                DecoderAttempt(null, tuned = false),
            ),
            videoDecoderAttempts(0, softwareDecoder = null,
                preferredDecoders = preferredLegacyVideoDecoders(listOf(
                    "OMX.google.h264.decoder",
                    "OMX.Freescale.std.video_decoder.avc.v3.hw-based",
                ))),
        )
    }

    @Test fun hevcWithoutAFirmwareDecoderFailsExplicitly() {
        val sink = AndroidMediaSink(surface = null)
        val surface = Surface(SurfaceTexture(0))
        val failed = CountDownLatch(1)
        val reports = mutableListOf<String>()
        try {
            sink.setVideoDiagnosticHandler(110) { message ->
                synchronized(reports) { reports += message }
                if (message.contains("no HEVC decoder")) failed.countDown()
            }
            sink.setSurface(110, surface)
            sink.onVideoCodec(110, VideoCodec.H265)
            sink.onVideoConfig(110, byteArrayOf())

            assertTrue("missing firmware decoder must be reported", failed.await(1, TimeUnit.SECONDS))
            assertTrue(synchronized(reports) { reports.toString() }.contains("mime=video/hevc"))
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            surface.release()
        }
    }
}
