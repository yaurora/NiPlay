package com.shilapi.xcertplay.airplay

import java.math.BigInteger
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class NtpClockPureLongTest {

    private companion object {
        const val NTP_EPOCH_OFFSET = 2_208_988_800L
        val MASK_64: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
        val NANOS_PER_SECOND_BI: BigInteger = BigInteger.valueOf(1_000_000_000L)
        const val TWO32_DOUBLE = 0x1_0000_0000L.toDouble()
    }

    private fun refFloorDiv(dividend: Long, divisor: Long): Long {
        var q = dividend / divisor
        if ((dividend xor divisor) < 0L && q * divisor != dividend) q--
        return q
    }

    private fun refFloorMod(dividend: Long, divisor: Long): Long =
        dividend - refFloorDiv(dividend, divisor) * divisor

    private fun refNtpFromNanos(ns: Long): Long {
        val seconds = BigInteger.valueOf(refFloorDiv(ns, 1_000_000_000L))
        val nanos = BigInteger.valueOf(refFloorMod(ns, 1_000_000_000L))
        return seconds.shiftLeft(32).or(nanos.shiftLeft(32).divide(NANOS_PER_SECOND_BI))
            .and(MASK_64)
            .toLong()
    }

    private fun refUnsignedBigInt(bits: Long): BigInteger {
        val bytes = ByteArray(8)
        for (i in 0 until 8) {
            bytes[i] = (bits ushr (56 - i * 8)).toByte()
        }
        return BigInteger(1, bytes)
    }

    private fun refNtpToNanos(ntp64: Long): Long =
        refUnsignedBigInt(ntp64).multiply(NANOS_PER_SECOND_BI).shiftRight(32).toLong()

    private fun refOffsetSeconds(t1: Long, t2: Long, t3: Long, t4: Long): Double {
        val b1 = refUnsignedBigInt(t1)
        val b2 = refUnsignedBigInt(t2)
        val b3 = refUnsignedBigInt(t3)
        val b4 = refUnsignedBigInt(t4)
        return b2.subtract(b1).add(b3.subtract(b4)).toDouble() * 0.5 / TWO32_DOUBLE
    }

    private fun refRttSeconds(t1: Long, t2: Long, t3: Long, t4: Long): Double {
        val b1 = refUnsignedBigInt(t1)
        val b2 = refUnsignedBigInt(t2)
        val b3 = refUnsignedBigInt(t3)
        val b4 = refUnsignedBigInt(t4)
        return b4.subtract(b1).subtract(b3.subtract(b2)).toDouble() / TWO32_DOUBLE
    }

    @Test
    fun ntp64FromNanosMatchesBigIntegerAcrossEdgesNegativeAndRollover() {
        val cases = mutableListOf(
            0L,
            1L,
            -1L,
            999_999_999L,
            1_000_000_000L,
            -999_999_999L,
            -1_000_000_000L,
            -1_000_000_001L,
            // 1970 epoch (high bit 31 set in NTP seconds)
            NTP_EPOCH_OFFSET * 1_000_000_000L,
            // 2026 timestamp (high bit 63 set in NTP64)
            (NTP_EPOCH_OFFSET + 1_798_000_000L) * 1_000_000_000L + 123_456_789L,
            // Just before and after 2036 32-bit unsigned rollover (2^32 seconds)
            0xffff_ffffL * 1_000_000_000L + 999_999_999L,
            0x1_0000_0000L * 1_000_000_000L,
            0x1_0000_0001L * 1_000_000_000L + 500_000_000L,
            Long.MAX_VALUE,
            Long.MIN_VALUE,
            Long.MIN_VALUE + 1L,
        )
        val rng = Random(202609)
        repeat(1_000) { cases += rng.nextLong() }

        for (ns in cases) {
            assertEquals("mismatch at ns=$ns", refNtpFromNanos(ns), ntp64FromNanos(ns))
        }
    }

    @Test
    fun ntp64ToNanosMatchesBigIntegerAcrossFullUnsigned64BitSpace() {
        val cases = mutableListOf(
            0L,
            1L,
            0x0000_0000_ffff_ffffL,
            0x0000_0001_0000_0000L,
            0x7fff_ffff_ffff_ffffL,
            Long.MIN_VALUE, // 0x8000_0000_0000_0000
            (NTP_EPOCH_OFFSET shl 32) or 0x8000_0000L,
            ((NTP_EPOCH_OFFSET + 1_798_000_000L) shl 32) or 0x1234_5678L,
            -1L, // 0xffff_ffff_ffff_ffff
            -2L,
        )
        val rng = Random(202610)
        repeat(1_000) { cases += rng.nextLong() }

        for (ntp64 in cases) {
            assertEquals("mismatch at ntp64=0x${java.lang.Long.toHexString(ntp64)}", refNtpToNanos(ntp64), ntp64ToNanos(ntp64))
        }
    }

    @Test
    fun ntp64FromEpochMillisHandlesEpoch2026And2036Rollover() {
        // Unix epoch 0 -> NTP seconds == 2_208_988_800, frac == 0
        val epoch0 = ntp64FromEpochMillis(0L)
        assertEquals(NTP_EPOCH_OFFSET, epoch0 ushr 32)
        assertEquals(0L, epoch0 and 0xffff_ffffL)

        // Half second -> exact 0x8000_0000 fraction
        val halfSec = ntp64FromEpochMillis(500L)
        assertEquals(NTP_EPOCH_OFFSET, halfSec ushr 32)
        assertEquals(0x8000_0000L, halfSec and 0xffff_ffffL)

        // 2036-02-07T06:28:16Z rollover (2^32 - NTP_EPOCH_OFFSET seconds since 1970) wraps seconds to 0
        val rolloverUnixSec = (1L shl 32) - NTP_EPOCH_OFFSET
        val atRollover = ntp64FromEpochMillis(rolloverUnixSec * 1_000L + 250L)
        assertEquals(0L, atRollover ushr 32)
        assertEquals(0x4000_0000L, atRollover and 0xffff_ffffL)

        // Pre-1970 negative millis floors correctly
        val preEpoch = ntp64FromEpochMillis(-250L)
        assertEquals(NTP_EPOCH_OFFSET - 1L, preEpoch ushr 32)
        assertEquals(0xc000_0000L, preEpoch and 0xffff_ffffL)
    }

    @Test
    fun offsetAndRttAreBitForBitIdenticalToBigIntegerAcrossEdgesAndRandomTuples() {
        val sec2026 = (NTP_EPOCH_OFFSET + 1_798_000_000L) shl 32
        val sec1970 = NTP_EPOCH_OFFSET shl 32
        val edgeTuples = listOf(
            // Identical timestamps
            longArrayOf(sec2026, sec2026, sec2026, sec2026),
            // Typical 2026 CarPlay exchange (+5 ms offset, 2 ms RTT, bit 63 set on all 4)
            longArrayOf(
                sec2026,
                sec2026 + 0x0147_ae14L,
                sec2026 + 0x0189_374bL,
                sec2026 + 0x0083_126eL,
            ),
            // Negative offset in 2026 (-3600 s)
            longArrayOf(
                sec2026 + (3600L shl 32),
                sec2026,
                sec2026 + 0x0010_0000L,
                sec2026 + (3600L shl 32) + 0x0040_0000L,
            ),
            // 1970 uninitialized head unit syncing to 2026 iPhone (+56 years -> naive (t2-t1)+(t3-t4) overflows signed Long!)
            longArrayOf(sec1970, sec2026, sec2026 + 0x0020_0000L, sec1970 + 0x0050_0000L),
            // Reverse: 2026 head unit syncing to 1970 peer (-56 years)
            longArrayOf(sec2026, sec1970, sec1970 + 0x0020_0000L, sec2026 + 0x0050_0000L),
            // Extreme 1900 vs 2036 span (max 64-bit unsigned)
            longArrayOf(0L, -1L, -1L, 0L),
            longArrayOf(-1L, 0L, 0L, -1L),
            // Catastrophic cancellation (huge opposite-sign diffs canceling to +1 and -1)
            longArrayOf(0L, -1L, 0L, -2L),
            longArrayOf(0L, -2L, 0L, -1L),
            // Across bit 63 boundary (0x7fff... to 0x8000...)
            longArrayOf(0x7fff_ffff_ffff_fff0L, Long.MIN_VALUE + 16L, Long.MIN_VALUE + 32L, 0x7fff_ffff_ffff_ffffL),
            // Rounding tie boundaries (bit 10 guard + sticky bit cases for 64-bit & 65-bit sums)
            longArrayOf(0L, Long.MIN_VALUE + 0x400L, 0L, 0L),
            longArrayOf(0L, Long.MIN_VALUE + 0x401L, 0L, 0L),
            longArrayOf(0L, Long.MIN_VALUE + 0xc00L, 0L, 0L),
            longArrayOf(0L, Long.MIN_VALUE + 0xc01L, 0L, 0L),
            longArrayOf(0L, -1L, -1L, 0x800L),
            longArrayOf(0L, -1L, -1L, 0x801L),
        )

        for (tuple in edgeTuples) {
            val (t1, t2, t3, t4) = tuple
            assertEquals(
                "offset bits mismatch for edge tuple",
                java.lang.Double.doubleToRawLongBits(refOffsetSeconds(t1, t2, t3, t4)),
                java.lang.Double.doubleToRawLongBits(ntpOffsetSeconds(t1, t2, t3, t4)),
            )
            assertEquals(
                "rtt bits mismatch for edge tuple",
                java.lang.Double.doubleToRawLongBits(refRttSeconds(t1, t2, t3, t4)),
                java.lang.Double.doubleToRawLongBits(ntpRttSeconds(t1, t2, t3, t4)),
            )
        }

        val rng = Random(202611)
        repeat(2_000) {
            val t1 = rng.nextLong()
            val t2 = rng.nextLong()
            val t3 = rng.nextLong()
            val t4 = rng.nextLong()
            assertEquals(
                java.lang.Double.doubleToRawLongBits(refOffsetSeconds(t1, t2, t3, t4)),
                java.lang.Double.doubleToRawLongBits(ntpOffsetSeconds(t1, t2, t3, t4)),
            )
            assertEquals(
                java.lang.Double.doubleToRawLongBits(refRttSeconds(t1, t2, t3, t4)),
                java.lang.Double.doubleToRawLongBits(ntpRttSeconds(t1, t2, t3, t4)),
            )
        }
    }

    @Test
    fun wireSerializationAndBplistEncodingMatchBigIntegerBitForBit() {
        val values = listOf(
            0L,
            1L,
            0xffL,
            0x100L,
            0xffffL,
            0x1_0000L,
            0xffff_ffffL,
            0x1_0000_0000L,
            0x7fff_ffff_ffff_ffffL,
            Long.MIN_VALUE,
            ((NTP_EPOCH_OFFSET + 1_798_000_000L) shl 32) or 0xdead_beefL,
            -1L,
        )
        val buf = ByteArray(16)
        for (value in values) {
            writeU64Be(buf, 4, value)
            assertEquals(value, readU64Be(buf, 4))
            val big = ntp64ToBigInteger(value)
            assertEquals(refUnsignedBigInt(value), big)

            // Bplist encoding for /feedback timestamp MUST be byte-for-byte identical to BigInteger!
            val encodedLong = BplistCodec.encode(mapOf("timestamp" to value))
            val encodedBig = BplistCodec.encode(mapOf("timestamp" to big))
            assertArrayEquals(
                "bplist encoding mismatch for 0x${java.lang.Long.toHexString(value)}",
                encodedBig,
                encodedLong,
            )
        }
    }
}
