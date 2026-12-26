package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import kotlin.random.Random

class ZeroAllocationHotPathTest {
    private val random = Random(42)

    @Test
    fun chachaSealIntoMatchesChachaSealAcrossSizesAndOffsets() {
        val key = random.nextBytes(32)
        for (size in listOf(0, 1, 63, 320, 1920)) {
            val nonce = AirPlayCrypto.nonce64(size.toLong() + 7)
            val aad = random.nextBytes(8)
            val plain = random.nextBytes(size)
            val expected = AirPlayCrypto.chachaSeal(key, nonce, plain, aad)

            val paddedPlain = ByteArray(5 + size + 3) { 0x55 }
            plain.copyInto(paddedPlain, 5)
            val paddedAad = ByteArray(4 + aad.size + 2) { 0x66 }
            aad.copyInto(paddedAad, 4)
            val out = ByteArray(6 + expected.size + 4) { 0x77 }

            val written = AirPlayCrypto.chachaSealInto(
                key = key,
                nonce = nonce,
                plaintext = paddedPlain,
                plaintextOffset = 5,
                plaintextLength = size,
                aad = paddedAad,
                aadOffset = 4,
                aadLength = aad.size,
                output = out,
                outputOffset = 6,
            )

            assertEquals(expected.size, written)
            assertArrayEquals(expected, out.copyOfRange(6, 6 + written))
        }
    }

    @Test
    fun microphonePacketizerSealPacketIntoMatchesSealPacketWhenReusingDirtyBuffer() {
        val key = random.nextBytes(32)
        val refCounters = MicrophoneCounters(sequence = 65535, timestamp = 1_000, nonce = 9L)
        val intoCounters = MicrophoneCounters(sequence = 65535, timestamp = 1_000, nonce = 9L)
        val body1 = random.nextBytes(640)
        val body2 = random.nextBytes(320)
        val reusableOut = ByteArray(1024) { 0xAA.toByte() }

        val expected1 = MicrophonePacketizer.sealPacket(key, 100, refCounters, body1, 320)
        val written1 = MicrophonePacketizer.sealPacketInto(key, 100, intoCounters, body1, body1.size, 320, reusableOut)
        assertEquals(expected1.size, written1)
        assertArrayEquals(expected1, reusableOut.copyOf(written1))

        reusableOut.fill(0x55.toByte())
        val paddedBody2 = body2 + ByteArray(64) { 0x11 }
        val expected2 = MicrophonePacketizer.sealPacket(key, 100, refCounters, body2, 160)
        val written2 = MicrophonePacketizer.sealPacketInto(key, 100, intoCounters, paddedBody2, body2.size, 160, reusableOut)
        assertEquals(expected2.size, written2)
        assertArrayEquals(expected2, reusableOut.copyOf(written2))
        assertEquals(refCounters.sequence, intoCounters.sequence)
        assertEquals(refCounters.timestamp, intoCounters.timestamp)
        assertEquals(refCounters.nonce, intoCounters.nonce)
    }

    @Test
    fun microphonePacketizerToWirePcmIntoMatchesToWirePcmIncludingInPlaceAndOddLength() {
        val pcm = byteArrayOf(0x34, 0x12, 0x78, 0x56, 0x9a.toByte())
        val expected = MicrophonePacketizer.toWirePcm(pcm)

        val separateOut = ByteArray(8) { 0x7f }
        assertEquals(pcm.size, MicrophonePacketizer.toWirePcmInto(pcm, pcm.size, separateOut))
        assertArrayEquals(expected, separateOut.copyOf(pcm.size))

        val inPlace = pcm.copyOf()
        assertEquals(inPlace.size, MicrophonePacketizer.toWirePcmInto(inPlace, inPlace.size, inPlace))
        assertArrayEquals(expected, inPlace)
    }

    @Test
    fun bufferedAudioStreamOpenReusesDirtyScratchBufferAndMatchesExactBody() {
        val key = random.nextBytes(32)
        val payload = random.nextBytes(256)
        val counters = MicrophoneCounters(sequence = 7, timestamp = 44_100, nonce = 3L)
        val exactBody = MicrophonePacketizer.sealPacket(key, 96, counters, payload, 1024)

        val expected = BufferedAudioStream.open(key, exactBody)
        assertNotNull(expected)

        val dirtyReadBuffer = ByteArray(exactBody.size + 512) { 0xEE.toByte() }
        exactBody.copyInto(dirtyReadBuffer, 0)
        val dirtyNonce = ByteArray(12) { 0xFF.toByte() }
        val opened = BufferedAudioStream.open(key, dirtyReadBuffer, exactBody.size, dirtyNonce)
        assertNotNull(opened)
        assertEquals(expected!!.sequence, opened!!.sequence)
        assertEquals(expected.timestamp, opened.timestamp)
        assertArrayEquals(expected.rtp, opened.rtp)
    }
}
