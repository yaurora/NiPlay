package com.shilapi.xcertplay.hud

internal data class BydHudGuidance(
    val distanceMeters: Int,
    /** Native HUD arrow (field 28). */
    val maneuver: Int,
    /** Gaode maneuver code: selects the HUD icon (field 8). */
    val gaode: Int = 0,
    val road: String = "",
    val arrivalEpochSeconds: Long? = null,
)

internal typealias BydAppleManeuver = AppleManeuver
internal typealias BydHudRouteChange = RouteGuidanceChange
internal typealias BydHudRouteState = RouteGuidanceState

/** BYD's HUD vocabulary is an adapter over the vendor-neutral Apple route state. */
internal fun RouteGuidanceState.current(): BydHudGuidance? {
    val apple = currentApple() ?: return null
    val gaode = BydManeuverCodes.gaode(apple.type, apple.drivingSide)
    return BydHudGuidance(
        distanceMeters = apple.distanceMeters,
        maneuver = BydManeuverCodes.hudArrow(gaode),
        gaode = gaode,
        road = apple.road,
        arrivalEpochSeconds = apple.arrivalEpochSeconds,
    )
}
