package com.shilapi.xcertplay.orchestration

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessBringupTimingsTest {

    private val ms = 1_000_000L

    @Test
    fun fullWirelessBringupComputesCumulativeAndDeltaMillisAcrossAllStages() {
        val clock = AtomicLong(1_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)

        val origin = clock.get()
        clock.addAndGet(120L * ms)
        val btGateAt = clock.get()
        clock.addAndGet(30L * ms)
        val sessionInitAt = clock.get()
        clock.addAndGet(95L * ms)
        val vendorSeamsAt = clock.get()

        timings.seedNextAttempt(
            WirelessBringupTimings.PreStartSeed(
                originNanos = origin,
                stages = mapOf(
                    WirelessBringupTimings.Stage.BT_GATE to btGateAt,
                    WirelessBringupTimings.Stage.SESSION_INIT to sessionInitAt,
                    WirelessBringupTimings.Stage.VENDOR_SEAMS to vendorSeamsAt,
                ),
            ),
        )

        timings.beginGeneration(1)

        clock.addAndGet(405L * ms) // 650ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.HOTSPOT_READY))

        clock.addAndGet(50L * ms) // 700ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.VPN_ATTACHED))

        clock.addAndGet(180L * ms) // 880ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.ANW_SLOTS_CLEARED))

        // Bonjour runs in parallel and finishes BEFORE RFCOMM completes.
        clock.addAndGet(70L * ms) // 950ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.BONJOUR_READY))

        clock.addAndGet(250L * ms) // 1200ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.RFCOMM_READY))

        clock.addAndGet(200L * ms) // 1400ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.IAP2_WIFI_SENT))

        clock.addAndGet(100L * ms) // 1500ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.IAP2_START_SENT))

        clock.addAndGet(500L * ms) // 2000ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.AIRPLAY_ACTIVE))

        clock.addAndGet(260L * ms) // 2260ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.VIDEO_FIRST_FRAME))

        clock.addAndGet(90L * ms) // 2350ms total
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.AUDIO_FIRST_PCM))

        clock.addAndGet(150L * ms) // 2500ms total
        val snapshot = timings.finishActive(1)
        requireNotNull(snapshot)

        assertEquals(1, snapshot.generation)
        assertEquals(WirelessBringupTimings.Outcome.ACTIVE, snapshot.outcome)
        assertEquals(2500L, snapshot.totalMs)
        assertEquals(WirelessBringupTimings.Stage.WIRELESS_ACTIVE, snapshot.lastStage)
        assertNull(snapshot.blockedAt)
        assertNull(snapshot.cause)

        // Chronological order keeps BONJOUR_READY (950ms) ahead of RFCOMM_READY (1200ms).
        val expected = listOf(
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.BT_GATE, 120, 120),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.SESSION_INIT, 150, 30),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.VENDOR_SEAMS, 245, 95),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.HOTSPOT_READY, 650, 405),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.VPN_ATTACHED, 700, 50),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.ANW_SLOTS_CLEARED, 880, 180),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.BONJOUR_READY, 950, 70),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.RFCOMM_READY, 1200, 250),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.IAP2_WIFI_SENT, 1400, 200),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.IAP2_START_SENT, 1500, 100),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.AIRPLAY_ACTIVE, 2000, 500),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.VIDEO_FIRST_FRAME, 2260, 260),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.AUDIO_FIRST_PCM, 2350, 90),
            WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.WIRELESS_ACTIVE, 2500, 150),
        )
        assertEquals(expected, snapshot.stages)

        val line = snapshot.formatSummaryLine()
        assertTrue("Summary must fit redactor line limit: len=${line.length}", line.length < 700)
        assertEquals(
            "WIRELESS_TIMING gen=1 outcome=active totalMs=2500 lastStage=wireless_active " +
                "stages=[bt_gate=120(+120),session_init=150(+30),vendor_seams=245(+95)," +
                "hotspot_ready=650(+405),vpn_attached=700(+50),anw_slots_cleared=880(+180)," +
                "bonjour_ready=950(+70),rfcomm_ready=1200(+250),iap2_wifi_sent=1400(+200)," +
                "iap2_start_sent=1500(+100),airplay_active=2000(+500),video_first_frame=2260(+260)," +
                "audio_first_pcm=2350(+90),wireless_active=2500(+150)]",
            line,
        )

        // Second finishActive for same generation is idempotent (no duplicate emission).
        assertNull(timings.finishActive(1))
    }

    @Test
    fun failureTracksLastCompletedAndBlockedStageAndIsImmutableAgainstLaterTeardown() {
        val clock = AtomicLong(500L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        timings.beginGeneration(2)

        timings.markInFlight(2, WirelessBringupTimings.Stage.HOTSPOT_READY)
        clock.addAndGet(300L * ms)
        timings.recordStage(2, WirelessBringupTimings.Stage.HOTSPOT_READY)

        timings.markInFlight(2, WirelessBringupTimings.Stage.RFCOMM_READY)
        clock.addAndGet(15_000L * ms)
        val failed = timings.finishFailure(
            generation = 2,
            outcome = WirelessBringupTimings.Outcome.TIMED_OUT,
            reason = "rfcomm_timeout",
        )
        requireNotNull(failed)
        assertEquals(WirelessBringupTimings.Outcome.TIMED_OUT, failed.outcome)
        assertEquals(15_300L, failed.totalMs)
        assertEquals(WirelessBringupTimings.Stage.HOTSPOT_READY, failed.lastStage)
        assertEquals(WirelessBringupTimings.Stage.RFCOMM_READY, failed.blockedAt)
        assertEquals("rfcomm_timeout", failed.cause)
        assertEquals(
            "WIRELESS_TIMING gen=2 outcome=timeout totalMs=15300 lastStage=hotspot_ready " +
                "blockedAt=rfcomm_ready cause=rfcomm_timeout stages=[hotspot_ready=300(+300)]",
            failed.formatSummaryLine(),
        )

        // Subsequent teardown or late stage for the same generation must not overwrite or re-emit.
        clock.addAndGet(200L * ms)
        assertNull(timings.recordStage(2, WirelessBringupTimings.Stage.RFCOMM_READY))
        assertNull(
            timings.finishFailure(
                generation = 2,
                outcome = WirelessBringupTimings.Outcome.TEARDOWN,
                reason = "controller_closed",
            ),
        )
        assertEquals(failed, timings.latestTerminalSnapshot())
    }

    @Test
    fun newGenerationResetsOldTimestampsConsumesSeedOnceAndRejectsStaleGeneration() {
        val clock = AtomicLong(10_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)

        val gen1Origin = clock.get()
        clock.addAndGet(200L * ms)
        timings.seedNextAttempt(
            WirelessBringupTimings.PreStartSeed(
                originNanos = gen1Origin,
                stages = mapOf(WirelessBringupTimings.Stage.BT_GATE to clock.get()),
            ),
        )
        timings.beginGeneration(1)
        clock.addAndGet(400L * ms)
        timings.recordStage(1, WirelessBringupTimings.Stage.HOTSPOT_READY)

        // Switch to generation 2 (e.g. automatic reconnect without a fresh Stage 0 seed).
        clock.addAndGet(5_000L * ms) // 5s backoff between gen 1 and gen 2
        timings.beginGeneration(2)

        // Stale generation 1 callbacks must be ignored completely.
        clock.addAndGet(50L * ms)
        assertNull(timings.recordStage(1, WirelessBringupTimings.Stage.RFCOMM_READY))
        assertNull(timings.finishActive(1))
        assertNull(timings.finishFailure(1, WirelessBringupTimings.Outcome.FAILED, "stale"))

        // Generation 2 only contains its own stages, starting from 0ms at gen 2 start.
        clock.addAndGet(150L * ms) // 200ms into gen 2
        timings.recordStage(2, WirelessBringupTimings.Stage.HOTSPOT_READY)
        clock.addAndGet(100L * ms) // 300ms into gen 2
        val gen2 = timings.finishActive(2)
        requireNotNull(gen2)

        assertEquals(2, gen2.generation)
        assertEquals(300L, gen2.totalMs)
        assertEquals(
            listOf(
                WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.HOTSPOT_READY, 200, 200),
                WirelessBringupTimings.StageTiming(WirelessBringupTimings.Stage.WIRELESS_ACTIVE, 300, 100),
            ),
            gen2.stages,
        )
        assertFalse(gen2.formatSummaryLine().contains("bt_gate="))
    }

    @Test
    fun monotonicWrapAroundAndBackwardClockNeverProduceNegativeDurations() {
        // Start 5ms before Long.MAX_VALUE so nanoTime wraps to negative values.
        val clock = AtomicLong(Long.MAX_VALUE - 5L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        timings.beginGeneration(1)

        // Advance 12ms across Long.MAX_VALUE -> Long.MIN_VALUE wrap boundary.
        clock.set(Long.MAX_VALUE - 5L * ms + 12L * ms)
        timings.recordStage(1, WirelessBringupTimings.Stage.HOTSPOT_READY)

        // Simulate a broken/backwards test clock returning a timestamp before origin.
        val beforeOrigin = (Long.MAX_VALUE - 5L * ms) - 50L * ms
        timings.recordStage(1, WirelessBringupTimings.Stage.VPN_ATTACHED, atNanos = beforeOrigin)

        // Advance another 8ms (20ms total from origin).
        clock.set(Long.MAX_VALUE - 5L * ms + 20L * ms)
        val snapshot = timings.finishActive(1)
        requireNotNull(snapshot)

        assertEquals(20L, snapshot.totalMs)
        assertTrue(snapshot.stages.all { it.elapsedMs >= 0L && it.deltaMs >= 0L })
        assertEquals(0L, snapshot.stages.first { it.stage == WirelessBringupTimings.Stage.VPN_ATTACHED }.elapsedMs)
        assertEquals(12L, snapshot.stages.first { it.stage == WirelessBringupTimings.Stage.HOTSPOT_READY }.elapsedMs)
        assertEquals(20L, snapshot.stages.first { it.stage == WirelessBringupTimings.Stage.WIRELESS_ACTIVE }.elapsedMs)
    }

    @Test
    fun postActiveVideoAndAudioEmitEnrichedSummaryOnceAndFallbackCanPromoteToActive() {
        val clock = AtomicLong(100L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)
        timings.beginGeneration(3)

        clock.addAndGet(500L * ms)
        timings.recordStage(3, WirelessBringupTimings.Stage.AIRPLAY_ACTIVE)

        clock.addAndGet(300L * ms) // 800ms
        val fallback = timings.finishActive(3, fallback = true, reason = "handoff_fallback")
        requireNotNull(fallback)
        assertEquals(WirelessBringupTimings.Outcome.ACTIVE_FALLBACK, fallback.outcome)
        assertEquals("handoff_fallback", fallback.cause)
        assertEquals(800L, fallback.totalMs)

        // First video frame arrives after fallback active -> emits enriched summary once.
        clock.addAndGet(150L * ms) // 950ms
        val afterVideo = timings.recordStage(3, WirelessBringupTimings.Stage.VIDEO_FIRST_FRAME)
        requireNotNull(afterVideo)
        assertEquals(950L, afterVideo.totalMs)
        assertTrue(afterVideo.stages.any { it.stage == WirelessBringupTimings.Stage.VIDEO_FIRST_FRAME && it.elapsedMs == 950L })
        // Duplicate video frame is ignored.
        assertNull(timings.recordStage(3, WirelessBringupTimings.Stage.VIDEO_FIRST_FRAME))

        // First audio PCM arrives after video -> emits enriched summary once.
        clock.addAndGet(100L * ms) // 1050ms
        val afterAudio = timings.recordStage(3, WirelessBringupTimings.Stage.AUDIO_FIRST_PCM)
        requireNotNull(afterAudio)
        assertEquals(1050L, afterAudio.totalMs)
        assertTrue(afterAudio.stages.any { it.stage == WirelessBringupTimings.Stage.AUDIO_FIRST_PCM && it.elapsedMs == 1050L })

        // Tunnel finishes late and promotes fallback -> active.
        clock.addAndGet(200L * ms) // 1250ms
        val promoted = timings.finishActive(3, fallback = false)
        requireNotNull(promoted)
        assertEquals(WirelessBringupTimings.Outcome.ACTIVE, promoted.outcome)
        assertNull(promoted.cause)
        assertEquals(1250L, promoted.totalMs)

        // Closing after active does not overwrite the active outcome with teardown.
        assertNull(timings.finishFailure(3, WirelessBringupTimings.Outcome.TEARDOWN, "controller_closed"))
    }

    @Test
    fun causeSanitizationStripsSecretsIpsMacsIdentifiersAndNewlines() {
        val clock = AtomicLong(1_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = clock::get)

        val unsafeInputs = listOf(
            "InvalidSsidException",
            "passphrase_mismatch",
            "AuthTokenError",
            "MfiCertificateInvalid",
            "BadPairRecordError",
            "phoneName=Alice",
            "192.168.49.1_timeout",
            "aa:bb:cc:dd:ee:ff",
            "DIRECT-xy-CarPlay",
            "fe80::1234",
            "0123456789abcdef0123456789abcdef",
            "TRACE secret",
            "PHONE leak",
            "line1\nline2",
        )
        unsafeInputs.forEachIndexed { idx, raw ->
            val gen = idx + 1
            timings.beginGeneration(gen)
            val snap = timings.finishFailure(gen, WirelessBringupTimings.Outcome.FAILED, reason = raw)
            requireNotNull(snap)
            val line = snap.formatSummaryLine()
            assertFalse("Must not contain newline for $raw", line.contains('\n') || line.contains('\r'))
            assertFalse("Must not leak raw unsafe input $raw in $line", line.contains(raw))
            assertTrue("Expected sanitized cause=redacted for $raw, got $line", line.contains("cause=redacted"))
        }
    }

    @Test
    fun concurrentRecordingAndResetRemainsThreadSafe() {
        val clock = AtomicLong(1_000L * ms)
        val timings = WirelessBringupTimings(nanoTime = { clock.addAndGet(ms) })
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(20) { gen ->
                timings.beginGeneration(gen + 1)
                val startLatch = CountDownLatch(1)
                val doneLatch = CountDownLatch(4)
                val stages = WirelessBringupTimings.Stage.entries
                for (worker in 0 until 4) {
                    pool.execute {
                        try {
                            startLatch.await(2, TimeUnit.SECONDS)
                            for (i in worker until stages.size step 4) {
                                timings.markInFlight(gen + 1, stages[i])
                                timings.recordStage(gen + 1, stages[i])
                            }
                            timings.currentSnapshot()?.formatSummaryLine()
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                }
                startLatch.countDown()
                assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
                val snap = timings.finishActive(gen + 1)
                assertNotNull(snap)
                assertTrue(snap!!.stages.all { it.elapsedMs >= 0L && it.deltaMs >= 0L })
                assertEquals(
                    snap.stages.last().elapsedMs,
                    snap.stages.sumOf { it.deltaMs },
                )
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
