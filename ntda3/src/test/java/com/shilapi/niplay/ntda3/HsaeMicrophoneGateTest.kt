package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HsaeMicrophoneGateTest {

    private class GateHarness(
        var binderPublished: Boolean = true,
        var currentStatus: String? = RUNNING_STATUS,
        val diagnostics: MutableList<String> = mutableListOf(),
        val asyncQueue: MutableList<() -> Unit> = mutableListOf(),
    ) {
        companion object {
            const val RUNNING_STATUS = "state: RUNNING\nowner_pid   : 1273\nhw_ptr      : 8031744"
            const val CLOSED_STATUS = "closed"
        }

        var clockMillis = 1_000L
        var wakeRunning = true
        var stopWakeCalls = 0
        var stopVrCalls = 0
        var restartWakeCalls = 0
        var stopWakeSucceeds = true
        var closeAfterStopWakePolls: Int? = null
        var requireStopVrBeforeClosing = false

        fun advanceAndPoll(@Suppress("UNUSED_PARAMETER") ms: Long) {
            clockMillis += ms
            if (requireStopVrBeforeClosing && stopVrCalls == 0) return
            closeAfterStopWakePolls?.let { remaining ->
                if (remaining <= 1) {
                    currentStatus = CLOSED_STATUS
                    closeAfterStopWakePolls = null
                } else {
                    closeAfterStopWakePolls = remaining - 1
                }
            }
        }
    }

    private fun newGate(harness: GateHarness, useAsyncQueue: Boolean = true): HsaeMicrophoneGate =
        object : HsaeMicrophoneGate(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = harness.diagnostics::add,
            voiceBinderPublished = { harness.binderPublished },
            readCaptureStatus = { harness.currentStatus },
            nowMillis = { harness.clockMillis },
            sleepMillis = harness::advanceAndPoll,
            customRunAsync = if (useAsyncQueue) ({ task -> harness.asyncQueue += task }) else null,
        ) {
            override fun stopWakeRecord(): Boolean {
                harness.stopWakeCalls++
                if (harness.stopWakeSucceeds) {
                    harness.wakeRunning = false
                    if (harness.requireStopVrBeforeClosing && harness.stopVrCalls > 0) {
                        harness.currentStatus = GateHarness.CLOSED_STATUS
                    }
                }
                return harness.stopWakeSucceeds
            }

            override fun stopVr(): Boolean {
                harness.stopVrCalls++
                return true
            }

            override fun reStartWakeRecord(): Boolean {
                harness.restartWakeCalls++
                harness.wakeRunning = true
                return true
            }

            override fun isWakeUpStarted(): Boolean = harness.wakeRunning
        }

    @Test
    fun acquireStopsVendorWakeRecordAndConfirmsAlsaCaptureClosedBeforeAdmitting() {
        val harness = GateHarness().apply {
            // Simulate CRecord::stop()'s ~200 ms synchronous pcm_close after stopWakeRecord().
            closeAfterStopWakePolls = 4
        }
        val gate = newGate(harness)

        assertTrue(gate.acquire("100:telephony"))
        assertEquals(1, harness.stopWakeCalls)
        assertEquals(0, harness.stopVrCalls)
        assertEquals(0, harness.restartWakeCalls)
        assertTrue(harness.diagnostics.any { it.contains("Microphone gate acquired stream=100:telephony capture=closed") })

        gate.release("100:telephony")
        assertEquals(0, harness.restartWakeCalls)
        assertEquals(1, harness.asyncQueue.size)
        harness.asyncQueue.removeAt(0).invoke()
        assertEquals(1, harness.restartWakeCalls)
        assertTrue(harness.diagnostics.any { it.contains("Microphone gate released:100:telephony: reStartWakeRecord=true") })
    }

    @Test
    fun acquireEscalatesToStopVrAndRetriesWhenIflytekIsMidRecognition() {
        val harness = GateHarness().apply {
            requireStopVrBeforeClosing = true
        }
        val gate = newGate(harness)

        assertTrue(gate.acquire("100:telephony"))
        assertEquals(2, harness.stopWakeCalls)
        assertEquals(1, harness.stopVrCalls)
        assertEquals(0, harness.restartWakeCalls)
        assertTrue(harness.diagnostics.any { it.contains("Microphone gate escalating stream=100:telephony") })
        assertTrue(harness.diagnostics.any { it.contains("Microphone gate acquired stream=100:telephony") })
    }

    @Test
    fun acquireRefusesToOpenAudioRecordWhenCaptureStaysBusyAndRestoresStoppedWakeRecord() {
        val harness = GateHarness()
        val gate = newGate(harness)

        assertFalse(gate.acquire("100:telephony"))
        assertEquals(2, harness.stopWakeCalls)
        assertEquals(1, harness.stopVrCalls)
        assertTrue(
            harness.diagnostics.joinToString("\n"),
            harness.diagnostics.any { it.contains("Microphone gate blocked stream=100:telephony") && it.contains("owner_pid=1273") },
        )
        // Restores wake record so vendor speech isn't stranded if capture belonged to another process.
        assertEquals(1, harness.asyncQueue.size)
        harness.asyncQueue.removeAt(0).invoke()
        assertEquals(1, harness.restartWakeCalls)
    }

    @Test
    fun refcountsConcurrentStreamsAndCancelsStaleAsyncRestoreOnRapidReacquire() {
        val harness = GateHarness().apply {
            closeAfterStopWakePolls = 1
        }
        val gate = newGate(harness)

        assertTrue(gate.acquire("100:telephony"))
        assertEquals(1, harness.stopWakeCalls)

        // Second stream reuses the already-closed capture handle without re-invoking stopWakeRecord.
        assertTrue(gate.acquire("101:speechrecognition"))
        assertEquals(1, harness.stopWakeCalls)

        // Releasing the first stream does NOT restart wake record while the second is still held.
        gate.release("100:telephony")
        assertTrue(harness.asyncQueue.isEmpty())
        assertEquals(0, harness.restartWakeCalls)

        // Releasing the second stream queues an async reStartWakeRecord.
        gate.release("101:speechrecognition")
        assertEquals(1, harness.asyncQueue.size)

        // Rapid re-acquire before the async restore runs invalidates that stale restore.
        harness.closeAfterStopWakePolls = 1
        assertTrue(gate.acquire("100:telephony"))
        harness.asyncQueue.removeAt(0).invoke()
        assertEquals(0, harness.restartWakeCalls)

        // Final release restores cleanly.
        gate.release("100:telephony")
        assertEquals(1, harness.asyncQueue.size)
        harness.asyncQueue.removeAt(0).invoke()
        assertEquals(1, harness.restartWakeCalls)
    }

    @Test
    fun fallsBackToIsWakeUpStartedWhenProcfsIsUnreadableAndCloseRestoresHeldGate() {
        val harness = GateHarness(currentStatus = null)
        val gate = newGate(harness)

        assertTrue(gate.acquire("101:speechrecognition"))
        assertEquals(1, harness.stopWakeCalls)
        assertTrue(harness.diagnostics.any { it.contains("capture=unreadable") })

        gate.close()
        assertEquals(1, harness.asyncQueue.size)
        harness.asyncQueue.removeAt(0).invoke()
        assertEquals(1, harness.restartWakeCalls)
        assertFalse(gate.acquire("100:telephony"))
    }

    @Test
    fun reportsMissingVoiceBinderGracefullyWhenCaptureIsClosedAndAllowlistMatchesContract() {
        val harness = GateHarness(
            binderPublished = false,
            currentStatus = GateHarness.CLOSED_STATUS,
        )
        val gate = newGate(harness)

        assertTrue(gate.acquire("100:telephony"))
        assertEquals(0, harness.stopWakeCalls)
        gate.close()
        assertEquals(0, harness.restartWakeCalls)

        assertEquals(
            setOf("stopWakeRecord", "reStartWakeRecord", "isWakeUpStarted", "stopVR"),
            HsaeMicrophoneGate.TOUCHED_VENDOR_METHODS,
        )
    }

    @Test
    fun acquireWaitsUntilInFlightRestartWakeRecordFinishesBeforeStoppingWake() {
        val restartEntered = CountDownLatch(1)
        val allowRestartFinish = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        var currentStatus: String? = GateHarness.RUNNING_STATUS
        var stopWakeCalls = 0
        val gate = object : HsaeMicrophoneGate(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = {},
            voiceBinderPublished = { true },
            readCaptureStatus = { currentStatus },
            nowMillis = { System.nanoTime() / 1_000_000L },
            sleepMillis = Thread::sleep,
            customRunAsync = { task ->
                Thread(task, "test-mic-restore").apply { isDaemon = true }.start()
            },
        ) {
            override fun stopWakeRecord(): Boolean {
                stopWakeCalls++
                events += "stopWake:$stopWakeCalls"
                currentStatus = GateHarness.CLOSED_STATUS
                return true
            }

            override fun stopVr(): Boolean = true

            override fun reStartWakeRecord(): Boolean {
                events += "restartStart"
                restartEntered.countDown()
                allowRestartFinish.await(2, TimeUnit.SECONDS)
                currentStatus = GateHarness.RUNNING_STATUS
                events += "restartEnd"
                return true
            }
        }

        assertTrue(gate.acquire("100:telephony"))
        assertEquals(1, stopWakeCalls)

        gate.release("100:telephony")
        assertTrue(restartEntered.await(2, TimeUnit.SECONDS))

        var reacquired = false
        val reacquireThread = Thread {
            reacquired = gate.acquire("101:speechrecognition")
        }
        reacquireThread.start()

        val waitDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
        while (reacquireThread.state != Thread.State.TIMED_WAITING &&
            System.nanoTime() < waitDeadline
        ) {
            Thread.sleep(5)
        }
        assertEquals(1, stopWakeCalls)

        allowRestartFinish.countDown()
        reacquireThread.join(2_000)
        assertFalse(reacquireThread.isAlive)
        assertTrue(reacquired)
        assertEquals(2, stopWakeCalls)

        val restartEndIndex = events.indexOf("restartEnd")
        val secondStopIndex = events.indexOf("stopWake:2")
        assertTrue("events=$events", restartEndIndex >= 0 && secondStopIndex > restartEndIndex)
        gate.close()
    }

    @Test
    fun acquireFailsClosedWhenRestoreStillInFlightAfterTimeout() {
        val restartEntered = CountDownLatch(1)
        val releaseRestart = CountDownLatch(1)
        var now = 0L
        var advanceClockOnWait = false
        var stopWakeCalls = 0
        val diagnostics = mutableListOf<String>()
        val gate = object : HsaeMicrophoneGate(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = diagnostics::add,
            voiceBinderPublished = { true },
            readCaptureStatus = { GateHarness.CLOSED_STATUS },
            nowMillis = {
                val current = now
                if (advanceClockOnWait) now += 1_000L
                current
            },
            sleepMillis = {},
            customRunAsync = { task ->
                Thread(task, "test-mic-hang").apply { isDaemon = true }.start()
            },
        ) {
            override fun stopWakeRecord(): Boolean {
                stopWakeCalls++
                return true
            }

            override fun stopVr(): Boolean = true

            override fun reStartWakeRecord(): Boolean {
                restartEntered.countDown()
                releaseRestart.await(5, TimeUnit.SECONDS)
                return true
            }
        }

        assertTrue(gate.acquire("100:telephony"))
        gate.release("100:telephony")
        assertTrue(restartEntered.await(2, TimeUnit.SECONDS))

        // Advance past RESTORE_WAIT_MILLIS so acquire exits wait while restoreInFlight == true.
        advanceClockOnWait = true
        assertFalse(gate.acquire("101:speechrecognition"))
        assertEquals(1, stopWakeCalls)
        assertTrue(diagnostics.any { it.contains("wake-record restore still in flight") })

        releaseRestart.countDown()
        gate.close()
    }

    @Test
    fun alreadyStoppedFastPathRechecksConcurrencyAndStopsWakeAgainIfRestoredMidRead() {
        var currentStatus: String? = GateHarness.CLOSED_STATUS
        var stopWakeCalls = 0
        var restartCalls = 0
        var gateRef: HsaeMicrophoneGate? = null
        var triggerConcurrentRelease = false

        val gate = object : HsaeMicrophoneGate(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = {},
            voiceBinderPublished = { true },
            readCaptureStatus = {
                val status = currentStatus
                if (triggerConcurrentRelease) {
                    triggerConcurrentRelease = false
                    gateRef?.release("100:telephony")
                }
                status
            },
            nowMillis = { System.nanoTime() / 1_000_000L },
            sleepMillis = Thread::sleep,
            customRunAsync = { task -> task() },
        ) {
            override fun stopWakeRecord(): Boolean {
                stopWakeCalls++
                currentStatus = GateHarness.CLOSED_STATUS
                return true
            }

            override fun stopVr(): Boolean = true

            override fun reStartWakeRecord(): Boolean {
                restartCalls++
                currentStatus = GateHarness.RUNNING_STATUS
                return true
            }
        }
        gateRef = gate

        assertTrue(gate.acquire("100:telephony"))
        assertEquals(1, stopWakeCalls)

        triggerConcurrentRelease = true
        assertTrue(gate.acquire("101:speechrecognition"))
        assertEquals(1, restartCalls)
        assertEquals(2, stopWakeCalls)
        gate.close()
    }
}
