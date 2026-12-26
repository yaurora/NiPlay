package com.shilapi.xcertplay.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import com.shilapi.xcertplay.airplay.VideoCodec
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

class MediaCodecSupportTest {
    @Test fun truncatedAccessUnitIsRejectedInsteadOfSubmittingItsValidPrefix() {
        assertEquals(0, MediaCodecSupport.toAnnexB(byteArrayOf(0, 0, 0, 2, 0x41, 1, 0, 0, 0, 9, 0x41)).size)
        assertEquals(0, MediaCodecSupport.toAnnexB(byteArrayOf(0, 0, 0, 2, 0x41, 1, 0)).size)
    }

    @Test fun findsRandomAccessAfterParameterSetsButNeverOnInterframes() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 10)
        assertTrue(MediaCodecSupport.isRandomAccess(sps + byteArrayOf(0, 0, 1, 0x65, 20), VideoCodec.H264))
        assertFalse(MediaCodecSupport.isRandomAccess(sps + byteArrayOf(0, 0, 1, 0x41, 20), VideoCodec.H264))
        for (type in 16..21) assertTrue(MediaCodecSupport.isRandomAccess(byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1, 20), VideoCodec.H265))
        assertFalse(MediaCodecSupport.isRandomAccess(byteArrayOf(0, 0, 0, 1, 2, 1, 20), VideoCodec.H265))
    }

    @Test
    fun lengthPrefixedNalUnitsBecomeOneAnnexBBuffer() {
        val first = byteArrayOf(0x40, 0x01)
        val second = byteArrayOf(0x42, 0x01, 0x02)
        val lengthPrefixed =
            byteArrayOf(0, 0, 0, first.size.toByte()) + first +
                byteArrayOf(0, 0, 0, second.size.toByte()) + second

        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1) + first +
                byteArrayOf(0, 0, 0, 1) + second,
            MediaCodecSupport.toAnnexB(lengthPrefixed),
        )
    }

    @Test
    fun hevcCodecSpecificDataBuildsAnnexBParameterSets() {
        val vps = byteArrayOf(0x40, 0x01)
        val sps = byteArrayOf(0x42, 0x01, 0x02)
        val pps = byteArrayOf(0x44, 0x01)
        val record = hevcRecord(
            vps,
            sps,
            pps,
        )

        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1) + vps +
                byteArrayOf(0, 0, 0, 1) + sps +
                byteArrayOf(0, 0, 0, 1) + pps,
            MediaCodecSupport.hevcCodecSpecificData(record),
        )
    }

    @Test
    fun malformedHevcCodecSpecificDataIsRejected() {
        val truncated = hevcRecord(byteArrayOf(0x40, 0x01), byteArrayOf())
            .copyOfRange(0, 25)

        assertEquals(0, MediaCodecSupport.hevcCodecSpecificData(truncated).size)
    }

    @Test fun rfc3640PayloadIsStrippedBeforeWrappingTheAccessUnitInAdts() {
        val accessUnit = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val sizeBits = accessUnit.size * 8
        val payload = byteArrayOf(0, 16, (sizeBits ushr 8).toByte(), sizeBits.toByte()) + accessUnit

        val parsed = MediaCodecSupport.aacPayload(payload)

        assertTrue(parsed is AacPayload.Rfc3640)
        assertArrayEquals(accessUnit, parsed.accessUnit)
        assertArrayEquals(accessUnit,
            MediaCodecSupport.adtsFrame(parsed.accessUnit, 48_000, 2).copyOfRange(7, 7 + accessUnit.size))
    }

    @Test fun rawAacPayloadIsNotUnconditionallyStripped() {
        val accessUnit = byteArrayOf(0x11, 0x22, 0x33, 0x44)

        val parsed = MediaCodecSupport.aacPayload(accessUnit)

        assertTrue(parsed is AacPayload.Raw)
        assertArrayEquals(accessUnit, parsed.accessUnit)
    }

    @Test fun emptyAndTruncatedRfc3640AccessUnitsAreRejected() {
        val truncated = byteArrayOf(0, 16, 0, 32, 0x11, 0x22)
        val empty = byteArrayOf(0, 16, 0, 0)
        for (payload in listOf(truncated, empty, byteArrayOf(0, 16))) {
            assertTrue(MediaCodecSupport.aacPayload(payload) is AacPayload.Invalid)
            assertEquals(0, MediaCodecSupport.aacAccessUnit(payload).size)
        }
    }

    @Test fun aacPayloadRangeAndWriteAdtsHeaderMatchLegacyHelpersAcrossRatesAndChannels() {
        val accessUnit = byteArrayOf(0x21, 0x10, 0x05, 0x60, 0x7f.toByte(), 0x80.toByte())
        val sizeBits = accessUnit.size * 8
        val rfc3640 = byteArrayOf(0, 16, (sizeBits ushr 8).toByte(), sizeBits.toByte()) + accessUnit
        val rtpHeader = ByteArray(MediaCodecSupport.RTP_HEADER_BYTES) { it.toByte() }
        val rfc3640Rtp = rtpHeader + rfc3640
        val rawRtp = rtpHeader + accessUnit

        val range = IntArray(2)
        val rates = listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 64_000, 88_200, 96_000)
        for (rtp in listOf(rfc3640Rtp, rawRtp)) {
            val legacy = MediaCodecSupport.aacPayload(rtp.copyOfRange(12, rtp.size))
            assertTrue(MediaCodecSupport.aacPayloadRange(rtp, range))
            assertArrayEquals(legacy.accessUnit, rtp.copyOfRange(range[0], range[0] + range[1]))

            for (rate in rates) {
                for (channels in 1..6) {
                    val expected = MediaCodecSupport.adtsFrame(legacy.accessUnit, rate, channels)
                    val actual = ByteArray(MediaCodecSupport.ADTS_HEADER_BYTES + range[1])
                    MediaCodecSupport.writeAdtsHeader(actual, 0, range[1], rate, channels)
                    rtp.copyInto(actual, MediaCodecSupport.ADTS_HEADER_BYTES, range[0], range[0] + range[1])
                    assertArrayEquals("rate=$rate channels=$channels", expected, actual)
                }
            }
        }
    }

    @Test fun aacPayloadRangeRejectsShortEmptyTruncatedAndTrailingPayloads() {
        val range = IntArray(2)
        val rtpHeader = ByteArray(MediaCodecSupport.RTP_HEADER_BYTES)
        val trailing = byteArrayOf(0, 16, 0, 16, 0x11, 0x22, 0x33)
        val invalidPayloads = listOf(
            ByteArray(0),
            ByteArray(8),
            rtpHeader,
            rtpHeader + byteArrayOf(0, 16),
            rtpHeader + byteArrayOf(0, 16, 0, 0),
            rtpHeader + byteArrayOf(0, 16, 0, 32, 0x11, 0x22),
            rtpHeader + trailing,
        )
        for (rtp in invalidPayloads) {
            assertFalse(MediaCodecSupport.aacPayloadRange(rtp, range))
        }
    }

    private fun hevcRecord(vararg parameterSets: ByteArray): ByteArray {
        var size = 23
        parameterSets.forEach { size += 5 + it.size }
        val record = ByteArray(size)
        record[0] = 1
        record[21] = 3
        record[22] = parameterSets.size.toByte()
        var cursor = 23
        parameterSets.forEachIndexed { index, parameterSet ->
            record[cursor++] = (32 + index).toByte()
            record[cursor++] = 0
            record[cursor++] = 1
            record[cursor++] = (parameterSet.size ushr 8).toByte()
            record[cursor++] = parameterSet.size.toByte()
            parameterSet.copyInto(record, cursor)
            cursor += parameterSet.size
        }
        return record
    }
}
