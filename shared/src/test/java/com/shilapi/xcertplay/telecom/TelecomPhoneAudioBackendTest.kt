package com.shilapi.xcertplay.telecom

import android.telecom.Connection
import android.telecom.DisconnectCause
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class TelecomPhoneAudioBackendTest {
    @After
    fun tearDown() {
        PhoneAudioCall.end()
    }

    @Test
    fun lateCreateAfterTimeoutCancelsOrphanedConnectionAndStaysInactive() {
        val request = PhoneAudioCall.expect()
        PhoneAudioCall.cancelPending(request.token)
        assertEquals(0L, request.latch.count)

        val lateConnection = PhoneAudioCall.create()
        assertFalse("Timed-out Telecom call must not become active later", PhoneAudioCall.isActive())
        assertEquals(Connection.STATE_DISCONNECTED, lateConnection.state)
        assertEquals(DisconnectCause.CANCELED, lateConnection.disconnectCause?.code)
    }

    @Test
    fun endWhileAwaitingCancelsWaiterAndRejectsSubsequentLateCreate() {
        val request = PhoneAudioCall.expect()
        PhoneAudioCall.end()
        assertEquals("end() should release any waiting start() latch immediately", 0L, request.latch.count)

        val lateConnection = PhoneAudioCall.create()
        assertFalse(PhoneAudioCall.isActive())
        assertEquals(Connection.STATE_DISCONNECTED, lateConnection.state)
        assertEquals(DisconnectCause.CANCELED, lateConnection.disconnectCause?.code)
    }

    @Test
    fun validCreateBeforeTimeoutActivatesAndEndsCleanly() {
        val request = PhoneAudioCall.expect()
        val activeConnection = PhoneAudioCall.create()
        assertEquals(0L, request.latch.count)
        assertTrue(PhoneAudioCall.isActive())
        assertEquals(Connection.STATE_ACTIVE, activeConnection.state)

        PhoneAudioCall.end()
        assertFalse(PhoneAudioCall.isActive())
        assertEquals(Connection.STATE_DISCONNECTED, activeConnection.state)
        assertEquals(DisconnectCause.LOCAL, activeConnection.disconnectCause?.code)
    }
}
