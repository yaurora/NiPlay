package com.shilapi.xcertplay.orchestration

import java.util.EnumMap
import java.util.EnumSet

/**
 * Thread-safe, monotonic-clock stage timing tracker for wireless CarPlay bring-up.
 *
 * Each wireless bring-up generation maintains its own monotonic timeline anchored at its start
 * (or an optional one-shot [PreStartSeed] for pre-controller stages such as Stage 0 Bluetooth
 * pre-gate or vendor seam initialization). Cumulative elapsed and step-to-step delta durations
 * are always computed in chronological order and clamped to >= 0 ms, even across [System.nanoTime]
 * wrap-around or parallel milestone completion.
 */
class WirelessBringupTimings(
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class Stage(val token: String) {
        BT_GATE("bt_gate"),
        SESSION_INIT("session_init"),
        VENDOR_SEAMS("vendor_seams"),
        HOTSPOT_READY("hotspot_ready"),
        VPN_ATTACHED("vpn_attached"),
        ANW_SLOTS_CLEARED("anw_slots_cleared"),
        RFCOMM_READY("rfcomm_ready"),
        IAP2_WIFI_SENT("iap2_wifi_sent"),
        BONJOUR_READY("bonjour_ready"),
        IAP2_START_SENT("iap2_start_sent"),
        AIRPLAY_ACTIVE("airplay_active"),
        VIDEO_FIRST_FRAME("video_first_frame"),
        AUDIO_FIRST_PCM("audio_first_pcm"),
        WIRELESS_ACTIVE("wireless_active"),
    }

    enum class Outcome(val token: String) {
        IN_PROGRESS("in_progress"),
        ACTIVE("active"),
        ACTIVE_FALLBACK("fallback"),
        FAILED("failed"),
        TIMED_OUT("timeout"),
        CANCELLED("cancelled"),
        TEARDOWN("teardown"),
        AUTO_RECONNECT("auto_reconnect"),
    }

    /** Optional pre-controller timestamps consumed once by the next [beginGeneration] call. */
    data class PreStartSeed(
        val originNanos: Long,
        val stages: Map<Stage, Long> = emptyMap(),
    )

    data class StageTiming(
        val stage: Stage,
        val elapsedMs: Long,
        val deltaMs: Long,
    )

    data class Snapshot(
        val generation: Int,
        val outcome: Outcome,
        val totalMs: Long,
        val lastStage: Stage?,
        val blockedAt: Stage?,
        val cause: String?,
        val stages: List<StageTiming>,
    ) {
        /**
         * Formats a single-line redacted diagnostic summary guaranteed to stay within the
         * 700-character export line cap and free of credentials, MACs, IPs, SSIDs, and device names.
         */
        fun formatSummaryLine(): String = buildString {
            append(DIAGNOSTIC_PREFIX)
            append(" gen=").append(generation)
            append(" outcome=").append(outcome.token)
            append(" totalMs=").append(totalMs)
            append(" lastStage=").append(lastStage?.token ?: "none")
            blockedAt?.let { append(" blockedAt=").append(it.token) }
            cause?.let { append(" cause=").append(it) }
            append(" stages=[")
            stages.forEachIndexed { index, entry ->
                if (index > 0) append(',')
                append(entry.stage.token)
                    .append('=').append(entry.elapsedMs)
                    .append("(+").append(entry.deltaMs).append(')')
            }
            append(']')
        }
    }

    private val lock = Any()
    private var pendingSeed: PreStartSeed? = null
    private var activeGeneration: Int = NO_GENERATION
    private var originNanos: Long = 0L
    private val stageTimestamps = EnumMap<Stage, Long>(Stage::class.java)
    private val inFlightStages = EnumSet.noneOf(Stage::class.java)
    private var inFlightStage: Stage? = null
    private var outcome: Outcome = Outcome.IN_PROGRESS
    private var blockedAt: Stage? = null
    private var cause: String? = null
    private var terminalRecorded: Boolean = false
    private var terminalEndNanos: Long? = null
    private var lastTerminalSnapshot: Snapshot? = null

    /** Registers a one-shot seed to be consumed by the next [beginGeneration]. */
    fun seedNextAttempt(seed: PreStartSeed) {
        synchronized(lock) {
            pendingSeed = PreStartSeed(seed.originNanos, seed.stages.toMap())
        }
    }

    /** Ensures a pending seed exists without overwriting an earlier externally supplied seed. */
    fun ensurePendingSeedOrigin(originNanos: Long = nanoTime()) {
        synchronized(lock) {
            if (pendingSeed == null) {
                pendingSeed = PreStartSeed(originNanos)
            }
        }
    }

    /** Records a pre-start stage into the pending seed if not already present. */
    fun recordPendingSeedStageIfAbsent(stage: Stage, atNanos: Long = nanoTime()) {
        synchronized(lock) {
            val current = pendingSeed ?: PreStartSeed(atNanos)
            if (stage !in current.stages) {
                val updated = LinkedHashMap(current.stages)
                updated[stage] = atNanos
                pendingSeed = current.copy(stages = updated)
            }
        }
    }

    fun clearPendingSeed() {
        synchronized(lock) {
            pendingSeed = null
        }
    }

    /**
     * Resets all per-generation state and begins tracking [generation].
     * Any pending [PreStartSeed] is consumed once so subsequent generations never inherit stale timestamps.
     */
    fun beginGeneration(generation: Int, seed: PreStartSeed? = null) {
        val now = nanoTime()
        synchronized(lock) {
            val resolvedSeed = seed ?: pendingSeed
            pendingSeed = null
            activeGeneration = generation
            stageTimestamps.clear()
            inFlightStages.clear()
            inFlightStage = null
            outcome = Outcome.IN_PROGRESS
            blockedAt = null
            cause = null
            terminalRecorded = false
            terminalEndNanos = null

            if (resolvedSeed != null && (now - resolvedSeed.originNanos) >= 0L) {
                originNanos = resolvedSeed.originNanos
                val maxOffset = now - originNanos
                resolvedSeed.stages.forEach { (stage, tsNanos) ->
                    val rawOffset = tsNanos - originNanos
                    val clampedOffset = rawOffset.coerceIn(0L, maxOffset)
                    stageTimestamps[stage] = originNanos + clampedOffset
                }
            } else {
                originNanos = now
            }
        }
    }

    /** Records which stage is currently executing so an abort/timeout reports the exact stuck point. */
    fun markInFlight(generation: Int, stage: Stage) {
        synchronized(lock) {
            if (generation != activeGeneration || terminalRecorded) return
            inFlightStages.add(stage)
            inFlightStage = stage
        }
    }

    /**
     * Records [stage] once for [generation] (first-write-wins).
     *
     * Returns an updated [Snapshot] only when a post-active milestone (such as [Stage.VIDEO_FIRST_FRAME]
     * or [Stage.AUDIO_FIRST_PCM]) arrives after the generation already reached [Outcome.ACTIVE] or
     * [Outcome.ACTIVE_FALLBACK], allowing the caller to emit one enriched summary line.
     */
    fun recordStage(generation: Int, stage: Stage, atNanos: Long = nanoTime()): Snapshot? {
        synchronized(lock) {
            return recordStageLocked(generation, stage, atNanos)
        }
    }

    /**
     * Records an asynchronous pre-start/startup stage (such as [Stage.VENDOR_SEAMS]) into the
     * pending seed if no wireless generation has started yet, or directly into generation 1 if
     * generation 1 is already active. Later generations (>= 2) ignore this late initial-start signal.
     */
    fun recordFirstGenerationStageOrPendingSeed(stage: Stage, atNanos: Long = nanoTime()): Snapshot? {
        synchronized(lock) {
            if (activeGeneration == NO_GENERATION) {
                val current = pendingSeed ?: PreStartSeed(atNanos)
                if (stage !in current.stages) {
                    val updated = LinkedHashMap(current.stages)
                    updated[stage] = atNanos
                    pendingSeed = current.copy(stages = updated)
                }
                return null
            }
            if (activeGeneration == 1) {
                return recordStageLocked(1, stage, atNanos)
            }
            return null
        }
    }

    private fun recordStageLocked(generation: Int, stage: Stage, atNanos: Long): Snapshot? {
        if (generation != activeGeneration) return null
        if (stage in stageTimestamps) return null
        if (terminalRecorded && outcome != Outcome.ACTIVE && outcome != Outcome.ACTIVE_FALLBACK) {
            return null
        }
        stageTimestamps[stage] = atNanos
        inFlightStages.remove(stage)
        if (inFlightStage == stage) {
            inFlightStage = inFlightStages.minByOrNull { it.ordinal }
        }
        if (terminalRecorded && (outcome == Outcome.ACTIVE || outcome == Outcome.ACTIVE_FALLBACK)) {
            val previousEnd = terminalEndNanos
            val endNanos = if (previousEnd == null) atNanos else maxNanos(previousEnd, atNanos)
            terminalEndNanos = endNanos
            return buildSnapshotLocked(endNanos).also { lastTerminalSnapshot = it }
        }
        return null
    }

    /**
     * Marks [generation] active ([Outcome.ACTIVE] or [Outcome.ACTIVE_FALLBACK]) and returns its
     * finalized [Snapshot]. Also supports promoting [Outcome.ACTIVE_FALLBACK] to [Outcome.ACTIVE]
     * when the Type-130 tunnel becomes ready later. Repeated calls for the same state return null.
     */
    fun finishActive(
        generation: Int,
        fallback: Boolean = false,
        reason: String? = null,
        atNanos: Long = nanoTime(),
    ): Snapshot? {
        synchronized(lock) {
            if (generation != activeGeneration) return null
            if (!terminalRecorded) {
                if (Stage.WIRELESS_ACTIVE !in stageTimestamps) {
                    stageTimestamps[Stage.WIRELESS_ACTIVE] = atNanos
                }
                outcome = if (fallback) Outcome.ACTIVE_FALLBACK else Outcome.ACTIVE
                blockedAt = null
                inFlightStages.clear()
                inFlightStage = null
                cause = if (fallback) sanitizeCause(reason ?: "handoff_fallback") else null
                terminalRecorded = true
                terminalEndNanos = atNanos
                return buildSnapshotLocked(atNanos).also { lastTerminalSnapshot = it }
            }
            if (outcome == Outcome.ACTIVE_FALLBACK && !fallback) {
                outcome = Outcome.ACTIVE
                cause = null
                val previousEnd = terminalEndNanos
                val endNanos = if (previousEnd == null) atNanos else maxNanos(previousEnd, atNanos)
                terminalEndNanos = endNanos
                return buildSnapshotLocked(endNanos).also { lastTerminalSnapshot = it }
            }
            return null
        }
    }

    /**
     * Marks an in-progress [generation] as failed/timed-out/cancelled/teardown/auto-reconnecting.
     * Returns null if [generation] is stale or already finalized (never overwrites an active or
     * earlier terminal outcome).
     */
    fun finishFailure(
        generation: Int,
        outcome: Outcome,
        reason: String? = null,
        failedStage: Stage? = null,
        atNanos: Long = nanoTime(),
    ): Snapshot? {
        require(
            outcome != Outcome.IN_PROGRESS &&
                outcome != Outcome.ACTIVE &&
                outcome != Outcome.ACTIVE_FALLBACK,
        ) { "finishFailure requires a non-active terminal outcome, got $outcome" }
        synchronized(lock) {
            if (generation != activeGeneration || terminalRecorded) return null
            this.outcome = outcome
            this.blockedAt = failedStage ?: inFlightStages.minByOrNull { it.ordinal } ?: inFlightStage
            this.cause = sanitizeCause(reason)
            this.terminalRecorded = true
            this.terminalEndNanos = atNanos
            return buildSnapshotLocked(atNanos).also { lastTerminalSnapshot = it }
        }
    }

    /**
     * Finalizes a pre-wireless failure (e.g. MFi initialization failure before generation 1 starts)
     * using the pending seed if no wireless generation has started yet.
     */
    fun finishPreStartFailure(
        outcome: Outcome,
        reason: String? = null,
        failedStage: Stage = Stage.SESSION_INIT,
        requirePendingSeed: Boolean = false,
        atNanos: Long = nanoTime(),
    ): Snapshot? {
        require(
            outcome != Outcome.IN_PROGRESS &&
                outcome != Outcome.ACTIVE &&
                outcome != Outcome.ACTIVE_FALLBACK,
        ) { "finishPreStartFailure requires a non-active terminal outcome, got $outcome" }
        synchronized(lock) {
            if (activeGeneration != NO_GENERATION) return null
            val resolvedSeed = pendingSeed
            if (requirePendingSeed && resolvedSeed == null) return null
            pendingSeed = null
            activeGeneration = PRE_START_GENERATION
            stageTimestamps.clear()
            inFlightStages.clear()
            inFlightStage = null
            if (resolvedSeed != null && (atNanos - resolvedSeed.originNanos) >= 0L) {
                originNanos = resolvedSeed.originNanos
                val maxOffset = atNanos - originNanos
                resolvedSeed.stages.forEach { (stage, tsNanos) ->
                    val clampedOffset = (tsNanos - originNanos).coerceIn(0L, maxOffset)
                    stageTimestamps[stage] = originNanos + clampedOffset
                }
            } else {
                originNanos = atNanos
            }
            this.outcome = outcome
            this.blockedAt = failedStage
            this.cause = sanitizeCause(reason)
            this.terminalRecorded = true
            this.terminalEndNanos = atNanos
            return buildSnapshotLocked(atNanos).also { lastTerminalSnapshot = it }
        }
    }

    /** Returns the latest finalized snapshot or a live in-progress snapshot of the active generation. */
    fun currentSnapshot(): Snapshot? {
        val now = nanoTime()
        synchronized(lock) {
            if (activeGeneration == NO_GENERATION) return lastTerminalSnapshot
            if (terminalRecorded) return lastTerminalSnapshot
            return buildSnapshotLocked(now)
        }
    }

    /** Returns the most recently finalized snapshot, if any. */
    fun latestTerminalSnapshot(): Snapshot? = synchronized(lock) { lastTerminalSnapshot }

    private fun buildSnapshotLocked(endNanos: Long): Snapshot {
        data class OrderedStage(val stage: Stage, val offsetNanos: Long)

        val ordered = stageTimestamps.entries
            .map { (stage, tsNanos) ->
                OrderedStage(stage, (tsNanos - originNanos).coerceAtLeast(0L))
            }
            .sortedWith(compareBy<OrderedStage>({ it.offsetNanos }, { it.stage.ordinal }))

        var prevElapsedMs = 0L
        val timings = ordered.map { entry ->
            val elapsedMs = entry.offsetNanos / NANOS_PER_MILLI
            val deltaMs = (elapsedMs - prevElapsedMs).coerceAtLeast(0L)
            prevElapsedMs = maxOf(prevElapsedMs, elapsedMs)
            StageTiming(entry.stage, elapsedMs, deltaMs)
        }
        val rawTotalMs = (endNanos - originNanos).coerceAtLeast(0L) / NANOS_PER_MILLI
        val totalMs = maxOf(rawTotalMs, prevElapsedMs)
        return Snapshot(
            generation = activeGeneration,
            outcome = outcome,
            totalMs = totalMs,
            lastStage = timings.lastOrNull()?.stage,
            blockedAt = if (outcome == Outcome.IN_PROGRESS) {
                inFlightStages.minByOrNull { it.ordinal } ?: inFlightStage
            } else {
                blockedAt
            },
            cause = cause,
            stages = timings,
        )
    }

    companion object {
        const val DIAGNOSTIC_PREFIX = "WIRELESS_TIMING"
        private const val NO_GENERATION = -1
        private const val PRE_START_GENERATION = 0
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val MAX_CAUSE_CHARS = 48

        private val SECRET_OR_SENSITIVE = Regex(
            "(?i)(pass(word|phrase)?|token|private.?key|certificate|pair.?record|ssid|body=|payload=|hex=|" +
                "(phone|device|peer|host)?name[=:]|" +
                "(?<![0-9a-f])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![0-9a-f])|" +
                "DIRECT-[0-9a-zA-Z]{2}-[0-9a-zA-Z_-]+|" +
                "\\b[0-9a-f]{24,}\\b|\\b[0-9a-f]{8}-[0-9a-f-]{27,}\\b|\\b[0-9a-f]{8}-[0-9a-f]{16}\\b|" +
                "(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])|" +
                "(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::[0-9a-f:]*(?:%[a-z0-9_.-]+)?|(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4})",
        )
        private val NON_TOKEN_CHARS = Regex("[^A-Za-z0-9_.-]+")
        private val COLLAPSE_UNDERSCORES = Regex("_+")

        private fun maxNanos(a: Long, b: Long): Long = if ((a - b) >= 0L) a else b

        /**
         * Sanitizes an optional failure/abort cause into a short redaction-safe token.
         * Any input matching credentials, network identifiers, MAC/IP/UUID patterns, or control
         * markers collapses to `"redacted"`.
         */
        fun sanitizeCause(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            if (raw.contains('\n') || raw.contains('\r') || raw.contains("TRACE ") || raw.contains("PHONE ")) {
                return "redacted"
            }
            if (SECRET_OR_SENSITIVE.containsMatchIn(raw)) {
                return "redacted"
            }
            val cleaned = NON_TOKEN_CHARS.replace(raw.trim(), "_")
                .let { COLLAPSE_UNDERSCORES.replace(it, "_") }
                .trim('_')
                .take(MAX_CAUSE_CHARS)
            if (cleaned.isEmpty() || SECRET_OR_SENSITIVE.containsMatchIn(cleaned)) {
                return "redacted"
            }
            return cleaned
        }

        /** Formats a one-shot summary for pre-controller failures (e.g. Stage 0 BT gate or MFi asset checks). */
        fun formatOneShotFailure(
            originNanos: Long,
            endNanos: Long,
            stages: Map<Stage, Long> = emptyMap(),
            outcome: Outcome = Outcome.FAILED,
            blockedAt: Stage,
            reason: String? = null,
            generation: Int = PRE_START_GENERATION,
        ): String {
            val tracker = WirelessBringupTimings(nanoTime = { endNanos })
            tracker.beginGeneration(generation, PreStartSeed(originNanos, stages))
            val snapshot = requireNotNull(
                tracker.finishFailure(
                    generation = generation,
                    outcome = outcome,
                    reason = reason,
                    failedStage = blockedAt,
                    atNanos = endNanos,
                ),
            ) { "Fresh tracker must finalize one-shot failure" }
            return snapshot.formatSummaryLine()
        }
    }
}
