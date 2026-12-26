package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactingStreamBuffersTest {
    @Test
    fun compactingByteBufferCompactsInPlaceWhenHeadAdvances() {
        val buf = CompactingByteBuffer()
        val firstChunk = ByteArray(3_000) { 1 }
        buf.append(firstChunk)
        val initialBacking = buf.data
        buf.consume(2_500)
        assertEquals(500, buf.size)
        assertEquals(2_500, buf.head)

        // Append 2,000 more bytes: fits inside existing 4 KiB capacity after compacting head to 0.
        buf.append(ByteArray(2_000) { 2 })
        assertSame(initialBacking, buf.data)
        assertEquals(0, buf.head)
        assertEquals(2_500, buf.size)
        val expected = ByteArray(500) { 1 } + ByteArray(2_000) { 2 }
        assertArrayEquals(expected, buf.copyBytes())

        buf.consume(2_500)
        assertEquals(0, buf.head)
        assertEquals(0, buf.tail)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun controlCipherDecryptIntoAndRtspParseMessagesHandleFragmentedAndCoalescedFrames() {
        val readKey = ByteArray(32) { (it + 3).toByte() }
        val writeKey = ByteArray(32) { (it + 7).toByte() }
        val sender = ControlCipher(writeKey, readKey)
        val receiver = ControlCipher(readKey, writeKey)

        val msg1 = ("POST /feedback RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 5\r\n\r\nhello").toByteArray(Charsets.US_ASCII)
        val msg2 = ("GET /info RTSP/1.0\r\nCSeq: 2\r\nContent-Length: 3\r\n\r\nbye").toByteArray(Charsets.US_ASCII)
        val sealed = sender.encrypt(msg1 + msg2)

        val encBuf = CompactingByteBuffer()
        val plainBuf = CompactingByteBuffer()
        val parsed = mutableListOf<RtspMessage.Request>()

        // Feed small prime-sized slices across AEAD + RTSP frame boundaries.
        var offset = 0
        while (offset < sealed.size) {
            val end = minOf(offset + 11, sealed.size)
            encBuf.append(sealed, offset, end - offset)
            offset = end
            val consumedCipher = receiver.decryptInto(encBuf.data, encBuf.head, encBuf.size, plainBuf)
            encBuf.consume(consumedCipher)
            val slice = RtspMessage.parseMessages(plainBuf.data, plainBuf.head, plainBuf.tail)
            plainBuf.consume(slice.consumed)
            parsed += slice.messages
        }

        assertEquals(0, encBuf.size)
        assertEquals(0, plainBuf.size)
        assertEquals(2, parsed.size)
        assertEquals("/feedback", parsed[0].path)
        assertArrayEquals("hello".toByteArray(), parsed[0].body)
        assertEquals("/info", parsed[1].path)
        assertArrayEquals("bye".toByteArray(), parsed[1].body)
    }

    @Test
    fun iapTunnelHandlesMultiPacketSplitAndCoalescedFramesWithCompactingBuffers() {
        val key = ByteArray(32) { (it + 5).toByte() }
        val received = LinkedBlockingQueue<ByteArray>()
        val tunnel = IapTunnel(
            readKey = key,
            expectedPeer = InetAddress.getLoopbackAddress(),
        )
        try {
            val port = tunnel.listen(object : IapTunnel.Listener {
                override fun onIap(bytes: ByteArray) {
                    received.add(bytes)
                }
            })
            val wire = (0 until 8).map { index ->
                val payload = ByteArray(150 + index * 37) { (it + index).toByte() }
                val pkg = commPackage(payload)
                val aad = byteArrayOf(pkg.size.toByte(), (pkg.size shr 8).toByte())
                aad + AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(index.toLong()), pkg, aad)
            }.reduce(ByteArray::plus)

            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                val out = socket.getOutputStream()
                var pos = 0
                while (pos < wire.size) {
                    val end = minOf(pos + 63, wire.size)
                    out.write(wire, pos, end - pos)
                    out.flush()
                    pos = end
                }
                for (index in 0 until 8) {
                    val expected = ByteArray(150 + index * 37) { (it + index).toByte() }
                    assertArrayEquals("packet $index", expected, received.poll(3, TimeUnit.SECONDS))
                }
            }
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun videoSettingsChannelAnswersSplitSyncPackagesAcrossMultipleCounters() {
        val readKey = ByteArray(32) { 1 }
        val writeKey = ByteArray(32) { 2 }
        val channel = VideoSettingsChannel(readKey, writeKey, InetAddress.getLoopbackAddress()) {}
        try {
            val port = channel.listen(InetAddress.getLoopbackAddress())
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 3000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                for (counter in 0L until 3L) {
                    val sync = ByteArray(32)
                    sync[3] = 32
                    "sync".toByteArray(Charsets.US_ASCII).copyInto(sync, 4)
                    sync[20] = (counter + 10).toByte()
                    val aad = byteArrayOf(32, 0)
                    val frame = aad + AirPlayCrypto.chachaSeal(readKey, AirPlayCrypto.nonce64(counter), sync, aad)
                    out.write(frame, 0, 17)
                    out.flush()
                    out.write(frame, 17, frame.size - 17)
                    out.flush()

                    val reply = ByteArray(2 + 32 + 16)
                    var read = 0
                    while (read < reply.size) {
                        val n = input.read(reply, read, reply.size - read)
                        assertTrue(n >= 0)
                        read += n
                    }
                    val plain = AirPlayCrypto.chachaOpen(
                        writeKey,
                        AirPlayCrypto.nonce64(counter),
                        reply.copyOfRange(2, reply.size),
                        reply.copyOfRange(0, 2),
                    )
                    assertEquals("rply", String(plain, 4, 4, Charsets.US_ASCII))
                    assertEquals((counter + 10).toByte(), plain[20])
                }
            }
        } finally {
            channel.close()
        }
    }

    private fun commPackage(body: ByteArray): ByteArray {
        val size = 32 + body.size
        val header = ByteArray(32)
        header[0] = (size ushr 24).toByte()
        header[1] = (size ushr 16).toByte()
        header[2] = (size ushr 8).toByte()
        header[3] = size.toByte()
        "comm".toByteArray(Charsets.US_ASCII).copyInto(header, 16)
        return header + body
    }
}
