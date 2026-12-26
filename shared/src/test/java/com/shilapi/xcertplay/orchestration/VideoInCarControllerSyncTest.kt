package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.VideoInCar
import com.shilapi.xcertplay.airplay.VideoPlaybackAvailability
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.net.Socket
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class VideoInCarControllerSyncTest {

    @After
    fun tearDown() {
        VideoInCar.allowed = false
    }

    @Test
    fun onVideoPlaybackNegotiatedForwardsBeforeSessionActiveAndIgnoresStaleSessions() {
        val negotiated = Collections.synchronizedList(mutableListOf<Boolean>())
        val controller = newController()
        controller.videoListener = object : CarPlayVideoListener {
            override fun readParked(): Boolean? = true
            override fun onVideoAllowedChanged(allowed: Boolean) {}
            override fun onVideoMessage(streamId: Long, message: Map<String, Any?>) {}
            override fun onVideoUiRequested() {}
            override fun onVideoNegotiated(value: Boolean) { negotiated += value }
            override fun onVideoSessionEnded() {}
        }
        val listener = controller.javaClass.getDeclaredField("sessionListener")
            .apply { isAccessible = true }.get(controller) as AirPlaySessionListener
        val current = newSession()
        val stale = newSession()
        try {
            // SETUP fires before RECORD (activeSession == null): must still forward.
            listener.onVideoPlaybackNegotiated(current, true)
            assertEquals(listOf(true), negotiated)

            // Once activeSession is bound to current, stale sessions are ignored.
            controller.javaClass.getDeclaredField("activeSession").apply { isAccessible = true }.set(controller, current)
            listener.onVideoPlaybackNegotiated(stale, false)
            assertEquals(listOf(true), negotiated)

            // Closed sessions are ignored.
            current.close()
            listener.onVideoPlaybackNegotiated(current, false)
            assertEquals(listOf(true), negotiated)
        } finally {
            stale.close()
            current.close()
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun onSessionActivePublishesActiveSessionBeforeSyncingVideoPlaybackAllowed() {
        val controller = newController()
        controller.videoListener = object : CarPlayVideoListener {
            override fun readParked(): Boolean? = true
            override fun onVideoAllowedChanged(allowed: Boolean) {}
            override fun onVideoMessage(streamId: Long, message: Map<String, Any?>) {}
            override fun onVideoUiRequested() {}
            override fun onVideoSessionEnded() {}
        }
        val listener = controller.javaClass.getDeclaredField("sessionListener")
            .apply { isAccessible = true }.get(controller) as AirPlaySessionListener
        val session = newSession()
        val observedActiveDuringSend = mutableListOf<AirPlaySession?>()
        val observedAllowed = mutableListOf<Boolean>()
        val activeField = controller.javaClass.getDeclaredField("activeSession").apply { isAccessible = true }
        val availabilityField = AirPlaySession::class.java.getDeclaredField("videoPlaybackAvailability")
            .apply { isAccessible = true }
        val spyAvailability = VideoPlaybackAvailability { allowed ->
            observedActiveDuringSend += activeField.get(controller) as AirPlaySession?
            observedAllowed += allowed
            true
        }
        spyAvailability.setFeatureEnabled(true)
        spyAvailability.setEventReady(true)
        availabilityField.set(session, spyAvailability)

        try {
            VideoInCar.allowed = true
            listener.onSessionActive(session)

            assertEquals(listOf(true), observedAllowed)
            assertEquals(1, observedActiveDuringSend.size)
            assertSame("activeSession must be published before setVideoPlaybackAllowed runs",
                session, observedActiveDuringSend.single())
        } finally {
            session.close()
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun newController() = CarPlayController(
        RuntimeEnvironment.getApplication(),
        CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.WIRED,
            identification = Iap2IdentificationConfig(
                name = "test",
                modelIdentifier = "test",
                manufacturer = "test",
                serialNumber = "test",
                firmwareVersion = "1",
                hardwareVersion = "1",
                carPlayUsbInterfaceNumber = 3,
            ),
        ),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480), videoInCar = true),
        AirPlayIdentity.generate(),
        PairingStore(),
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
        {},
    )

    private fun newSession() = AirPlaySession(
        Socket(),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480), videoInCar = true),
        AirPlayIdentity.generate(),
        PairingStore(),
        null,
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
    )
}
