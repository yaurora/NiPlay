package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Ticket04UnifiedRecoveryTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        identityDirectory = File.createTempFile("mfi-t04-", "").apply {
            delete()
            mkdirs()
        }
        File(identityDirectory, "certificate.p7b").writeBytes(byteArrayOf(1, 2, 3))
        File(identityDirectory, "identity.pk8").writeBytes(byteArrayOf(4, 5, 6))
    }

    @After
    fun tearDown() {
        identityDirectory.deleteRecursively()
    }

    private class RecordingBluetoothAudio : HsaeBluetoothAudio(
        bridgeProvider = { error("unused") },
        onStatus = {},
        executor = Executor { it.run() },
    ) {
        val restoreArgs = mutableListOf<Boolean>()
        override fun suppressForCarPlay(reason: String) = Unit
        override fun restoreAfterCarPlay() = restoreAfterCarPlay(true)
        override fun restoreAfterCarPlay(restoreHfp: Boolean) {
            restoreArgs += restoreHfp
        }
        override fun close(restoreHfp: Boolean) = Unit
    }

    @Test
    fun wirelessRecoveryDelegatesToControllerWithoutSessionTimerAndRestoresHfpOnlyOnTerminalFailure() {
        val btAudio = RecordingBluetoothAudio()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var willRecover = true
        val controller = mock(CarPlayController::class.java)
        `when`(controller.willRecoverWirelessAutomatically()).thenAnswer { willRecover }
        lateinit var runtimeConfig: CarPlayRuntimeConfig
        lateinit var listener: AirPlaySessionListener
        lateinit var reporter: (CarPlayStatus) -> Unit

        val session = Ntda3CarPlaySession(
            context = RuntimeEnvironment.getApplication(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { runtime, _, _, _, sListener, _, onStatus ->
                runtimeConfig = runtime
                listener = sListener
                reporter = onStatus
                controller
            },
            scheduleRecovery = { delay, action -> scheduled += delay to action },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createBluetoothAudio = { _, _ -> btAudio },
            ),
            hotspotBackends = listOf(object : HotspotBackend {
                override fun start(): Boolean = false
                override fun prepareWifiDirect(): Boolean = true
                override fun readCredentials() = null
            }),
        )

        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        assertTrue(session.awaitVendorSeamsForTest(3_000L))
        assertTrue(runtimeConfig.automaticWirelessRecoveryEnabled)

        val airPlay = mock(AirPlaySession::class.java)
        listener.onSessionActive(airPlay)
        listener.onSessionEnded(airPlay)
        assertTrue("wireless must not schedule a second session-layer timer", scheduled.isEmpty())
        assertEquals(listOf(false), btAudio.restoreArgs)

        // Terminal failure emitted once controller budget is exhausted restores HFP.
        willRecover = false
        reporter(CarPlayStatus.Failed("Wireless CarPlay automatic restart limit reached"))
        assertTrue(scheduled.isEmpty())
        assertEquals(listOf(false, true), btAudio.restoreArgs)

        session.close()
    }
}
