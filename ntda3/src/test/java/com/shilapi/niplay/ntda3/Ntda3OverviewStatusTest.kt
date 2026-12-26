package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS")
class Ntda3OverviewStatusTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun idleStateSaysNoSessionStarted() {
        val overview = Ntda3OverviewStatus.idle(context)

        assertEquals(OverviewPhase.IDLE, overview.phase)
        assertEquals(context.getString(R.string.niplay_status_not_connected), overview.title)
        assertEquals(context.getString(R.string.niplay_engine_not_initialized), overview.detail)
    }

    @Test
    fun aFailureCarriesTheActionableGuidanceWithoutTechnicalNoise() {
        val overview = Ntda3OverviewStatus.from(context,
            CarPlayStatus.Failed("hotspot off", knownCause = ConnectionFailureCause.CAR_HOTSPOT_OFF),
            sessionActive = false, transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.MANUAL)

        assertEquals(OverviewPhase.FAILURE, overview.phase)
        assertEquals(context.getString(R.string.niplay_status_failed), overview.title)
        assertEquals(context.getString(R.string.niplay_guidance_car_hotspot_off), overview.detail)
    }

    @Test
    fun aFailureOutranksALiveSession() {
        val overview = Ntda3OverviewStatus.from(context,
            CarPlayStatus.Failed("airplay handshake failed"),
            sessionActive = true, transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.MANUAL)

        assertEquals(OverviewPhase.FAILURE, overview.phase)
        assertEquals(context.getString(R.string.niplay_status_failed), overview.title)
    }

    @Test
    fun aLiveSessionIsActiveOnBothTransports() {
        // Wired: the engine never reports WirelessActive, so a live session alone must be enough.
        val wired = Ntda3OverviewStatus.from(context, CarPlayStatus.RunningControl,
            sessionActive = true, transport = CarPlayTransport.WIRED,
            wirelessMode = WirelessHotspotMode.WIFI_P2P)
        assertEquals(OverviewPhase.ACTIVE, wired.phase)
        assertEquals(context.getString(R.string.niplay_carplay_session_active), wired.title)

        val wireless = Ntda3OverviewStatus.from(context, CarPlayStatus.WirelessActive,
            sessionActive = true, transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.MANUAL)
        assertEquals(OverviewPhase.ACTIVE, wireless.phase)
        assertEquals(context.getString(R.string.niplay_carplay_session_active), wireless.title)
    }

    @Test
    fun onlyALiveSessionThatHasNotEndedIsActive() {
        val deadSession = Ntda3OverviewStatus.from(context, CarPlayStatus.WirelessActive,
            sessionActive = false, transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.MANUAL)
        assertEquals(OverviewPhase.CONNECTING, deadSession.phase)

        // A teardown must never leave the green card behind, even if the session flag lags.
        val ended = Ntda3OverviewStatus.from(context, CarPlayStatus.ControlEnded,
            sessionActive = true, transport = CarPlayTransport.WIRED,
            wirelessMode = WirelessHotspotMode.WIFI_P2P)
        assertEquals(OverviewPhase.IDLE, ended.phase)
        assertEquals(context.getString(R.string.niplay_status_not_connected), ended.title)
        assertEquals(context.getString(R.string.niplay_status_control_ended), ended.detail)
    }

    @Test
    fun aBootstrapMilestoneIsConnectingNotConnected() {
        val overview = Ntda3OverviewStatus.from(context, CarPlayStatus.RunningControl,
            sessionActive = false, transport = CarPlayTransport.WIRED,
            wirelessMode = WirelessHotspotMode.WIFI_P2P)

        assertEquals(OverviewPhase.CONNECTING, overview.phase)
        assertEquals(context.getString(R.string.niplay_status_connecting), overview.title)
        assertEquals(context.getString(R.string.niplay_status_running_control), overview.detail)
    }

    @Test
    fun anAnwRemoteDeviceFailureMapsToBluetoothGuidanceInsteadOfGeneralFailure() {
        val legacy = Ntda3OverviewStatus.from(
            context,
            CarPlayStatus.Failed("ANW remote device is unavailable"),
            sessionActive = false,
            transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.WIFI_P2P,
        )
        assertEquals(context.getString(R.string.niplay_guidance_bluetooth), legacy.detail)

        val enriched = Ntda3OverviewStatus.from(
            context,
            CarPlayStatus.Failed("ANW Bluetooth remote device is unavailable (paired=0, tried=0, last=no_candidates)"),
            sessionActive = false,
            transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.WIFI_P2P,
        )
        assertEquals(context.getString(R.string.niplay_guidance_bluetooth), enriched.detail)
    }

    @Test
    fun anEndedSessionReturnsToIdleAndKeepsItsDetail() {
        val overview = Ntda3OverviewStatus.from(context, CarPlayStatus.ControlEnded,
            sessionActive = false, transport = CarPlayTransport.WIRED,
            wirelessMode = WirelessHotspotMode.WIFI_P2P)

        assertEquals(OverviewPhase.IDLE, overview.phase)
        assertEquals(context.getString(R.string.niplay_status_not_connected), overview.title)
        assertEquals(context.getString(R.string.niplay_status_control_ended), overview.detail)
    }

    @Test
    fun waitingForBluetoothUsesCalmConnectingPhaseWithTargetDetail() {
        val named = Ntda3OverviewStatus.waitingForBluetooth(context, "iPhone16")
        assertEquals(OverviewPhase.CONNECTING, named.phase)
        assertEquals(context.getString(R.string.niplay_status_connecting), named.title)
        assertEquals(context.getString(R.string.niplay_bt_auto_connecting_format, "iPhone16"), named.detail)

        val unknown = Ntda3OverviewStatus.waitingForBluetooth(context, null)
        assertEquals(OverviewPhase.CONNECTING, unknown.phase)
        assertEquals(context.getString(R.string.niplay_bt_auto_connecting_known), unknown.detail)

        val noPaired = Ntda3OverviewStatus.waitingForBluetooth(context, null, noKnownDevices = true)
        assertEquals(OverviewPhase.CONNECTING, noPaired.phase)
        assertEquals(context.getString(R.string.niplay_status_waiting_paired_iphone), noPaired.detail)
    }
}
