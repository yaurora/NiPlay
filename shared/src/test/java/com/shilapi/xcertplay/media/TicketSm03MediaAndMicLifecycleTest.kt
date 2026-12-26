package com.shilapi.xcertplay.media

import android.Manifest
import android.media.AudioManager
import android.media.AudioRecord
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStream
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [ShadowAudioModeRequests::class])
class TicketSm03MediaAndMicLifecycleTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ShadowAudioModeRequests.clearRequests()
        shadowOf(context).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.MODIFY_AUDIO_SETTINGS,
        )
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    Thread.sleep(5)
                    return size
                }
            }
        }
    }

    @Test
    fun overlappingStopAndRestartDoesNotReleaseNewLeaseOrResetMode() {
        val id = AudioStreamId(100, "telephony")
        val released = CopyOnWriteArrayList<AudioStreamId>()
        val gateCalls = AtomicInteger(0)
        val firstGateEntered = CountDownLatch(1)
        val allowFirstGateExit = CountDownLatch(1)
        val sink = AndroidMediaSink(
            context = context,
            beforeMicrophoneStart = { _, _ ->
                if (gateCalls.incrementAndGet() == 1) {
                    firstGateEntered.countDown()
                    allowFirstGateExit.await(5, TimeUnit.SECONDS)
                }
                true
            },
            onMicrophoneReleased = { released += it },
        )
        try {
            val t1 = Thread { sink.onMicrophoneStarted(id, micConfig("telephony")) }.apply { start() }
            assertTrue(firstGateEntered.await(5, TimeUnit.SECONDS))

            // Stop lease 1 while it is blocked in gate; it must not affect lease 2 once lease 1 finishes.
            sink.onMicrophoneStopped(id)
            allowFirstGateExit.countDown()
            t1.join(5_000)

            // Now start lease 2 on the same AudioStreamId.
            sink.onMicrophoneStarted(id, micConfig("telephony"))
            val mgr = context.getSystemService(AudioManager::class.java)
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, mgr.mode)
            assertTrue("lease 1 must have exited cleanly before lease 2 holds gate", released.size <= 1)

            // Error on a stale lease epoch must NOT reset communication mode of lease 2.
            val leaseClass = Class.forName("com.shilapi.xcertplay.media.AndroidMediaSink\$MicrophoneLease")
            val staleLease = leaseClass.declaredConstructors.first { it.parameterTypes.size == 2 }
                .apply { isAccessible = true }
                .newInstance(id, 0L)
            val restore = AndroidMediaSink::class.java.getDeclaredMethod(
                "restoreAudioMode", AudioStreamId::class.java, leaseClass,
            ).apply { isAccessible = true }
            restore.invoke(sink, id, staleLease)
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, mgr.mode)

            sink.onMicrophoneStopped(id)
            assertEquals(AudioManager.MODE_NORMAL, mgr.mode)
        } finally {
            allowFirstGateExit.countDown()
            sink.close()
        }
    }

    @Test
    fun errorDuringMicrophoneGateOrStartStillRestoresModeAndClosedSinkDoesNotEnterCommunicationMode() {
        val id = AudioStreamId(100, "telephony")
        val sink = AndroidMediaSink(context = context)
        try {
            // Closed sink must never enter MODE_IN_COMMUNICATION.
            sink.close()
            sink.onMicrophoneStarted(id, micConfig("telephony"))
            val mgr = context.getSystemService(AudioManager::class.java)
            assertEquals(AudioManager.MODE_NORMAL, mgr.mode)
        } finally {
            sink.close()
        }

        // Verify Error in start path restores mode and rethrows.
        val released = AtomicInteger(0)
        val sink2 = AndroidMediaSink(
            context = context,
            beforeMicrophoneStart = { _, _ -> throw AssertionError("boom") },
            onMicrophoneReleased = { released.incrementAndGet() },
        )
        try {
            val threw = runCatching { sink2.onMicrophoneStarted(id, micConfig("telephony")) }.exceptionOrNull()
            assertTrue("expected AssertionError to propagate, got $threw", threw is AssertionError)
            assertTrue(ReflectionHelpers.getField<Set<*>>(sink2, "startingMicrophoneLeases").isEmpty())
            assertTrue(ReflectionHelpers.getField<Set<*>>(sink2, "gatedMicrophoneLeases").isEmpty())
            assertEquals(0, released.get())
        } finally {
            sink2.close()
        }
    }

    @Test
    fun microphoneUplinkRestartRecordingAbortsWhenClosedAndCloseDefersReleaseDuringStartOrCapture() {
        val uplink = MicrophoneUplink(micConfig("telephony"))
        val recorder = mock(AudioRecord::class.java)
        `when`(recorder.recordingState).thenReturn(AudioRecord.RECORDSTATE_RECORDING)
        uplink.close()
        val restartMethod = MicrophoneUplink::class.java.getDeclaredMethod("restartRecording", AudioRecord::class.java)
            .apply { isAccessible = true }
        assertFalse(restartMethod.invoke(uplink, recorder) as Boolean)
        verify(recorder, never()).startRecording()

        // When inStart == true, close() must NOT call recorder.release().
        val uplink2 = MicrophoneUplink(micConfig("telephony"))
        val recorder2 = mock(AudioRecord::class.java)
        ReflectionHelpers.setField(uplink2, "recorder", recorder2)
        ReflectionHelpers.setField(uplink2, "inStart", true)
        uplink2.close()
        verify(recorder2, never()).release()
    }

    @Test
    fun audioMediaStateDoesNotStickAfterCloseAndAudioStreamCloseJoinsDataThread() {
        val mediaEvents = CopyOnWriteArrayList<Boolean>()
        val sink = AndroidMediaSink(context = context, onMediaAudioChanged = { mediaEvents += it })
        val id = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, 44_100, 2, 100, "media")
        sink.close()
        sink.onAudioStarted(id, format, 0)
        assertTrue("closed sink must not emit onMediaAudioChanged(true): $mediaEvents", mediaEvents.isEmpty())

        val stream = AudioStream(ByteArray(32) { 1 }, 100)
        val callbackAfterClose = AtomicBoolean(false)
        stream.listen(object : AudioStream.Listener {
            override fun onRtp(rtp: ByteArray, sample: Int) {
                callbackAfterClose.set(true)
            }
        })
        stream.close()
        assertFalse(callbackAfterClose.get())
    }

    @Test
    fun videoRecoveryFlagsAreIndependentPerScreenType() {
        val sink = AndroidMediaSink(context = context)
        try {
            val recoveryFlag = AndroidMediaSink::class.java.getDeclaredMethod("recoveryFlag", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val mainFlag = recoveryFlag.invoke(sink, 110) as AtomicBoolean
            val altFlag = recoveryFlag.invoke(sink, 111) as AtomicBoolean
            assertTrue(mainFlag.compareAndSet(false, true))
            assertTrue("alt screen recovery must not be blocked by main screen", altFlag.compareAndSet(false, true))
        } finally {
            sink.close()
        }
    }

    @Test
    fun videoDecoderDoesNotArmFirstFrameWatchdogWhenParked() {
        val sink = AndroidMediaSink(context = context)
        try {
            val newDecoder = AndroidMediaSink::class.java.getDeclaredMethod(
                "newVideoDecoder",
                Int::class.javaPrimitiveType,
                android.view.Surface::class.java,
                String::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val decoder = newDecoder.invoke(sink, 110, null, "test", false)
            val parking = ParkingOutput(640, 360)
            try {
                ReflectionHelpers.setField(decoder, "parking", parking)
                ReflectionHelpers.setField(decoder, "outputSurface", parking.surface)
                ReflectionHelpers.setField(decoder, "decoder", mock(android.media.MediaCodec::class.java))
                val arm = decoder.javaClass.getDeclaredMethod("armFirstFrameWatchdog").apply { isAccessible = true }
                arm.invoke(decoder)
                val deadline = ReflectionHelpers.getField<Long>(decoder, "firstFrameDeadlineNs")
                assertEquals("parked decoder must not arm first-frame watchdog", 0L, deadline)
            } finally {
                parking.close()
            }
        } finally {
            sink.close()
        }
    }

    private fun micConfig(audioType: String) = MicrophoneConfig(
        audioType = audioType,
        sampleRate = 16_000,
        channels = 1,
        payloadType = 96,
        frameMillis = 20,
        host = InetAddress.getLoopbackAddress(),
        port = 5000,
        key = ByteArray(32) { 3 },
    )
}
