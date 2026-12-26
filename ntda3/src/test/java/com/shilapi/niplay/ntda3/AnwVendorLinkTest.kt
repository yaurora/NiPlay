package com.shilapi.niplay.ntda3

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Behavior tests for the vendor-link seam AnwSocketClient uses after a connect or listen
 * segment succeeds: firmware-format SocketDataIND/SPPDataIND parcels (transaction 1, the
 * parcel layout the stock AnwSdkService sends) land in the duplex stream connect() returns,
 * send reaches exactly the family's vendor write, and closing the stream never touches the
 * vendor link — the backend's close disconnects owned indices, never Denit.
 */
@RunWith(RobolectricTestRunner::class)
class AnwVendorLinkTest {

    @Test
    fun sppInboundWireParcelEntersTheDuplexStream() {
        val access = AnwLinkAccess()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SPP, index = 3, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { _, _, _ -> 0 },
        )
        val callback = AnwSppDataCallback({ 3 }, onFrame = { _, bytes -> access.writeIncoming(bytes) })
        val payload = byteArrayOf(0x0a, 0x0b, 0x0c, 0x0d, 0x0e)

        deliverSppDataInd(callback, index = 3, payload)

        assertArrayEquals(payload, stream.recv(payload.size, 2_000))
        stream.close()
    }

    @Test
    fun socketInboundWireParcelEntersTheDuplexStream() {
        val access = AnwLinkAccess()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SOCKET, index = 2, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { _, _, _ -> 0 },
        )
        val callback = AnwSocketDataCallback({ 2 }, onFrame = { _, bytes -> access.writeIncoming(bytes) })
        val payload = byteArrayOf(0x01, 0x02, 0x03)

        deliverSocketDataInd(callback, index = 2, payload)

        assertArrayEquals(payload, stream.recv(payload.size, 2_000))
        stream.close()
    }

    @Test
    fun sppFrameForAnotherIndexNeverEntersTheStream() {
        val access = AnwLinkAccess()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SPP, index = 3, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { _, _, _ -> 0 },
        )
        val callback = AnwSppDataCallback({ 3 }, onFrame = { _, bytes -> access.writeIncoming(bytes) })

        deliverSppDataInd(callback, index = 4, byteArrayOf(0x09, 0x09))

        assertNull("a frame for another index must be dropped before the pipe", stream.recv(8, 300))
        stream.close()
    }

    @Test
    fun sendReachesExactlyTheSppVendorWriteForItsIndex() {
        val access = AnwLinkAccess()
        val calls = mutableListOf<Triple<String, Int, ByteArray>>()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SPP, index = 3, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { name, _, args ->
                calls += Triple(name, args[0] as Int, args[1] as ByteArray)
                (args[3] as IntArray)[0] = args[2] as Int
                0
            },
        )

        stream.send(byteArrayOf(0x01, 0x02, 0x03))

        val call = calls.single()
        org.junit.Assert.assertEquals("ANWBT_SPPWrite", call.first)
        org.junit.Assert.assertEquals(3, call.second)
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03), call.third)
        stream.close()
    }

    @Test
    fun sendReachesExactlyTheSocketVendorWriteForItsIndex() {
        val access = AnwLinkAccess()
        val names = mutableListOf<String>()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SOCKET, index = 2, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { name, _, args ->
                names += name
                (args[3] as IntArray)[0] = args[2] as Int
                0
            },
        )

        stream.send(byteArrayOf(0x07))

        org.junit.Assert.assertEquals(listOf("ANWBT_SocketWrite"), names)
        stream.close()
    }

    @Test
    fun sendWhileNotReadyFailsLoudlyWithoutCallingTheVendor() {
        val access = AnwLinkAccess()
        val names = mutableListOf<String>()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SPP, index = 3, access = access,
            isReady = { false },
            onStatus = {},
            vendorInvoke = { name, _, _ -> names += name; 0 },
        )

        val error = org.junit.Assert.assertThrows(java.io.IOException::class.java) { stream.send(byteArrayOf(1)) }

        org.junit.Assert.assertTrue(names.isEmpty())
        val chain = generateSequence<Throwable>(error) { it.cause }.mapNotNull { it.message }.toList()
        org.junit.Assert.assertTrue(
            "not-ready send must fail loudly with the pairing prompt somewhere in the chain: $chain",
            chain.any { it.contains("not ready") },
        )
        stream.close()
    }

    @Test
    fun duplexStreamCloseIsIdempotentAndNeverTouchesTheVendorLink() {
        val access = AnwLinkAccess()
        val names = mutableListOf<String>()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SPP, index = 3, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { name, _, args ->
                names += name
                (args[3] as IntArray)[0] = args[2] as Int
                0
            },
        )
        stream.send(byteArrayOf(1))
        names.clear()

        stream.close()
        stream.close()

        org.junit.Assert.assertTrue(
            "stream close must leave the vendor link alone (no disconnect, no Denit): $names",
            names.isEmpty(),
        )
    }

    @Test
    fun disconnectAnwIndexIssuesOneFamilyCorrectDisconnectPerCallAndNeverDenit() {
        val calls = mutableListOf<Pair<String, Int>>()
        val vendorInvoke: AnwVendorInvoke = { name, _, args ->
            calls += name to (args[0] as Int)
            0
        }

        disconnectAnwIndex(AnwTransportFamily.SPP, 3, {}, vendorInvoke)
        disconnectAnwIndex(AnwTransportFamily.SOCKET, 1, {}, vendorInvoke)

        org.junit.Assert.assertEquals(
            "exactly one family-correct disconnect per owned index",
            listOf("ANWBT_SPPDisconnect" to 3, "ANWBT_SocketDisconnect" to 1),
            calls,
        )
        org.junit.Assert.assertTrue(
            "Denit tears down process-wide state shared with factory clients; it must never appear",
            calls.none { it.first.contains("Denit") },
        )
    }

    @Test
    fun inboundFrameAfterStreamCloseIsNeverRedelivered() {
        val access = AnwLinkAccess()
        val stream = anwVendorDuplexStream(
            AnwTransportFamily.SPP, index = 3, access = access,
            isReady = { true },
            onStatus = {},
            vendorInvoke = { _, _, _ -> 0 },
        )
        val callback = AnwSppDataCallback({ 3 }, onFrame = { _, bytes -> access.writeIncoming(bytes) })
        stream.close()

        deliverSppDataInd(callback, index = 3, byteArrayOf(0x0a, 0x0b))

        val received = stream.recv(8, 300)
        // A closed stream ends with EMPTY (peer ended), never with new bytes after close.
        org.junit.Assert.assertNotNull("recv after close must return, not time out", received)
        org.junit.Assert.assertEquals("no byte delivered after close", 0, received!!.size)
    }

    @Test
    fun disconnectFailureIsDiagnosedWithFamilyIndexAndReasonAndNotRethrown() {
        val diagnostics = mutableListOf<String>()

        val outcome = kotlin.runCatching {
            disconnectAnwIndex(
                AnwTransportFamily.SPP, index = 3,
                onStatus = { diagnostics += it },
                vendorInvoke = { _, _, _ -> throw java.io.IOException("binder died") },
            )
        }

        org.junit.Assert.assertTrue("a disconnect failure must not escape the seam", outcome.isSuccess)
        val message = diagnostics.single()
        org.junit.Assert.assertTrue("diagnostic must name the family: $message", message.contains("SPP"))
        org.junit.Assert.assertTrue("diagnostic must name the index: $message", message.contains("index=3"))
        org.junit.Assert.assertTrue("diagnostic must name the failure: $message", message.contains("binder died"))
    }

    @Test
    fun disconnectRecordsOneStructuredCleanupLineOnSuccess() {
        val recorded = mutableListOf<String>()

        disconnectAnwIndex(
            AnwTransportFamily.SOCKET, index = 2, onStatus = { }, vendorInvoke = { _, _, _ -> 0 },
            onDiagnostic = recorded::add, elapsedMillis = { 4_300L },
        )

        assertEquals(listOf("anw event=cleanup family=Socket index=2 elapsedMs=4300"), recorded)
    }

    @Test
    fun disconnectFailureLogsOnlyTheErrorClassNotTheVendorMessage() {
        val recorded = mutableListOf<String>()

        disconnectAnwIndex(
            AnwTransportFamily.SPP, index = 3, onStatus = { },
            vendorInvoke = { _, _, _ -> throw java.io.IOException("74:29:59:A5:23:48 password=hunter2") },
            onDiagnostic = recorded::add, elapsedMillis = { 10L },
        )

        assertEquals(
            listOf("anw event=cleanup family=SPP index=3 elapsedMs=10 errorClass=IOException"),
            recorded,
        )
        org.junit.Assert.assertTrue(recorded.none { it.contains("74:") || it.contains("password") })
    }

    /** A broken observation must not stop the owned index from being disconnected. */
    @Test
    fun aThrowingCleanupObservationStillDisconnectsTheOwnedIndex() {
        val invoked = mutableListOf<String>()

        disconnectAnwIndex(
            AnwTransportFamily.SOCKET, index = 2, onStatus = { },
            vendorInvoke = { name, _, _ -> invoked += name; 0 },
            onDiagnostic = { throw IllegalStateException("observer is broken") },
        )

        assertEquals(listOf("ANWBT_SocketDisconnect"), invoked)
    }

    @Test
    fun writeFailureWhenSlotDropsThrowsImmediatelyWithoutRetrySleep() {
        var writes = 0
        var dropped = false
        val now = 0L
        var slept = 0L

        try {
            writeAnwWithRetry(
                family = AnwTransportFamily.SPP,
                length = 3,
                isReady = { true },
                isLinkAlive = { !dropped },
                write = {
                    writes += 1
                    dropped = true
                    AnwVendorWriteResult(status = 0, written = 0)
                },
                timeoutMillis = 500L,
                nowMillis = { now },
                sleep = { slept += it },
            )
            org.junit.Assert.fail("Expected IOException when slot drops")
        } catch (_: java.io.IOException) {
            // Expected fast failure once link slot drops
        }

        assertEquals(1, writes)
        assertEquals(0L, slept)
    }

    /** The exact parcel the stock AnwSdkService delivers: token + int index + byte[] + int length. */
    private fun deliverSppDataInd(stub: AnwSppDataCallback, index: Int, payload: ByteArray) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        data.writeInterfaceToken("com.anwsdk.service.IAnwSPPDataCallBack")
        data.writeInt(index)
        data.writeByteArray(payload)
        data.writeInt(payload.size)
        data.setDataPosition(0)

        val handled = stub.onTransact(1, data, reply, 0)

        org.junit.Assert.assertTrue(handled)
        reply.setDataPosition(0)
        reply.readException()
    }

    private fun deliverSocketDataInd(stub: AnwSocketDataCallback, index: Int, payload: ByteArray) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        data.writeInterfaceToken("com.anwsdk.service.IAnwSocketDataCallBack")
        data.writeInt(index)
        data.writeByteArray(payload)
        data.writeInt(payload.size)
        data.setDataPosition(0)

        val handled = stub.onTransact(1, data, reply, 0)

        org.junit.Assert.assertTrue(handled)
        reply.setDataPosition(0)
        reply.readException()
    }
}
