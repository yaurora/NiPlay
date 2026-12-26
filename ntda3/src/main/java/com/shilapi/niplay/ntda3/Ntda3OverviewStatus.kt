package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/** The four presentations the overview may show. Only observed session state selects one. */
internal enum class OverviewPhase(val color: Int) {
    IDLE(Ntda3UiTokens.STATUS_IDLE),
    CONNECTING(Ntda3UiTokens.STATUS_CONNECTING),
    ACTIVE(Ntda3UiTokens.STATUS_ACTIVE),
    FAILURE(Ntda3UiTokens.STATUS_FAILURE),
}

internal class OverviewStatus(val phase: OverviewPhase, val title: String, val detail: String)

/**
 * Maps the engine's real [CarPlayStatus] to the overview card, keeping the last failure's
 * actionable guidance. It never invents a connected state: a bootstrap milestone stays
 * connecting until the AirPlay session is actually up.
 */
internal object Ntda3OverviewStatus {
    fun idle(context: Context): OverviewStatus = OverviewStatus(
        OverviewPhase.IDLE,
        context.getString(R.string.niplay_status_not_connected),
        context.getString(R.string.niplay_engine_not_initialized),
    )

    fun waitingForBluetooth(
        context: Context,
        deviceName: String?,
        noKnownDevices: Boolean = false,
    ): OverviewStatus {
        val detail = when {
            noKnownDevices -> context.getString(R.string.niplay_status_waiting_paired_iphone)
            !deviceName.isNullOrBlank() ->
                context.getString(R.string.niplay_bt_auto_connecting_format, deviceName)
            else -> context.getString(R.string.niplay_bt_auto_connecting_known)
        }
        return OverviewStatus(
            OverviewPhase.CONNECTING,
            context.getString(R.string.niplay_status_connecting),
            detail,
        )
    }

    fun from(
        context: Context,
        status: CarPlayStatus,
        sessionActive: Boolean,
        transport: CarPlayTransport,
        wirelessMode: WirelessHotspotMode,
    ): OverviewStatus {
        val detail = if (status is CarPlayStatus.Failed) {
            Ntda3ConnectionFailureGuidance.driverGuidance(
                context,
                status,
                wireless = transport == CarPlayTransport.WIRELESS,
                mode = wirelessMode,
            )
        } else {
            Ntda3StatusText.forStatus(context, status, transport, wirelessMode)
        }
        return when {
            // A failure outranks everything: it is the last actionable thing the driver needs.
            status is CarPlayStatus.Failed -> OverviewStatus(
                OverviewPhase.FAILURE, context.getString(R.string.niplay_status_failed), detail)
            // The session is gone: the card must not stay green after teardown.
            status == CarPlayStatus.ControlEnded -> OverviewStatus(
                OverviewPhase.IDLE, context.getString(R.string.niplay_status_not_connected), detail)
            // A live session is active on both transports; wired never reports WirelessActive.
            sessionActive -> OverviewStatus(
                OverviewPhase.ACTIVE, context.getString(R.string.niplay_carplay_session_active), detail)
            else -> OverviewStatus(
                OverviewPhase.CONNECTING, context.getString(R.string.niplay_status_connecting), detail)
        }
    }
}
