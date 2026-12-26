package com.shilapi.xcertplay.backup

import android.content.Context
import android.content.SharedPreferences.Editor
import com.shilapi.xcertplay.CarPlayPicture
import com.shilapi.xcertplay.WheelZoomSettings
import org.json.JSONArray
import org.json.JSONObject

data class SettingsImportOutcome(val applied: Int, val skipped: Int, val invalid: Boolean)

/** Reads and writes the settings documents exchanged through the backup web page. */
object SettingsBackupCodec {
    const val FORMAT = "diplay-settings"
    const val VERSION = 1

    /**
     * The settings of the main file that travel, by name. That file also holds the iPhones' pairing keys
     * (`pairing.<id>`), lockdown records, the authentication target and the car's hotspot name and
     * passphrase. An imported file must never set those: a pairing key from someone else's file would make
     * DiPlay trust their device. So a key travels only once it is listed here; car-specific values (the
     * detected screen size, the car's hotspot) and consents (sharing the map with other apps) stay out too.
     */
    private val AIRPLAY_KEYS = setOf(
        "display_scale_tenths", "ui_scale_percent", "hevc_enabled", "hevc_software_decoder",
        // The resolution percentage; display_scale_tenths is its older key, still read when this one is missing.
        "display_scale_percent",
        "advanced_audio_channel_mapping", "audio_focus_enabled", "audio_focus_auto_yield",
        "navigation_prompt_audio_focus", "disable_media_key_audio_focus", "media_audio_channel", "navigation_audio_channel",
        "navigation_stream_type", "wireless_enabled", "wireless_hotspot_mode", "wifi_p2p_preferred_channel", "wifi_direct_scan_pause",
        "navigation_audio_attenuation_db",
        "manual_hotspot_band", "manual_hotspot_channel", "manual_hotspot_security", "app_appearance",
        "ambient_lux_threshold", "display_fps", "media_buffer_ms", "wired_media_buffer_ms", "main_buffered_audio",
        "ambient_delay_seconds",
        "speech_without_8_16_khz", "car_bluetooth_audio", "call_echo_cancellation", "call_voice_filter",
        "call_speakerphone",
        "smooth_video", "direct_video_output", "low_latency_decoder", "mtk_decoder_tuning", "fps_counter",
        "adb_cluster_activity_enabled", "platform21_cluster_enabled", "center_map_overlay", "center_map_auto_hide",
        "center_map_follows_dashboard", "settings_gesture_fingers", "display_width_physical_mm",
        "display_physical_size_basis", "right_hand_drive", "hide_top_bar", "hide_bottom_bar",
        "temporary_system_bars",
        "harman_fullscreen", "carplay_same_task", "safe_area_draw_outside", "main_display_disable_safe_area",
        "black_corner_radius_dp",
        "adapt_pip_resolution", "auto_start_on_boot", "bt_suspend_during_carplay", "hide_byd_call_popup",
        "launcher_bubble", "launcher_bubble_size",
        "bt_suspend_delay_seconds", "location_reporting_enabled", "external_controller", "usb_charging_current",
        "call_at_call_rate", "debug_logs_enabled", "manufacturer", "model", "oem_label",
    )

    private val AIRPLAY_TYPES = mapOf(
        "display_scale_tenths" to KeyType.INT,
        "ui_scale_percent" to KeyType.INT,
        "hevc_enabled" to KeyType.BOOLEAN,
        "hevc_software_decoder" to KeyType.BOOLEAN,
        "display_scale_percent" to KeyType.INT,
        "advanced_audio_channel_mapping" to KeyType.BOOLEAN,
        "audio_focus_enabled" to KeyType.BOOLEAN,
        "audio_focus_auto_yield" to KeyType.BOOLEAN,
        "navigation_prompt_audio_focus" to KeyType.BOOLEAN,
        "disable_media_key_audio_focus" to KeyType.BOOLEAN,
        "media_audio_channel" to KeyType.INT,
        "navigation_audio_channel" to KeyType.INT,
        "navigation_stream_type" to KeyType.INT,
        "wireless_enabled" to KeyType.BOOLEAN,
        "wireless_hotspot_mode" to KeyType.STRING,
        "wifi_p2p_preferred_channel" to KeyType.INT,
        "wifi_direct_scan_pause" to KeyType.BOOLEAN,
        "navigation_audio_attenuation_db" to KeyType.INT,
        "manual_hotspot_band" to KeyType.STRING,
        "manual_hotspot_channel" to KeyType.INT,
        "manual_hotspot_security" to KeyType.STRING,
        "app_appearance" to KeyType.STRING,
        "ambient_lux_threshold" to KeyType.INT,
        "display_fps" to KeyType.INT,
        "media_buffer_ms" to KeyType.INT,
        "wired_media_buffer_ms" to KeyType.INT,
        "main_buffered_audio" to KeyType.BOOLEAN,
        "ambient_delay_seconds" to KeyType.INT,
        "speech_without_8_16_khz" to KeyType.BOOLEAN,
        "car_bluetooth_audio" to KeyType.BOOLEAN,
        "call_echo_cancellation" to KeyType.BOOLEAN,
        "call_voice_filter" to KeyType.BOOLEAN,
        "call_speakerphone" to KeyType.BOOLEAN,
        "smooth_video" to KeyType.BOOLEAN,
        "direct_video_output" to KeyType.BOOLEAN,
        "low_latency_decoder" to KeyType.BOOLEAN,
        "mtk_decoder_tuning" to KeyType.BOOLEAN,
        "fps_counter" to KeyType.BOOLEAN,
        "adb_cluster_activity_enabled" to KeyType.BOOLEAN,
        "platform21_cluster_enabled" to KeyType.BOOLEAN,
        "center_map_overlay" to KeyType.BOOLEAN,
        "center_map_auto_hide" to KeyType.BOOLEAN,
        "center_map_follows_dashboard" to KeyType.BOOLEAN,
        "settings_gesture_fingers" to KeyType.INT,
        "display_width_physical_mm" to KeyType.INT,
        "display_physical_size_basis" to KeyType.STRING,
        "right_hand_drive" to KeyType.BOOLEAN,
        "hide_top_bar" to KeyType.BOOLEAN,
        "hide_bottom_bar" to KeyType.BOOLEAN,
        "temporary_system_bars" to KeyType.BOOLEAN,
        "harman_fullscreen" to KeyType.BOOLEAN,
        "carplay_same_task" to KeyType.BOOLEAN,
        "safe_area_draw_outside" to KeyType.BOOLEAN,
        "main_display_disable_safe_area" to KeyType.BOOLEAN,
        "black_corner_radius_dp" to KeyType.INT,
        "adapt_pip_resolution" to KeyType.BOOLEAN,
        "auto_start_on_boot" to KeyType.BOOLEAN,
        "bt_suspend_during_carplay" to KeyType.BOOLEAN,
        "hide_byd_call_popup" to KeyType.BOOLEAN,
        "launcher_bubble" to KeyType.BOOLEAN,
        "launcher_bubble_size" to KeyType.INT,
        "bt_suspend_delay_seconds" to KeyType.INT,
        "location_reporting_enabled" to KeyType.BOOLEAN,
        "external_controller" to KeyType.BOOLEAN,
        "usb_charging_current" to KeyType.STRING,
        "call_at_call_rate" to KeyType.BOOLEAN,
        "debug_logs_enabled" to KeyType.BOOLEAN,
        "manufacturer" to KeyType.STRING,
        "model" to KeyType.STRING,
        "oem_label" to KeyType.STRING,
    )
    /** Families of layout settings with many keys and nothing sensitive in them. */
    private val AIRPLAY_PREFIXES = listOf("cluster_", "carplay_night_")
    private val DIPLAY_KEYS = setOf(
        "auto_connect",
        "connect_on_phone_bluetooth",
        "default_connection_mode",
        "settings_force_full_layout",
        "app_appearance_button",
        "byd_vehicle_advanced",
        "picture_controls",
        "settings_gesture_fingers",
        "interface_size",
        "app_language",
        "setup_dilink_generation",
    )
    private val DIPLAY_TYPES = mapOf(
        "auto_connect" to KeyType.BOOLEAN,
        "connect_on_phone_bluetooth" to KeyType.BOOLEAN,
        "default_connection_mode" to KeyType.STRING,
        "settings_force_full_layout" to KeyType.BOOLEAN,
        "app_appearance_button" to KeyType.BOOLEAN,
        "byd_vehicle_advanced" to KeyType.BOOLEAN,
        "picture_controls" to KeyType.BOOLEAN,
        "settings_gesture_fingers" to KeyType.INT,
        "interface_size" to KeyType.INT,
        "app_language" to KeyType.STRING,
        "setup_dilink_generation" to KeyType.STRING,
    )
    private val PICTURE_KEYS = CarPlayPicture.keys.toSet()
    // The driver's choices only. "ignore_off_report" records what one car's firmware reports, so it stays out.
    private val CAR_HOTSPOT_KEYS = setOf("auto_enable", "config_write")
    private val CLUSTER_LAYOUT_TYPES = mapOf(
        "theme" to KeyType.STRING,
        "automatic" to KeyType.BOOLEAN,
        "contrast" to KeyType.STRING,
    )
    private val BYD_OUTPUTS_TYPES = mapOf(
        "navigation_enabled" to KeyType.BOOLEAN,
        "cluster_stream_pause" to KeyType.BOOLEAN,
        "battery_to_iphone" to KeyType.BOOLEAN,
        "wheel_speed_to_iphone" to KeyType.BOOLEAN,
        "video_while_parked" to KeyType.BOOLEAN,
        "cluster_song" to KeyType.BOOLEAN,
        "cluster_song_on_change" to KeyType.BOOLEAN,
        "cluster_song_gate" to KeyType.BOOLEAN,
        "hud_song" to KeyType.BOOLEAN,
        "carplay_calls" to KeyType.BOOLEAN,
        "carplay_call_controls_experimental" to KeyType.BOOLEAN,
        "phone_audio_route_experimental" to KeyType.BOOLEAN,
        "phone_audio_route_apps_experimental" to KeyType.BOOLEAN,
        "fce_cluster_guidance_experimental" to KeyType.BOOLEAN,
        "legacy_vehicle_probe" to KeyType.BOOLEAN,
        "low_charge_percent" to KeyType.INT,
        "cluster_projection_shape" to KeyType.STRING,
        "charging_connectors" to KeyType.STRING,
        "oem_cluster_hold" to KeyType.STRING,
    )
    private val AMBIENT_MUSIC_TYPES = mapOf(
        "enabled" to KeyType.BOOLEAN,
        "music" to KeyType.BOOLEAN,
        "colorCycle" to KeyType.BOOLEAN,
        "carRhythm" to KeyType.BOOLEAN,
        "carRhythmFeed" to KeyType.BOOLEAN,
        "color" to KeyType.INT,
        "brightness" to KeyType.INT,
        "area" to KeyType.INT,
        "colorMode" to KeyType.STRING,
        "speed" to KeyType.STRING,
        "colorSource" to KeyType.STRING,
        "idle" to KeyType.STRING,
        "selectedColors" to KeyType.STRING_SET,
    )
    private val WHEEL_MAP_ZOOM_TYPES = buildMap {
        put("enabled", KeyType.BOOLEAN)
        put("joystick", KeyType.BOOLEAN)
        put("joystick_auto_off", KeyType.BOOLEAN)
        put("siri_key", KeyType.BOOLEAN)
        put("media_play_pause", KeyType.BOOLEAN)
        put("siri_double_press", KeyType.BOOLEAN)
        put("siri_long_press_only", KeyType.BOOLEAN)
        put("siri_double_press_interval", KeyType.INT)
        put("siri_trigger_delay", KeyType.INT)
        put("behaviour", KeyType.STRING)
        for (role in WheelZoomSettings.Role.entries) {
            put("key_${role.name}", KeyType.STRING)
        }
    }
    private val NAVIGATION_WHEEL_TYPES = mapOf("enabled" to KeyType.BOOLEAN)
    private val CARPLAY_DOCK_TYPES = mapOf("dock" to KeyType.STRING)
    private val SIDE_PANEL_TYPES = mapOf("enabled" to KeyType.BOOLEAN, "carplay_sixths" to KeyType.INT)
    private val CARPLAY_ROTATION_TYPES = mapOf("enabled" to KeyType.BOOLEAN, "picture" to KeyType.STRING)
    private val SPLIT_SCREEN_TYPES = mapOf(
        "enabled" to KeyType.BOOLEAN,
        "portrait_screen_width" to KeyType.FLOAT,
        "portrait_screen_height" to KeyType.FLOAT,
        "landscape_screen_width" to KeyType.FLOAT,
        "landscape_screen_height" to KeyType.FLOAT,
    )
    private val LAUNCHER_BUBBLE_TYPES = mapOf(
        "x" to KeyType.INT,
        "y" to KeyType.INT,
        "locked" to KeyType.BOOLEAN,
    )
    private val CENTER_MAP_TYPES = mapOf(
        "x" to KeyType.INT,
        "y" to KeyType.INT,
        "width" to KeyType.INT,
        "aspect" to KeyType.LONG,
    )
    private val UPDATE_AVAILABILITY_TYPES = mapOf("background_checks" to KeyType.BOOLEAN)
    private fun typedPolicy(types: Map<String, KeyType>) = Policy.Allow(types.keys, types = types)
    private val FILES = mapOf(
        "xcertplay_airplay" to Policy.Allow(AIRPLAY_KEYS, AIRPLAY_PREFIXES, types = AIRPLAY_TYPES),
        "diplay" to Policy.Allow(DIPLAY_KEYS, types = DIPLAY_TYPES),
        // These readers call typed getters directly, which throw on another stored type. A key that is not stored yet
        // has no type to compare with, so the type is declared here.
        "carplay_picture" to Policy.Allow(PICTURE_KEYS, types = PICTURE_KEYS.associateWith { KeyType.INT }),
        "diplay_car_hotspot" to Policy.Allow(CAR_HOTSPOT_KEYS, types = CAR_HOTSPOT_KEYS.associateWith { KeyType.BOOLEAN }),
        "diplay_cluster_layout" to typedPolicy(CLUSTER_LAYOUT_TYPES),
        "diplay_byd_outputs" to typedPolicy(BYD_OUTPUTS_TYPES),
        "ambient_music" to typedPolicy(AMBIENT_MUSIC_TYPES),
        "diplay_wheel_map_zoom" to typedPolicy(WHEEL_MAP_ZOOM_TYPES),
        "diplay_navigation_wheel" to typedPolicy(NAVIGATION_WHEEL_TYPES),
        "diplay_carplay_dock" to typedPolicy(CARPLAY_DOCK_TYPES),
        "diplay_side_panel" to typedPolicy(SIDE_PANEL_TYPES),
        "diplay_carplay_rotation" to typedPolicy(CARPLAY_ROTATION_TYPES),
        "diplay_split_screen" to typedPolicy(SPLIT_SCREEN_TYPES),
        "diplay_launcher_bubble" to typedPolicy(LAUNCHER_BUBBLE_TYPES),
        "diplay_center_map" to typedPolicy(CENTER_MAP_TYPES),
        "diplay_update_availability" to typedPolicy(UPDATE_AVAILABILITY_TYPES),
    )

    private enum class KeyType { BOOLEAN, INT, LONG, FLOAT, STRING, STRING_SET }

    private sealed interface Policy {
        fun includes(key: String): Boolean
        fun typeOf(key: String): KeyType?

        data class Allow(
            val keys: Set<String>,
            val prefixes: List<String> = emptyList(),
            val types: Map<String, KeyType> = emptyMap(),
        ) : Policy {
            override fun includes(key: String) = key in keys || prefixes.any(key::startsWith)
            override fun typeOf(key: String) = types[key]
        }
    }

    fun export(context: Context, appVersion: String): ByteArray {
        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("version", VERSION)
        root.put("app", appVersion)
        root.put("exportedAt", System.currentTimeMillis())
        val files = JSONObject()
        for ((name, policy) in FILES) {
            val values = context.getSharedPreferences(name, Context.MODE_PRIVATE).all
                .filterKeys { policy.includes(it) }
                .filterValues { it !is ByteArray }
                .mapValues { it.value!! }
            if (values.isEmpty()) continue
            val file = JSONObject()
            for ((key, value) in values) file.put(key, jsonValue(value))
            files.put(name, file)
        }
        root.put("settings", files)
        return root.toString(2).toByteArray(Charsets.UTF_8)
    }

    fun import(context: Context, document: ByteArray): SettingsImportOutcome {
        val root = runCatching { JSONObject(document.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return SettingsImportOutcome(0, 0, invalid = true)
        if (root.optString("format") != FORMAT || root.optInt("version", Int.MIN_VALUE) !in 1..VERSION) {
            return SettingsImportOutcome(0, 0, invalid = true)
        }
        val files = root.optJSONObject("settings")
            ?: return SettingsImportOutcome(0, 0, invalid = true)
        var applied = 0
        var skipped = 0
        for (name in files.keys()) {
            val policy = FILES[name]
            val file = files.optJSONObject(name)
            if (policy == null || file == null) {
                skipped += files.optJSONObject(name)?.length() ?: 1
                continue
            }
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val current = prefs.all
            val editor = prefs.edit()
            for (key in file.keys()) {
                val value = file.opt(key)
                if (!policy.includes(key) || value === JSONObject.NULL) {
                    skipped++
                    continue
                }
                val declared = policy.typeOf(key)
                val stored = if (declared != null) storeTyped(editor, key, value, declared) else when (val target = current[key]) {
                    is Boolean -> if (value is Boolean) { editor.putBoolean(key, value); true } else false
                    is Int -> integral(value)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.let { editor.putInt(key, it.toInt()); true } ?: false
                    is Long -> integral(value)?.let { editor.putLong(key, it); true } ?: false
                    is Float -> decimal(value)?.let { editor.putFloat(key, it); true } ?: false
                    is String -> if (value is String) { editor.putString(key, value); true } else false
                    is Set<*> -> stringSet(value)?.let { editor.putStringSet(key, it); true } ?: false
                    null -> inferred(editor, key, value)
                    else -> false
                }
                if (stored) applied++ else skipped++
            }
            editor.apply()
        }
        return SettingsImportOutcome(applied, skipped, invalid = false)
    }

    private fun storeTyped(editor: Editor, key: String, value: Any?, type: KeyType): Boolean = when (type) {
        KeyType.BOOLEAN -> if (value is Boolean) { editor.putBoolean(key, value); true } else false
        KeyType.INT -> integral(value)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.let { editor.putInt(key, it.toInt()); true } ?: false
        KeyType.LONG -> integral(value)?.let { editor.putLong(key, it); true } ?: false
        KeyType.FLOAT -> decimal(value)?.let { editor.putFloat(key, it); true } ?: false
        KeyType.STRING -> if (value is String) { editor.putString(key, value); true } else false
        KeyType.STRING_SET -> stringSet(value)?.let { editor.putStringSet(key, it); true } ?: false
    }

    private fun inferred(editor: Editor, key: String, value: Any?): Boolean = when (value) {
        is Boolean -> { editor.putBoolean(key, value); true }
        is String -> { editor.putString(key, value); true }
        else -> {
            val integral = integral(value)
            when {
                integral != null && integral in Int.MIN_VALUE..Int.MAX_VALUE -> { editor.putInt(key, integral.toInt()); true }
                integral != null -> { editor.putLong(key, integral); true }
                else -> decimal(value)?.let { editor.putFloat(key, it); true } ?: false
            }
        }
    }

    private fun integral(value: Any?): Long? {
        if (value is Long) return value
        if (value is Int || value is Short || value is Byte) return (value as Number).toLong()
        val number = value as? Number ?: return null
        val double = number.toDouble()
        if (!double.isFinite() || double % 1.0 != 0.0 || double < Long.MIN_VALUE || double > Long.MAX_VALUE) return null
        return double.toLong()
    }

    private fun decimal(value: Any?): Float? {
        val number = value as? Number ?: return null
        val double = number.toDouble()
        if (!double.isFinite()) return null
        val float = double.toFloat()
        return float.takeIf { it.isFinite() }
    }

    private fun stringSet(value: Any?): Set<String>? {
        val array = value as? JSONArray ?: return null
        val result = LinkedHashSet<String>()
        for (index in 0 until array.length()) {
            val element = array.opt(index) as? String ?: return null
            result.add(element)
        }
        return result
    }

    private fun jsonValue(value: Any): Any = when (value) {
        is Set<*> -> JSONArray().apply { value.forEach { put(it.toString()) } }
        is Float -> value.toDouble()
        else -> value
    }
}
