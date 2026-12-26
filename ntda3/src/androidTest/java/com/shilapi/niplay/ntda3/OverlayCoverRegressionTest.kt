package com.shilapi.niplay.ntda3

import android.content.Intent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * An opaque full-screen activity may cover NiPlay for many seconds (on the real head
 * unit the reverse camera does this from below Android). This regression verifies the
 * part an emulator CAN verify: being covered does not finish or destroy the activity,
 * does not crash the process, and does not make our own lifecycle handling tear
 * anything down (the diagnostics buffer stays free of reconnect/close entries).
 *
 * It does NOT verify the firmware's reverse-camera display ownership — that is a
 * hardware-path question only the real unit answers.
 */
@RunWith(AndroidJUnit4::class)
class OverlayCoverRegressionTest {

    @get:Rule
    val niPlayRule = ActivityScenarioRule(NiPlayActivity::class.java)

    @Test
    fun anOpaqueFullScreenCoverDoesNotFinishOrBreakNiPlay() {
        val niPlay = niPlayRule.scenario
        assertNiPlayResumed("NiPlay must start resumed")

        // CoverActivity runs in the test package's own process, so it cannot be launched
        // through ActivityScenario (startActivitySync refuses cross-package activities).
        // A plain startActivity works; the cover finishes itself after the delay.
        val cover = Intent().apply {
            setClassName(
                InstrumentationRegistry.getInstrumentation().context.packageName,
                CoverActivity::class.java.name,
            )
            putExtra(CoverActivity.EXTRA_COVER_MILLIS, COVER_MILLIS)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        InstrumentationRegistry.getInstrumentation().context.startActivity(cover)

        // Being paused/stopped by an opaque top activity is the observable form of
        // "the cover took the screen".
        assertTrue("NiPlay should pause while covered", awaitNiPlayLeavesResumed())

        // 8–15 s of being fully covered, like a reverse-camera takeover.
        Thread.sleep(COVER_MILLIS)

        assertNiPlayAlive()
        assertTrue("NiPlay should resume after the cover is gone", awaitNiPlayResumed())
        assertNiPlayAlive()

        niPlay.onActivity { activity ->
            val teardown = diagnosticsOf(activity).filter { TEARDOWN_PATTERN.containsMatchIn(it) }
            assertTrue("no reconnect/close diagnostics expected, got: $teardown", teardown.isEmpty())
        }
    }

    private fun assertNiPlayResumed(because: String) {
        assertTrue(because, onMain { niPlayStage() == Stage.RESUMED })
    }

    private fun awaitNiPlayResumed(): Boolean = await { onMain { niPlayStage() == Stage.RESUMED } }

    private fun awaitNiPlayLeavesResumed(): Boolean = await { onMain { niPlayStage() != Stage.RESUMED } }

    private fun assertNiPlayAlive() {
        niPlayRule.scenario.onActivity { activity ->
            assertFalse("covered NiPlay must not finish itself", activity.isFinishing)
            assertFalse("covered NiPlay must not be destroyed", activity.isDestroyed)
        }
    }

    /** Reads NiPlayActivity's private diagnostics ring buffer; empty when nothing ran. */
    private fun diagnosticsOf(activity: NiPlayActivity): List<String> {
        val field = NiPlayActivity::class.java.getDeclaredField("probeDiagnostics")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return (field.get(activity) as? List<*>)?.map { it.toString() } ?: emptyList()
    }

    /** The lifecycle monitor may only be touched on the main thread. */
    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<T>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result.set(block()) }
        return result.get()
    }

    private fun niPlayStage(): Stage? {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        Stage.values().forEach { stage ->
            if (monitor.getActivitiesInStage(stage).any { it is NiPlayActivity }) return stage
        }
        return null
    }

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(100)
        }
        return false
    }

    private companion object {
        const val COVER_MILLIS = 10_000L
        // "Recovery:" statuses and session-ended lines are the observable form of our
        // teardown/reconnect paths; none may appear merely because we were covered.
        val TEARDOWN_PATTERN = Regex("(?i)recovery|reconnect|session.*ended|control channel ended")
    }
}
