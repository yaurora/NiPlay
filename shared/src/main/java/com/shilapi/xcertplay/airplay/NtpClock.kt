package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CarPlay timing-port clock sync.
 *
 * The accessory drives a two-way RTCP-style exchange with the phone: PT_REQUEST (210) carries our
 * transmit timestamp and PT_RESPONSE (211) echoes it while adding the phone's receive and
 * transmit stamps. The resulting offset and round-trip time steer a local monotonic clock onto
 * the phone's media-clock domain, which /feedback reports.
 */
class NtpClock : Closeable {
    private val running = AtomicBoolean(false)
    private val socketLock = Any()
    private val clockLock = Any()

    private var socket: DatagramSocket? = null
    private var receiver: Thread? = null
    private var sender: Thread? = null
    // Written by the session thread, read by the receive thread.
    @Volatile private var peer: InetSocketAddress? = null

    private var clockOffsetNs = wallClockNtpOffsetNs(System.nanoTime())
    private val delays = DoubleArray(DELAY_WINDOW) { Double.POSITIVE_INFINITY }
    private var delayIndex = 0
    private var pickCount = PICK_COUNT
    private var pickRtt = Double.POSITIVE_INFINITY
    private var pickOffset = 0.0
    private var hasPendingT1 = false
    private var pendingT1 = 0L
    private var synced = false

    fun listen(): Int {
        check(!running.getAndSet(true)) { "NtpClock is already running" }
        val bound = DatagramSocket(null)
        bound.reuseAddress = true
        // API 19's libcore refuses to bind the IPv6 wildcard literal ("Can't bind to a link-local
        // address without a scope id: /::" — seen on the unit), and CarPlay here runs on IPv4, so
        // bind the IPv4 wildcard explicitly instead of asking for a family-agnostic socket.
        bound.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
        com.shilapi.xcertplay.network.SocketQos.configure(
            bound,
            com.shilapi.xcertplay.network.SocketQos.TrafficClass.AUDIO_VOICE,
        )
        synchronized(socketLock) { socket = bound }
        receiver = Thread(::runReceiver, "airplay-ntp-rx").apply { isDaemon = true; start() }
        return bound.localPort
    }

    fun start(peerAddress: InetAddress, port: Int) {
        require(port > 0) { "timing port must be positive" }
        peer = InetSocketAddress(peerAddress, port)
        sender = Thread(::runSender, "airplay-ntp-tx").apply { isDaemon = true; start() }
    }

    /** Now in the phone's synchronized clock domain, as raw unsigned 64-bit NTP 32.32 bits. */
    fun syncedNtp64(): Long = synchronized(clockLock) {
        ntp64FromNanos(System.nanoTime() + clockOffsetNs)
    }

    /** Now in the phone's synchronized clock domain, as an unsigned NTP64 [BigInteger]. */
    fun syncedNtp(): BigInteger = ntp64ToBigInteger(syncedNtp64())

    override fun close() {
        running.set(false)
        synchronized(socketLock) {
            socket?.close()
            socket = null
        }
        sender?.interrupt()
        receiver?.interrupt()
    }

    private fun runSender() {
        val requestBytes = ByteArray(NTP_PACKET_BYTES).apply {
            this[0] = 0x80.toByte()
            this[1] = PT_REQUEST.toByte()
            writeU16Be(this, 2, 7)
        }
        while (running.get()) {
            try {
                sendRequest(requestBytes)
                Thread.sleep(REQUEST_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            } catch (_: Exception) {
                try {
                    Thread.sleep(REQUEST_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun sendRequest(requestBytes: ByteArray) {
        val destination = peer ?: return
        val t1 = syncedNtp64()
        synchronized(clockLock) {
            pendingT1 = t1
            hasPendingT1 = true
        }
        writeU64Be(requestBytes, NTP_TRANSMIT_OFFSET, t1)
        currentSocket()?.send(DatagramPacket(requestBytes, requestBytes.size, destination))
    }

    private fun runReceiver() {
        val buffer = ByteArray(RECEIVE_BUFFER_BYTES)
        val packet = DatagramPacket(buffer, buffer.size)
        val responseBytes = ByteArray(NTP_PACKET_BYTES).apply {
            this[0] = 0x80.toByte()
            this[1] = PT_RESPONSE.toByte()
            writeU16Be(this, 2, 7)
        }
        while (running.get()) {
            val sock = currentSocket() ?: return
            packet.setData(buffer, 0, buffer.size)
            try {
                sock.receive(packet)
            } catch (_: Exception) {
                if (running.get()) continue else return
            }
            val length = packet.length
            val address = packet.address
            if (length >= NTP_PACKET_BYTES && address != null) {
                handleMessage(buffer, responseBytes, InetSocketAddress(address, packet.port))
            }
        }
    }

    private fun handleMessage(message: ByteArray, responseBytes: ByteArray, source: InetSocketAddress) {
        when (message[1].toInt() and 0xff) {
            PT_REQUEST -> respondToRequest(message, responseBytes, source)
            PT_RESPONSE -> if (source.address == peer?.address) handleResponse(message)
        }
    }

    private fun respondToRequest(request: ByteArray, responseBytes: ByteArray, source: InetSocketAddress) {
        System.arraycopy(request, NTP_TRANSMIT_OFFSET, responseBytes, NTP_ORIGINATE_OFFSET, 8)
        writeU64Be(responseBytes, NTP_RECEIVE_OFFSET, syncedNtp64())
        writeU64Be(responseBytes, NTP_TRANSMIT_OFFSET, syncedNtp64())
        currentSocket()?.send(DatagramPacket(responseBytes, responseBytes.size, source))
    }

    private fun handleResponse(response: ByteArray) {
        val t4 = syncedNtp64()
        val t1 = readU64Be(response, NTP_ORIGINATE_OFFSET)
        val t2 = readU64Be(response, NTP_RECEIVE_OFFSET)
        val t3 = readU64Be(response, NTP_TRANSMIT_OFFSET)

        synchronized(clockLock) {
            if (!hasPendingT1 || pendingT1 != t1) return
            hasPendingT1 = false
        }

        val offset = ntpOffsetSeconds(t1, t2, t3, t4)
        val rtt = ntpRttSeconds(t1, t2, t3, t4)
        if (rtt < 0.0) return

        if (rtt < pickRtt) {
            pickRtt = rtt
            pickOffset = offset
        }
        if (--pickCount > 0) return

        val selectedRtt = pickRtt
        val selectedOffset = pickOffset
        pickCount = PICK_COUNT
        pickRtt = Double.POSITIVE_INFINITY

        synchronized(clockLock) {
            val useSample = delays.all { selectedRtt <= it }
            delays[delayIndex] = selectedRtt
            delayIndex = (delayIndex + 1) % DELAY_WINDOW
            if (useSample) applyOffset(selectedOffset)
        }
    }

    private fun applyOffset(offsetSec: Double) {
        val stepping = !synced || Math.abs(offsetSec) > STEP_THRESHOLD_SEC
        val applied = if (stepping) offsetSec else offsetSec * SLEW_GAIN
        clockOffsetNs += Math.round(applied * 1e9)
        if (stepping) {
            delays.fill(Double.POSITIVE_INFINITY)
            delayIndex = 0
            hasPendingT1 = false
            synced = true
        }
    }

    private fun currentSocket(): DatagramSocket? = synchronized(socketLock) { socket }

    private companion object {
        const val PT_REQUEST = 210
        const val PT_RESPONSE = 211
        const val NTP_PACKET_BYTES = 32
        const val NTP_ORIGINATE_OFFSET = 8
        const val NTP_RECEIVE_OFFSET = 16
        const val NTP_TRANSMIT_OFFSET = 24
        const val REQUEST_INTERVAL_MS = 1_000L
        const val RECEIVE_BUFFER_BYTES = 2_048
        const val STEP_THRESHOLD_SEC = 0.128
        const val SLEW_GAIN = 1.0 / 8.0
        const val DELAY_WINDOW = 8
        const val PICK_COUNT = 2
    }
}

private const val NTP_EPOCH_OFFSET = 2_208_988_800L
private const val NANOS_PER_SECOND_LONG = 1_000_000_000L
private const val MILLIS_PER_SECOND_LONG = 1_000L
private const val TWO32_DOUBLE = 0x1_0000_0000L.toDouble()

private fun wallClockNtpOffsetNs(monoNs: Long): Long =
    ntp64ToNanos(ntp64FromEpochMillis(System.currentTimeMillis())) - monoNs

/** Converts Unix epoch milliseconds to an unsigned 64-bit NTP 32.32 timestamp packed in a [Long]. */
internal fun ntp64FromEpochMillis(epochMillis: Long): Long {
    val unixSeconds = floorDivLong(epochMillis, MILLIS_PER_SECOND_LONG)
    val millis = floorModLong(epochMillis, MILLIS_PER_SECOND_LONG)
    val ntpSeconds = unixSeconds + NTP_EPOCH_OFFSET
    // millis in [0, 999] -> (millis << 32) <= 4.29e12 << Long.MAX_VALUE (zero overflow).
    val fraction = (millis shl 32) / MILLIS_PER_SECOND_LONG
    return (ntpSeconds shl 32) or (fraction and 0xffff_ffffL)
}

/**
 * Converts an unsigned 64-bit NTP 32.32 timestamp to nanoseconds, matching
 * `BigInteger(unsigned ntp64).multiply(1_000_000_000).shiftRight(32).toLong()`.
 */
internal fun ntp64ToNanos(ntp64: Long): Long {
    val seconds = ntp64 ushr 32
    val fraction = ntp64 and 0xffff_ffffL
    // Max seconds * 1e9 = 4.294967295e18 < Long.MAX_VALUE; max fraction * 1e9 = 4.294967295e18 < Long.MAX_VALUE.
    return seconds * NANOS_PER_SECOND_LONG + ((fraction * NANOS_PER_SECOND_LONG) ushr 32)
}

/**
 * Converts a signed nanosecond clock value to an unsigned 64-bit NTP 32.32 timestamp packed in a [Long],
 * matching `(floorDiv(ns, 1e9) << 32) | ((floorMod(ns, 1e9) << 32) / 1e9)` modulo 2^64.
 */
internal fun ntp64FromNanos(ns: Long): Long {
    val seconds = floorDivLong(ns, NANOS_PER_SECOND_LONG)
    val nanos = floorModLong(ns, NANOS_PER_SECOND_LONG)
    // nanos in [0, 999_999_999] -> (nanos << 32) <= 4_294_967_291_705_032_704 < Long.MAX_VALUE.
    val fraction = (nanos shl 32) / NANOS_PER_SECOND_LONG
    return (seconds shl 32) or (fraction and 0xffff_ffffL)
}

/** Exact NTP clock offset `((t2 - t1) + (t3 - t4)) * 0.5 / 2^32` for unsigned 64-bit timestamps. */
internal fun ntpOffsetSeconds(t1: Long, t2: Long, t3: Long, t4: Long): Double =
    ntpSumDiffToDouble(t2, t3, t1, t4) * 0.5 / TWO32_DOUBLE

/** Exact NTP round-trip delay `((t4 - t1) - (t3 - t2)) / 2^32` for unsigned 64-bit timestamps. */
internal fun ntpRttSeconds(t1: Long, t2: Long, t3: Long, t4: Long): Double =
    ntpSumDiffToDouble(t4, t2, t1, t3) / TWO32_DOUBLE

/**
 * Computes exact `((u64(a) + u64(c)) - (u64(b) + u64(d))).toDouble()` using 65-bit unsigned
 * arithmetic with sticky-bit IEEE 754 round-to-nearest-even, matching [BigInteger] bit-for-bit
 * with zero heap allocations.
 */
private fun ntpSumDiffToDouble(a: Long, c: Long, b: Long, d: Long): Double {
    val lo1 = a + c
    val hi1 = if (unsignedLessThan(lo1, a)) 1L else 0L
    val lo2 = b + d
    val hi2 = if (unsignedLessThan(lo2, b)) 1L else 0L
    return if (hi1 > hi2 || (hi1 == hi2 && unsignedGreaterOrEqual(lo1, lo2))) {
        val magLo = lo1 - lo2
        val magHi = hi1 - hi2 - if (unsignedLessThan(lo1, lo2)) 1L else 0L
        u65ToDouble(magHi, magLo)
    } else {
        val magLo = lo2 - lo1
        val magHi = hi2 - hi1 - if (unsignedLessThan(lo2, lo1)) 1L else 0L
        -u65ToDouble(magHi, magLo)
    }
}

private fun u65ToDouble(hi: Long, lo: Long): Double {
    if (hi == 0L) return unsignedLongToDouble(lo)
    // Value is (1 << 64) | u64(lo): shift right by 2 into a 63-bit positive Long (bit 62 = 1),
    // collapsing bits [1..0] into bit 0 as sticky bit (Double rounds at bit 10 of the 63-bit value).
    val shifted = (1L shl 62) or (lo ushr 2) or (if ((lo and 3L) != 0L) 1L else 0L)
    return shifted.toDouble() * 4.0
}

private fun unsignedLongToDouble(value: Long): Double {
    if (value >= 0L) return value.toDouble()
    // Shift right by 1 into a 63-bit positive Long (bit 62 = 1) with bit 0 sticky for exact rounding.
    return ((value ushr 1) or (value and 1L)).toDouble() * 2.0
}

private fun unsignedLessThan(a: Long, b: Long): Boolean =
    (a xor Long.MIN_VALUE) < (b xor Long.MIN_VALUE)

private fun unsignedGreaterOrEqual(a: Long, b: Long): Boolean =
    (a xor Long.MIN_VALUE) >= (b xor Long.MIN_VALUE)

private fun floorDivLong(dividend: Long, divisor: Long): Long {
    var quotient = dividend / divisor
    if ((dividend xor divisor) < 0L && quotient * divisor != dividend) {
        quotient--
    }
    return quotient
}

private fun floorModLong(dividend: Long, divisor: Long): Long {
    val rem = dividend % divisor
    return if (rem < 0L) rem + divisor else rem
}

internal fun ntp64ToBigInteger(ntp64: Long): BigInteger {
    if (ntp64 >= 0L) return BigInteger.valueOf(ntp64)
    val bytes = ByteArray(8)
    writeU64Be(bytes, 0, ntp64)
    return BigInteger(1, bytes)
}

internal fun writeU64Be(target: ByteArray, offset: Int, value: Long) {
    target[offset] = (value ushr 56).toByte()
    target[offset + 1] = (value ushr 48).toByte()
    target[offset + 2] = (value ushr 40).toByte()
    target[offset + 3] = (value ushr 32).toByte()
    target[offset + 4] = (value ushr 24).toByte()
    target[offset + 5] = (value ushr 16).toByte()
    target[offset + 6] = (value ushr 8).toByte()
    target[offset + 7] = value.toByte()
}

internal fun readU64Be(source: ByteArray, offset: Int): Long =
    ((source[offset].toLong() and 0xffL) shl 56) or
        ((source[offset + 1].toLong() and 0xffL) shl 48) or
        ((source[offset + 2].toLong() and 0xffL) shl 40) or
        ((source[offset + 3].toLong() and 0xffL) shl 32) or
        ((source[offset + 4].toLong() and 0xffL) shl 24) or
        ((source[offset + 5].toLong() and 0xffL) shl 16) or
        ((source[offset + 6].toLong() and 0xffL) shl 8) or
        (source[offset + 7].toLong() and 0xffL)

private fun writeU16Be(target: ByteArray, offset: Int, value: Int) {
    target[offset] = ((value ushr 8) and 0xff).toByte()
    target[offset + 1] = (value and 0xff).toByte()
}
