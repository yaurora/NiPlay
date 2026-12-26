package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HsaWifiBackendTest {
    @After
    fun resetFactorySdk() {
        com.hsae.autosdk.settings.wifi.HaseWifiManager.instance.apply {
            state = 13
            wifiState = 1
            openCount = 0
            openWifiCount = 0
            closeWifiCount = 0
            closeCount = 0
            wifiCtrlEnabled = true
            onStatePoll = null
            ssid = "CarAP"
            password = "password"
        }
    }

    @Test
    fun factorySdkReadsCredentialsAndStartsTheAp() {
        val backend = HsaWifiBackend.create()
        com.hsae.autosdk.settings.wifi.HaseWifiManager.instance.openCount = 0
        // Start from disabled: a running AP must not be re-opened.
        com.hsae.autosdk.settings.wifi.HaseWifiManager.instance.state = 11

        assertTrue(backend.start())
        val credentials = backend.readCredentials()

        assertEquals("CarAP", credentials?.ssid)
        assertEquals("password", credentials?.passphrase)
        assertEquals(ManualHotspotSecurity.WPA2, credentials?.security)
        assertEquals(1, com.hsae.autosdk.settings.wifi.HaseWifiManager.instance.openCount)

    }

    @Test
    fun anAlreadyEnabledApIsNotReopened() {
        val backend = HsaWifiBackend.create()
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.openCount = 0
        sdk.state = 13

        assertTrue(backend.start())
        assertEquals(0, sdk.openCount)
    }

    @Test
    fun wifiDirectUsesTheFactoryOpenWifiTransitionOnce() {
        val backend = HsaWifiBackend.create()
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.state = 13
        sdk.wifiState = 1

        assertTrue(backend.prepareWifiDirect())

        // HaseWifiCtrlManager.openWifi() already closes SoftAP before setWifiEnabled(true).
        assertEquals(1, sdk.openWifiCount)
        assertEquals("do not duplicate the vendor operation with closeWifiAP", 0, sdk.closeCount)
        assertEquals(11, sdk.state)
        assertEquals(3, sdk.wifiState)
    }

    @Test
    fun invalidSavedCredentialsAreRejected() {
        val backend = HsaWifiBackend.create()
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.ssid = " "
        assertNull(backend.readCredentials())

        sdk.ssid = "CarAP"
        sdk.password = "short"
        assertNull(backend.readCredentials())
    }

    @Test
    fun unboundSentinelFourThrowsLoudlyWithoutBlindToggle() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 0L, pollMillis = 1L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.openCount = 0
        sdk.openWifiCount = 0
        sdk.closeCount = 0
        sdk.state = 4
        sdk.wifiState = 4

        try {
            backend.start()
            fail("Expected IllegalStateException on AP unbound sentinel 4")
        } catch (_: IllegalStateException) {
            // Expected loud failure
        }
        try {
            backend.prepareWifiDirect()
            fail("Expected IllegalStateException on Wi-Fi unbound sentinel 4")
        } catch (_: IllegalStateException) {
            // Expected loud failure
        }
        try {
            backend.readCredentials()
            fail("Expected IllegalStateException on readCredentials sentinel 4")
        } catch (_: IllegalStateException) {
            // Expected loud failure
        }

        assertEquals(0, sdk.openCount)
        assertEquals(0, sdk.openWifiCount)
        assertEquals(0, sdk.closeCount)
    }

    @Test
    fun inFlightEnableOrDisabledWifiCtrlDoesNotReIssueVendorToggles() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 10L, pollMillis = 1L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.openCount = 0
        sdk.openWifiCount = 0
        sdk.closeCount = 0
        try {
            var apPolls = 0
            sdk.state = 12 // WIFI_AP_STATE_ENABLING
            sdk.wifiCtrlEnabled = true
            sdk.onStatePoll = {
                apPolls++
                if (apPolls >= 2) sdk.state = 13
            }

            assertTrue(backend.start())
            assertEquals(0, sdk.openCount)

            var directPolls = 0
            sdk.state = 13
            sdk.wifiState = 1
            sdk.wifiCtrlEnabled = false
            sdk.onStatePoll = {
                directPolls++
                if (directPolls >= 2) {
                    sdk.wifiCtrlEnabled = true
                    sdk.wifiState = 3
                    sdk.state = 11
                }
            }

            assertTrue(backend.prepareWifiDirect())
            assertEquals(0, sdk.openWifiCount)
            assertEquals(0, sdk.closeCount)
        } finally {
            sdk.onStatePoll = null
            sdk.wifiCtrlEnabled = true
        }
    }

    @Test
    fun disablingApWaitsForSettledStateBeforeOpeningApAndRespectsCustomTimeout() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 10L, pollMillis = 1L, enabledTimeoutMillis = 500L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.openCount = 0
        sdk.state = 10 // WIFI_AP_STATE_DISABLING
        sdk.wifiCtrlEnabled = false
        try {
            var polls = 0
            sdk.onStatePoll = {
                polls++
                if (polls == 2) {
                    sdk.wifiCtrlEnabled = true
                    sdk.state = 11 // WIFI_AP_STATE_DISABLED -> now safe to openWifiAP
                } else if (polls >= 5) {
                    sdk.state = 13
                }
            }

            assertTrue(backend.start())
            assertEquals(1, sdk.openCount)
        } finally {
            sdk.onStatePoll = null
            sdk.wifiCtrlEnabled = true
        }
    }

    @Test
    fun resetWifiForP2pCyclesCloseThenOpenOnceAfterWifiCtrlReady() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 10L, pollMillis = 1L, resetTimeoutMillis = 500L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.state = 11
        sdk.wifiState = 3 // WIFI_STATE_ENABLED
        sdk.wifiCtrlEnabled = true
        var polls = 0
        sdk.onStatePoll = {
            polls++
            // Simulate HSAE disabling transition + busy operability gate before STA reaches DISABLED.
            if (sdk.closeWifiCount == 1 && sdk.openWifiCount == 0 && polls < 4) {
                sdk.wifiState = 0 // WIFI_STATE_DISABLING
                sdk.wifiCtrlEnabled = false
            } else if (sdk.closeWifiCount == 1 && sdk.openWifiCount == 0) {
                sdk.wifiState = 1 // WIFI_STATE_DISABLED
                sdk.wifiCtrlEnabled = true
            }
        }
        try {
            assertEquals(WifiP2pResetResult.RECOVERED, backend.resetWifiForP2p())
            assertEquals(1, sdk.closeWifiCount)
            assertEquals(1, sdk.openWifiCount)
            assertEquals(3, sdk.wifiState)
            assertEquals(11, sdk.state)
        } finally {
            sdk.onStatePoll = null
            sdk.wifiCtrlEnabled = true
        }
    }

    @Test
    fun resetWifiForP2pThrowsBeforeMutationOnUnboundSentinelFour() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 0L, pollMillis = 1L, resetTimeoutMillis = 50L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.state = 4
        sdk.wifiState = 4

        try {
            backend.resetWifiForP2p()
            fail("Expected IllegalStateException on Wi-Fi unbound sentinel 4")
        } catch (_: IllegalStateException) {
            // Expected loud failure
        }

        assertEquals(0, sdk.closeWifiCount)
        assertEquals(0, sdk.openWifiCount)
    }

    @Test
    fun resetWifiForP2pReturnsFailedWithoutLoopingOnTimeout() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 10L, pollMillis = 1L, resetTimeoutMillis = 20L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.state = 11
        sdk.wifiState = 3
        sdk.wifiCtrlEnabled = true
        sdk.onStatePoll = {
            if (sdk.closeWifiCount >= 1) {
                sdk.wifiState = 0 // Stuck in WIFI_STATE_DISABLING
            }
        }
        try {
            assertEquals(WifiP2pResetResult.FAILED, backend.resetWifiForP2p())
            assertEquals(1, sdk.closeWifiCount)
            assertEquals(0, sdk.openWifiCount)
        } finally {
            sdk.onStatePoll = null
        }
    }

    @Test
    fun startRespectsInjectedMonotonicClockAndPreservesInterrupt() {
        var clock = 1_000L
        val backend = HsaWifiBackend.create(
            bindWaitMillis = 10L,
            pollMillis = 1L,
            enabledTimeoutMillis = 20L,
            nowMillis = { clock },
        )
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.state = 12
        sdk.wifiCtrlEnabled = true
        var polls = 0
        sdk.onStatePoll = {
            polls++
            if (polls >= 3) clock += 50L
        }
        try {
            assertFalse(backend.start())
        } finally {
            sdk.onStatePoll = null
        }

        // Pre-interrupted thread during sleep preserves interrupt flag and aborts cleanly.
        val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = Thread {
            Thread.currentThread().interrupt()
            val started = backend.start()
            interrupted.set(Thread.interrupted())
            assertFalse(started)
        }
        clock = 1_000L
        sdk.state = 11
        worker.start()
        worker.join(2_000)
        assertTrue(interrupted.get())
    }

    @Test
    fun prepareWifiDirectWaitsWhileWifiStateIsDisablingBeforeCallingOpenWifi() {
        val backend = HsaWifiBackend.create(bindWaitMillis = 10L, pollMillis = 1L, enabledTimeoutMillis = 200L)
        val sdk = com.hsae.autosdk.settings.wifi.HaseWifiManager.instance
        sdk.state = 11 // WIFI_AP_STATE_DISABLED
        sdk.wifiState = 0 // WIFI_STATE_DISABLING
        sdk.wifiCtrlEnabled = true
        var polls = 0
        var openWifiWhileDisabling = false
        sdk.onStatePoll = {
            polls++
            if (polls < 3 && sdk.openWifiCount > 0) {
                openWifiWhileDisabling = true
            }
            if (polls == 3) sdk.wifiState = 1 // WIFI_STATE_DISABLED
            if (sdk.openWifiCount > 0 && polls >= 4) sdk.wifiState = 3 // WIFI_STATE_ENABLED
        }
        try {
            assertTrue(backend.prepareWifiDirect())
            assertFalse(openWifiWhileDisabling)
            assertEquals(1, sdk.openWifiCount)
        } finally {
            sdk.onStatePoll = null
        }
    }
}
