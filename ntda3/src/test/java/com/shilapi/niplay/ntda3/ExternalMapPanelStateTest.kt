package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalMapPanelStateTest {
    @Test
    fun paneStaysHiddenUntilARealFrameAndHidesAgainOnDisconnect() {
        val state = ExternalMapPanelState()
        val token = state.onStart()
        assertFalse(state.visible)

        state.onAttachStarted(token, 1_000_000_000L)
        state.onAttached(token)
        assertFalse(state.visible)
        val first = state.onFrame(token, 1_020_000_000L, 1_025_000_000L)
        assertEquals(25L, first?.firstFrameLatencyMillis)
        assertEquals(5L, first?.transportLatencyMillis)
        assertTrue(state.visible)
        val next = state.onFrame(token, 2_000_000_000L, 2_010_000_000L)
        assertNull(next?.firstFrameLatencyMillis)
        assertEquals(10L, next?.transportLatencyMillis)

        state.onDisconnected()
        assertFalse(state.visible)
        assertNull(state.onFrame(token, 3_000_000_000L, 3_010_000_000L))
    }

    @Test
    fun delayedCallbacksFromStopOrPreviousStartCannotRevealThePane() {
        val state = ExternalMapPanelState()
        val stopped = state.onStart()
        state.onAttachStarted(stopped, 1_000_000_000L)
        state.onDisconnected()
        state.onAttached(stopped)
        assertNull(state.onFrame(stopped, 1_020_000_000L, 1_025_000_000L))

        val current = state.onStart()
        state.onAttached(stopped)
        assertNull(state.onFrame(stopped, 1_020_000_000L, 1_025_000_000L))
        assertFalse(state.visible)

        state.onAttachStarted(current, 2_000_000_000L)
        state.onAttached(current)
        assertEquals(25L, state.onFrame(current, 2_020_000_000L, 2_025_000_000L)
            ?.firstFrameLatencyMillis)
        assertTrue(state.visible)
    }
}
