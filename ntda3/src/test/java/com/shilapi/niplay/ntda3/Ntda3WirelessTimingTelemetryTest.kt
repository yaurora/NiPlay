package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.LocalMfiAssetsMissingException
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessBringupTimings
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3WirelessTimingTelemetryTest {

    private val ms = 1_000_000L
    private fun context(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun startSeedsBtGateSessionInitAndVendorSeamsIntoControllerAndForwardsSummary() {
        val clock = AtomicLong(10_000L * ms)
        val diagnostics = mutableListOf<String>()
        val capturedSeed = AtomicReference<WirelessBringupTimings.PreStartSeed?>()
        val capturedVendorSeamsNanos = AtomicReference<Long?>()
        val capturedListener = AtomicReference<AirPlaySessionListener?>()
        val controller = mock(CarPlayController::class.java) { invocation ->
            when (invocation.method.name) {
                "seedNextWirelessAttempt" -> {
                    capturedSeed.set(invocation.getArgument(0))
                    null
                }
                "recordWirelessVendorSeamsReady" -> {
                    capturedVendorSeamsNanos.set(invocation.getArgument(0))
                    null
                }
                else -> RETURNS_DEFAULTS.answer(invocation)
            }
        }

        val origin = clock.get()
        clock.addAndGet(180L * ms)
        val btGateAt = clock.get()

        val tempIdentityDir = File(System.getProperty("java.io.tmpdir"), "niplay-timing-id-${System.nanoTime()}").apply {
            mkdirs()
        }
        try {
            val session = Ntda3CarPlaySession(
                context = context(),
                onStatus = {},
                onFirstFrame = {},
                installIdentity = {
                    clock.addAndGet(50L * ms)
                    tempIdentityDir
                },
                sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
                onTransportDiagnostic = diagnostics::add,
                controllerFactory = { _, _, _, _, listener, _, _ ->
                    capturedListener.set(listener)
                    controller
                },
                routeNanoTime = clock::get,
                vendorSeams = Ntda3VendorSeams(
                    hsaeLoader = {
                        clock.addAndGet(90L * ms)
                        throw IllegalStateException("no hsae on host")
                    },
                ),
            )
            try {
                session.start(
                    widthPixels = 1280,
                    heightPixels = 720,
                    transport = CarPlayTransport.WIRELESS,
                    hotspotMode = WirelessHotspotMode.WIFI_P2P,
                    wirelessTimingSeed = WirelessBringupTimings.PreStartSeed(
                        originNanos = origin,
                        stages = mapOf(WirelessBringupTimings.Stage.BT_GATE to btGateAt),
                    ),
                )

                val seed = capturedSeed.get()
                requireNotNull(seed) { "Expected CarPlayController.seedNextWirelessAttempt to be called" }
                assertEquals(origin, seed.originNanos)
                assertEquals(btGateAt, seed.stages[WirelessBringupTimings.Stage.BT_GATE])
                assertNotNull(seed.stages[WirelessBringupTimings.Stage.SESSION_INIT])
                assertTrue("Async vendor seams should complete promptly", session.awaitVendorSeamsForTest(3_000L))
                val vendorSeamsAt = capturedVendorSeamsNanos.get()
                requireNotNull(vendorSeamsAt) { "Expected CarPlayController.recordWirelessVendorSeamsReady to be called" }
                assertTrue(
                    vendorSeamsAt >= seed.stages[WirelessBringupTimings.Stage.SESSION_INIT]!!,
                )

                val line = "WIRELESS_TIMING gen=1 outcome=active totalMs=1800 lastStage=wireless_active " +
                    "stages=[bt_gate=180(+180),session_init=230(+50),vendor_seams=320(+90),wireless_active=1800(+1480)]"
                capturedListener.get()!!.onDebugLog(line)

                assertTrue(diagnostics.contains(line))
                assertEquals(line, session.latestWirelessTimingSummary())
            } finally {
                session.close()
            }
        } finally {
            tempIdentityDir.deleteRecursively()
        }
    }

    @Test
    fun preControllerMfiFailureEmitsFailedWirelessTimingSummaryWithBlockedAtSessionInit() {
        val clock = AtomicLong(20_000L * ms)
        val diagnostics = mutableListOf<String>()
        val origin = clock.get()
        clock.addAndGet(110L * ms)
        val btGateAt = clock.get()

        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = {
                clock.addAndGet(25L * ms)
                throw LocalMfiAssetsMissingException()
            },
            onTransportDiagnostic = diagnostics::add,
            routeNanoTime = clock::get,
        )

        session.start(
            widthPixels = 1280,
            heightPixels = 720,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            wirelessTimingSeed = WirelessBringupTimings.PreStartSeed(
                originNanos = origin,
                stages = mapOf(WirelessBringupTimings.Stage.BT_GATE to btGateAt),
            ),
        )

        val summary = diagnostics.firstOrNull { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
        requireNotNull(summary) { "Expected pre-controller WIRELESS_TIMING failure line in $diagnostics" }
        assertTrue(summary, summary.contains("outcome=failed"))
        assertTrue(summary, summary.contains("blockedAt=session_init"))
        assertTrue(summary, summary.contains("cause=mfi_identity_missing"))
        assertTrue(summary, summary.contains("bt_gate=110(+110)"))
        assertTrue(summary, summary.contains("totalMs=135"))
        assertEquals(summary, session.latestWirelessTimingSummary())
    }

    @Test
    fun anwSocketClientNotifiesSlotsClearedListenerWhenReclaimingOrphanedSlots() {
        val client = AnwSocketClient(
            context = context(),
            mode = AnwBluetoothMode.CLIENT,
            onStatus = {},
            bindTimeoutMillis = 10L,
        )
        val invocations = AtomicInteger(0)
        client.setSlotsClearedListener { invocations.incrementAndGet() }

        val method = AnwSocketClient::class.java.getDeclaredMethod(
            "clearOrphanedCarPlaySocketSlots",
            String::class.java,
            UUID::class.java,
        ).apply { isAccessible = true }
        method.invoke(client, "11:22:33:44:55:66", UUID.fromString("00000000-deca-fade-deca-deafdecacafe"))

        assertEquals(1, invocations.get())
    }

    @Test
    fun diagnosticExportPreservesWirelessTimingSectionAndRedactsUnsafeStrings() {
        val timingLine = "WIRELESS_TIMING gen=1 outcome=active totalMs=2400 lastStage=wireless_active " +
            "stages=[bt_gate=120(+120),session_init=160(+40),vendor_seams=250(+90),hotspot_ready=900(+650)," +
            "vpn_attached=940(+40),anw_slots_cleared=1100(+160),rfcomm_ready=1450(+350),iap2_wifi_sent=1650(+200)," +
            "bonjour_ready=1720(+70),iap2_start_sent=1780(+60),airplay_active=2100(+320),video_first_frame=2260(+160)," +
            "audio_first_pcm=2330(+70),wireless_active=2400(+70)]"

        assertEquals(timingLine, Ntda3DiagnosticExport.redact(timingLine))

        val report = Ntda3DiagnosticExport.formatReport(
            context = context(),
            status = CarPlayStatus.WirelessActive,
            sessionActive = true,
            reachedStage = 3,
            firstFrame = "2260 ms",
            transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.WIFI_P2P,
            rawLines = listOf(timingLine, "ssid=SecretNetwork passphrase=hunter2"),
            nowMillis = 1_700_000_000_000L,
            wirelessTimingSummary = timingLine,
        )

        assertTrue(report.contains("[Wireless Timing]\n$timingLine"))
        assertFalse(report.contains("SecretNetwork"))
        assertFalse(report.contains("hunter2"))

        // If an unsafe string somehow enters wirelessTimingSummary, the exporter still redacts it.
        val unsafeReport = Ntda3DiagnosticExport.formatReport(
            context = context(),
            status = CarPlayStatus.Failed("failed"),
            sessionActive = false,
            reachedStage = 0,
            firstFrame = null,
            transport = CarPlayTransport.WIRELESS,
            wirelessMode = WirelessHotspotMode.WIFI_P2P,
            rawLines = emptyList(),
            wirelessTimingSummary = "WIRELESS_TIMING cause=passphrase=secret",
        )
        assertTrue(unsafeReport.contains("[Wireless Timing]\n[redacted]"))
        assertFalse(unsafeReport.contains("secret"))
    }

    @Test
    fun controllerStartExceptionAfterVendorSeamsEmitsSingleFailureSummaryWithPostVendorBlockedStage() {
        val clock = AtomicLong(30_000L * ms)
        val diagnostics = mutableListOf<String>()
        val controller = mock(CarPlayController::class.java) { invocation ->
            when (invocation.method.name) {
                "start" -> {
                    clock.addAndGet(40L * ms)
                    throw IllegalStateException("start failed")
                }
                else -> RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val tempIdentityDir = File(System.getProperty("java.io.tmpdir"), "niplay-timing-fail-${System.nanoTime()}").apply {
            mkdirs()
        }
        try {
            val session = Ntda3CarPlaySession(
                context = context(),
                onStatus = {},
                onFirstFrame = {},
                installIdentity = {
                    clock.addAndGet(30L * ms)
                    tempIdentityDir
                },
                sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
                onTransportDiagnostic = diagnostics::add,
                controllerFactory = { _, _, _, _, _, _, _ -> controller },
                routeNanoTime = clock::get,
                vendorSeams = Ntda3VendorSeams(
                    hsaeLoader = {
                        clock.addAndGet(50L * ms)
                        throw IllegalStateException("no hsae on host")
                    },
                ),
            )
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )

            val summaries = diagnostics.filter { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            assertEquals("Expected exactly one timing summary: $summaries", 1, summaries.size)
            assertTrue(summaries[0], summaries[0].contains("outcome=failed"))
            assertTrue(summaries[0], summaries[0].contains("blockedAt=bt_gate"))
            assertTrue(summaries[0], summaries[0].contains("lastStage=session_init"))
            assertTrue(summaries[0], summaries[0].contains("cause=IllegalStateException"))
            assertEquals(summaries[0], session.latestWirelessTimingSummary())
        } finally {
            tempIdentityDir.deleteRecursively()
        }
    }
}
