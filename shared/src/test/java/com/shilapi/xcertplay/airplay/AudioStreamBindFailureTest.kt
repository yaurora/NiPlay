package com.shilapi.xcertplay.airplay

import java.net.DatagramSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

/**
 * [AudioStream.listen] at the system socket boundary: when the control bind fails after the data
 * socket was already bound, the data socket must not leak, and the failure the caller sees must be
 * the original one. A successful listen keeps both sockets owned by the stream until close.
 */
class AudioStreamBindFailureTest {

    @Test
    fun aFailedControlBindClosesBothSocketsAndPropagatesTheOriginalError() {
        val failure = SocketException("control bind failed")
        val constructions = AtomicInteger(0)
        Mockito.mockConstruction(DatagramSocket::class.java) { mock, _ ->
            // index 0 = data; index 1 = control IPv6 attempt; index 2 = control IPv4 fallback.
            val index = constructions.getAndIncrement()
            if (index >= 1) Mockito.doThrow(failure).`when`(mock).bind(Mockito.any())
        }.use { construction ->
            val stream = AudioStream(ByteArray(32), 100)

            val thrown = assertThrows(SocketException::class.java) {
                stream.listen(object : AudioStream.Listener {})
            }

            assertSame(failure, thrown)
            val constructed = construction.constructed()
            assertEquals(3, constructed.size)
            // The data socket is released by listen(); both failed control sockets by BindCompat.
            constructed.forEach { Mockito.verify(it).close() }
        }
    }

    @Test
    fun aDiagnosticFailureAfterTheDataBindReleasesItWithoutAControlSocket() {
        val failure = IllegalStateException("diagnostic callback failed")
        Mockito.mockConstruction(DatagramSocket::class.java) { _, _ -> }.use { construction ->
            val stream = AudioStream(ByteArray(32), 100) { throw failure }

            val thrown = assertThrows(IllegalStateException::class.java) {
                stream.listen(object : AudioStream.Listener {})
            }

            assertSame(failure, thrown)
            val constructed = construction.constructed()
            assertEquals(1, constructed.size)
            Mockito.verify(constructed[0]).close()
        }
    }

    @Test
    fun aSuccessfulListenKeepsBothSocketsOwnedByTheStreamUntilClose() {
        // The receive stub parks on a latch: close() interrupts the stream threads and wakes them.
        val parked = CountDownLatch(1)
        val receiving = CountDownLatch(2)
        val receivers = CopyOnWriteArrayList<Thread>()
        Mockito.mockConstruction(DatagramSocket::class.java) { mock, _ ->
            Mockito.doAnswer {
                receivers.add(Thread.currentThread())
                receiving.countDown()
                parked.await()
                null
            }.`when`(mock).receive(Mockito.any())
        }.use { construction ->
            val stream = AudioStream(ByteArray(32), 100)
            try {
                stream.listen(object : AudioStream.Listener {})
                assertTrue("Both receive workers must reach the socket boundary", receiving.await(5, TimeUnit.SECONDS))

                val constructed = construction.constructed()
                assertEquals(2, constructed.size)
                val data = constructed[0]
                val control = constructed[1]
                Mockito.verify(data, Mockito.never()).close()
                Mockito.verify(control, Mockito.never()).close()

                stream.close()

                Mockito.verify(data).close()
                Mockito.verify(control).close()
            } finally {
                stream.close()
                receivers.forEach { it.join(5_000) }
            }
            assertTrue("The stream's receive workers must exit on close", receivers.none { it.isAlive })
        }
    }
}
