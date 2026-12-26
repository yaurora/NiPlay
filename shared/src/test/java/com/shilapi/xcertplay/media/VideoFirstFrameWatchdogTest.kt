package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [VideoFirstFrameWatchdogTest.SilentOutputCodec::class])
class VideoFirstFrameWatchdogTest {
    @Before fun setUp() {
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_AVC,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, object : ShadowMediaCodec.CodecConfig.Codec {
                override fun process(input: java.nio.ByteBuffer, output: java.nio.ByteBuffer) = Unit
            }))
    }

    @After fun tearDown() = ShadowMediaCodec.clearCodecs()

    @Test fun everySurfaceAttachRearmsTheFirstFrameTimeout() {
        val sink = AndroidMediaSink(surface = null).apply { firstFrameTimeoutNanos = 50_000_000L }
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val timeouts = AtomicInteger()
        val reports = CopyOnWriteArrayList<String>()
        val a = Surface(SurfaceTexture(0))
        val b = Surface(SurfaceTexture(0))
        try {
            sink.setVideoDiagnosticHandler(110) { message ->
                reports += message
                if (message.startsWith("first frame timeout")) {
                    when (timeouts.incrementAndGet()) {
                        1 -> first.countDown()
                        2 -> second.countDown()
                    }
                }
            }
            sink.setSurface(110, a)
            sink.onVideoConfig(110, avcC)
            assertTrue("initial attach did not time out: $reports", first.await(1, TimeUnit.SECONDS))

            sink.setSurface(110, b)

            assertTrue("replacement surface did not rearm the watchdog: $reports",
                second.await(1, TimeUnit.SECONDS))
            assertEquals(2, timeouts.get())
            assertTrue(reports.all { !it.startsWith("first frame timeout") || it.contains("requesting keyframe") })
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            a.release()
            b.release()
        }
    }

    @Implements(MediaCodec::class)
    class SilentOutputCodec : ShadowMediaCodec() {
        @Implementation override fun native_dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeout: Long): Int =
            MediaCodec.INFO_TRY_AGAIN_LATER
    }

    private companion object {
        val avcC = byteArrayOf(
            1, 0x42, 0xC0.toByte(), 0x1E, 0xFF.toByte(), 0xE1.toByte(), 0, 2, 0x67, 0x42,
            1, 0, 1, 0x68,
        )
    }
}
