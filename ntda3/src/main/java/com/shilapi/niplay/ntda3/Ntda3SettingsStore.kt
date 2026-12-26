package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.airplay.CarPlayDisplayScale
import com.shilapi.xcertplay.airplay.CarPlaySize
import com.shilapi.xcertplay.media.MediaAudioBuffer
import com.shilapi.xcertplay.media.NavigationAudioGain
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

internal enum class Ntda3NightMode(val id: String) {
    SYSTEM("system"),
    DAY("day"),
    NIGHT("night"),
    SCHEDULE("schedule");

    companion object {
        fun fromId(value: String?): Ntda3NightMode =
            entries.firstOrNull { it.id == value } ?: SYSTEM

        fun isScheduledNight(minuteOfDay: Int, startMinute: Int, endMinute: Int): Boolean {
            if (startMinute == endMinute) return false
            return if (startMinute < endMinute) {
                minuteOfDay in startMinute until endMinute
            } else {
                minuteOfDay >= startMinute || minuteOfDay < endMinute
            }
        }
    }
}

internal enum class Ntda3CarPlaySize(val id: String, val widthMillimeters: Int?) {
    AUTOMATIC("auto", null),
    LARGE("large", CarPlaySize.LARGE.widthMillimeters),
    MEDIUM("medium", CarPlaySize.MEDIUM.widthMillimeters),
    SMALL("small", CarPlaySize.SMALL.widthMillimeters);

    companion object {
        fun fromId(value: String?): Ntda3CarPlaySize =
            entries.firstOrNull { it.id == value } ?: AUTOMATIC
    }
}

internal enum class Ntda3Dock(val id: String, val edge: Int?) {
    AUTOMATIC("auto", null),
    DRIVER_SIDE("driver", AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE),
    BOTTOM("bottom", AirPlayInfoPlist.DOCK_EDGE_BOTTOM);

    companion object {
        fun fromId(value: String?): Ntda3Dock =
            entries.firstOrNull { it.id == value } ?: AUTOMATIC
    }
}

internal enum class Ntda3Language(val tag: String) {
    SYSTEM("system"),
    EN("en"),
    ZH_CN("zh-CN");

    companion object {
        fun fromTag(value: String?): Ntda3Language =
            entries.firstOrNull { it.tag == value } ?: SYSTEM
    }
}

internal enum class Ntda3OemButtonAction(val id: String) {
    NIPLAY_HOME("niplay_home"),
    CAR_HOME("car_home");

    companion object {
        fun fromId(value: String?): Ntda3OemButtonAction =
            entries.firstOrNull { it.id == value } ?: NIPLAY_HOME
    }
}

internal data class Ntda3Settings(
    val transport: CarPlayTransport = CarPlayTransport.WIRED,
    val wirelessMode: WirelessHotspotMode = WirelessHotspotMode.MANUAL,
    val clusterVisible: Boolean = true,
    val clusterContent: CarPlayClusterDisplay.Content = CarPlayClusterDisplay.Content.MAP,
    val displayFps: Int = Ntda3SettingsStore.DEFAULT_DISPLAY_FPS,
    val nightMode: Ntda3NightMode = Ntda3NightMode.SYSTEM,
    val nightScheduleStartMinute: Int = DEFAULT_NIGHT_START_MINUTE,
    val nightScheduleEndMinute: Int = DEFAULT_NIGHT_END_MINUTE,
    val displayScalePercent: Int = DEFAULT_DISPLAY_SCALE_PERCENT,
    val carPlaySize: Ntda3CarPlaySize = Ntda3CarPlaySize.AUTOMATIC,
    val dock: Ntda3Dock = Ntda3Dock.AUTOMATIC,
    val rightHandDrive: Boolean = false,
    val wirelessMediaBufferMs: Int = MediaAudioBuffer.DEFAULT_MILLIS,
    val wiredMediaBufferMs: Int = MediaAudioBuffer.DEFAULT_MILLIS,
    val navigationAttenuationDb: Int = 0,
    val audioFocusEnabled: Boolean = true,
    val audioFocusAutoYield: Boolean = true,
    val navigationPromptFocus: Boolean = true,
    val mainBufferedAudio: Boolean = false,
    val speechWithout8And16Khz: Boolean = false,
    val callAtCallRate: Boolean = Ntda3AudioProfile.DEFAULT_CALL_AT_CALL_RATE,
    val callEchoCancellation: Boolean = false,
    val callVoiceFilter: Boolean = false,
    val appLanguage: Ntda3Language = Ntda3Language.SYSTEM,
    val startWithCar: Boolean = false,
    val preferredBluetoothAddress: String = "",
    val shareLocationToIphone: Boolean = true,
    val oemButtonAction: Ntda3OemButtonAction = Ntda3OemButtonAction.NIPLAY_HOME,
    val wiredWirelessPairingEnabled: Boolean = false,
    val videoInCarEnabled: Boolean = false,
) {
    companion object {
        const val DEFAULT_NIGHT_START_MINUTE = 18 * 60
        const val DEFAULT_NIGHT_END_MINUTE = 6 * 60
        const val DEFAULT_DISPLAY_SCALE_PERCENT = 100
        val DISPLAY_SCALE_OPTIONS = listOf(75, 85, 100, 115, 125)
        val NAV_ATTENUATION_OPTIONS = listOf(0, -3, -6, -9, -12, -16, -20)
        val WIRED_BUFFER_OPTIONS = listOf(50, 100, 200, 300, 500)
        val NIGHT_SCHEDULE_PRESETS = listOf(
            18 * 60 to 6 * 60,
            19 * 60 to 7 * 60,
            20 * 60 to 6 * 60,
        )
    }
}

/** Persisted driver choices for the next CarPlay launch and live runtime controls. */
internal class Ntda3SettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    var transport: CarPlayTransport
        get() = readEnum("transport", CarPlayTransport.WIRED)
        set(value) = preferences.edit().putString("transport", value.name).apply()

    var wirelessMode: WirelessHotspotMode
        get() = readEnum("wireless_mode", WirelessHotspotMode.MANUAL)
        set(value) = preferences.edit().putString("wireless_mode", value.name).apply()

    var clusterVisible: Boolean
        get() = preferences.getBoolean("cluster_visible", true)
        set(value) = preferences.edit().putBoolean("cluster_visible", value).apply()

    var clusterContent: CarPlayClusterDisplay.Content
        get() = readEnum(KEY_CLUSTER_CONTENT, CarPlayClusterDisplay.Content.MAP)
        set(value) = preferences.edit().putString(KEY_CLUSTER_CONTENT, value.name).apply()

    /** Main-screen frame rate offered to the iPhone; applied at the next connection. */
    var displayFps: Int
        get() = preferences.getInt("display_fps", DEFAULT_DISPLAY_FPS).let {
            if (it == 30 || it == 60) it else DEFAULT_DISPLAY_FPS
        }
        set(value) = preferences.edit().putInt("display_fps", value).apply()

    var nightMode: Ntda3NightMode
        get() = Ntda3NightMode.fromId(preferences.getString(KEY_NIGHT_MODE, null))
        set(value) = preferences.edit().putString(KEY_NIGHT_MODE, value.id).apply()

    var nightScheduleStartMinute: Int
        get() = preferences.getInt(KEY_NIGHT_SCHEDULE_START, Ntda3Settings.DEFAULT_NIGHT_START_MINUTE)
            .coerceIn(0, MAX_MINUTE_OF_DAY)
        set(value) = preferences.edit()
            .putInt(KEY_NIGHT_SCHEDULE_START, value.coerceIn(0, MAX_MINUTE_OF_DAY)).apply()

    var nightScheduleEndMinute: Int
        get() = preferences.getInt(KEY_NIGHT_SCHEDULE_END, Ntda3Settings.DEFAULT_NIGHT_END_MINUTE)
            .coerceIn(0, MAX_MINUTE_OF_DAY)
        set(value) = preferences.edit()
            .putInt(KEY_NIGHT_SCHEDULE_END, value.coerceIn(0, MAX_MINUTE_OF_DAY)).apply()

    var displayScalePercent: Int
        get() = preferences.getInt(KEY_DISPLAY_SCALE_PERCENT, Ntda3Settings.DEFAULT_DISPLAY_SCALE_PERCENT)
            .coerceIn(CarPlayDisplayScale.MIN_PERCENT, CarPlayDisplayScale.MAX_PERCENT)
        set(value) = preferences.edit()
            .putInt(
                KEY_DISPLAY_SCALE_PERCENT,
                value.coerceIn(CarPlayDisplayScale.MIN_PERCENT, CarPlayDisplayScale.MAX_PERCENT),
            )
            .apply()

    var carPlaySize: Ntda3CarPlaySize
        get() = Ntda3CarPlaySize.fromId(preferences.getString(KEY_CARPLAY_SIZE, null))
        set(value) = preferences.edit().putString(KEY_CARPLAY_SIZE, value.id).apply()

    var dock: Ntda3Dock
        get() = Ntda3Dock.fromId(preferences.getString(KEY_DOCK_EDGE, null))
        set(value) = preferences.edit().putString(KEY_DOCK_EDGE, value.id).apply()

    var rightHandDrive: Boolean
        get() = preferences.getBoolean(KEY_RIGHT_HAND_DRIVE, false)
        set(value) = preferences.edit().putBoolean(KEY_RIGHT_HAND_DRIVE, value).apply()

    var wirelessMediaBufferMs: Int
        get() = MediaAudioBuffer.sanitizeWireless(
            preferences.getInt(KEY_WIRELESS_MEDIA_BUFFER_MS, MediaAudioBuffer.DEFAULT_MILLIS),
        )
        set(value) = preferences.edit()
            .putInt(KEY_WIRELESS_MEDIA_BUFFER_MS, MediaAudioBuffer.sanitizeWireless(value)).apply()

    var wiredMediaBufferMs: Int
        get() = sanitizeWiredBufferMs(
            preferences.getInt(KEY_WIRED_MEDIA_BUFFER_MS, MediaAudioBuffer.DEFAULT_MILLIS),
        )
        set(value) = preferences.edit()
            .putInt(KEY_WIRED_MEDIA_BUFFER_MS, sanitizeWiredBufferMs(value)).apply()

    var navigationAttenuationDb: Int
        get() = NavigationAudioGain.clamp(preferences.getInt(KEY_NAV_ATTENUATION_DB, 0))
        set(value) = preferences.edit()
            .putInt(KEY_NAV_ATTENUATION_DB, NavigationAudioGain.clamp(value)).apply()

    var audioFocusEnabled: Boolean
        get() = preferences.getBoolean(KEY_AUDIO_FOCUS_ENABLED, true)
        set(value) = preferences.edit().putBoolean(KEY_AUDIO_FOCUS_ENABLED, value).apply()

    var audioFocusAutoYield: Boolean
        get() = preferences.getBoolean(KEY_AUDIO_FOCUS_AUTO_YIELD, true)
        set(value) = preferences.edit().putBoolean(KEY_AUDIO_FOCUS_AUTO_YIELD, value).apply()

    var navigationPromptFocus: Boolean
        get() = preferences.getBoolean(KEY_NAV_PROMPT_FOCUS, true)
        set(value) = preferences.edit().putBoolean(KEY_NAV_PROMPT_FOCUS, value).apply()

    var mainBufferedAudio: Boolean
        get() = preferences.getBoolean(KEY_MAIN_BUFFERED_AUDIO, false)
        set(value) = preferences.edit().putBoolean(KEY_MAIN_BUFFERED_AUDIO, value).apply()

    var speechWithout8And16Khz: Boolean
        get() = preferences.getBoolean(KEY_SPEECH_WITHOUT_NARROWBAND, false)
        set(value) = preferences.edit().putBoolean(KEY_SPEECH_WITHOUT_NARROWBAND, value).apply()

    var callAtCallRate: Boolean
        get() = preferences.getBoolean(KEY_CALL_AT_CALL_RATE, Ntda3AudioProfile.DEFAULT_CALL_AT_CALL_RATE)
        set(value) = preferences.edit().putBoolean(KEY_CALL_AT_CALL_RATE, value).apply()

    var callEchoCancellation: Boolean
        get() = preferences.getBoolean(KEY_CALL_ECHO_CANCELLATION, false)
        set(value) = preferences.edit().putBoolean(KEY_CALL_ECHO_CANCELLATION, value).apply()

    var callVoiceFilter: Boolean
        get() = preferences.getBoolean(KEY_CALL_VOICE_FILTER, false)
        set(value) = preferences.edit().putBoolean(KEY_CALL_VOICE_FILTER, value).apply()

    var appLanguage: Ntda3Language
        get() = Ntda3Language.fromTag(preferences.getString(KEY_APP_LANGUAGE, null))
        set(value) = preferences.edit().putString(KEY_APP_LANGUAGE, value.tag).apply()

    var startWithCar: Boolean
        get() = preferences.getBoolean(KEY_START_WITH_CAR, false)
        set(value) = preferences.edit().putBoolean(KEY_START_WITH_CAR, value).apply()

    /** Empty string means auto-select the active or most recently paired iPhone. */
    var preferredBluetoothAddress: String
        get() = preferences.getString(KEY_PREFERRED_BLUETOOTH_ADDRESS, null)?.trim().orEmpty()
        set(value) = preferences.edit().putString(KEY_PREFERRED_BLUETOOTH_ADDRESS, value.trim()).apply()

    var shareLocationToIphone: Boolean
        get() = preferences.getBoolean(KEY_SHARE_LOCATION_TO_IPHONE, true)
        set(value) = preferences.edit().putBoolean(KEY_SHARE_LOCATION_TO_IPHONE, value).apply()

    var oemButtonAction: Ntda3OemButtonAction
        get() = Ntda3OemButtonAction.fromId(preferences.getString(KEY_OEM_BUTTON_ACTION, null))
        set(value) = preferences.edit().putString(KEY_OEM_BUTTON_ACTION, value.id).apply()

    var wiredWirelessPairingEnabled: Boolean
        get() = preferences.getBoolean(KEY_WIRED_WIRELESS_PAIRING_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_WIRED_WIRELESS_PAIRING_ENABLED, value).apply()

    var videoInCarEnabled: Boolean
        get() = preferences.getBoolean(KEY_VIDEO_IN_CAR_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_VIDEO_IN_CAR_ENABLED, value).apply()

    fun snapshot(): Ntda3Settings = Ntda3Settings(
        transport = transport,
        wirelessMode = wirelessMode,
        clusterVisible = clusterVisible,
        clusterContent = clusterContent,
        displayFps = displayFps,
        nightMode = nightMode,
        nightScheduleStartMinute = nightScheduleStartMinute,
        nightScheduleEndMinute = nightScheduleEndMinute,
        displayScalePercent = displayScalePercent,
        carPlaySize = carPlaySize,
        dock = dock,
        rightHandDrive = rightHandDrive,
        wirelessMediaBufferMs = wirelessMediaBufferMs,
        wiredMediaBufferMs = wiredMediaBufferMs,
        navigationAttenuationDb = navigationAttenuationDb,
        audioFocusEnabled = audioFocusEnabled,
        audioFocusAutoYield = audioFocusAutoYield,
        navigationPromptFocus = navigationPromptFocus,
        mainBufferedAudio = mainBufferedAudio,
        speechWithout8And16Khz = speechWithout8And16Khz,
        callAtCallRate = callAtCallRate,
        callEchoCancellation = callEchoCancellation,
        callVoiceFilter = callVoiceFilter,
        appLanguage = appLanguage,
        startWithCar = startWithCar,
        preferredBluetoothAddress = preferredBluetoothAddress,
        shareLocationToIphone = shareLocationToIphone,
        oemButtonAction = oemButtonAction,
        wiredWirelessPairingEnabled = wiredWirelessPairingEnabled,
        videoInCarEnabled = videoInCarEnabled,
    )

    companion object {
        const val PREFERENCES_NAME = "niplay_carplay"
        const val DEFAULT_DISPLAY_FPS = 30
        private const val MAX_MINUTE_OF_DAY = 24 * 60 - 1

        const val KEY_CLUSTER_CONTENT = "cluster_content"
        const val KEY_NIGHT_MODE = "night_mode"
        const val KEY_NIGHT_SCHEDULE_START = "night_schedule_start"
        const val KEY_NIGHT_SCHEDULE_END = "night_schedule_end"
        const val KEY_DISPLAY_SCALE_PERCENT = "display_scale_percent"
        const val KEY_CARPLAY_SIZE = "carplay_size"
        const val KEY_DOCK_EDGE = "dock_edge"
        const val KEY_RIGHT_HAND_DRIVE = "right_hand_drive"
        const val KEY_WIRELESS_MEDIA_BUFFER_MS = "wireless_media_buffer_ms"
        const val KEY_WIRED_MEDIA_BUFFER_MS = "wired_media_buffer_ms"
        const val KEY_NAV_ATTENUATION_DB = "navigation_attenuation_db"
        const val KEY_AUDIO_FOCUS_ENABLED = "audio_focus_enabled"
        const val KEY_AUDIO_FOCUS_AUTO_YIELD = "audio_focus_auto_yield"
        const val KEY_NAV_PROMPT_FOCUS = "navigation_prompt_focus"
        const val KEY_MAIN_BUFFERED_AUDIO = "main_buffered_audio"
        const val KEY_SPEECH_WITHOUT_NARROWBAND = "speech_without_narrowband"
        const val KEY_CALL_AT_CALL_RATE = "call_at_call_rate"
        const val KEY_CALL_ECHO_CANCELLATION = "call_echo_cancellation"
        const val KEY_CALL_VOICE_FILTER = "call_voice_filter"
        const val KEY_APP_LANGUAGE = "app_language"
        const val KEY_START_WITH_CAR = Ntda3BootReceiver.START_WITH_CAR
        const val KEY_PREFERRED_BLUETOOTH_ADDRESS = "preferred_bluetooth_address"
        const val KEY_SHARE_LOCATION_TO_IPHONE = "share_location_to_iphone"
        const val KEY_OEM_BUTTON_ACTION = "oem_button_action"
        const val KEY_WIRED_WIRELESS_PAIRING_ENABLED = "wired_wireless_pairing_enabled"
        const val KEY_VIDEO_IN_CAR_ENABLED = "video_in_car_enabled"

        fun sanitizeWiredBufferMs(value: Int): Int =
            if (value in Ntda3Settings.WIRED_BUFFER_OPTIONS) value else MediaAudioBuffer.DEFAULT_MILLIS

        fun load(context: Context): Ntda3Settings = Ntda3SettingsStore(context).snapshot()
    }

    private inline fun <reified T : Enum<T>> readEnum(key: String, default: T): T =
        preferences.getString(key, null)?.let { value -> runCatching { enumValueOf<T>(value) }.getOrNull() } ?: default
}
