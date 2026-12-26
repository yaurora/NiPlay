package com.shilapi.niplay.ntda3

import android.os.SystemClock

internal const val MAX_PARKED_SIGNAL_AGE_MILLIS = 5_000L

/** Diagnostic reason for the P350 parked-video safety gate decision. */
internal enum class Ntda3ParkedReason {
    PARKED,
    NO_SIGNAL,
    STALE_SIGNAL,
    MOVING,
    REVERSING,
    BRAKE_RELEASED,
    BRAKE_UNKNOWN,
}

internal data class Ntda3ParkedDecision(
    val parked: Boolean?,
    val reason: Ntda3ParkedReason,
    val speedKmh: Int? = null,
)

/**
 * Conservative parked-state inference for P350 head units (where `Gear` callbacks are gated and
 * MCU only emits `65H.AUTO_SPEED` while moving / changing speed — stationary cold-boot logs show
 * `AUTO_SPEED=0` frames with `Diagnose.getSpeed() == -1` while `65H.BRAKE` still reports engaged
 * handbrake `pkb=1`, matching OEM `VehicleManager.isSafetyLockEnabled() = mSafetyLock && !mHandBrake`).
 *
 * Fail-closed:
 * - missing or stale (`> 5 s` or clock-rewound) snapshots return `null` (`allowed = false`);
 * - any positive speed (`speedKmh > 0`), active reverse (`IBINDER_REVERSE` / `Diagnose.getReverse`),
 *   or released handbrake (`brake == 0`) immediately returns `false`;
 * - unreceived handbrake (`brake == null`) returns `null`;
 * - only a verified engaged handbrake (`brake > 0`, impossible from Java defaults) with
 *   non-moving speed (`speedKmh == null || speedKmh == 0`) and non-reversing state returns `true`.
 */
internal fun evaluateParkedState(
    signals: VehicleSignals?,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    maxAgeMs: Long = MAX_PARKED_SIGNAL_AGE_MILLIS,
): Ntda3ParkedDecision {
    if (signals == null) return Ntda3ParkedDecision(null, Ntda3ParkedReason.NO_SIGNAL)
    if (signals.updatedAtElapsedMs > 0L) {
        val ageMs = nowElapsedMs - signals.updatedAtElapsedMs
        if (ageMs < 0L || ageMs > maxAgeMs) {
            return Ntda3ParkedDecision(null, Ntda3ParkedReason.STALE_SIGNAL, signals.speedKmh)
        }
    }
    val speed = signals.speedKmh
    if (speed != null && speed > 0) {
        return Ntda3ParkedDecision(false, Ntda3ParkedReason.MOVING, speed)
    }
    val reversing = signals.reverseBinderState == true || (signals.reverseState ?: 0) > 0
    if (reversing) {
        return Ntda3ParkedDecision(false, Ntda3ParkedReason.REVERSING, speed)
    }
    val brake = signals.handbrakeState?.takeIf { it >= 0 } ?: signals.parkState?.takeIf { it >= 0 }
    if (brake == 0) {
        return Ntda3ParkedDecision(false, Ntda3ParkedReason.BRAKE_RELEASED, speed)
    }
    if (brake != null && brake > 0 && (speed == null || speed == 0)) {
        return Ntda3ParkedDecision(true, Ntda3ParkedReason.PARKED, speed)
    }
    return Ntda3ParkedDecision(null, Ntda3ParkedReason.BRAKE_UNKNOWN, speed)
}

internal fun resolveParkedState(
    signals: VehicleSignals?,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    maxAgeMs: Long = MAX_PARKED_SIGNAL_AGE_MILLIS,
): Boolean? = evaluateParkedState(signals, nowElapsedMs, maxAgeMs).parked
