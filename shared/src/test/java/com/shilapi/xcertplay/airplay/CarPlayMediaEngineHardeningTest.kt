package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayMediaEngineHardeningTest {
    @Test
    fun onDownlinkMicrophoneStartIsOffloadedOffAudioRxThread() {
        val micStartEntered = CountDownLatch(1)
        val allowMicStartFinish = CountDownLatch(1)
        val micStartThread = AtomicReference<String?>()
        val rtpCount = AtomicInteger(0)
        val secondRtpReceived = CountDownLatch(1)

        val sink = object : MediaSink {
            override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
                if (rtpCount.incrementAndGet() >= 2) {
                    secondRtpReceived.countDown()
                }
            }

            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
                micStartThread.set(Thread.currentThread().name)
                micStartEntered.countDown()
                assertTrue(allowMicStartFinish.await(3, TimeUnit.SECONDS))
            }
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val sharedSecret = ByteArray(32) { 5 }
        val session = testSession(sharedSecret)
        val sender = DatagramSocket()
        try {
            val setup = mapOf(
                "type" to 100L,
                "audioType" to "telephony",
                "audioFormat" to 0x800L,
                "dataPort" to 5000L,
                "streamConnectionID" to 123L,
            )
            val response = engine.onAudio(session, 100, setup)!!
            val dataPort = (response["dataPort"] as Number).toInt()
            val outputKey = AirPlayCrypto.hkdfSha512(
                sharedSecret,
                "DataStream-Salt123".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
                32,
            )
            val counters = MicrophoneCounters()
            val pkt1 = MicrophonePacketizer.sealPacket(outputKey, 96, counters, ByteArray(32), 320)
            val pkt2 = MicrophonePacketizer.sealPacket(outputKey, 96, counters, ByteArray(32), 320)
            val target = InetAddress.getLoopbackAddress()

            sender.send(DatagramPacket(pkt1, pkt1.size, target, dataPort))
            assertTrue("onMicrophoneStarted should start on microphoneScheduler", micStartEntered.await(2, TimeUnit.SECONDS))
            assertEquals("carplay-mic-start", micStartThread.get())

            // While onMicrophoneStarted is blocked, airplay-audio-rx must continue receiving RTP packets.
            sender.send(DatagramPacket(pkt2, pkt2.size, target, dataPort))
            assertTrue("airplay-audio-rx must not stall while mic starts", secondRtpReceived.await(2, TimeUnit.SECONDS))

            allowMicStartFinish.countDown()
        } finally {
            allowMicStartFinish.countDown()
            sender.close()
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun onTeardownClosesStreamBeforeCallingSinkStopCallbacks() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sink = object : MediaSink {
            override fun onMicrophoneStopped(id: AudioStreamId) {
                events += "micStop:${id.type}:${id.audioType}"
            }

            override fun onAudioStopped(id: AudioStreamId) {
                events += "audioStop:${id.type}:${id.audioType}"
            }
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val session = testSession(ByteArray(32) { 5 })
        try {
            val setup = mapOf(
                "type" to 100L,
                "audioType" to "speechrecognition",
                "audioFormat" to 0x800L,
                "dataPort" to 5000L,
                "streamConnectionID" to 456L,
            )
            engine.onAudio(session, 100, setup)
            val key = CarPlayMediaEngine.StreamKey(session, 100, "speechrecognition")
            @Suppress("UNCHECKED_CAST")
            val streams = CarPlayMediaEngine::class.java.getDeclaredField("streams")
                .apply { isAccessible = true }
                .get(engine) as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>
            streams.put(key, Closeable { events += "closeStream:100:speechrecognition" })?.close()
            events.clear()

            engine.onTeardown(session, 100)

            val closeIdx = events.indexOf("closeStream:100:speechrecognition")
            val micStopIdx = events.indexOf("micStop:100:speechrecognition")
            val audioStopIdx = events.indexOf("audioStop:100:speechrecognition")
            assertTrue("expected stream close before micStop in $events", closeIdx in 0 until micStopIdx)
            assertTrue("expected micStop before audioStop in $events", micStopIdx < audioStopIdx)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    private fun testSession(sharedSecret: ByteArray): AirPlaySession {
        val peerSocket = object : Socket() {
            override fun getRemoteSocketAddress(): SocketAddress =
                InetSocketAddress(InetAddress.getLoopbackAddress(), 7000)
        }
        val session = AirPlaySession(
            socket = peerSocket,
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0",
                main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = object : AirPlayMediaHandler {},
        )
        session.pairVerify.installVerifiedSecretForTest(sharedSecret)
        return session
    }
}
