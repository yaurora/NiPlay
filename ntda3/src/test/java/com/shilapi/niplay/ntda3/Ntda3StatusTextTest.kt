package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.network.WirelessStartupFailure
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS")
class Ntda3StatusTextTest {
    @Test
    fun unknownFailureKeepsTechnicalDetailButAddsGuidance() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("USB permission denied"))
        assertTrue(text.contains("Check USB"))
        assertTrue(text.contains("USB permission denied"))
        assertFalse(text.contains("CAR_HOTSPOT_OFF"))
    }

    @Test
    fun knownCauseUsesLocalizedGuidance() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("Car hotspot is off", knownCause = ConnectionFailureCause.CAR_HOTSPOT_OFF))
        assertTrue(text.startsWith("The car hotspot is off."))
        assertFalse(text.contains("[CAR_HOTSPOT_OFF]"))
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun chineseKnownCauseHasChineseGuidance() {
        val context = RuntimeEnvironment.getApplication()
        val text = Ntda3StatusText.forStatus(context,
            CarPlayStatus.Failed("No unambiguous bonded iPhone found", knownCause = ConnectionFailureCause.NO_PAIRED_IPHONE),
            CarPlayTransport.WIRELESS)
        assertTrue(text.contains("蓝牙"))
        assertTrue(text.contains("技术详情"))
    }

    @Test
    fun typedCausesAndResetTakePriorityOverStartupAndRawText() {
        val context = RuntimeEnvironment.getApplication()
        val expected = mapOf(
            ConnectionFailureCause.CHOSEN_IPHONE_NOT_PAIRED to "The selected iPhone is no longer paired.",
            ConnectionFailureCause.NO_PAIRED_IPHONE to "On the iPhone, open Bluetooth settings",
            ConnectionFailureCause.IPHONE_NOT_CHOSEN to "Choose exactly one paired iPhone",
            ConnectionFailureCause.WIFI_DIRECT_CHANNEL_UNAVAILABLE to "Wi-Fi Direct could not find a usable channel.",
            ConnectionFailureCause.CAR_HOTSPOT_OFF to "The car hotspot is off.",
            ConnectionFailureCause.CAR_HOTSPOT_DETAILS_DIFFER to "The car hotspot credentials differ",
            ConnectionFailureCause.HOTSPOT_INTERFACE_NOT_FOUND to "The car hotspot network interface was not found.",
            ConnectionFailureCause.CAR_HOTSPOT_START_TIMED_OUT to "Start the car hotspot",
            ConnectionFailureCause.CAR_HOTSPOT_START_FAILED to "Start the car hotspot",
        )
        assertEquals(ConnectionFailureCause.values().toSet(), expected.keys)
        for ((cause, prefix) in expected) {
            val text = Ntda3ConnectionFailureGuidance.message(context,
                CarPlayStatus.Failed("backend permission denied", startupFailure = WirelessStartupFailure.BLUETOOTH_UNUSABLE,
                    knownCause = cause), true, WirelessHotspotMode.WIFI_P2P)
            assertTrue("$cause: $text", text.startsWith(prefix))
            assertTrue(text.endsWith("Technical detail: backend permission denied"))
        }
        val reset = Ntda3ConnectionFailureGuidance.message(context,
            CarPlayStatus.Failed("backend permission denied", wifiResetRequired = true,
                startupFailure = WirelessStartupFailure.BLUETOOTH_UNUSABLE,
                knownCause = ConnectionFailureCause.CAR_HOTSPOT_OFF), true, WirelessHotspotMode.MANUAL)
        assertTrue(reset.startsWith("Reset Wi-Fi on the head unit"))
    }

    @Test
    fun everyStartupFailureUsesModeSpecificGuidanceBeforeRawDetails() {
        val context = RuntimeEnvironment.getApplication()
        val expected = mapOf(
            WirelessStartupFailure.BLUETOOTH_UNUSABLE to listOf("Bluetooth is not usable by this app.", "Bluetooth is not usable by this app.", "Bluetooth is not usable by this app.", "Bluetooth is not usable by this app."),
            WirelessStartupFailure.WIFI_DIRECT_BESIDE_HOTSPOT to List(4) { "Wi-Fi Direct cannot start while the car hotspot is active." },
            WirelessStartupFailure.HOTSPOT_NOT_READY to listOf("Start the car hotspot", "Check that the iPhone and head unit are on the same external Wi-Fi network.", "Check Wi-Fi Direct", "Check Wi-Fi Direct"),
            WirelessStartupFailure.HOTSPOT_CONFIGURATION to listOf("Start the car hotspot", "Check that the iPhone and head unit are on the same external Wi-Fi network.", "Check Wi-Fi Direct", "Check Wi-Fi Direct"),
            WirelessStartupFailure.FIRST_TCP_TIMEOUT to listOf("On the iPhone, join the car hotspot", "Check that the iPhone and head unit are on the same external Wi-Fi network.", "Check Wi-Fi Direct", "Check Wi-Fi Direct"),
        )
        assertEquals(WirelessStartupFailure.values().toSet(), expected.keys)
        val modes = listOf(WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI,
            WirelessHotspotMode.WIFI_P2P, WirelessHotspotMode.LOCAL_ONLY_HOTSPOT)
        assertEquals(WirelessHotspotMode.values().toSet(), modes.toSet())
        for ((failure, prefixes) in expected) for ((index, mode) in modes.withIndex()) {
            val text = Ntda3ConnectionFailureGuidance.message(context,
                CarPlayStatus.Failed("Could not establish WIFI_P2P hotspot: denied", startupFailure = failure), true, mode)
            assertTrue("$failure $mode: $text", text.startsWith(prefixes[index]))
            assertTrue(text.endsWith("Technical detail: Could not establish WIFI_P2P hotspot: denied"))
        }
    }

    @Test
    fun wiredFailuresDoNotSuggestWirelessRecovery() {
        val context = RuntimeEnvironment.getApplication()
        for (error in listOf("Bluetooth error", "AirPlay TCP timeout", "createGroup failed", "opaque error")) {
            val text = Ntda3StatusText.forStatus(context, CarPlayStatus.Failed(error), CarPlayTransport.WIRED)
            assertTrue("$error: $text", text.startsWith("CarPlay could not start."))
            assertTrue(text.endsWith("Technical detail: $error"))
        }
        val usb = Ntda3StatusText.forStatus(context, CarPlayStatus.Failed("NCM data path failed"),
            CarPlayTransport.WIRED)
        assertTrue(usb.startsWith("Check the iPhone USB cable"))
    }

    @Test
    fun wirelessRfcommFailureUsesBluetoothGuidance() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("RFCOMM socket closed"), CarPlayTransport.WIRELESS)
        assertTrue(text.startsWith("Check Bluetooth"))
    }

    @Test
    fun airPlayTimeoutUsesModeSpecificGuidance() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("AirPlay TCP timeout"), CarPlayTransport.WIRELESS,
            com.shilapi.xcertplay.orchestration.WirelessHotspotMode.MANUAL)
        assertTrue(text.startsWith("On the iPhone, join the car hotspot"))
    }

    @Test
    fun existingWifiFirstTcpTimeoutRequestsSameNetwork() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("TCP timed out", startupFailure =
                com.shilapi.xcertplay.network.WirelessStartupFailure.FIRST_TCP_TIMEOUT),
            CarPlayTransport.WIRELESS,
            com.shilapi.xcertplay.orchestration.WirelessHotspotMode.EXISTING_WIFI)
        assertTrue(text.startsWith("Check that the iPhone and head unit are on the same external Wi-Fi network."))
        assertTrue(text.endsWith("Technical detail: TCP timed out"))
    }

    @Test
    fun rawHotspotFailureFollowsTheSelectedMode() {
        val context = RuntimeEnvironment.getApplication()
        val wifiDirectText = Ntda3StatusText.forStatus(context,
            CarPlayStatus.Failed("createGroup failed"), CarPlayTransport.WIRELESS,
            com.shilapi.xcertplay.orchestration.WirelessHotspotMode.WIFI_P2P)
        assertTrue(wifiDirectText.startsWith("Check Wi-Fi Direct"))

        val defaultText = Ntda3StatusText.forStatus(context,
            CarPlayStatus.Failed("createGroup failed"), CarPlayTransport.WIRELESS)
        assertTrue(defaultText.startsWith("Start the car hotspot in the car settings, then retry."))
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun chineseUnknownFailureKeepsRawTextAfterLocalizedGuidance() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("unrecognized backend failure"))
        assertEquals("CarPlay 无法启动。请检查连接后重试。\n\n技术详情：unrecognized backend failure", text)
    }

    @Test
    fun platformPermissionRefusalUsesGeneralGuidance() {
        val text = Ntda3StatusText.forStatus(RuntimeEnvironment.getApplication(),
            CarPlayStatus.Failed("SecurityException: lacks permission"))
        assertTrue(text.startsWith("CarPlay could not start"))
    }

    @Test
    fun startingHotspotDistinguishesManualHotspotFromExistingWifi() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            "Checking or starting hotspot",
            Ntda3StatusText.forStatus(context, CarPlayStatus.StartingHotspot, CarPlayTransport.WIRELESS,
                WirelessHotspotMode.MANUAL),
        )
        assertEquals(
            "Checking Wi-Fi network",
            Ntda3StatusText.forStatus(context, CarPlayStatus.StartingHotspot, CarPlayTransport.WIRELESS,
                WirelessHotspotMode.EXISTING_WIFI),
        )
    }
}
