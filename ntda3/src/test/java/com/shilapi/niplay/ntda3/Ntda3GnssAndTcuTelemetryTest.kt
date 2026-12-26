package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.ContextWrapper
import android.location.LocationManager
import android.os.Binder
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3GnssAndTcuTelemetryTest {

    @Test
    fun gnssHelpersSummarizeSatellitesFormatChipAndClearStaleFix() {
        val summary = Ntda3GnssTelemetry.summarizeGpsStatus(
            listOf(
                GnssSatelliteSample(usedInFix = true, snrDbHz = 30f, prn = 1),
                GnssSatelliteSample(usedInFix = true, snrDbHz = 40f, prn = 2),
                GnssSatelliteSample(usedInFix = false, snrDbHz = 20f, prn = 3),
                GnssSatelliteSample(usedInFix = false, snrDbHz = 0f, prn = 4),
            ),
        )
        assertEquals(2, summary.used)
        assertEquals(4, summary.inView)
        assertEquals(30f, summary.avgSnrDbHz!!, 0.01f)
        assertEquals(40f, summary.maxSnrDbHz!!, 0.01f)

        val emptySummary = Ntda3GnssTelemetry.summarizeGpsStatus(emptyList())
        assertEquals(0, emptySummary.used)
        assertEquals(0, emptySummary.inView)
        assertNull(emptySummary.avgSnrDbHz)
        assertNull(emptySummary.maxSnrDbHz)

        assertEquals("unicore · FW-2.1", Ntda3GnssTelemetry.formatGpsChipLabel("unicore", "FW-2.1"))
        assertEquals("unicore", Ntda3GnssTelemetry.formatGpsChipLabel("unicore", " "))
        assertEquals("FW-2.1", Ntda3GnssTelemetry.formatGpsChipLabel(null, "FW-2.1"))
        assertNull(Ntda3GnssTelemetry.formatGpsChipLabel("", null))

        assertTrue(Ntda3GnssTelemetry.isFixStale(null, 1_000L))
        assertFalse(Ntda3GnssTelemetry.isFixStale(1_000L, 16_000L))
        assertTrue(Ntda3GnssTelemetry.isFixStale(1_000L, 16_001L))

        val fresh = GnssTelemetry(
            providerEnabled = true,
            hasFix = true,
            accuracyMeters = 6f,
            altitudeMeters = 45.0,
            bearingDeg = 180f,
            gpsSpeedKmh = 36f,
            lastFixElapsedMs = 1_000L,
        )
        assertTrue(Ntda3GnssTelemetry.applyStaleCheck(fresh, 10_000L).hasFix)
        val stale = Ntda3GnssTelemetry.applyStaleCheck(fresh, 20_000L)
        assertFalse(stale.hasFix)
        assertNull(stale.accuracyMeters)
        assertNull(stale.altitudeMeters)
        assertNull(stale.bearingDeg)
        assertNull(stale.gpsSpeedKmh)
    }

    @Test
    @Suppress("DEPRECATION")
    fun gnssStartHandlesSecurityExceptionCleanly() {
        val mockLocation = mock(LocationManager::class.java)
        `when`(mockLocation.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(true)
        `when`(mockLocation.addGpsStatusListener(any())).thenThrow(SecurityException("no fine location"))

        val base = RuntimeEnvironment.getApplication()
        val wrapped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.LOCATION_SERVICE) mockLocation else super.getSystemService(name)
        }
        val updates = mutableListOf<GnssTelemetry>()
        val gnss = Ntda3GnssTelemetry(
            context = wrapped,
            propertyReader = { key ->
                if (key == Ntda3GnssTelemetry.PROP_GPS_TYPE) "unicore" else null
            },
            elapsedRealtimeMillis = { 5_000L },
            onUpdate = updates::add,
        )

        assertFalse(gnss.start())
        assertEquals(false, updates.last().providerEnabled)
        assertFalse(updates.last().hasFix)
        assertEquals("unicore", updates.last().gpsChipLabel)
        gnss.close()
    }

    @Test
    fun tcuProtocolDecodesNetworkModesAndSendsOnlyReadOnlyTransactions() {
        assertEquals("2G (GSM)", HsaeTcuProtocol.decodeNetworkMode(2))
        assertEquals("3G", HsaeTcuProtocol.decodeNetworkMode(3))
        assertEquals("4G (LTE)", HsaeTcuProtocol.decodeNetworkMode(4))
        assertEquals("OTHER", HsaeTcuProtocol.decodeNetworkMode(5))
        assertNull(HsaeTcuProtocol.decodeNetworkMode(0))
        assertNull(HsaeTcuProtocol.decodeNetworkMode(-1))

        val seenCodes = mutableListOf<Int>()
        val fakeBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                seenCodes += code
                data.enforceInterface(HsaeTcuProtocol.INTERFACE_DESCRIPTOR)
                reply?.writeNoException()
                when (code) {
                    HsaeTcuProtocol.TX_IS_DEVICE_READY -> reply?.writeInt(1)
                    HsaeTcuProtocol.TX_IS_DEVICE_REGISTED -> reply?.writeInt(1)
                    HsaeTcuProtocol.TX_GET_WLAN_ENABLE_STATE -> reply?.writeInt(0)
                    HsaeTcuProtocol.TX_GET_MOBILE_SIGNAL_QUALITY -> reply?.writeInt(5)
                    HsaeTcuProtocol.TX_GET_NETWORK_MODE_QUALITY -> reply?.writeInt(4)
                    else -> return false
                }
                return true
            }
        }

        val snap = HsaeTcuProtocol.readSnapshot(fakeBinder, nowElapsedMs = 12_345L)
        assertEquals(listOf(7, 8, 12, 17, 18), seenCodes)
        assertEquals(true, snap.serviceAvailable)
        assertEquals(true, snap.deviceReady)
        assertEquals(true, snap.deviceRegistered)
        assertEquals(false, snap.wlanEnabled)
        assertEquals(5, snap.signalQuality)
        assertEquals(4, snap.networkModeCode)
        assertEquals("4G (LTE)", snap.networkModeLabel)
        assertEquals(12_345L, snap.updatedAtElapsedMs)

        // Failed/throwing transactions degrade safely to null per field without aborting others.
        val partialBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(HsaeTcuProtocol.INTERFACE_DESCRIPTOR)
                return when (code) {
                    HsaeTcuProtocol.TX_IS_DEVICE_READY -> false
                    HsaeTcuProtocol.TX_GET_MOBILE_SIGNAL_QUALITY -> throw SecurityException("denied")
                    HsaeTcuProtocol.TX_GET_NETWORK_MODE_QUALITY -> {
                        reply?.writeNoException()
                        reply?.writeInt(-1)
                        true
                    }
                    else -> {
                        reply?.writeNoException()
                        reply?.writeInt(1)
                        true
                    }
                }
            }
        }
        val partial = HsaeTcuProtocol.readSnapshot(partialBinder, nowElapsedMs = 99L)
        assertEquals(true, partial.serviceAvailable)
        assertNull(partial.deviceReady)
        assertEquals(true, partial.deviceRegistered)
        assertEquals(true, partial.wlanEnabled)
        assertNull(partial.signalQuality)
        assertNull(partial.networkModeCode)
        assertNull(partial.networkModeLabel)
    }
}
