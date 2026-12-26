package com.shilapi.xcertplay.hud

/** One instrument-cluster frame in the AMap broadcast vocabulary accepted by the stock AMap adapter. */
internal data class BydClusterFrame(
    val icon: Int,
    val roundaboutExit: Int,
    val distanceMeters: Int,
    val road: String = "",
    val routeRemainingMeters: Int = -1,
    val routeRemainingSeconds: Int = -1,
) {
    companion object {
        /** Apple iAP2 RouteGuidanceManeuverType -> AMap NEW_ICON (+ ROUNG_ABOUT_NUM). */
        fun from(maneuver: BydAppleManeuver): BydClusterFrame {
            val guidance = ClusterTurnGuidance.from(maneuver)
            val remainingMeters = maneuver.remainingMeters?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: -1
            val remainingSeconds = maneuver.remainingSeconds?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: -1
            return BydClusterFrame(guidance.icon, guidance.roundaboutExit, guidance.distanceMeters,
                guidance.road, remainingMeters, remainingSeconds)
        }
    }
}
