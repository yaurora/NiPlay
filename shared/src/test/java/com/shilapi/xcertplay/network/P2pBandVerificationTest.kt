package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pBandVerificationTest {
    @Test fun fiveGhzFrequencyProducesActualBandAndChannel() {
        val actual = P2pBandVerification.fromFrequency(5180)
        val request = P2pCreationRequest(P2pCreationMode.FIXED_5_GHZ, 5180)

        assertEquals(WifiP2pBand.FIVE_GHZ, actual.band)
        assertEquals(36, actual.channel)
        assertTrue(P2pBandVerification.diagnostic(request, actual).startsWith(
            "Wi-Fi P2P actual band=5GHz channel=36 ",
        ))
    }

    @Test fun requestedFiveGhzButActualTwoGhzWarnsOnTheComparisonLine() {
        val actual = P2pBandVerification.fromFrequency(2412)
        val request = P2pCreationRequest(P2pCreationMode.FIXED_5_GHZ, 5180)

        val line = P2pBandVerification.diagnostic(request, actual)

        assertTrue(line.startsWith("Wi-Fi P2P actual band=2.4GHz channel=1 "))
        assertTrue(line.contains("requestedBand=5GHz requestedChannel=36"))
        assertTrue(line.contains("requestedMHz=5180 actualMHz=2412 matched=false"))
        assertTrue(line.contains("warning=requested_5GHz_actual_2.4GHz"))
    }

    @Test fun unknownIsNotReportedAsTwoGhzAndKeepsItsReason() {
        val actual = P2pBandVerification.fromFrequency(null, "group_frequency_api_unavailable")
        val request = P2pCreationRequest(P2pCreationMode.SYSTEM_DEFAULT)

        val line = P2pBandVerification.diagnostic(request, actual)

        assertNull(actual.band)
        assertNull(actual.channel)
        assertTrue(line.contains("actual band=unknown (group_frequency_api_unavailable) channel=unknown"))
        assertTrue(line.contains("actualMHz=unavailable matched=unverified"))
        assertFalse(line.contains("actual band=2.4GHz"))
    }

    @Test fun api19UnknownBandKeepsRequestAndSupplicantAcceptanceVisible() {
        val actual = P2pBandVerification.fromFrequency(null, "framework_has_no_frequency_api_on_api19")
        val request = P2pCreationRequest(P2pCreationMode.FIXED_5_GHZ, 5180)

        val line = P2pBandVerification.diagnostic(request, actual, acceptedBySupplicant = true)

        assertTrue(line.contains("actual band=unknown (framework_has_no_frequency_api_on_api19)"))
        assertTrue(line.contains("requestedBand=5GHz requestedChannel=36 requestedMHz=5180"))
        assertTrue(line.contains("acceptedBySupplicant=true"))
        assertFalse(line.contains("actual band=2.4GHz"))
    }

    @Test fun bandOnlyRequestMatchesAnyChannelInsideTheRequestedBand() {
        val request = P2pCreationRequest(P2pCreationMode.BAND_5_GHZ)
        val actual = P2pBandVerification.fromFrequency(5745)

        val line = P2pBandVerification.diagnostic(request, actual)

        assertTrue(line.contains("requestedBand=5GHz requestedChannel=auto requestedMHz=auto"))
        assertTrue(line.contains("actualMHz=5745 matched=true"))
    }

    @Test fun requiredFiveGhzRejectsTwoGhzAndUnknownButNotFiveGhz() {
        assertNull(P2pBandVerification.require5GHzFailure(P2pBandVerification.fromFrequency(5180)))

        val twoGhz = P2pBandVerification.require5GHzFailure(P2pBandVerification.fromFrequency(2437))!!
        assertTrue(twoGhz.contains("required"))
        assertTrue(twoGhz.contains("2.4 GHz channel 6 (2437 MHz)"))

        val unknown = P2pBandVerification.require5GHzFailure(
            P2pBandVerification.fromFrequency(null, "group_frequency_not_reported"),
        )!!
        assertTrue(unknown.contains("actual band is unknown (group_frequency_not_reported)"))
        assertTrue(unknown.contains("unverified"))
    }

    @Test fun unsupportedFrequencyRemainsUnknownWithEvidence() {
        val actual = P2pBandVerification.fromFrequency(6001)

        assertNull(actual.band)
        assertNull(actual.channel)
        assertEquals(6001, actual.frequencyMHz)
        assertEquals("unsupported_group_frequency_6001MHz", actual.unknownReason)
    }
}
