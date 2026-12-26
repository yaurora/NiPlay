package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.network.WirelessStartupFailure
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/** Driver-facing connection guidance, separate from the engine's raw technical message. */
object Ntda3ConnectionFailureGuidance {
    fun driverGuidance(
        context: Context,
        failure: CarPlayStatus.Failed,
        wireless: Boolean,
        mode: WirelessHotspotMode,
    ): String {
        val guidance = when {
            failure.wifiResetRequired -> R.string.niplay_guidance_reset_wifi
            failure.knownCause != null -> knownCause(failure.knownCause!!)
            failure.startupFailure != null -> startupFailure(failure.startupFailure!!, mode)
            "securityexception" in failure.message.lowercase() ||
                "lacks permission" in failure.message.lowercase() -> R.string.niplay_guidance_general
            "permission" in failure.message.lowercase() || "denied" in failure.message.lowercase() ->
                R.string.niplay_guidance_permissions
            !wireless && listOf("usb", "ncm", "configuration", "iphone", "cable").any {
                it in failure.message.lowercase()
            } -> R.string.niplay_guidance_usb
            !wireless -> R.string.niplay_guidance_general
            "bluetooth" in failure.message.lowercase() ||
                "anw remote device" in failure.message.lowercase() ||
                "rfcomm" in failure.message.lowercase() ||
                "paired" in failure.message.lowercase() -> R.string.niplay_guidance_bluetooth
            "hotspot" in failure.message.lowercase() ||
                "access point" in failure.message.lowercase() ||
                "creategroup" in failure.message.lowercase() -> when (mode) {
                WirelessHotspotMode.MANUAL -> R.string.niplay_guidance_hotspot
                WirelessHotspotMode.EXISTING_WIFI -> R.string.niplay_guidance_existing_wifi
                else -> R.string.niplay_guidance_wifi_direct
            }
            "wifi" in failure.message.lowercase() ||
                "wi-fi" in failure.message.lowercase() ||
                "tcp" in failure.message.lowercase() ||
                "airplay" in failure.message.lowercase() -> when (mode) {
                WirelessHotspotMode.MANUAL -> R.string.niplay_guidance_iphone_wifi
                WirelessHotspotMode.EXISTING_WIFI -> R.string.niplay_guidance_existing_wifi
                else -> R.string.niplay_guidance_wifi_direct
            }
            else -> R.string.niplay_guidance_general
        }
        return context.getString(guidance)
    }

    fun message(
        context: Context,
        failure: CarPlayStatus.Failed,
        wireless: Boolean,
        mode: WirelessHotspotMode,
    ): String = context.getString(
        R.string.niplay_failure_with_guidance,
        driverGuidance(context, failure, wireless, mode),
        failure.message,
    )

    private fun knownCause(cause: ConnectionFailureCause): Int = when (cause) {
        ConnectionFailureCause.CHOSEN_IPHONE_NOT_PAIRED -> R.string.niplay_guidance_chosen_iphone_not_paired
        ConnectionFailureCause.NO_PAIRED_IPHONE -> R.string.niplay_guidance_pair_iphone
        ConnectionFailureCause.IPHONE_NOT_CHOSEN -> R.string.niplay_guidance_choose_iphone
        ConnectionFailureCause.WIFI_DIRECT_CHANNEL_UNAVAILABLE -> R.string.niplay_guidance_wifi_direct_channel
        ConnectionFailureCause.CAR_HOTSPOT_OFF -> R.string.niplay_guidance_car_hotspot_off
        ConnectionFailureCause.CAR_HOTSPOT_DETAILS_DIFFER -> R.string.niplay_guidance_car_hotspot_details
        ConnectionFailureCause.HOTSPOT_INTERFACE_NOT_FOUND -> R.string.niplay_guidance_hotspot_interface
        ConnectionFailureCause.CAR_HOTSPOT_START_TIMED_OUT,
        ConnectionFailureCause.CAR_HOTSPOT_START_FAILED -> R.string.niplay_guidance_hotspot
    }

    private fun startupFailure(failure: WirelessStartupFailure, mode: WirelessHotspotMode): Int = when (failure) {
        WirelessStartupFailure.BLUETOOTH_UNUSABLE -> R.string.niplay_guidance_bluetooth_unusable
        WirelessStartupFailure.WIFI_DIRECT_BESIDE_HOTSPOT -> R.string.niplay_guidance_wifi_direct_beside_hotspot
        WirelessStartupFailure.HOTSPOT_NOT_READY,
        WirelessStartupFailure.HOTSPOT_CONFIGURATION -> when (mode) {
            WirelessHotspotMode.MANUAL -> R.string.niplay_guidance_hotspot
            WirelessHotspotMode.EXISTING_WIFI -> R.string.niplay_guidance_existing_wifi
            else -> R.string.niplay_guidance_wifi_direct
        }
        WirelessStartupFailure.FIRST_TCP_TIMEOUT -> when (mode) {
            WirelessHotspotMode.MANUAL -> R.string.niplay_guidance_iphone_wifi
            WirelessHotspotMode.EXISTING_WIFI -> R.string.niplay_guidance_existing_wifi
            else -> R.string.niplay_guidance_wifi_direct
        }
    }
}
