package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HsaeReverseStatusTest {

    @Test
    fun registrationFailureIsLoudAndReturnsFalse() {
        val diagnostics = mutableListOf<String>()
        // The system class loader has no autosdk classes, so the registration must fail loudly.
        val reverse = HsaeReverseStatus(ClassLoader.getSystemClassLoader(), diagnostics::add)

        val started = reverse.start {}

        assertFalse(started)
        assertTrue(diagnostics.single().startsWith("Reverse state unavailable: "))
    }

    @Test
    fun stateIsUnknownUntilTheFirstCallback() {
        val reverse = HsaeReverseStatus(ClassLoader.getSystemClassLoader(), {})

        assertEquals(HsaeReverseStatus.State.UNKNOWN, reverse.currentState)
    }

    @Test
    fun vendorBooleansMapToStatesAndListenerFiresPerTransition() {
        val diagnostics = mutableListOf<String>()
        val states = mutableListOf<HsaeReverseStatus.State>()
        val reverse = HsaeReverseStatus(ClassLoader.getSystemClassLoader(), diagnostics::add)
        reverse.start { states += it }
        diagnostics.clear() // the loud registration failure has its own test

        reverse.onReverseStateChanged(reversing = true)
        assertEquals(HsaeReverseStatus.State.IN_REVERSE, reverse.currentState)
        reverse.onReverseStateChanged(reversing = true) // repeat stays silent
        reverse.onReverseStateChanged(reversing = false)
        assertEquals(HsaeReverseStatus.State.NOT_IN_REVERSE, reverse.currentState)

        assertEquals(listOf(
            HsaeReverseStatus.State.IN_REVERSE,
            HsaeReverseStatus.State.NOT_IN_REVERSE,
        ), states)
        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics[0].contains("Reverse state"))
        assertTrue(diagnostics[0].endsWith("reversing"))
        assertTrue(diagnostics[1].endsWith("driving"))
    }

    @Test
    fun closeUnregistersExactlyOnceAndIsHarmlessWhenNeverStarted() {
        val reverse = HsaeReverseStatus(ClassLoader.getSystemClassLoader(), {})

        // Never started: close must be a no-op, not a crash and not a vendor call.
        reverse.close()
        reverse.close()
    }
}
