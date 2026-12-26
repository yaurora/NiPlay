package com.shilapi.xcertplay.hud

/** Next-turn instruction for the dashboard overlay. Icons use the AMap NEW_ICON vocabulary. */
data class ClusterTurnGuidance(
    val icon: Int,
    val roundaboutExit: Int,
    val distanceMeters: Int,
    val road: String,
    /** Route-level arrival/duration/distance for the info strip below the card. */
    val arrivalEpochSeconds: Long? = null,
    val remainingSeconds: Long? = null,
    val remainingMeters: Long? = null,
) {
    companion object {
        private const val LEFT = 2
        private const val RIGHT = 3
        private const val SLIGHT_LEFT = 4
        private const val SLIGHT_RIGHT = 5
        private const val SHARP_LEFT = 6
        private const val SHARP_RIGHT = 7
        private const val U_TURN_LEFT = 8
        private const val STRAIGHT = 9
        private const val ROUNDABOUT_ENTER = 11
        private const val ROUNDABOUT_EXIT = 12
        private const val DESTINATION = 15
        private const val ROUNDABOUT_ENTER_CLOCKWISE = 17
        private const val ROUNDABOUT_EXIT_CLOCKWISE = 18
        private const val U_TURN_RIGHT = 19

        fun from(maneuver: AppleManeuver): ClusterTurnGuidance {
            val leftHandTraffic = maneuver.drivingSide == 1
            val distance = maneuver.distanceMeters.coerceAtLeast(0)
            val type = maneuver.type
            if (type in 28..46) {
                val icon = if (leftHandTraffic) ROUNDABOUT_ENTER_CLOCKWISE else ROUNDABOUT_ENTER
                return ClusterTurnGuidance(icon, type - 27, distance, maneuver.road,
                    maneuver.arrivalEpochSeconds, maneuver.remainingSeconds, maneuver.remainingMeters)
            }
            val icon = when (type) {
                1, 20 -> LEFT
                2, 21 -> RIGHT
                47 -> SHARP_LEFT
                48 -> SHARP_RIGHT
                13, 22, 49, 52 -> SLIGHT_LEFT
                14, 23, 50, 53 -> SLIGHT_RIGHT
                4, 18, 19, 26 -> if (leftHandTraffic) U_TURN_RIGHT else U_TURN_LEFT
                6 -> if (leftHandTraffic) ROUNDABOUT_ENTER_CLOCKWISE else ROUNDABOUT_ENTER
                7 -> if (leftHandTraffic) ROUNDABOUT_EXIT_CLOCKWISE else ROUNDABOUT_EXIT
                10, 12, 24, 25, 27 -> DESTINATION
                3, 5, 8, 9, 11, 51 -> STRAIGHT
                else -> 0 // Unknown/no maneuver must not become a false straight arrow.
            }
            return ClusterTurnGuidance(icon, 0, distance, maneuver.road,
                maneuver.arrivalEpochSeconds, maneuver.remainingSeconds, maneuver.remainingMeters)
        }

        internal fun from(frame: BydClusterFrame): ClusterTurnGuidance {
            return ClusterTurnGuidance(frame.icon, frame.roundaboutExit, frame.distanceMeters, frame.road)
        }
    }
}
