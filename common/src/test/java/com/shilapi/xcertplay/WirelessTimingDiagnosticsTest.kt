package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.orchestration.WirelessBringupTimings
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WirelessTimingDiagnosticsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val ms = 1_000_000L

    @Before
    fun reset() {
        app.getSharedPreferences("diplay_startup_diagnostics", Context.MODE_PRIVATE).edit().clear().commit()
        CarPlayBackgroundSession.clear()
    }

    @Test
    fun allStageTimingSummariesSurviveDiagnosticRedactorAndSessionLogFileVerbatim() {
        val clock = AtomicLong(1_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        timings.beginGeneration(1)
        WirelessBringupTimings.Stage.entries.filter { it != WirelessBringupTimings.Stage.WIRELESS_ACTIVE }.forEach { stage ->
            clock.addAndGet(50L * ms)
            timings.recordStage(1, stage)
        }
        clock.addAndGet(50L * ms)
        val activeLine = timings.finishActive(1)!!.formatSummaryLine()

        timings.beginGeneration(2)
        clock.addAndGet(200L * ms)
        timings.recordStage(2, WirelessBringupTimings.Stage.HOTSPOT_READY)
        timings.markInFlight(2, WirelessBringupTimings.Stage.RFCOMM_READY)
        clock.addAndGet(400L * ms)
        val failedLine = timings.finishFailure(
            generation = 2,
            outcome = WirelessBringupTimings.Outcome.TIMED_OUT,
            reason = "FIRST_TCP_TIMEOUT",
        )!!.formatSummaryLine()

        val sanitizedSecretLine = WirelessBringupTimings.formatOneShotFailure(
            originNanos = 100L * ms,
            endNanos = 250L * ms,
            blockedAt = WirelessBringupTimings.Stage.BT_GATE,
            reason = "ssid=HomeWifi passphrase=secret 192.168.49.1 aa:bb:cc:dd:ee:ff",
        )
        val sanitizedP2pLine = WirelessBringupTimings.formatOneShotFailure(
            originNanos = 100L * ms,
            endNanos = 250L * ms,
            blockedAt = WirelessBringupTimings.Stage.HOTSPOT_READY,
            reason = "DIRECT-xy-CarPlay",
        )

        val folder = Files.createTempDirectory("diplay-wireless-timing").toFile()
        try {
            val file = folder.resolve("diplay.log")
            SessionLogFile(file).use { log ->
                log.reset("started")
                for (line in listOf(activeLine, failedLine, sanitizedSecretLine, sanitizedP2pLine)) {
                    assertTrue("Must fit export cap: ${line.length}", line.length < 700)
                    assertEquals(line, DiagnosticRedactor.redact(line))
                    log.append(line)
                }
                assertTrue(log.awaitIdle(2_000))
            }
            val saved = file.readText()
            assertTrue(saved.contains(activeLine))
            assertTrue(saved.contains(failedLine))
            assertTrue(saved.contains(sanitizedSecretLine))
            assertTrue(saved.contains(sanitizedP2pLine))
            assertFalse(saved.contains("HomeWifi"))
            assertFalse(saved.contains("secret"))
            assertFalse(saved.contains("DIRECT-xy-CarPlay"))
            val redactedP2p = DiagnosticRedactor.redact("hotspot group=DIRECT-xy-CarPlay ready")
            assertNotNull(redactedP2p)
            assertFalse(redactedP2p!!.contains("DIRECT-xy-CarPlay"))
            assertTrue(redactedP2p.contains("[wifi-direct-ssid]"))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun startupDiagnosticSnapshotPersistsWirelessTimingWithoutBreakingSingleLineBootReport() {
        assertEquals(
            "Wireless bring-up timing: none recorded yet.",
            StartupDiagnosticSnapshot.wirelessTimingReport(app),
        )

        val timingLine = "WIRELESS_TIMING gen=1 outcome=active totalMs=1850 lastStage=wireless_active " +
            "stages=[bt_gate=60(+60),hotspot_ready=700(+640),vpn_attached=740(+40)," +
            "rfcomm_ready=1100(+360),iap2_wifi_sent=1260(+160),bonjour_ready=1310(+50)," +
            "iap2_start_sent=1360(+50),airplay_active=1600(+240),video_first_frame=1740(+140)," +
            "audio_first_pcm=1790(+50),wireless_active=1850(+60)]"

        StartupDiagnosticSnapshot.recordWirelessTiming(app, timingLine)
        assertEquals(timingLine, StartupDiagnosticSnapshot.wirelessTimingReport(app))
        assertNotNull(DiagnosticRedactor.redact(StartupDiagnosticSnapshot.wirelessTimingReport(app)))

        // Boot diagnostic report stays single-line and untouched.
        assertNotNull(DiagnosticRedactor.redact(StartupDiagnosticSnapshot.report(app)))

        // Secret-bearing or non-prefixed lines are rejected and do not overwrite valid timing.
        StartupDiagnosticSnapshot.recordWirelessTiming(app, "WIRELESS_TIMING gen=2 passphrase=secret")
        StartupDiagnosticSnapshot.recordWirelessTiming(app, "random non-timing line")
        assertEquals(timingLine, StartupDiagnosticSnapshot.wirelessTimingReport(app))

        // Live in-progress summary takes precedence when provided and valid.
        val liveLine = "WIRELESS_TIMING gen=2 outcome=in_progress totalMs=420 lastStage=hotspot_ready " +
            "blockedAt=rfcomm_ready stages=[hotspot_ready=300(+300)]"
        assertEquals(liveLine, StartupDiagnosticSnapshot.wirelessTimingReport(app, liveSummary = liveLine))
    }

    @Test
    fun diPlayDiagnosticReportIncludesWirelessBringupTimingSummary() {
        val timingLine = "WIRELESS_TIMING gen=3 outcome=failed totalMs=5100 lastStage=iap2_start_sent " +
            "blockedAt=airplay_active cause=FIRST_TCP_TIMEOUT " +
            "stages=[hotspot_ready=600(+600),rfcomm_ready=1200(+600),iap2_start_sent=1600(+400)]"
        StartupDiagnosticSnapshot.recordWirelessTiming(app, timingLine)

        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).setup().get()
        val report = ReflectionHelpers.callInstanceMethod<String>(
            activity,
            "diagnosticReportText",
            ReflectionHelpers.ClassParameter.from(Context::class.java, app),
        )

        assertTrue(report.contains("--- Last wireless CarPlay bring-up stage timings ---"))
        assertTrue(report.contains(timingLine))
    }

    @Test
    fun carPlayHostActivityPersistsWirelessTimingToSnapshotAndLogEvenWhenMenuOpen() {
        val folder = Files.createTempDirectory("diplay-host-timing").toFile()
        val hostActivity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        val logFile = folder.resolve("diplay.log")
        val sessionLog = SessionLogFile(logFile)
        try {
            ReflectionHelpers.setField(hostActivity, "sessionLog", sessionLog)
            ReflectionHelpers.setField(hostActivity, "menuOpen", true)
            val listener = ReflectionHelpers.callInstanceMethod<com.shilapi.xcertplay.airplay.AirPlaySessionListener>(
                hostActivity,
                "createSessionListener",
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            )
            val timingLine = "WIRELESS_TIMING gen=4 outcome=active totalMs=1620 lastStage=wireless_active " +
                "stages=[bt_gate=80(+80),hotspot_ready=600(+520),wireless_active=1620(+1020)]"

            listener.onDebugLog(timingLine)
            assertTrue(AsyncDiagnosticLog.awaitIdle(2_000))
            assertEquals(timingLine, StartupDiagnosticSnapshot.wirelessTimingReport(app))
            assertTrue(logFile.readText().contains(timingLine))

            // Unsafe secret-bearing timing lines must not overwrite snapshot or enter logs.
            listener.onDebugLog("WIRELESS_TIMING gen=5 passphrase=secret DIRECT-xy-CarPlay")
            assertTrue(sessionLog.awaitIdle(2_000))
            assertEquals(timingLine, StartupDiagnosticSnapshot.wirelessTimingReport(app))
            assertFalse(logFile.readText().contains("secret"))
            assertFalse(logFile.readText().contains("DIRECT-xy-CarPlay"))

            // Bare Wi-Fi Direct SSIDs without ssid= key are masked by DiagnosticRedactor.
            val masked = DiagnosticRedactor.redact("p2p group DIRECT-xy-CarPlay active")
            assertEquals("p2p group [wifi-direct-ssid] active", masked)
        } finally {
            sessionLog.close()
            (ReflectionHelpers.getField<java.util.concurrent.ExecutorService>(hostActivity, "airPlayCommandExecutor"))
                .shutdownNow()
            (ReflectionHelpers.getField<java.util.concurrent.ExecutorService>(hostActivity, "teardownExecutor"))
                .shutdownNow()
            folder.deleteRecursively()
        }
    }
}
