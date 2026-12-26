package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.util.ReflectionHelpers

/**
 * The first picture on the legacy decoder path. API 23 is the lowest API this test runner imitates and
 * the codec's `setOutputSurface` boundary; the head unit's API 19 build reaches the same code through the
 * `MediaCodecCompat`/`Build.VERSION` seams, which `Api19RuntimeApiGuardTest` keeps valid.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], manifest = Config.NONE)
class VideoFirstFrameLegacyApiTest {
    private val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E)
    private val pps = byteArrayOf(0x68, 0xCE.toByte())
    private val avcC = byteArrayOf(
        1, 0x42, 0xC0.toByte(), 0x1E, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte(),
    ) + sps + byteArrayOf(1, 0, pps.size.toByte()) + pps
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)

    @Before fun setUp() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_AVC,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, TestCodec))
        TestCodec.refuse = false
        TestCodec.configureAttempts.set(0)
    }

    @After fun tearDown() = ShadowMediaCodec.clearCodecs()

    @Test fun h264ConfigAndKeyFrameShowTheFirstFrame() {
        val reports = CopyOnWriteArrayList<String>()
        val rendered = CountDownLatch(1)
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(MAIN) { message ->
            synchronized(reports) { reports += message }
            if (message == "first frame rendered") rendered.countDown()
        }
        val surface = Surface(SurfaceTexture(0))
        try {
            sink.setSurface(MAIN, surface)
            sink.onVideoConfig(MAIN, avcC)
            sink.onVideoFrame(MAIN, idr)

            assertTrue("a configured H.264 keyframe must be shown: $reports", rendered.await(5, TimeUnit.SECONDS))
            assertTrue(reports.toString(), reports.any { it.startsWith("decoder=") && it.contains("mime=video/avc") })
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            surface.release()
        }
    }

    @Test fun theLiveCounterCountsExactlyTheReceivedAndShownFrames() {
        val sink = AndroidMediaSink(surface = null)
        val surface = Surface(SurfaceTexture(0))
        val frames = 10
        try {
            sink.setSurface(MAIN, surface)
            sink.onVideoConfig(MAIN, avcC)
            repeat(frames) { sink.onVideoFrame(MAIN, idr) }
            val counters = awaitCounters(sink) { it.rendered == frames.toLong() }

            assertEquals(frames.toLong(), counters.received)
            assertEquals(frames.toLong(), counters.rendered)
            assertEquals("every shown frame is timed once", frames.toLong(), counters.decodeSamples)
            assertTrue("decode time must be measured: $counters", counters.decodeNanos > 0)
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            surface.release()
        }
    }

    @Test fun everyAttachAddsAFurtherWatchdogTimeoutAndKeyframeRequest() {
        val reports = CopyOnWriteArrayList<String>()
        val rendered = CountDownLatch(1)
        val timeouts = AtomicInteger()
        val requests = AtomicInteger()
        val sink = AndroidMediaSink(surface = null)
        sink.firstFrameTimeoutNanos = 300_000_000L
        sink.setVideoRecoveryHandler(MAIN) { requests.incrementAndGet() }
        sink.setVideoDiagnosticHandler(MAIN) { message ->
            synchronized(reports) { reports += message }
            if (message.startsWith("first frame timeout")) timeouts.incrementAndGet()
            if (message == "first frame rendered") rendered.countDown()
        }
        val first = Surface(SurfaceTexture(0))
        val replacement = Surface(SurfaceTexture(0))
        try {
            sink.setSurface(MAIN, first)
            sink.onVideoConfig(MAIN, avcC)
            assertTrue("the first attach never timed out: $reports", awaitCount(timeouts, 1, 2_000))
            val requestsAfterFirst = requests.get()
            assertTrue("the first timeout asked for no keyframe: $reports", requestsAfterFirst >= 1)

            // A destroyed and recreated SurfaceView streams nothing on its own: the new surface needs its
            // own timeout and its own keyframe request instead of staying black.
            sink.setSurface(MAIN, replacement)

            assertTrue("the replacement surface added no timeout: $reports", awaitCount(timeouts, 2, 3_000))
            assertTrue("the replacement surface asked for no keyframe: $reports",
                awaitCount(requests, requestsAfterFirst + 1, 3_000))

            // The keyframe the iPhone answers that request with is shown without another attach.
            sink.onVideoFrame(MAIN, idr)
            assertTrue("the requested keyframe was not shown: $reports", rendered.await(5, TimeUnit.SECONDS))
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            first.release()
            replacement.release()
        }
    }

    @Test fun aKeyframeQueuedBehindASurfaceChangeReachesTheRebuiltDecoder() {
        // API 19 has no setOutputSurface: a replacement surface rebuilds the codec. The keyframe the
        // iPhone sends for the new surface can already be queued behind the surface job; rebuilding
        // must not drop it, or the new surface stays black until the next keyframe.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val renderedAgain = CountDownLatch(1)
        val renders = AtomicInteger()
        val reports = CopyOnWriteArrayList<String>()
        val sink = AndroidMediaSink(surface = null)
        sink.setVideoDiagnosticHandler(MAIN) { message ->
            synchronized(reports) { reports += message }
            if (message == "first frame rendered") {
                when (renders.incrementAndGet()) {
                    1 -> {
                        entered.countDown()
                        // Hold the worker inside the old surface's first frame: the surface change and
                        // the keyframe behind it reach the queue deterministically, in that order.
                        release.await(5, TimeUnit.SECONDS)
                    }
                    2 -> renderedAgain.countDown()
                }
            }
        }
        val first = Surface(SurfaceTexture(0))
        val replacement = Surface(SurfaceTexture(0))
        val sdkInt = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
            sink.setSurface(MAIN, first)
            sink.onVideoConfig(MAIN, avcC)
            sink.onVideoFrame(MAIN, idr)
            assertTrue("the first surface never rendered: $reports", entered.await(5, TimeUnit.SECONDS))

            // The worker is blocked in its first-frame report, so both jobs queue up in this order.
            sink.setSurface(MAIN, replacement)
            sink.onVideoFrame(MAIN, idr)
            release.countDown()

            assertTrue("the keyframe queued behind the surface change was lost: $reports",
                renderedAgain.await(5, TimeUnit.SECONDS))
            assertEquals("the codec must be rebuilt for the new surface, not swapped: $reports",
                2, TestCodec.configureAttempts.get())
        } finally {
            release.countDown()
            sink.close()
            sink.awaitVideoReleased(5_000)
            // The worker reads SDK_INT; restore the host value only once it has exited.
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdkInt)
            first.release()
            replacement.release()
        }
    }

    @Test fun aRefusedConfigurationWaitsForItsBackoffInsteadOfRetryingEveryKeyframe() {
        val reports = CopyOnWriteArrayList<String>()
        val rendered = CountDownLatch(1)
        val sink = AndroidMediaSink(surface = null)
        sink.refusedRetryAfterNanos = 1_000_000_000L
        sink.setVideoDiagnosticHandler(MAIN) { message ->
            synchronized(reports) { reports += message }
            if (message == "first frame rendered") rendered.countDown()
        }
        val surface = Surface(SurfaceTexture(0))
        try {
            TestCodec.refuse = true
            sink.setSurface(MAIN, surface)
            sink.onVideoConfig(MAIN, avcC)
            repeat(10) { sink.onVideoFrame(MAIN, idr).also { Thread.sleep(30) } }
            val offered = TestCodec.configureAttempts.get()
            val refused = reports.count { it.startsWith("decoder configuration failed") }
            assertEquals("exactly one round of decoder attempts may be made: $reports", 2, offered)
            assertEquals("the refusal is reported once per round: $reports", 1, refused)
            assertTrue("the refusal must say when it retries: $reports",
                reports.any { it.startsWith("decoder configuration failed") && it.contains("retrying in 1000ms") })

            // Still inside the backoff: keyframes are dropped without creating codecs.
            repeat(5) { sink.onVideoFrame(MAIN, idr).also { Thread.sleep(30) } }
            assertEquals("the backoff was ignored: $reports", offered, TestCodec.configureAttempts.get())
            assertEquals("the backoff repeated its diagnostics: $reports",
                refused, reports.count { it.startsWith("decoder configuration failed") })

            // After the backoff the same configuration gets one more bounded round, and the picture
            // arrives without any surface change once a decoder accepts it.
            Thread.sleep(1_000)
            TestCodec.refuse = false
            sink.onVideoFrame(MAIN, idr)

            assertTrue("the backoff retry never showed a picture: $reports", rendered.await(5, TimeUnit.SECONDS))
            assertTrue("the retry must create decoders again: ${TestCodec.configureAttempts.get()}",
                TestCodec.configureAttempts.get() > offered)
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            surface.release()
        }
    }

    @Test fun aTransientConfigurationFailureRecoversWithoutANewSurface() {
        val reports = CopyOnWriteArrayList<String>()
        val rendered = CountDownLatch(1)
        val sink = AndroidMediaSink(surface = null)
        sink.refusedRetryAfterNanos = 200_000_000L
        sink.setVideoDiagnosticHandler(MAIN) { message ->
            synchronized(reports) { reports += message }
            if (message == "first frame rendered") rendered.countDown()
        }
        val surface = Surface(SurfaceTexture(0))
        try {
            TestCodec.refuse = true
            sink.setSurface(MAIN, surface)
            sink.onVideoConfig(MAIN, avcC)
            sink.onVideoFrame(MAIN, idr)
            assertTrue("the first failure was never reported: $reports",
                awaitReport(reports, "decoder configuration failed", 2_000))

            // The codec service is usable again while the same surface stays attached.
            TestCodec.refuse = false
            val retryFrom = System.nanoTime()
            val deadline = retryFrom + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && rendered.count != 0L) {
                sink.onVideoFrame(MAIN, idr)
                Thread.sleep(50)
            }

            assertTrue("a transient failure left the surface black: $reports", rendered.await(1, TimeUnit.SECONDS))
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
            surface.release()
        }
    }

    private fun awaitCount(counter: AtomicInteger, target: Int, timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (counter.get() >= target) return true
            Thread.sleep(10)
        }
        return false
    }

    /** Waits for a diagnostic line the driver would see, since reports arrive on the decoder worker. */
    private fun awaitReport(reports: List<String>, prefix: String, timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (synchronized(reports) { reports.any { it.startsWith(prefix) } }) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun awaitCounters(
        sink: AndroidMediaSink,
        predicate: (LiveVideoCounters) -> Boolean,
    ): LiveVideoCounters {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            sink.liveVideoCounters()?.let { if (predicate(it)) return it }
            Thread.sleep(10)
        }
        return checkNotNull(sink.liveVideoCounters()) { "the main decoder never reported counters" }
    }

    private object TestCodec : ShadowMediaCodec.CodecConfig.Codec {
        var refuse = false
        val configureAttempts = AtomicInteger()

        override fun process(input: ByteBuffer, output: ByteBuffer) = Unit

        override fun onConfigured(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
            configureAttempts.incrementAndGet()
            if (refuse) throw IllegalStateException("injected configure refusal")
        }
    }

    private companion object {
        const val MAIN = 110
    }
}
