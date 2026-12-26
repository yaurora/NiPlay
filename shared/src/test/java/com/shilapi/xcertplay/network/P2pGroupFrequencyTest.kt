package com.shilapi.xcertplay.network

import android.net.wifi.p2p.WifiP2pGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class P2pGroupFrequencyTest {
    @Test
    fun groupFrequencyIsAnActualObservation() {
        val group = mock(WifiP2pGroup::class.java)
        `when`(group.frequency).thenReturn(5745)

        val actual = P2pBandVerification.fromGroup(group)

        assertEquals(WifiP2pBand.FIVE_GHZ, actual.band)
        assertEquals(149, actual.channel)
    }

    @Test
    fun missingFrequencyGetterStaysUnknown() {
        val group = mock(WifiP2pGroup::class.java)
        `when`(group.frequency).thenThrow(NoSuchMethodError())

        val actual = P2pBandVerification.fromGroup(group)

        assertNull(actual.band)
        assertNull(actual.channel)
        assertEquals("group_frequency_api_unavailable", actual.unknownReason)
    }

    @Test
    fun api19DoesNotCallTheMissingFrequencyGetter() {
        val group = mock(WifiP2pGroup::class.java)

        val actual = P2pBandVerification.fromGroup(group, sdkInt = 19)

        assertNull(actual.band)
        assertNull(actual.channel)
        assertEquals("framework_has_no_frequency_api_on_api19", actual.unknownReason)
        org.mockito.Mockito.verifyNoInteractions(group)
    }
}
