package com.shilapi.xcertplay.media

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    manifest = Config.NONE,
    shadows = [AndroidMediaSinkMicRaceTest.RecorderBuilder::class, ShadowAudioModeRequests::class],
)
class AndroidMediaSinkMicRaceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val streamId = AudioStreamId(100, "speechrecognition")
    private val readStarted = CountDownLatch(1)

    @Before fun setUp() {
        ShadowAudioModeRequests.clearRequests()
        RecorderBuilder.reset()
        shadowOf(context).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.MODIFY_AUDIO_SETTINGS,
        )
        ShadowAudioRecord.setSourceProvider {
            readStarted.countDown()
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    Thread.sleep(5)
                    return 0
                }
            }
        }
    }

    @After fun tearDown() {
        ShadowAudioRecord.clearSource()
        RecorderBuilder.reset()
    }

    @Test fun onMicrophoneStoppedDuringBlockedBeforeMicrophoneStartAbortsUplinkAndReleasesGate() {
        val gateEntered = CountDownLatch(1)
        val allowGateExit = CountDownLatch(1)
        val released = CopyOnWriteArrayList<AudioStreamId>()
        val releasedLatch = CountDownLatch(1)
        val blockFirst = AtomicBoolean(true)
        val sink = AndroidMediaSink(
            context = context,
            beforeMicrophoneStart = { _, _ ->
                if (blockFirst.compareAndSet(true, false)) {
                    gateEntered.countDown()
                    allowGateExit.await(5, TimeUnit.SECONDS)
                }
                true
            },
            onMicrophoneReleased = { id ->
                released += id
                releasedLatch.countDown()
            },
        )
        try {
            val starter = Thread {
                sink.onMicrophoneStarted(streamId, config("speechrecognition"))
            }
            starter.start()
            assertTrue("beforeMicrophoneStart did not enter in time", gateEntered.await(5, TimeUnit.SECONDS))

            sink.onMicrophoneStopped(streamId)
            allowGateExit.countDown()
            starter.join(5_000)
            assertFalse("starter thread hung", starter.isAlive)

            assertTrue("onMicrophoneReleased was not invoked", releasedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(streamId), released.toList())
            val uplinks = ReflectionHelpers.getField<Map<AudioStreamId, MicrophoneUplink>>(sink, "microphoneUplinks")
            assertTrue("stale uplink must not remain stored: $uplinks", uplinks.isEmpty())
            assertEquals("AudioRecord must not be created for stopped stream", 0, RecorderBuilder.builtCount.get())

            // Subsequent start on the same AudioStreamId must still succeed cleanly.
            sink.onMicrophoneStarted(streamId, config("speechrecognition"))
            assertTrue("subsequent microphone capture did not start", readStarted.await(5, TimeUnit.SECONDS))
            assertEquals(1, RecorderBuilder.builtCount.get())
            assertEquals(setOf(streamId), uplinks.keys)
        } finally {
            allowGateExit.countDown()
            sink.close()
        }
    }

    @Test fun closeDuringBlockedBeforeMicrophoneStartAbortsUplinkAndReleasesGate() {
        val gateEntered = CountDownLatch(1)
        val allowGateExit = CountDownLatch(1)
        val released = CopyOnWriteArrayList<AudioStreamId>()
        val releasedLatch = CountDownLatch(1)
        val sink = AndroidMediaSink(
            context = context,
            beforeMicrophoneStart = { _, _ ->
                gateEntered.countDown()
                allowGateExit.await(5, TimeUnit.SECONDS)
                true
            },
            onMicrophoneReleased = { id ->
                released += id
                releasedLatch.countDown()
            },
        )
        try {
            val starter = Thread {
                sink.onMicrophoneStarted(streamId, config("speechrecognition"))
            }
            starter.start()
            assertTrue("beforeMicrophoneStart did not enter in time", gateEntered.await(5, TimeUnit.SECONDS))

            sink.close()
            allowGateExit.countDown()
            starter.join(5_000)
            assertFalse("starter thread hung", starter.isAlive)

            assertTrue("onMicrophoneReleased was not invoked", releasedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(streamId), released.toList())
            val uplinks = ReflectionHelpers.getField<Map<AudioStreamId, MicrophoneUplink>>(sink, "microphoneUplinks")
            assertTrue("uplink must not remain stored after sink close", uplinks.isEmpty())
            assertEquals("AudioRecord must not be created after sink close", 0, RecorderBuilder.builtCount.get())
        } finally {
            allowGateExit.countDown()
            sink.close()
        }
    }

    @Test fun onMicrophoneStoppedClosesAudioRecordBeforeReleasingMicrophoneGate() {
        val events = CopyOnWriteArrayList<String>()
        RecorderBuilder.onRelease = { events += "AudioRecord.release" }
        val sink = AndroidMediaSink(
            context = context,
            onMicrophoneReleased = { events += "onMicrophoneReleased" },
        )
        try {
            sink.onMicrophoneStarted(streamId, config("speechrecognition"))
            assertTrue("microphone capture did not start", readStarted.await(5, TimeUnit.SECONDS))

            sink.onMicrophoneStopped(streamId)

            val releaseIndex = events.indexOf("AudioRecord.release")
            val gateIndex = events.indexOf("onMicrophoneReleased")
            assertTrue("expected release before gate release, got $events", releaseIndex in 0 until gateIndex)
        } finally {
            sink.close()
        }
    }

    @Test fun onMicrophoneStoppedDuringBlockedStartRecordingDefersGateReleaseUntilStartAndCloseFinish() {
        val startEntered = CountDownLatch(1)
        val allowStartExit = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val released = CopyOnWriteArrayList<AudioStreamId>()
        val releasedLatch = CountDownLatch(1)
        RecorderBuilder.onStartRecording = {
            events += "startRecording.enter"
            startEntered.countDown()
            allowStartExit.await(5, TimeUnit.SECONDS)
            events += "startRecording.exit"
        }
        RecorderBuilder.onRelease = { events += "AudioRecord.release" }
        val sink = AndroidMediaSink(
            context = context,
            onMicrophoneReleased = { id ->
                events += "onMicrophoneReleased"
                released += id
                releasedLatch.countDown()
            },
        )
        try {
            val starter = Thread {
                sink.onMicrophoneStarted(streamId, config("speechrecognition"))
            }
            starter.start()
            assertTrue("startRecording did not enter in time", startEntered.await(5, TimeUnit.SECONDS))

            sink.onMicrophoneStopped(streamId)
            events += "onMicrophoneStopped.returned"

            // Gate must stay held while MicrophoneUplink.start() is still in flight.
            assertTrue("onMicrophoneReleased fired before uplink.start() exited: $events", released.isEmpty())
            val deferred = ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "deferredMicrophoneGateReleases")
            assertEquals(setOf(streamId), deferred.toSet())

            allowStartExit.countDown()
            starter.join(5_000)
            assertFalse("starter thread hung", starter.isAlive)

            assertTrue("onMicrophoneReleased was not invoked", releasedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(streamId), released.toList())
            val gateIdx = events.indexOf("onMicrophoneReleased")
            assertTrue(
                "onMicrophoneReleased must run strictly after startRecording.exit, AudioRecord.release, and stop return: $events",
                events.indexOf("startRecording.exit") in 0 until gateIdx &&
                    events.indexOf("AudioRecord.release") in 0 until gateIdx &&
                    events.indexOf("onMicrophoneStopped.returned") in 0 until gateIdx,
            )
            assertTrue(ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "deferredMicrophoneGateReleases").isEmpty())
            assertTrue(ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "gatedMicrophoneStreams").isEmpty())
            assertTrue(ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "startingMicrophoneStreams").isEmpty())
            assertTrue(ReflectionHelpers.getField<Map<AudioStreamId, MicrophoneUplink>>(sink, "microphoneUplinks").isEmpty())
        } finally {
            allowStartExit.countDown()
            sink.close()
        }
    }

    @Test fun closeDuringBlockedStartRecordingDefersGateReleaseUntilStartAndCloseFinish() {
        val startEntered = CountDownLatch(1)
        val allowStartExit = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val released = CopyOnWriteArrayList<AudioStreamId>()
        val releasedLatch = CountDownLatch(1)
        RecorderBuilder.onStartRecording = {
            events += "startRecording.enter"
            startEntered.countDown()
            allowStartExit.await(5, TimeUnit.SECONDS)
            events += "startRecording.exit"
        }
        RecorderBuilder.onRelease = { events += "AudioRecord.release" }
        val sink = AndroidMediaSink(
            context = context,
            onMicrophoneReleased = { id ->
                events += "onMicrophoneReleased"
                released += id
                releasedLatch.countDown()
            },
        )
        try {
            val starter = Thread {
                sink.onMicrophoneStarted(streamId, config("speechrecognition"))
            }
            starter.start()
            assertTrue("startRecording did not enter in time", startEntered.await(5, TimeUnit.SECONDS))

            sink.close()
            events += "close.returned"

            // Gate must stay held while MicrophoneUplink.start() is still in flight.
            assertTrue("onMicrophoneReleased fired before uplink.start() exited: $events", released.isEmpty())
            val deferred = ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "deferredMicrophoneGateReleases")
            assertEquals(setOf(streamId), deferred.toSet())

            allowStartExit.countDown()
            starter.join(5_000)
            assertFalse("starter thread hung", starter.isAlive)

            assertTrue("onMicrophoneReleased was not invoked", releasedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(streamId), released.toList())
            val gateIdx = events.indexOf("onMicrophoneReleased")
            assertTrue(
                "onMicrophoneReleased must run strictly after startRecording.exit, AudioRecord.release, and close return: $events",
                events.indexOf("startRecording.exit") in 0 until gateIdx &&
                    events.indexOf("AudioRecord.release") in 0 until gateIdx &&
                    events.indexOf("close.returned") in 0 until gateIdx,
            )
            assertTrue(ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "deferredMicrophoneGateReleases").isEmpty())
            assertTrue(ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "gatedMicrophoneStreams").isEmpty())
            assertTrue(ReflectionHelpers.getField<Set<AudioStreamId>>(sink, "startingMicrophoneStreams").isEmpty())
            assertTrue(ReflectionHelpers.getField<Map<AudioStreamId, MicrophoneUplink>>(sink, "microphoneUplinks").isEmpty())
        } finally {
            allowStartExit.countDown()
            sink.close()
        }
    }

    @Test fun microphoneUplinkCloseBeforeStartPermanentlyPreventsStart() {
        val uplink = MicrophoneUplink(config("speechrecognition"))
        uplink.close()

        assertFalse(uplink.start())
        assertFalse(uplink.start())
        assertEquals(0, RecorderBuilder.builtCount.get())
    }

    @Test fun microphoneUplinkCloseDuringEncoderSetupPreventsAudioRecordCreation() {
        val encoderClosed = AtomicBoolean(false)
        lateinit var uplink: MicrophoneUplink
        uplink = MicrophoneUplink(
            config = config("speechrecognition").copy(codec = AudioCodecKind.OPUS),
            opusEncoderFactory = {
                uplink.close()
                object : MicrophoneOpusEncoder {
                    override val implementation: String = "fake"
                    override val available: Boolean = true
                    override fun encode(pcm: ByteArray): List<ByteArray> = emptyList()
                    override fun close() {
                        encoderClosed.set(true)
                    }
                }
            },
        )
        try {
            assertFalse(uplink.start())
            assertTrue("encoder must be closed on aborted start", encoderClosed.get())
            assertEquals("AudioRecord must not be created after close", 0, RecorderBuilder.builtCount.get())
        } finally {
            uplink.close()
        }
    }

    private fun config(audioType: String) = MicrophoneConfig(
        audioType = audioType,
        sampleRate = 16_000,
        channels = 1,
        payloadType = 100,
        frameMillis = 20,
        host = InetAddress.getLoopbackAddress(),
        port = 9,
        key = ByteArray(32),
    )

    @Implements(AudioRecord.Builder::class)
    class RecorderBuilder {
        @RealObject private lateinit var builder: AudioRecord.Builder

        @Implementation fun build(): AudioRecord {
            val attributes = ReflectionHelpers.getField<AudioAttributes>(builder, "mAttributes")
            val source = ReflectionHelpers.callInstanceMethod<Int>(attributes, "getCapturePreset")
            builtCount.incrementAndGet()
            return TrackingAudioRecord(
                source = source,
                onStartRecording = { onStartRecording() },
                onRelease = { onRelease() },
            )
        }

        companion object {
            val builtCount = AtomicInteger(0)
            var onStartRecording: () -> Unit = {}
            var onRelease: () -> Unit = {}

            fun reset() {
                builtCount.set(0)
                onStartRecording = {}
                onRelease = {}
            }
        }
    }

    private class TrackingAudioRecord(
        source: Int,
        private val onStartRecording: () -> Unit,
        private val onRelease: () -> Unit,
    ) : AudioRecord(
        source,
        16_000,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        4096,
    ) {
        private val released = AtomicBoolean(false)

        override fun startRecording() {
            onStartRecording()
            super.startRecording()
        }

        override fun release() {
            if (released.compareAndSet(false, true)) {
                onRelease()
            }
            super.release()
        }
    }
}
