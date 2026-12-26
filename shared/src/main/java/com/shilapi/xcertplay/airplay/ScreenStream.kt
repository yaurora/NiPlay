package com.shilapi.xcertplay.airplay

import android.util.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class VideoCodec { H264, H265 }

/**
 * Receives one CarPlay screen stream on a TCP data port.
 *
 * Each message is a 128-byte AirPlayScreenHeader followed by a body: a clear VideoConfig
 * (avcC/hvcC) or a ChaCha20-Poly1305 sealed VideoFrame. The key is the DataStream output key
 * and the per-frame nonce is an 8-byte little-endian counter.
 */
class ScreenStream internal constructor(
    private val key: ByteArray,
    private val expectedPeer: InetAddress,
    private val bufferPool: BoundedByteArrayPool,
    private val onDiagnostic: (String) -> Unit = {},
    /** The listener socket this platform builds; tests supply a platform-specific one. */
    private val newServerSocket: () -> ServerSocket = { ServerSocket() },
) : Closeable {
    constructor(
        key: ByteArray,
        expectedPeer: InetAddress,
        onDiagnostic: (String) -> Unit = {},
        newServerSocket: () -> ServerSocket = { ServerSocket() },
    ) : this(key, expectedPeer, BoundedByteArrayPool.forVideo(), onDiagnostic, newServerSocket)
    interface Listener {
        fun onCodec(codec: VideoCodec) {}
        fun onConfig(codecData: ByteArray) {}
        fun onFrame(naluBytes: ByteArray) {}
        /**
         * A frame with the iPhone's frame time ([senderNanos], from the header) and when its body finished
         * arriving ([arrivalNanos], System.nanoTime). Listeners that do not pace frames ignore both.
         */
        fun onFrame(naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) = onFrame(naluBytes)
        /**
         * Pooled zero-copy frame delivery. Listeners retaining the buffer past this callback must call
         * [PooledByteBuffer.retain] before returning and [PooledByteBuffer.release] once finished.
         */
        fun onFrame(frame: PooledByteBuffer, senderNanos: Long, arrivalNanos: Long) =
            onFrame(frame.copyBytes(), senderNanos, arrivalNanos)
        fun onClosed(cause: Throwable?) {}
    }

    private val closed = AtomicBoolean(false)
    private val stateLock = Any()
    private val frameCounter = AtomicLong(0)
    private val firstFrameLogged = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var listener: Listener = object : Listener {}

    fun listen(listener: Listener): Int {
        if (closed.get()) throw java.io.IOException("Screen stream closed")
        // A TCP listener asks BindCompat for a real socket: IPv6 first, IPv4 only when the platform
        // refuses it. The UDP probe answer is not a TCP bind address on API 19.
        // Configure SO_RCVBUF before bind() so Linux scales the TCP receive window during SYN-ACK.
        val bound = BindCompat.serverAnyPort(SCREEN_LISTEN_BACKLOG) {
            newServerSocket().apply {
                runCatching {
                    if (receiveBufferSize < SCREEN_RECEIVE_BUFFER_BYTES) {
                        receiveBufferSize = SCREEN_RECEIVE_BUFFER_BYTES
                    }
                }
            }
        }
        val acceptThread = synchronized(stateLock) {
            if (closed.get()) {
                safeClose(bound)
                throw java.io.IOException("Screen stream closed")
            }
            this.listener = listener
            server = bound
            Thread({ accept(bound) }, "airplay-screen").apply { isDaemon = true }.also { thread = it }
        }
        acceptThread.start()
        return bound.localPort
    }

    override fun close() {
        val socketToClose: Socket?
        val serverToClose: ServerSocket?
        val threadToInterrupt: Thread?
        synchronized(stateLock) {
            if (!closed.compareAndSet(false, true)) return
            socketToClose = socket
            socket = null
            serverToClose = server
            server = null
            threadToInterrupt = thread
            thread = null
        }
        safeClose(socketToClose)
        safeClose(serverToClose)
        threadToInterrupt?.interrupt()
    }

    private fun accept(bound: ServerSocket) {
        com.shilapi.xcertplay.compat.ThreadPriorityPolicy.apply(
            com.shilapi.xcertplay.compat.ThreadPriorityPolicy.ThreadRole.VIDEO_PIPELINE,
        )
        try {
            val accepted = bound.acceptFrom(expectedPeer) { onDiagnostic("Video: rejected sender outside the control session") }
            val acceptedStored = synchronized(stateLock) {
                if (closed.get()) false else {
                    socket = accepted
                    true
                }
            }
            if (!acceptedStored) {
                safeClose(accepted)
                return
            }
            run(accepted)
        } catch (error: Exception) {
            if (!closed.get()) listener.onClosed(error)
        } finally {
            close()
        }
    }

    private fun run(sock: Socket) {
        runCatching { sock.tcpNoDelay = true }
        com.shilapi.xcertplay.network.SocketQos.configure(
            sock,
            com.shilapi.xcertplay.network.SocketQos.TrafficClass.VIDEO,
            onDiagnostic,
        )
        runCatching {
            if (sock.receiveBufferSize < SCREEN_RECEIVE_BUFFER_BYTES) {
                sock.receiveBufferSize = SCREEN_RECEIVE_BUFFER_BYTES
            }
        }
        var failure: Throwable? = null
        val stats = StreamReceiveStats("video", onDiagnostic)
        val header = ByteArray(HEADER_LEN)
        val nonce = ByteArray(12)
        var bodyBuffer = ByteArray(INITIAL_BODY_BUFFER_BYTES)
        try {
            val input = BufferedInputStream(sock.getInputStream(), SCREEN_READ_BUFFER_BYTES)
            while (!closed.get()) {
                stats.reading()
                if (!readFullyInto(input, header, HEADER_LEN)) break
                val bodySize = readU32Le(header, 0)
                if (bodySize < 0 || bodySize > MAX_BODY) break
                val body = if (bodySize <= MAX_RETAINED_BODY_BYTES) {
                    if (bodyBuffer.size < bodySize) {
                        bodyBuffer = ByteArray(maxOf(bodySize, bodyBuffer.size * 2).coerceAtMost(MAX_RETAINED_BODY_BYTES))
                    }
                    bodyBuffer
                } else {
                    ByteArray(bodySize)
                }
                if (!readFullyInto(input, body, bodySize)) break
                val arrivalNanos = System.nanoTime()
                stats.received(HEADER_LEN + bodySize)
                onMessage(header, body, bodySize, nonce, stats, arrivalNanos)
                stats.processed()
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            stats.flush(ended = true)
            synchronized(stateLock) {
                if (socket === sock) socket = null
            }
            safeClose(sock)
            if (!closed.get()) listener.onClosed(failure)
        }
    }

    private fun onMessage(
        header: ByteArray,
        body: ByteArray,
        bodySize: Int,
        nonce: ByteArray,
        stats: StreamReceiveStats,
        arrivalNanos: Long,
    ) {
        when (header[OPCODE_OFFSET].toInt() and 0xff) {
            OP_VIDEO_FRAME -> {
                if (bodySize < ScreenCodec.TAG_SIZE) return
                val plainSize = bodySize - ScreenCodec.TAG_SIZE
                val start = System.nanoTime()
                AirPlayCrypto.writeNonce64(frameCounter.get(), nonce)
                val frame = bufferPool.acquire(plainSize)
                try {
                    val written = AirPlayCrypto.chachaOpenInto(
                        key, nonce, body, 0, bodySize, header, 0, HEADER_LEN, frame.bytes, 0,
                    )
                    check(written == plainSize) {
                        "unexpected decrypted video bytes=$written expected=$plainSize"
                    }
                    stats.decrypted(System.nanoTime() - start, bodySize)
                    frameCounter.incrementAndGet()
                    if (firstFrameLogged.compareAndSet(false, true)) {
                        Log.i(
                            TAG,
                            "video first decrypted frame sealed=$bodySize plain=$plainSize " +
                            "head=${frame.bytes.hexPrefix(minOf(16, plainSize))} chacha=${AirPlayCrypto.chachaImplementation}",
                        )
                    }
                    if (closed.get()) return
                    ScreenCodec.lengthPrefixedToAnnexB(frame.bytes, plainSize)
                    listener.onFrame(frame, ScreenCodec.senderNanos(header), arrivalNanos)
                } finally {
                    frame.release()
                }
            }
            OP_VIDEO_CONFIG -> {
                val (codec, codecData) = ScreenCodec.detectConfig(body.copyOf(bodySize))
                Log.i(TAG, "video codec config codec=$codec body=$bodySize data=${codecData.size}")
                if (closed.get()) return
                listener.onCodec(codec)
                if (closed.get()) return
                listener.onConfig(codecData)
            }
        }
    }

    private fun readFullyInto(input: InputStream, target: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val read = input.read(target, offset, length - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val HEADER_LEN = 128
        const val OPCODE_OFFSET = 4
        const val OP_VIDEO_FRAME = 0
        const val OP_VIDEO_CONFIG = 1
        const val MAX_BODY = 8 * 1024 * 1024
        const val INITIAL_BODY_BUFFER_BYTES = 64 * 1024
        const val SCREEN_READ_BUFFER_BYTES = 64 * 1024
        const val MAX_RETAINED_BODY_BYTES = 512 * 1024
        const val SCREEN_RECEIVE_BUFFER_BYTES = 512 * 1024
        const val SCREEN_LISTEN_BACKLOG = 50
    }
}

private fun ByteArray.hexPrefix(length: Int): String =
    copyOf(minOf(length.coerceAtLeast(0), size)).toHexString()

/** Extracts the avcC/hvcC codec-data record from a VideoConfig payload. */
object ScreenCodec {
    /**
     * The frame time in a screen header: bytes 8..15, a little-endian NTP 32.32 value, in nanoseconds.
     * On a Tang with iOS 27 consecutive main-screen frames are exactly 1/60 s apart (1/30 s on the
     * cluster stream), and skipped frames leave whole multiples.
     */
    fun senderNanos(header: ByteArray): Long {
        if (header.size < SENDER_TIME_OFFSET + 8) return 0L
        var raw = 0L
        for (index in 7 downTo 0) raw = (raw shl 8) or (header[SENDER_TIME_OFFSET + index].toLong() and 0xff)
        return (raw ushr 32) * 1_000_000_000L + ((raw and 0xffff_ffffL) * 1_000_000_000L ushr 32)
    }

    private const val SENDER_TIME_OFFSET = 8

    fun decryptFrame(key: ByteArray, counter: Long, header: ByteArray, body: ByteArray): ByteArray =
        AirPlayCrypto.chachaOpen(key, AirPlayCrypto.nonce64(counter), body, header)

    /**
     * Replaces each four-byte NAL length with an Annex B start code in place.
     *
     * The payload is left untouched unless every length-prefixed NAL is valid, so malformed
     * input keeps its original bytes for the normal decoder error path.
     */
    @JvmOverloads
    fun lengthPrefixedToAnnexB(payload: ByteArray, length: Int = payload.size): ByteArray {
        val limit = length.coerceIn(0, payload.size)
        if (limit < 4 || payload.startsWithStartCode(limit)) return payload

        var offset = 0
        while (offset + 4 <= limit) {
            val nalLength = readU32Be(payload, offset)
            offset += 4
            if (nalLength <= 0 || nalLength > limit - offset) return payload
            offset += nalLength
        }
        if (offset != limit) return payload

        offset = 0
        while (offset + 4 <= limit) {
            val nalLength = readU32Be(payload, offset)
            payload[offset] = 0
            payload[offset + 1] = 0
            payload[offset + 2] = 0
            payload[offset + 3] = 1
            offset += 4 + nalLength
        }
        return payload
    }

    fun detectConfig(payload: ByteArray): Pair<VideoCodec, ByteArray> {
        for (index in 4..payload.size - 4) {
            val fourcc = String(payload, index, 4, Charsets.US_ASCII)
            when (fourcc) {
                "hvcC" -> return VideoCodec.H265 to payload.copyOfRange(index + 4, payload.size)
                "avcC" -> return VideoCodec.H264 to payload.copyOfRange(index + 4, payload.size)
            }
        }
        return if (looksLikeAvcC(payload)) VideoCodec.H264 to payload else VideoCodec.H265 to payload
    }

    private fun looksLikeAvcC(payload: ByteArray): Boolean {
        if (payload.size < 9) return false
        if ((payload[5].toInt() and 0x1f) < 1) return false
        val spsLength = readU16Be(payload, 6)
        if (8 + spsLength > payload.size) return false
        return (payload[8].toInt() and 0x1f) == 7
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    const val TAG_SIZE = 16
}

private fun ByteArray.startsWithStartCode(length: Int = size): Boolean =
    length >= 4 &&
        size >= 4 &&
        this[0] == 0.toByte() &&
        this[1] == 0.toByte() &&
        this[2] == 0.toByte() &&
        this[3] == 1.toByte()

private fun readU32Be(source: ByteArray, offset: Int): Int =
    ((source[offset].toInt() and 0xff) shl 24) or
        ((source[offset + 1].toInt() and 0xff) shl 16) or
        ((source[offset + 2].toInt() and 0xff) shl 8) or
        (source[offset + 3].toInt() and 0xff)

private fun readU32Le(source: ByteArray, offset: Int): Int =
    (source[offset].toInt() and 0xff) or
        ((source[offset + 1].toInt() and 0xff) shl 8) or
        ((source[offset + 2].toInt() and 0xff) shl 16) or
        ((source[offset + 3].toInt() and 0xff) shl 24)
