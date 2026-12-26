package com.shilapi.xcertplay.orchestration

import android.content.Intent
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerHostUiRequestTest {
    @Test
    fun defaultLaunchesSystemHomeAndNotifiesListener() {
        val app = RuntimeEnvironment.getApplication()
        val hostUiSessions = mutableListOf<AirPlaySession>()
        val debugLogs = mutableListOf<String>()
        val controller = newController(
            launchSystemHomeOnHostUiRequest = true,
            listener = object : AirPlaySessionListener {
                override fun onHostUiRequested(session: AirPlaySession) {
                    hostUiSessions += session
                }

                override fun onDebugLog(message: String) {
                    debugLogs += message
                }
            },
        )
        val session = mock(AirPlaySession::class.java)
        try {
            sessionListener(controller).onHostUiRequested(session)

            val started = shadowOf(app).nextStartedActivity
            assertNotNull("Default host UI request should launch CATEGORY_HOME", started)
            assertEquals(Intent.ACTION_MAIN, started.action)
            assertTrue(started.hasCategory(Intent.CATEGORY_HOME))
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
            assertEquals(1, hostUiSessions.size)
            assertSame(session, hostUiSessions.single())
            assertTrue(debugLogs.any { it.contains("opening the head-unit home screen") })
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun disabledHomeLaunchDelegatesToListenerWithoutStartingHomeActivity() {
        val app = RuntimeEnvironment.getApplication()
        val hostUiSessions = mutableListOf<AirPlaySession>()
        val debugLogs = mutableListOf<String>()
        val controller = newController(
            launchSystemHomeOnHostUiRequest = false,
            listener = object : AirPlaySessionListener {
                override fun onHostUiRequested(session: AirPlaySession) {
                    hostUiSessions += session
                }

                override fun onDebugLog(message: String) {
                    debugLogs += message
                }
            },
        )
        val session = mock(AirPlaySession::class.java)
        try {
            sessionListener(controller).onHostUiRequested(session)

            assertNull(
                "Disabled launchSystemHomeOnHostUiRequest must not start CATEGORY_HOME",
                shadowOf(app).nextStartedActivity,
            )
            assertEquals(1, hostUiSessions.size)
            assertSame(session, hostUiSessions.single())
            assertTrue(debugLogs.any { it.contains("delegating to listener") })
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun newController(
        launchSystemHomeOnHostUiRequest: Boolean,
        listener: AirPlaySessionListener,
    ): CarPlayController = CarPlayController(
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
            launchSystemHomeOnHostUiRequest = launchSystemHomeOnHostUiRequest,
        ),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity.generate(),
        PairingStore(),
        listener,
        object : AirPlayMediaHandler {},
        {},
    )

    private fun sessionListener(controller: CarPlayController): AirPlaySessionListener =
        controller.javaClass.getDeclaredField("sessionListener")
            .apply { isAccessible = true }
            .get(controller) as AirPlaySessionListener
}
