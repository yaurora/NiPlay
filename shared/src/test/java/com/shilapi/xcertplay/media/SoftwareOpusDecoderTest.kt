package com.shilapi.xcertplay.media

import org.concentus.OpusException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SoftwareOpusDecoderTest {
    @Test
    fun decodesEncodedOpusFramesToPcmBytesAndStopsCleanlyWhenClosed() {
        val encoder = SoftwareOpusEncoder(bitrate = 48_000)
        val decoder = SoftwareOpusDecoder(sampleRate = 48_000, channels = 1)
        assertTrue(decoder.available)

        val pcm = ByteArray(SoftwareOpusEncoder.FRAME_BYTES)
        repeat(10) { index ->
            val packet = encoder.encode(toneFrame(index)).single()
            val decodedBytes = decoder.decode(packet, pcm)
            assertEquals(SoftwareOpusEncoder.FRAME_BYTES, decodedBytes)
        }
        encoder.close()
        decoder.close()
        assertFalse(decoder.available)
        assertEquals(0, decoder.decode(byteArrayOf(0x00, 0x00, 0x00, 0x00), pcm))
    }

    @Test
    fun aFailedDecoderCheckCostsOneFrameAndResetsForTheNext() {
        val encoder = SoftwareOpusEncoder(bitrate = 48_000)
        val packets = List(3) { encoder.encode(toneFrame(it)).single() }
        encoder.close()

        val errors = mutableListOf<Throwable>()
        var resets = 0
        val decoder = SoftwareOpusDecoder(
            sampleRate = 48_000,
            channels = 1,
            onError = { _, error -> errors += error },
            create = {
                object : org.concentus.OpusDecoder(48_000, 1) {
                    var calls = 0
                    override fun decode(
                        inData: ByteArray,
                        inDataOffset: Int,
                        len: Int,
                        outPcm: ShortArray,
                        outPcmOffset: Int,
                        frameSize: Int,
                        decodeFec: Boolean,
                    ): Int {
                        if (calls++ == 1) throw AssertionError()
                        return super.decode(inData, inDataOffset, len, outPcm, outPcmOffset, frameSize, decodeFec)
                    }

                    override fun resetState() {
                        resets++
                        super.resetState()
                    }
                }
            },
        )

        val pcm = ByteArray(SoftwareOpusEncoder.FRAME_BYTES)
        assertEquals(SoftwareOpusEncoder.FRAME_BYTES, decoder.decode(packets[0], pcm))
        val resetsBefore = resets
        assertEquals(0, decoder.decode(packets[1], pcm))
        assertTrue(errors.single() is AssertionError)
        assertEquals(resetsBefore + 1, resets)
        assertEquals(SoftwareOpusEncoder.FRAME_BYTES, decoder.decode(packets[2], pcm))
        decoder.close()
    }

    @Test
    fun initializationFailureMakesDecoderUnavailableWithoutThrowing() {
        val errors = mutableListOf<Throwable>()
        val decoder = SoftwareOpusDecoder(
            sampleRate = 48_000,
            channels = 1,
            onError = { _, error -> errors += error },
            create = { throw OpusException("bad config") },
        )
        assertFalse(decoder.available)
        assertTrue(errors.single() is OpusException)
        assertEquals(0, decoder.decode(byteArrayOf(1, 2, 3, 4), ByteArray(1920)))
    }

    private fun toneFrame(index: Int): ByteArray {
        val pcm = ByteArray(SoftwareOpusEncoder.FRAME_BYTES)
        val step = 2.0 * PI * 440.0 / SoftwareOpusEncoder.SAMPLE_RATE
        for (i in 0 until SoftwareOpusEncoder.FRAME_SAMPLES) {
            val sample = (sin((index * SoftwareOpusEncoder.FRAME_SAMPLES + i) * step) * 8000).toInt()
            pcm[i * 2] = (sample and 0xff).toByte()
            pcm[i * 2 + 1] = ((sample ushr 8) and 0xff).toByte()
        }
        return pcm
    }
}
