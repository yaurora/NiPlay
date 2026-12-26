package com.shilapi.xcertplay.transport

import java.io.Closeable

/**
 * A blocking, ordered, full-duplex byte stream.
 *
 * [recv] returns `null` when its timeout expires or when woken early by [wakeRecv] with no
 * inbound bytes available, and an empty array after the peer has ended its output. Implementations
 * may split or coalesce writes arbitrarily. Calls belong on a worker thread, never Android's main
 * thread.
 */
interface BlockingDuplexByteStream : Closeable {
    fun send(data: ByteArray)

    fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray?

    /**
     * Wakes a blocked [recv] early so callers such as [Iap2LinkChannel] can flush newly queued
     * outbound frames without waiting for [recv]'s timeout.
     *
     * Implementations that support early wakeup retain a wakeup requested just before [recv]
     * enters its wait so wakeups are not lost, and return `null` from [recv] when woken with no
     * inbound bytes ready. Default is a no-op.
     */
    fun wakeRecv() {}

    override fun close()
}
