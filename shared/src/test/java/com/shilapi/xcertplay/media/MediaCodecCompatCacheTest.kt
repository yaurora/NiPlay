package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.VideoCodec
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [23],
    manifest = Config.NONE,
    shadows = [MediaCodecCompatCacheTest.CountingCodec::class, MediaCodecCompatCacheTest.OutputTrack::class],
)
class MediaCodecCompatCacheTest {
    private var savedSdkInt = 23

    @Before fun setUp() {
        savedSdkInt = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
        CountingCodec.reset()
        OutputTrack.reset()
        ShadowMediaCodec.clearCodecs()
        val passthrough = ShadowMediaCodec.CodecConfig(4096, 4096, object : ShadowMediaCodec.CodecConfig.Codec {
            override fun process(input: ByteBuffer, output: ByteBuffer) = Unit
        })
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_AUDIO_AAC, passthrough)
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_AVC, passthrough)
    }

    @After fun tearDown() {
        ShadowMediaCodec.clearCodecs()
        CountingCodec.reset()
        OutputTrack.reset()
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", savedSdkInt)
    }

    @Suppress("DEPRECATION")
    @Test fun legacyInputAndOutputBuffersAvoidPerFrameArrayLookupsUnderApi19() {
        val mockCodec = Mockito.mock(MediaCodec::class.java)
        val in0 = ByteBuffer.allocate(16)
        val in1 = ByteBuffer.allocate(16)
        val out0 = ByteBuffer.allocate(16)
        val out1 = ByteBuffer.allocate(16)
        Mockito.`when`(mockCodec.inputBuffers).thenReturn(arrayOf(in0, in1))
        Mockito.`when`(mockCodec.outputBuffers).thenReturn(arrayOf(out0, out1))

        val cachedIn = MediaCodecCompat.legacyInputBuffers(mockCodec)
        val cachedOut = MediaCodecCompat.legacyOutputBuffers(mockCodec)
        assertNotNull(cachedIn)
        assertNotNull(cachedOut)

        assertSame(in0, MediaCodecCompat.inputBuffer(mockCodec, cachedIn, 0))
        assertSame(in1, MediaCodecCompat.inputBuffer(mockCodec, cachedIn, 1))
        assertSame(in0, MediaCodecCompat.inputBuffer(mockCodec, cachedIn, 0))
        assertSame(out0, MediaCodecCompat.outputBuffer(mockCodec, cachedOut, 0))
        assertSame(out1, MediaCodecCompat.outputBuffer(mockCodec, cachedOut, 1))
        assertSame(out0, MediaCodecCompat.outputBuffer(mockCodec, cachedOut, 0))

        Mockito.verify(mockCodec, Mockito.times(1)).inputBuffers
        Mockito.verify(mockCodec, Mockito.times(1)).outputBuffers
        Mockito.verify(mockCodec, Mockito.never()).getInputBuffer(Mockito.anyInt())
        Mockito.verify(mockCodec, Mockito.never()).getOutputBuffer(Mockito.anyInt())
    }

    @Suppress("DEPRECATION")
    @Test fun modernSdkUsesSingleBufferAccessorsAndDoesNotCacheLegacyArrays() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 23)
        val mockCodec = Mockito.mock(MediaCodec::class.java)
        val in0 = ByteBuffer.allocate(8)
        val out0 = ByteBuffer.allocate(8)
        Mockito.`when`(mockCodec.getInputBuffer(0)).thenReturn(in0)
        Mockito.`when`(mockCodec.getOutputBuffer(0)).thenReturn(out0)

        assertNull(MediaCodecCompat.legacyInputBuffers(mockCodec))
        assertNull(MediaCodecCompat.legacyOutputBuffers(mockCodec))
        assertSame(in0, MediaCodecCompat.inputBuffer(mockCodec, null, 0))
        assertSame(out0, MediaCodecCompat.outputBuffer(mockCodec, null, 0))

        Mockito.verify(mockCodec, Mockito.never()).inputBuffers
        Mockito.verify(mockCodec, Mockito.never()).outputBuffers
        Mockito.verify(mockCodec, Mockito.times(1)).getInputBuffer(0)
        Mockito.verify(mockCodec, Mockito.times(1)).getOutputBuffer(0)
    }

    @Suppress("DEPRECATION")
    @Test fun audioRendererCachesLegacyBuffersAndRefreshesOutputBuffersOnBuffersChanged() {
        val track = AudioTrack(
            AudioManager.STREAM_MUSIC,
            48_000,
            AndroidAudioFormat.CHANNEL_OUT_STEREO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
            4096,
            AudioTrack.MODE_STREAM,
        )
        val renderer = newAudioRenderer()
        val type = renderer.javaClass
        try {
            type.getDeclaredMethod("configureCodec", String::class.java)
                .apply { isAccessible = true }
                .invoke(renderer, MediaFormat.MIMETYPE_AUDIO_AAC)

            assertEquals(1, CountingCodec.inputBuffersCalls.get())
            assertEquals(1, CountingCodec.outputBuffersCalls.get())
            assertNotNull(getField<Array<ByteBuffer>?>(renderer, "codecInputBuffers"))
            assertNotNull(getField<Array<ByteBuffer>?>(renderer, "codecOutputBuffers"))

            setField(renderer, "track", track)
            setField(renderer, "fadeApplied", true)
            setField(renderer, "playbackStarted", true)

            val feedCodec = type.getDeclaredMethod("feedCodec", ByteArray::class.java, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            feedCodec.invoke(renderer, byteArrayOf(0x11, 0x22, 0x33), 1_000L)
            feedCodec.invoke(renderer, byteArrayOf(0x44, 0x55, 0x66), 2_000L)

            // Cached inputBuffers must be reused across frames without calling codec.inputBuffers again.
            assertEquals(1, CountingCodec.inputBuffersCalls.get())
            assertEquals(1, CountingCodec.outputBuffersCalls.get())

            val staleOutput = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
            val refreshedOutput = ByteBuffer.wrap(byteArrayOf(42, 43, 44, 45))
            CountingCodec.overrideOutputBuffers = arrayOf(staleOutput)

            val codec = checkNotNull(getField<MediaCodec?>(renderer, "codec"))
            val drainCodec = type.getDeclaredMethod("drainCodec", MediaCodec::class.java)
                .apply { isAccessible = true }

            CountingCodec.outputSteps.add(OutputStep.BuffersChanged(arrayOf(refreshedOutput)))
            CountingCodec.outputSteps.add(OutputStep.Frame(index = 0, offset = 0, size = 4, ptsUs = 3_000L))
            CountingCodec.outputSteps.add(OutputStep.TryAgain)

            drainCodec.invoke(renderer, codec)

            // INFO_OUTPUT_BUFFERS_CHANGED must refresh codecOutputBuffers once and continue draining index 0.
            assertEquals(2, CountingCodec.outputBuffersCalls.get())
            assertArrayEquals(byteArrayOf(42, 43, 44, 45), OutputTrack.lastWritten)

            // Subsequent decoded frame must reuse refreshed codecOutputBuffers without calling outputBuffers again.
            refreshedOutput.clear()
            refreshedOutput.put(byteArrayOf(51, 52, 53, 54)).flip()
            CountingCodec.outputSteps.add(OutputStep.Frame(index = 0, offset = 0, size = 4, ptsUs = 4_000L))
            CountingCodec.outputSteps.add(OutputStep.TryAgain)

            drainCodec.invoke(renderer, codec)

            assertEquals(2, CountingCodec.outputBuffersCalls.get())
            assertArrayEquals(byteArrayOf(51, 52, 53, 54), OutputTrack.lastWritten)

            type.getDeclaredMethod("release").apply { isAccessible = true }.invoke(renderer)
            assertNull(getField<Array<ByteBuffer>?>(renderer, "codecInputBuffers"))
            assertNull(getField<Array<ByteBuffer>?>(renderer, "codecOutputBuffers"))
        } finally {
            track.release()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun videoDecoderCachesInputBuffersAndContinuesDrainingOnInfoOutputBuffersChanged() {
        val surface = Surface(SurfaceTexture(0))
        val decoder = newVideoDecoder(surface)
        val type = decoder.javaClass
        val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E)
        val pps = byteArrayOf(0x68, 0xCE.toByte())
        val avcC = byteArrayOf(
            1, 0x42, 0xC0.toByte(), 0x1E, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte(),
        ) + sps + byteArrayOf(1, 0, pps.size.toByte()) + pps
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        try {
            val configClass = Class.forName("com.shilapi.xcertplay.media.VideoJob\$Config")
            val config = configClass.getDeclaredConstructor(VideoCodec::class.java, ByteArray::class.java)
                .apply { isAccessible = true }
                .newInstance(VideoCodec.H264, avcC)

            type.getDeclaredMethod("configureDecoder", configClass)
                .apply { isAccessible = true }
                .invoke(decoder, config)

            assertEquals(1, CountingCodec.inputBuffersCalls.get())
            assertNotNull(getField<Array<ByteBuffer>?>(decoder, "decoderInputBuffers"))

            val feed = type.getDeclaredMethod(
                "feed",
                ByteArray::class.java,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            feed.invoke(decoder, idr, 1_000L, 0L)
            feed.invoke(decoder, idr, 2_000L, 0L)

            assertEquals(1, CountingCodec.inputBuffersCalls.get())

            val codec = checkNotNull(getField<MediaCodec?>(decoder, "decoder"))
            val handleOutput = type.getDeclaredMethod(
                "handleOutput",
                MediaCodec::class.java,
                Int::class.javaPrimitiveType,
                MediaCodec.BufferInfo::class.java,
            ).apply { isAccessible = true }
            val info = MediaCodec.BufferInfo()
            assertTrue(handleOutput.invoke(decoder, codec, MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED, info) as Boolean)

            CountingCodec.outputSteps.add(OutputStep.BuffersChanged(null))
            CountingCodec.outputSteps.add(OutputStep.Frame(index = 0, offset = 0, size = 16, ptsUs = 5_000L))
            CountingCodec.outputSteps.add(OutputStep.TryAgain)

            type.getDeclaredMethod("drainOutput", MediaCodec::class.java)
                .apply { isAccessible = true }
                .invoke(decoder, codec)

            val counters = type.getDeclaredMethod("liveCounters").apply { isAccessible = true }
                .invoke(decoder) as LiveVideoCounters
            assertEquals(1L, counters.rendered)

            type.getDeclaredMethod("releaseDecoder").apply { isAccessible = true }.invoke(decoder)
            assertNull(getField<Array<ByteBuffer>?>(decoder, "decoderInputBuffers"))
        } finally {
            surface.release()
        }
    }

    private fun newAudioRenderer(): Any {
        val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
        val constructor = type.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val arguments = mutableListOf<Any?>(
            AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 96, "media"),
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

    private fun newVideoDecoder(surface: Surface): Any {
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
            false,
            false,
            false,
            5_000_000_000L,
            10_000_000_000L,
        )
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(target: Any, name: String): T =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as T

    sealed class OutputStep {
        class BuffersChanged(val nextOutputs: Array<ByteBuffer>?) : OutputStep()
        class Frame(val index: Int, val offset: Int, val size: Int, val ptsUs: Long) : OutputStep()
        object TryAgain : OutputStep()
    }

    @Implements(MediaCodec::class)
    class CountingCodec : ShadowMediaCodec() {
        @Implementation
        override fun getBuffers(input: Boolean): Array<ByteBuffer> =
            if (input) {
                inputBuffersCalls.incrementAndGet()
                super.getBuffers(true)
            } else {
                outputBuffersCalls.incrementAndGet()
                overrideOutputBuffers ?: super.getBuffers(false)
            }

        @Implementation
        override fun native_dequeueInputBuffer(timeout: Long): Int = 0

        @Implementation
        override fun native_queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) = Unit

        @Implementation
        override fun native_dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeout: Long): Int {
            val step = if (outputSteps.isEmpty()) return MediaCodec.INFO_TRY_AGAIN_LATER else outputSteps.removeFirst()
            return when (step) {
                is OutputStep.BuffersChanged -> {
                    if (step.nextOutputs != null) overrideOutputBuffers = step.nextOutputs
                    @Suppress("DEPRECATION")
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
                }
                is OutputStep.Frame -> {
                    info.set(step.offset, step.size, step.ptsUs, 0)
                    step.index
                }
                OutputStep.TryAgain -> MediaCodec.INFO_TRY_AGAIN_LATER
            }
        }

        @Implementation
        override fun releaseOutputBuffer(index: Int, render: Boolean) = Unit

        @Implementation
        override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) = Unit

        companion object {
            val inputBuffersCalls = AtomicInteger(0)
            val outputBuffersCalls = AtomicInteger(0)
            val outputSteps = ArrayDeque<OutputStep>()
            var overrideOutputBuffers: Array<ByteBuffer>? = null

            fun reset() {
                inputBuffersCalls.set(0)
                outputBuffersCalls.set(0)
                outputSteps.clear()
                overrideOutputBuffers = null
            }
        }
    }

    @Implements(AudioTrack::class)
    class OutputTrack {
        @Implementation
        fun write(bytes: ByteArray, offset: Int, size: Int): Int {
            lastWritten = bytes.copyOfRange(offset, offset + size)
            return size
        }

        @Implementation
        fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int =
            write(bytes, offset, size)

        companion object {
            var lastWritten: ByteArray? = null

            fun reset() {
                lastWritten = null
            }
        }
    }
}
