package com.shilapi.xcertplay.airplay

import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts one stream's microphone at most once: at the first downlink packet, or [SILENT_START_MILLIS]
 * after SETUP when the iPhone asks for input but plays nothing. An app voice message (Douyin, #566)
 * opens a speech-recognition stream without downlink audio, and capture waited for a packet that
 * never came. Calls still wait for their downlink: call capture uses the far-end audio as its echo
 * reference.
 */
internal class MicrophoneStart(private val start: () -> Unit) {
    private val claimed = AtomicBoolean()
    @Volatile private var silentStart: Future<*>? = null

    /** The first downlink packet arrived. [whileCurrent] decides under lock whether this stream may claim start. */
    fun onDownlink(whileCurrent: (claimStart: () -> Boolean) -> Boolean = { it() }): Boolean {
        silentStart?.cancel(false)
        if (!whileCurrent { claimed.compareAndSet(false, true) }) return false
        start()
        return true
    }

    /**
     * Starts capture after [delayMillis] unless the downlink started it first. [whileCurrent] runs
     * the claim check while the stream still owns its microphone; [start] runs after [whileCurrent]
     * returns so callers do not hold their ownership lock across [start].
     */
    fun scheduleSilentStart(
        scheduler: ScheduledExecutorService,
        delayMillis: Long,
        whileCurrent: (startNow: () -> Boolean) -> Unit,
    ) {
        silentStart = scheduler.schedule({
            var shouldStart = false
            whileCurrent {
                val won = claimed.compareAndSet(false, true)
                if (won) shouldStart = true
                won
            }
            if (shouldStart) start()
        }, delayMillis, TimeUnit.MILLISECONDS)
    }

    companion object {
        const val SILENT_START_MILLIS = 500L

        fun startsWithoutDownlink(audioType: String): Boolean = audioType != "telephony"
    }
}
