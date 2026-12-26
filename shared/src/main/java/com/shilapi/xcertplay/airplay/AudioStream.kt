package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class AudioCodecKind { AAC_LC, OPUS, LPCM }

data class AudioFormat(
    val codec: AudioCodecKind,
    val sampleRate: Int,
    val channels: Int,
    val payloadType: Int,
    val audioType: String = "media",
    /**
     * The rate of the stream's RTP timestamps. Opus is always decoded at 48 kHz, but audioFormat
     * 0x10000000 and 0x20000000 count at 16 and 24 kHz (see [MicrophoneConfig.opusClockRate]).
     */
    val rtpClockRate: Int = sampleRate,
)

/**
 * Binds the RTP data and RTCP control UDP ports for one CarPlay audio stream.
 *
 * Wire layout follows LIVI `livi_audio_stream`: one RTP packet per datagram, a 12-byte header,
 * ciphertext, a 16-byte tag, then an 8-byte little-endian nonce. The header's last eight bytes
 * (timestamp + SSRC) are the AEAD associated data.
 */
class AudioStream internal constructor(
    private val key: ByteArray,
    private val streamType: Int = -1,
    private val bufferPool: BoundedByteArrayPool,
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {
    constructor(
        key: ByteArray,
        streamType: Int = -1,
        onDiagnostic: (String) -> Unit = {},
    ) : this(key, streamType, BoundedByteArrayPool.forAudio(), onDiagnostic)
    interface Listener {
        val wantsPacketCapture: Boolean get() = true
        fun onStarted(firstSample: Int) {}
        fun onRtp(rtp: ByteArray, sample: Int) {}
        /**
         * Pooled zero-copy RTP delivery. Listeners retaining the packet past this callback must call
         * [PooledByteBuffer.retain] before returning and [PooledByteBuffer.release] once finished.
         */
        fun onRtp(rtp: PooledByteBuffer, sample: Int) = onRtp(rtp.copyBytes(), sample)
        fun onPacket(
            wire: ByteArray,
            rtp: ByteArray?,
            sample: Int?,
            error: Throwable?,
        ) {}
    }

    private val closed = AtomicBoolean(false)
    private val stateLock = Any()
    private val receivedPackets = AtomicInteger()
    private val decryptedPackets = AtomicInteger()
    private val authenticationFailures = AtomicInteger()
    @Volatile private var dataSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var dataThread: Thread? = null
    @Volatile private var controlThread: Thread? = null
    private var started = false

    fun listen(listener: Listener): Pair<Int, Int> {
        if (closed.get()) throw IOException("AudioStream closed")
        val data = bindAnyPort()
        val control = try {
            // Keep short Wi-Fi bursts in the kernel while decrypting or scheduling pauses
            // the receive thread. The platform may cap this request; log the actual size.
            val originalBufferBytes = runCatching { data.receiveBufferSize }.getOrDefault(0)
            if (originalBufferBytes < AUDIO_RECEIVE_BUFFER_BYTES) {
                runCatching { data.receiveBufferSize = AUDIO_RECEIVE_BUFFER_BYTES }
            }
            onDiagnostic("Audio UDP receive buffer type=$streamType original=$originalBufferBytes requested=$AUDIO_RECEIVE_BUFFER_BYTES actual=${runCatching { data.receiveBufferSize }.getOrDefault(0)}")
            bindAnyPort()
        } catch (error: Throwable) {
            // Setup failed before ownership transferred to the stream: release its bound data socket.
            runCatching { data.close() }
            throw error
        }
        com.shilapi.xcertplay.network.SocketQos.configure(data, com.shilapi.xcertplay.network.SocketQos.TrafficClass.AUDIO_VOICE, onDiagnostic)
        com.shilapi.xcertplay.network.SocketQos.configure(control, com.shilapi.xcertplay.network.SocketQos.TrafficClass.AUDIO_VOICE, onDiagnostic)
        val dThread = Thread({ runData(data, listener) }, "airplay-audio-rx").apply { isDaemon = true }
        val cThread = Thread({ runControl(control) }, "airplay-rtcp-rx").apply { isDaemon = true }
        synchronized(stateLock) {
            if (closed.get()) {
                runCatching { data.close() }
                runCatching { control.close() }
                throw IOException("AudioStream closed")
            }
            dataSocket = data
            controlSocket = control
            dataThread = dThread
            controlThread = cThread
        }
        dThread.start()
        cThread.start()
        return data.localPort to control.localPort
    }

    override fun close() {
        val dSocket: DatagramSocket?
        val cSocket: DatagramSocket?
        val dThread: Thread?
        val cThread: Thread?
        synchronized(stateLock) {
            if (!closed.compareAndSet(false, true)) return
            dSocket = dataSocket
            dataSocket = null
            cSocket = controlSocket
            controlSocket = null
            dThread = dataThread
            dataThread = null
            cThread = controlThread
            controlThread = null
        }
        dSocket?.close()
        cSocket?.close()
        dThread?.interrupt()
        cThread?.interrupt()
        if (dThread != null && dThread !== Thread.currentThread()) {
            try {
                dThread.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runData(socket: DatagramSocket, listener: Listener) {
        // When the head unit opens its 360° camera, default-priority audio threads wait behind it (#737).
        com.shilapi.xcertplay.compat.ThreadPriorityPolicy.apply(
            com.shilapi.xcertplay.compat.ThreadPriorityPolicy.ThreadRole.AUDIO_REALTIME,
        )
        val stats = StreamReceiveStats("audio type=$streamType", onDiagnostic)
        val buffer = ByteArray(DATAGRAM_BYTES)
        val packet = DatagramPacket(buffer, buffer.size)
        val nonce = ByteArray(12)
        val captureWire = listener.wantsPacketCapture
        try {
            while (!closed.get()) {
                packet.setData(buffer, 0, buffer.size)
                try {
                    stats.reading()
                    socket.receive(packet)
                } catch (_: Exception) {
                    if (closed.get()) return else continue
                }
                val length = packet.length
                stats.received(
                    size = length,
                    sequence = if (length >= RTP_HEADER_LEN) {
                        ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
                    } else null,
                    timestamp = if (length >= RTP_HEADER_LEN) readU32Be(buffer, 4) else null,
                )
                val packetNumber = receivedPackets.incrementAndGet()
                if (length < RTP_HEADER_LEN + TAIL_LEN) {
                    if (packetNumber == 1) {
                        android.util.Log.w(
                            TAG,
                            "audio stream type=$streamType short packet bytes=$length",
                        )
                    }
                    if (captureWire) {
                        listener.onPacket(
                            buffer.copyOf(length),
                            null,
                            null,
                            IOException("audio packet shorter than RTP header plus tail"),
                        )
                    }
                    stats.processed()
                    continue
                }

                val sealedEnd = length - NONCE_LEN
                val sealedLen = sealedEnd - RTP_HEADER_LEN
                val plainLen = sealedLen - TAG_LEN
                System.arraycopy(buffer, sealedEnd, nonce, 4, NONCE_LEN)
                val sample = readU32Be(buffer, 4)
                val wire = if (captureWire) buffer.copyOf(length) else null
                val rtpLength = RTP_HEADER_LEN + plainLen
                val rtpBuffer = bufferPool.acquire(rtpLength)
                try {
                    val rtp = rtpBuffer.bytes
                    System.arraycopy(buffer, 0, rtp, 0, RTP_HEADER_LEN)

                    try {
                        val written = AirPlayCrypto.chachaOpenInto(
                            key,
                            nonce,
                            buffer,
                            RTP_HEADER_LEN,
                            sealedLen,
                            buffer,
                            4,
                            8,
                            rtp,
                            RTP_HEADER_LEN,
                        )
                        check(written == plainLen) {
                            "unexpected decrypted audio bytes=$written expected=$plainLen"
                        }
                    } catch (error: Exception) {
                        val failureNumber = authenticationFailures.incrementAndGet()
                        if (failureNumber == 1) {
                            val failedWire = wire ?: buffer.copyOf(length)
                            android.util.Log.w(
                                TAG,
                                "audio stream type=$streamType first decrypt failure " +
                                    "wire=${failedWire.toHexString()}",
                                error,
                            )
                        }
                        if (wire != null) listener.onPacket(wire, null, sample, error)
                        stats.processed()
                        continue
                    }
                    val decryptedNumber = decryptedPackets.incrementAndGet()
                    if (decryptedNumber <= FIRST_PACKET_LOG_COUNT) {
                        val headEnd = minOf(rtpLength, RTP_HEADER_LEN + 16)
                        android.util.Log.i(
                            TAG,
                            "audio stream type=$streamType packet=$decryptedNumber sample=$sample " +
                                "wireBytes=$length payloadBytes=$plainLen " +
                                "payloadHead=${rtp.copyOfRange(RTP_HEADER_LEN, headEnd).toHexString()}",
                        )
                    } else if (decryptedNumber % PACKET_LOG_INTERVAL == 0) {
                        android.util.Log.i(
                            TAG,
                            "audio stream type=$streamType decrypted=$decryptedNumber " +
                                "authFailures=${authenticationFailures.get()}",
                        )
                    }
                    if (wire != null) listener.onPacket(wire, rtpBuffer.copyBytes(), sample, null)
                    if (closed.get()) return
                    if (!started) {
                        started = true
                        listener.onStarted(sample)
                    }
                    if (closed.get()) return
                    listener.onRtp(rtpBuffer, sample)
                    stats.processed()
                } finally {
                    rtpBuffer.release()
                }
            }
        } finally { stats.flush(ended = true) }
    }

    private fun runControl(socket: DatagramSocket) {
        val buffer = ByteArray(DATAGRAM_BYTES)
        val packet = DatagramPacket(buffer, buffer.size)
        while (!closed.get()) {
            packet.setData(buffer, 0, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: Exception) {
                if (closed.get()) return
            }
        }
    }

    private fun bindAnyPort(): DatagramSocket = BindCompat.datagramAnyPort()

    private fun readU32Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 24) or
            ((source[offset + 1].toInt() and 0xff) shl 16) or
            ((source[offset + 2].toInt() and 0xff) shl 8) or
            (source[offset + 3].toInt() and 0xff)

    private companion object {
        const val TAG = "xcertplay-usb"
        const val DATAGRAM_BYTES = 4_096
        const val AUDIO_RECEIVE_BUFFER_BYTES = 512 * 1024
        const val RTP_HEADER_LEN = 12
        const val TAG_LEN = 16
        const val NONCE_LEN = 8
        const val TAIL_LEN = TAG_LEN + NONCE_LEN
        const val FIRST_PACKET_LOG_COUNT = 3
        const val PACKET_LOG_INTERVAL = 100
    }
}

/** Maps the phone's negotiated audioFormat bits to a decode/render format. */
object AudioStreamCodec {
    fun fromFormatBits(bits: Long, payloadType: Int, audioType: String = "media"): AudioFormat {
        val isAacLc = (bits and (AAC_LC_44K_STEREO or AAC_LC_48K_STEREO)) != 0L
        val isOpus = (bits and OPUS_MONO) != 0L
        val pcm = PCM_FORMAT[bits]
        return when {
            isOpus -> AudioFormat(
                AudioCodecKind.OPUS, 48_000, 1, payloadType, audioType,
                rtpClockRate = MicrophoneConfig.opusClockRate(bits),
            )
            isAacLc -> AudioFormat(
                AudioCodecKind.AAC_LC,
                if ((bits and AAC_LC_48K_STEREO) != 0L) 48_000 else 44_100,
                2,
                payloadType,
                audioType,
            )
            pcm != null -> AudioFormat(AudioCodecKind.LPCM, pcm.first, pcm.second, payloadType, audioType)
            else -> throw IllegalArgumentException(
                "Unsupported CarPlay audioFormat 0x${java.lang.Long.toHexString(bits)}",
            )
        }
    }

    private const val AAC_LC_44K_STEREO = 0x400000L
    private const val AAC_LC_48K_STEREO = 0x800000L
    private const val OPUS_MONO = 0x10000000L or 0x20000000L or 0x40000000L

    private val PCM_FORMAT = mapOf(
        0x4L to (8_000 to 1),
        0x8L to (8_000 to 2),
        0x10L to (16_000 to 1),
        0x20L to (16_000 to 2),
        0x40L to (24_000 to 1),
        0x80L to (24_000 to 2),
        0x100L to (32_000 to 1),
        0x200L to (32_000 to 2),
        0x400L to (44_100 to 1),
        0x800L to (44_100 to 2),
        0x4000L to (48_000 to 1),
        0x8000L to (48_000 to 2),
    )
}
