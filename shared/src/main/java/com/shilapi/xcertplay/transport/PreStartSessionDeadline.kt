package com.shilapi.xcertplay.transport

import java.util.concurrent.TimeUnit

internal class PreStartSessionDeadline(
    timeoutMillis: Long,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val budgetMillis = timeoutMillis.coerceAtMost(TIMEOUT_MILLIS)
    private val startedNanos = nowNanos()

    init {
        require(timeoutMillis > 0) { "Pre-StartSession timeout must be positive" }
    }

    fun remainingMillis(transport: String, stage: () -> String): Long {
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis((nowNanos() - startedNanos).coerceAtLeast(0))
        val remaining = budgetMillis - elapsedMillis
        if (remaining <= 0) {
            throw IphoneUsbException.TimedOut(
                "$transport CarPlay StartSession was not sent within ${budgetMillis}ms " +
                    "(stage ${stage()})",
            )
        }
        return remaining
    }

    companion object {
        const val TIMEOUT_MILLIS = 60_000L
    }
}
