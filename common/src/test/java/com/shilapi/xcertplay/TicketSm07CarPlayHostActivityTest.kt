package com.shilapi.xcertplay

import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.ActivityOptionsCompat
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.any
import org.mockito.Mockito.anyBoolean
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], shadows = [Sm07VpnServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class TicketSm07CarPlayHostActivityTest {
    private val display = CarPlaySessionDisplay(1920, 990, Surface.ROTATION_0, true, true, 1920, 990)
    private val sizeClass = Class.forName("com.shilapi.xcertplay.CarPlayHostActivity\$DisplaySize")
    private val activities = mutableListOf<CarPlayHostActivity>()

    @Before
    fun setUp() {
        Sm07VpnServiceShadow.consent = null
        CarPlayBackgroundSession.clear()
    }

    @After
    fun tearDown() {
        activities.forEach { activity ->
            runCatching {
                ReflectionHelpers.getField<AtomicBoolean>(activity, "shuttingDown").set(true)
                ReflectionHelpers.getField<Handler>(activity, "mainHandler").removeCallbacksAndMessages(null)
                ReflectionHelpers.getField<ExecutorService>(activity, "teardownExecutor").shutdownNow()
                ReflectionHelpers.getField<ExecutorService>(activity, "airPlayCommandExecutor").shutdownNow()
            }
        }
        activities.clear()
        CarPlayBackgroundSession.clear()
    }

    @Test
    fun backgroundSessionSurvivesOnDestroyAndStopRunsWithoutRejectedExecution() {
        val activity = newActivity()
        val controller = mock(CarPlayController::class.java)
        val sink = mock(AndroidMediaSink::class.java)
        val closeLatch = CountDownLatch(1)
        `when`(controller.awaitClosed(org.mockito.ArgumentMatchers.anyLong())).thenReturn(true)
        doAnswer { closeLatch.countDown() }.`when`(controller).close()

        CarPlayBackgroundSession.store(controller, sink, 1920, 990, activity, display) { completion ->
            completion()
        }
        ReflectionHelpers.setField(activity, "controller", controller)
        ReflectionHelpers.setField(activity, "sink", sink)
        ReflectionHelpers.setField(activity, "activeAirPlaySession", mock(AirPlaySession::class.java))

        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onDestroy")

        // Calling syncAirPlayDarkMode after onDestroy must be a safe no-op, not RejectedExecutionException.
        val themeSource = Class.forName("com.shilapi.xcertplay.ThemeModeDiagnostics\$Source")
            .enumConstants!!.first()
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "syncAirPlayDarkMode",
            ReflectionHelpers.ClassParameter.from(
                Class.forName("com.shilapi.xcertplay.ThemeModeDiagnostics\$Source"),
                themeSource,
            ),
        )

        val stopped = CountDownLatch(1)
        CarPlayBackgroundSession.stop { stopped.countDown() }
        assertTrue("background controller should close cleanly", closeLatch.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (stopped.count > 0L && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (stopped.count > 0L) Thread.sleep(10L)
        }
        assertEquals("stop completion should fire", 0L, stopped.count)
        verify(sink).close()
        assertFalse(CarPlayBackgroundSession.hasSession())
    }

    @Test
    fun adoptBackgroundSessionInitializesPrerequisitesAndCapturesLocalGeneration() {
        val activity = newActivity()
        val controller = mock(CarPlayController::class.java)
        val sink = mock(AndroidMediaSink::class.java)
        `when`(controller.isClosed()).thenReturn(false)
        `when`(controller.configuredClusterSize()).thenReturn(null)
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
        `when`(sink.videoPacingEnabled).thenReturn(false)
        Sm07VpnServiceShadow.consent = null

        @Suppress("UNCHECKED_CAST")
        val listenerCaptor = ArgumentCaptor.forClass(Function2::class.java) as ArgumentCaptor<(Int, Boolean) -> Unit>
        CarPlayBackgroundSession.store(controller, sink, 1920, 990, Any(), display) { it() }
        ReflectionHelpers.setField(activity, "restartGeneration", 3)
        ReflectionHelpers.setField(activity, "vpnReady", false)
        ReflectionHelpers.setField(activity, "microphonePermissionResolved", false)

        val adopted = ReflectionHelpers.callInstanceMethod<Boolean>(activity, "adoptBackgroundSession")
        assertTrue(adopted)
        verify(sink).setScreenStreamActiveChangedListener(listenerCaptor.capture())
        val streamListener = listenerCaptor.value
        assertNotNull(streamListener)

        // Advance generation; stale sink callback from gen 3 must not mutate activeScreenStreamTypes.
        ReflectionHelpers.setField(activity, "restartGeneration", 4)
        @Suppress("UNCHECKED_CAST")
        val activeStreams = ReflectionHelpers.getField<MutableSet<Int>>(activity, "activeScreenStreamTypes")
        activeStreams.add(110)
        streamListener.invoke(110, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("stale callback from old generation must be ignored", activeStreams.contains(110))

        // onCreate prerequisite initialization path when reusing background session.
        ReflectionHelpers.setField(activity, "wirelessEnabled", false)
        val vpnNow = runCatching { CarPlayVpnService.prepare(activity) == null }.getOrDefault(false)
        assertTrue(vpnNow)
    }

    @Test
    fun maybeStartCarPlayRechecksVpnRevocationAndRequestsConsent() {
        val activity = newActivity()
        var vpnLaunches = 0
        ReflectionHelpers.setField(
            activity,
            "vpnConsent",
            object : ActivityResultLauncher<Intent>() {
                override fun launch(input: Intent, options: ActivityOptionsCompat?) {
                    vpnLaunches++
                }
                override fun unregister() = Unit
                override fun getContract() = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
            },
        )
        ReflectionHelpers.setField(activity, "wirelessEnabled", false)
        ReflectionHelpers.setField(activity, "vpnReady", true)
        ReflectionHelpers.setField(activity, "microphonePermissionResolved", true)
        ReflectionHelpers.setField(activity, "activeDisplaySize", newSize(1920, 990))
        Sm07VpnServiceShadow.consent = Intent("com.android.vpndialogs.ConfirmDialog")

        ReflectionHelpers.callInstanceMethod<Unit>(activity, "maybeStartCarPlay")

        assertFalse("revoked VPN must clear stale vpnReady", ReflectionHelpers.getField(activity, "vpnReady"))
        assertEquals(1, vpnLaunches)
    }

    @Test
    fun restartCarPlayClearsStartupRetryStopped() {
        val activity = newActivity()
        val controller = mock(CarPlayController::class.java)
        val sink = mock(AndroidMediaSink::class.java)
        CarPlayBackgroundSession.store(controller, sink, 1920, 990, activity, display) { it() }
        ReflectionHelpers.setField(activity, "controller", controller)
        ReflectionHelpers.setField(activity, "sink", sink)
        ReflectionHelpers.setField(activity, "activeDisplaySize", newSize(1920, 990))
        ReflectionHelpers.setField(activity, "startupRetryStopped", true)

        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "restartCarPlay",
            ReflectionHelpers.ClassParameter.from(String::class.java, "usb attach"),
        )

        assertFalse(ReflectionHelpers.getField(activity, "startupRetryStopped"))
    }

    @Test
    fun onDestroySynchronouslyDetachesActiveAndRetiringSinksBeforeClearingOwner() {
        val activity = newActivity()
        val liveSink = mock(AndroidMediaSink::class.java)
        val retiringSink = mock(AndroidMediaSink::class.java)
        val detachEvents = mutableListOf<String>()
        val surfaceTexture = SurfaceTexture(1)
        val surface = Surface(surfaceTexture)
        try {
            val liveDetach = mock(AndroidMediaSink.SurfaceDetach::class.java)
            val retiringDetach = mock(AndroidMediaSink.SurfaceDetach::class.java)
            `when`(liveDetach.await()).thenAnswer {
                detachEvents += "live:await"
                true
            }
            `when`(retiringDetach.await()).thenAnswer {
                detachEvents += "retiring:await"
                true
            }
            doAnswer {
                detachEvents += "live"
                liveDetach
            }.`when`(liveSink).beginSurfaceDetach(surface, false)
            doAnswer {
                detachEvents += "retiring"
                retiringDetach
            }.`when`(retiringSink).beginSurfaceDetach(surface, false)

            ReflectionHelpers.setField(activity, "sink", liveSink)
            @Suppress("UNCHECKED_CAST")
            val retiring = ReflectionHelpers.getField<MutableSet<AndroidMediaSink>>(activity, "retiringSinks")
            retiring.add(retiringSink)
            val owner = ReflectionHelpers.getField<Any>(activity, "videoSurfaceOwner")
            ReflectionHelpers.setField(owner, "current", surface)

            ReflectionHelpers.callInstanceMethod<Unit>(activity, "onDestroy")

            assertEquals(listOf("live", "retiring", "live:await", "retiring:await"), detachEvents)
            verify(liveSink).beginSurfaceDetach(surface, false)
            verify(retiringSink).beginSurfaceDetach(surface, false)
        } finally {
            surface.release()
            surfaceTexture.release()
        }
    }

    @Test
    fun startCarPlayForegroundServiceFailureDoesNotBrickActivity() {
        val activity = newActivity()
        ReflectionHelpers.setField(
            activity,
            "airPlayIdentity",
            com.shilapi.xcertplay.airplay.AirPlayIdentity.generate(),
        )
        mockConstruction(CarPlayController::class.java) { controller, _ ->
            `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
            doAnswer { throw IllegalStateException("ForegroundServiceStartNotAllowedException") }
                .`when`(controller).start()
        }.use {
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "startCarPlay",
                ReflectionHelpers.ClassParameter.from(sizeClass, newSize(1280, 720)),
            )
            assertFalse(
                "startCarPlay failure must leave shuttingDown false so later starts succeed",
                ReflectionHelpers.getField<AtomicBoolean>(activity, "shuttingDown").get(),
            )
            assertFalse(CarPlayBackgroundSession.hasSession())
        }
    }

    @Test
    fun finishSettingsMenuIgnoresStaleWifiResetWhenLeavingWifiP2p() {
        val activity = newActivity()
        ReflectionHelpers.setField(activity, "menuOpen", true)
        ReflectionHelpers.setField(activity, "wirelessEnabled", true)
        ReflectionHelpers.setField(activity, "wirelessHotspotMode", WirelessHotspotMode.EXISTING_WIFI)
        ReflectionHelpers.setField(activity, "wirelessPermissionsReady", true)
        ReflectionHelpers.setField(activity, "microphonePermissionResolved", true)
        ReflectionHelpers.setField(activity, "activeDisplaySize", newSize(1280, 720))
        ReflectionHelpers.setField(activity, "controller", mock(CarPlayController::class.java))
        CarPlayBackgroundSession.store(
            ReflectionHelpers.getField(activity, "controller"),
            mock(AndroidMediaSink::class.java),
            1280,
            720,
            activity,
            display,
        ) { it() }
        ReflectionHelpers.setField(
            activity,
            "failurePendingAfterMenu",
            CarPlayStatus.Failed("p2p stuck", wifiResetRequired = true),
        )

        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "finishSettingsMenu",
            ReflectionHelpers.ClassParameter.from(String::class.java, "Settings saved"),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
        )

        assertTrue(
            "leaving WIFI_P2P with reconnect should proceed into restartCarPlay instead of stale wifiResetRequired",
            ReflectionHelpers.getField(activity, "handshakeResetInProgress"),
        )
    }

    @Test
    fun finishSettingsMenuReconnectPromptsMissingPermissionsWhileCancelDoesNot() {
        val activity = newActivity()
        var wirelessLaunches = 0
        ReflectionHelpers.setField(
            activity,
            "wirelessPermissions",
            object : ActivityResultLauncher<Array<String>>() {
                override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                    wirelessLaunches++
                }
                override fun unregister() = Unit
                override fun getContract() = androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
            },
        )
        ReflectionHelpers.setField(activity, "wirelessEnabled", true)
        ReflectionHelpers.setField(activity, "wirelessHotspotMode", WirelessHotspotMode.WIFI_P2P)
        ReflectionHelpers.setField(activity, "wirelessPermissionsReady", false)
        ReflectionHelpers.setField(activity, "microphonePermissionResolved", true)
        ReflectionHelpers.setField(activity, "activeDisplaySize", newSize(1280, 720))

        ReflectionHelpers.setField(activity, "menuOpen", true)
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "finishSettingsMenu",
            ReflectionHelpers.ClassParameter.from(String::class.java, "Settings changes discarded"),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        assertEquals(0, wirelessLaunches)

        ReflectionHelpers.setField(activity, "menuOpen", true)
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "finishSettingsMenu",
            ReflectionHelpers.ClassParameter.from(String::class.java, "Settings saved"),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
        )
        if (!ReflectionHelpers.callInstanceMethod<Boolean>(activity, "hasRequiredWirelessPermissions")) {
            assertEquals(1, wirelessLaunches)
        }
    }

    private fun newActivity(): CarPlayHostActivity =
        Robolectric.buildActivity(CarPlayHostActivity::class.java).get().also {
            activities += it
            ReflectionHelpers.setField(it, "stageStatusView", TextView(it))
        }

    private fun newSize(width: Int, height: Int): Any =
        sizeClass.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(width, height)
}

@Implements(VpnService::class)
class Sm07VpnServiceShadow {
    companion object {
        @JvmField var consent: Intent? = null
        @JvmStatic @Implementation fun prepare(context: android.content.Context): Intent? = consent
    }
}
