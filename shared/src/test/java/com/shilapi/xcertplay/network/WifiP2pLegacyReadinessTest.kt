package com.shilapi.xcertplay.network

import android.net.wifi.p2p.WifiP2pGroup
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.net.InetAddress
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class WifiP2pLegacyReadinessTest {
    @Test
    fun unchangedGroupAndAddressAreReadyWithoutAClient() {
        val group = group()

        assertNull(legacyP2pReadinessFailure(expected(), group, listOf(GO_ADDRESS)))
        verify(group, never()).clientList
    }

    @Test
    fun disappearedGroupFailsBeforePublication() {
        val failure = legacyP2pReadinessFailure(expected(), null, listOf(GO_ADDRESS))

        assertTrue(requireNotNull(failure).contains("disappeared"))
    }

    @Test
    fun losingGroupOwnershipFailsBeforePublication() {
        val group = group()
        `when`(group.isGroupOwner).thenReturn(false)

        val failure = legacyP2pReadinessFailure(expected(), group, listOf(GO_ADDRESS))

        assertTrue(requireNotNull(failure).contains("owner"))
    }

    @Test
    fun replacedGroupFailsBeforePublication() {
        val failure = legacyP2pReadinessFailure(
            expected(), group(ssid = "DIRECT-other"), listOf(GO_ADDRESS),
        )

        assertTrue(requireNotNull(failure).contains("replaced"))
    }

    @Test
    fun changedCredentialsFailBeforePublication() {
        val failure = legacyP2pReadinessFailure(
            expected(), group(passphrase = "changed-test-value"), listOf(GO_ADDRESS),
        )

        assertTrue(requireNotNull(failure).contains("credentials"))
    }

    @Test
    fun changedInterfaceFailsBeforePublication() {
        val failure = legacyP2pReadinessFailure(
            expected(), group(interfaceName = "p2p1"), listOf(GO_ADDRESS),
        )

        assertTrue(requireNotNull(failure).contains("interface"))
    }

    @Test
    fun lossOfTheSelectedAddressFailsBeforePublication() {
        val failure = legacyP2pReadinessFailure(expected(), group(), emptyList())

        assertTrue(requireNotNull(failure).contains("192.168.49.1"))
    }

    private fun expected() = WirelessHotspotInfo(
        ssid = SSID,
        passphrase = PASSPHRASE,
        security = Iap2WirelessSecurity.WPA_WPA2,
        channel = 0,
        frequencyMHz = null,
        bssid = null,
        interfaceName = INTERFACE,
        hostAddress = GO_ADDRESS,
        bandLabel = "Unknown",
        backend = WirelessHotspotBackend.WIFI_P2P,
    )

    private fun group(
        ssid: String = SSID,
        passphrase: String = PASSPHRASE,
        interfaceName: String = INTERFACE,
    ): WifiP2pGroup = mock(WifiP2pGroup::class.java).also {
        `when`(it.isGroupOwner).thenReturn(true)
        `when`(it.networkName).thenReturn(ssid)
        `when`(it.passphrase).thenReturn(passphrase)
        `when`(it.getInterface()).thenReturn(interfaceName)
    }

    private companion object {
        const val SSID = "DIRECT-test"
        const val PASSPHRASE = "synthetic-test-pass"
        const val INTERFACE = "p2p0"
        val GO_ADDRESS: InetAddress = InetAddress.getByName("192.168.49.1")
    }
}
