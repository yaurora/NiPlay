package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

object Ntda3StatusText {
    fun forStatus(
        context: Context,
        status: CarPlayStatus,
        transport: CarPlayTransport = CarPlayTransport.WIRED,
        wirelessMode: WirelessHotspotMode = WirelessHotspotMode.MANUAL,
    ): String = when (status) {
        is CarPlayStatus.Failed -> Ntda3ConnectionFailureGuidance.message(
            context,
            status,
            wireless = transport == CarPlayTransport.WIRELESS,
            mode = wirelessMode,
        )
        CarPlayStatus.DiscoveringMfi -> context.getString(R.string.niplay_status_discovering_mfi)
        CarPlayStatus.WaitingForMfi -> context.getString(R.string.niplay_status_waiting_mfi)
        CarPlayStatus.RequestingMfiPermission -> context.getString(R.string.niplay_status_requesting_mfi_permission)
        CarPlayStatus.MfiReady -> context.getString(R.string.niplay_status_mfi_ready)
        CarPlayStatus.StartingHotspot -> context.getString(
            if (wirelessMode == WirelessHotspotMode.EXISTING_WIFI) R.string.niplay_status_checking_wifi
            else R.string.niplay_status_starting_hotspot,
        )
        is CarPlayStatus.HotspotReady -> context.getString(R.string.niplay_status_hotspot_ready_format,
            status.ssid, status.band)
        CarPlayStatus.WaitingForPairedIphone -> context.getString(R.string.niplay_status_waiting_paired_iphone)
        CarPlayStatus.ConnectingBluetooth -> context.getString(R.string.niplay_status_connecting_bluetooth)
        CarPlayStatus.RunningWireless -> context.getString(R.string.niplay_status_running_wireless)
        CarPlayStatus.WirelessActive -> context.getString(R.string.niplay_status_wireless_active)
        CarPlayStatus.WirelessActiveFallback -> context.getString(R.string.niplay_status_wireless_active_fallback)
        CarPlayStatus.DiscoveringIphone -> context.getString(R.string.niplay_status_discovering_iphone)
        CarPlayStatus.WaitingForIphone -> context.getString(R.string.niplay_status_waiting_iphone)
        is CarPlayStatus.IphoneNotListed -> context.getString(R.string.niplay_status_iphone_not_listed)
        CarPlayStatus.RequestingIphonePermission -> context.getString(R.string.niplay_status_requesting_iphone_permission)
        CarPlayStatus.WaitingForReenumeration -> context.getString(R.string.niplay_status_waiting_reenumeration)
        CarPlayStatus.SelectingConfiguration -> context.getString(R.string.niplay_status_selecting_configuration)
        CarPlayStatus.OpeningDataPaths -> context.getString(R.string.niplay_status_opening_data_paths)
        CarPlayStatus.Pairing -> context.getString(R.string.niplay_status_pairing)
        CarPlayStatus.ConnectingControl -> context.getString(R.string.niplay_status_connecting_control)
        CarPlayStatus.AttachingNetwork -> context.getString(R.string.niplay_status_attaching_network)
        CarPlayStatus.RunningControl -> context.getString(R.string.niplay_status_running_control)
        CarPlayStatus.ControlEnded -> context.getString(R.string.niplay_status_control_ended)
    }
}
