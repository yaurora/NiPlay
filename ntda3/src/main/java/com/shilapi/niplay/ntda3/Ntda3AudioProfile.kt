package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.airplay.AirPlayAudioLatency

/**
 * Audio profile aligned with Nissan/HSAE NTDA3 P350 `audio_policy.conf`,
 * `audio.primary.imx6.so` (`pcm_config_mm_out` = 44100 Hz 192x8, 34.83 ms), and
 * `libCarPlay.so` `AudioSessionCopyLatencies` (`F64`).
 */
internal object Ntda3AudioProfile {
    const val ENTERTAINMENT_SAMPLE_RATE = 44_100
    const val DEFAULT_CALL_AT_CALL_RATE = true

    val AUDIO_LATENCIES: List<AirPlayAudioLatency> = listOf(
        // Stream/audioType defaults used when a phone matches without sample-rate specificity.
        AirPlayAudioLatency(100, outputLatencyMicros = 35_000L),
        AirPlayAudioLatency(100, "default", outputLatencyMicros = 35_000L),
        AirPlayAudioLatency(100, "media", outputLatencyMicros = 35_000L),
        AirPlayAudioLatency(100, "alert", outputLatencyMicros = 19_891L),
        AirPlayAudioLatency(100, "telephony", inputLatencyMicros = 16_200L, outputLatencyMicros = 30_000L),
        AirPlayAudioLatency(100, "speechRecognition", inputLatencyMicros = 16_200L, outputLatencyMicros = 30_000L),
        AirPlayAudioLatency(101, outputLatencyMicros = 19_891L),
        AirPlayAudioLatency(101, "default", outputLatencyMicros = 19_891L),
        AirPlayAudioLatency(102, "default", outputLatencyMicros = 35_000L),
        AirPlayAudioLatency(102, "media", outputLatencyMicros = 35_000L),
        // Sample-rate specific entries matching P350 HAL output period (34.83 ms) and libCarPlay.so.
        AirPlayAudioLatency(100, "media", sampleRate = 44_100, sampleSize = 16, channels = 2, inputLatencyMicros = 0L, outputLatencyMicros = 35_000L),
        AirPlayAudioLatency(102, "media", sampleRate = 44_100, sampleSize = 16, channels = 2, inputLatencyMicros = 0L, outputLatencyMicros = 35_000L),
        AirPlayAudioLatency(101, "default", sampleRate = 44_100, sampleSize = 16, channels = 2, inputLatencyMicros = 0L, outputLatencyMicros = 19_891L),
        AirPlayAudioLatency(100, "telephony", sampleRate = 8_000, sampleSize = 16, channels = 1, inputLatencyMicros = 1_000L, outputLatencyMicros = 1_000L),
        AirPlayAudioLatency(100, "telephony", sampleRate = 16_000, sampleSize = 16, channels = 1, inputLatencyMicros = 1_000L, outputLatencyMicros = 1_000L),
        AirPlayAudioLatency(100, "telephony", sampleRate = 24_000, sampleSize = 16, channels = 1, inputLatencyMicros = 16_200L, outputLatencyMicros = 30_000L),
        AirPlayAudioLatency(100, "speechRecognition", sampleRate = 24_000, sampleSize = 16, channels = 1, inputLatencyMicros = 16_200L, outputLatencyMicros = 30_000L),
    )
}
