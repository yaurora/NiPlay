package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    manifest = Config.NONE,
    shadows = [MediaWave3PolishTest.TrackingAudioTrack::class],
)
class MediaWave3PolishTest {
    @Before fun setUp() {
        TrackingAudioTrack.reset()
        ShadowMediaCodec.clearCodecs()
        val passthrough = ShadowMediaCodec.CodecConfig(
            4096,
            4096,
            object : ShadowMediaCodec.CodecConfig.Codec {
                override fun process(input: java.nio.ByteBuffer, output: java.nio.ByteBuffer) = Unit
            },
        )
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_AUDIO_AAC, passthrough)
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_AVC, passthrough)
    }

    @After fun tearDown() {
        TrackingAudioTrack.reset()
        ShadowMediaCodec.clearCodecs()
    }

    @Test fun audioRendererClosePausesAndFlushesTrackBeforeInterruptingWorker() {
        val renderer = newAudioRenderer(AudioCodecKind.LPCM)
        val type = renderer.javaClass
        val worker = ReflectionHelpers.getField<Thread>(renderer, "thread")
        TrackingAudioTrack.watchedWorker = worker
        TrackingAudioTrack.blockWrite = true

        type.getDeclaredMethod("start").apply { isAccessible = true }.invoke(renderer)
        type.getDeclaredMethod("submit", ByteArray::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(renderer, ByteArray(12 + 4096), 0)

        assertTrue("worker did not reach blocking AudioTrack.write", TrackingAudioTrack.writeEntered.await(5, TimeUnit.SECONDS))

        type.getDeclaredMethod("close").apply { isAccessible = true }.invoke(renderer)
        worker.join(5_000)
        assertFalse("worker thread failed to exit after close", worker.isAlive)

        assertEquals(
            listOf("pause:interrupted=false", "flush:interrupted=false"),
            TrackingAudioTrack.closeEvents.toList(),
        )
    }

    @Test fun videoDecoderPollTimeoutSwitchesBetweenIdleAndActive() {
        val surface = Surface(SurfaceTexture(0))
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val inlineDecoder = newVideoDecoder(surface, dedicatedOutputThread = false)
            val pollTimeout = inlineDecoder.javaClass.getDeclaredMethod("pollTimeoutMillis").apply { isAccessible = true }
            assertEquals(50L, pollTimeout.invoke(inlineDecoder))

            ReflectionHelpers.setField(inlineDecoder, "decoder", codec)
            assertEquals(5L, pollTimeout.invoke(inlineDecoder))

            val threadedDecoder = newVideoDecoder(surface, dedicatedOutputThread = true)
            ReflectionHelpers.setField(threadedDecoder, "decoder", codec)
            assertEquals(50L, pollTimeout.invoke(threadedDecoder))
        } finally {
            codec.release()
            surface.release()
        }
    }

    @Test fun audioRendererPollTimeoutSwitchesBetweenIdleAndActive() {
        val renderer = newAudioRenderer(AudioCodecKind.LPCM)
        val type = renderer.javaClass
        val pollTimeout = type.getDeclaredMethod("pollTimeoutMillis").apply { isAccessible = true }

        // Idle when codec is null, nothing prebuffered, playback hasn't started, and queue is empty.
        assertEquals(50L, pollTimeout.invoke(renderer))

        ReflectionHelpers.setField(renderer, "prebufferBytes", 1024)
        assertEquals(10L, pollTimeout.invoke(renderer))
        ReflectionHelpers.setField(renderer, "prebufferBytes", 0)

        ReflectionHelpers.setField(renderer, "playbackStarted", true)
        assertEquals(10L, pollTimeout.invoke(renderer))
        ReflectionHelpers.setField(renderer, "playbackStarted", false)

        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            ReflectionHelpers.setField(renderer, "codec", codec)
            assertEquals(10L, pollTimeout.invoke(renderer))
            ReflectionHelpers.setField(renderer, "codec", null)
        } finally {
            codec.release()
        }

        val queue = ReflectionHelpers.getField<java.util.Queue<Any>>(renderer, "queue")
        val packetType = Class.forName("com.shilapi.xcertplay.media.AudioRenderer\$AudioPacket")
        val packet = packetType.getDeclaredConstructor(
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }.newInstance(ByteArray(16), 0, 0L)
        queue.offer(packet)
        assertEquals(10L, pollTimeout.invoke(renderer))
        queue.clear()
        assertEquals(50L, pollTimeout.invoke(renderer))
    }

    private fun newAudioRenderer(codecKind: AudioCodecKind): Any {
        val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
        val constructor = type.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val arguments = mutableListOf<Any?>(
            AudioFormat(codecKind, 48_000, 2, 96, "media"),
            false,
            false,
            0,
            0,
            AudioFocusCoordinator(null, false, false),
            0,
            500,
        )
        constructor.parameterTypes.drop(arguments.size).forEach { parameter ->
            arguments.add(
                when (parameter) {
                    Long::class.javaPrimitiveType -> 0L
                    Boolean::class.javaPrimitiveType -> false
                    EchoReference::class.java -> null
                    else -> {
                        val report: (String) -> Unit = {}
                        report
                    }
                },
            )
        }
        return constructor.newInstance(*arguments.toTypedArray())
    }

    private fun newVideoDecoder(surface: Surface, dedicatedOutputThread: Boolean): Any {
        val type = Class.forName("com.shilapi.xcertplay.media.VideoDecoder")
        val constructor = type.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val requestKeyFrame: () -> Unit = {}
        val report: (String) -> Unit = {}
        val onExit: (Any) -> Unit = {}
        return constructor.newInstance(
            110,
            surface,
            1280,
            720,
            false,
            requestKeyFrame,
            report,
            null,
            0L,
            onExit,
            0,
            false,
            dedicatedOutputThread,
            false,
            false,
            5_000_000_000L,
            10_000_000_000L,
        )
    }

    @Implements(AudioTrack::class)
    class TrackingAudioTrack {
        @Implementation fun getState(): Int = AudioTrack.STATE_INITIALIZED
        @Implementation fun getSampleRate(): Int = 48_000
        @Implementation fun getBufferSizeInFrames(): Int = 4096
        @Implementation fun getPlaybackHeadPosition(): Int = 0
        @Implementation fun play() = Unit
        @Implementation fun release() = Unit

        @Implementation fun pause() {
            val worker = watchedWorker
            if (worker != null && Thread.currentThread() !== worker) {
                closeEvents += "pause:interrupted=${worker.isInterrupted}"
            }
        }

        @Implementation fun flush() {
            val worker = watchedWorker
            if (worker != null && Thread.currentThread() !== worker) {
                closeEvents += "flush:interrupted=${worker.isInterrupted}"
            }
            unblockWrite.countDown()
        }

        @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
            if (blockWrite) {
                writeEntered.countDown()
                unblockWrite.await(5, TimeUnit.SECONDS)
                return AudioTrack.ERROR_DEAD_OBJECT
            }
            return size
        }

        companion object {
            @Volatile var watchedWorker: Thread? = null
            @Volatile var blockWrite = false
            @Volatile var writeEntered = CountDownLatch(1)
            @Volatile var unblockWrite = CountDownLatch(1)
            val closeEvents = CopyOnWriteArrayList<String>()

            @JvmStatic @Implementation
            fun getMinBufferSize(sampleRateInHz: Int, channelConfig: Int, audioFormat: Int): Int = 4096

            fun reset() {
                watchedWorker = null
                blockWrite = false
                writeEntered = CountDownLatch(1)
                unblockWrite = CountDownLatch(1)
                closeEvents.clear()
            }
        }
    }
}
