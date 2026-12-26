package com.shilapi.xcertplay.network

import android.net.wifi.p2p.WifiP2pGroup
import android.os.Build

internal object P2pBandVerification {
    data class Observation(
        val band: WifiP2pBand?,
        val channel: Int?,
        val frequencyMHz: Int?,
        val unknownReason: String?,
    )

    fun fromFrequency(
        frequencyMHz: Int?,
        unavailableReason: String = "group_frequency_not_reported",
    ): Observation {
        val reported = frequencyMHz?.takeIf { it > 0 }
        val channel = reported?.let(::wifiFrequencyMhzToChannel)
        val band = when {
            channel == null -> null
            WifiP2pBand.FIVE_GHZ.contains(reported) -> WifiP2pBand.FIVE_GHZ
            WifiP2pBand.TWO_GHZ.contains(reported) -> WifiP2pBand.TWO_GHZ
            else -> null
        }
        if (band != null) return Observation(band, channel, reported, null)
        return Observation(
            band = null,
            channel = null,
            frequencyMHz = reported,
            unknownReason = if (reported == null) unavailableReason
                else "unsupported_group_frequency_${reported}MHz",
        )
    }

    fun fromGroup(group: WifiP2pGroup, sdkInt: Int = Build.VERSION.SDK_INT): Observation {
        // Before API 29 there is no frequency getter. Use the supplicant's freq=... log as the
        // source of truth for the actual band instead of guessing from an unavailable framework value.
        if (sdkInt < Build.VERSION_CODES.Q) {
            return fromFrequency(null, "framework_has_no_frequency_api_on_api$sdkInt")
        }
        val reading = runCatching { group.frequency }
        val failure = reading.exceptionOrNull()
        val reason = when (failure) {
            null -> "group_frequency_not_reported"
            is NoSuchMethodError -> "group_frequency_api_unavailable"
            else -> "group_frequency_read_failed_${failure.javaClass.simpleName}"
        }
        return fromFrequency(reading.getOrNull(), reason)
    }

    fun diagnostic(
        request: P2pCreationRequest,
        actual: Observation,
        acceptedBySupplicant: Boolean = false,
    ): String {
        val requestedBand = requestedBand(request)
        val actualDescription = if (actual.band == null) {
            "band=unknown (${actual.unknownReason ?: "unspecified"}) channel=unknown"
        } else {
            "band=${actual.band.diagnosticLabel} channel=${actual.channel}"
        }
        val matched = when {
            actual.band == null -> "unverified"
            request.frequencyMHz != null -> (request.frequencyMHz == actual.frequencyMHz).toString()
            requestedBand != null -> (requestedBand == actual.band).toString()
            else -> "system_selected"
        }
        val warning = if (requestedBand == WifiP2pBand.FIVE_GHZ && actual.band == WifiP2pBand.TWO_GHZ) {
            " warning=requested_5GHz_actual_2.4GHz"
        } else ""
        val supplicantAcceptance = if (acceptedBySupplicant) " acceptedBySupplicant=true" else ""
        val requestedChannel = request.frequencyMHz?.let(::wifiFrequencyMhzToChannel)
        return "Wi-Fi P2P actual $actualDescription " +
            "requestedBand=${requestedBand?.diagnosticLabel ?: "auto"} " +
            "requestedChannel=${requestedChannel ?: "auto"} " +
            "requestedMHz=${request.frequencyMHz ?: "auto"} " +
            "actualMHz=${actual.frequencyMHz ?: "unavailable"} " +
            "matched=$matched$warning$supplicantAcceptance"
    }

    fun require5GHzFailure(actual: Observation): String? = when (actual.band) {
        WifiP2pBand.FIVE_GHZ -> null
        WifiP2pBand.TWO_GHZ ->
            "5 GHz Wi-Fi Direct is required, but the group is on 2.4 GHz channel " +
                "${actual.channel} (${actual.frequencyMHz} MHz). " +
                "Disable the 5 GHz requirement to allow 2.4 GHz."
        null ->
            "5 GHz Wi-Fi Direct is required, but the actual band is unknown " +
                "(${actual.unknownReason ?: "unspecified"}). " +
                "Disable the 5 GHz requirement to allow an unverified group."
    }

    private fun requestedBand(request: P2pCreationRequest): WifiP2pBand? = when (request.mode) {
        P2pCreationMode.ALIGNED_5_GHZ, P2pCreationMode.FIXED_5_GHZ,
        P2pCreationMode.BAND_5_GHZ -> WifiP2pBand.FIVE_GHZ
        P2pCreationMode.ALIGNED_2_GHZ, P2pCreationMode.FIXED_2_GHZ,
        P2pCreationMode.BAND_2_GHZ -> WifiP2pBand.TWO_GHZ
        P2pCreationMode.PREFERRED_CHANNEL -> request.frequencyMHz?.let { fromFrequency(it).band }
        P2pCreationMode.SYSTEM_DEFAULT -> null
    }

    private val WifiP2pBand.diagnosticLabel: String
        get() = label.replace(" ", "")
}
