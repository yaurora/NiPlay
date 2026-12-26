package com.shilapi.xcertplay.media

import android.media.AudioRecord
import android.os.Build
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], manifest = Config.NONE)
class MediaP1HardeningTest {
    private var savedSdkInt = 23

    @Before fun setUp() {
        savedSdkInt = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
    }

    @After fun tearDown() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", savedSdkInt)
    }

    @Test fun audioCallbacksAfterCloseCreateNoZombieRendererOrEchoReference() {
        val telephonyCalls = AtomicInteger()
        val mediaChanges = mutableListOf<Boolean>()
        val sink = AndroidMediaSink(
            context = RuntimeEnvironment.getApplication(),
            callEchoCancellation = true,
            onTelephonyAudioStarted = { telephonyCalls.incrementAndGet() },
            onMediaAudioChanged = { mediaChanges += it },
        )
        val mediaId = AudioStreamId(100, "media")
        val telephonyId = AudioStreamId(101, "telephony")
        val mediaFormat = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96, "media")
        val telephonyFormat = AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 96, "telephony")

        // Before close(), onAudioRtp without prior onAudioStarted still registers renderer & echo ref.
        sink.onAudioRtp(telephonyId, telephonyFormat, ByteArray(16), 0)
        val renderers = ReflectionHelpers.getField<Map<AudioStreamId, Any>>(sink, "audioRenderers")
        val echoRefs = ReflectionHelpers.getField<Map<AudioStreamId, EchoReference>>(sink, "callEchoReferences")
        assertEquals(setOf(telephonyId), renderers.keys)
        assertEquals(setOf(telephonyId), echoRefs.keys)

        sink.close()
        assertTrue(renderers.isEmpty())
        assertTrue(echoRefs.isEmpty())

        sink.onAudioStarted(mediaId, mediaFormat, 0)
        sink.onAudioRtp(mediaId, mediaFormat, ByteArray(16), 0)
        sink.onAudioStarted(telephonyId, telephonyFormat, 0)
        sink.onAudioRtp(telephonyId, telephonyFormat, ByteArray(16), 0)
        sink.onAudioStopped(mediaId)

        assertTrue("audioRenderers must stay empty after close", renderers.isEmpty())
        assertTrue("callEchoReferences must stay empty after close", echoRefs.isEmpty())
        assertEquals(0, telephonyCalls.get())
        assertTrue(mediaChanges.isEmpty())
    }

    @Test fun captureClockAtApi19SkipsGetTimestampAndUsesFallbackTimestamp() {
        val recorder = Mockito.mock(AudioRecord::class.java)
        val clock = CaptureClock(16_000)

        val beforeNs = System.nanoTime()
        clock.read(recorder, 320)
        val afterNs = System.nanoTime()

        Mockito.verifyNoInteractions(recorder)
        assertNull(ReflectionHelpers.getField<Any?>(clock, "api24Helper"))

        val endNs = clock.frameEndNs(320)
        val fallbackLatencyNs = 20_000_000L
        assertTrue("unexpected endNs=$endNs before=$beforeNs after=$afterNs",
            endNs in (beforeNs - fallbackLatencyNs)..(afterNs - fallbackLatencyNs))
        // 160 samples earlier at 16 kHz is 10 ms earlier.
        assertEquals(endNs - 10_000_000L, clock.frameEndNs(160))
    }

    @Test fun softwareOpusDecoderSliceMatchesCopiedPacketSlice() {
        val sampleRate = 48_000
        val channels = 1
        val packet = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        val rtp = ByteArray(12) { 0x7f } + packet
        val directDecoder = SoftwareOpusDecoder(sampleRate, channels)
        val sliceDecoder = SoftwareOpusDecoder(sampleRate, channels)
        try {
            val outDirect = ByteArray(4096)
            val outSlice = ByteArray(4096)
            val directBytes = directDecoder.decode(packet, outDirect)
            val sliceBytes = sliceDecoder.decode(rtp, 12, packet.size, outSlice)
            assertEquals(directBytes, sliceBytes)
            assertArrayEquals(outDirect.copyOf(directBytes), outSlice.copyOf(sliceBytes))
            assertEquals(0, sliceDecoder.decode(rtp, 12, 0, outSlice))
            assertEquals(0, sliceDecoder.decode(rtp, -1, 2, outSlice))
            assertEquals(0, sliceDecoder.decode(rtp, 14, 4, outSlice))
        } finally {
            directDecoder.close()
            sliceDecoder.close()
        }
    }
}
