package com.shilapi.niplay.ntda3

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class FrameworkHotspotBackendTest {
    @Test
    fun anAlreadyEnabledApIsReusedWithoutAnotherEnableCall() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply { SSID = "CarAP"; preSharedKey = "password" }
        val enableCalls = AtomicInteger()
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenReturn(13)
        `when`(manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java,
            Boolean::class.javaPrimitiveType).invoke(manager, configuration, true)).thenAnswer {
            enableCalls.incrementAndGet()
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertTrue(FrameworkHotspotBackend(context).start())
        assertEquals("an already enabled AP must not be toggled again", 0, enableCalls.get())
    }

    @Test
    fun aDisabledApKeepsTheOriginalEnableAndBoundedWait() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply { SSID = "CarAP"; preSharedKey = "password" }
        val enableCalls = AtomicInteger()
        val stateReads = AtomicInteger()
        `when`(manager.wifiState).thenReturn(WifiManager.WIFI_STATE_DISABLED)
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenAnswer {
            // First read is the reuse probe (disabled), later reads are the bounded wait (enabled).
            if (stateReads.incrementAndGet() <= 1) 11 else 13
        }
        `when`(manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java,
            Boolean::class.javaPrimitiveType).invoke(manager, configuration, true)).thenAnswer {
            enableCalls.incrementAndGet()
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertTrue(FrameworkHotspotBackend(context).start())
        assertEquals("a disabled AP keeps the original single enable call", 1, enableCalls.get())
    }

    @Test
    fun anUnreadableApStateFailsExplicitlyInsteadOfStarting() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply { SSID = "CarAP"; preSharedKey = "password" }
        val enableCalls = AtomicInteger()
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager))
            .thenThrow(IllegalStateException("state unavailable"))
        `when`(manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java,
            Boolean::class.javaPrimitiveType).invoke(manager, configuration, true)).thenAnswer {
            enableCalls.incrementAndGet()
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        val thrown = runCatching { FrameworkHotspotBackend(context).start() }.exceptionOrNull()
        // Reflection wraps the vendor failure; either way it must surface, not be read as ready.
        val surfaced = generateSequence(thrown) { it.cause }.any { it is IllegalStateException }

        assertTrue("unreadable state must surface, not be treated as ready", surfaced)
        assertEquals("an unreadable state must never reach the enable call", 0, enableCalls.get())
    }

    @Test
    fun startDisablesWifiStationBeforeEnablingAp() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply { SSID = "CarAP"; preSharedKey = "password" }
        val events = mutableListOf<String>()
        var wifiEnabled = true
        var wifiState = WifiManager.WIFI_STATE_ENABLED
        val apReads = AtomicInteger()
        `when`(manager.isWifiEnabled).thenAnswer { wifiEnabled }
        `when`(manager.wifiState).thenAnswer { wifiState }
        `when`(manager.setWifiEnabled(false)).thenAnswer {
            events += "wifi-off"
            wifiEnabled = false
            wifiState = WifiManager.WIFI_STATE_DISABLING
            true
        }
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenAnswer {
            if (apReads.incrementAndGet() <= 2) {
                wifiState = WifiManager.WIFI_STATE_DISABLED
                11
            } else {
                13
            }
        }
        `when`(manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java,
            Boolean::class.javaPrimitiveType).invoke(manager, configuration, true)).thenAnswer {
            events += "hotspot-on"
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertTrue(FrameworkHotspotBackend(context, enabledTimeoutMillis = 1_000L, pollMillis = 1L).start())
        assertEquals(listOf("wifi-off", "hotspot-on"), events)
    }

    @Test
    fun wifiDirectDisablesTheApBeforeEnablingStation() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply { SSID = "CarAP"; preSharedKey = "password" }
        val events = mutableListOf<String>()
        val apReads = AtomicInteger()
        val wifiReads = AtomicInteger()
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenAnswer {
            if (apReads.incrementAndGet() == 1) 13 else 11
        }
        `when`(manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java,
            Boolean::class.javaPrimitiveType).invoke(manager, configuration, false)).thenAnswer {
            events += "hotspot-off"
            true
        }
        `when`(manager.isWifiEnabled).thenAnswer { wifiReads.incrementAndGet() > 1 }
        `when`(manager.setWifiEnabled(true)).thenAnswer {
            events += "wifi-on"
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertTrue(FrameworkHotspotBackend(context).prepareWifiDirect())

        assertEquals(listOf("hotspot-off", "wifi-on"), events)
    }

    @Test
    fun hiddenPlatformApiStartsTheApAndReadsCredentials() {
        val manager = mock(WifiManager::class.java)
        `when`(manager.wifiState).thenReturn(WifiManager.WIFI_STATE_DISABLED)
        val configuration = WifiConfiguration().apply {
            SSID = "CarAP"
            preSharedKey = "password"
        }
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
            .invoke(manager, configuration, true)).thenReturn(true)
        val stateReads = AtomicInteger()
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenAnswer {
            if (stateReads.incrementAndGet() == 1) 11 else 13
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }
        val backend = FrameworkHotspotBackend(context)
        assertEquals("CarAP", (manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager) as WifiConfiguration).SSID)

        assertTrue(backend.start())
        assertEquals(2, stateReads.get())
        val credentials = backend.readCredentials()
        assertEquals("CarAP", credentials?.ssid)
        assertEquals("password", credentials?.passphrase)
    }

    @Test
    fun quotedCredentialsAreUnquoted() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply {
            SSID = "\"CarAP\""
            preSharedKey = "\"password\""
        }
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        val credentials = FrameworkHotspotBackend(context).readCredentials()
        assertEquals("CarAP", credentials?.ssid)
        assertEquals("password", credentials?.passphrase)
    }

    @Test
    fun resetWifiForP2pWaitsForDisabledBeforeReEnabling() {
        val manager = mock(WifiManager::class.java)
        val events = mutableListOf<String>()
        var wifiEnabled = true
        var wifiState = WifiManager.WIFI_STATE_ENABLED
        var disablingPolls = 0
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenReturn(11)
        `when`(manager.isWifiEnabled).thenAnswer { wifiEnabled }
        `when`(manager.wifiState).thenAnswer {
            if (wifiState == WifiManager.WIFI_STATE_DISABLING && ++disablingPolls >= 2) {
                wifiState = WifiManager.WIFI_STATE_DISABLED
            }
            wifiState
        }
        `when`(manager.setWifiEnabled(false)).thenAnswer {
            events += "wifi-off"
            wifiEnabled = false
            wifiState = WifiManager.WIFI_STATE_DISABLING
            true
        }
        `when`(manager.setWifiEnabled(true)).thenAnswer {
            events += "wifi-on"
            wifiEnabled = true
            wifiState = WifiManager.WIFI_STATE_ENABLED
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        val result = FrameworkHotspotBackend(
            context,
            enabledTimeoutMillis = 1_000L,
            pollMillis = 1L,
            resetTimeoutMillis = 500L,
        ).resetWifiForP2p()

        assertEquals(WifiP2pResetResult.RECOVERED, result)
        assertEquals(listOf("wifi-off", "wifi-on"), events)
    }

    @Test
    fun resetWifiForP2pReturnsFailedAndRestoresWifiOnDisableTimeout() {
        val manager = mock(WifiManager::class.java)
        val events = mutableListOf<String>()
        var wifiEnabled = true
        var wifiState = WifiManager.WIFI_STATE_ENABLED
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenReturn(11)
        `when`(manager.isWifiEnabled).thenAnswer { wifiEnabled }
        `when`(manager.wifiState).thenAnswer { wifiState }
        `when`(manager.setWifiEnabled(false)).thenAnswer {
            events += "wifi-off"
            wifiEnabled = false
            wifiState = WifiManager.WIFI_STATE_DISABLING
            true
        }
        `when`(manager.setWifiEnabled(true)).thenAnswer {
            events += "wifi-restore-on"
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        val result = FrameworkHotspotBackend(
            context,
            enabledTimeoutMillis = 1_000L,
            pollMillis = 1L,
            resetTimeoutMillis = 20L,
        ).resetWifiForP2p()

        assertEquals(WifiP2pResetResult.FAILED, result)
        assertEquals(listOf("wifi-off", "wifi-restore-on"), events)
    }

    @Test
    fun invalidSavedCredentialsAreRejected() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply {
            SSID = "CarAP"
            preSharedKey = "short"
        }
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertNull(FrameworkHotspotBackend(context).readCredentials())
    }

    @Test
    fun quotedCredentialsFailingValidationAreRejected() {
        val manager = mock(WifiManager::class.java)
        val configuration = WifiConfiguration().apply {
            SSID = "\"CarAP\""
            preSharedKey = "\"short\""
        }
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertNull(FrameworkHotspotBackend(context).readCredentials())
    }

    @Test
    fun prepareWifiDirectPreservesInterruptAndUsesInjectedMonotonicClock() {
        val manager = mock(WifiManager::class.java)
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenReturn(11)
        `when`(manager.isWifiEnabled).thenReturn(false)
        `when`(manager.setWifiEnabled(true)).thenReturn(true)
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }
        var now = 5_000L
        val backend = FrameworkHotspotBackend(
            context,
            pollMillis = 1L,
            nowMillis = { now.also { now += 5_000L } },
        )
        assertFalse(backend.prepareWifiDirect())

        val interruptedBackend = FrameworkHotspotBackend(
            context,
            pollMillis = 200L,
            nowMillis = { 0L },
        )
        val preserved = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = Thread {
            Thread.currentThread().interrupt()
            assertFalse(interruptedBackend.prepareWifiDirect())
            preserved.set(Thread.interrupted())
        }
        worker.start()
        worker.join(2_000)
        assertTrue(preserved.get())
    }

    @Test
    fun startWaitsWhileWifiStateIsDisablingEvenWhenIsWifiEnabledIsFalse() {
        val manager = mock(WifiManager::class.java)
        var apState = 11 // WIFI_AP_STATE_DISABLED
        var polls = 0
        val events = mutableListOf<String>()
        `when`(manager.isWifiEnabled).thenReturn(false)
        `when`(manager.wifiState).thenAnswer {
            polls++
            if (polls <= 2) WifiManager.WIFI_STATE_DISABLING else WifiManager.WIFI_STATE_DISABLED
        }
        `when`(manager.javaClass.getMethod("getWifiApState").invoke(manager)).thenAnswer { apState }
        val configuration = WifiConfiguration().apply {
            SSID = "CarAP"
            preSharedKey = "password"
        }
        `when`(manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager)).thenReturn(configuration)
        `when`(
            manager.javaClass.getMethod(
                "setWifiApEnabled",
                WifiConfiguration::class.java,
                Boolean::class.javaPrimitiveType,
            ).invoke(manager, configuration, true),
        ).thenAnswer {
            events += "setWifiApEnabled(polls=$polls)"
            apState = 13 // WIFI_AP_STATE_ENABLED
            true
        }
        val context = RuntimeEnvironment.getApplication().also {
            shadowOf(it).setSystemService(Context.WIFI_SERVICE, manager)
        }

        assertTrue(FrameworkHotspotBackend(context, pollMillis = 1L).start())
        assertEquals(listOf("setWifiApEnabled(polls=3)"), events)
    }
}
