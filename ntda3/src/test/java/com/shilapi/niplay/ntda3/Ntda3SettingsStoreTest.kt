package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3SettingsStoreTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun displayFpsDefaultsToThirtyAndRoundTrips() {
        val store = Ntda3SettingsStore(RuntimeEnvironment.getApplication())
        assertEquals(30, store.displayFps)
        store.displayFps = 60
        assertEquals(60, store.displayFps)
        store.displayFps = 30
    }

    @Test
    fun firstRunDefaultsToWiredAndCarHotspotWithClusterVisibleAndAutoStartOff() {
        val settings = Ntda3SettingsStore(RuntimeEnvironment.getApplication())
        assertEquals(CarPlayTransport.WIRED, settings.transport)
        assertEquals(WirelessHotspotMode.MANUAL, settings.wirelessMode)
        assertTrue(settings.clusterVisible)
        assertEquals(com.shilapi.xcertplay.airplay.CarPlayClusterDisplay.Content.MAP, settings.clusterContent)
        assertEquals(false, settings.startWithCar)
    }

    @Test
    fun everyWirelessModeAndClusterChoiceSurvivesRecreation() {
        val context = RuntimeEnvironment.getApplication()
        WirelessHotspotMode.entries.forEach { mode ->
            val settings = Ntda3SettingsStore(context)
            settings.transport = CarPlayTransport.WIRELESS
            settings.wirelessMode = mode
            settings.clusterVisible = false
            settings.clusterContent = com.shilapi.xcertplay.airplay.CarPlayClusterDisplay.Content.TURN_CARD

            val restored = Ntda3SettingsStore(context)
            assertEquals(CarPlayTransport.WIRELESS, restored.transport)
            assertEquals(mode, restored.wirelessMode)
            assertEquals(false, restored.clusterVisible)
            assertEquals(com.shilapi.xcertplay.airplay.CarPlayClusterDisplay.Content.TURN_CARD, restored.clusterContent)
        }
    }

    @Test
    fun invalidSavedValuesFallBackToSafeDefaults() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("niplay_carplay", 0).edit()
            .putString("transport", "invalid")
            .putString("wireless_mode", "invalid")
            .putString("cluster_content", "invalid")
            .putInt(Ntda3SettingsStore.KEY_WIRED_MEDIA_BUFFER_MS, 150)
            .apply()

        val restored = Ntda3SettingsStore(context)
        assertEquals(CarPlayTransport.WIRED, restored.transport)
        assertEquals(WirelessHotspotMode.MANUAL, restored.wirelessMode)
        assertEquals(com.shilapi.xcertplay.airplay.CarPlayClusterDisplay.Content.MAP, restored.clusterContent)
        assertEquals(300, restored.wiredMediaBufferMs)

        restored.wiredMediaBufferMs = 100
        assertEquals(100, Ntda3SettingsStore(context).wiredMediaBufferMs)
        restored.wiredMediaBufferMs = 999
        assertEquals(300, Ntda3SettingsStore(context).wiredMediaBufferMs)
    }

    @Test
    fun preferredBluetoothAddressDefaultsBlankAndRoundTripsTrimmed() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Ntda3SettingsStore(context)
        assertEquals("", settings.preferredBluetoothAddress)

        settings.preferredBluetoothAddress = " 74:29:59:A5:23:48 "
        val restored = Ntda3SettingsStore(context)
        assertEquals("74:29:59:A5:23:48", restored.preferredBluetoothAddress)
        assertEquals("74:29:59:A5:23:48", restored.snapshot().preferredBluetoothAddress)
    }

    @Test
    fun callAtCallRateDefaultsToTrueForNtda3AndRoundTripsFalse() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Ntda3SettingsStore(context)
        assertTrue(settings.callAtCallRate)
        assertTrue(settings.snapshot().callAtCallRate)

        settings.callAtCallRate = false
        val restored = Ntda3SettingsStore(context)
        assertEquals(false, restored.callAtCallRate)
        assertEquals(false, restored.snapshot().callAtCallRate)
    }
}
