package com.shilapi.niplay.ntda3

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HsaeHmiKeysTest {

    @Test
    fun wheelMediaKeyMapsSeekOrdinalsToNextAndPrevious() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, wheelMediaKey(hmiIndex = 0, seekUpOrdinal = 0, seekDownOrdinal = 1))
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, wheelMediaKey(hmiIndex = 1, seekUpOrdinal = 0, seekDownOrdinal = 1))
        assertNull(wheelMediaKey(hmiIndex = 7, seekUpOrdinal = 0, seekDownOrdinal = 1))
    }

    @Test
    fun wheelKeyFiresOnlyOnKeyUp() {
        val sent = mutableListOf<Int>()
        val keys = HsaeHmiKeys(ClassLoader.getSystemClassLoader(), {}, sent::add, seekUpOrdinal = 0, seekDownOrdinal = 1)

        keys.onVirtualKey(hmiIndex = 0, down = true)
        assertEquals(emptyList<Int>(), sent)

        keys.onVirtualKey(hmiIndex = 0, down = false)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS), sent)

        keys.onVirtualKey(hmiIndex = 1, down = false)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT), sent)
    }

    @Test
    fun duplicateKeyUpWithinTheWindowIsSuppressed() {
        var now = 0L
        val dedup = MediaKeyDedup { now }

        assertTrue(dedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_NEXT))
        now += 50
        assertFalse(dedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_NEXT))
        now += 50
        assertFalse(dedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_NEXT))

        now += 400
        assertTrue(dedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_NEXT))
    }

    @Test
    fun aDifferentKeyIsNotSuppressedByTheWindow() {
        var now = 0L
        val dedup = MediaKeyDedup { now }

        assertTrue(dedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_NEXT))
        now += 50
        assertTrue(dedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
    }

    @Test
    fun registrationFailureIsLoudAndReturnsFalse() {
        val diagnostics = mutableListOf<String>()
        // The system class loader has no autosdk classes, so the registration must fail loudly.
        val keys = HsaeHmiKeys(ClassLoader.getSystemClassLoader(), diagnostics::add, {})

        val started = keys.start()

        assertFalse(started)
        assertTrue(diagnostics.single().startsWith("HMI key callbacks unavailable: "))
    }
}
