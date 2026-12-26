package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerAudioClaimTest {
    @Test
    fun modesChangedStillClaimsMainAudioUpToBudgetAfterFallbackTimerFires() {
        val controller = controller()
        val sentCommands = CopyOnWriteArrayList<Map<String, Any?>>()
        val fallbackLatch = CountDownLatch(1)
        val session = mockSession { cmd ->
            sentCommands.add(cmd)
            fallbackLatch.countDown()
        }
        try {
            val listener = sessionListener(controller)
            listener.onSessionActive(session)
            assertTrue("600 ms fallback timer should claim mainAudio once", fallbackLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, sentCommands.size)

            repeat(4) {
                listener.onCommand(session, "modesChanged", phoneOwnedAudioModes())
                drainExecutor(controller)
            }

            // 1 from fallback timer + up to 3 from modesChanged
            assertEquals(4, sentCommands.size)
            assertEquals(AirPlayInfoPlist.takeAudioModeCommand(), sentCommands.last())
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun modesChangedClaimPreventsDuplicateFallbackClaim() {
        val controller = controller()
        val sentCommands = CopyOnWriteArrayList<Map<String, Any?>>()
        val session = mockSession { cmd -> sentCommands.add(cmd) }
        try {
            val listener = sessionListener(controller)
            listener.onSessionActive(session)
            listener.onCommand(session, "modesChanged", phoneOwnedAudioModes())
            drainExecutor(controller)
            Thread.sleep(750)
            drainExecutor(controller)

            assertEquals(1, sentCommands.size)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun phoneOwnedAudioModes(): Map<String, Any?> = mapOf(
        "resources" to listOf(
            mapOf("resourceID" to 1, "entity" to 1),
            mapOf("resourceID" to 2, "entity" to 2),
        ),
    )

    private fun mockSession(onSend: (Map<String, Any?>) -> Unit): AirPlaySession {
        val session = mock(AirPlaySession::class.java)
        `when`(session.isClosed).thenReturn(false)
        `when`(session.hasMainAudioSetup()).thenReturn(false)
        `when`(session.sendCommand(anyMap())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            onSend(invocation.arguments[0] as Map<String, Any?>)
            true
        }
        return session
    }

    private fun sessionListener(controller: CarPlayController): AirPlaySessionListener =
        controller.javaClass.getDeclaredField("sessionListener")
            .apply { isAccessible = true }
            .get(controller) as AirPlaySessionListener

    private fun drainExecutor(controller: CarPlayController) {
        for (fieldName in listOf("executor", "audioClaimExecutor")) {
            val executor = controller.javaClass.getDeclaredField(fieldName)
                .apply { isAccessible = true }
                .get(controller) as ExecutorService
            executor.submit { }.get(2, TimeUnit.SECONDS)
        }
    }

    private fun controller(): CarPlayController = CarPlayController(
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
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity.generate(),
        PairingStore(),
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
        {},
    )
}
