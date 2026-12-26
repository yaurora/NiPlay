package com.shilapi.niplay.ntda3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AnwSocketClientCallbackWiringTest {

    @Test
    fun callbackIsADispatchingStubWithoutAsBinderOverride() {
        val callback = AnwSocketDataCallback({ 7 }, { _, _ -> })

        val local = callback.asBinder()
            .queryLocalInterface("com.anwsdk.service.IAnwSocketDataCallBack")

        assertSame(callback, local)
        assertFalse(
            "asBinder must remain the Stub implementation from the B1 fix",
            AnwSocketDataCallback::class.java.declaredMethods.any { it.name == "asBinder" },
        )
    }

    @Test
    fun sppCallbackIsADispatchingStubWithoutAsBinderOverride() {
        val callback = AnwSppDataCallback({ 7 }, { _, _ -> })

        val local = callback.asBinder()
            .queryLocalInterface("com.anwsdk.service.IAnwSPPDataCallBack")

        assertSame(callback, local)
        assertFalse(
            "asBinder must remain the Stub implementation from the B1 fix",
            AnwSppDataCallback::class.java.declaredMethods.any { it.name == "asBinder" },
        )
    }

    @Test
    fun anUnarmedLinkAcceptsAnyIndexAndRecordsNoDrop() {
        val received = mutableListOf<ByteArray>()
        val recorded = mutableListOf<String>()
        val callback = AnwSocketDataCallback({ -1 }, { _, bytes -> received += bytes }, recorded::add)

        callback.SocketDataIND(7, byteArrayOf(1), 1)

        assertEquals(1, received.size)
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun frameForAnotherIndexRecordsTheActiveIndexOnlyOnce() {
        val recorded = mutableListOf<String>()
        val callback = AnwSppDataCallback({ 2 }, { _, _ -> }, recorded::add)

        callback.SPPDataIND(7, byteArrayOf(1), 1)
        callback.SPPDataIND(8, byteArrayOf(1), 1)

        assertEquals(
            listOf("anw event=callback-dropped family=SPP index=7 activeIndex=2 reason=wrong-index"),
            recorded,
        )
    }

    @Test
    fun aThrowingDropObservationDoesNotEscapeTheCallback() {
        val received = mutableListOf<ByteArray>()
        var activeIndex = 2
        val callback = AnwSppDataCallback({ activeIndex }, { _, bytes -> received += bytes },
            { throw IllegalStateException("observer is broken") })

        callback.SPPDataIND(7, byteArrayOf(1), 1)
        activeIndex = 3
        callback.SPPDataIND(3, byteArrayOf(4, 5), 2)

        assertEquals(1, received.size)
    }

    @Test
    fun acceptedFrameRecordsNoDropLine() {
        val recorded = mutableListOf<String>()
        val callback = AnwSocketDataCallback({ 7 }, { _, _ -> }, recorded::add)

        callback.SocketDataIND(7, byteArrayOf(1), 1)

        assertTrue(recorded.isEmpty())
    }

    @Test
    fun dropsDataForAnyIndexExceptTheActiveOne() {
        var activeIndex = 7
        val received = mutableListOf<ByteArray>()
        val callback = AnwSocketDataCallback({ activeIndex }, { _, bytes -> received += bytes })

        callback.SocketDataIND(6, byteArrayOf(9, 9), 2)
        assertTrue(received.isEmpty())

        callback.SocketDataIND(7, byteArrayOf(1, 2, 3, 99), 3)
        assertArrayEquals(byteArrayOf(1, 2, 3), received.single())

        activeIndex = 8
        callback.SocketDataIND(7, byteArrayOf(4, 5), 2)
        assertEquals(1, received.size)
    }

    @Test
    fun inboundLinkIsolatesFamilyAndIndexAcrossListenAndClient() {
        val link = AnwInboundLink()
        assertTrue(link.fixIfFirst(AnwTransportFamily.SPP, 0))
        org.junit.Assert.assertFalse(link.fixIfFirst(AnwTransportFamily.SOCKET, 0))
        assertTrue(link.accepts(AnwTransportFamily.SPP, 0))
        org.junit.Assert.assertFalse(link.accepts(AnwTransportFamily.SOCKET, 0))
        org.junit.Assert.assertFalse(link.accepts(AnwTransportFamily.SPP, 1))

        val clientLink = AnwInboundLink()
        clientLink.fix(AnwTransportFamily.SOCKET, 2)
        assertTrue(clientLink.accepts(AnwTransportFamily.SOCKET, 2))
        org.junit.Assert.assertFalse(clientLink.accepts(AnwTransportFamily.SPP, 2))
    }
}
