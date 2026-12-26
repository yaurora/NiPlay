package com.shilapi.niplay.ntda3

/**
 * Resolves automatic CarPlay day/night appearance from polled head-unit signals:
 * 1. Explicit OEM day/night (`0 = day`, `1 = night`),
 * 2. Headlight illumination (`diagnoseLights > 0`, when reported non-negative),
 * 3. Android `Configuration.UI_MODE_NIGHT_MASK` fallback.
 */
internal fun resolveAutoNightMode(signals: VehicleSignals?, systemUiNight: Boolean): Boolean = when {
    signals?.dayNightMode == 0 -> false
    signals?.dayNightMode == 1 -> true
    signals?.diagnoseLights != null && signals.diagnoseLights >= 0 -> signals.diagnoseLights > 0
    else -> systemUiNight
}
