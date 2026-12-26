package com.shilapi.niplay.ntda3

import android.os.StatFs
import java.io.File
import java.util.Locale

/**
 * Un-gated Linux 3.10.53 head-unit hardware, thermal, memory, storage, backlight, and RTC
 * telemetry snapshot. All missing/unreadable sysfs or procfs fields remain `null` (never fake 0).
 */
data class HeadUnitTelemetry(
    val cpuTempC: Float? = null,
    val cpuFreqMhz: Int? = null,
    val cpuGovernor: String? = null,
    val memUsedMb: Int? = null,
    val memTotalMb: Int? = null,
    val storageUsedMb: Int? = null,
    val storageTotalMb: Int? = null,
    val uptimeSeconds: Long? = null,
    val loadAvg1m: Float? = null,
    val backlightLevel: Int? = null,
    val backlightMax: Int? = null,
    val rtcEpochSeconds: Long? = null,
    val rtcDriftSeconds: Long? = null,
) {
    fun isEmpty(): Boolean =
        cpuTempC == null && cpuFreqMhz == null && cpuGovernor == null &&
            memUsedMb == null && memTotalMb == null &&
            storageUsedMb == null && storageTotalMb == null &&
            uptimeSeconds == null && loadAvg1m == null &&
            backlightLevel == null && backlightMax == null &&
            rtcEpochSeconds == null
}

/**
 * Reads safe, read-only Linux 3.10.53 procfs/sysfs hardware telemetry nodes without root or
 * vendor privileges. Note: Linux 3.10.53 `/proc/meminfo` predates `MemAvailable` (added in 3.14),
 * so free memory falls back to `MemFree + Buffers + Cached`.
 */
class Ntda3HeadUnitTelemetryReader(
    private val fileReader: (String) -> String? = ::defaultReadTelemetryFile,
    private val storageProvider: () -> Pair<Int, Int>? = ::defaultReadDataStorageMb,
    private val epochSecondsProvider: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    fun read(): HeadUnitTelemetry {
        val cpuTempC = parseThermalTempC(fileReader(PATH_THERMAL_TEMP))
        val cpuFreqMhz = parseCpuFreqMhz(fileReader(PATH_CPU_CUR_FREQ))
        val cpuGovernor = fileReader(PATH_CPU_GOVERNOR)?.trim()?.takeIf { it.isNotEmpty() }
        val (memUsedMb, memTotalMb) = parseMemInfoMb(fileReader(PATH_PROC_MEMINFO))
        val (storageUsedMb, storageTotalMb) = storageProvider() ?: (null to null)
        val uptimeSeconds = parseUptimeSeconds(fileReader(PATH_PROC_UPTIME))
        val loadAvg1m = parseLoadAvg1m(fileReader(PATH_PROC_LOADAVG))
        val (backlightLevel, backlightMax) = readBacklight()
        val rtcEpoch = parseRtcSinceEpoch(fileReader(PATH_RTC_EPOCH))
        val rtcDrift = rtcEpoch?.let { it - epochSecondsProvider() }

        return HeadUnitTelemetry(
            cpuTempC = cpuTempC,
            cpuFreqMhz = cpuFreqMhz,
            cpuGovernor = cpuGovernor,
            memUsedMb = memUsedMb,
            memTotalMb = memTotalMb,
            storageUsedMb = storageUsedMb,
            storageTotalMb = storageTotalMb,
            uptimeSeconds = uptimeSeconds,
            loadAvg1m = loadAvg1m,
            backlightLevel = backlightLevel,
            backlightMax = backlightMax,
            rtcEpochSeconds = rtcEpoch,
            rtcDriftSeconds = rtcDrift,
        )
    }

    private fun readBacklight(): Pair<Int?, Int?> {
        for ((curPath, maxPath) in BACKLIGHT_PATHS) {
            val cur = fileReader(curPath)?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
            val max = fileReader(maxPath)?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            if (cur != null || max != null) return cur to max
        }
        return null to null
    }

    companion object {
        internal const val PATH_THERMAL_TEMP = "/sys/class/thermal/thermal_zone0/temp"
        internal const val PATH_CPU_CUR_FREQ = "/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq"
        internal const val PATH_CPU_GOVERNOR = "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor"
        internal const val PATH_PROC_MEMINFO = "/proc/meminfo"
        internal const val PATH_PROC_UPTIME = "/proc/uptime"
        internal const val PATH_PROC_LOADAVG = "/proc/loadavg"
        internal const val PATH_RTC_EPOCH = "/sys/class/rtc/rtc0/since_epoch"
        private val BACKLIGHT_PATHS = listOf(
            "/sys/class/backlight/pwm-backlight.0/brightness" to "/sys/class/backlight/pwm-backlight.0/max_brightness",
            "/sys/class/backlight/pwm-backlight/brightness" to "/sys/class/backlight/pwm-backlight/max_brightness",
        )
        private val WHITESPACE = Regex("\\s+")
        private val MEMINFO_LINE = Regex("^([A-Za-z0-9_()]+):\\s*(\\d+)(?:\\s+kB)?$")

        internal fun parseThermalTempC(raw: String?): Float? {
            val value = raw?.trim()?.toLongOrNull() ?: return null
            val celsius = if (value >= 1000L || value <= -1000L) value / 1000f else value.toFloat()
            return celsius.takeIf { it in -40f..150f }
        }

        internal fun parseCpuFreqMhz(raw: String?): Int? {
            val khz = raw?.trim()?.toLongOrNull() ?: return null
            if (khz <= 0L) return null
            return (khz / 1000L).toInt().takeIf { it > 0 }
        }

        internal fun parseMemInfoMb(raw: String?): Pair<Int?, Int?> {
            if (raw.isNullOrBlank()) return null to null
            var memTotalKb: Long? = null
            var memAvailableKb: Long? = null
            var memFreeKb: Long? = null
            var buffersKb: Long? = null
            var cachedKb: Long? = null
            for (line in raw.lineSequence()) {
                val match = MEMINFO_LINE.matchEntire(line.trim()) ?: continue
                val key = match.groupValues[1]
                val kb = match.groupValues[2].toLongOrNull() ?: continue
                when (key) {
                    "MemTotal" -> memTotalKb = kb
                    "MemAvailable" -> memAvailableKb = kb
                    "MemFree" -> memFreeKb = kb
                    "Buffers" -> buffersKb = kb
                    "Cached" -> cachedKb = kb
                }
            }
            val totalKb = memTotalKb?.takeIf { it > 0L } ?: return null to null
            // Linux 3.10.53 does not expose MemAvailable; approximate reclaimable free RAM safely.
            val availableKb = memAvailableKb
                ?: if (memFreeKb != null || buffersKb != null || cachedKb != null) {
                    (memFreeKb ?: 0L) + (buffersKb ?: 0L) + (cachedKb ?: 0L)
                } else {
                    return null to null
                }
            val clampedAvailableKb = availableKb.coerceIn(0L, totalKb)
            val usedMb = ((totalKb - clampedAvailableKb) / 1024L).toInt()
            val totalMb = (totalKb / 1024L).toInt()
            return usedMb to totalMb
        }

        internal fun parseUptimeSeconds(raw: String?): Long? {
            val first = raw?.trim()?.split(WHITESPACE)?.firstOrNull() ?: return null
            val seconds = first.toDoubleOrNull() ?: return null
            if (!seconds.isFinite() || seconds < 0.0) return null
            return seconds.toLong()
        }

        internal fun parseLoadAvg1m(raw: String?): Float? {
            val first = raw?.trim()?.split(WHITESPACE)?.firstOrNull() ?: return null
            val value = first.toFloatOrNull() ?: return null
            return value.takeIf { it.isFinite() && it >= 0f }
        }

        internal fun parseRtcSinceEpoch(raw: String?): Long? =
            raw?.trim()?.toLongOrNull()?.takeIf { it > 0L }

        internal fun formatUptime(seconds: Long?): String? {
            if (seconds == null || seconds < 0L) return null
            val hours = seconds / 3600L
            val minutes = (seconds % 3600L) / 60L
            return when {
                hours > 0L -> String.format(Locale.US, "%dh %02dm", hours, minutes)
                minutes > 0L -> String.format(Locale.US, "%dm %02ds", minutes, seconds % 60L)
                else -> String.format(Locale.US, "%ds", seconds)
            }
        }
    }
}

private fun defaultReadTelemetryFile(path: String): String? = runCatching {
    val file = File(path)
    if (!file.exists() || !file.canRead()) return null
    file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
}.getOrNull()

private fun defaultReadDataStorageMb(): Pair<Int, Int>? = runCatching {
    val stat = StatFs("/data")
    val totalBytes = stat.totalBytes
    val availBytes = stat.availableBytes
    if (totalBytes <= 0L) return null
    val clampedAvail = availBytes.coerceIn(0L, totalBytes)
    val usedMb = ((totalBytes - clampedAvail) / (1024L * 1024L)).toInt()
    val totalMb = (totalBytes / (1024L * 1024L)).toInt()
    usedMb to totalMb
}.getOrNull()
