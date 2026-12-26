package com.shilapi.niplay.ntda3

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketSm03HsaeMicrophoneGateTest {
    @Test
    fun slowPathRejectsAdmissionWhenRestoreStartsOrGenerationChangesDuringAcquire() {
        val diag = mutableListOf<String>()
        val statusChecks = AtomicInteger(0)
        val mutated = AtomicBoolean(false)
        lateinit var gate: HsaeMicrophoneGate
        var now = 0L
        gate = HsaeMicrophoneGate(
            classLoader = TicketSm03HsaeMicrophoneGateTest::class.java.classLoader!!,
            onDiagnostic = { diag += it },
            voiceBinderPublished = { false },
            readCaptureStatus = {
                if (statusChecks.incrementAndGet() == 2 && mutated.compareAndSet(false, true)) {
                    // Simulate restore starting / advancing generation concurrently while slow-path checks ALSA.
                    val lock = HsaeMicrophoneGate::class.java.getDeclaredField("lock")
                        .apply { isAccessible = true }.get(gate)!!
                    val restoreInFlight = HsaeMicrophoneGate::class.java.getDeclaredField("restoreInFlight")
                        .apply { isAccessible = true }
                    val restoreGen = HsaeMicrophoneGate::class.java.getDeclaredField("restoreGeneration")
                        .apply { isAccessible = true }
                    synchronized(lock) {
                        restoreInFlight.setBoolean(gate, true)
                        restoreGen.setLong(gate, restoreGen.getLong(gate) + 1L)
                    }
                }
                "closed\n"
            },
            nowMillis = { now },
            sleepMillis = { ms -> now += ms },
            customRunAsync = { /* skip async executor */ },
        )
        try {
            assertFalse(
                "slow-path must reject admission when restoreInFlight flips true mid-acquire",
                gate.acquire("100:telephony"),
            )
            assertTrue("expected raced diagnostic, got $diag", diag.any { it.contains("raced with restore") })
        } finally {
            gate.close()
        }
    }

    @Test
    fun slowPathRejectsAdmissionWhenGenerationAdvancesEvenWithoutRestoreInFlight() {
        val statusChecks = AtomicInteger(0)
        lateinit var gate: HsaeMicrophoneGate
        var now = 0L
        gate = HsaeMicrophoneGate(
            classLoader = TicketSm03HsaeMicrophoneGateTest::class.java.classLoader!!,
            onDiagnostic = {},
            voiceBinderPublished = { false },
            readCaptureStatus = {
                if (statusChecks.incrementAndGet() == 2) {
                    val lock = HsaeMicrophoneGate::class.java.getDeclaredField("lock")
                        .apply { isAccessible = true }.get(gate)!!
                    val restoreGen = HsaeMicrophoneGate::class.java.getDeclaredField("restoreGeneration")
                        .apply { isAccessible = true }
                    synchronized(lock) {
                        restoreGen.setLong(gate, restoreGen.getLong(gate) + 1L)
                    }
                }
                "closed\n"
            },
            nowMillis = { now },
            sleepMillis = { ms -> now += ms },
            customRunAsync = { /* skip async executor */ },
        )
        try {
            assertFalse(gate.acquire("100:speechrecognition"))
        } finally {
            gate.close()
        }
    }
}
