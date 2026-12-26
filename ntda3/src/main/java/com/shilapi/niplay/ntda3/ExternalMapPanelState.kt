package com.shilapi.niplay.ntda3

internal data class ExternalMapFrameTiming(
    val firstFrameLatencyMillis: Long?,
    val transportLatencyMillis: Long,
)

/** Generation, visibility and timing for an externally produced map stream. */
internal class ExternalMapPanelState {
    private var generation = 0L
    private var attached = false
    private var hasFrame = false
    private var attachStartedNanos: Long? = null

    val visible: Boolean get() = attached && hasFrame

    fun isCurrent(token: Long): Boolean = token == generation

    fun onStart(): Long {
        generation++
        attached = false
        hasFrame = false
        attachStartedNanos = null
        return generation
    }

    fun onAttachStarted(token: Long, startedNanos: Long) {
        if (token != generation) return
        attached = false
        hasFrame = false
        attachStartedNanos = startedNanos
    }

    fun onAttached(token: Long) {
        if (token != generation) return
        attached = true
    }

    fun onFrame(token: Long, senderNanos: Long, receivedNanos: Long): ExternalMapFrameTiming? {
        val started = attachStartedNanos
        if (token != generation || !attached || started == null) return null
        val first = !hasFrame
        hasFrame = true
        return ExternalMapFrameTiming(
            if (first) (receivedNanos - started).coerceAtLeast(0L) / 1_000_000L else null,
            (receivedNanos - senderNanos).coerceAtLeast(0L) / 1_000_000L,
        )
    }

    fun onDisconnected(): Long {
        generation++
        attached = false
        hasFrame = false
        attachStartedNanos = null
        return generation
    }
}
