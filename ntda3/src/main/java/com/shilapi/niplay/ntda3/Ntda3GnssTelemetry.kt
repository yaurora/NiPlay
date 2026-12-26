package com.shilapi.niplay.ntda3

import android.content.Context
import android.location.GpsStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable

/**
 * Snapshot of API 19 GPS provider state, satellite summary, and chip metadata
 * (`properties.sys.gpsType` / `user.gps.firmware`).
 *
 * Uses deprecated `GpsStatus.Listener` rather than API 24+ `GnssStatus` for KitKat safety.
 */
data class GnssTelemetry(
    val providerEnabled: Boolean? = null,
    val hasFix: Boolean = false,
    val satellitesUsed: Int? = null,
    val satellitesInView: Int? = null,
    val avgSnrDbHz: Float? = null,
    val maxSnrDbHz: Float? = null,
    val accuracyMeters: Float? = null,
    val altitudeMeters: Double? = null,
    val bearingDeg: Float? = null,
    val gpsSpeedKmh: Float? = null,
    val lastFixElapsedMs: Long? = null,
    val gpsChipLabel: String? = null,
    val updatedAtElapsedMs: Long = 0L,
)

data class GnssSatelliteSample(
    val usedInFix: Boolean,
    val snrDbHz: Float,
    val prn: Int,
)

data class GnssSatelliteSummary(
    val used: Int,
    val inView: Int,
    val avgSnrDbHz: Float?,
    val maxSnrDbHz: Float?,
)

/**
 * API 19-safe GNSS telemetry listener using `Context.LOCATION_SERVICE` and `GpsStatus.Listener`.
 * Started strictly while the Vehicle Detail page is visible and stopped on hide/`onStop`/`onDestroy`.
 */
@Suppress("DEPRECATION")
class Ntda3GnssTelemetry(
    context: Context,
    private val propertyReader: (String) -> String? = ::readGnssSystemProperty,
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
    private val onUpdate: (GnssTelemetry) -> Unit,
) : Closeable {
    private val appContext = context.applicationContext
    private val locationManager: LocationManager? =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private var started = false
    private var latest = GnssTelemetry(gpsChipLabel = currentChipLabel())

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val now = elapsedRealtimeMillis()
            latest = latest.copy(
                providerEnabled = true,
                hasFix = true,
                accuracyMeters = if (location.hasAccuracy()) location.accuracy else null,
                altitudeMeters = if (location.hasAltitude()) location.altitude else null,
                bearingDeg = if (location.hasBearing()) location.bearing else null,
                gpsSpeedKmh = if (location.hasSpeed()) location.speed * 3.6f else null,
                lastFixElapsedMs = now,
                gpsChipLabel = latest.gpsChipLabel ?: currentChipLabel(),
                updatedAtElapsedMs = now,
            )
            onUpdate(latest)
        }

        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) {
            if (provider != LocationManager.GPS_PROVIDER) return
            val now = elapsedRealtimeMillis()
            latest = applyStaleCheck(latest.copy(providerEnabled = true, updatedAtElapsedMs = now), now)
            onUpdate(latest)
        }

        override fun onProviderDisabled(provider: String) {
            if (provider != LocationManager.GPS_PROVIDER) return
            val now = elapsedRealtimeMillis()
            latest = clearFix(latest.copy(providerEnabled = false, updatedAtElapsedMs = now))
            onUpdate(latest)
        }
    }

    private val gpsStatusListener = GpsStatus.Listener { event ->
        val mgr = locationManager ?: return@Listener
        val now = elapsedRealtimeMillis()
        if (event == GpsStatus.GPS_EVENT_STOPPED) {
            latest = clearFix(latest.copy(updatedAtElapsedMs = now))
            onUpdate(latest)
            return@Listener
        }
        val status = runCatching { mgr.getGpsStatus(null) }.getOrNull() ?: return@Listener
        val samples = status.satellites.map { sat ->
            GnssSatelliteSample(
                usedInFix = sat.usedInFix(),
                snrDbHz = sat.snr,
                prn = sat.prn,
            )
        }
        val summary = summarizeGpsStatus(samples)
        val base = latest.copy(
            satellitesUsed = summary.used,
            satellitesInView = summary.inView,
            avgSnrDbHz = summary.avgSnrDbHz,
            maxSnrDbHz = summary.maxSnrDbHz,
            gpsChipLabel = latest.gpsChipLabel ?: currentChipLabel(),
            updatedAtElapsedMs = now,
        )
        latest = applyStaleCheck(base, now)
        onUpdate(latest)
    }

    fun currentSnapshot(): GnssTelemetry = applyStaleCheck(latest, elapsedRealtimeMillis())

    fun start(): Boolean {
        if (started) return true
        val now = elapsedRealtimeMillis()
        val mgr = locationManager
        latest = latest.copy(
            gpsChipLabel = currentChipLabel(),
            updatedAtElapsedMs = now,
        )
        if (mgr == null) {
            latest = latest.copy(providerEnabled = null)
            onUpdate(latest)
            return false
        }
        return try {
            val enabled = runCatching { mgr.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrNull()
            latest = applyStaleCheck(latest.copy(providerEnabled = enabled), now)
            mgr.addGpsStatusListener(gpsStatusListener)
            mgr.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                MIN_UPDATE_INTERVAL_MS,
                0f,
                locationListener,
                Looper.getMainLooper(),
            )
            started = true
            onUpdate(latest)
            true
        } catch (_: SecurityException) {
            runCatching { mgr.removeGpsStatusListener(gpsStatusListener) }
            runCatching { mgr.removeUpdates(locationListener) }
            latest = clearFix(latest.copy(providerEnabled = false, updatedAtElapsedMs = now))
            onUpdate(latest)
            false
        } catch (_: RuntimeException) {
            runCatching { mgr.removeGpsStatusListener(gpsStatusListener) }
            runCatching { mgr.removeUpdates(locationListener) }
            latest = clearFix(latest.copy(providerEnabled = null, updatedAtElapsedMs = now))
            onUpdate(latest)
            false
        }
    }

    fun stop() {
        if (!started) return
        started = false
        val mgr = locationManager ?: return
        runCatching { mgr.removeGpsStatusListener(gpsStatusListener) }
        runCatching { mgr.removeUpdates(locationListener) }
    }

    override fun close() = stop()

    private fun currentChipLabel(): String? = formatGpsChipLabel(
        gpsType = propertyReader(PROP_GPS_TYPE),
        gpsFirmware = propertyReader(PROP_GPS_FIRMWARE),
    )

    companion object {
        internal const val PROP_GPS_TYPE = "properties.sys.gpsType"
        internal const val PROP_GPS_FIRMWARE = "user.gps.firmware"
        internal const val FIX_STALE_MS = 15_000L
        private const val MIN_UPDATE_INTERVAL_MS = 1_000L

        internal fun summarizeGpsStatus(satellites: Iterable<GnssSatelliteSample>): GnssSatelliteSummary {
            var inView = 0
            var used = 0
            var snrSum = 0.0
            var snrCount = 0
            var maxSnr: Float? = null
            for (sat in satellites) {
                inView++
                if (sat.usedInFix) used++
                if (sat.snrDbHz.isFinite() && sat.snrDbHz > 0f) {
                    snrSum += sat.snrDbHz.toDouble()
                    snrCount++
                    if (maxSnr == null || sat.snrDbHz > maxSnr) {
                        maxSnr = sat.snrDbHz
                    }
                }
            }
            val avgSnr = if (snrCount > 0) (snrSum / snrCount).toFloat() else null
            return GnssSatelliteSummary(
                used = used,
                inView = inView,
                avgSnrDbHz = avgSnr,
                maxSnrDbHz = maxSnr,
            )
        }

        internal fun formatGpsChipLabel(gpsType: String?, gpsFirmware: String?): String? {
            val type = gpsType?.trim()?.takeIf { it.isNotEmpty() }
            val fw = gpsFirmware?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                type != null && fw != null -> "$type · $fw"
                type != null -> type
                fw != null -> fw
                else -> null
            }
        }

        internal fun isFixStale(
            lastFixElapsedMs: Long?,
            nowElapsedMs: Long,
            staleAfterMs: Long = FIX_STALE_MS,
        ): Boolean {
            if (lastFixElapsedMs == null) return true
            return nowElapsedMs - lastFixElapsedMs > staleAfterMs
        }

        internal fun applyStaleCheck(snapshot: GnssTelemetry, nowElapsedMs: Long): GnssTelemetry {
            if (!snapshot.hasFix) return snapshot
            return if (isFixStale(snapshot.lastFixElapsedMs, nowElapsedMs)) {
                clearFix(snapshot)
            } else {
                snapshot
            }
        }

        internal fun clearFix(snapshot: GnssTelemetry): GnssTelemetry = snapshot.copy(
            hasFix = false,
            accuracyMeters = null,
            altitudeMeters = null,
            bearingDeg = null,
            gpsSpeedKmh = null,
        )
    }
}

private fun readGnssSystemProperty(key: String): String? = runCatching {
    val clazz = Class.forName("android.os.SystemProperties")
    val value = clazz.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String
    value?.trim()?.takeIf { it.isNotEmpty() }
}.getOrNull()
