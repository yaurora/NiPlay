package com.shilapi.niplay.ntda3

import android.net.wifi.p2p.WifiP2pManager
import com.shilapi.xcertplay.network.CarHotspotSavedCredentials
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotBackendSelectorTest {
    private val credentials = CarHotspotSavedCredentials("CarAP", "password", ManualHotspotSecurity.WPA2)

    @Test
    fun vendorBackendIsPreferred() {
        val vendor = FakeBackend("vendor", credentials, startResult = true)
        val framework = FakeBackend("framework", credentials, startResult = true)

        val result = HotspotBackendSelector.start(listOf(vendor, framework))

        assertEquals(credentials, result.credentials)
        assertEquals(1, vendor.starts)
        assertEquals(0, framework.starts)
    }

    @Test
    fun frameworkIsUsedWhenVendorCannotStart() {
        val vendor = FakeBackend("vendor", credentials, startResult = false)
        val framework = FakeBackend("framework", credentials, startResult = true)

        val result = HotspotBackendSelector.start(listOf(vendor, framework))

        assertEquals(credentials, result.credentials)
        assertEquals(1, framework.starts)
    }

    @Test
    fun bothFailedRequiresManualStart() {
        val error = runCatching {
            HotspotBackendSelector.start(listOf(
                FakeBackend("vendor", credentials, startResult = false),
                FakeBackend("framework", credentials, startResult = false),
            ))
        }.exceptionOrNull()

        assertTrue(error is HotspotStartException)
        assertEquals("Start the car hotspot manually in car settings", error?.message)
    }

    @Test
    fun startupExceptionIsReportedAndFallsBack() {
        val vendor = object : HotspotBackend {
            override fun start(): Boolean = throw IllegalStateException("denied")
            override fun readCredentials(): CarHotspotSavedCredentials = credentials
        }
        val framework = FakeBackend("framework", credentials, startResult = true)
        val diagnostics = mutableListOf<String>()

        val result = HotspotBackendSelector.start(listOf(vendor, framework), diagnostics::add)

        assertEquals(credentials, result.credentials)
        assertTrue(diagnostics.any { it.contains("denied") })
    }

    @Test
    fun credentialReadFailureAlsoFallsBack() {
        val vendor = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): CarHotspotSavedCredentials = throw IllegalStateException("read failed")
        }
        val framework = FakeBackend("framework", credentials, startResult = true)

        val result = HotspotBackendSelector.start(listOf(vendor, framework))

        assertEquals(credentials, result.credentials)
    }

    @Test
    fun vendorAsyncFailureFallsBackToFramework() {
        com.hsae.autosdk.settings.wifi.HaseWifiManager.instance.state = 11
        val vendor = HsaWifiBackend.create()
        val framework = object : HotspotBackend {
            override fun start(): Boolean = true
            override fun readCredentials(): com.shilapi.xcertplay.network.CarHotspotSavedCredentials =
                com.shilapi.xcertplay.network.CarHotspotSavedCredentials("CarAP", "password", com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2)
        }

        val result = HotspotBackendSelector.start(listOf(vendor, framework))

        assertEquals("CarAP", result.credentials.ssid)
        com.hsae.autosdk.settings.wifi.HaseWifiManager.instance.state = 13
    }

    private class FakeBackend(
        private val name: String,
        private val credentials: CarHotspotSavedCredentials,
        private val startResult: Boolean,
        private val resetResult: WifiP2pResetResult = WifiP2pResetResult.UNAVAILABLE,
        private val onReset: () -> Unit = {},
    ) : HotspotBackend {
        var starts = 0
        var resets = 0

        override fun start(): Boolean {
            starts++
            return startResult
        }

        override fun readCredentials(): CarHotspotSavedCredentials = credentials

        override fun resetWifiForP2p(): WifiP2pResetResult {
            resets++
            onReset()
            return resetResult
        }
    }

    @Test
    fun ensureWifiP2pReadyIsNoOpWhenEnabledOrAbsent() {
        val backend = FakeBackend("vendor", credentials, true, WifiP2pResetResult.RECOVERED)

        assertTrue(
            HotspotBackendSelector.ensureWifiP2pReady(
                listOf(backend),
                p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_ENABLED },
            ),
        )
        assertTrue(
            HotspotBackendSelector.ensureWifiP2pReady(
                listOf(backend),
                p2pStateReader = { null },
            ),
        )
        assertEquals(0, backend.resets)
    }

    @Test
    fun ensureWifiP2pReadyWaitsThroughSettleWindowWithoutResetting() {
        val backend = FakeBackend("vendor", credentials, true, WifiP2pResetResult.RECOVERED)
        var reads = 0

        val ready = HotspotBackendSelector.ensureWifiP2pReady(
            listOf(backend),
            p2pStateReader = {
                reads++
                if (reads <= 2) WifiP2pManager.WIFI_P2P_STATE_DISABLED else WifiP2pManager.WIFI_P2P_STATE_ENABLED
            },
            settleTimeoutMillis = 200L,
            recoveryTimeoutMillis = 100L,
            pollMillis = 1L,
        )

        assertTrue(ready)
        assertEquals(0, backend.resets)
    }

    @Test
    fun ensureWifiP2pReadyCyclesOnceAndVerifiesEnabledState() {
        var p2pState = WifiP2pManager.WIFI_P2P_STATE_DISABLED
        val vendor = FakeBackend("vendor", credentials, false, WifiP2pResetResult.UNAVAILABLE)
        val framework = FakeBackend(
            "framework",
            credentials,
            true,
            WifiP2pResetResult.RECOVERED,
            onReset = { p2pState = WifiP2pManager.WIFI_P2P_STATE_ENABLED },
        )
        val diagnostics = mutableListOf<String>()

        val ready = HotspotBackendSelector.ensureWifiP2pReady(
            listOf(vendor, framework),
            p2pStateReader = { p2pState },
            onDiagnostic = diagnostics::add,
            settleTimeoutMillis = 5L,
            recoveryTimeoutMillis = 100L,
            pollMillis = 1L,
        )

        assertTrue(ready)
        assertEquals(1, vendor.resets)
        assertEquals(1, framework.resets)
        assertTrue(diagnostics.any { it.contains("WIFI_P2P_STATE_ENABLED") })
    }

    @Test
    fun ensureWifiP2pReadyStopsWithoutFallbackWhenBackendFailsAfterMutation() {
        val vendor = FakeBackend("vendor", credentials, true, WifiP2pResetResult.FAILED)
        val framework = FakeBackend("framework", credentials, true, WifiP2pResetResult.RECOVERED)

        val ready = HotspotBackendSelector.ensureWifiP2pReady(
            listOf(vendor, framework),
            p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_DISABLED },
            settleTimeoutMillis = 5L,
            recoveryTimeoutMillis = 50L,
            pollMillis = 1L,
        )

        assertFalse(ready)
        assertEquals(1, vendor.resets)
        assertEquals(0, framework.resets)
    }

    @Test
    fun ensureWifiP2pReadyFailsLoudlyWhenP2pRemainsDisabledOrBudgetExhausted() {
        val backend = FakeBackend("vendor", credentials, true, WifiP2pResetResult.RECOVERED)
        val diagnostics = mutableListOf<String>()

        assertFalse(
            HotspotBackendSelector.ensureWifiP2pReady(
                listOf(backend),
                p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_DISABLED },
                onDiagnostic = diagnostics::add,
                settleTimeoutMillis = 5L,
                recoveryTimeoutMillis = 10L,
                pollMillis = 1L,
            ),
        )
        assertEquals(1, backend.resets)
        assertTrue(diagnostics.any { it.contains("remained disabled") })

        assertFalse(
            HotspotBackendSelector.ensureWifiP2pReady(
                listOf(backend),
                p2pStateReader = { WifiP2pManager.WIFI_P2P_STATE_DISABLED },
                allowReset = { false },
                settleTimeoutMillis = 5L,
                recoveryTimeoutMillis = 10L,
                pollMillis = 1L,
            ),
        )
        assertEquals(1, backend.resets)
    }

    @Test
    fun prepareWifiDirectStopsWithoutFallbackOnFailedResultAndFallsBackOnUnavailable() {
        var frameworkPrepCalls = 0
        val failedVendor = object : HotspotBackend {
            override fun start(): Boolean = false
            override fun readCredentials(): CarHotspotSavedCredentials? = null
            override fun prepareWifiDirect(): Boolean = false
            override fun prepareWifiDirectResult(): WifiDirectPrepareResult = WifiDirectPrepareResult.FAILED
        }
        val readyFramework = object : HotspotBackend {
            override fun start(): Boolean = false
            override fun readCredentials(): CarHotspotSavedCredentials? = null
            override fun prepareWifiDirect(): Boolean {
                frameworkPrepCalls++
                return true
            }
        }
        assertFalse(HotspotBackendSelector.prepareWifiDirect(listOf(failedVendor, readyFramework)))
        assertEquals(0, frameworkPrepCalls)

        val unavailableVendor = object : HotspotBackend {
            override fun start(): Boolean = false
            override fun readCredentials(): CarHotspotSavedCredentials? = null
            override fun prepareWifiDirectResult(): WifiDirectPrepareResult =
                throw IllegalStateException("unbound")
        }
        assertTrue(HotspotBackendSelector.prepareWifiDirect(listOf(unavailableVendor, readyFramework)))
        assertEquals(1, frameworkPrepCalls)

        // Interrupted before start throws HotspotStartException instead of falling through.
        Thread.currentThread().interrupt()
        try {
            val err = runCatching { HotspotBackendSelector.start(listOf(readyFramework)) }.exceptionOrNull()
            assertTrue(err is HotspotStartException)
        } finally {
            Thread.interrupted()
        }
    }
}
