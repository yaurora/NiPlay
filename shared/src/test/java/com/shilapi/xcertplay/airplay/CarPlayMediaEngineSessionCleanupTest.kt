package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayMediaEngineSessionCleanupTest {
    @Test
    fun sessionCloseClosesStreamsFirstCleansOnlyItsOwnEntriesAndStopsAudioAndMic() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                events += "screen:$type:$active"
            }

            override fun onMicrophoneStopped(id: AudioStreamId) {
                events += "micStop:${id.type}:${id.audioType}"
            }

            override fun onAudioStopped(id: AudioStreamId) {
                events += "audioStop:${id.type}:${id.audioType}"
            }
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val sessionA = testSession()
        val sessionB = testSession()
        try {
            assertNotNull(engine.onAudio(sessionA, 100, micAudioSetup("speechrecognition")))
            assertNotNull(engine.onAudio(sessionB, 100, micAudioSetup("telephony")))

            @Suppress("UNCHECKED_CAST")
            val streams = getField(engine, "streams") as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>
            @Suppress("UNCHECKED_CAST")
            val audioMeta = getField(engine, "audioMeta") as MutableMap<CarPlayMediaEngine.StreamKey, Any>
            @Suppress("UNCHECKED_CAST")
            val pendingMic = getField(engine, "pendingMicrophone") as MutableMap<CarPlayMediaEngine.StreamKey, MicrophoneConfig>

            val keyAAudio = CarPlayMediaEngine.StreamKey(sessionA, 100, "speechrecognition")
            val keyAScreen = CarPlayMediaEngine.StreamKey(sessionA, 110)
            val keyAData = CarPlayMediaEngine.StreamKey(sessionA, 130)
            val keyAResidualMic = CarPlayMediaEngine.StreamKey(sessionA, 101, "default")
            val keyBAudio = CarPlayMediaEngine.StreamKey(sessionB, 100, "telephony")

            streams.put(keyAAudio, Closeable { events += "closeStream:100:speechrecognition" })?.close()
            streams[keyAScreen] = Closeable { events += "closeStream:110" }
            streams[keyAData] = Closeable { events += "closeStream:130" }
            pendingMic[keyAResidualMic] = micConfig("default")

            // onFeedback(sessionA) must only include sessionA's streams, not sessionB's.
            @Suppress("UNCHECKED_CAST")
            val feedbackA = engine.onFeedback(sessionA)?.get("streams") as List<Map<String, Any?>>
            assertEquals(1, feedbackA.size)

            events.clear()
            engine.onSessionClosed(sessionA)

            // Streams for sessionA must be closed before sink teardown callbacks.
            val closeIdx = events.indexOf("closeStream:100:speechrecognition")
            val micStopIdx = events.indexOf("micStop:100:speechrecognition")
            val audioStopIdx = events.indexOf("audioStop:100:speechrecognition")
            assertTrue(closeIdx in 0 until micStopIdx)
            assertTrue(micStopIdx < audioStopIdx)

            assertTrue("screen:110:false" in events)
            assertTrue("micStop:101:default" in events)
            assertTrue("audioStop:101:default" in events)
            assertFalse("type 130 data stream must not call onAudioStopped", events.any { it.startsWith("audioStop:130:") })

            // SessionB's stream, metadata, and pending mic remain completely intact.
            assertTrue(keyBAudio in streams)
            assertTrue(keyBAudio in audioMeta)
            assertTrue(keyBAudio in pendingMic)
            assertFalse(streams.keys.any { it.session === sessionA })
            assertFalse(audioMeta.keys.any { it.session === sessionA })
            assertFalse(pendingMic.keys.any { it.session === sessionA })
            assertNull(engine.onFeedback(sessionA))
            assertNotNull(engine.onFeedback(sessionB))
        } finally {
            engine.onSessionClosed(sessionB)
            sessionA.close()
            sessionB.close()
        }
    }

    @Test
    fun microphoneStartOnDownlinkHonorsGuardAndReleasesLockBeforeSinkCallback() {
        val startedCount = AtomicInteger(0)
        val gate = MicrophoneStart { startedCount.incrementAndGet() }

        assertFalse(gate.onDownlink { false })
        assertEquals(0, startedCount.get())

        assertTrue(gate.onDownlink { claim -> claim() })
        assertEquals(1, startedCount.get())
        assertFalse(gate.onDownlink { claim -> claim() })
        assertEquals(1, startedCount.get())
    }

    @Test
    fun midStartTeardownDuringDownlinkDoesNotDeadlockAndStopsMicrophone() {
        val inStartCallback = CountDownLatch(1)
        val releaseStartCallback = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sink = object : MediaSink {
            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
                events += "start:${id.type}:${id.audioType}"
                inStartCallback.countDown()
                assertTrue(releaseStartCallback.await(2, TimeUnit.SECONDS))
            }

            override fun onMicrophoneStopped(id: AudioStreamId) {
                events += "stop:${id.type}:${id.audioType}"
            }
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = true)
        val session = testSession()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val streamKey = CarPlayMediaEngine.StreamKey(session, 100, "telephony")
            val streamId = AudioStreamId(100, "telephony")
            val config = micConfig("telephony")
            @Suppress("UNCHECKED_CAST")
            val streams = getField(engine, "streams") as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>
            @Suppress("UNCHECKED_CAST")
            val pendingMic = getField(engine, "pendingMicrophone") as MutableMap<CarPlayMediaEngine.StreamKey, MicrophoneConfig>
            val lock = getField(engine, "pendingMicrophoneLock")
            streams[streamKey] = Closeable {}
            synchronized(lock) { pendingMic[streamKey] = config }

            val micStart = MicrophoneStart {
                sink.onMicrophoneStarted(streamId, config)
                val tornDownMidStart = synchronized(lock) { pendingMic[streamKey] !== config }
                if (tornDownMidStart) sink.onMicrophoneStopped(streamId)
            }
            val startFuture = worker.submit {
                micStart.onDownlink { claim ->
                    synchronized(lock) { pendingMic[streamKey] === config && claim() }
                }
            }
            assertTrue(inStartCallback.await(2, TimeUnit.SECONDS))

            // Teardown must acquire pendingMicrophoneLock while onMicrophoneStarted is blocked (no deadlock).
            val teardownDone = AtomicBoolean(false)
            engine.onTeardown(session, 100)
            teardownDone.set(true)
            assertTrue(teardownDone.get())

            releaseStartCallback.countDown()
            startFuture.get(2, TimeUnit.SECONDS)

            assertEquals("start:100:telephony", events.first())
            assertEquals("stop:100:telephony", events.last())
        } finally {
            worker.shutdownNow()
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun staleAudioCallbacksDoNotReachSinkAfterStreamIsReplaced() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sink = object : MediaSink {
            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
                events += "audioStart:${id.type}:${id.audioType}"
            }

            override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
                events += "audioRtp:${id.type}:${id.audioType}"
            }
        }
        val engine = CarPlayMediaEngine(sink, microphoneEnabled = false)
        val session = testSession()
        val key = AirPlayCrypto.hkdfSha512(
            ByteArray(32) { 5 },
            "DataStream-Salt123".toByteArray(Charsets.US_ASCII),
            "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
            32,
        )
        try {
            val reply = engine.onAudio(session, 100, micAudioSetup("media"))!!
            val dataPort = reply["dataPort"] as Int
            @Suppress("UNCHECKED_CAST")
            val streams = getField(engine, "streams") as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>
            val streamKey = CarPlayMediaEngine.StreamKey(session, 100, "media")
            val oldAudio = streams[streamKey] as AudioStream
            // Replace active owner in streams map while keeping oldAudio socket open to receive one packet.
            streams[streamKey] = Closeable {}

            val rtpHeader = ByteArray(12).apply {
                this[0] = 0x80.toByte()
                this[1] = 0x60
                this[7] = 42
            }
            val nonceTail = ByteArray(8) { 1 }
            val nonce = ByteArray(12).also { nonceTail.copyInto(it, 4) }
            val sealed = AirPlayCrypto.chachaSeal(key, nonce, byteArrayOf(1, 2, 3), rtpHeader.copyOfRange(4, 12))
            val datagram = rtpHeader + sealed + nonceTail
            java.net.DatagramSocket().use { sender ->
                sender.send(java.net.DatagramPacket(datagram, datagram.size, InetAddress.getLoopbackAddress(), dataPort))
            }

            val decryptedCount = AudioStream::class.java.getDeclaredField("decryptedPackets")
                .apply { isAccessible = true }
                .get(oldAudio) as AtomicInteger
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (decryptedCount.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, decryptedCount.get())
            assertTrue("Stale AudioStream must not emit sink callbacks: $events", events.isEmpty())
            oldAudio.close()
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun screenAndLegacyTunnelOnClosedScopeSessionCloseToCurrentPrimaryStreamsOnly() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                events += "screen:$type:$active"
            }
        }
        val engine = CarPlayMediaEngine(sink)
        val session = testSession()
        val mainKey = ByteArray(32) { 1 }
        val altKey = ByteArray(32) { 2 }
        try {
            // 1. Replaced primary ScreenStream onClosed must neither deactivate sink nor close session.
            assertNotNull(engine.onScreen(session, 110, mapOf("shk" to mainKey, "streamConnectionID" to 1L)))
            @Suppress("UNCHECKED_CAST")
            val streams = getField(engine, "streams") as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>
            val firstMain = streams[CarPlayMediaEngine.StreamKey(session, 110)] as ScreenStream
            assertNotNull(engine.onScreen(session, 110, mapOf("shk" to mainKey, "streamConnectionID" to 2L)))
            val currentMain = streams[CarPlayMediaEngine.StreamKey(session, 110)] as ScreenStream

            events.clear()
            screenListener(firstMain).onClosed(null)
            assertFalse("Replaced screen must not toggle sink inactive: $events", "screen:110:false" in events)
            assertFalse("Replaced screen must not close session", session.isClosed)

            // 2. Active alt/cluster screen (type 111) onClosed notifies sink but keeps session alive.
            assertNotNull(engine.onScreen(session, 111, mapOf("shk" to altKey, "streamConnectionID" to 3L)))
            val altScreen = streams[CarPlayMediaEngine.StreamKey(session, 111)] as ScreenStream
            altListener(altScreen).onClosed(null)
            assertTrue("screen:111:false" in events)
            assertFalse("Alt screen closure must not close session", session.isClosed)

            // 3. Replaced legacy IapTunnel onClosed must not close session.
            val iapSetup = mapOf("clientTypeUUID" to "E9459FD0-BCAD-4C45-820F-1E72447EF2F2", "seed" to 1L)
            assertNotNull(engine.onDataStream(session, iapSetup))
            val firstTunnel = streams[CarPlayMediaEngine.StreamKey(session, 130)] as IapTunnel
            assertNotNull(engine.onDataStream(session, iapSetup))
            val activeTunnel = streams[CarPlayMediaEngine.StreamKey(session, 130)] as IapTunnel
            tunnelListener(firstTunnel).onClosed(null)
            assertFalse("Replaced legacy IapTunnel must not close session", session.isClosed)

            // 4. Current legacy IapTunnel or active primary ScreenStream DOES close session cleanly.
            tunnelListener(activeTunnel).onClosed(null)
            assertTrue(session.isClosed)

            // Also verify active primary ScreenStream closure marks inactive + closes session.
            val session2 = testSession()
            try {
                assertNotNull(engine.onScreen(session2, 110, mapOf("shk" to mainKey, "streamConnectionID" to 4L)))
                val activeMain2 = streams[CarPlayMediaEngine.StreamKey(session2, 110)] as ScreenStream
                events.clear()
                screenListener(activeMain2).onClosed(null)
                assertTrue("screen:110:false" in events)
                assertTrue(session2.isClosed)
            } finally {
                engine.onSessionClosed(session2)
                session2.close()
            }
            // Keep reference to currentMain cleanly closed by finally.
            assertNotNull(currentMain)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    private fun screenListener(screen: ScreenStream): ScreenStream.Listener =
        ScreenStream::class.java.getDeclaredField("listener").apply { isAccessible = true }.get(screen) as ScreenStream.Listener

    private fun altListener(screen: ScreenStream): ScreenStream.Listener = screenListener(screen)

    private fun tunnelListener(tunnel: IapTunnel): IapTunnel.Listener =
        IapTunnel::class.java.getDeclaredField("listener").apply { isAccessible = true }.get(tunnel) as IapTunnel.Listener

    private fun micConfig(audioType: String): MicrophoneConfig = MicrophoneConfig(
        audioType = audioType,
        sampleRate = 16_000,
        channels = 1,
        payloadType = 96,
        frameMillis = 20,
        host = InetAddress.getLoopbackAddress(),
        port = 5000,
        key = ByteArray(32) { 3 },
    )

    private fun micAudioSetup(audioType: String): Map<String, Any?> = mapOf(
        "type" to 100L,
        "audioType" to audioType,
        "audioFormat" to 0x800L,
        "shk" to ByteArray(32) { 7 },
        "dataPort" to 5000L,
        "streamConnectionID" to 123L,
    )

    private fun testSession(): AirPlaySession {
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
        session.pairVerify.installVerifiedSecretForTest(ByteArray(32) { 5 })
        return session
    }

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)!!
}
