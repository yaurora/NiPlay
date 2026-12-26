package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HsaeVoiceKeyHandoffTest {

    private class TestableVoiceKeyHandoff(
        onDiagnostic: (String) -> Unit,
        isCarPlayActive: () -> Boolean,
        onVoiceKeyPressed: () -> Unit,
        nowMillis: () -> Long,
        scheduleDelayed: (Long, () -> Unit) -> Unit = { _, _ -> },
    ) : HsaeVoiceKeyHandoff(
        classLoader = ClassLoader.getSystemClassLoader(),
        onDiagnostic = onDiagnostic,
        isCarPlayActive = isCarPlayActive,
        onVoiceKeyPressed = onVoiceKeyPressed,
        nowMillis = nowMillis,
        scheduleDelayed = scheduleDelayed,
    ) {
        var dismissCalls = 0
        override fun dismissVendorVr(): String {
            dismissCalls++
            return "stopVR"
        }
    }

    @Test
    fun reportsUnavailableLoudlyWhenVoiceBinderIsMissing() {
        val diagnostics = mutableListOf<String>()
        var triggers = 0
        val handoff = HsaeVoiceKeyHandoff(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
        )

        assertFalse(handoff.start())
        assertTrue(diagnostics.single().startsWith("Steering-wheel voice key handoff unavailable: "))
        assertEquals(0, triggers)
    }

    @Test
    fun leavesVendorVrAloneWhenCarPlayIsInactive() {
        val diagnostics = mutableListOf<String>()
        var triggers = 0
        val handoff = TestableVoiceKeyHandoff(
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { false },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { 1_000L },
        )

        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)

        assertEquals(0, handoff.dismissCalls)
        assertEquals(0, triggers)
        assertTrue(diagnostics.first().contains("carPlayActive=false"))
    }

    @Test
    fun dismissesVendorVrOnActiveWaitsForIdleBeforeCallbackAndDebounces() {
        val diagnostics = mutableListOf<String>()
        var triggers = 0
        var now = 1_000L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val handoff = TestableVoiceKeyHandoff(
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { now },
            scheduleDelayed = { delay, action -> scheduled += delay to action },
        )

        // onVrState(1) stops vendor VR immediately, but defers callback until VR settles to idle (2).
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(1, handoff.dismissCalls)
        assertEquals(0, triggers)
        assertTrue(diagnostics.any { it.contains("Vendor VR handoff: dismiss=stopVR") })
        assertEquals(listOf(HsaeVoiceKeyHandoff.SETTLE_FALLBACK_MILLIS), scheduled.map { it.first })

        // Repeated identical active state does not re-trigger.
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(1, handoff.dismissCalls)
        assertEquals(0, triggers)

        // VR idle completes the pending handoff once.
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        assertEquals(1, triggers)
        assertTrue(diagnostics.any { it.contains("Vendor VR handoff ready (vr-idle)") })

        // Fallback timer firing after vr-idle must be a no-op.
        scheduled[0].second.invoke()
        assertEquals(1, triggers)

        // Transition inside the 800 ms debounce window is suppressed (note: 1_500 < 1_000 + 800).
        now = 1_500L
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(1, handoff.dismissCalls)
        assertEquals(1, triggers)

        // Transition at >= 800 ms after the previous accepted trigger fires again after idle.
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        now = 1_800L
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(2, handoff.dismissCalls)
        assertEquals(1, triggers)

        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        assertEquals(2, triggers)
    }

    @Test
    fun settleFallbackTimerFiresOnceWhenVrIdleNeverArrivesAndCancelsOnClose() {
        val diagnostics = mutableListOf<String>()
        var triggers = 0
        val scheduled = mutableListOf<() -> Unit>()
        var now = 5_000L
        val handoff = TestableVoiceKeyHandoff(
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { now },
            scheduleDelayed = { _, action -> scheduled += action },
        )

        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(0, triggers)
        assertEquals(1, scheduled.size)

        // Fallback timer completes handoff; late VR_STATE_IDLE does not double-fire.
        scheduled[0].invoke()
        assertEquals(1, triggers)
        assertTrue(diagnostics.any { it.contains("settle-timeout") })

        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        assertEquals(1, triggers)

        // Next press closed before settling must never fire via fallback timer.
        now = 7_000L
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(2, scheduled.size)
        handoff.close()
        scheduled[1].invoke()
        assertEquals(1, triggers)
    }

    @Test
    fun allowlistOnlyTouchesExplicitVoiceMethods() {
        assertEquals(
            setOf("setVRListener", "resetVRListener", "stopSrView", "stopVR", "hideVR"),
            HsaeVoiceKeyHandoff.TOUCHED_VENDOR_METHODS,
        )
    }

    @Test
    fun wheelShortPressFallbackFiresWithoutVrActiveAndCancelsOnVrActiveOrClose() {
        val diagnostics = mutableListOf<String>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var triggers = 0
        var now = 1_000L
        val handoff = TestableVoiceKeyHandoff(
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { now },
            scheduleDelayed = { delay, action -> scheduled += delay to action },
        )

        // 1. Short-press with no onVrState(1) fires fallback once at 900 ms and dismisses defensively.
        handoff.onWheelShortPressObserved()
        assertEquals(1, scheduled.size)
        assertEquals(HsaeVoiceKeyHandoff.SHORT_PRESS_FALLBACK_MILLIS, scheduled[0].first)
        assertEquals(0, triggers)
        scheduled[0].second.invoke()
        assertEquals(1, handoff.dismissCalls)
        assertEquals(1, triggers)
        assertTrue(diagnostics.any { it.contains("wheel-short-press-fallback") })

        // 2. Subsequent short-press superseded by onVrState(1) never double-triggers via fallback.
        now = 3_000L
        handoff.onWheelShortPressObserved()
        assertEquals(2, scheduled.size)
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(3, scheduled.size)
        // Old short-press fallback is now a no-op.
        scheduled[1].second.invoke()
        assertEquals(1, triggers)
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        assertEquals(2, triggers)

        // 3. Short-press cancelled on close() never fires.
        now = 5_000L
        handoff.onWheelShortPressObserved()
        assertEquals(4, scheduled.size)
        handoff.close()
        scheduled[3].second.invoke()
        assertEquals(2, triggers)
    }

    @Test
    fun debouncedVrActiveStillCancelsPendingShortPressFallback() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var triggers = 0
        var now = 1_000L
        val handoff = TestableVoiceKeyHandoff(
            onDiagnostic = {},
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { now },
            scheduleDelayed = { delay, action -> scheduled += delay to action },
        )

        // Arm short-press fallback, then simulate a concurrent trigger advancing lastTriggerAtMillis
        // so the arriving VR_STATE_ACTIVE hits debounce; the stale fallback must still be cleared.
        handoff.onWheelShortPressObserved()
        assertEquals(1, scheduled.size)
        HsaeVoiceKeyHandoff::class.java.getDeclaredField("lastTriggerAtMillis").apply {
            isAccessible = true
            setLong(handoff, 900L)
        }
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(0, handoff.dismissCalls)
        scheduled[0].second.invoke()
        assertEquals(0, triggers)
    }

    @Test
    fun settleTimeoutResetsLastStateSoNextActivePressTriggersWithoutIdle() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var triggers = 0
        var now = 1_000L
        val handoff = TestableVoiceKeyHandoff(
            onDiagnostic = {},
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { now },
            scheduleDelayed = { delay, action -> scheduled += delay to action },
        )

        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(1, handoff.dismissCalls)
        assertEquals(0, triggers)

        // Simulate missed onVrState(2): settle-timeout fires and clears lastState.
        scheduled[0].second.invoke()
        assertEquals(1, triggers)

        // Next button press emits onVrState(1) directly and must NOT be dropped as stale duplicate.
        now = 3_000L
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(2, handoff.dismissCalls)
        scheduled[1].second.invoke()
        assertEquals(2, triggers)
    }

    @Test
    fun synchronousVrIdleInsideDismissCompletesImmediatelyAndThrowClearsPending() {
        val scheduled = mutableListOf<() -> Unit>()
        var triggers = 0
        var now = 1_000L
        var shouldThrow = false
        lateinit var handoff: HsaeVoiceKeyHandoff
        handoff = object : HsaeVoiceKeyHandoff(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = {},
            isCarPlayActive = { true },
            onVoiceKeyPressed = { triggers++ },
            nowMillis = { now },
            scheduleDelayed = { _, action -> scheduled += action },
        ) {
            override fun dismissVendorVr(): String {
                if (shouldThrow) throw IllegalStateException("stopVR failed")
                handoff.onVrStateChanged(VR_STATE_IDLE)
                return "stopVR"
            }
        }

        // Synchronous VR_STATE_IDLE inside dismissVendorVr() hits armed pendingGeneration immediately.
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        assertEquals(1, triggers)
        // Armed fallback timer must be a no-op since pendingGeneration was consumed.
        scheduled.single().invoke()
        assertEquals(1, triggers)

        // Throwing inside dismissVendorVr() clears pendingGeneration so neither idle nor fallback fires.
        now = 3_000L
        shouldThrow = true
        try {
            handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        } catch (_: IllegalStateException) {
            // Expected in test
        }
        handoff.onVrStateChanged(HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        scheduled.forEach { it.invoke() }
        assertEquals(1, triggers)
    }
}
