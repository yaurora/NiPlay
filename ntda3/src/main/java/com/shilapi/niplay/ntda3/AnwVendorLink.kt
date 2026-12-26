package com.shilapi.niplay.ntda3

import android.util.Log
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.BluetoothRfcommDuplexStream
import com.shilapi.xcertplay.transport.BluetoothRfcommSocketAccess
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The live-link half of the ANW vendor transport seam (AnwSocketClient owns the other half:
 * segment management and the binder funnel). Inbound frames from the vendor callbacks land in
 * [AnwLinkAccess.writeIncoming]; [anwVendorDuplexStream] wires the queue and the vendor write
 * into the stream connect() returns. Closing that stream closes only the queue — the vendor
 * index stays connected until the backend's close disconnects it through
 * [disconnectAnwIndex], which never calls Denit (process-wide state shared with the stock
 * service's factory clients).
 */

/** One vendor binder call through AnwSocketClient's timed funnel: name, parameterTypes, args. */
internal typealias AnwVendorInvoke = (String, Array<Class<*>>, Array<out Any?>) -> Any?

internal val INT: Class<*> = Int::class.javaPrimitiveType!!
internal val LONG: Class<*> = Long::class.javaPrimitiveType!!
internal val STRING: Class<*> = String::class.java
internal val BYTE_ARRAY: Class<*> = ByteArray::class.java
internal val INT_ARRAY: Class<*> = IntArray::class.java
internal val STRING_ARRAY: Class<*> = Array<String>::class.java

/**
 * Bounded inbound byte queue shared by both callback families. Decouples Binder callback threads
 * from the stream reader so a slow reader cannot stall AnwSdkService or trigger PipedOutputStream
 * "Write end dead" exceptions across threads.
 */
internal class AnwLinkAccess(private val maxBufferedBytes: Int = MAX_BUFFERED_BYTES) {
    private val lock = Object()
    private val chunks = ArrayDeque<ByteArray>()
    private var chunkOffset = 0
    private var bufferedBytes = 0
    @Volatile private var pipesClosed = false

    val input: InputStream = object : InputStream() {
        private val single = ByteArray(1)

        override fun read(): Int {
            val count = read(single, 0, 1)
            return if (count <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) {
                throw IndexOutOfBoundsException("off=$off len=$len size=${b.size}")
            }
            if (len == 0) return 0
            synchronized(lock) {
                while (chunks.isEmpty() && !pipesClosed) {
                    try {
                        lock.wait()
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("ANW inbound read interrupted").apply {
                            initCause(interrupted)
                        }
                    }
                }
                val head = chunks.peekFirst() ?: return -1
                val available = head.size - chunkOffset
                val toCopy = minOf(len, available)
                System.arraycopy(head, chunkOffset, b, off, toCopy)
                chunkOffset += toCopy
                bufferedBytes -= toCopy
                if (chunkOffset >= head.size) {
                    chunks.pollFirst()
                    chunkOffset = 0
                }
                return toCopy
            }
        }

        override fun available(): Int = synchronized(lock) { bufferedBytes }

        override fun close() = closePipes()
    }

    fun writeIncoming(bytes: ByteArray) {
        if (bytes.isEmpty() || pipesClosed) return
        val overflowed = synchronized(lock) {
            if (pipesClosed) return
            if (bytes.size > maxBufferedBytes - bufferedBytes) {
                pipesClosed = true
                chunks.clear()
                chunkOffset = 0
                bufferedBytes = 0
                lock.notifyAll()
                true
            } else {
                chunks.addLast(bytes.copyOf())
                bufferedBytes += bytes.size
                lock.notifyAll()
                false
            }
        }
        if (overflowed) {
            runCatching {
                Log.w(AnwDiagnostics.TAG, "ANW inbound buffer exceeded ${maxBufferedBytes}B; closing link")
            }
        }
    }

    fun closePipes() {
        synchronized(lock) {
            if (pipesClosed) return
            pipesClosed = true
            lock.notifyAll()
        }
    }

    internal companion object {
        const val MAX_BUFFERED_BYTES = 512 * 1024
    }
}

/** The duplex stream connect() returns: reads drain the callback pipe, writes hit the vendor. */
internal fun anwVendorDuplexStream(
    family: AnwTransportFamily,
    index: Int,
    access: AnwLinkAccess,
    isReady: () -> Boolean,
    onStatus: (String) -> Unit,
    vendorInvoke: AnwVendorInvoke,
    isLinkAlive: () -> Boolean = { true },
): BlockingDuplexByteStream = BluetoothRfcommDuplexStream(object : BluetoothRfcommSocketAccess {
    override fun inputStream(): InputStream? = access.input
    override fun outputStream(): OutputStream? =
        AnwVendorOutputStream(family, index, isReady, vendorInvoke, onStatus, isLinkAlive)
    override fun close() = access.closePipes()
})

/** Vendor writes for one live link, bounded by [writeAnwWithRetry]; no unbounded retry exists. */
internal class AnwVendorOutputStream(
    private val family: AnwTransportFamily,
    private val index: Int,
    private val isReady: () -> Boolean,
    private val vendorInvoke: AnwVendorInvoke,
    private val onStatus: (String) -> Unit,
    private val isLinkAlive: () -> Boolean = { true },
) : OutputStream() {
    private val firstWriteLogged = AtomicBoolean(false)

    override fun write(value: Int) = write(byteArrayOf(value.toByte()))

    override fun write(bytes: ByteArray) = write(bytes, 0, bytes.size)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val payload = bytes.copyOfRange(offset, offset + length)
        var retries = 0
        val result = writeAnwWithRetry(
            family,
            payload.size,
            isReady = isReady,
            isLinkAlive = isLinkAlive,
            write = {
                val written = IntArray(1) { 0 }
                val status = if (family == AnwTransportFamily.SOCKET) {
                    vendorInvoke(
                        "ANWBT_SocketWrite",
                        arrayOf(INT, BYTE_ARRAY, INT, INT_ARRAY),
                        arrayOf(index, payload, payload.size, written),
                    ) as Int
                } else {
                    vendorInvoke(
                        "ANWBT_SPPWrite",
                        arrayOf(INT, BYTE_ARRAY, INT, INT_ARRAY),
                        arrayOf(index, payload, payload.size, written),
                    ) as Int
                }
                AnwVendorWriteResult(status, written[0])
            },
            onRetry = { retry, delayMillis, attempt ->
                retries = retry
                onStatus("ANW ${family.label} write retry=$retry delayMs=$delayMillis " +
                    "status=${attempt.status} written=${attempt.written}/${payload.size}")
            },
        )
        if (firstWriteLogged.compareAndSet(false, true)) {
            onStatus("ANW first write family=${family.label} index=$index " +
                "status=${result.status} written=${result.written}/${payload.size} retry=$retries")
        }
    }
}

/** Disconnects exactly one owned vendor index; never Denit, which is process-wide. */
internal fun disconnectAnwIndex(
    family: AnwTransportFamily,
    index: Int,
    onStatus: (String) -> Unit,
    vendorInvoke: AnwVendorInvoke,
    onDiagnostic: (String) -> Unit = {},
    elapsedMillis: () -> Long = { 0L },
) {
    val outcome = runCatching {
        if (family == AnwTransportFamily.SOCKET) {
            vendorInvoke("ANWBT_SocketDisconnect", arrayOf(INT), arrayOf(index))
        } else {
            vendorInvoke("ANWBT_SPPDisconnect", arrayOf(INT), arrayOf(index))
        }
    }
    AnwDiagnostics.report {
        onDiagnostic(AnwDiagnostics.cleanup(family, index, elapsedMillis(), outcome.exceptionOrNull()))
    }
    outcome.onFailure {
        onStatus("ANW ${family.label} disconnect index=$index failed: ${it.message}")
    }
}
