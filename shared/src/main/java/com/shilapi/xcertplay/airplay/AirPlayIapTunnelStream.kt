package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.IOException
import java.util.ArrayDeque

/**
 * Full-duplex adapter for the CarPlay iAP2 DataStream.
 *
 * Inbound iAP2 bytes come from [IapTunnel]; outbound bytes are sent over the encrypted AirPlay
 * event channel using the `iAPSendMessage` command.
 */
internal class AirPlayIapTunnelStream(
    private val session: AirPlaySession,
    private val tunnel: IapTunnel,
    private val sendCommand: (ByteArray, Long) -> Boolean = { data, timeoutMillis ->
        session.sendIapMessage(data, timeoutMillis)
    },
    private val eventReady: () -> Boolean = { session.isEventChannelReady() },
) : BlockingDuplexByteStream {
    private val lock = Object()
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var wakeupRequested = false
    private var closed = false
    private var terminalFailure: Throwable? = null
    private var closeLocation: String? = null

    fun listen(): Int = tunnel.listen(
        object : IapTunnel.Listener {
            override fun onOpen(remoteAddress: String?) {
                // A close can land between the accept and this callback: a closed tunnel must not
                // advertise a peer connection it no longer has.
                synchronized(lock) { if (closed || terminalFailure != null) return }
                trace { "peer connected" }
            }

            override fun onIap(bytes: ByteArray) = offer(bytes)

            override fun onDebug(message: String) {
                session.logTrace(message)
            }

            override fun onClosed(cause: Throwable?) {
                // The class names the transport outcome; the message may quote an address.
                trace { "closed cause=${cause?.javaClass?.simpleName ?: "peer EOF"}" }
                val shouldCloseSession = markFailed(cause)
                if (shouldCloseSession) session.close()
            }
        },
    )

    /**
     * Diagnostics only, and bounded: a milestone says how many bytes moved, never which bytes.
     * A logging call must never change the data path.
     */
    private fun trace(message: () -> String) {
        runCatching { session.logTrace("AirPlay iAP tunnel ${message()}") }
    }

    /** One line per direction for the life of the tunnel; the payload itself never reaches a log. */
    private fun traceFirstData(direction: String, data: ByteArray) {
        when (direction) {
            "tx" -> {
                if (firstTxTraced) return
                firstTxTraced = true
            }
            else -> {
                if (firstRxTraced) return
                firstRxTraced = true
            }
        }
        trace { "first $direction bytes=${data.size}" }
    }

    // Bounded milestones: at most one line per category for the life of this tunnel, so a long
    // session cannot grow the log. A raced update can repeat one line and nothing else.
    @Volatile private var firstTxTraced = false
    @Volatile private var firstRxTraced = false
    private var firstAttemptLogged = false
    private var firstLinkFailureLogged = false
    private var firstAcceptanceLogged = false
    private var firstRejectionLogged = false
    private var eventReadyReported = false

    override fun send(data: ByteArray) {
        // A closed or failed tunnel refuses the send; its exception is the failure record and no
        // attempt or acceptance is claimed for it.
        synchronized(lock) {
            throwTerminalFailureLocked()
            if (closed) throw closedFailureLocked()
        }
        if (!tunnel.awaitPeerConnection(PEER_CONNECT_TIMEOUT_MILLIS)) {
            if (!firstLinkFailureLogged) {
                firstLinkFailureLogged = true
                trace { "iAP send failed reason=peer-not-connected bytes=${data.size}" }
            }
            // Upstream semantics: the accessory speaks first on the iAP2 tunnel. Waiting for a
            // request from the phone is not a valid readiness condition here — log it instead of
            // silently letting the first identify die, which is what the bench kept hitting.
            throw IOException("CarPlay iAP tunnel peer did not connect before identify")
        }
        synchronized(lock) {
            throwTerminalFailureLocked()
            if (closed) throw closedFailureLocked()
        }
        traceFirstData("tx", data)
        // The channel state before the call. The send below may still wait for the channel, so this
        // is an observation at attempt time, not the reason a send comes back false, and a probe
        // that fails must not change the attempt itself.
        val readyBeforeSend = runCatching { eventReady() }.getOrDefault(false)
        if (!firstAttemptLogged) {
            firstAttemptLogged = true
            trace {
                "first iAP send attempted bytes=${data.size} " +
                    "eventReadyBeforeSend=$readyBeforeSend snapshot"
            }
        }
        if (readyBeforeSend && !eventReadyReported) {
            eventReadyReported = true
            trace { "event channel ready before send" }
        }
        val sent = sendCommand(data, EVENT_READY_TIMEOUT_MILLIS)
        if (sent) {
            if (!firstAcceptanceLogged) {
                firstAcceptanceLogged = true
                trace { "first iAPSendMessage accepted bytes=${data.size}" }
            }
        } else {
            if (!firstRejectionLogged) {
                firstRejectionLogged = true
                // The snapshot is the observation; the cause is not established, because the
                // channel may have changed while the send waited.
                trace {
                    "first iAP send not accepted bytes=${data.size} " +
                        "eventReadyBeforeSend=$readyBeforeSend snapshot; cause not established"
                }
            }
            // Do not let a not-yet-ready event channel swallow the very first iAP2 frame: the phone
            // aborts the session ~1.5 s later and the log then only says "tunnel is closed".
            throw IOException("AirPlay event channel not ready for iAP message")
        }
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }

        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        synchronized(lock) {
            while (true) {
                takePendingLocked(maxBytes)?.let { chunk ->
                    wakeupRequested = false
                    traceFirstData("rx", chunk)
                    return chunk
                }
                throwTerminalFailureLocked()
                if (closed) return EMPTY
                if (wakeupRequested) {
                    wakeupRequested = false
                    return null
                }
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0) return null
                try {
                    lock.wait(
                        remainingNanos / NANOS_PER_MILLISECOND,
                        (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    override fun wakeRecv() {
        synchronized(lock) {
            if (closed || terminalFailure != null) return
            wakeupRequested = true
            lock.notifyAll()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            closeLocation = closeCaller()
            lock.notifyAll()
        }
        tunnel.close()
    }

    private fun offer(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (closed || terminalFailure != null) return
            if (pendingBytes + bytes.size > MAX_PENDING_BYTES) {
                terminalFailure = IOException("AirPlay iAP tunnel pending-data limit exceeded")
                lock.notifyAll()
                tunnel.close()
                return
            }
            pending.addLast(bytes.copyOf())
            pendingBytes += bytes.size
            lock.notifyAll()
        }
    }

    private fun markFailed(cause: Throwable?): Boolean {
        synchronized(lock) {
            if (closed || terminalFailure != null) return false
            terminalFailure = cause ?: IOException("AirPlay iAP tunnel terminated")
            lock.notifyAll()
            return true
        }
    }

    private fun throwTerminalFailureLocked() {
        val failure = terminalFailure ?: return
        throw IOException(
            "AirPlay iAP tunnel failed: " +
                "${failure.javaClass.simpleName}: ${failure.message ?: "unknown error"}",
            failure,
        )
    }

    private fun closedFailureLocked(): IOException = IOException(
        buildString {
            append("AirPlay iAP tunnel is closed")
            closeLocation?.let { append("; requested by $it") }
        },
    )

    private fun closeCaller(): String =
        Thread.currentThread().stackTrace
            .drop(2)
            .take(8)
            .joinToString(" <- ") { frame ->
                "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
            }

    private fun takePendingLocked(maxBytes: Int): ByteArray? {
        val chunk = pending.pollFirst() ?: return null
        pendingBytes -= chunk.size
        if (chunk.size <= maxBytes) return chunk

        val head = chunk.copyOf(maxBytes)
        val tail = chunk.copyOfRange(maxBytes, chunk.size)
        pending.addFirst(tail)
        pendingBytes += tail.size
        return head
    }

    private companion object {
        const val MAX_PENDING_BYTES = 1_048_576
        const val PEER_CONNECT_TIMEOUT_MILLIS = 15_000L
        const val EVENT_READY_TIMEOUT_MILLIS = 10_000L
        const val NANOS_PER_MILLISECOND = 1_000_000L
        val EMPTY = ByteArray(0)
    }
}
