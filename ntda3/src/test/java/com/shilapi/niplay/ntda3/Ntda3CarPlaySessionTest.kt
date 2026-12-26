package com.shilapi.niplay.ntda3

import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import android.view.KeyEvent
import android.view.Surface
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.P2pResetRequiredException
import com.shilapi.xcertplay.network.WifiP2pChannels
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class Ntda3CarPlaySessionTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        identityDirectory = LocalMfiAuthenticationClient.directory(RuntimeEnvironment.getApplication())
        identityDirectory.mkdirs()
        airPlayPreferences().edit().clear().commit()
    }

    @After
    fun tearDown() {
        identityDirectory.deleteRecursively()
        airPlayPreferences().edit().clear().commit()
    }

    @Test
    fun emptyInstalledIdentityReportsTheRequiredDirectoryWithoutStarting() {
        val statuses = mutableListOf<String>()
        val session = Ntda3CarPlaySession(context(), statuses::add, {})

        session.start(800, 480)

        assertTrue(statuses.single().startsWith("Local MFi identity is invalid: "))
        assertTrue(statuses.single().contains(identityDirectory.absolutePath))
    }

    @Test
    fun missingPackagedIdentityReportsLocalizedErrorWithoutStartingController() {
        assertTrue(identityDirectory.deleteRecursively())
        assertTrue(context().assets.list("offline-mfi").isNullOrEmpty())
        val statuses = mutableListOf<String>()
        val controller = mock(CarPlayController::class.java)
        var controllerCreated = false
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            controllerFactory = { _, _, _, _, _, _, _ ->
                controllerCreated = true
                controller
            })

        session.start(800, 480)

        assertEquals(context().getString(R.string.niplay_mfi_identity_missing_format,
            identityDirectory.absolutePath), statuses.single())
        assertFalse(controllerCreated)
        verify(controller, never()).start()
        assertFalse(identityDirectory.exists())
    }

    @Test
    fun invalidIdentityReportsWithoutStarting() {
        val statuses = mutableListOf<String>()
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { throw IllegalArgumentException("invalid identity") })

        session.start(800, 480)

        assertTrue(statuses.single().startsWith("Local MFi identity is invalid: "))
    }

    @Test
    fun wifiDirectBackendFailureDoesNotShowRawPrefixFirst() {
        val statuses = mutableListOf<String>()
        val backend = mock(HotspotBackend::class.java)
        doThrow(IllegalStateException("radio unavailable")).`when`(backend).prepareWifiDirect()
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { identityDirectory }, hotspotBackends = listOf(backend),
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) })

        session.start(800, 480, transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P)
        val failure = runCatching {
            session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        val rendered = Ntda3StatusText.forStatus(
            context(),
            CarPlayStatus.Failed(failure?.message.orEmpty()),
            CarPlayTransport.WIRELESS,
            WirelessHotspotMode.WIFI_P2P,
        )
        assertTrue(rendered.startsWith("Check Wi-Fi Direct"))
        assertTrue(rendered.contains("Technical detail: Wi-Fi Direct radio switch failed: radio unavailable"))
        session.close()
    }

    @Test
    fun transportErrorReportsLocalizedGuidanceBeforeRawDetail() {
        val mocks = startWithMockController(transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.EXISTING_WIFI)
        val observed = mutableListOf<CarPlayStatus>()
        mocks.session.observeStatus(observed::add)

        mocks.listener.onTransportError("AirPlay TCP timeout")

        assertTrue(mocks.statuses.last().startsWith("Check that the iPhone and head unit are on the same external Wi-Fi network."))
        assertTrue(mocks.statuses.last().endsWith("Technical detail: AirPlay TCP timeout"))
        assertEquals("AirPlay TCP timeout", (observed.last() as CarPlayStatus.Failed).message)
        mocks.session.close()
    }

    @Test
    fun hotspotBackendFailureDoesNotShowRawPrefixFirst() {
        val statuses = mutableListOf<String>()
        val backend = mock(HotspotBackend::class.java)
        doThrow(IllegalStateException("backend unavailable")).`when`(backend).start()
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { identityDirectory }, hotspotBackends = listOf(backend))

        session.start(800, 480, transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL)

        assertTrue(statuses.last().startsWith("Start the car hotspot"))
        assertTrue(statuses.last().contains("Technical detail: hotspot start failed: backend unavailable"))
    }

    @Test
    fun hotspotFallbackSuccessLogsDiagnosticWithoutShowingFailureStatus() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        val failingBackend = mock(HotspotBackend::class.java)
        doThrow(IllegalStateException("vendor unbound")).`when`(failingBackend).start()
        val workingBackend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials() = com.shilapi.xcertplay.network.CarHotspotSavedCredentials(
                "CarAP",
                "password",
                com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
            )
        }
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(
            context(),
            statuses::add,
            {},
            onTransportDiagnostic = diagnostics::add,
            installIdentity = { identityDirectory },
            hotspotBackends = listOf(failingBackend, workingBackend),
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            scheduleTurnRefresh = { _, _ -> },
        )

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
        )

        assertTrue("fallback diagnostic must be recorded: $diagnostics",
            diagnostics.any { it.contains("hotspot fallback:") && it.contains("vendor unbound") })
        assertTrue("successful fallback must not flash failure guidance on status: $statuses",
            statuses.none { it.contains("Start the car hotspot") || it.contains("vendor unbound") })
        verify(controller).start()
        session.close()
    }

    @Test
    fun defaultWifiP2pPreferredChannelIsFiveGigahertz() {
        var observedConfig: CarPlayRuntimeConfig? = null
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            controllerFactory = { runtime, _, _, _, _, _, _ ->
                observedConfig = runtime
                controller
            },
            scheduleTurnRefresh = { _, _ -> },
        )

        session.start(800, 480)

        assertEquals(WifiP2pChannels.AUTO_5_GHZ, observedConfig?.wifiP2pPreferredChannel)
        session.close()
    }

    @Test
    fun constructionAndAttachmentFailuresCloseOwnedResourcesAndReportGuidance() {
        for (stage in listOf("sink", "controller", "surface", "attach")) {
            val statuses = mutableListOf<String>()
            val sink = mock(AndroidMediaSink::class.java)
            val controller = mock(CarPlayController::class.java)
            val surface = mock(Surface::class.java)
            val session = Ntda3CarPlaySession(context(), statuses::add, {},
                installIdentity = { identityDirectory },
                sinkFactory = { _, _ ->
                    if (stage == "sink") throw IllegalStateException("$stage failed")
                    sink
                },
                controllerFactory = { _, _, _, _, listener, _, report ->
                    if (stage == "controller") throw IllegalStateException("$stage failed")
                    if (stage == "attach") doThrow(IllegalStateException("$stage failed"))
                        .`when`(controller).attachUi(listener, report)
                    controller
                },
                scheduleTurnRefresh = { _, _ -> })
            if (stage == "surface") {
                doThrow(IllegalStateException("$stage failed")).`when`(sink).setSurface(110, surface)
                session.attachSurface(surface)
            }

            session.start(800, 480)

            assertTrue("$stage: ${statuses.lastOrNull()}", statuses.last().startsWith("CarPlay could not start."))
            assertTrue(statuses.last().endsWith("Technical detail: $stage failed"))
            if (stage != "sink") verify(sink).close()
            if (stage == "surface" || stage == "attach") verify(controller).close()
            verify(controller, never()).start()
            assertFalse(session.isWiredControllerRunning)
        }
    }

    @Test
    fun closePreservesControllerFailureAndSuppressesSinkFailure() {
        val mocks = startWithMockController()
        val controllerFailure = IllegalStateException("controller close failed")
        val sinkFailure = IllegalStateException("sink close failed")
        doThrow(controllerFailure).`when`(mocks.controller).close()
        doThrow(sinkFailure).`when`(mocks.sink).close()

        val error = org.junit.Assert.assertThrows(IllegalStateException::class.java) { mocks.session.close() }

        assertTrue(error === controllerFailure)
        assertEquals(1, error.suppressed.size)
        assertTrue(error.suppressed.single() === sinkFailure)
        verify(mocks.sink).close()
        assertFalse(mocks.session.isWiredControllerRunning)
    }

    @Test
    fun startupFailureStillClosesSinkWhenControllerCleanupFails() {
        val statuses = mutableListOf<String>()
        val sink = mock(AndroidMediaSink::class.java)
        val controller = mock(CarPlayController::class.java)
        doThrow(IllegalStateException("start failed")).`when`(controller).start()
        doThrow(IllegalStateException("close failed")).`when`(controller).close()
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { identityDirectory }, sinkFactory = { _, _ -> sink },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            scheduleTurnRefresh = { _, _ -> })

        session.start(800, 480)

        verify(sink).close()
        assertTrue(statuses.last().endsWith("Technical detail: start failed"))
        assertFalse(session.isWiredControllerRunning)
    }

    @Test
    fun controllerStartExceptionReportsGuidanceBeforeTechnicalDetails() {
        val statuses = mutableListOf<String>()
        val controller = mock(CarPlayController::class.java)
        doThrow(IllegalStateException("backend exploded")).`when`(controller).start()
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> controller })
        val observed = mutableListOf<CarPlayStatus>()
        session.observeStatus(observed::add)

        session.start(800, 480)

        assertTrue(statuses.last().startsWith("CarPlay could not start. Check the connection and try again."))
        assertTrue(statuses.last().endsWith("Technical detail: backend exploded"))
        assertEquals("backend exploded", (observed.last() as CarPlayStatus.Failed).message)
    }

    @Test
    fun surfaceRecreationDetachesBeforeReturningAndRebindsTheNewSurface() {
        writeIdentityFiles()
        val sink = mock(AndroidMediaSink::class.java)
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> sink },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
        )
        val firstSurface = mock(Surface::class.java)
        val secondSurface = mock(Surface::class.java)
        val detach = mock(AndroidMediaSink.SurfaceDetach::class.java)
        `when`(sink.beginSurfaceDetach(firstSurface, false)).thenReturn(detach)

        session.attachSurface(firstSurface)
        session.start(800, 480)
        verify(sink).setSurface(110, firstSurface)
        verify(controller).start()

        session.clearSurface(firstSurface)
        verify(detach).await()

        session.attachSurface(secondSurface)
        verify(sink).setSurface(110, secondSurface)

        session.close()
        verify(controller).close()
        verify(sink).close()
    }

    @Test
    fun clusterSurfaceRecreationDetachesBeforeReturningAndRebindsTheNewSurface() {
        writeIdentityFiles()
        val sink = mock(AndroidMediaSink::class.java)
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> sink },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
        )
        val firstSurface = mock(Surface::class.java)
        val secondSurface = mock(Surface::class.java)
        val detach = mock(AndroidMediaSink.SurfaceDetach::class.java)
        `when`(sink.beginSurfaceDetach(firstSurface, false)).thenReturn(detach)

        session.attachClusterSurface(firstSurface)
        session.start(800, 480)
        verify(sink).setSurface(111, firstSurface)

        session.clearClusterSurface(firstSurface)
        verify(detach).await()

        session.attachClusterSurface(secondSurface)
        verify(sink).setSurface(111, secondSurface)
        session.close()
    }

    @Test
    fun touchAndHardwareKeysReachTheController() {
        val mocks = startWithMockController()
        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))
        val contacts = listOf(
            AirPlayContact(id = 0, x = 0.0, y = 0.0, down = true),
            AirPlayContact(id = 0, x = 1.0, y = 1.0, down = false),
        )

        mocks.session.sendTouch(contacts)
        mocks.session.sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        mocks.session.sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        mocks.session.sendBack()

        verify(mocks.controller).sendTouch(contacts)
        verify(mocks.controller).sendMediaButton(4)
        verify(mocks.controller).sendMediaButton(5)
        verify(mocks.controller).sendKnob(AirPlayKnobState(back = true))
    }

    @Test
    fun endedSessionDoesNotClaimMediaKeys() {
        val mocks = startWithMockController()
        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))
        assertTrue(mocks.session.isCarPlayActive)

        val ended = mock(AirPlaySession::class.java)
        mocks.listener.onSessionActive(ended)
        mocks.listener.onSessionEnded(ended)

        assertFalse(mocks.session.isCarPlayActive)
        assertFalse(mocks.session.sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT))
        verify(mocks.controllers[0], never()).sendMediaButton(anyInt())
    }

    @Test
    fun activeCallDoesNotClaimMediaKeys() {
        val mocks = startWithMockController()
        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))
        `when`(mocks.controllers[0].isInCall()).thenReturn(true)

        assertFalse(mocks.session.sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT))
        verify(mocks.controllers[0], never()).sendMediaButton(anyInt())
    }

    @Test
    fun playPauseIsNotClaimedByTheCarPlayWindow() {
        val mocks = startWithMockController()
        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))

        assertFalse(mocks.session.handlesMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertFalse(mocks.session.sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        verify(mocks.controllers[0], never()).sendMediaButton(anyInt())
    }

    @Test
    fun staleSessionEndDoesNotDisableTheReplacement() {
        val (session, _, listener) = startWithMockController()
        val first = mock(AirPlaySession::class.java)
        val replacement = mock(AirPlaySession::class.java)
        listener.onSessionActive(first)
        listener.onSessionActive(replacement)

        listener.onSessionEnded(first)
        assertTrue(session.isCarPlayActive)

        listener.onSessionEnded(replacement)
        assertFalse(session.isCarPlayActive)
    }

    @Test
    fun endingTheSessionTellsTheOverviewObserverItEnded() {
        val (session, _, listener) = startWithMockController()
        val reported = mutableListOf<CarPlayStatus>()
        session.observeStatus { reported += it }
        val live = mock(AirPlaySession::class.java)
        val stale = mock(AirPlaySession::class.java)
        listener.onSessionActive(live)
        reported.clear()

        listener.onSessionEnded(stale)
        assertEquals(emptyList<CarPlayStatus>(), reported)

        listener.onSessionEnded(live)
        assertEquals(listOf(CarPlayStatus.ControlEnded), reported)
    }

    @Test
    fun controlEndedSchedulesReconnectAndSessionActiveCancelsTheStaleAttempt() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(schedule = { delay, action -> scheduled += delay to action })

        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.ControlEnded)
        assertEquals(1, scheduled.size)
        assertEquals(2_000L, scheduled[0].first)
        scheduled[0].second.invoke()
        verify(mocks.controller).recoverIphoneAutomatically()

        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))
        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.ControlEnded)
        assertEquals(2, scheduled.size)
        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))
        scheduled[1].second.invoke()
        verify(mocks.controller, times(1)).recoverIphoneAutomatically()
    }

    @Test
    fun wirelessFailuresNeverScheduleASecondSessionLayerTimer() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val manualMocks = startWithMockController(transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
            schedule = { delay, action -> scheduled += delay to action })

        assertTrue(manualMocks.runtimeConfig.automaticWirelessRecoveryEnabled)
        assertEquals(Ntda3CarPlaySession.AUTOMATIC_RECONNECT_BUDGET, manualMocks.runtimeConfig.maxAutomaticWirelessRestarts)
        manualMocks.statusReporter(CarPlayStatus.Failed("watchdog"))
        manualMocks.statusReporter(CarPlayStatus.ControlEnded)
        assertTrue(scheduled.isEmpty())
        verify(manualMocks.controller, org.mockito.Mockito.never()).recoverIphoneAutomatically()

        val widiMocks = startWithMockController(transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            schedule = { delay, action -> scheduled += delay to action })
        assertTrue(widiMocks.runtimeConfig.automaticWirelessRecoveryEnabled)
        assertEquals(Ntda3CarPlaySession.WIFI_DIRECT_RECONNECT_BUDGET, widiMocks.runtimeConfig.maxAutomaticWirelessRestarts)
        widiMocks.statusReporter(CarPlayStatus.Failed("watchdog"))
        assertTrue(scheduled.isEmpty())
        verify(widiMocks.controller, org.mockito.Mockito.never()).recoverIphoneAutomatically()
    }

    @Test
    fun manualRetryDelegatesDirectlyToControllerWithoutSessionLayerTimer() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
            schedule = { delay, action -> scheduled += delay to action })
        mocks.statusReporter(CarPlayStatus.Failed("watchdog"))
        assertTrue(scheduled.isEmpty())

        mocks.session.reconnect(800, 480)
        verify(mocks.controller, times(1)).reconnectIphone()
        verify(mocks.controller, org.mockito.Mockito.never()).recoverIphoneAutomatically()
    }

    @Test
    fun wirelessSessionStillDelegatesRecoveryBudgetToControllerAcrossHandoffLifecycle() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
            schedule = { delay, action -> scheduled += delay to action })

        val session = mock(AirPlaySession::class.java)
        mocks.listener.onSessionActive(session)
        mocks.statusReporter(CarPlayStatus.Failed("handoff timeout"))
        assertTrue(scheduled.isEmpty())

        mocks.statusReporter(CarPlayStatus.WirelessActive)
        mocks.listener.onSessionEnded(session)
        assertTrue(scheduled.isEmpty())
        verify(mocks.controller, org.mockito.Mockito.never()).recoverIphoneAutomatically()
    }

    @Test
    fun watchdogFailureRetriesWithBoundedBackoff() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(schedule = { delay, action -> scheduled += delay to action })

        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.Failed("The iPhone did not open CarPlay over USB in time"))
        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.Failed("The iPhone did not open CarPlay over USB in time"))
        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.Failed("The iPhone did not open CarPlay over USB in time"))

        assertEquals(listOf(2_000L, 5_000L, 10_000L), scheduled.map { it.first })
    }

    @Test
    fun reconnectUsesTheExistingController() {
        val mocks = startWithMockController()

        mocks.session.reconnect(800, 480)

        verify(mocks.controller).reconnectIphone()
    }

    @Test
    fun closeCancelsThePendingReconnect() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(schedule = { delay, action -> scheduled += delay to action })
        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.ControlEnded)

        mocks.session.close()
        scheduled[0].second.invoke()

        verify(mocks.controller, never()).reconnectIphone()
    }

    @Test
    fun permissionDenialDoesNotScheduleReconnect() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(schedule = { delay, action -> scheduled += delay to action })

        mocks.statusReporter(com.shilapi.xcertplay.orchestration.CarPlayStatus.Failed("iPhone USB permission was denied"))

        assertEquals(0, scheduled.size)
    }

    @Test
    fun wirelessConfigUsesWifiDirectAndReconnectKeepsWireless() {
        val mocks = startWithMockController(transport = CarPlayTransport.WIRELESS)

        assertEquals(CarPlayTransport.WIRELESS, mocks.runtimeConfig.transport)
        assertEquals(WirelessHotspotMode.WIFI_P2P, mocks.runtimeConfig.wirelessHotspotMode)
        assertEquals(null, mocks.runtimeConfig.identification.wireless)
        assertTrue(mocks.runtimeConfig.identification.serialNumber.isNotBlank())

        mocks.session.reconnect(800, 480)
        verify(mocks.controller).reconnectIphone()
    }

    @Test
    fun sameLanCredentialChangesRecreateTheController() {
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.EXISTING_WIFI,
            existingSsid = "OldRouter",
        )

        mocks.session.reconnect(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.EXISTING_WIFI,
            "NewRouter", "new-password")

        assertEquals(2, mocks.controllers.size)
        assertEquals("NewRouter", mocks.runtimeConfig.existingWifiSsid)
        assertEquals("new-password", mocks.runtimeConfig.existingWifiPassphrase)
    }

    @Test
    fun sameLanInterfaceDiagnosticReachesTheStatusScreen() {
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.EXISTING_WIFI,
        )

        mocks.listener.onDebugLog("Existing Wi-Fi attached iface=wlan0 host=192.0.2.10")

        assertTrue(mocks.statuses.any { it == "Existing Wi-Fi attached: wlan0" })
    }

    @Test
    fun clusterAdvertisesMapAndBindsItsOwnSurface() {
        val mocks = startWithMockController()
        val clusterSurface = mock(Surface::class.java)

        mocks.session.attachClusterSurface(clusterSurface)

        assertEquals(CarPlayClusterDisplay.MAP_URL, mocks.airPlayConfig.cluster?.initialUrl)
        verify(mocks.sink).setSurface(111, clusterSurface)
    }

    @Test
    fun clusterContentSwitchDoesNotReconnect() {
        val mocks = startWithMockController()

        mocks.session.showClusterContent(CarPlayClusterDisplay.Content.TURN_CARD)
        val invocation = mockingDetails(mocks.controller).invocations.last { it.method.name == "showDashboardContent" }
        assertEquals(CarPlayClusterDisplay.Content.TURN_CARD.url, invocation.arguments[0])
        verify(mocks.controller, never()).reconnectIphone()
        assertEquals(1, mocks.controllers.size)
    }

    @Test
    fun liveRouteFramesUpdateAndClearTheTurnCard() {
        val guidance = mutableListOf<com.shilapi.xcertplay.hud.ClusterTurnGuidance?>()
        val session = Ntda3CarPlaySession(context(), {}, {}, guidance::add)

        session.acceptRouteGuidanceFrame(0x5202,
            tlv(0x01, 0, 0) + tlv(0x03, 2) + tlv(0x04, *utf8("Road")) + tlv(0x08, 0))
        session.acceptRouteGuidanceFrame(0x5201,
            tlv(0x01, 1) + tlv(0x0a, 0, 0, 0, 100) + tlv(0x0d, 0, 0))

        assertEquals(3, guidance.last()?.icon)
        assertEquals(100, guidance.last()?.distanceMeters)
        assertEquals("Road", guidance.last()?.road)
        session.close()
        assertEquals(null, guidance.last())
    }

    @Test
    fun idleSessionDoesNotScheduleTurnRefreshTimerUntilRouteGuidanceArrives() {
        var now = 0L
        val ticks = mutableListOf<() -> Unit>()
        val mocks = startWithMockController(
            routeNanoTime = { now },
            turnSchedule = { _, action -> ticks += action },
        )
        assertEquals("idle start must not run 1Hz turn-guidance polling", 0, ticks.size)

        mocks.listener.onSessionActive(mock(AirPlaySession::class.java))
        assertEquals("idle active session without route packets must stay timer-free", 0, ticks.size)

        mocks.session.acceptRouteGuidanceFrame(0x5202, tlv(0x01, 0, 0) + tlv(0x03, 2))
        mocks.session.acceptRouteGuidanceFrame(0x5201,
            tlv(0x01, 1) + tlv(0x0a, 0, 0, 0, 100) + tlv(0x0d, 0, 0))
        assertEquals("non-null route starts lazy refresh once", 1, ticks.size)

        ticks[0].invoke()
        assertEquals("active route reschedules on tick", 2, ticks.size)

        now = 31_000_000_000L
        ticks[1].invoke()
        assertEquals("expired route stops rescheduling", 2, ticks.size)
        assertEquals(null, mocks.turnGuidance.last())
    }

    @Test
    fun silentRouteExpiresOnTheRefreshTickWithoutAnotherPhonePacket() {
        var now = 0L
        val ticks = mutableListOf<() -> Unit>()
        val mocks = startWithMockController(
            routeNanoTime = { now },
            turnSchedule = { _, action -> ticks += action },
        )
        mocks.session.acceptRouteGuidanceFrame(0x5202, tlv(0x01, 0, 0) + tlv(0x03, 2))
        mocks.session.acceptRouteGuidanceFrame(0x5201,
            tlv(0x01, 1) + tlv(0x0a, 0, 0, 0, 100) + tlv(0x0d, 0, 0))
        assertEquals(3, mocks.turnGuidance.last()?.icon)

        now = 31_000_000_000L
        ticks.first().invoke()

        assertEquals(null, mocks.turnGuidance.last())
    }

    @Test
    fun closeDuringRouteCallbackPublishesNullLast() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val guidance = Collections.synchronizedList(mutableListOf<com.shilapi.xcertplay.hud.ClusterTurnGuidance?>())
        val session = Ntda3CarPlaySession(context(), {}, {}, { next ->
            if (next != null) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            guidance += next
        })
        val publisher = Thread {
            session.acceptRouteGuidanceFrame(0x5202, tlv(0x01, 0, 0) + tlv(0x03, 2))
            session.acceptRouteGuidanceFrame(0x5201,
                tlv(0x01, 1) + tlv(0x0a, 0, 0, 0, 100) + tlv(0x0d, 0, 0))
        }
        publisher.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val closer = Thread { session.close() }
        closer.start()

        release.countDown()
        publisher.join(2_000)
        closer.join(2_000)

        assertEquals(null, guidance.last())
    }

    @Test
    fun endedAirPlaySessionDoesNotRepublishCachedGuidanceOnTheNextTick() {
        val ticks = mutableListOf<() -> Unit>()
        val mocks = startWithMockController(turnSchedule = { _, action -> ticks += action })
        mocks.session.acceptRouteGuidanceFrame(0x5202, tlv(0x01, 0, 0) + tlv(0x03, 2))
        mocks.session.acceptRouteGuidanceFrame(0x5201,
            tlv(0x01, 1) + tlv(0x0a, 0, 0, 0, 100) + tlv(0x0d, 0, 0))
        val airPlay = mock(AirPlaySession::class.java)
        mocks.listener.onSessionActive(airPlay)

        mocks.listener.onSessionEnded(airPlay)
        ticks.first().invoke()

        assertEquals(null, mocks.turnGuidance.last())
    }

    @Test
    fun clusterContentSelectionSurvivesControllerRecreation() {
        val mocks = startWithMockController(transport = CarPlayTransport.WIRELESS)
        mocks.session.showClusterContent(CarPlayClusterDisplay.Content.TURN_CARD)
        val callback = mockingDetails(mocks.controller).invocations
            .last { it.method.name == "showDashboardContent" }.arguments[1] as (Boolean) -> Unit
        callback(true)

        mocks.session.reconnect(800, 480, CarPlayTransport.WIRED)

        assertEquals(CarPlayClusterDisplay.Content.TURN_CARD.url, mocks.airPlayConfig.cluster?.initialUrl)
    }

    @Test
    fun replacementActivationClearsThePreviousSessionsGuidance() {
        val mocks = startWithMockController()
        val first = mock(AirPlaySession::class.java)
        val second = mock(AirPlaySession::class.java)
        mocks.listener.onSessionActive(first)
        mocks.session.acceptRouteGuidanceFrame(0x5202, tlv(0x01, 0, 0) + tlv(0x03, 2))
        mocks.session.acceptRouteGuidanceFrame(0x5201,
            tlv(0x01, 1) + tlv(0x0a, 0, 0, 0, 100) + tlv(0x0d, 0, 0))
        assertEquals(3, mocks.turnGuidance.last()?.icon)

        mocks.listener.onSessionActive(second)
        mocks.listener.onSessionEnded(first)

        assertEquals(null, mocks.turnGuidance.last())
    }

    @Test
    fun wirelessToWiredReconnectClosesAndRecreatesTheController() {
        val mocks = startWithMockController(transport = CarPlayTransport.WIRELESS)
        val first = mocks.controller

        mocks.session.reconnect(800, 480, CarPlayTransport.WIRED)

        verify(first).close()
        assertEquals(2, mocks.controllers.size)
        verify(mocks.controllers[1]).start()
        println("transport configs=" + mocks.runtimeConfigs.map { it.transport })
        assertEquals(CarPlayTransport.WIRED, mocks.runtimeConfigs.last().transport)
    }

    @Test
    fun hotspotModeReadsVendorCredentialsAndStartsTheAp() {
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials("CarAP", "password", com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2)
        }
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
            backends = listOf(backend),
        )

        assertEquals(WirelessHotspotMode.MANUAL, mocks.runtimeConfig.wirelessHotspotMode)
        assertEquals("CarAP", mocks.runtimeConfig.manualHotspotSsid)
        assertEquals("password", mocks.runtimeConfig.manualHotspotPassphrase)
        assertEquals(com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
            mocks.runtimeConfig.manualHotspotSecurity)
    }

    @Test
    fun wifiDirectPreparesTheRadioOnceThroughControllerHook() {
        var preparations = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials("CarAP", "password",
                    com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2)
            override fun prepareWifiDirect(): Boolean {
                preparations++
                return true
            }
        }

        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            backends = listOf(backend),
        )

        assertEquals(0, preparations)
        assertEquals(1, mocks.controllers.size)
        mocks.session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        assertEquals(1, preparations)
        mocks.session.close()
    }

    @Test
    fun unavailableBackendsShowManualStartInsteadOfThrowing() {
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
            backends = emptyList(),
        )

        assertTrue(mocks.controllers.isEmpty())
        assertTrue(mocks.statuses.last().startsWith("Start the car hotspot in the car settings, then retry."))
        assertTrue(mocks.statuses.last().endsWith("Technical detail: Start the car hotspot manually in car settings"))
    }

    @Test
    fun sameLanPreparesWifiDirectBeforeCreatingTheController() {
        var preparations = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials("Router", "password",
                    com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2)
            override fun prepareWifiDirect(): Boolean {
                preparations++
                return true
            }
        }

        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.EXISTING_WIFI,
            backends = listOf(backend),
        )

        assertEquals(1, preparations)
        assertEquals(1, mocks.controllers.size)
    }

    @Test
    fun clusterVisibleFalseOmitsClusterStream() {
        writeIdentityFiles()
        val airPlayConfigs = mutableListOf<AirPlayConfig>()
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, airPlay, _, _, _, _, _ ->
                airPlayConfigs += airPlay
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            settingsProvider = { Ntda3Settings(clusterVisible = false) },
        )

        session.start(1280, 480)

        assertEquals(null, airPlayConfigs.single().cluster)
        session.close()
    }

    @Test
    fun oddMainDisplayDimensionsAreAlignedEvenAtDefaultScale() {
        writeIdentityFiles()
        val airPlayConfigs = mutableListOf<AirPlayConfig>()
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, airPlay, _, _, _, _, _ ->
                airPlayConfigs += airPlay
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            settingsProvider = { Ntda3Settings(displayScalePercent = 100) },
        )

        session.start(1509, 1081)

        val config = airPlayConfigs.single()
        assertEquals(1508, config.main.widthPixels)
        assertEquals(1080, config.main.heightPixels)

        val info = AirPlayInfoPlist.build(config)
        val displays = info["displays"] as List<*>
        val mainEntry = displays.first() as Map<*, *>
        assertEquals(1508, mainEntry["widthPixels"])
        assertEquals(1080, mainEntry["heightPixels"])
        val viewAreas = mainEntry["viewAreas"] as List<*>
        val firstArea = viewAreas.first() as Map<*, *>
        assertEquals(1508, firstArea["widthPixels"])
        assertEquals(1080, firstArea["heightPixels"])
        session.close()
    }

    @Test
    fun fpsReportRoutesToTransportDiagnosticsInsteadOfDriverStatus() {
        writeIdentityFiles()
        val statuses = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            onTransportDiagnostic = diagnostics::add,
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
        )

        session.start(800, 480)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        val counter = Ntda3CarPlaySession::class.java.getDeclaredField("frameCounter")
            .apply { isAccessible = true }.get(session) as FrameRateCounter
        val now = System.currentTimeMillis()
        counter.onFrame(now - 1_000L)
        counter.onFrame(now)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        assertTrue("expected FPS report in diagnostics: $diagnostics",
            diagnostics.any { it.contains("Main video arrivals") })
        assertTrue("FPS report must not go to driver statuses: $statuses",
            statuses.none { it.contains("Main video arrivals") })
        session.close()
    }

    private data class SessionMocks(
        val session: Ntda3CarPlaySession,
        val controllers: MutableList<CarPlayController>,
        val listener: AirPlaySessionListener,
        val statusReporter: (com.shilapi.xcertplay.orchestration.CarPlayStatus) -> Unit,
        val runtimeConfigs: MutableList<CarPlayRuntimeConfig>,
        val airPlayConfigs: MutableList<AirPlayConfig>,
        val sink: AndroidMediaSink,
        val statuses: MutableList<String>,
        val turnGuidance: MutableList<com.shilapi.xcertplay.hud.ClusterTurnGuidance?>,
    ) {
        val controller: CarPlayController get() = controllers.first()
        val runtimeConfig: CarPlayRuntimeConfig get() = runtimeConfigs.last()
        val airPlayConfig: AirPlayConfig get() = airPlayConfigs.last()
    }

    private fun startWithMockController(
        schedule: (Long, () -> Unit) -> Unit = { _, _ -> },
        transport: CarPlayTransport = CarPlayTransport.WIRED,
        hotspotMode: WirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
        existingSsid: String = "Router",
        existingPassphrase: String = "password",
        backends: List<HotspotBackend>? = null,
        routeNanoTime: () -> Long = System::nanoTime,
        turnSchedule: (Long, () -> Unit) -> Unit = { _, _ -> },
    ): SessionMocks {
        writeIdentityFiles()
        val sink = mock(AndroidMediaSink::class.java)
        val controllers = mutableListOf<CarPlayController>()
        val runtimeConfigs = mutableListOf<CarPlayRuntimeConfig>()
        val airPlayConfigs = mutableListOf<AirPlayConfig>()
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val turnGuidance = mutableListOf<com.shilapi.xcertplay.hud.ClusterTurnGuidance?>()
        var listener: AirPlaySessionListener? = null
        var statusReporter: ((com.shilapi.xcertplay.orchestration.CarPlayStatus) -> Unit)? = null
        var runtimeConfig: CarPlayRuntimeConfig? = null
        val session = Ntda3CarPlaySession(
            context(),
            statuses::add,
            {},
            onTurnGuidance = turnGuidance::add,
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> sink },
            controllerFactory = { runtime, airPlay, _, _, sessionListener, _, report ->
                runtimeConfigs += runtime
                airPlayConfigs += airPlay
                listener = sessionListener
                statusReporter = report
                mock(CarPlayController::class.java).also(controllers::add)
            },
            scheduleRecovery = schedule,
            routeNanoTime = routeNanoTime,
            scheduleTurnRefresh = turnSchedule,
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            hotspotBackends = backends ?: listOf(object : HotspotBackend {
                override fun start(): Boolean = true
                override fun prepareWifiDirect(): Boolean = true
                override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                    com.shilapi.xcertplay.network.CarHotspotSavedCredentials("CarAP", "password",
                        com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2)
            }),
        )
        session.start(800, 480, transport, hotspotMode, existingSsid, existingPassphrase)
        if (transport == CarPlayTransport.WIRELESS) {
            assertTrue(session.awaitVendorSeamsForTest(3_000L))
        }
        val safeListener = listener ?: object : AirPlaySessionListener {}
        val safeStatusReporter = statusReporter ?: {}
        return SessionMocks(session, controllers, safeListener, safeStatusReporter, runtimeConfigs, airPlayConfigs, sink, statuses, turnGuidance)
    }

    @Test
    fun videoDecoderFailuresSurfaceInTheStatusLog() {
        val statuses = mutableListOf<String>()
        val session = Ntda3CarPlaySession(context(), statuses::add, {})

        // 110 = main screen stream, 111 = cluster stream (companion constants).
        session.onVideoDiagnostic(110, "decoder configuration failed mime=video/avc size=800x480")
        session.onVideoDiagnostic(111, "surface detach not confirmed; decoder closed")

        assertEquals(2, statuses.size)
        assertTrue(statuses[0].contains("main"))
        assertTrue(statuses[0].contains("decoder configuration failed"))
        assertTrue(statuses[1].contains("cluster"))
        assertTrue(statuses[1].contains("decoder closed"))
    }

    @Test
    fun clusterFirstFrameKeepsItsTimingLineAndOnlyTheFirstIsSwallowed() {
        val statuses = mutableListOf<String>()
        val session = Ntda3CarPlaySession(context(), statuses::add, {})

        session.onVideoDiagnostic(111, "first frame rendered")
        assertEquals(1, statuses.size)

        session.onVideoDiagnostic(111, "first frame rendered")
        assertEquals(2, statuses.size)
        assertTrue(statuses.last().contains("first frame rendered"))
    }

    @Test
    fun periodicVideoStatsRouteToTechnicalDiagnosticsWithoutCrowdingBanner() {
        val statuses = mutableListOf<String>()
        val technical = mutableListOf<String>()
        val session = Ntda3CarPlaySession(context(), statuses::add, {}, onTransportDiagnostic = technical::add)

        session.onVideoDiagnostic(
            110,
            "video stats rx=30.0fps shown=30.0fps maxGap=34ms kbps=4000 recoveries=0 touch2frame avg=40ms max=60ms n=2 touchSendMax=1ms",
        )

        assertTrue(statuses.isEmpty())
        assertEquals(1, technical.size)
        assertTrue(technical[0].contains("touch2frame"))
    }

    @Test
    fun vendorSeamsLiveExactlyAsLongAsTheSession() {
        writeIdentityFiles()
        val controller = mock(CarPlayController::class.java)
        val keys = FakeHmiKeys()
        val probe = FakeVoiceProbe()
        val reverse = FakeReverseStatus()
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> keys },
                createVoiceProbe = { _, _ -> probe },
                createReverseStatus = { _, _ -> reverse },
                enableVoiceProbe = true,
            ))

        assertEquals(0, keys.starts)
        assertEquals(0, probe.starts)
        assertEquals(0, reverse.starts)

        session.start(800, 480)
        assertEquals(1, keys.starts)
        assertEquals(1, probe.starts)
        assertEquals(1, reverse.starts)

        session.close()
        assertEquals(1, keys.closes)
        assertEquals(1, probe.closes)
        assertEquals(1, reverse.closes) // leaving the session unregisters the reverse callback
    }

    @Test
    fun defaultVendorSeamsKeepVoiceProbeDisabled() {
        writeIdentityFiles()
        var voiceProbeCreated = false
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ ->
                    voiceProbeCreated = true
                    FakeVoiceProbe()
                },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ))

        session.start(800, 480)
        assertFalse(voiceProbeCreated)
        session.close()
    }

    @Test
    fun hostUsesTheAirPlayImplementationSourceVersionNotTheAppRelease() {
        writeIdentityFiles()
        val airPlays = mutableListOf<AirPlayConfig>()
        val runtimeConfigs = mutableListOf<CarPlayRuntimeConfig>()
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { runtime, airPlay, _, _, _, _, _ ->
                runtimeConfigs += runtime
                airPlays += airPlay
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ))

        try {
            session.start(800, 480)

            // The AirPlay implementation version the local modern host and the working same-hardware
            // reference both advertise; it is not the NiPlay release number.
            assertEquals("950.7.1", airPlays.single().sourceVersion)
            // The app release still identifies the host to the iPhone.
            assertEquals(BuildConfig.VERSION_NAME, runtimeConfigs.single().identification.firmwareVersion)
            assertEquals(airPlays.single().deviceId, airPlays.single().btMac)
            assertTrue(airPlays.single().deviceId.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")))
        } finally {
            session.close()
        }
    }

    @Test
    fun unitMacDerivationIsDeterministicUnicastLocallyAdministeredAndDistinct() {
        val a1 = deriveUnitMacAddress("UNIT-ALPHA")
        val a2 = deriveUnitMacAddress("UNIT-ALPHA")
        val b = deriveUnitMacAddress("UNIT-BETA")

        assertEquals(a1, a2)
        assertTrue(a1 != b)
        assertTrue(a1 != "02:00:00:00:00:02")
        val firstOctet = a1.substring(0, 2).toInt(16)
        assertEquals(0x02, firstOctet and 0x03) // locally administered (bit 1 = 1), unicast (bit 0 = 0)
    }

    @Test
    fun advertisedFpsDefaultsToThirtyAndHonoursTheSetting() {
        writeIdentityFiles()
        val airPlays = mutableListOf<AirPlayConfig>()
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, airPlay, _, _, _, _, _ ->
                airPlays += airPlay
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ))

        session.start(800, 480)
        session.close()
        session.start(800, 480, displayFps = 60)

        assertEquals(30, airPlays[0].main.fps)
        assertEquals(60, airPlays[1].main.fps)
        session.close()
    }

    @Test
    fun aNewlyConstructedControllerReusesThePersistedIdentityAndPairings() {
        val identities = mutableListOf<AirPlayIdentity>()
        val pairingStores = mutableListOf<PairingStore>()

        fun newSession() = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, identity, pairings, _, _, _ ->
                identities += identity
                pairingStores += pairings
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ))

        val controllerPublicKey = ByteArray(32) { it.toByte() }
        val first = newSession()
        first.start(800, 480)
        pairingStores.last().save(CONTROLLER_IDENTIFIER, controllerPublicKey)
        first.close()

        val second = newSession()
        second.start(800, 480)

        assertArrayEquals(identities[0].privateKey, identities[1].privateKey)
        assertArrayEquals(identities[0].publicKey, identities[1].publicKey)
        assertEquals(identities[0].pairingId, identities[1].pairingId)
        assertArrayEquals(controllerPublicKey, pairingStores[1].get(CONTROLLER_IDENTIFIER))

        // close/start on the same host keeps the identity, and a later pairing save persists too.
        second.close()
        second.start(800, 480)
        assertArrayEquals(identities[1].privateKey, identities[2].privateKey)
        assertArrayEquals(identities[1].publicKey, identities[2].publicKey)
        assertArrayEquals(controllerPublicKey, pairingStores[2].get(CONTROLLER_IDENTIFIER))
        val secondControllerKey = ByteArray(32) { (it + 1).toByte() }
        pairingStores[2].save(SECOND_CONTROLLER_IDENTIFIER, secondControllerKey)
        second.close()

        val third = newSession()
        third.start(800, 480)
        assertArrayEquals(identities[2].privateKey, identities[3].privateKey)
        assertArrayEquals(identities[2].publicKey, identities[3].publicKey)
        assertArrayEquals(secondControllerKey, pairingStores[3].get(SECOND_CONTROLLER_IDENTIFIER))
        third.close()
    }

    @Test
    fun partiallyWrittenIdentityIsReportedInsteadOfSilentlyGeneratingANewOne() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        airPlayPreferences().edit()
            .putString("identity_private", "00".repeat(32))
            .putString("identity_public", "11".repeat(32))
            .commit() // pairing_id absent
        val session = startableSession(statuses, controllers)

        session.start(800, 480)

        assertTrue(statuses.single().startsWith("Saved CarPlay pairing data is unreadable. "))
        assertTrue(statuses.single().contains("Clear NiPlay data"))
        assertFalse(statuses.single().contains("incomplete"))
        assertTrue(controllers.isEmpty())
        val stored = airPlayPreferences()
        assertEquals("00".repeat(32), stored.getString("identity_private", null))
        assertEquals("11".repeat(32), stored.getString("identity_public", null))
        assertEquals(null, stored.getString("pairing_id", null))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun unreadableSavedStateIsReportedInChineseWithoutInternalErrorText() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        airPlayPreferences().edit()
            .putString("identity_private", "00".repeat(32))
            .commit() // no matching public key
        val session = startableSession(statuses, controllers)

        session.start(800, 480)

        assertEquals("保存的 CarPlay 配对数据无法读取。请清除 NiPlay 数据后重新配对 iPhone。", statuses.single())
        assertTrue(controllers.isEmpty())
    }

    @Test
    fun pairedControllerWithAMissingKeyIsReportedInsteadOfBeingForgotten() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        airPlayPreferences().edit()
            .putStringSet("pairing_ids", setOf(CONTROLLER_IDENTIFIER))
            .commit() // pairing.$CONTROLLER_IDENTIFIER never written
        val session = startableSession(statuses, controllers)

        session.start(800, 480)

        assertTrue(statuses.single().startsWith("Saved CarPlay pairing data is unreadable. "))
        assertTrue(controllers.isEmpty())
        assertEquals(setOf(CONTROLLER_IDENTIFIER),
            airPlayPreferences().getStringSet("pairing_ids", emptySet()))
    }

    @Test
    fun absentIdentityIsGeneratedOnceAndPersisted() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        val session = startableSession(statuses, controllers)

        session.start(800, 480)

        assertEquals(1, controllers.size)
        val stored = airPlayPreferences()
        assertEquals(64, stored.getString("identity_private", null)?.length)
        assertEquals(64, stored.getString("identity_public", null)?.length)
        assertTrue(!stored.getString("pairing_id", null).isNullOrBlank())
    }

    @Test
    fun unreadableSavedIdentityIsReportedInsteadOfCrashingTheStart() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        airPlayPreferences().edit()
            .putString("identity_private", "not-hex")
            .putString("identity_public", "not-hex")
            .putString("pairing_id", "synthetic-pairing")
            .commit()
        val session = startableSession(statuses, controllers)

        session.start(800, 480)

        assertTrue(statuses.single().startsWith("Saved CarPlay pairing data is unreadable. "))
        assertTrue(statuses.single().contains("Clear NiPlay data"))
        assertFalse(statuses.single().contains("must have even length"))
        assertTrue(controllers.isEmpty())
    }

    @Test
    fun unreadableSavedPairingIsReportedWithoutClearingTheStoredPairings() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        airPlayPreferences().edit()
            .putStringSet("pairing_ids", setOf(CONTROLLER_IDENTIFIER))
            .putString("pairing.$CONTROLLER_IDENTIFIER", "not-hex")
            .commit()
        val session = startableSession(statuses, controllers)

        session.start(800, 480)

        assertTrue(statuses.single().startsWith("Saved CarPlay pairing data is unreadable. "))
        assertTrue(controllers.isEmpty())
        assertEquals(setOf(CONTROLLER_IDENTIFIER),
            airPlayPreferences().getStringSet("pairing_ids", emptySet()))
        assertEquals("not-hex", airPlayPreferences().getString("pairing.$CONTROLLER_IDENTIFIER", null))
    }

    @Test
    fun requestSiriQueuesOnlyWhileAControllerRuns() {
        writeIdentityFiles()
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(context(), {}, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),)

        assertFalse(session.requestSiri())

        session.start(800, 480)
        `when`(controller.requestSiri()).thenReturn(true)

        assertTrue(session.requestSiri())
        verify(controller).requestSiri()
    }

    @Test
    fun sessionActiveSwitchesToAndroidAudioAndSuppressesA2dpThenRestoresOnEndedAndStop() {
        writeIdentityFiles()
        var capturedListener: AirPlaySessionListener? = null
        val audioSource = FakeAudioSource()
        val bluetoothAudio = FakeBluetoothAudio()
        val statuses = mutableListOf<String>()
        val session = Ntda3CarPlaySession(
            context(),
            { statuses.add(it) },
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> audioSource },
                createBluetoothAudio = { _, _ -> bluetoothAudio },
            ),
        )

        session.start(800, 480)
        val listener = capturedListener!!
        val airPlaySession = mock(AirPlaySession::class.java)

        listener.onSessionActive(airPlaySession)
        assertEquals(1, audioSource.switchCalls)
        assertEquals(listOf("session-active"), bluetoothAudio.suppressReasons)

        session.reassertAudioRoutingIfActive()
        assertEquals(2, audioSource.switchCalls)
        assertEquals(listOf("session-active", "foreground"), bluetoothAudio.suppressReasons)

        listener.onCommand(airPlaySession, "disableBluetooth", emptyMap())
        assertEquals(listOf("session-active", "foreground", "command:disableBluetooth"), bluetoothAudio.suppressReasons)
        assertTrue(statuses.any { it.contains("Bluetooth handoff: disableBluetooth") })

        session.onAudioDiagnostic(100, "setup type=100 audioType=media codec=PCM rate=44100 ch=2 mic=on")
        assertTrue(statuses.any { it.contains("Audio (stream 100): setup type=100 audioType=media") })

        listener.onSessionEnded(airPlaySession)
        assertEquals(1, audioSource.releaseCalls)
        assertEquals(1, bluetoothAudio.restoreCalls)

        session.close()
        assertEquals(2, audioSource.releaseCalls)
        assertEquals(1, bluetoothAudio.closes)
    }

    @Test
    fun ensureStartedSkipsDuplicateStartWhileRunningAndRestartsWhenFailedOrModeChanges() {
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        var reportedListener: ((CarPlayStatus) -> Unit)? = null
        val session = Ntda3CarPlaySession(context(), statuses::add, {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, report ->
                reportedListener = report
                mock(CarPlayController::class.java).also(controllers::add)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ))

        assertTrue(session.ensureStarted(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P))
        assertEquals(1, controllers.size)
        verify(controllers[0], times(1)).start()

        // Already connecting/active with the same transport & hotspot mode -> do not reconnect.
        assertFalse(session.ensureStarted(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P))
        assertEquals(1, controllers.size)
        verify(controllers[0], never()).reconnectIphone()

        // Explicit failure unlocks retry on ensureStarted.
        requireNotNull(reportedListener).invoke(CarPlayStatus.Failed("timed out"))
        assertTrue(session.ensureStarted(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P))
        verify(controllers[0], times(1)).reconnectIphone()

        // Changing hotspot mode tears down and starts a fresh controller.
        assertTrue(session.ensureStarted(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.MANUAL))
        assertEquals(2, controllers.size)
        verify(controllers[0], times(1)).close()
        verify(controllers[1], times(1)).start()
    }

    @Test
    fun controllerFactoryCheckedIoExceptionReportsFailureAndCleansUpWithoutThrowing() {
        val statuses = mutableListOf<String>()
        val observed = mutableListOf<CarPlayStatus>()
        val sink = mock(AndroidMediaSink::class.java)
        val workingBackend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials() = com.shilapi.xcertplay.network.CarHotspotSavedCredentials(
                "CarAP",
                "password",
                com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
            )
        }
        val session = Ntda3CarPlaySession(
            context(),
            statuses::add,
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> sink },
            hotspotBackends = listOf(workingBackend),
            controllerFactory = { _, _, _, _, _, _, _ ->
                throw IOException("Timed out waiting for AnwPhoneLink binding")
            },
            scheduleTurnRefresh = { _, _ -> },
        )
        session.observeStatus(observed::add)

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
        )

        verify(sink).close()
        assertFalse(session.isControllerRunning)
        assertFalse(session.isSessionActiveOrConnecting)
        assertEquals(
            "Timed out waiting for AnwPhoneLink binding",
            (observed.last() as CarPlayStatus.Failed).message,
        )
        assertTrue(statuses.last().startsWith("CarPlay could not start."))
        assertTrue(statuses.last().endsWith("Technical detail: Timed out waiting for AnwPhoneLink binding"))
    }

    @Test
    fun startupCheckedExceptionStillReportsFailureWhenCleanupThrowsCheckedIoException() {
        val statuses = mutableListOf<String>()
        val observed = mutableListOf<CarPlayStatus>()
        val sink = mock(AndroidMediaSink::class.java)
        val controller = mock(CarPlayController::class.java)
        doAnswer { throw IOException("start io failed") }.`when`(controller).start()
        doThrow(IOException("close io failed")).`when`(controller).close()
        val session = Ntda3CarPlaySession(
            context(),
            statuses::add,
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> sink },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            scheduleTurnRefresh = { _, _ -> },
        )
        session.observeStatus(observed::add)

        session.start(800, 480)

        verify(sink).close()
        assertFalse(session.isControllerRunning)
        assertEquals("start io failed", (observed.last() as CarPlayStatus.Failed).message)
        assertTrue(statuses.last().endsWith("Technical detail: start io failed"))
    }

    @Test
    fun defaultControllerFactoryDefersAnwBindUntilWirelessUse() {
        registerFakeAnwService(context())
        mockConstruction(AnwSocketClient::class.java).use { anwClients ->
            mockConstruction(CarPlayController::class.java).use { controllers ->
                val session = Ntda3CarPlaySession(
                    context(),
                    {},
                    {},
                    installIdentity = { identityDirectory },
                    sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
                    vendorSeams = Ntda3VendorSeams(hsaeLoader = { throw IllegalStateException("unavailable") }),
                    scheduleTurnRefresh = { _, _ -> },
                )

                session.start(800, 480)

                verify(anwClients.constructed().single(), never()).bind()
                verify(controllers.constructed().single()).start()
                session.close()
            }
        }
    }

    @Test
    fun defaultControllerFactoryClosesAnwClientWhenControllerConstructionFails() {
        registerFakeAnwService(context())
        val statuses = mutableListOf<String>()
        val observed = mutableListOf<CarPlayStatus>()
        val sink = mock(AndroidMediaSink::class.java)
        mockConstruction(AnwSocketClient::class.java).use { anwClients ->
            mockConstruction(CarPlayController::class.java) { _, _ ->
                throw IllegalStateException("controller ctor failed")
            }.use {
                val session = Ntda3CarPlaySession(
                    context(),
                    statuses::add,
                    {},
                    installIdentity = { identityDirectory },
                    sinkFactory = { _, _ -> sink },
                    scheduleTurnRefresh = { _, _ -> },
                )
                session.observeStatus(observed::add)

                session.start(800, 480)

                verify(anwClients.constructed().single()).close()
                verify(sink).close()
                assertFalse(session.isControllerRunning)
                assertTrue(observed.last() is CarPlayStatus.Failed)
                assertTrue("unexpected status: ${statuses.last()}",
                    statuses.last().startsWith("CarPlay could not start.") &&
                        statuses.last().contains("Technical detail: "))
            }
        }
    }

    @Test
    fun standardAndroidBluetoothFallbackActivatesOnlyOnApi21PlusWithoutAnwService() {
        val session = startableSession(mutableListOf(), mutableListOf())
        try {
            assertFalse(session.shouldUseStandardAndroidBluetooth(hasAnwService = true, hasStandardBluetoothAdapter = false, sdkInt = 19))
            assertFalse(session.shouldUseStandardAndroidBluetooth(hasAnwService = false, hasStandardBluetoothAdapter = true, sdkInt = 19))
            assertFalse(session.shouldUseStandardAndroidBluetooth(hasAnwService = true, hasStandardBluetoothAdapter = true, sdkInt = 29))
            assertFalse(session.shouldUseStandardAndroidBluetooth(hasAnwService = false, hasStandardBluetoothAdapter = false, sdkInt = 29))
            assertTrue(session.shouldUseStandardAndroidBluetooth(hasAnwService = false, hasStandardBluetoothAdapter = true, sdkInt = 29))
        } finally {
            session.close()
        }
    }

    @Test
    fun forceReconnectAwaitsPreviousControllerTeardownBeforeStartingNextController() {
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
        )
        val firstController = mocks.controllers[0]
        `when`(firstController.awaitClosed(anyLong())).thenReturn(true)

        mocks.session.forceReconnect(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
        )

        assertEquals(2, mocks.controllers.size)
        val secondController = mocks.controllers[1]
        val ordered = inOrder(firstController, secondController)
        ordered.verify(firstController).close()
        ordered.verify(firstController).awaitClosed(Ntda3CarPlaySession.CONTROLLER_CLOSE_TIMEOUT_MILLIS)
        ordered.verify(secondController).start()
    }

    @Test
    fun wifiDirectConfigPassesTwoAutomaticWirelessRestartsToController() {
        val widiMocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
        )
        assertEquals(
            Ntda3CarPlaySession.WIFI_DIRECT_RECONNECT_BUDGET,
            widiMocks.runtimeConfigs.single().maxAutomaticWirelessRestarts,
        )

        val manualMocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.MANUAL,
        )
        assertEquals(
            Ntda3CarPlaySession.AUTOMATIC_RECONNECT_BUDGET,
            manualMocks.runtimeConfigs.single().maxAutomaticWirelessRestarts,
        )
    }

    @Test
    fun scheduleReconnectSkipsReconnectingStatusWhenControllerBudgetExhausted() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            schedule = { delay, action -> scheduled += delay to action },
        )
        val controller = mocks.controllers.single()
        `when`(controller.isAutomaticWirelessRestartExhausted()).thenReturn(true)
        val countBefore = mocks.statuses.size

        mocks.statusReporter(CarPlayStatus.Failed("No AirPlay TCP after CarPlay StartSession"))
        scheduled.forEach { it.second.invoke() }

        val reconnectingText = context().getString(R.string.niplay_reconnecting_iphone)
        assertTrue(scheduled.isEmpty())
        assertTrue(mocks.statuses.drop(countBefore).none { it == reconnectingText })
        verify(controller, never()).recoverIphoneAutomatically()
    }

    @Test
    fun wifiDirectRecoversDeadlockedP2pOnceBeforeStartingController() {
        writeIdentityFiles()
        var p2pState = WifiP2pManager.WIFI_P2P_STATE_DISABLED
        var resetCalls = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials(
                    "CarAP", "password", com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
                )
            override fun prepareWifiDirect(): Boolean = true
            override fun resetWifiForP2p(): WifiP2pResetResult {
                resetCalls++
                p2pState = WifiP2pManager.WIFI_P2P_STATE_ENABLED
                return WifiP2pResetResult.RECOVERED
            }
        }
        val statuses = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        val session = Ntda3CarPlaySession(
            context(),
            statuses::add,
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            onTransportDiagnostic = diagnostics::add,
            controllerFactory = { _, _, _, _, _, _, _ ->
                mock(CarPlayController::class.java).also(controllers::add)
            },
            hotspotBackends = listOf(backend),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            p2pStateReader = { p2pState },
            p2pRecoveryConfig = WifiP2pRecoveryConfig(settleTimeoutMillis = 5L, recoveryTimeoutMillis = 100L, pollMillis = 1L),
        )

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
        )

        // Wi-Fi Direct preparation now executes solely inside the controller hotspot hook.
        assertEquals(0, resetCalls)
        assertEquals(1, controllers.size)

        session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = diagnostics::add)
        assertEquals(1, resetCalls)
        assertTrue(diagnostics.any { it.contains("WIFI_P2P_STATE_ENABLED") })
        assertTrue(statuses.none { it.contains("resetting Wi-Fi once") })
        session.close()
    }

    @Test
    fun wifiDirectRecoveryFailureShowsResetGuidanceWithoutStartingController() {
        writeIdentityFiles()
        var resetCalls = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials(
                    "CarAP", "password", com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
                )
            override fun prepareWifiDirect(): Boolean = true
            override fun resetWifiForP2p(): WifiP2pResetResult {
                resetCalls++
                return WifiP2pResetResult.FAILED
            }
        }
        val statuses = mutableListOf<String>()
        val controllers = mutableListOf<CarPlayController>()
        val session = Ntda3CarPlaySession(
            context(),
            statuses::add,
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ ->
                mock(CarPlayController::class.java).also(controllers::add)
            },
            hotspotBackends = listOf(backend),
            p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_DISABLED },
            p2pRecoveryConfig = WifiP2pRecoveryConfig(settleTimeoutMillis = 5L, recoveryTimeoutMillis = 50L, pollMillis = 1L),
        )

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
        )

        assertEquals(0, resetCalls)
        assertEquals(1, controllers.size)

        val failure = runCatching {
            session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure?.cause is P2pResetRequiredException)
        assertEquals(1, resetCalls)
        // A second attempt in the same cycle must not reset Wi-Fi again.
        val secondFailure = runCatching {
            session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        }.exceptionOrNull()
        assertTrue(secondFailure is IOException)
        assertTrue(secondFailure?.cause is P2pResetRequiredException)
        assertEquals(1, resetCalls)
        assertTrue(
            Ntda3StatusText.forStatus(
                context(),
                CarPlayStatus.Failed(failure?.message.orEmpty(), wifiResetRequired = true),
                CarPlayTransport.WIRELESS,
                WirelessHotspotMode.WIFI_P2P,
            ).startsWith(context().getString(R.string.niplay_guidance_reset_wifi)),
        )
        session.close()
    }

    @Test
    fun existingWifiNeverBouncesRadioWhenP2pIsDisabled() {
        writeIdentityFiles()
        var prepareCalls = 0
        var resetCalls = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials(
                    "Router", "password", com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
                )
            override fun prepareWifiDirect(): Boolean {
                prepareCalls++
                return true
            }
            override fun resetWifiForP2p(): WifiP2pResetResult {
                resetCalls++
                return WifiP2pResetResult.RECOVERED
            }
        }
        val controllers = mutableListOf<CarPlayController>()
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ ->
                mock(CarPlayController::class.java).also(controllers::add)
            },
            hotspotBackends = listOf(backend),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_DISABLED },
            p2pRecoveryConfig = WifiP2pRecoveryConfig(settleTimeoutMillis = 5L, recoveryTimeoutMillis = 50L, pollMillis = 1L),
        )

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.EXISTING_WIFI,
            existingWifiSsid = "Router",
            existingWifiPassphrase = "password",
        )

        assertEquals(1, prepareCalls)
        assertEquals(0, resetCalls)
        assertEquals(1, controllers.size)
        session.close()
    }

    @Test
    fun midSessionP2pDeadlockRecoversOnceViaControllerHookAndCapsRepeatedResets() {
        writeIdentityFiles()
        var p2pState = WifiP2pManager.WIFI_P2P_STATE_ENABLED
        var resetCalls = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials(
                    "CarAP", "password", com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
                )
            override fun prepareWifiDirect(): Boolean = true
            override fun resetWifiForP2p(): WifiP2pResetResult {
                resetCalls++
                p2pState = WifiP2pManager.WIFI_P2P_STATE_ENABLED
                return WifiP2pResetResult.RECOVERED
            }
        }
        var capturedListener: AirPlaySessionListener? = null
        var capturedReporter: ((CarPlayStatus) -> Unit)? = null
        val diagnostics = mutableListOf<String>()
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            onTransportDiagnostic = diagnostics::add,
            controllerFactory = { _, _, _, _, listener, _, report ->
                capturedListener = listener
                capturedReporter = report
                mock(CarPlayController::class.java)
            },
            hotspotBackends = listOf(backend),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            p2pStateReader = { p2pState },
            p2pRecoveryConfig = WifiP2pRecoveryConfig(settleTimeoutMillis = 5L, recoveryTimeoutMillis = 100L, pollMillis = 1L),
        )

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
        )
        assertEquals(0, resetCalls)

        // Simulate P2pDisabledState occurring mid-session (e.g., 15s after start).
        p2pState = WifiP2pManager.WIFI_P2P_STATE_DISABLED
        session.prepareWifiP2pForController({ false }, diagnostics::add)
        assertEquals(1, resetCalls)
        assertEquals(WifiP2pManager.WIFI_P2P_STATE_ENABLED, p2pState)

        // A second deadlock in the same unconfirmed cycle must not loop Wi-Fi OFF/ON.
        p2pState = WifiP2pManager.WIFI_P2P_STATE_DISABLED
        val secondFailure = runCatching {
            session.prepareWifiP2pForController({ false }, diagnostics::add)
        }.exceptionOrNull()
        assertTrue(secondFailure is IOException)
        assertTrue(secondFailure?.cause is P2pResetRequiredException)
        assertEquals(1, resetCalls)
        assertFalse(
            Ntda3RecoveryPolicy.shouldRecover(
                CarPlayStatus.Failed("reset required", wifiResetRequired = true),
            ),
        )

        // Session establishment alone (before Type-130 handoff) must NOT refund the reset budget.
        capturedListener!!.onSessionActive(mock(AirPlaySession::class.java))
        p2pState = WifiP2pManager.WIFI_P2P_STATE_DISABLED
        val preHandoffFailure = runCatching {
            session.prepareWifiP2pForController({ false }, diagnostics::add)
        }.exceptionOrNull()
        assertTrue(preHandoffFailure?.cause is P2pResetRequiredException)
        assertEquals(1, resetCalls)

        // Completing wireless handoff refunds the reset budget for future dropouts.
        capturedReporter!!.invoke(CarPlayStatus.WirelessActive)
        p2pState = WifiP2pManager.WIFI_P2P_STATE_DISABLED
        session.prepareWifiP2pForController({ false }, diagnostics::add)
        assertEquals(2, resetCalls)
        assertEquals(WifiP2pManager.WIFI_P2P_STATE_ENABLED, p2pState)
        session.close()
    }

    @Test
    fun voiceKeyHandoffStartsByDefaultClosesWithSessionAndRoutesIdleToSiriAndInCallToAnswer() {
        writeIdentityFiles()
        val controller = mock(CarPlayController::class.java)
        var capturedListener: AirPlaySessionListener? = null
        var handoff: FakeVoiceKeyHandoff? = null
        val fakeAudioSource = FakeAudioSource()
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                controller
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed ->
                    FakeVoiceKeyHandoff(isActive, onPressed).also { handoff = it }
                },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> fakeAudioSource },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
                enableWheelKeyLogReader = false,
            ),
        )

        session.start(800, 480)
        val startedHandoff = checkNotNull(handoff)
        assertEquals(1, startedHandoff.starts)

        // Ignored until CarPlay session becomes active.
        startedHandoff.onPressed()
        verify(controller, never()).requestSiri()
        verify(controller, never()).answerCall()
        assertEquals(0, fakeAudioSource.switchCalls)

        capturedListener!!.onSessionActive(mock(AirPlaySession::class.java))
        assertEquals(1, fakeAudioSource.switchCalls)

        `when`(controller.isInCall()).thenReturn(false)
        startedHandoff.onPressed()
        assertEquals(2, fakeAudioSource.switchCalls)
        verify(controller).requestSiri()
        verify(controller, never()).answerCall()

        `when`(controller.isInCall()).thenReturn(true)
        startedHandoff.onPressed()
        assertEquals(3, fakeAudioSource.switchCalls)
        verify(controller).answerCall()

        session.close()
        assertEquals(1, startedHandoff.closes)
    }

    @Test
    fun wheelKeyLogReaderStartsOnActiveClosesOnEndedAndRoutesAllFourKeys() {
        writeIdentityFiles()
        val controller = mock(CarPlayController::class.java)
        var capturedListener: AirPlaySessionListener? = null
        val fakeAudioSource = FakeAudioSource()
        val createdReaders = mutableListOf<FakeWheelKeyLogReader>()
        var handoff: FakeVoiceKeyHandoff? = null
        var handoffShouldStart = true
        var now = 1_000L
        val reassertTasks = mutableListOf<Pair<Long, () -> Unit>>()
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                controller
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed ->
                    FakeVoiceKeyHandoff(isActive, onPressed, shouldStart = handoffShouldStart)
                        .also { handoff = it }
                },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> fakeAudioSource },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
                createWheelKeyLogReader = { _, _, isActive, onAction ->
                    FakeWheelKeyLogReader(isActive, onAction).also { createdReaders.add(it) }
                },
                wheelKeyNowMillis = { now },
            ),
            scheduleAudioRouteReassert = { delay, action -> reassertTasks += delay to action },
        )

        session.start(800, 480)
        // Reader starts only once CarPlay session becomes active.
        assertEquals(0, createdReaders.size)

        val airPlaySession = mock(AirPlaySession::class.java)
        capturedListener!!.onSessionActive(airPlaySession)
        assertEquals(1, createdReaders.size)
        val reader = createdReaders.single()
        assertEquals(1, reader.starts)
        assertEquals(1, fakeAudioSource.switchCalls)

        // 1. Seek keys while not in call -> PREVIOUS / NEXT track.
        `when`(controller.isInCall()).thenReturn(false)
        reader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.PREVIOUS_TRACK)
        verify(controller).sendMediaButton(com.shilapi.xcertplay.airplay.CarPlayMediaButton.PREVIOUS)
        now += 1_000L
        reader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.NEXT_TRACK)
        verify(controller).sendMediaButton(com.shilapi.xcertplay.airplay.CarPlayMediaButton.NEXT)

        // 2. Long-press 📞+🗣️ triggers Siri directly without waiting for VR audio teardown.
        reader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.SIRI)
        verify(controller, org.mockito.Mockito.times(1)).requestSiri()
        assertEquals(1, fakeAudioSource.switchCalls)

        // 3. 📞(down) triggers endCall().
        reader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.END_CALL)
        verify(controller).endCall()

        // 4. Short-press 📞+🗣️ while idle defers to active VR handoff with fallback armed (no immediate duplicate).
        reader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.CALL_OR_VOICE_SHORT_PRESS)
        verify(controller, org.mockito.Mockito.times(1)).requestSiri()
        assertEquals(1, handoff!!.shortPressObservations)
        handoff!!.onPressed()
        verify(controller, org.mockito.Mockito.times(2)).requestSiri()
        assertEquals(2, fakeAudioSource.switchCalls)
        assertEquals(1, reassertTasks.size)
        assertEquals(Ntda3CarPlaySession.VENDOR_VR_AUDIO_REASSERT_DELAY_MILLIS, reassertTasks[0].first)
        reassertTasks[0].second.invoke()
        assertEquals(3, fakeAudioSource.switchCalls)

        // 5. Short-press 📞+🗣️ while in-call answers immediately and suppresses duplicate
        // answerCall from onVendorVrDismissed within 1500ms while STILL restoring audio source.
        now = 5_000L
        `when`(controller.isInCall()).thenReturn(true)
        reader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.CALL_OR_VOICE_SHORT_PRESS)
        verify(controller, org.mockito.Mockito.times(1)).answerCall()

        now = 5_400L
        handoff!!.onPressed()
        assertEquals(4, fakeAudioSource.switchCalls)
        verify(controller, org.mockito.Mockito.times(1)).answerCall()

        // 6. Ended session closes reader cleanly and drops any pending delayed audio re-assert.
        capturedListener!!.onSessionEnded(airPlaySession)
        assertEquals(1, reader.closes)
        reassertTasks.last().second.invoke()
        assertEquals(4, fakeAudioSource.switchCalls)

        // 7. When VR handoff failed to start, short-press idle falls back to direct requestSiri().
        session.close()
        handoffShouldStart = false
        session.start(800, 480)
        capturedListener!!.onSessionActive(airPlaySession)
        val fallbackReader = createdReaders.last()
        `when`(controller.isInCall()).thenReturn(false)
        fallbackReader.onAction(HsaeWheelKeyLogReader.WheelKeyAction.CALL_OR_VOICE_SHORT_PRESS)
        verify(controller, org.mockito.Mockito.times(3)).requestSiri()

        session.close()
        assertEquals(1, fallbackReader.closes)
    }

    @Test
    fun defaultAudioRouteReassertRunsOffMainThreadAndShutsDownOnClose() {
        writeIdentityFiles()
        val controller = mock(CarPlayController::class.java)
        var capturedListener: AirPlaySessionListener? = null
        val reassertLatch = java.util.concurrent.CountDownLatch(2)
        val switchThreads = java.util.Collections.synchronizedList(mutableListOf<Thread>())
        val countingAudioSource = object : HsaeAudioSource(FakeSourceApi::class.java, FakeApp::class.java, {}) {
            override fun switchToAndroidAudio(): Boolean {
                switchThreads.add(Thread.currentThread())
                reassertLatch.countDown()
                return true
            }
        }
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                controller
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed -> FakeVoiceKeyHandoff(isActive, onPressed) },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> countingAudioSource },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
            ),
        )

        session.start(800, 480)
        capturedListener!!.onSessionActive(mock(AirPlaySession::class.java))
        // Reset after the initial onSessionActive switch so we measure only onVendorVrDismissed.
        switchThreads.clear()
        val onDismissLatch = java.util.concurrent.CountDownLatch(2)
        val trackingSource = object : HsaeAudioSource(FakeSourceApi::class.java, FakeApp::class.java, {}) {
            override fun switchToAndroidAudio(): Boolean {
                switchThreads.add(Thread.currentThread())
                onDismissLatch.countDown()
                return true
            }
        }
        Ntda3CarPlaySession::class.java.getDeclaredField("audioSource").apply {
            isAccessible = true
            set(session, trackingSource)
        }

        session.onVendorVrDismissed()
        assertTrue(onDismissLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(2, switchThreads.size)
        val delayedThread = switchThreads[1]
        assertFalse(delayedThread === android.os.Looper.getMainLooper().thread)
        assertTrue(delayedThread.name.contains("niplay-vr-audio-reassert"))
        assertTrue(delayedThread.isDaemon)

        val execField = Ntda3CarPlaySession::class.java.getDeclaredField("audioRouteReassertExecutor").apply {
            isAccessible = true
        }
        val executor = execField.get(session) as java.util.concurrent.ScheduledExecutorService
        session.close()
        assertTrue(executor.isShutdown)
        assertEquals(null, execField.get(session))
    }

    @Test
    fun telephonyAudioStartReassertsAndroidAudioSourceAndBluetoothSuppression() {
        writeIdentityFiles()
        val fakeAudioSource = FakeAudioSource()
        val fakeBluetoothAudio = FakeBluetoothAudio()
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed -> FakeVoiceKeyHandoff(isActive, onPressed) },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> fakeAudioSource },
                createBluetoothAudio = { _, _ -> fakeBluetoothAudio },
            ),
        )

        session.start(800, 480)
        session.onTelephonyAudioStarted()

        assertEquals(1, fakeAudioSource.switchCalls)
        assertEquals(listOf("telephony-start"), fakeBluetoothAudio.suppressReasons)
        session.close()
    }

    @Test
    fun wiresMicrophoneGateIntoDefaultSinkAndClosesGateAfterSinkClose() {
        writeIdentityFiles()
        val lifecycleEvents = mutableListOf<String>()
        val fakeGate = FakeMicrophoneGate(lifecycleEvents)
        lateinit var capturedEngine: com.shilapi.xcertplay.airplay.CarPlayMediaEngine
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            controllerFactory = { _, _, _, _, _, media, _ ->
                capturedEngine = media
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> FakeAudioSource() },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
                createMicrophoneGate = { _, _ -> fakeGate },
            ),
        )

        session.start(800, 480)
        val countingSink = com.shilapi.xcertplay.airplay.CarPlayMediaEngine::class.java
            .getDeclaredField("sink").apply { isAccessible = true }.get(capturedEngine)
        val realSink = FrameCountingMediaSink::class.java
            .getDeclaredField("sink").apply { isAccessible = true }.get(countingSink) as AndroidMediaSink

        @Suppress("UNCHECKED_CAST")
        val beforeStart = AndroidMediaSink::class.java
            .getDeclaredField("beforeMicrophoneStart")
            .apply { isAccessible = true }
            .get(realSink) as (AudioStreamId, MicrophoneConfig) -> Boolean
        @Suppress("UNCHECKED_CAST")
        val onReleased = AndroidMediaSink::class.java
            .getDeclaredField("onMicrophoneReleased")
            .apply { isAccessible = true }
            .get(realSink) as (AudioStreamId) -> Unit

        val streamId = AudioStreamId(100, "telephony")
        val micConfig = MicrophoneConfig(
            audioType = "telephony",
            sampleRate = 16_000,
            channels = 1,
            payloadType = 100,
            frameMillis = 20,
            host = java.net.InetAddress.getLoopbackAddress(),
            port = 9,
            key = ByteArray(32),
        )

        fakeGate.acquireResult = false
        assertFalse(beforeStart(streamId, micConfig))
        assertEquals(listOf("100:telephony"), fakeGate.acquiredKeys)

        fakeGate.acquireResult = true
        assertTrue(beforeStart(streamId, micConfig))
        onReleased(streamId)
        assertEquals(listOf("100:telephony"), fakeGate.releasedKeys)
        session.close()
        assertEquals(listOf("gate.close"), lifecycleEvents)

        // Separate close-order check: sink.close() must complete BEFORE microphoneGate.close().
        val orderedEvents = mutableListOf<String>()
        val orderedGate = FakeMicrophoneGate(orderedEvents)
        val mockSink = mock(AndroidMediaSink::class.java)
        doAnswer {
            orderedEvents += "sink.close"
            null
        }.`when`(mockSink).close()
        val orderedSession = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mockSink },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> FakeAudioSource() },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
                createMicrophoneGate = { _, _ -> orderedGate },
            ),
        )
        orderedSession.start(800, 480)
        orderedSession.close()
        assertEquals(listOf("sink.close", "gate.close"), orderedEvents)
    }

    @Test
    fun stopForReconnectClosesBluetoothAudioWithoutHfpRestoreAndUpdatesSessionActiveOnEndedOrError() {
        var capturedListener: AirPlaySessionListener? = null
        val bluetoothAudio = FakeBluetoothAudio()
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                controller
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> FakeAudioSource() },
                createBluetoothAudio = { _, _ -> bluetoothAudio },
            ),
        )

        session.start(800, 480)
        assertTrue(session.isSessionActiveOrConnecting)

        // onSessionEnded clears isSessionActiveOrConnecting even before close() tears down controller.
        val airPlaySession = mock(AirPlaySession::class.java)
        capturedListener!!.onSessionActive(airPlaySession)
        assertTrue(session.isSessionActiveOrConnecting)
        capturedListener!!.onSessionEnded(airPlaySession)
        assertFalse(session.isSessionActiveOrConnecting)

        // onTransportError also clears isSessionActiveOrConnecting immediately.
        session.stopForReconnect(restoreBluetoothHfp = false)
        assertEquals(1, bluetoothAudio.closes)
        assertEquals(false, bluetoothAudio.lastRestoreHfp)
        assertFalse(session.isControllerRunning)

        val bluetoothAudio2 = FakeBluetoothAudio()
        val session2 = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                mock(CarPlayController::class.java)
            },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> FakeAudioSource() },
                createBluetoothAudio = { _, _ -> bluetoothAudio2 },
            ),
        )
        session2.start(800, 480)
        assertTrue(session2.isSessionActiveOrConnecting)
        capturedListener!!.onTransportError("socket closed")
        assertFalse(session2.isSessionActiveOrConnecting)
        session2.close()
        assertEquals(true, bluetoothAudio2.lastRestoreHfp)
    }

    @Test
    fun setNightModeAndApplyLiveDockDelegateToControllerOffCallerThread() {
        val settings = Ntda3SettingsStore(context())
        val previousDock = settings.dock
        settings.dock = Ntda3Dock.DRIVER_SIDE
        try {
            val mocks = startWithMockController()
            val controller = mocks.controller
            val session = mocks.session
            val airPlaySession = mock(AirPlaySession::class.java)
            `when`(controller.setNightMode(false)).thenReturn(true)
            `when`(controller.showViewArea(1)).thenReturn(true)

            assertFalse(session.setNightMode(true))
            verify(controller, never()).setNightMode(true)
            verify(airPlaySession, never()).setNightMode(true)

            mocks.listener.onSessionActive(airPlaySession)
            verify(airPlaySession).setNightMode(true)

            assertTrue(session.setNightMode(false))
            verify(controller).setNightMode(false)
            verify(airPlaySession, never()).setNightMode(false)

            assertTrue(session.applyLiveDock(Ntda3Dock.BOTTOM))
            verify(controller).showViewArea(1)
            verify(airPlaySession, never()).showViewArea(anyInt())
            session.close()
        } finally {
            settings.dock = previousDock
        }
    }

    @Test
    fun sessionListenerDisablesTraceHexDumps() {
        val mocks = startWithMockController()
        assertFalse(mocks.listener.wantsTrace)
        mocks.session.close()
    }

    @Test
    fun isSessionActiveOrConnectingStaysTrueDuringHotspotPreparationAndClearsOnEarlyFailure() {
        writeIdentityFiles()
        var observedConnectingDuringPrepare = false
        lateinit var session: Ntda3CarPlaySession
        val failingBackend = object : HotspotBackend {
            override fun start(): Boolean = false
            override fun prepareWifiDirect(): Boolean {
                observedConnectingDuringPrepare = session.isSessionActiveOrConnecting
                return false
            }

            override fun readCredentials() = null
        }
        session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            hotspotBackends = listOf(failingBackend),
        )

        assertFalse(session.isSessionActiveOrConnecting)
        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.EXISTING_WIFI)
        assertTrue(observedConnectingDuringPrepare)
        assertFalse(session.isSessionActiveOrConnecting)
    }

    @Test
    fun earlyStartFailurePublishesFailedStatusThroughStatusObserver() {
        writeIdentityFiles()
        val observed = mutableListOf<CarPlayStatus>()
        val p2pFailBackend = object : HotspotBackend {
            override fun start(): Boolean = false
            override fun prepareWifiDirect(): Boolean = false
            override fun readCredentials() = null
        }
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            hotspotBackends = listOf(p2pFailBackend),
        )
        session.observeStatus(observed::add)

        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.EXISTING_WIFI)
        assertTrue(observed.any { it is CarPlayStatus.Failed })

        val disabledSession = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            hotspotBackends = listOf(object : HotspotBackend {
                override fun start(): Boolean = false
                override fun prepareWifiDirect(): Boolean = true
                override fun readCredentials() = null
            }),
            p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_DISABLED },
            p2pRecoveryConfig = WifiP2pRecoveryConfig(
                settleTimeoutMillis = 1L,
                recoveryTimeoutMillis = 1L,
                pollMillis = 1L,
            ),
        )
        disabledSession.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        val p2pFailure = runCatching {
            disabledSession.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        }.exceptionOrNull()
        assertTrue("Expected IOException wrapping P2pResetRequiredException", p2pFailure?.cause is P2pResetRequiredException)
        disabledSession.close()
    }

    @Test
    fun prepareWifiP2pForControllerIsSingleOwnerWithoutStartDuplication() {
        writeIdentityFiles()
        var prepareCalls = 0
        val backend = object : HotspotBackend {
            override fun start(): Boolean = false
            override fun prepareWifiDirect(): Boolean {
                prepareCalls++
                return true
            }

            override fun readCredentials() = null
        }
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            hotspotBackends = listOf(backend),
            p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_ENABLED },
        )

        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        assertEquals(0, prepareCalls)

        // Even after a slow cold start (> 2 s), the single controller hook executes once.
        session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        assertEquals(1, prepareCalls)

        // Subsequent mid-session retry runs preparation again cleanly.
        session.prepareWifiP2pForController(isCancelled = { false }, diagnostic = {})
        assertEquals(2, prepareCalls)
        session.close()
    }

    @Test
    fun constructingSessionDoesNotEagerlyTouchDefaultHotspotBackendsAndUsesCorrectAnwAction() {
        val session = Ntda3CarPlaySession(context(), {}, {})
        val lazyDelegate = Ntda3CarPlaySession::class.java
            .getDeclaredField("resolvedHotspotBackends\$delegate")
            .apply { isAccessible = true }
            .get(session) as Lazy<*>
        assertFalse(lazyDelegate.isInitialized())

        val resolvedQueries = mutableListOf<android.content.Intent>()
        val pm = mock(android.content.pm.PackageManager::class.java)
        `when`(pm.resolveService(org.mockito.ArgumentMatchers.any(), anyInt())).thenAnswer { inv ->
            val intent = inv.arguments[0] as android.content.Intent
            resolvedQueries += intent
            if (intent.action == AnwSocketClient.ACTION && intent.`package` == "com.anwsdk.service") {
                android.content.pm.ResolveInfo()
            } else {
                null
            }
        }
        val wrapped = object : android.content.ContextWrapper(context()) {
            override fun getPackageManager(): android.content.pm.PackageManager = pm
        }
        assertFalse(session.shouldUseStandardAndroidBluetooth(wrapped))
        assertEquals(listOf(AnwSocketClient.ACTION), resolvedQueries.map { it.action })
    }

    private enum class FakeApp { RADIO, USB_MUSIC }

    private class FakeAudioSource : HsaeAudioSource(FakeSourceApi::class.java, FakeApp::class.java, {}) {
        var switchCalls = 0
        var releaseCalls = 0
        override fun switchToAndroidAudio(): Boolean { switchCalls++; return true }
        override fun releaseAndroidAudio(): Boolean { releaseCalls++; return true }
    }

    private class FakeSourceApi {
        @Suppress("unused")
        fun getCurrentSource(): FakeApp = FakeApp.RADIO
    }

    private class FakeBluetoothAudio : HsaeBluetoothAudio(
        bridgeProvider = { error("unused in FakeBluetoothAudio") },
        onStatus = {},
        executor = java.util.concurrent.Executor { it.run() },
    ) {
        val suppressReasons = mutableListOf<String>()
        var restoreCalls = 0
        var lastRestoreHfpArg: Boolean? = null
        var closes = 0
        var lastRestoreHfp: Boolean? = null
        override fun suppressForCarPlay(reason: String) { suppressReasons += reason }
        override fun restoreAfterCarPlay() = restoreAfterCarPlay(true)
        override fun restoreAfterCarPlay(restoreHfp: Boolean) {
            restoreCalls++
            lastRestoreHfpArg = restoreHfp
        }
        override fun close(restoreHfp: Boolean) {
            closes++
            lastRestoreHfp = restoreHfp
        }
    }

    private class FakeHmiKeys : HsaeHmiKeys(ClassLoader.getSystemClassLoader(), {}, {}) {
        var starts = 0
        var closes = 0
        override fun start(): Boolean { starts++; return true }
        override fun close() { closes++ }
    }

    private class FakeVoiceProbe : HsaeVoiceProbe(ClassLoader.getSystemClassLoader(), {}) {
        var starts = 0
        var closes = 0
        override fun start(): Boolean { starts++; return true }
        override fun close() { closes++ }
    }

    private class FakeVoiceKeyHandoff(
        val isActive: () -> Boolean,
        val onPressed: () -> Unit,
        private val shouldStart: Boolean = true,
    ) : HsaeVoiceKeyHandoff(ClassLoader.getSystemClassLoader(), {}, isActive, onPressed) {
        var starts = 0
        var closes = 0
        var shortPressObservations = 0
        override fun start(): Boolean { starts++; return shouldStart }
        override fun close() { closes++ }
        override fun onWheelShortPressObserved() { shortPressObservations++ }
    }

    private class FakeWheelKeyLogReader(
        val isActive: () -> Boolean,
        val onAction: (HsaeWheelKeyLogReader.WheelKeyAction) -> Unit,
    ) : HsaeWheelKeyLogReader(
        packageName = "com.shilapi.niplay.ntda3",
        hasPermission = { false },
        onDiagnostic = {},
        isCarPlayActive = isActive,
        onWheelKey = onAction,
    ) {
        var starts = 0
        var closes = 0
        override fun start(): Boolean { starts++; return true }
        override fun close() { closes++ }
    }

    private class FakeReverseStatus : HsaeReverseStatus(ClassLoader.getSystemClassLoader(), {}) {
        var starts = 0
        var closes = 0
        override fun start(onStateChange: (HsaeReverseStatus.State) -> Unit): Boolean {
            starts++
            return true
        }
        override fun close() { closes++ }
    }

    private class FakeMicrophoneGate(
        private val events: MutableList<String>,
    ) : HsaeMicrophoneGate(ClassLoader.getSystemClassLoader(), {}) {
        var acquireResult = true
        val acquiredKeys = mutableListOf<String>()
        val releasedKeys = mutableListOf<String>()

        override fun acquire(streamKey: String): Boolean {
            acquiredKeys += streamKey
            return acquireResult
        }

        override fun release(streamKey: String) {
            releasedKeys += streamKey
        }

        override fun close() {
            events += "gate.close"
            super.close()
        }
    }

    private companion object {
        /** Synthetic pairing identifiers: no real Mfi or controller key is used or read. */
        const val CONTROLLER_IDENTIFIER = "synthetic-controller-1"
        const val SECOND_CONTROLLER_IDENTIFIER = "synthetic-controller-2"
    }

    private fun startableSession(
        statuses: MutableList<String>,
        controllers: MutableList<CarPlayController>,
    ) = Ntda3CarPlaySession(context(), statuses::add, {},
        installIdentity = { identityDirectory },
        sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
        controllerFactory = { _, _, _, _, _, _, _ ->
            mock(CarPlayController::class.java).also(controllers::add)
        },
        vendorSeams = Ntda3VendorSeams(
            hsaeLoader = { ClassLoader.getSystemClassLoader() },
            createHmiKeys = { _, _, _ -> FakeHmiKeys() },
            createVoiceProbe = { _, _ -> FakeVoiceProbe() },
            createReverseStatus = { _, _ -> FakeReverseStatus() },
        ))

    private fun airPlayPreferences() = context().getSharedPreferences(
        Ntda3AirPlayPersistence.PREFERENCES, Context.MODE_PRIVATE)

    private fun utf8(value: String) = value.toByteArray(Charsets.UTF_8).map { it.toInt() }.toIntArray()

    private fun tlv(type: Int, vararg value: Int): ByteArray {
        val length = value.size + 4
        return byteArrayOf((length ushr 8).toByte(), length.toByte(),
            (type ushr 8).toByte(), type.toByte()) + value.map { it.toByte() }.toByteArray()
    }

    private fun writeIdentityFiles() = Unit

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private fun registerFakeAnwService(ctx: Context) {
        val intent = android.content.Intent(AnwSocketClient.ACTION)
            .setPackage("com.anwsdk.service")
        val resolveInfo = android.content.pm.ResolveInfo().apply {
            serviceInfo = android.content.pm.ServiceInfo().apply {
                packageName = "com.anwsdk.service"
                name = "com.anwsdk.service.AnwPhoneLinkService"
            }
        }
        @Suppress("DEPRECATION")
        org.robolectric.Shadows.shadowOf(ctx.packageManager).addResolveInfoForIntent(intent, resolveInfo)
    }

    @Test
    fun onSessionEndedRestoresWithoutHfpDuringWirelessRecoveryAndClearsStaleFailureOnActive() {
        writeIdentityFiles()
        val btAudio = FakeBluetoothAudio()
        val observed = mutableListOf<CarPlayStatus>()
        var willRecover = true
        val controller = mock(CarPlayController::class.java)
        `when`(controller.willRecoverWirelessAutomatically()).thenAnswer { willRecover }
        lateinit var listener: AirPlaySessionListener
        lateinit var reporter: (CarPlayStatus) -> Unit
        val session = Ntda3CarPlaySession(
            context(),
            {},
            {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, sListener, _, onStatus ->
                listener = sListener
                reporter = onStatus
                controller
            },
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
        session.observeStatus(observed::add)
        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        assertTrue(session.awaitVendorSeamsForTest(3_000L))

        val airPlaySession = mock(AirPlaySession::class.java)
        reporter(CarPlayStatus.Failed("transient disconnect"))
        assertFalse(session.isSessionActiveOrConnecting)
        assertEquals(1, btAudio.restoreCalls)
        assertEquals(true, btAudio.lastRestoreHfpArg)

        listener.onSessionActive(airPlaySession)
        assertTrue(session.isSessionActiveOrConnecting)
        assertTrue(observed.none { it == CarPlayStatus.WirelessActive })
        reporter(CarPlayStatus.WirelessActive)
        assertEquals(CarPlayStatus.WirelessActive, observed.last())
        assertTrue(session.isSessionActiveOrConnecting)

        // While controller auto-recovery is active, restoreAfterCarPlay must pass restoreHfp = false.
        listener.onSessionEnded(airPlaySession)
        assertEquals(2, btAudio.restoreCalls)
        assertEquals(false, btAudio.lastRestoreHfpArg)

        // Once controller recovery budget is exhausted, restoreAfterCarPlay passes restoreHfp = true.
        willRecover = false
        listener.onSessionActive(airPlaySession)
        listener.onSessionEnded(airPlaySession)
        assertEquals(3, btAudio.restoreCalls)
        assertEquals(true, btAudio.lastRestoreHfpArg)

        // reconnect() and forceReconnect() close with restoreHfp = false.
        session.forceReconnect(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        assertEquals(false, btAudio.lastRestoreHfp)
    }

    @Test
    fun wiredAutomaticRecoveryStopsAfterThreeBoundedAttemptsAndEnsureStartedHandlesControlEnded() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val mocks = startWithMockController(
            transport = CarPlayTransport.WIRED,
            schedule = { delay, action -> scheduled += delay to action },
        )

        repeat(4) {
            mocks.statusReporter(CarPlayStatus.Failed("usb drop #$it"))
        }
        assertEquals(listOf(2_000L, 5_000L, 10_000L), scheduled.map { it.first })

        // ControlEnded clears ensureStarted active-session block so a retry actually reconnects.
        mocks.statusReporter(CarPlayStatus.ControlEnded)
        assertTrue(mocks.session.ensureStarted(800, 480, CarPlayTransport.WIRED))
        verify(mocks.controller).reconnectIphone()

        // Active session with isCarPlayActive == true keeps ensureStarted idempotent even if a stale
        // failure arrived earlier.
        val airPlaySession = mock(AirPlaySession::class.java)
        mocks.listener.onSessionActive(airPlaySession)
        assertFalse(mocks.session.ensureStarted(800, 480, CarPlayTransport.WIRED))
    }
}
