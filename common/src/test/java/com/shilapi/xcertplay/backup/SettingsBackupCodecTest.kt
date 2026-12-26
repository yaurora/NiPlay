package com.shilapi.xcertplay.backup

import android.content.Context
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.AppLocale
import com.shilapi.xcertplay.CarPlayDock
import com.shilapi.xcertplay.CarPlayPicture
import com.shilapi.xcertplay.CarPlayRotation
import com.shilapi.xcertplay.DiLink51ClusterLayout
import com.shilapi.xcertplay.InterfaceSize
import com.shilapi.xcertplay.NavigationWheelSettings
import com.shilapi.xcertplay.SidePanelSettings
import com.shilapi.xcertplay.SplitScreenSettings
import com.shilapi.xcertplay.WheelKey
import com.shilapi.xcertplay.WheelZoomSettings
import com.shilapi.xcertplay.hud.BydClusterProjectionShape
import com.shilapi.xcertplay.hud.BydOemClusterHold
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.media.AmbientColorMode
import com.shilapi.xcertplay.media.AmbientColorSource
import com.shilapi.xcertplay.media.AmbientColorSpeed
import com.shilapi.xcertplay.media.AmbientIdleBehavior
import com.shilapi.xcertplay.media.AmbientMusicSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.setup.DiLinkGeneration
import com.shilapi.xcertplay.transport.EvChargingConnectors
import com.shilapi.xcertplay.update.UpdateAvailability
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsBackupCodecTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    @Test
    fun navigationPromptAudioFocusTravelsWithTheAudioFocusSettings() {
        AirPlayPersistence.saveNavigationPromptAudioFocus(context, true)
        val document = JSONObject(String(SettingsBackupCodec.export(context, "0.2.22")))
        val airplay = document.getJSONObject("settings").getJSONObject("xcertplay_airplay")
        assertTrue(airplay.getBoolean("navigation_prompt_audio_focus"))
    }

    @Test
    fun exportOmitsSensitiveAndNavigationKeys() {
        prefs("xcertplay_airplay").edit()
            .putInt("display_fps", 60)
            .putInt("black_corner_radius_dp", 24)
            .putString("identity_private", "secret")
            .putString("manual_hotspot_passphrase", "wifi-pass")
            .putStringSet("pairing_ids", setOf("pair-1"))
            .putString("pairing.0F7A", "a1b2")
            .putString("manual_hotspot_ssid", "car-ap")
            .putString("mfi_target", "REMOTE")
            .putBoolean("cluster_map_enabled", true)
            .apply()
        prefs("diplay").edit()
            .putBoolean("auto_connect", true)
            .putString("page", "settings")
            .putString("phone_name", "iphone-of-owner")
            .apply()
        prefs("carplay_picture").edit().putInt("brightness", 80).apply()
        val document = JSONObject(String(SettingsBackupCodec.export(context, "0.2.17")))
        assertEquals(SettingsBackupCodec.FORMAT, document.getString("format"))
        assertEquals(SettingsBackupCodec.VERSION, document.getInt("version"))
        val airplay = document.getJSONObject("settings").getJSONObject("xcertplay_airplay")
        assertEquals(60, airplay.getInt("display_fps"))
        assertEquals(24, airplay.getInt("black_corner_radius_dp"))
        assertTrue(airplay.getBoolean("cluster_map_enabled"))
        assertFalse(airplay.has("manual_hotspot_ssid"))
        assertFalse(airplay.has("pairing.0F7A"))
        assertFalse(airplay.has("mfi_target"))
        assertFalse(airplay.has("identity_private"))
        assertFalse(airplay.has("manual_hotspot_passphrase"))
        assertFalse(airplay.has("pairing_ids"))
        val diplay = document.getJSONObject("settings").getJSONObject("diplay")
        assertTrue(diplay.getBoolean("auto_connect"))
        assertFalse(diplay.has("page"))
        assertFalse(diplay.has("phone_name"))
        assertEquals(80, document.getJSONObject("settings").getJSONObject("carplay_picture").getInt("brightness"))
        assertFalse(document.getJSONObject("settings").has("diplay_car_hotspot"))
    }

    @Test
    fun importAppliesKnownKeysAndSkipsUnknownOrForbidden() {
        val document = """
            {"format": "diplay-settings", "version": 1, "settings": {
              "xcertplay_airplay": {"display_fps": 48, "brand_new_key": 7, "manual_hotspot_passphrase": "x",
                "pairing.attacker": "00ff"},
              "diplay": {"auto_connect": true, "page": "about"},
              "carplay_picture": {"brightness": 66}
            }}
        """.trimIndent()
        val outcome = SettingsBackupCodec.import(context, document.toByteArray())
        assertEquals(false, outcome.invalid)
        assertEquals(3, outcome.applied)
        assertEquals(4, outcome.skipped)
        assertEquals(48, prefs("xcertplay_airplay").getInt("display_fps", 0))
        assertFalse(prefs("xcertplay_airplay").contains("manual_hotspot_passphrase"))
        // Only listed settings travel: an imported file cannot add an iPhone pairing key or any unknown key.
        assertFalse(prefs("xcertplay_airplay").contains("pairing.attacker"))
        assertFalse(prefs("xcertplay_airplay").contains("brand_new_key"))
        assertEquals(true, prefs("diplay").getBoolean("auto_connect", false))
        assertFalse(prefs("diplay").contains("page"))
        assertEquals(66, prefs("carplay_picture").getInt("brightness", 0))
    }

    // Each of these is saved under a name the list did not have, so an export left it behind: the
    // resolution percentage (the list had only its older key) and settings added after the list.
    @Test
    fun aFreshUnitGetsBackTheResolutionAndTheNewerSettings() {
        AirPlayPersistence.saveDisplayScalePercent(context, 85)
        AirPlayPersistence.saveAmbientDelaySeconds(context, 10)
        AirPlayPersistence.saveNavigationAudioAttenuationDb(context, -8)
        AirPlayPersistence.saveCallSpeakerphone(context, true)
        AirPlayPersistence.saveLegacyClusterEnabled(context, true)
        AirPlayPersistence.saveLauncherBubble(context, true)
        AirPlayPersistence.saveLauncherBubbleSize(context, 16)
        val document = SettingsBackupCodec.export(context, "0.2.21")
        prefs("xcertplay_airplay").edit().clear().commit()

        assertFalse(SettingsBackupCodec.import(context, document).invalid)

        assertEquals(85, AirPlayPersistence.loadDisplayScalePercent(context))
        assertEquals(10, AirPlayPersistence.loadAmbientDelaySeconds(context))
        assertEquals(-8, AirPlayPersistence.loadNavigationAudioAttenuationDb(context))
        assertTrue(AirPlayPersistence.loadCallSpeakerphone(context))
        assertTrue(AirPlayPersistence.loadLegacyClusterEnabled(context))
        assertTrue(AirPlayPersistence.loadLauncherBubble(context))
        assertEquals(16, AirPlayPersistence.loadLauncherBubbleSize(context))
    }

    @Test
    fun importedPictureAndHotspotFilesTakeOnlyTheirOwnKeys() {
        val document = """
            {"format": "diplay-settings", "version": 1, "settings": {
              "carplay_picture": {"brightness": 10, "contrast": 120, "saturation": 90, "warmth": -5, "planted_key": "x"},
              "diplay_car_hotspot": {"auto_enable": true, "config_write": true, "planted_key": true}
            }}
        """.trimIndent()
        val outcome = SettingsBackupCodec.import(context, document.toByteArray())
        assertEquals(6, outcome.applied)
        assertEquals(2, outcome.skipped)
        assertEquals(10, prefs("carplay_picture").getInt("brightness", 0))
        assertEquals(120, prefs("carplay_picture").getInt("contrast", 0))
        assertEquals(90, prefs("carplay_picture").getInt("saturation", 0))
        assertEquals(-5, prefs("carplay_picture").getInt("warmth", 0))
        assertTrue(prefs("diplay_car_hotspot").getBoolean("auto_enable", false))
        assertTrue(prefs("diplay_car_hotspot").getBoolean("config_write", false))
        assertFalse(prefs("carplay_picture").contains("planted_key"))
        assertFalse(prefs("diplay_car_hotspot").contains("planted_key"))
    }

    @Test
    fun anImportedPictureValueOfAnotherTypeNeverReachesTheReaderOfThatKey() {
        // On a fresh install the key does not exist yet, so nothing tells the codec its type. The reader calls getInt.
        for (wrong in listOf("\"x\"", "1.5", "99999999999", "true")) {
            prefs("carplay_picture").edit().clear().commit()
            SettingsBackupCodec.import(context, """{"format": "diplay-settings", "version": 1, "settings": {"carplay_picture": {"brightness": $wrong}}}""".toByteArray())
            CarPlayPicture.value(prefs("carplay_picture"), "brightness") // ClassCastException when a String, Float or Long was stored
        }
    }

    @Test
    fun anImportedHotspotValueOfAnotherTypeNeverReachesTheReaderOfThatKey() {
        for (wrong in listOf("\"yes\"", "1", "1.5")) {
            prefs("diplay_car_hotspot").edit().clear().commit()
            SettingsBackupCodec.import(context, """{"format": "diplay-settings", "version": 1, "settings": {"diplay_car_hotspot": {"auto_enable": $wrong, "config_write": $wrong}}}""".toByteArray())
            CarHotspotSettings.enabled(context) // ClassCastException when a String, Int or Float was stored
            CarHotspotSettings.configWrite(context)
        }
    }

    @Test
    fun exportKeepsUnlistedKeysOfPictureAndHotspotFilesOut() {
        prefs("carplay_picture").edit().putInt("brightness", 5).putString("stray", "x").apply()
        prefs("diplay_car_hotspot").edit().putBoolean("auto_enable", true).putString("stray", "x").apply()
        val settings = JSONObject(String(SettingsBackupCodec.export(context, "0.2.22"))).getJSONObject("settings")
        assertEquals(5, settings.getJSONObject("carplay_picture").getInt("brightness"))
        assertTrue(settings.getJSONObject("diplay_car_hotspot").getBoolean("auto_enable"))
        assertFalse(settings.getJSONObject("carplay_picture").has("stray"))
        assertFalse(settings.getJSONObject("diplay_car_hotspot").has("stray"))
    }

    @Test
    fun importRejectsForeignOrNewerDocuments() {
        assertTrue(SettingsBackupCodec.import(context, "{\"format\":\"other\",\"version\":1,\"settings\":{}}".toByteArray()).invalid)
        assertTrue(SettingsBackupCodec.import(context, "{\"format\":\"diplay-settings\",\"version\":99,\"settings\":{}}".toByteArray()).invalid)
        assertTrue(SettingsBackupCodec.import(context, "not json".toByteArray()).invalid)
        assertTrue(SettingsBackupCodec.import(context, "{}".toByteArray()).invalid)
    }

    @Test
    fun importMatchesTypesAgainstStoredValues() {
        prefs("xcertplay_airplay").edit().putInt("display_fps", 60).putBoolean("hevc_enabled", false).apply()
        val document = """
            {"format": "diplay-settings", "version": 1, "settings": {
              "xcertplay_airplay": {"display_fps": "48", "hevc_enabled": true, "display_scale_tenths": 85}
            }}
        """.trimIndent()
        val outcome = SettingsBackupCodec.import(context, document.toByteArray())
        assertEquals(2, outcome.applied)
        assertEquals(1, outcome.skipped)
        assertEquals(60, prefs("xcertplay_airplay").getInt("display_fps", 0))
        assertEquals(true, prefs("xcertplay_airplay").getBoolean("hevc_enabled", true))
        assertEquals(85, prefs("xcertplay_airplay").getInt("display_scale_tenths", 0))
    }

    @Test
    fun importRejectsMissingOrUnsupportedVersions() {
        assertTrue(SettingsBackupCodec.import(context, "{\"format\":\"diplay-settings\",\"settings\":{}}".toByteArray()).invalid)
        assertTrue(SettingsBackupCodec.import(context, "{\"format\":\"diplay-settings\",\"version\":0,\"settings\":{}}".toByteArray()).invalid)
        assertTrue(SettingsBackupCodec.import(context, "{\"format\":\"diplay-settings\",\"version\":-1,\"settings\":{}}".toByteArray()).invalid)
    }

    @Test
    fun importRejectsOutOfRangeOrFractionalNumbers() {
        prefs("xcertplay_airplay").edit()
            .putLong("cluster_test_counter", 5L)
            .putFloat("ui_scale_percent", 1f)
            .putInt("display_fps", 60)
            .apply()
        val document = """
            {"format": "diplay-settings", "version": 1, "settings": {
              "xcertplay_airplay": {"cluster_test_counter": 1.5, "ui_scale_percent": 1e300, "display_fps": 3000000000}
            }}
        """.trimIndent()
        val outcome = SettingsBackupCodec.import(context, document.toByteArray())
        assertEquals(0, outcome.applied)
        assertEquals(3, outcome.skipped)
        assertEquals(5L, prefs("xcertplay_airplay").getLong("cluster_test_counter", 0L))
        assertEquals(1f, prefs("xcertplay_airplay").getFloat("ui_scale_percent", 0f))
        assertEquals(60, prefs("xcertplay_airplay").getInt("display_fps", 0))
    }

    @Test
    fun exportImportRoundTripRestoresValues() {
        prefs("xcertplay_airplay").edit()
            .putInt("display_fps", 60)
            .putBoolean("temporary_system_bars", true)
            .putBoolean("hevc_enabled", true)
            .putString("manual_hotspot_ssid", "car-ap")
            .putInt("ui_scale_percent", 100)
            .apply()
        prefs("diplay_car_hotspot").edit().putBoolean("auto_enable", true).apply()
        val document = SettingsBackupCodec.export(context, "0.2.17")
        prefs("xcertplay_airplay").edit()
            .putInt("display_fps", 30)
            .putBoolean("temporary_system_bars", false)
            .putBoolean("hevc_enabled", false)
            .putString("manual_hotspot_ssid", "changed")
            .putInt("ui_scale_percent", 120)
            .apply()
        prefs("diplay_car_hotspot").edit().putBoolean("auto_enable", false).apply()
        val outcome = SettingsBackupCodec.import(context, document)
        assertEquals(false, outcome.invalid)
        val airplay = prefs("xcertplay_airplay")
        assertEquals(60, airplay.getInt("display_fps", 0))
        assertTrue(airplay.getBoolean("temporary_system_bars", false))
        assertEquals(true, airplay.getBoolean("hevc_enabled", false))
        // The car's hotspot name is not part of a backup.
        assertEquals("changed", airplay.getString("manual_hotspot_ssid", ""))
        assertEquals(100, airplay.getInt("ui_scale_percent", 0))
        assertEquals(true, prefs("diplay_car_hotspot").getBoolean("auto_enable", false))
        assertFalse(airplay.contains("identity_private"))
    }

    @Test
    fun roundTripsExtendedAirPlayDiPlayAndFeatureStores() {
        AirPlayPersistence.saveCallAtCallRate(context, true)
        AirPlayPersistence.saveDebugLogsEnabled(context, true)
        AirPlayPersistence.saveManufacturer(context, "BYD")
        AirPlayPersistence.saveModel(context, "Han")
        AirPlayPersistence.saveOemLabel(context, "MyHan")

        InterfaceSize.save(context, 125)
        AppLocale.save(context, AppLocale.SIMPLIFIED_CHINESE)
        DiLinkGeneration.save(context, DiLinkGeneration.DILINK_4)

        DiLink51ClusterLayout.saveTheme(context, DiLink51ClusterLayout.Theme.MAP)
        DiLink51ClusterLayout.saveAutomatic(context, true)
        DiLink51ClusterLayout.saveContrast(context, DiLink51ClusterLayout.Contrast.DARK)

        BydOutputSettings.setEnabled(context, false)
        BydOutputSettings.setClusterProjectionShape(context, BydClusterProjectionShape.FULL)
        BydOutputSettings.setChargingConnectors(context, EvChargingConnectors.GB_T)
        BydOutputSettings.setLowChargePercent(context, 15)
        BydOutputSettings.setOemClusterHold(context, BydOemClusterHold.COMPONENT)
        BydOutputSettings.setPhoneAudioRoute(context, true)

        AmbientMusicSettings.save(
            context,
            AmbientMusicSettings.Values(
                enabled = true,
                music = false,
                colorMode = AmbientColorMode.SMART,
                speed = AmbientColorSpeed.FAST,
                selectedColors = listOf(2, 9),
                colorCycle = true,
                color = 9,
                brightness = 4,
                area = 2,
                colorSource = AmbientColorSource.ALBUM,
                idle = AmbientIdleBehavior.OFF,
                carRhythm = true,
                carRhythmFeed = true,
            ),
        )

        WheelZoomSettings.setEnabled(context, true)
        WheelZoomSettings.setBehaviour(context, WheelZoomSettings.Behaviour.TIMED)
        WheelZoomSettings.setSiriLongPressOnly(context, true)
        WheelZoomSettings.setSiriDoublePressIntervalMillis(context, 800)
        WheelZoomSettings.assign(context, WheelZoomSettings.Role.SIRI, WheelKey(305, 300, "simulate-keys"))
        NavigationWheelSettings.setEnabled(context, true)

        CarPlayDock.save(context, CarPlayDock.DRIVER_SIDE)
        SidePanelSettings.setEnabled(context, true)
        SidePanelSettings.setSixths(context, 4)
        CarPlayRotation.setEnabled(context, true)
        CarPlayRotation.setPicture(context, CarPlayRotation.Picture.SHARPER)
        SplitScreenSettings.setEnabled(context, true)
        prefs("diplay_split_screen").edit()
            .putFloat("portrait_screen_width", 1f)
            .putFloat("portrait_screen_height", 0.5f)
            .apply()
        prefs("diplay_launcher_bubble").edit().putInt("x", 40).putInt("y", 80).putBoolean("locked", true).apply()
        val aspectBits = java.lang.Double.doubleToRawLongBits(1.75)
        prefs("diplay_center_map").edit().putInt("x", 12).putInt("y", 24).putInt("width", 420).putLong("aspect", aspectBits).apply()
        UpdateAvailability.saveBackgroundChecksEnabled(context, true)

        val document = SettingsBackupCodec.export(context, "0.2.23")
        val allStoreNames = listOf(
            "xcertplay_airplay", "diplay", "diplay_cluster_layout", "diplay_byd_outputs",
            "ambient_music", "diplay_wheel_map_zoom", "diplay_navigation_wheel",
            "diplay_carplay_dock", "diplay_side_panel", "diplay_carplay_rotation",
            "diplay_split_screen", "diplay_launcher_bubble", "diplay_center_map",
            "diplay_update_availability",
        )
        allStoreNames.forEach { prefs(it).edit().clear().commit() }

        val outcome = SettingsBackupCodec.import(context, document)
        assertFalse(outcome.invalid)
        assertEquals(0, outcome.skipped)

        assertTrue(AirPlayPersistence.loadCallAtCallRate(context))
        assertTrue(AirPlayPersistence.loadDebugLogsEnabled(context))
        assertEquals("BYD", AirPlayPersistence.loadManufacturer(context))
        assertEquals("Han", AirPlayPersistence.loadModel(context))
        assertEquals("MyHan", AirPlayPersistence.loadOemLabel(context))

        assertEquals(125, InterfaceSize.preference(context))
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
        assertEquals(DiLinkGeneration.DILINK_4, DiLinkGeneration.confirmed(context))

        assertEquals(DiLink51ClusterLayout.Theme.MAP, DiLink51ClusterLayout.theme(context))
        assertTrue(prefs("diplay_cluster_layout").getBoolean("automatic", false))
        assertEquals(DiLink51ClusterLayout.Contrast.DARK, DiLink51ClusterLayout.contrast(context))

        assertFalse(BydOutputSettings.enabled(context))
        assertEquals(BydClusterProjectionShape.FULL, BydOutputSettings.clusterProjectionShape(context))
        assertEquals(EvChargingConnectors.GB_T, BydOutputSettings.chargingConnectors(context))
        assertEquals(15, BydOutputSettings.lowChargePercent(context))
        assertEquals(BydOemClusterHold.COMPONENT, BydOutputSettings.oemClusterHold(context))
        assertTrue(BydOutputSettings.phoneAudioRoute(context))

        val ambient = AmbientMusicSettings.load(context)
        assertTrue(ambient.enabled)
        assertFalse(ambient.music)
        assertEquals(AmbientColorMode.SMART, ambient.colorMode)
        assertEquals(AmbientColorSpeed.FAST, ambient.speed)
        assertEquals(listOf(2, 9), ambient.selectedColors)
        assertEquals(AmbientColorSource.ALBUM, ambient.colorSource)
        assertEquals(AmbientIdleBehavior.OFF, ambient.idle)

        assertTrue(WheelZoomSettings.enabled(context))
        assertEquals(WheelZoomSettings.Behaviour.TIMED, WheelZoomSettings.behaviour(context))
        assertTrue(WheelZoomSettings.siriLongPressOnly(context))
        assertEquals(800, WheelZoomSettings.siriDoublePressIntervalMillis(context))
        assertEquals(WheelKey(305, 300, "simulate-keys"), WheelZoomSettings.key(context, WheelZoomSettings.Role.SIRI))
        assertTrue(NavigationWheelSettings.enabled(context))

        assertEquals(CarPlayDock.DRIVER_SIDE, CarPlayDock.load(context))
        assertTrue(SidePanelSettings.enabled(context))
        assertEquals(4, SidePanelSettings.sixths(context))
        assertTrue(CarPlayRotation.enabled(context))
        assertEquals(CarPlayRotation.Picture.SHARPER, CarPlayRotation.picture(context))
        assertTrue(SplitScreenSettings.enabled(context))
        assertEquals(1f to 0.5f, SplitScreenSettings.window(context, portrait = true))
        assertEquals(40, prefs("diplay_launcher_bubble").getInt("x", 0))
        assertEquals(true, prefs("diplay_launcher_bubble").getBoolean("locked", false))
        assertEquals(420, prefs("diplay_center_map").getInt("width", 0))
        assertEquals(aspectBits, prefs("diplay_center_map").getLong("aspect", 0L))
        assertTrue(UpdateAvailability.backgroundChecksEnabled(context))
    }

    @Test
    fun freshInstallImportUsesDeclaredTypesAndExcludesSecretsAndMetadata() {
        prefs("diplay_navigation_wheel").edit().putBoolean("enabled", true).putBoolean("authorized", true).commit()
        prefs("diplay_update_availability").edit()
            .putBoolean("background_checks", true)
            .putString("apk_url", "https://example.invalid/update.apk")
            .commit()
        prefs("hud_starter").edit().putString("token", "secret-token").commit()
        prefs("xcertplay_airplay").edit()
            .putString("pairing.device", "secret")
            .putString("mfi_target", "remote")
            .putString("remote_mfi_token", "tok")
            .putString("manual_hotspot_passphrase", "pass")
            .commit()

        val exportedSettings = JSONObject(String(SettingsBackupCodec.export(context, "0.2.23"))).getJSONObject("settings")
        assertFalse(exportedSettings.getJSONObject("diplay_navigation_wheel").has("authorized"))
        assertFalse(exportedSettings.getJSONObject("diplay_update_availability").has("apk_url"))
        assertFalse(exportedSettings.has("hud_starter"))

        prefs("diplay_split_screen").edit().clear().commit()
        prefs("diplay_center_map").edit().clear().commit()
        prefs("ambient_music").edit().clear().commit()
        prefs("diplay_navigation_wheel").edit().clear().commit()
        prefs("diplay_update_availability").edit().clear().commit()

        val aspectBits = java.lang.Double.doubleToRawLongBits(2.0)
        val document = """
            {"format": "diplay-settings", "version": 1, "settings": {
              "diplay_split_screen": {"enabled": true, "portrait_screen_width": 1, "portrait_screen_height": 0.5},
              "diplay_center_map": {"x": 10, "y": 20, "width": 300, "aspect": $aspectBits},
              "ambient_music": {"selectedColors": ["3", "7"], "color": 7},
              "diplay_navigation_wheel": {"enabled": true, "authorized": true},
              "diplay_update_availability": {"background_checks": true, "apk_url": "https://evil.invalid"},
              "hud_starter": {"token": "planted"}
            }}
        """.trimIndent()
        val outcome = SettingsBackupCodec.import(context, document.toByteArray())
        assertFalse(outcome.invalid)
        assertEquals(3, outcome.skipped)
        assertEquals(1f to 0.5f, SplitScreenSettings.window(context, portrait = true))
        assertEquals(aspectBits, prefs("diplay_center_map").getLong("aspect", 0L))
        assertEquals(listOf(3, 7), AmbientMusicSettings.load(context).selectedColors)
        assertFalse(prefs("diplay_navigation_wheel").contains("authorized"))
        assertFalse(prefs("diplay_update_availability").contains("apk_url"))
        assertEquals("secret-token", prefs("hud_starter").getString("token", ""))
    }

    @Test
    fun freshInstallRejectsWrongTypesInAirPlayStore() {
        prefs("xcertplay_airplay").edit().clear().commit()
        val document = """
            {"format": "diplay-settings", "version": 1, "settings": {
              "xcertplay_airplay": {
                "display_fps": "60",
                "hevc_enabled": "yes",
                "wireless_hotspot_mode": 123,
                "display_scale_percent": 100
              }
            }}
        """.trimIndent()
        val outcome = SettingsBackupCodec.import(context, document.toByteArray())
        assertFalse(outcome.invalid)
        assertEquals(1, outcome.applied)
        assertEquals(3, outcome.skipped)
        assertEquals(100, prefs("xcertplay_airplay").getInt("display_scale_percent", -1))
        assertFalse(prefs("xcertplay_airplay").contains("display_fps"))
        assertFalse(prefs("xcertplay_airplay").contains("hevc_enabled"))
        assertFalse(prefs("xcertplay_airplay").contains("wireless_hotspot_mode"))
    }
}
