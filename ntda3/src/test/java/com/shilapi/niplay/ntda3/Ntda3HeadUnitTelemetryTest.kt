package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ntda3HeadUnitTelemetryTest {

    @Test
    fun parsesLinux310MemInfoWithoutMemAvailableAndWithMemAvailable() {
        val kernel310MemInfo = """
            MemTotal:        1024000 kB
            MemFree:          128000 kB
            Buffers:           64000 kB
            Cached:           320000 kB
        """.trimIndent()
        // Available = 128000 + 64000 + 320000 = 512000 kB -> used = 512000 kB = 500 MB, total = 1000 MB.
        assertEquals(500 to 1000, Ntda3HeadUnitTelemetryReader.parseMemInfoMb(kernel310MemInfo))

        val modernMemInfo = """
            MemTotal:        2048000 kB
            MemFree:          100000 kB
            MemAvailable:     512000 kB
            Buffers:           64000 kB
            Cached:           320000 kB
        """.trimIndent()
        // Prefers MemAvailable when present: used = (2048000 - 512000) / 1024 = 1500 MB.
        assertEquals(1500 to 2000, Ntda3HeadUnitTelemetryReader.parseMemInfoMb(modernMemInfo))

        assertEquals(null to null, Ntda3HeadUnitTelemetryReader.parseMemInfoMb("MemTotal: 0 kB\nMemFree: 100 kB"))
        assertEquals(null to null, Ntda3HeadUnitTelemetryReader.parseMemInfoMb("MemTotal: 1024000 kB"))
        assertEquals(null to null, Ntda3HeadUnitTelemetryReader.parseMemInfoMb(null))
    }

    @Test
    fun parsesThermalCpuUptimeLoadBacklightAndRtcWithFallback() {
        assertEquals(47.5f, Ntda3HeadUnitTelemetryReader.parseThermalTempC("47500\n"))
        assertEquals(42f, Ntda3HeadUnitTelemetryReader.parseThermalTempC("42"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseThermalTempC("250000"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseThermalTempC("-60000"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseThermalTempC("invalid"))

        assertEquals(996, Ntda3HeadUnitTelemetryReader.parseCpuFreqMhz("996000"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseCpuFreqMhz("0"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseCpuFreqMhz("-1"))

        assertEquals(3725L, Ntda3HeadUnitTelemetryReader.parseUptimeSeconds("3725.81 6120.44"))
        assertEquals("1h 02m", Ntda3HeadUnitTelemetryReader.formatUptime(3725L))
        assertEquals("2m 05s", Ntda3HeadUnitTelemetryReader.formatUptime(125L))
        assertEquals("45s", Ntda3HeadUnitTelemetryReader.formatUptime(45L))
        assertNull(Ntda3HeadUnitTelemetryReader.formatUptime(-1L))
        assertNull(Ntda3HeadUnitTelemetryReader.parseUptimeSeconds("-5.0 0.0"))

        assertEquals(1.42f, Ntda3HeadUnitTelemetryReader.parseLoadAvg1m("1.42 1.10 0.95 2/234 567"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseLoadAvg1m("-0.5 0.0 0.0"))

        assertEquals(1_700_000_010L, Ntda3HeadUnitTelemetryReader.parseRtcSinceEpoch("1700000010"))
        assertNull(Ntda3HeadUnitTelemetryReader.parseRtcSinceEpoch("0"))

        val files = mapOf(
            Ntda3HeadUnitTelemetryReader.PATH_THERMAL_TEMP to "51200",
            Ntda3HeadUnitTelemetryReader.PATH_CPU_CUR_FREQ to "792000",
            Ntda3HeadUnitTelemetryReader.PATH_CPU_GOVERNOR to "interactive",
            Ntda3HeadUnitTelemetryReader.PATH_PROC_MEMINFO to "MemTotal: 1024000 kB\nMemFree: 204800 kB\nBuffers: 0 kB\nCached: 307200 kB",
            Ntda3HeadUnitTelemetryReader.PATH_PROC_UPTIME to "7260.4 100.0",
            Ntda3HeadUnitTelemetryReader.PATH_PROC_LOADAVG to "0.88 0.72 0.65 1/120 888",
            "/sys/class/backlight/pwm-backlight/brightness" to "180",
            "/sys/class/backlight/pwm-backlight/max_brightness" to "255",
            Ntda3HeadUnitTelemetryReader.PATH_RTC_EPOCH to "1700000020",
        )
        val snap = Ntda3HeadUnitTelemetryReader(
            fileReader = files::get,
            storageProvider = { 1200 to 4096 },
            epochSecondsProvider = { 1700000000L },
        ).read()

        assertFalse(snap.isEmpty())
        assertEquals(51.2f, snap.cpuTempC)
        assertEquals(792, snap.cpuFreqMhz)
        assertEquals("interactive", snap.cpuGovernor)
        assertEquals(500, snap.memUsedMb)
        assertEquals(1000, snap.memTotalMb)
        assertEquals(1200, snap.storageUsedMb)
        assertEquals(4096, snap.storageTotalMb)
        assertEquals(7260L, snap.uptimeSeconds)
        assertEquals(0.88f, snap.loadAvg1m)
        assertEquals(180, snap.backlightLevel)
        assertEquals(255, snap.backlightMax)
        assertEquals(1700000020L, snap.rtcEpochSeconds)
        assertEquals(20L, snap.rtcDriftSeconds)
    }

    @Test
    fun allMissingNodesReturnEmptySnapshotWithoutFakeZeros() {
        val snap = Ntda3HeadUnitTelemetryReader(
            fileReader = { null },
            storageProvider = { null },
            epochSecondsProvider = { 1700000000L },
        ).read()

        assertTrue(snap.isEmpty())
        assertNull(snap.cpuTempC)
        assertNull(snap.cpuFreqMhz)
        assertNull(snap.memUsedMb)
        assertNull(snap.storageUsedMb)
        assertNull(snap.backlightLevel)
        assertNull(snap.rtcEpochSeconds)
    }
}
