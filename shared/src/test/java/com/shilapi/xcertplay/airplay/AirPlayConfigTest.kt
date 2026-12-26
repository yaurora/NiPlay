package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AirPlayConfigTest {
    // The media_profiles 1080p30 tier caps RECORDING, not decode; there is no static
    // evidence against 60 fps decode, so the default stays 60 (measured on device via
    // the ntda3 frame-arrival diagnostic; reverted from the 30 default of 4667fd13).
    @Test fun defaultDisplayFrameRateIsSixty() {
        assertEquals(60, AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480).fps)
    }

    @Test fun fiveGhzRequirementIsOptIn() {
        val config = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480))

        assertFalse(config.require5GHzWifiP2p)
    }
}
