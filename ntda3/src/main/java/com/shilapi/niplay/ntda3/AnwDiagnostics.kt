package com.shilapi.niplay.ntda3

import android.util.Log

/** What a listen ladder segment ended as; the vendor's free text never leaves the seam. */
internal enum class AnwRoleOutcome { CONNECTED, NO_INBOUND, FAILED }

internal enum class AnwRegistryAction { REGISTER, UNREGISTER }

/**
 * The only ANW text allowed into logcat, so one approved run can be analysed offline.
 *
 * Every line is a fixed field list built from reviewed values only: no address, SSID, pairing
 * identifier, payload, key or vendor message is ever accepted as input, and a field the firmware
 * does not report is written as `missing` instead of being invented. Lines are emitted at stage
 * boundaries (per route, per ladder segment, once per callback/cleanup), never per packet or per
 * poll; [AnwDiagnosticLog] additionally bounds how many can reach the log for one attempt.
 */
internal object AnwDiagnostics {
    const val TAG = "NiPlayBT"
    const val MISSING = "missing"

    /**
     * Runs one observation. The observer is the only code that can fail here, and a failing
     * observer must never change the operation it describes (a successful connect staying
     * successful, a cleanup finishing, a callback still being handled).
     */
    fun report(observation: () -> Unit) {
        try {
            observation()
        } catch (_: Exception) {
            // Diagnostics are observational only.
        }
    }

    /** Marks the start of one driver attempt; its evidence gets a fresh budget. */
    fun attempt(index: Int): String = line("attempt", "index" to index)

    /** One connect attempt: the vendor status and output index it returned, or why it returned none. */
    fun connect(
        stage: String,
        route: AnwConnectionRoute,
        result: AnwConnectAttemptResult?,
        error: Throwable? = null,
        elapsedMs: Long,
        budgetSkipped: Boolean = false,
    ): String {
        val outcome = when {
            budgetSkipped -> "budget-skipped"
            error != null -> "error"
            result != null && result.status >= 0 && result.index >= 0 -> "ok"
            else -> "rejected"
        }
        return line("connect",
            "stage" to stage,
            "route" to route.diagnostic,
            "result" to outcome,
            "status" to result?.status,
            // -1 is the out-parameter's initial value, not a vendor index: never report it as one.
            "index" to result?.index?.takeIf { it >= 0 },
            "elapsedMs" to elapsedMs,
            "errorClass" to error,
        )
    }

    /** One listen-ladder rung; a listen rung has no vendor status, which stays explicit. */
    fun segment(mode: AnwBluetoothMode, outcome: AnwRoleOutcome, index: Int?, elapsedMs: Long): String =
        line("connect",
            "stage" to "ladder",
            "role" to mode.name,
            "result" to when (outcome) {
                AnwRoleOutcome.CONNECTED -> "ok"
                AnwRoleOutcome.NO_INBOUND -> "no-inbound"
                AnwRoleOutcome.FAILED -> "failed"
            },
            "status" to null,
            "index" to index,
            "elapsedMs" to elapsedMs,
        )

    /** Ready wait outcome: the query result and the connect status stay separate, each possibly absent. */
    fun ready(
        stage: String,
        route: AnwConnectionRoute,
        index: Int,
        polls: Int,
        queryStatus: Int?,
        nConnectStatus: Int?,
        error: Throwable?,
    ): String = line("ready",
        "stage" to stage,
        "route" to route.diagnostic,
        "index" to index,
        "ready" to (error == null),
        "polls" to polls,
        "queryStatus" to queryStatus,
        "nConnectStatus" to nConnectStatus,
        "errorClass" to error,
    )

    /** The first inbound frame that made a listen segment usable. */
    fun firstFrame(family: AnwTransportFamily, index: Int, bytes: Int, elapsedMs: Long): String =
        line("callback-first",
            "family" to family.label,
            "index" to index,
            // The ANW binder parcel carries index+bytes+length only: there is no channel field.
            "channel" to null,
            "bytes" to bytes,
            "elapsedMs" to elapsedMs,
        )

    /**
     * A frame the armed link did not accept. An unarmed link (index -1) accepts any frame, so the
     * only observed drop is a frame for another index; nothing is invented for the absent case.
     */
    fun droppedFrame(family: AnwTransportFamily, index: Int, activeIndex: Int): String =
        line("callback-dropped",
            "family" to family.label,
            "index" to index,
            "activeIndex" to activeIndex,
            "reason" to "wrong-index",
        )

    fun registry(
        family: AnwTransportFamily,
        action: AnwRegistryAction,
        elapsedMs: Long,
        error: Throwable? = null,
    ): String = line("registry",
        "family" to family.label,
        "action" to action.name.lowercase(),
        "elapsedMs" to elapsedMs,
        "errorClass" to error,
    )

    fun cleanup(family: AnwTransportFamily, index: Int, elapsedMs: Long, error: Throwable? = null): String =
        line("cleanup",
            "family" to family.label,
            "index" to index,
            "elapsedMs" to elapsedMs,
            "errorClass" to error,
        )

    /** How many lines of [attempt] the cap dropped; written when the next attempt starts or on close. */
    fun suppressed(attempt: Int, count: Int): String =
        line("diagnostics-suppressed", "attempt" to attempt, "count" to count)

    /** Null becomes `missing`; a throwable contributes its class name only, never its message. */
    private fun line(event: String, vararg fields: Pair<String, Any?>): String = buildString {
        append("anw event=").append(event)
        for ((key, value) in fields) {
            if (value == null) {
                if (key == "errorClass") continue
                append(' ').append(key).append('=').append(MISSING)
            } else if (value is Throwable) {
                append(' ').append(key).append('=').append(safeClassName(value))
            } else {
                append(' ').append(key).append('=').append(value)
            }
        }
    }

    private fun safeClassName(error: Throwable): String =
        error.javaClass.simpleName.take(40).replace(Regex("[^A-Za-z0-9_$]"), "?")
}

/**
 * The bounded logcat sink. The budget is per driver attempt, because one client survives several
 * attempts (reconnect/restart reuse it), and the cap keeps a misbehaving vendor or a future call
 * site from flooding the log. A sink that throws is ignored: diagnostics never change an outcome.
 */
internal class AnwDiagnosticLog(
    private val maxLines: Int = MAX_LINES,
    private val sink: (String) -> Unit = { Log.i(AnwDiagnostics.TAG, it) },
) {
    private var emitted = 0
    private var suppressed = 0
    private var attempts = 0

    @Volatile private var closed = false

    /** Starts one attempt's budget; the previous attempt's suppression count is written first. */
    fun beginAttempt() {
        val previousAttempt: Int
        val dropped: Int
        val nextAttempt: Int
        synchronized(this) {
            if (closed) return
            previousAttempt = attempts
            dropped = suppressed
            attempts += 1
            nextAttempt = attempts
            emitted = 0
            suppressed = 0
        }
        if (previousAttempt > 0 && dropped > 0) {
            write(AnwDiagnostics.suppressed(previousAttempt, dropped))
        }
        write(AnwDiagnostics.attempt(nextAttempt))
    }

    fun emit(line: String) {
        synchronized(this) {
            if (closed) return
            if (emitted < maxLines) {
                emitted++
            } else {
                suppressed++
                return
            }
        }
        // Outside the lock: a slow sink must not hold up the caller's vendor or callback path.
        write(line)
    }

    fun close() {
        val dropped: Int
        val attempt: Int
        synchronized(this) {
            if (closed) return
            closed = true
            dropped = suppressed
            attempt = attempts
        }
        if (dropped > 0) write(AnwDiagnostics.suppressed(attempt, dropped))
    }

    /** A cap-exhausted attempt only reports its count once the next attempt starts or on close. */
    private fun write(line: String) {
        try {
            sink(line)
        } catch (_: Exception) {
            // Diagnostics are observational: a broken sink must not interrupt the operation.
        }
    }

    companion object {
        /** Worst observed per attempt: 4 routes + 3 ladder rungs + 2 registrations + 2 cleanups + frames. */
        const val MAX_LINES = 20
    }
}
