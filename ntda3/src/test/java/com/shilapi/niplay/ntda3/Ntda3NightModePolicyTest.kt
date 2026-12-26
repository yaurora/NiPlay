package com.shilapi.niplay.ntda3

import android.content.res.Configuration
import android.os.Looper
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class Ntda3NightModePolicyTest {

    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun resolveAutoNightModeFollowsOemDayNightThenLightsThenUiMode() {
        // Explicit OEM dayNightMode wins over lights and system uiMode.
        assertFalse(resolveAutoNightMode(VehicleSignals(dayNightMode = 0, diagnoseLights = 5), systemUiNight = true))
        assertTrue(resolveAutoNightMode(VehicleSignals(dayNightMode = 1, diagnoseLights = 0), systemUiNight = false))

        // Auto (2), null, or sentinel negative falls back to non-negative diagnoseLights (65H.ILL).
        assertTrue(resolveAutoNightMode(VehicleSignals(dayNightMode = 2, diagnoseLights = 3), systemUiNight = false))
        assertFalse(resolveAutoNightMode(VehicleSignals(dayNightMode = 2, diagnoseLights = 0), systemUiNight = true))
        assertTrue(resolveAutoNightMode(VehicleSignals(dayNightMode = null, diagnoseLights = 1), systemUiNight = false))
        assertFalse(resolveAutoNightMode(VehicleSignals(dayNightMode = -1, diagnoseLights = 0), systemUiNight = true))

        // When both OEM dayNight and diagnoseLights are unavailable/negative, falls back to system uiMode.
        assertTrue(resolveAutoNightMode(VehicleSignals(dayNightMode = 2, diagnoseLights = -1), systemUiNight = true))
        assertFalse(resolveAutoNightMode(VehicleSignals(dayNightMode = null, diagnoseLights = null), systemUiNight = false))
        assertTrue(resolveAutoNightMode(null, systemUiNight = true))
        assertFalse(resolveAutoNightMode(null, systemUiNight = false))
    }

    @Test
    fun activityDeduplicatesLiveHeadlightNightModeUpdatesAndRespectsManualOverride() {
        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            `when`(mock.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            `when`(mock.reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)
        }.use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val session = construction.constructed().last()
            clearInvocations(session)
            val updateMethod = NiPlayActivity::class.java
                .getDeclaredMethod("onVehicleSignalsUpdated", VehicleSignals::class.java)
                .apply { isAccessible = true }

            // Ensure SYSTEM starts in day (uiMode not night).
            val nightMask = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMask)

            // Duplicate false updates after initial applyNightModeNow() should not re-send setNightMode(false).
            updateMethod.invoke(activity, VehicleSignals(diagnoseLights = 0, dayNightMode = 2))
            shadowOf(Looper.getMainLooper()).idle()
            verify(session, times(0)).setNightMode(false)

            // Headlight switch turns ON -> resolves to night and pushes once even across repeated polls.
            updateMethod.invoke(activity, VehicleSignals(diagnoseLights = 1, dayNightMode = 2))
            updateMethod.invoke(activity, VehicleSignals(diagnoseLights = 5, dayNightMode = 2))
            shadowOf(Looper.getMainLooper()).idle()
            verify(session, times(1)).setNightMode(true)

            // Explicit NIGHT preference ignores subsequent headlight OFF signal.
            Ntda3SettingsStore(activity).nightMode = Ntda3NightMode.NIGHT
            NiPlayActivity::class.java.getDeclaredMethod("applyNightModeNow")
                .apply { isAccessible = true }.invoke(activity)
            updateMethod.invoke(activity, VehicleSignals(diagnoseLights = 0, dayNightMode = 0))
            shadowOf(Looper.getMainLooper()).idle()
            verify(session, times(0)).setNightMode(false)

            // Switching back to SYSTEM immediately picks up latestVehicleSignals (dayNightMode = 0 -> false).
            Ntda3SettingsStore(activity).nightMode = Ntda3NightMode.SYSTEM
            NiPlayActivity::class.java.getDeclaredMethod("applyNightModeNow")
                .apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            verify(session, times(1)).setNightMode(false)
            assertTrue(Ntda3NightMode.SYSTEM == Ntda3SettingsStore(activity).nightMode)
            activity.finish()
        }
    }

    @Test
    fun activityDeduplicatesScheduledNightModeTicks() {
        val store = Ntda3SettingsStore(RuntimeEnvironment.getApplication())
        store.nightMode = Ntda3NightMode.SCHEDULE
        store.nightScheduleStartMinute = 0
        store.nightScheduleEndMinute = 1440

        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            `when`(mock.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            `when`(mock.reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)
        }.use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val session = construction.constructed().last()
            verify(session, org.mockito.Mockito.atLeastOnce()).setNightMode(true)
            clearInvocations(session)

            // Repeated schedule ticks while still inside the night window must not resend setNightMode(true).
            val tickMs = 60_000L
            val looper = shadowOf(Looper.getMainLooper())
            looper.idleFor(tickMs, TimeUnit.MILLISECONDS)
            looper.idleFor(tickMs, TimeUnit.MILLISECONDS)
            verify(session, times(0)).setNightMode(true)
            verify(session, times(0)).setNightMode(false)

            // Leaving the scheduled night window sends setNightMode(false) once and deduplicates further ticks.
            store.nightScheduleStartMinute = 0
            store.nightScheduleEndMinute = 0
            looper.idleFor(tickMs, TimeUnit.MILLISECONDS)
            looper.idleFor(tickMs, TimeUnit.MILLISECONDS)
            verify(session, times(1)).setNightMode(false)
            verify(session, times(0)).setNightMode(true)

            activity.finish()
        }
    }
}
