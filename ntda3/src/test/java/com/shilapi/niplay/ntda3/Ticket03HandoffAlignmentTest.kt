package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Ticket03HandoffAlignmentTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        identityDirectory = File.createTempFile("mfi-t03-", "").apply {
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

    private enum class FakeApp { RADIO, USB_MUSIC }

    private class FakeSourceApi {
        @Suppress("unused")
        fun getCurrentSource(): FakeApp = FakeApp.RADIO
    }

    private class RecordingBluetoothAudio : HsaeBluetoothAudio(
        bridgeProvider = { error("unused in RecordingBluetoothAudio") },
        onStatus = {},
        executor = java.util.concurrent.Executor { it.run() },
    ) {
        val suppressReasons = mutableListOf<String>()
        override fun suppressForCarPlay(reason: String) {
            suppressReasons += reason
        }
        override fun restoreAfterCarPlay(restoreHfp: Boolean) = Unit
        override fun close(restoreHfp: Boolean) = Unit
    }

    private class RecordingAudioSource : HsaeAudioSource(FakeSourceApi::class.java, FakeApp::class.java, {}) {
        var switchCalls = 0
        override fun switchToAndroidAudio(): Boolean {
            switchCalls++
            return true
        }
        override fun releaseAndroidAudio(): Boolean = true
    }

    private fun startWirelessSession(
        btAudio: RecordingBluetoothAudio,
        audioSource: RecordingAudioSource,
        observed: MutableList<CarPlayStatus>,
        diagnostics: MutableList<String> = mutableListOf(),
    ): Triple<Ntda3CarPlaySession, AirPlaySessionListener, (CarPlayStatus) -> Unit> {
        lateinit var listener: AirPlaySessionListener
        lateinit var reporter: (CarPlayStatus) -> Unit
        val session = Ntda3CarPlaySession(
            context = RuntimeEnvironment.getApplication(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            onTransportDiagnostic = diagnostics::add,
            controllerFactory = { _, _, _, _, sListener, _, onStatus ->
                listener = sListener
                reporter = onStatus
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createAudioSource = { _, _ -> audioSource },
                createBluetoothAudio = { _, _ -> btAudio },
            ),
            hotspotBackends = listOf(object : HotspotBackend {
                override fun start(): Boolean = false
                override fun prepareWifiDirect(): Boolean = true
                override fun readCredentials() = null
            }),
            scheduleRecovery = { _, _ -> },
        )
        session.observeStatus(observed::add)
        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        assertTrue(session.awaitVendorSeamsForTest(3_000L))
        return Triple(session, listener, reporter)
    }

    @Test
    fun normalType130HandoffDefersWirelessActiveAndHfpDisconnectUntilConfirmed() {
        val btAudio = RecordingBluetoothAudio()
        val audioSource = RecordingAudioSource()
        val observed = mutableListOf<CarPlayStatus>()
        val (session, listener, reporter) = startWirelessSession(btAudio, audioSource, observed)

        listener.onSessionActive(mock(AirPlaySession::class.java))
        assertEquals(1, audioSource.switchCalls)
        assertTrue(btAudio.suppressReasons.isEmpty())
        assertTrue(observed.none { it == CarPlayStatus.WirelessActive })
        assertTrue(session.isSessionActiveOrConnecting)

        reporter(CarPlayStatus.WirelessActive)
        assertEquals(listOf("wireless-handoff-complete"), btAudio.suppressReasons)
        assertEquals(CarPlayStatus.WirelessActive, observed.last())
        session.close()
    }

    @Test
    fun explicitDisableBluetoothCommandSuppressesClassicBluetoothImmediately() {
        val btAudio = RecordingBluetoothAudio()
        val audioSource = RecordingAudioSource()
        val observed = mutableListOf<CarPlayStatus>()
        val (session, listener, _) = startWirelessSession(btAudio, audioSource, observed)

        listener.onCommand(mock(AirPlaySession::class.java), "disableBluetooth", emptyMap())
        assertEquals(listOf("command:disableBluetooth"), btAudio.suppressReasons)
        session.close()
    }

    @Test
    fun wirelessActiveFallbackSkipsHfpDisconnectIncludingTelephonyStart() {
        val btAudio = RecordingBluetoothAudio()
        val audioSource = RecordingAudioSource()
        val observed = mutableListOf<CarPlayStatus>()
        val diagnostics = mutableListOf<String>()
        val (session, listener, reporter) = startWirelessSession(btAudio, audioSource, observed, diagnostics)

        listener.onSessionActive(mock(AirPlaySession::class.java))
        reporter(CarPlayStatus.WirelessActiveFallback)
        session.onTelephonyAudioStarted()

        assertTrue(btAudio.suppressReasons.isEmpty())
        assertEquals(2, audioSource.switchCalls)
        assertTrue(diagnostics.any { it.contains("skipping HFP disconnect") })
        session.close()
    }

    @Test
    fun blackScreenHandoffTimeoutDoesNotSuppressHfp() {
        val btAudio = RecordingBluetoothAudio()
        val audioSource = RecordingAudioSource()
        val observed = mutableListOf<CarPlayStatus>()
        val (session, listener, reporter) = startWirelessSession(btAudio, audioSource, observed)

        listener.onSessionActive(mock(AirPlaySession::class.java))
        reporter(CarPlayStatus.Failed("Wireless CarPlay handoff timed out waiting for tunnel iAP2"))

        assertTrue(btAudio.suppressReasons.isEmpty())
        assertTrue(observed.none { it == CarPlayStatus.WirelessActive })
        session.close()
    }
}
