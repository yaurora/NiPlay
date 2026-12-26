package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3DisplayAndAudioSettingsTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun nightModeScheduleHandlesOvernightAndDaytimeWindows() {
        // Overnight 19:00 -> 07:00
        assertTrue(Ntda3NightMode.isScheduledNight(20 * 60, 19 * 60, 7 * 60))
        assertTrue(Ntda3NightMode.isScheduledNight(2 * 60, 19 * 60, 7 * 60))
        assertFalse(Ntda3NightMode.isScheduledNight(12 * 60, 19 * 60, 7 * 60))
        assertFalse(Ntda3NightMode.isScheduledNight(7 * 60, 19 * 60, 7 * 60))

        // Same-day 08:00 -> 17:00
        assertTrue(Ntda3NightMode.isScheduledNight(10 * 60, 8 * 60, 17 * 60))
        assertFalse(Ntda3NightMode.isScheduledNight(18 * 60, 8 * 60, 17 * 60))
    }

    @Test
    fun nightModeAppliesImmediatelyWithoutBannerWhileScaleShowsBannerWithoutDroppingSession() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            `when`(session.isCarPlayActive).thenReturn(true)
            `when`(session.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            `when`(session.reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
            `when`(session.setNightMode(true)).thenReturn(true)
            `when`(session.applyLiveDock(Ntda3Dock.DRIVER_SIDE)).thenReturn(true)

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.niplay_display_settings)).performClick()
            val displayPage = field<ViewGroup>(activity, "displayPage")

            findButton(displayPage, activity.getString(R.string.settings_night_mode_night)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            verify(session).setNightMode(true)
            assertEquals(View.GONE, reconnectBanner(displayPage, activity).visibility)

            findButton(displayPage, activity.getString(R.string.settings_percent, 125)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(125, Ntda3SettingsStore(activity).displayScalePercent)
            assertEquals(View.VISIBLE, reconnectBanner(displayPage, activity).visibility)
            assertTrue(mockingDetails(session).invocations.none {
                it.method.name == "reconnect" || it.method.name == "forceReconnect"
            })

            // Explicit user confirmation via Reconnect now calls forceReconnect.
            findButton(reconnectBanner(displayPage, activity), activity.getString(R.string.settings_reconnect_now))
                .performClick()
            val deadline = System.nanoTime() + 2_000_000_000L
            while (mockingDetails(session).invocations.none { it.method.name == "forceReconnect" } &&
                System.nanoTime() < deadline
            ) {
                Thread.sleep(10)
            }
            assertTrue(mockingDetails(session).invocations.any { it.method.name == "forceReconnect" })
            activity.finish()
        }
    }

    @Test
    fun revertingPendingRestartChangeClearsReconnectBanner() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            `when`(session.isCarPlayActive).thenReturn(true)

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.niplay_display_settings)).performClick()
            val displayPage = field<ViewGroup>(activity, "displayPage")

            findButton(displayPage, activity.getString(R.string.settings_percent, 125)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, reconnectBanner(displayPage, activity).visibility)

            findButton(displayPage, activity.getString(R.string.settings_percent, 100)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, reconnectBanner(displayPage, activity).visibility)
            activity.finish()
        }
    }

    @Test
    fun drivingSideLivesInVehiclePageAndTracksSessionBaseline() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            `when`(session.isCarPlayActive).thenReturn(true)

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.niplay_vehicle_data)).performClick()
            val vehiclePage = field<ViewGroup>(activity, "vehiclePage")

            findButton(vehiclePage, activity.getString(R.string.settings_driving_side_right)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(Ntda3SettingsStore(activity).rightHandDrive)
            assertEquals(View.VISIBLE, reconnectBanner(vehiclePage, activity).visibility)

            findButton(vehiclePage, activity.getString(R.string.settings_driving_side_left)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(Ntda3SettingsStore(activity).rightHandDrive)
            assertEquals(View.GONE, reconnectBanner(vehiclePage, activity).visibility)
            activity.finish()
        }
    }

    @Test
    fun switchingLanguageInAboutRebuildsOverlayWithoutRecreatingOrDroppingSession() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().single()
            `when`(session.isCarPlayActive).thenReturn(true)

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.settings_about_title)).performClick()
            findButton(field(activity, "aboutPage"), activity.getString(R.string.settings_language_zh)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(activity.isFinishing)
            assertEquals(1, construction.constructed().size)
            assertTrue(mockingDetails(session).invocations.none { it.method.name == "close" })
            assertEquals(View.VISIBLE, field<ViewGroup>(activity, "aboutPage").visibility)
            activity.finish()
        }
    }

    @Test
    fun dockSwitchUsesLiveViewAreaWhenSessionReportsSupportedAndBannersOtherwise() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            `when`(session.isCarPlayActive).thenReturn(true)
            `when`(session.applyLiveDock(Ntda3Dock.DRIVER_SIDE)).thenReturn(true)
            `when`(session.applyLiveDock(Ntda3Dock.BOTTOM)).thenReturn(false)

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.niplay_display_settings)).performClick()
            val displayPage = field<ViewGroup>(activity, "displayPage")

            findButton(displayPage, activity.getString(R.string.settings_dock_driver)).performClick()
            verify(session).applyLiveDock(Ntda3Dock.DRIVER_SIDE)
            assertEquals(View.GONE, reconnectBanner(displayPage, activity).visibility)

            findButton(displayPage, activity.getString(R.string.settings_dock_bottom)).performClick()
            verify(session).applyLiveDock(Ntda3Dock.BOTTOM)
            assertEquals(View.VISIBLE, reconnectBanner(displayPage, activity).visibility)
            activity.finish()
        }
    }

    @Test
    fun navigationAttenuationWrapsCleanlyIntoTwoRowsAndAudioSwitchesUseBentoToggleStyle() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.settings_audio_title)).performClick()
            val audioPage = field<ViewGroup>(activity, "audioPage")

            val minAttenuationButton = findButton(audioPage, activity.getString(R.string.settings_audio_db_format, -20))
            assertEquals(1, minAttenuationButton.maxLines)
            val secondRow = minAttenuationButton.parent as ViewGroup
            val segmentContainer = secondRow.parent as ViewGroup
            assertEquals(2, segmentContainer.childCount)
            assertEquals(4, (segmentContainer.getChildAt(0) as ViewGroup).childCount)
            assertEquals(3, secondRow.childCount)

            val bufferedSwitch = findCheckBox(audioPage, activity.getString(R.string.settings_audio_buffered_main))
            assertTrue(bufferedSwitch is Ntda3SwitchCheckBox)
            activity.finish()
        }
    }

    @Test
    fun audioSettingsUpdateLiveAttenuationAndPersistForNextSession() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            `when`(session.isCarPlayActive).thenReturn(true)

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.settings_audio_title)).performClick()
            val audioPage = field<ViewGroup>(activity, "audioPage")

            findButton(audioPage, activity.getString(R.string.settings_audio_db_format, -6)).performClick()
            verify(session).setNavigationAttenuationDb(-6)
            assertEquals(-6, Ntda3SettingsStore(activity).navigationAttenuationDb)

            findButton(audioPage, activity.getString(R.string.settings_audio_ms_format, 1000)).performClick()
            assertEquals(1000, Ntda3SettingsStore(activity).wirelessMediaBufferMs)
            assertEquals(View.VISIBLE, reconnectBanner(audioPage, activity).visibility)

            findCheckBox(audioPage, activity.getString(R.string.settings_audio_buffered_main)).performClick()
            assertTrue(Ntda3SettingsStore(activity).mainBufferedAudio)
            activity.finish()
        }
    }

    @Test
    fun sessionAppliesScaledDisplayPhysicalSizeFixedDockAndAudioFlagsToAirPlayConfig() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Ntda3Settings(
            displayScalePercent = 125,
            carPlaySize = Ntda3CarPlaySize.LARGE,
            dock = Ntda3Dock.DRIVER_SIDE,
            rightHandDrive = true,
            mainBufferedAudio = true,
            speechWithout8And16Khz = true,
            callAtCallRate = true,
        )
        val tempIdentityDir = File(
            System.getProperty("java.io.tmpdir"),
            "niplay-mfi-test-${System.nanoTime()}",
        ).apply { mkdirs() }
        var capturedConfig: AirPlayConfig? = null
        val controller = mock(CarPlayController::class.java)
        val session = Ntda3CarPlaySession(
            context = context,
            onStatus = {},
            onFirstFrame = {},
            controllerFactory = { _, airPlayConfig, _, _, _, _, _ ->
                capturedConfig = airPlayConfig
                controller
            },
            sinkFactory = { _, _ -> mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java) },
            installIdentity = { tempIdentityDir },
            settingsProvider = { settings },
        )
        try {
            session.reconnect(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRED,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            val config = requireNotNull(capturedConfig)
            assertTrue(config.rightHandDrive)
            assertTrue(config.mainBufferedAudio)
            assertTrue(config.speechWithout8And16Khz)
            assertTrue(config.callAtCallRate)
            assertEquals(44_100, config.entertainmentSampleRate)
            assertEquals(Ntda3AudioProfile.AUDIO_LATENCIES, config.audioLatencies)
            val info = AirPlayInfoPlist.build(config)
            val formats = (info["audioFormats"] as List<*>).map { it as Map<*, *> }
            assertEquals(0x400000, formats.single { it["type"] == 102 }["audioOutputFormats"])
            val latencies = (info["audioLatencies"] as List<*>).map { it as Map<*, *> }
            assertTrue(latencies.any { it["type"] == 100 && it["audioType"] == "media" && it["sampleRate"] == 44_100 && it["outputLatencyMicros"] == 35_000L })
            assertTrue(latencies.any { it["type"] == 101 && it["audioType"] == "default" && it["sampleRate"] == 44_100 && it["outputLatencyMicros"] == 19_891L })
            assertTrue(latencies.any { it["type"] == 100 && it["audioType"] == "telephony" && it["sampleRate"] == 8_000 && it["inputLatencyMicros"] == 1_000L && it["outputLatencyMicros"] == 1_000L })
            assertTrue(latencies.any { it["type"] == 100 && it["audioType"] == "speechRecognition" && it["sampleRate"] == 24_000 && it["inputLatencyMicros"] == 16_200L && it["outputLatencyMicros"] == 30_000L })
            assertTrue(config.main.widthPixels > 1280)
            assertNotNull(config.main.widthPhysicalMm)
            assertEquals(2, config.main.viewAreas?.size)
            assertEquals(AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE, config.main.viewAreas?.get(0)?.dockEdge)
        } finally {
            session.close()
            tempIdentityDir.deleteRecursively()
        }
    }

    private fun reconnectBanner(container: ViewGroup, activity: NiPlayActivity): ViewGroup {
        val btn = findButton(container, activity.getString(R.string.settings_reconnect_now))
        return btn.parent as ViewGroup
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NiPlayActivity, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }

    private fun findCheckBox(root: View, description: String): CheckBox {
        if (root is CheckBox && root.contentDescription?.toString() == description) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findCheckBox(root.getChildAt(index), description) }
            }
        }
        throw AssertionError("CheckBox not found: $description")
    }
}
