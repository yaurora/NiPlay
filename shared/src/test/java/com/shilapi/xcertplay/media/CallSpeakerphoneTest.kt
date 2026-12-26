package com.shilapi.xcertplay.media

import android.Manifest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioRecord

/** A phone or tablet used as the head unit played CarPlay calls on its earpiece (#701). */
@RunWith(RobolectricTestRunner::class)
class CallSpeakerphoneTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val telephony = AudioStreamId(100, "telephony")
    private val diagnostics = CopyOnWriteArrayList<String>()
    private lateinit var manager: AudioManager
    private var sink: AndroidMediaSink? = null

    @Before fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS)
        manager = context.getSystemService(AudioManager::class.java)
        ShadowAudioRecord.setSourceProvider { _ ->
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    Thread.sleep(5)
                    return 0
                }
            }
        }
    }

    @After fun tearDown() {
        sink?.close()
        ShadowAudioRecord.clearSource()
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun theOptionPutsTheCallOnTheLoudspeakerAndTheEndOfTheCallTakesItBack() {
        start(speakerphone = true)
        @Suppress("DEPRECATION")
        assertTrue(manager.isSpeakerphoneOn)
        assertTrue(diagnostics.joinToString("\n"), diagnostics.any { it.startsWith("Audio: mode entered communication") && it.endsWith("loudspeaker=true") })

        sink!!.onMicrophoneStopped(telephony)
        @Suppress("DEPRECATION")
        assertFalse(manager.isSpeakerphoneOn)
    }

    @Test @Config(sdk = [33], manifest = Config.NONE)
    fun android12AndNewerChooseTheBuiltInSpeakerAsTheCommunicationDevice() {
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        val earpiece = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE).build()
        shadowOf(manager).setAvailableCommunicationDevices(listOf(earpiece, speaker))

        start(speakerphone = true)
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, manager.communicationDevice?.type)

        sink!!.onMicrophoneStopped(telephony)
        assertTrue(manager.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun offByDefaultTheCallRouteIsLeftAlone() {
        start(speakerphone = false)
        @Suppress("DEPRECATION")
        assertFalse(manager.isSpeakerphoneOn)
        assertTrue(diagnostics.none { it.contains("loudspeaker=") })
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun speakerphoneCallsOnMediaStaysInNormalModeAndOpensPlainMic() {
        val micStarted = CountDownLatch(1)
        sink = AndroidMediaSink(
            context = context,
            onAudioDiagnostic = { message ->
                diagnostics += message
                if (message.startsWith("Microphone: start")) micStarted.countDown()
            },
            callSpeakerphone = { false },
            speakerphoneCallsOnMedia = true,
        )

        sink!!.onMicrophoneStarted(telephony, telephonyMicConfig())

        assertTrue("microphone did not start: $diagnostics", micStarted.await(2, TimeUnit.SECONDS))
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
        @Suppress("DEPRECATION")
        assertFalse(manager.isSpeakerphoneOn)
        assertTrue(
            diagnostics.joinToString("\n"),
            diagnostics.any { it.startsWith("Audio: telephony staying in normal mode (speakerphone media route)") },
        )
        assertTrue(diagnostics.none { it.startsWith("Audio: mode entered communication") })
        assertTrue(
            diagnostics.joinToString("\n"),
            diagnostics.any { it.startsWith("Microphone: start type=telephony source=MIC ") },
        )

        sink!!.onMicrophoneStopped(telephony)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun speakerphoneCallsOnMediaRoutesDownlinkOnMediaWithoutMusicBufferOrClockTrimAndNotifiesCallback() {
        val ready = CountDownLatch(1)
        var telephonyStartedCalls = 0
        sink = AndroidMediaSink(
            context = context,
            mediaBufferMillis = 1_000,
            onAudioDiagnostic = { message ->
                diagnostics += message
                if (message.startsWith("Audio: ready")) ready.countDown()
            },
            speakerphoneCallsOnMedia = true,
            onTelephonyAudioStarted = { telephonyStartedCalls++ },
        )

        sink!!.onAudioStarted(telephony, AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony"), 0)

        assertEquals(1, telephonyStartedCalls)
        assertTrue("telephony renderer did not become ready: $diagnostics", ready.await(2, TimeUnit.SECONDS))
        val minBuffer = android.media.AudioTrack.getMinBufferSize(
            16_000,
            android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
        )
        val expectedLowLatency = MediaAudioBuffer.plan(
            isMedia = false,
            sampleRate = 16_000,
            channels = 1,
            minBufferBytes = minBuffer,
            mediaMillis = 1_000,
        )
        val expectedStartMs = expectedLowLatency.startBytes * 1000L / 32_000L
        val readyLine = diagnostics.first { it.startsWith("Audio: ready audioType=telephony") }
        assertTrue("expected low-latency startMs=$expectedStartMs (not 1000ms music buffer): $readyLine",
            readyLine.contains("startMs=$expectedStartMs "))
        assertTrue(readyLine, readyLine.contains("usage=1 "))

        @Suppress("UNCHECKED_CAST")
        val renderers = sink!!.declaredField<Map<AudioStreamId, Any>>("audioRenderers")
        val renderer = checkNotNull(renderers[telephony])
        assertEquals(AudioChannel.MEDIA, renderer.declaredField<AudioChannel?>("mappedChannel"))
        assertNull(renderer.declaredField<Any?>("clockTrim"))

        val legacySelection = AudioChannelMapper.playCallOnSpeaker(
            AudioChannelMapper.map("telephony", 100, AudioChannelMappingMode.MOBILE_COMPATIBLE),
        )
        assertEquals(AudioChannel.MEDIA, legacySelection.channel)
        assertEquals(AudioManager.STREAM_MUSIC, legacySelection.streamType)
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun hostGateRejectionSkipsAudioRecordLeavesDownlinkHealthyAndDoesNotNotifyRelease() {
        val ready = CountDownLatch(1)
        val gateCalls = CopyOnWriteArrayList<AudioStreamId>()
        val releasedCalls = CopyOnWriteArrayList<AudioStreamId>()
        var readCalls = 0
        ShadowAudioRecord.setSourceProvider { _ ->
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    readCalls++
                    Thread.sleep(5)
                    return 0
                }
            }
        }
        sink = AndroidMediaSink(
            context = context,
            onAudioDiagnostic = { message ->
                diagnostics += message
                if (message.startsWith("Audio: ready")) ready.countDown()
            },
            speakerphoneCallsOnMedia = true,
            beforeMicrophoneStart = { id, _ ->
                gateCalls += id
                false
            },
            onMicrophoneReleased = { id -> releasedCalls += id },
        )

        sink!!.onAudioStarted(telephony, AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony"), 0)
        assertTrue("downlink did not become ready: $diagnostics", ready.await(2, TimeUnit.SECONDS))

        sink!!.onMicrophoneStarted(telephony, telephonyMicConfig())

        assertEquals(listOf(telephony), gateCalls)
        assertEquals(0, readCalls)
        assertTrue(diagnostics.none { it.startsWith("Microphone: start") })
        assertTrue(
            diagnostics.joinToString("\n"),
            diagnostics.any { it.contains("skipped by host gate") && it.contains("telephony") },
        )
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)

        sink!!.onMicrophoneStopped(telephony)
        sink!!.close()
        assertTrue("onMicrophoneReleased should never be called for rejected gate", releasedCalls.isEmpty())
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun hostGateNotifiesReleaseOncePerAdmittedStreamOnStopAndOnClose() {
        val siri = AudioStreamId(101, "speechrecognition")
        val telephonyStarted = CountDownLatch(1)
        val siriStarted = CountDownLatch(1)
        val releasedCalls = CopyOnWriteArrayList<AudioStreamId>()
        sink = AndroidMediaSink(
            context = context,
            onAudioDiagnostic = { message ->
                diagnostics += message
                if (message.startsWith("Microphone: start type=telephony")) telephonyStarted.countDown()
                if (message.startsWith("Microphone: start type=speechrecognition")) siriStarted.countDown()
            },
            speakerphoneCallsOnMedia = true,
            beforeMicrophoneStart = { _, _ -> true },
            onMicrophoneReleased = { id -> releasedCalls += id },
        )

        sink!!.onMicrophoneStarted(telephony, telephonyMicConfig())
        sink!!.onMicrophoneStarted(siri, siriMicConfig())
        assertTrue("telephony mic did not start: $diagnostics", telephonyStarted.await(2, TimeUnit.SECONDS))
        assertTrue("siri mic did not start: $diagnostics", siriStarted.await(2, TimeUnit.SECONDS))
        assertTrue(releasedCalls.isEmpty())

        sink!!.onMicrophoneStopped(telephony)
        assertEquals(listOf(telephony), releasedCalls)

        sink!!.close()
        assertEquals(listOf(telephony, siri), releasedCalls)
    }

    @Test @Config(sdk = [29], manifest = Config.NONE)
    fun hostGateExceptionIsContainedWithoutCrashingOrReleasingUnadmittedStream() {
        val releasedCalls = CopyOnWriteArrayList<AudioStreamId>()
        sink = AndroidMediaSink(
            context = context,
            onAudioDiagnostic = diagnostics::add,
            speakerphoneCallsOnMedia = true,
            beforeMicrophoneStart = { _, _ -> throw IllegalStateException("gate boom") },
            onMicrophoneReleased = { id -> releasedCalls += id },
        )

        sink!!.onMicrophoneStarted(telephony, telephonyMicConfig())

        assertTrue(diagnostics.none { it.startsWith("Microphone: start") })
        assertTrue(
            diagnostics.joinToString("\n"),
            diagnostics.any { it.startsWith("Microphone: failure") && it.contains("stage=START") },
        )
        assertTrue(releasedCalls.isEmpty())
        sink!!.close()
        assertTrue(releasedCalls.isEmpty())
    }

    private fun start(speakerphone: Boolean) {
        sink = AndroidMediaSink(context = context, onAudioDiagnostic = diagnostics::add, callSpeakerphone = { speakerphone })
        sink!!.onMicrophoneStarted(telephony, telephonyMicConfig())
    }

    private fun telephonyMicConfig() = MicrophoneConfig(
        audioType = "telephony",
        sampleRate = 16_000,
        channels = 1,
        payloadType = 100,
        frameMillis = 20,
        host = InetAddress.getLoopbackAddress(),
        port = 9,
        key = ByteArray(32),
    )

    private fun siriMicConfig() = MicrophoneConfig(
        audioType = "speechrecognition",
        sampleRate = 16_000,
        channels = 1,
        payloadType = 96,
        frameMillis = 20,
        host = InetAddress.getLoopbackAddress(),
        port = 11,
        key = ByteArray(32),
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.declaredField(name: String): T =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
}
