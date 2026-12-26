package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.network.WirelessStartupPolicy

internal class FirstTcpWatchdog(
    val listener: AirPlayListenerIdentity,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val onTimeout: () -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
    private val timeoutMillis: Long = WirelessStartupPolicy.FIRST_TCP_MILLIS,
    private val log: (String) -> Unit = {},
    private val hasAssociatedClient: (() -> Boolean)? = null,
    private val associatedGraceMillis: Long = WirelessStartupPolicy.FIRST_TCP_ASSOCIATED_GRACE_MILLIS,
) {
    @Volatile var terminated = false
        private set
    private var firstStartNanos: Long? = null
    private var firstAcceptNanos: Long? = null
    private var success = false
    private var graceGranted = false
    private var cancelTimer: (() -> Unit)? = null

    @Synchronized fun startSessionSent(sentAtNanos: Long) {
        if (terminated || firstStartNanos != null) return
        firstStartNanos = sentAtNanos
        log("StartSession atNs=$sentAtNanos")
        if (success || firstAcceptNanos != null) return
        val remaining = (timeoutMillis - (nowNanos() - sentAtNanos) / 1_000_000).coerceAtLeast(0)
        cancelTimer = schedule(remaining, ::expire)
    }

    @Synchronized fun accepted(event: AirPlayTcpAccepted): Boolean {
        if (terminated || event.listener !== listener || event.internal) return false
        if (firstAcceptNanos == null) {
            firstAcceptNanos = event.acceptedAtNanos
            log("first TCP atNs=${event.acceptedAtNanos}")
        }
        cancel()
        return true
    }

    @Synchronized fun sessionEstablished(): Boolean {
        if (terminated) return false
        if (!success) log("session established atNs=${nowNanos()}")
        success = true
        cancel()
        return true
    }

    @Synchronized fun terminate(): Boolean {
        if (terminated) return false
        terminated = true
        cancel()
        return true
    }

    private fun expire() {
        val probe = hasAssociatedClient
        val shouldProbe = synchronized(this) {
            if (terminated || success || firstAcceptNanos != null || firstStartNanos == null) return
            if (probe == null || graceGranted || associatedGraceMillis <= 0L) {
                terminated = true
                cancelTimer = null
                log("first TCP timeout atNs=${nowNanos()} startNs=$firstStartNanos")
                false
            } else {
                true
            }
        }
        if (!shouldProbe) {
            onTimeout()
            return
        }
        val associated = runCatching { probe?.invoke() == true }.getOrDefault(false)
        val timedOut = synchronized(this) {
            if (terminated || success || firstAcceptNanos != null || firstStartNanos == null) return
            if (associated && !graceGranted) {
                graceGranted = true
                log("first TCP grace extensionMs=$associatedGraceMillis reason=client_associated startNs=$firstStartNanos")
                cancelTimer = schedule(associatedGraceMillis, ::expire)
                false
            } else {
                terminated = true
                cancelTimer = null
                log("first TCP timeout atNs=${nowNanos()} startNs=$firstStartNanos")
                true
            }
        }
        if (timedOut) onTimeout()
    }

    private fun cancel() { cancelTimer?.invoke(); cancelTimer = null }
}
