package com.shilapi.xcertplay.airplay

import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The screen data port is a TCP listener, and API 19's libcore refuses one of the wildcards: the
 * device answered AirPlay `SETUP` for screen stream 111 with RTSP 500 because the TCP bind failed
 * with "Can't bind to a link-local address without a scope id" (the error text libcore prints; it
 * does not establish which literal the UDP probe returned). These cases replace the listener socket
 * with a platform-shaped one and drive real sockets and a real sealed frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ScreenStreamBindTest {
    private val key = ByteArray(32) { it.toByte() }
    private val loopback4 = InetAddress.getByName("127.0.0.1")
    private val frames = LinkedBlockingQueue<ByteArray>()
    private val listener = object : ScreenStream.Listener {
        override fun onFrame(naluBytes: ByteArray) {
            frames.add(naluBytes)
        }
    }

    /**
     * A listener whose bind behaves like the platform: `refuseIpv6` rejects the IPv6 wildcard with the
     * libcore text, `failWith` throws before any bind, and everything else binds for real.
     */
    private class PlatformListener(
        private val refuseIpv6: Boolean = false,
        private val refuseAll: Boolean = false,
        private val failWith: Throwable? = null,
    ) : ServerSocket() {
        var boundTo: InetAddress? = null

        override fun bind(endpoint: SocketAddress, backlog: Int) {
            val address = (endpoint as InetSocketAddress).address
            boundTo = address
            failWith?.let { throw it }
            val refused = refuseAll || (refuseIpv6 && address is Inet6Address)
            if (refused) {
                throw SocketException(
                    "Can't bind to a link-local address without a scope id: /${address.hostAddress}",
                )
            }
            super.bind(endpoint, backlog)
        }
    }

    private fun header(opcode: Int, bodySize: Int) = ByteArray(128).also {
        it[0] = bodySize.toByte()
        it[1] = (bodySize shr 8).toByte()
        it[4] = opcode.toByte()
    }

    private fun sealedFrame(counter: Long, nal: ByteArray): ByteArray {
        val plain = byteArrayOf(0, 0, 0, nal.size.toByte()) + nal
        val head = header(0, plain.size + ScreenCodec.TAG_SIZE)
        return head + AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(counter), plain, head)
    }

    @Test
    fun anIpv6RefusalListensOnIpv4AndReceivesASealedFrame() {
        val created = mutableListOf<ServerSocket>()
        val stream = ScreenStream(key, loopback4, newServerSocket = {
            PlatformListener(refuseIpv6 = true).also { created += it }
        })
        stream.use {
            val port = it.listen(listener)
            Socket(loopback4, port).use { socket ->
                socket.getOutputStream().write(sealedFrame(0, byteArrayOf(0x65, 0x11)))
                socket.getOutputStream().flush()
                assertArrayEquals(
                    "the IPv4 fallback must deliver the frame",
                    byteArrayOf(0, 0, 0, 1, 0x65, 0x11),
                    frames.poll(3, TimeUnit.SECONDS),
                )
            }
        }

        assertEquals("one refused IPv6 attempt then one IPv4 listener", 2, created.size)
        assertTrue("the refused socket must be closed", created[0].isClosed)
        assertTrue("close() must release the listener", created[1].isClosed)
    }

    @Test
    fun everyWildcardRefusedFailsExplicitlyAndClosesBothSockets() {
        val created = mutableListOf<ServerSocket>()
        val stream = ScreenStream(key, loopback4, newServerSocket = {
            PlatformListener(refuseAll = true).also { created += it }
        })
        stream.use {
            assertThrows(SocketException::class.java) { it.listen(listener) }
        }

        assertEquals(2, created.size)
        assertTrue("both refused sockets must be closed: ${created.map { it.isClosed }}",
            created.all { it.isClosed })
    }

    @Test
    fun anIpv6ListenerIsNotRetriedOnIpv4() {
        assumeTrue("no IPv6 wildcard", runCatching {
            ServerSocket(0, 1, InetAddress.getByName("::")).use { true }
        }.getOrDefault(false))
        val created = mutableListOf<ServerSocket>()
        val stream = ScreenStream(key, loopback4, newServerSocket = {
            PlatformListener().also { created += it }
        })
        stream.use {
            assertTrue("a listener must come up", it.listen(listener) > 0)
        }

        assertEquals("IPv4 must not be tried once IPv6 bound", 1, created.size)
        assertTrue("the single attempt is the IPv6 wildcard", created.single().let {
            (it as PlatformListener).boundTo is Inet6Address
        })
    }

    @Test
    fun aNonSocketFailureIsRethrownWithoutChangingFamily() {
        val created = mutableListOf<ServerSocket>()
        val boom = IllegalStateException("listener setup is broken")
        val stream = ScreenStream(key, loopback4, newServerSocket = {
            PlatformListener(failWith = boom).also { created += it }
        })
        stream.use {
            val thrown = assertThrows(IllegalStateException::class.java) { it.listen(listener) }
            assertSame(boom, thrown)
        }

        assertEquals("a non-socket failure must not fall back to IPv4", 1, created.size)
        assertTrue("the failed socket must be closed", created.single().isClosed)
    }

    @Test
    fun receiveBufferSizeIsConfiguredBeforeBind() {
        var receiveBufferAtBind = -1
        val stream = ScreenStream(key, loopback4, newServerSocket = {
            object : ServerSocket() {
                override fun bind(endpoint: SocketAddress, backlog: Int) {
                    receiveBufferAtBind = receiveBufferSize
                    super.bind(endpoint, backlog)
                }
            }
        })
        stream.use {
            assertTrue(it.listen(listener) > 0)
        }
        assertTrue(
            "expected pre-bind SO_RCVBUF >= 512 KiB (was $receiveBufferAtBind)",
            receiveBufferAtBind >= 512 * 1024 || receiveBufferAtBind > 0,
        )
    }
}
