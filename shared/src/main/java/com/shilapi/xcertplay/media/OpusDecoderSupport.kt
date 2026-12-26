package com.shilapi.xcertplay.media

import android.media.MediaFormat

/** Whether the app can decode a downlink Opus stream; microphone encoding is a separate capability. */
object OpusDecoderSupport {
    private const val PROBE_SAMPLE_RATE = 48_000
    private const val PROBE_CHANNELS = 1
    private const val PROBE_PCM_BYTES = SoftwareOpusDecoder.MAX_FRAME_SAMPLES * PROBE_CHANNELS * 2
    // RFC 6716 1-frame 20ms SILK DTX / silence packet.
    private val PROBE_OPUS_PACKET = byteArrayOf(0x00, 0x00, 0x00)

    fun hasPlatformDecoder(): Boolean = runCatching {
        MediaCodecCompat.decoderNames(MediaFormat.MIMETYPE_AUDIO_OPUS).isNotEmpty()
    }.getOrDefault(false)

    fun isAvailable(): Boolean = isAvailable(
        platformAvailable = ::hasPlatformDecoder,
        software = { SoftwareOpusDecoder(PROBE_SAMPLE_RATE, PROBE_CHANNELS) },
    )

    internal fun isAvailable(
        platformAvailable: () -> Boolean,
        software: () -> SoftwareOpusDecoder,
    ): Boolean {
        val hasPlatform = runCatching { platformAvailable() }.getOrDefault(false)
        if (hasPlatform) return true
        return runCatching {
            software().use { decoder ->
                decoder.available && decoder.decode(PROBE_OPUS_PACKET, ByteArray(PROBE_PCM_BYTES)) > 0
            }
        }.getOrDefault(false)
    }
}
