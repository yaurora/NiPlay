package com.shilapi.xcertplay.media

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class VoiceFilterTest {
    private val rate = 48_000

    private fun tone(hz: Double, channels: Int, seconds: Double = 0.5): ByteArray {
        val frames = (rate * seconds).toInt()
        return ByteArray(frames * channels * 2).also { out ->
            for (i in 0 until frames) {
                val s = (10_000 * sin(2 * PI * hz * i / rate)).toInt()
                for (c in 0 until channels) {
                    val at = (i * channels + c) * 2
                    out[at] = s.toByte(); out[at + 1] = (s shr 8).toByte()
                }
            }
        }
    }

    // RMS over the second half, after the filter has settled.
    private fun rms(pcm: ByteArray, channels: Int, channel: Int): Double {
        val frames = pcm.size / (2 * channels)
        var sum = 0.0
        for (i in frames / 2 until frames) {
            val at = (i * channels + channel) * 2
            val s = ((pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 0xff)).toDouble()
            sum += s * s
        }
        return sqrt(sum / (frames - frames / 2))
    }

    private fun gain(hz: Double, channels: Int = 1, channel: Int = 0): Double {
        val pcm = tone(hz, channels)
        val before = rms(pcm, channels, channel)
        VoiceFilter(rate, channels).process(pcm, 0, pcm.size)
        return rms(pcm, channels, channel) / before
    }

    @Test fun deepBassIsCut() = assertTrue(gain(60.0) < 0.05)

    @Test fun theCutoffIsAboutThreeDecibelsDown() = assertEquals(0.707, gain(VoiceFilter.DEFAULT_CUTOFF_HZ), 0.05)

    @Test fun speechPassesUnchanged() {
        assertEquals(1.0, gain(1_000.0), 0.02)
        assertEquals(1.0, gain(3_000.0), 0.02)
    }

    @Test fun bothStereoChannelsAreFilteredIndependently() {
        assertTrue(gain(60.0, channels = 2, channel = 1) < 0.05)
        assertEquals(1.0, gain(1_000.0, channels = 2, channel = 1), 0.02)
    }

    @Test fun onlyTheGivenRangeIsChanged() {
        val pcm = tone(60.0, 1)
        val untouched = pcm.copyOfRange(0, 100)
        VoiceFilter(rate, 1).process(pcm, 100, pcm.size - 100)
        assertArrayEquals(untouched, pcm.copyOfRange(0, 100))
    }

    @Test fun arrayBackedStagesMatchReferenceButterworthCascade() {
        val pcm = tone(180.0, channels = 2, seconds = 0.05)
        val actual = pcm.copyOf()
        VoiceFilter(rate, channels = 2).process(actual, 0, actual.size)

        val expected = referenceButterworth(pcm, rate, channels = 2, cutoffHz = VoiceFilter.DEFAULT_CUTOFF_HZ)
        assertArrayEquals(expected, actual)
    }

    private fun referenceButterworth(source: ByteArray, sampleRate: Int, channels: Int, cutoffHz: Double): ByteArray {
        val out = source.copyOf()
        val qs = doubleArrayOf(0.5411961, 1.3065630)
        val state = Array(qs.size * channels) { DoubleArray(4) }
        val frameBytes = 2 * channels
        for (frame in 0 until out.size / frameBytes) {
            for (ch in 0 until channels) {
                val at = frame * frameBytes + ch * 2
                var x = ((out[at + 1].toInt() shl 8) or (out[at].toInt() and 0xff)).toDouble()
                for (stageIdx in qs.indices) {
                    val w = 2 * PI * cutoffHz / sampleRate
                    val alpha = sin(w) / (2 * qs[stageIdx])
                    val cosW = cos(w)
                    val a0 = 1 + alpha
                    val b0 = (1 + cosW) / 2 / a0
                    val b1 = -(1 + cosW) / a0
                    val b2 = (1 + cosW) / 2 / a0
                    val a1 = -2 * cosW / a0
                    val a2 = (1 - alpha) / a0
                    val h = state[stageIdx * channels + ch]
                    val y = b0 * x + b1 * h[0] + b2 * h[1] - a1 * h[2] - a2 * h[3]
                    h[1] = h[0]; h[0] = x
                    h[3] = h[2]; h[2] = y
                    x = y
                }
                val sample = x.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[at] = sample.toByte()
                out[at + 1] = (sample shr 8).toByte()
            }
        }
        return out
    }
}
