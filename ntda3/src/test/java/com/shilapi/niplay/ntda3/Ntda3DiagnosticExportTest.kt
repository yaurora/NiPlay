package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class Ntda3DiagnosticExportTest {
    @Test
    fun redactorStripsSecretsNetworkIdentifiersMacsAndRawTraces() {
        assertNull(Ntda3DiagnosticExport.redact("TRACE RTSP SETUP body=..."))
        assertNull(Ntda3DiagnosticExport.redact("PHONE connected peer=MyPhone"))
        assertNull(Ntda3DiagnosticExport.redact("ssid=HomeWifi passphrase=secret"))
        assertNull(Ntda3DiagnosticExport.redact("phoneName=Yang-iPhone"))

        val redacted = Ntda3DiagnosticExport.redact(
            "Peer aa:bb:cc:dd:ee:ff bound 192.168.43.1 and fe80::1234%wlan0 id=0123456789abcdef0123456789abcdef",
        )
        requireNotNull(redacted)
        assertFalse(redacted.contains("aa:bb:cc:dd:ee:ff"))
        assertFalse(redacted.contains("192.168.43.1"))
        assertFalse(redacted.contains("fe80::1234"))
        assertFalse(redacted.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(redacted.contains("[address]"))
        assertTrue(redacted.contains("[ip]"))
        assertTrue(redacted.contains("[identifier]"))
    }

    @Test
    fun saveReportPrunesOldestAndKeepsMaximumEightReports() {
        val context = RuntimeEnvironment.getApplication()
        val tempDir = File(
            System.getProperty("java.io.tmpdir"),
            "niplay-diag-test-${System.nanoTime()}",
        ).apply { mkdirs() }
        try {
            val report = Ntda3DiagnosticExport.formatReport(
                context = context,
                status = CarPlayStatus.Pairing,
                sessionActive = false,
                reachedStage = 1,
                firstFrame = null,
                transport = CarPlayTransport.WIRELESS,
                wirelessMode = WirelessHotspotMode.WIFI_P2P,
                rawLines = listOf(
                    "Session connecting 192.168.49.1",
                    "TRACE secret payload=deadbeef",
                    "passphrase=hunter2",
                ),
                nowMillis = 1_700_000_000_000L,
            )
            assertTrue(report.contains("NiPlay Diagnostic Report"))
            assertTrue(report.contains("build=${BuildConfig.GIT_BUILD_STAMP}"))
            assertTrue(report.contains("[ip]"))
            assertFalse(report.contains("deadbeef"))
            assertFalse(report.contains("hunter2"))

            repeat(10) { index ->
                Ntda3DiagnosticExport.saveReport(
                    context = context,
                    content = "$report\n#run=$index",
                    dirOverride = tempDir,
                    nowMillis = 1_700_000_000_000L + index * 1000L,
                )
            }
            val saved = tempDir.listFiles()?.sortedBy(File::getName).orEmpty()
            assertEquals(8, saved.size)
            assertTrue(saved.first().readText().contains("#run=2"))
            assertTrue(saved.last().readText().contains("#run=9"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
