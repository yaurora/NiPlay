package com.shilapi.xcertplay.location

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AndroidCarPlayLocationProviderApi19Test {
    private fun listenerOf(provider: AndroidCarPlayLocationProvider): LocationListener {
        val field = AndroidCarPlayLocationProvider::class.java.getDeclaredField("listener")
        field.isAccessible = true
        return field.get(provider) as LocationListener
    }

    @Test
    fun missingLocationServiceDegradesGracefullyWithoutCallingClassBasedGetSystemService() {
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.getSystemService(Context.LOCATION_SERVICE)).thenReturn(null)

        val provider = AndroidCarPlayLocationProvider(context)
        assertFalse(provider.start())
        assertNull(provider.latestNmea())
        provider.stop()

        // Must only use the API 1 string service name, never LocationManager::class.java (API 23+).
        verify(context).applicationContext
        verify(context).getSystemService(Context.LOCATION_SERVICE)
        verifyNoMoreInteractions(context)
    }

    @Test
    fun startsWithGpsProviderAndEncodesNmeaFix() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadowManager = shadowOf(manager)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        val fix = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 31.2304
            longitude = 121.4737
            altitude = 12.0
            bearing = 90.0f
            speed = 11.11f
            accuracy = 5.0f
            time = System.currentTimeMillis()
        }
        shadowManager.setLastKnownLocation(LocationManager.GPS_PROVIDER, fix)

        val provider = AndroidCarPlayLocationProvider(context)
        assertTrue(provider.start())
        val nmea = provider.latestNmea()
        assertNotNull(nmea)
        assertTrue("Expected GGA/RMC sentence, got $nmea", nmea!!.contains("\$GPGGA") || nmea.contains("\$GPRMC"))
        provider.stop()
    }

    @Test
    fun simulatedLocationListenerUpdateProducesFreshNmea() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadowManager = shadowOf(manager)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)

        val provider = AndroidCarPlayLocationProvider(context)
        assertTrue(provider.start())
        val listener = listenerOf(provider)
        listener.onLocationChanged(
            Location(LocationManager.GPS_PROVIDER).apply {
                latitude = 35.6812
                longitude = 139.7671
                time = System.currentTimeMillis()
            },
        )
        val nmea = provider.latestNmea()
        assertNotNull(nmea)
        assertTrue(nmea!!.contains("\$GPGGA"))
        provider.stop()
    }

    @Test
    fun liveFixAcceptedDespiteRtcDriftAndExpiresByMonotonicElapsedTime() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(Context.LOCATION_SERVICE) as LocationManager)
            .setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        var monoMs = 10_000L
        val driftedRtcMs = 1_700_000_000_000L
        val gpsOldUtcMs = 946_684_800_000L // 2000-01-01 while unit RTC is in 2023

        val provider = AndroidCarPlayLocationProvider(
            context = context,
            preferredLocationAgeMillis = 30_000L,
            elapsedRealtimeMillis = { monoMs },
            elapsedRealtimeNanos = { monoMs * 1_000_000L },
            wallTimeMillis = { driftedRtcMs },
        )
        assertTrue(provider.start())
        listenerOf(provider).onLocationChanged(
            Location(LocationManager.GPS_PROVIDER).apply {
                latitude = 31.2304
                longitude = 121.4737
                time = gpsOldUtcMs
            },
        )
        assertNotNull(provider.latestNmea())

        monoMs = 39_999L
        assertNotNull("fix within 30s monotonic window must stay usable despite drifted RTC", provider.latestNmea())

        monoMs = 40_001L
        assertNull("fix older than 30s monotonic window must expire", provider.latestNmea())
        provider.stop()
    }

    @Test
    fun stopClearsCachedFixesAcrossSessions() {
        val context = RuntimeEnvironment.getApplication()
        val shadowManager = shadowOf(context.getSystemService(Context.LOCATION_SERVICE) as LocationManager)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowManager.setLastKnownLocation(LocationManager.GPS_PROVIDER, null)

        var monoMs = 1_000L
        val provider = AndroidCarPlayLocationProvider(
            context = context,
            preferredLocationAgeMillis = 30_000L,
            elapsedRealtimeMillis = { monoMs },
            elapsedRealtimeNanos = { monoMs * 1_000_000L },
        )
        assertTrue(provider.start())
        listenerOf(provider).onLocationChanged(
            Location(LocationManager.GPS_PROVIDER).apply {
                latitude = 35.6812
                longitude = 139.7671
                time = System.currentTimeMillis()
            },
        )
        assertNotNull(provider.latestNmea())

        provider.stop()
        assertNull("stop() must clear cached fixes", provider.latestNmea())

        assertTrue(provider.start())
        assertNull("restarted session must not resurrect previous session's fix", provider.latestNmea())
        provider.stop()
    }

    @Test
    fun seededLastKnownLocationUsesElapsedRealtimeNanosOverDriftedWallClock() {
        val context = RuntimeEnvironment.getApplication()
        val shadowManager = shadowOf(context.getSystemService(Context.LOCATION_SERVICE) as LocationManager)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowManager.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        val monoMs = 50_000L
        val monoNanos = 50_000_000_000L
        val driftedWallMs = 1_700_000_000_000L

        // Fresh monotonically (5s old) even though wall-clock time is 24 years skewed -> accepted.
        shadowManager.setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            Location(LocationManager.GPS_PROVIDER).apply {
                latitude = 31.2304
                longitude = 121.4737
                time = 946_684_800_000L
                elapsedRealtimeNanos = 45_000_000_000L
            },
        )
        // Stale monotonically (40s old) even though wall-clock says "now" -> ignored.
        shadowManager.setLastKnownLocation(
            LocationManager.NETWORK_PROVIDER,
            Location(LocationManager.NETWORK_PROVIDER).apply {
                latitude = 39.9042
                longitude = 116.4074
                time = driftedWallMs
                elapsedRealtimeNanos = 10_000_000_000L
            },
        )

        val provider = AndroidCarPlayLocationProvider(
            context = context,
            preferredLocationAgeMillis = 30_000L,
            elapsedRealtimeMillis = { monoMs },
            elapsedRealtimeNanos = { monoNanos },
            wallTimeMillis = { driftedWallMs },
        )
        assertTrue(provider.start())
        val gpsOnlyNmea = provider.latestNmea()
        assertNotNull(gpsOnlyNmea)
        assertTrue("Expected seeded GPS fix (31.2304N), got $gpsOnlyNmea", gpsOnlyNmea!!.contains("3113."))

        shadowManager.setLastKnownLocation(LocationManager.GPS_PROVIDER, null)
        provider.stop()

        val staleOnlyProvider = AndroidCarPlayLocationProvider(
            context = context,
            preferredLocationAgeMillis = 30_000L,
            elapsedRealtimeMillis = { monoMs },
            elapsedRealtimeNanos = { monoNanos },
            wallTimeMillis = { driftedWallMs },
        )
        assertTrue(staleOnlyProvider.start())
        assertNull("Monotonically stale seeded fix must be rejected", staleOnlyProvider.latestNmea())
        staleOnlyProvider.stop()
    }
}
