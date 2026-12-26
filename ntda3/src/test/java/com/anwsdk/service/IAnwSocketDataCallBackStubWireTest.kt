package com.anwsdk.service

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins the P350 firmware contract: transaction 1 carries interface token + int index +
 * byte[] data + int length, and the synchronous proxy expects only a no-exception reply.
 */
@RunWith(RobolectricTestRunner::class)
class IAnwSocketDataCallBackStubWireTest {

    private class RecordingStub : IAnwSocketDataCallBack.Stub() {
        var lastIndex = -1
        var lastData: ByteArray? = null
        var lastLength = -1
        var calls = 0

        override fun SocketDataIND(index: Int, data: ByteArray, length: Int) {
            calls++
            lastIndex = index
            lastData = data
            lastLength = length
        }
    }

    @Test
    fun dispatchesFirmwareWireFormatForTransactionOne() {
        val stub = RecordingStub()
        val payload = byteArrayOf(0x0a, 0x0b, 0x0c, 0x0d, 0x0e)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        data.writeInterfaceToken("com.anwsdk.service.IAnwSocketDataCallBack")
        data.writeInt(3)
        data.writeByteArray(payload)
        data.writeInt(payload.size)
        data.setDataPosition(0)

        val handled = stub.onTransact(1, data, reply, 0)

        assertTrue(handled)
        assertEquals(1, stub.calls)
        assertEquals(3, stub.lastIndex)
        assertArrayEquals(payload, stub.lastData)
        assertEquals(payload.size, stub.lastLength)
        reply.setDataPosition(0)
        reply.readException()
        assertEquals("reply must hold only writeNoException", 4, reply.dataSize())
    }

    @Test
    fun stubRegistersItselfAsTheLocalInterface() {
        val stub = RecordingStub()

        val local = stub.asBinder().queryLocalInterface("com.anwsdk.service.IAnwSocketDataCallBack")

        assertSame(stub, local)
    }

    @Test
    fun rejectsForeignInterfaceToken() {
        val stub = RecordingStub()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        data.writeInterfaceToken("some.other.Descriptor")
        data.writeInt(1)
        data.writeByteArray(byteArrayOf(1))
        data.writeInt(1)
        data.setDataPosition(0)

        var thrown: SecurityException? = null
        try {
            stub.onTransact(1, data, reply, 0)
        } catch (e: SecurityException) {
            thrown = e
        }

        assertEquals(0, stub.calls)
        assertTrue("enforceInterface must reject a foreign token", thrown != null)
    }
}
