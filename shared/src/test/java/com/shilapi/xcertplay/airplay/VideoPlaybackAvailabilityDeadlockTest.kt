package com.shilapi.xcertplay.airplay

import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class VideoPlaybackAvailabilityDeadlockTest {
    @Test
    fun concurrentDesiredChangesAndFailingEventWritesDoNotDeadlock() {
        val sendEntered = CountDownLatch(1)
        val allowSendReturn = CountDownLatch(1)
        val sentValues = Collections.synchronizedList(mutableListOf<Boolean>())
        lateinit var availability: VideoPlaybackAvailability
        availability = VideoPlaybackAvailability { allowed ->
            sentValues += allowed
            if (sentValues.size == 1) {
                sendEntered.countDown()
                allowSendReturn.await(2, TimeUnit.SECONDS)
            }
            true
        }
        availability.setFeatureEnabled(true)
        availability.setEventReady(true)

        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit { availability.setDesired(true) }
            assertTrue(sendEntered.await(2, TimeUnit.SECONDS))

            // While send(true) is in flight outside lock, updating desired + eventReady must never block.
            val second = pool.submit {
                availability.setDesired(false)
            }
            second.get(1, TimeUnit.SECONDS)

            allowSendReturn.countDown()
            first.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(true, false), sentValues)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun failingSendCommandCallsCloseOutsideEventWriteLockAndBreaksTeardownAbBaCycle() {
        val writeFailed = AtomicBoolean(false)
        val failingOut = object : OutputStream() {
            override fun write(b: Int) = throw IOException("broken pipe")
            override fun write(b: ByteArray, off: Int, len: Int) {
                writeFailed.set(true)
                throw IOException("broken pipe")
            }
        }
        val socket = object : Socket() {
            override fun getOutputStream(): OutputStream = failingOut
        }
        val session = AirPlaySession(
            socket = socket,
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0",
                main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
                videoInCar = true,
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = object : AirPlayMediaHandler {},
        )
        AirPlaySession::class.java.getDeclaredField("eventSocket").apply { isAccessible = true }.set(session, socket)
        AirPlaySession::class.java.getDeclaredField("eventCipher")
            .apply { isAccessible = true }
            .set(session, ControlCipher(ByteArray(32) { 1 }, ByteArray(32) { 2 }))
        val availability = AirPlaySession::class.java.getDeclaredField("videoPlaybackAvailability")
            .apply { isAccessible = true }
            .get(session) as VideoPlaybackAvailability
        availability.setFeatureEnabled(true)
        availability.setEventReady(true)

        val pool = Executors.newFixedThreadPool(3)
        try {
            val futures = (0 until 20).map { i ->
                pool.submit {
                    if (i % 2 == 0) {
                        session.setVideoPlaybackAllowed(i % 4 == 0)
                    } else {
                        session.sendCommand(mapOf("type" to "test"))
                    }
                }
            }
            futures.forEach { it.get(3, TimeUnit.SECONDS) }
            assertTrue(writeFailed.get())
            assertTrue(session.isClosed)
        } finally {
            session.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun setupNotifiesVideoPlaybackNegotiatedOnlyForSessionSetup() {
        val negotiatedEvents = Collections.synchronizedList(mutableListOf<Boolean>())
        fun newSession(): AirPlaySession = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "366.0",
                main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
                videoInCar = true,
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {
                override fun onVideoPlaybackNegotiated(session: AirPlaySession, negotiated: Boolean) {
                    negotiatedEvents += negotiated
                }
            },
            media = object : AirPlayMediaHandler {},
        )
        val handleSetup = AirPlaySession::class.java.getDeclaredMethod("handleSetup", RtspMessage.Request::class.java)
            .apply { isAccessible = true }

        val sessionWithVideo = newSession()
        try {
            // Session SETUP proposing videoPlayback -> negotiated = true.
            val withVideo = RtspMessage.Request(
                "SETUP",
                "rtsp://test/1",
                "RTSP/1.0",
                emptyMap(),
                BplistCodec.encode(mapOf("features" to listOf("iAPChannel", VideoInCar.FEATURE))),
            )
            handleSetup.invoke(sessionWithVideo, withVideo)
            assertEquals(listOf(true), negotiatedEvents)

            // Stream SETUP (contains "streams", no "features") must NOT clobber or re-fire negotiation.
            val streamSetup = RtspMessage.Request(
                "SETUP",
                "rtsp://test/1",
                "RTSP/1.0",
                emptyMap(),
                BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 110L)))),
            )
            handleSetup.invoke(sessionWithVideo, streamSetup)
            assertEquals(listOf(true), negotiatedEvents)
        } finally {
            sessionWithVideo.close()
        }

        val sessionWithoutVideo = newSession()
        try {
            // Session SETUP without videoPlayback -> negotiated = false.
            val withoutVideo = RtspMessage.Request(
                "SETUP",
                "rtsp://test/1",
                "RTSP/1.0",
                emptyMap(),
                BplistCodec.encode(mapOf("features" to listOf("iAPChannel"))),
            )
            handleSetup.invoke(sessionWithoutVideo, withoutVideo)
            assertEquals(listOf(true, false), negotiatedEvents)
        } finally {
            sessionWithoutVideo.close()
        }
    }
}
