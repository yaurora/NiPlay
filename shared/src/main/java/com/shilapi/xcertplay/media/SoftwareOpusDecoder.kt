package com.shilapi.xcertplay.media

import java.io.Closeable

/**
 * Pure Java Opus decoder (Concentus) for head units whose Android firmware lacks a platform
 * MediaCodec Opus decoder (pre-API 21). Kept free of Android types so it stays testable on JVM.
 */
internal class SoftwareOpusDecoder(
    private val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    private val channels: Int = DEFAULT_CHANNELS,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    create: () -> org.concentus.OpusDecoder = {
        org.concentus.OpusDecoder(sampleRate, channels)
    },
) : Closeable {
    val implementation: String = "software"

    private var decoder: org.concentus.OpusDecoder? = try {
        create()
    } catch (error: Throwable) {
        onError("software Opus decoder unavailable", error)
        null
    }
    private val shortPcm = ShortArray(MAX_FRAME_SAMPLES * channels.coerceAtLeast(1))
    private var failures = 0

    val available: Boolean get() = decoder != null

    /**
     * Decodes one raw Opus access unit into little-endian 16-bit PCM in [outPcm] and returns
     * the byte count written, or 0 if unavailable or invalid.
     */
    fun decode(packet: ByteArray, outPcm: ByteArray): Int =
        decode(packet, 0, packet.size, outPcm)

    /** Zero-copy slice overload for RTP packets whose Opus payload starts at [offset]. */
    fun decode(packet: ByteArray, offset: Int, length: Int, outPcm: ByteArray): Int {
        val decoder = decoder ?: return 0
        val channelCount = channels.coerceAtLeast(1)
        if (length <= 0 || offset < 0 || offset + length > packet.size || outPcm.size < channelCount * 2) return 0
        val maxSamples = minOf(MAX_FRAME_SAMPLES, outPcm.size / (channelCount * 2))
        if (maxSamples <= 0) return 0
        return try {
            val samplesPerChannel = decoder.decode(packet, offset, length, shortPcm, 0, maxSamples, false)
            if (samplesPerChannel <= 0) return 0
            val totalSamples = samplesPerChannel * channelCount
            var outIndex = 0
            for (i in 0 until totalSamples) {
                val sample = shortPcm[i].toInt()
                outPcm[outIndex++] = (sample and 0xff).toByte()
                outPcm[outIndex++] = ((sample ushr 8) and 0xff).toByte()
            }
            outIndex
        } catch (error: Exception) {
            failed(decoder, error)
        } catch (error: AssertionError) {
            // Concentus checks C-style assertions in every build; contain a bad packet to that frame.
            failed(decoder, error)
        }
    }

    private fun failed(decoder: org.concentus.OpusDecoder, error: Throwable): Int {
        if (failures++ < MAX_REPORTED_FAILURES) onError("software Opus decode failed", error)
        runCatching { decoder.resetState() }
        return 0
    }

    override fun close() {
        decoder = null
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNELS = 1
        const val MAX_FRAME_SAMPLES = 5_760
        private const val MAX_REPORTED_FAILURES = 4
    }
}
