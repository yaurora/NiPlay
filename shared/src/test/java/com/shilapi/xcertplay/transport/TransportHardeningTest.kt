package com.shilapi.xcertplay.transport

import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class TransportHardeningTest {
    @Test
    fun tlsDuplexChannelReusesAndGrowsWrapAndUnwrapBuffersAcrossCalls() {
        val session = mock(SSLSession::class.java)
        `when`(session.packetBufferSize).thenReturn(8)
        `when`(session.applicationBufferSize).thenReturn(8)

        val engine = mock(SSLEngine::class.java)
        `when`(engine.session).thenReturn(session)
        `when`(engine.handshakeStatus).thenReturn(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING)
        `when`(engine.isOutboundDone).thenReturn(true)
        `when`(engine.wrap(any(ByteBuffer::class.java), any(ByteBuffer::class.java))).thenAnswer { invocation ->
            val src = invocation.getArgument<ByteBuffer>(0)
            val dst = invocation.getArgument<ByteBuffer>(1)
            val needed = src.remaining() + 12
            if (dst.remaining() < needed) {
                SSLEngineResult(
                    SSLEngineResult.Status.BUFFER_OVERFLOW,
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                    0,
                    0,
                )
            } else {
                val payload = ByteArray(src.remaining()).also(src::get)
                dst.put(payload)
                SSLEngineResult(
                    SSLEngineResult.Status.OK,
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                    payload.size,
                    payload.size,
                )
            }
        }
        `when`(engine.unwrap(any(ByteBuffer::class.java), any(ByteBuffer::class.java))).thenAnswer { invocation ->
            val src = invocation.getArgument<ByteBuffer>(0)
            val dst = invocation.getArgument<ByteBuffer>(1)
            if (!src.hasRemaining()) {
                return@thenAnswer SSLEngineResult(
                    SSLEngineResult.Status.BUFFER_UNDERFLOW,
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                    0,
                    0,
                )
            }
            val needed = src.remaining() + 12
            if (dst.remaining() < needed) {
                SSLEngineResult(
                    SSLEngineResult.Status.BUFFER_OVERFLOW,
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                    0,
                    0,
                )
            } else {
                val payload = ByteArray(src.remaining()).also(src::get)
                dst.put(payload)
                SSLEngineResult(
                    SSLEngineResult.Status.OK,
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                    payload.size,
                    payload.size,
                )
            }
        }

        val wireQueue = ArrayDeque<ByteArray>()
        val underlying = object : BlockingDuplexByteStream {
            override fun send(data: ByteArray) {
                wireQueue.addLast(data)
            }

            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? =
                wireQueue.removeFirstOrNull()

            override fun close() = Unit
        }

        val ctor = TlsDuplexChannel::class.java.getDeclaredConstructor(
            BlockingDuplexByteStream::class.java,
            SSLEngine::class.java,
        ).apply { isAccessible = true }
        val channel = ctor.newInstance(underlying, engine)

        val msg1 = "hello-buffer-growth".toByteArray()
        val msg2 = "second".toByteArray()

        channel.send(msg1)
        val firstWrapBuf = getNullableField(channel, "wrapOutBuffer") as ByteBuffer
        assertTrue(firstWrapBuf.capacity() >= msg1.size + 12)
        channel.send(msg2)
        assertSame(firstWrapBuf, getNullableField(channel, "wrapOutBuffer"))

        assertArrayEquals(msg1, channel.recv(64, 500))
        val firstUnwrapBuf = getNullableField(channel, "unwrapOutBuffer") as ByteBuffer
        assertTrue(firstUnwrapBuf.capacity() >= msg1.size + 12)
        assertArrayEquals(msg2, channel.recv(64, 500))
        assertSame(firstUnwrapBuf, getNullableField(channel, "unwrapOutBuffer"))

        channel.close()
    }

    @Test
    fun lockdownCarKitClientClosesSecureLockdownAndServiceConnectionOnFailureBeforeHandoff() {
        val pairRecord = mock(LockdownPairRecord::class.java)

        // 1. Failure during StartService request closes secureLockdown.
        val host1 = mock(Iap2UsbMuxHost::class.java)
        val secure1 = mock(LockdownPlistChannel::class.java)
        `when`(secure1.request(anyDictionary(), org.mockito.ArgumentMatchers.anyLong()))
            .thenAnswer { throw IphoneUsbException.Protocol("boom") }
        assertThrows(IphoneUsbException.Protocol::class.java) {
            LockdownCarKitClient(host1).openServiceWithChannel(secure1, pairRecord, "com.apple.carkit.service")
        }
        verify(secure1).close()

        // 2. Failure during TlsDuplexChannel.open closes both serviceConnection and secureLockdown.
        val host2 = mock(Iap2UsbMuxHost::class.java)
        val serviceConn = mock(Iap2UsbMuxTcpConnection::class.java)
        `when`(host2.connect(anyInt(), org.mockito.ArgumentMatchers.anyLong())).thenReturn(serviceConn)
        val secure2 = mock(LockdownPlistChannel::class.java)
        `when`(secure2.request(anyDictionary(), org.mockito.ArgumentMatchers.anyLong())).thenReturn(
            LockdownPlistValue.Dictionary(
                mapOf(
                    "Port" to LockdownPlistValue.Integer(12345),
                    "EnableServiceSSL" to LockdownPlistValue.Boolean(true),
                ),
            ),
        )
        assertThrows(Exception::class.java) {
            LockdownCarKitClient(host2).openServiceWithChannel(secure2, pairRecord, "com.apple.carkit.service")
        }
        verify(serviceConn, atLeastOnce()).close()
        verify(secure2).close()
    }

    private fun anyDictionary(): LockdownPlistValue.Dictionary {
        any(LockdownPlistValue.Dictionary::class.java)
        return LockdownPlistValue.Dictionary(emptyMap())
    }

    private fun getNullableField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
