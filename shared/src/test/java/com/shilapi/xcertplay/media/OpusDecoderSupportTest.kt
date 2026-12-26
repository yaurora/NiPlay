package com.shilapi.xcertplay.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusDecoderSupportTest {
    @Test
    fun platformCapabilityDoesNotInitializeTheSoftwareProbe() {
        assertTrue(
            OpusDecoderSupport.isAvailable(
                platformAvailable = { true },
                software = { error("Software probe must not run") },
            ),
        )
    }

    @Test
    fun missingPlatformDecoderUsesBundledSoftwareDecoderAndClosesProbe() {
        val software = SoftwareOpusDecoder(sampleRate = 48_000, channels = 1)
        assertTrue(
            OpusDecoderSupport.isAvailable(
                platformAvailable = { false },
                software = { software },
            ),
        )
        assertFalse("the probe releases its decoder", software.available)
    }

    @Test
    fun unreadablePlatformCodecListFallsBackToBundledDecoder() {
        assertTrue(
            OpusDecoderSupport.isAvailable(
                platformAvailable = { throw IllegalStateException("codec list unavailable") },
                software = { SoftwareOpusDecoder(sampleRate = 48_000, channels = 1) },
            ),
        )
    }

    @Test
    fun unavailableSoftwareDecoderDoesNotClaimSupport() {
        val software = SoftwareOpusDecoder(
            sampleRate = 48_000,
            channels = 1,
            create = { throw IllegalStateException("init failed") },
        )
        assertFalse(software.available)
        assertFalse(
            OpusDecoderSupport.isAvailable(
                platformAvailable = { false },
                software = { software },
            ),
        )
    }
}
