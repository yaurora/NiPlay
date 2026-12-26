package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AirPlayCrypto
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStream
import com.shilapi.xcertplay.airplay.BoundedByteArrayPool
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.PooledByteBuffer
import com.shilapi.xcertplay.airplay.ScreenCodec
import com.shilapi.xcertplay.airplay.ScreenStream
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.airplay.currentScreenListener
import java.io.FilterInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class MediaHotPathPoolingTest {

    @Test
    fun sliceLengthHelpersIgnoreStaleTailBytesInPooledBuffers() {
        // H.264 P-frame (slice type 0x41) followed by STALE IDR (00 00 00 01 65) past valid length.
        val videoBuf = ByteArray(1024)
        val pFrame = byteArrayOf(0, 0, 0, 3, 0x41, 0x22, 0x33)
        pFrame.copyInto(videoBuf, 0)
        val staleIdr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x99.toByte())
        staleIdr.copyInto(videoBuf, pFrame.size)

        ScreenCodec.lengthPrefixedToAnnexB(videoBuf, pFrame.size)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1, 0x41, 0x22, 0x33),
            videoBuf.copyOf(pFrame.size),
        )
        assertTrue(MediaCodecSupport.isAnnexB(videoBuf, pFrame.size))
        assertFalse(
            "stale IDR bytes beyond slice length must not fool random-access detection",
            MediaCodecSupport.isRandomAccess(videoBuf, VideoCodec.H264, pFrame.size),
        )

        // Same check for HEVC IRAP (NAL type 19 -> header byte 0x26) left in tail.
        val hevcBuf = ByteArray(1024)
        val hevcNonIrap = byteArrayOf(0, 0, 0, 1, 0x02, 0x01, 0x10)
        hevcNonIrap.copyInto(hevcBuf, 0)
        byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x20).copyInto(hevcBuf, hevcNonIrap.size)
        assertFalse(MediaCodecSupport.isRandomAccess(hevcBuf, VideoCodec.H265, hevcNonIrap.size))

        // Valid IDR inside length is recognized.
        val idrBuf = ByteArray(1024)
        staleIdr.copyInto(idrBuf, 0)
        assertTrue(MediaCodecSupport.isRandomAccess(idrBuf, VideoCodec.H264, staleIdr.size))

        // toAnnexB with explicit length converts only 0 until length.
        val avccBuf = ByteArray(256) { 0x7f }
        val avcc = byteArrayOf(0, 0, 0, 2, 0x65, 0x11)
        avcc.copyInto(avccBuf, 0)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1, 0x65, 0x11),
            MediaCodecSupport.toAnnexB(avccBuf, avcc.size),
        )

        // AAC RFC 3640 payload inside a larger pooled byte array must validate against rtpLength, not rtp.size.
        val aacRtp = ByteArray(512) { 0xEE.toByte() }
        val auPayload = byteArrayOf(0x21, 0x10, 0x05, 0x06, 0x07)
        // RFC 3640: AU-headers-length = 16 bits (0x00, 0x10), AU-size = 5 << 3 = 40 (0x00, 0x28)
        aacRtp[12] = 0x00
        aacRtp[13] = 0x10
        aacRtp[14] = 0x00
        aacRtp[15] = (auPayload.size shl 3).toByte()
        auPayload.copyInto(aacRtp, 16)
        val rtpLength = 16 + auPayload.size
        val range = IntArray(2)
        assertTrue(
            MediaCodecSupport.aacPayloadRange(aacRtp, range, MediaCodecSupport.RTP_HEADER_BYTES, rtpLength),
        )
        assertEquals(16, range[0])
        assertEquals(auPayload.size, range[1])

        // Raw AAC payload inside larger pooled byte array returns exact payload length.
        val rawAacRtp = ByteArray(512) { 0xCC.toByte() }
        val rawAu = byteArrayOf(0x21, 0x42, 0x43)
        rawAu.copyInto(rawAacRtp, 12)
        assertTrue(
            MediaCodecSupport.aacPayloadRange(rawAacRtp, range, MediaCodecSupport.RTP_HEADER_BYTES, 12 + rawAu.size),
        )
        assertEquals(12, range[0])
        assertEquals(rawAu.size, range[1])
    }

    @Test
    fun videoDecodeQueueAccountsBySliceLengthAndReleasesOnEvictDiscardOversizeAndClose() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(1024),
            maxBuffersPerBucket = 8,
            maxPooledBytes = 8 * 1024,
        )
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 100)

        fun offerFrame(length: Int): PooledByteBuffer {
            val buf = pool.acquire(length)
            assertTrue(buf.retain())
            queue.offer(VideoJob.Frame(buf.bytes, length = buf.length, pooledBuffer = buf))
            buf.release() // producer releases its ref; queue now owns the sole ref
            return buf
        }

        // Two 40-byte frames fit even though backing array.size is 1024 (> maxBytes=100)!
        offerFrame(40)
        offerFrame(40)
        assertEquals(2, queue.pendingFrameCountForTest())
        assertEquals(80L, queue.pendingFrameBytesForTest())
        assertEquals(2, pool.activeLeases)

        // Third frame overflows maxFrames=2 -> evicts first two frames AND returns both buffers to pool!
        offerFrame(30)
        assertEquals(1, queue.pendingFrameCountForTest())
        assertEquals(30L, queue.pendingFrameBytesForTest())
        assertEquals(1, pool.activeLeases)
        assertEquals(2048, pool.pooledBytes)

        // Oversized frame (length 150 > maxBytes=100) is discarded immediately and its buffer released.
        offerFrame(150)
        assertEquals(0, queue.pendingFrameCountForTest())
        assertEquals(0, pool.activeLeases)

        // discardCurrentChain releases queued frames before control job.
        offerFrame(25)
        queue.offer(VideoJob.RefreshPicture)
        offerFrame(20)
        assertEquals(2, pool.activeLeases)
        queue.discardCurrentChain()
        assertEquals(1, pool.activeLeases)
        assertEquals(1, queue.pendingFrameCountForTest())

        // closeAndDrain releases remaining frames and rejects future offers while releasing their buffers.
        val drained = queue.closeAndDrain()
        drained.forEach { (it as? VideoJob.Frame)?.release() }
        assertEquals(0, pool.activeLeases)

        offerFrame(10)
        assertEquals(0, queue.pendingFrameCountForTest())
        assertEquals(0, pool.activeLeases)
    }

    @Test
    fun mediaPacketLagGuardInvokesDiscardCallbackToReleasePooledPackets() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(512),
            maxBuffersPerBucket = 64,
            maxPooledBytes = 32 * 1024,
        )
        data class Entry(val sample: Int, val buf: PooledByteBuffer)

        val queue = LinkedBlockingQueue<Entry>()
        val guard = MediaPacketLagGuard(clockRate = 48_000)
        // Queue 3 seconds of packets (150 * 960 samples).
        for (i in 0 until 150) {
            queue.offer(Entry(i * 960, pool.acquire(128)))
        }
        assertEquals(150, pool.activeLeases)

        val newest = 150 * 960
        // First observation starts congestion grace timer.
        assertEquals(0, guard.recover(queue, newest, Entry::sample, nowNs = 1_000_000_000L) { it.buf.release() })
        // After grace window (1.5s), stale packets are evicted and every evicted buffer is released.
        val removed = guard.recover(queue, newest, Entry::sample, nowNs = 3_000_000_000L) { it.buf.release() }
        assertTrue("expected lag guard to discard stale packets", removed > 50)
        assertEquals(queue.size, pool.activeLeases)

        while (true) {
            val remaining = queue.poll() ?: break
            remaining.buf.release()
        }
        assertEquals(0, pool.activeLeases)
    }

    @Test
    fun audioRendererHandlesPooledSliceLengthAndReleasesOnHandleQueueFullAndClose() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(512),
            maxBuffersPerBucket = 16,
            maxPooledBytes = 8 * 1024,
        )
        val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
        val renderer = type.declaredConstructors.single { it.parameterCount == 13 }
            .apply { isAccessible = true }
            .newInstance(
                AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 102, "media"),
                false, false, 0, 0,
                AudioFocusCoordinator(null, false, false),
                0, 500, { _: String -> }, 0L, false, null, false,
            )

        fun set(name: String, value: Any?) =
            type.getDeclaredField(name).apply { isAccessible = true }.set(renderer, value)
        fun get(name: String) =
            type.getDeclaredField(name).apply { isAccessible = true }.get(renderer)

        val submitPooled = type.getDeclaredMethod(
            "submit",
            PooledByteBuffer::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val packetType = Class.forName("com.shilapi.xcertplay.media.AudioRenderer\$AudioPacket")
        val handle = type.getDeclaredMethod("handle", packetType).apply { isAccessible = true }
        val release = type.getDeclaredMethod("release").apply { isAccessible = true }

        // 1. Unstarted renderer drops packet without retaining/leaking buffer.
        val droppedUnstarted = pool.acquire(20)
        submitPooled.invoke(renderer, droppedUnstarted, 100)
        droppedUnstarted.release()
        assertEquals(0, pool.activeLeases)

        // 2. Started renderer enqueues pooled RFC 3640 AAC packet (slice length < array.size),
        //    handle() validates using rtpLength (not array.size!) and releases buffer back to pool.
        set("started", true)
        val validBuf = pool.acquire(20)
        // 12-byte RTP header + 4-byte RFC 3640 header (AU size = 4) + 4-byte payload = 20 bytes
        validBuf.bytes.fill(0xAA.toByte())
        validBuf.bytes[12] = 0x00
        validBuf.bytes[13] = 0x10
        validBuf.bytes[14] = 0x00
        validBuf.bytes[15] = (4 shl 3).toByte()
        submitPooled.invoke(renderer, validBuf, 1024)
        validBuf.release() // producer releases; queue holds consumer ref
        assertEquals(1, pool.activeLeases)

        @Suppress("UNCHECKED_CAST")
        val queue = get("queue") as LinkedBlockingQueue<Any>
        val queuedPacket = queue.poll()
        assertNotNull(queuedPacket)
        handle.invoke(renderer, queuedPacket)
        assertEquals("valid RFC 3640 AAC in oversized bucket must not be rejected as invalid", 0, get("invalidAacPackets"))
        assertEquals("codec is null so packet reached decoderUnavailable path, not invalidAac", 1, get("decoderUnavailablePackets"))
        assertEquals("handle() must release pooled buffer in finally", 0, pool.activeLeases)

        // 3. Invalid AAC early return still releases buffer.
        val invalidBuf = pool.acquire(14)
        invalidBuf.bytes[12] = 0x00
        invalidBuf.bytes[13] = 0x10 // truncated RFC 3640 header
        submitPooled.invoke(renderer, invalidBuf, 2048)
        invalidBuf.release()
        assertEquals(1, pool.activeLeases)
        handle.invoke(renderer, queue.poll()!!)
        assertEquals(1, get("invalidAacPackets"))
        assertEquals(0, pool.activeLeases)

        // 4. Fill queue to capacity + overflow + release() drains and returns every buffer.
        for (i in 0 until 210) {
            val pkt = pool.acquire(24)
            submitPooled.invoke(renderer, pkt, i * 1024)
            pkt.release()
        }
        assertEquals(192, queue.size)
        assertEquals(192, pool.activeLeases)
        release.invoke(renderer)
        assertEquals(0, queue.size)
        assertEquals(0, pool.activeLeases)

        // 5. Opus short packet inside oversized pooled array must use rtpLength (not rtp.size) and release buffer.
        val opusRenderer = type.declaredConstructors.single { it.parameterCount == 13 }
            .apply { isAccessible = true }
            .newInstance(
                AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, "telephony"),
                false, false, 0, 0,
                AudioFocusCoordinator(null, false, false),
                0, 500, { _: String -> }, 0L, false, null, false,
            )
        type.getDeclaredField("started").apply { isAccessible = true }.set(opusRenderer, true)
        val shortOpus = pool.acquire(14) // 12-byte RTP header + 2-byte payload (< MIN_OPUS_PACKET_BYTES=4), but array.size=512
        submitPooled.invoke(opusRenderer, shortOpus, 480)
        shortOpus.release()
        @Suppress("UNCHECKED_CAST")
        val opusQueue = type.getDeclaredField("queue").apply { isAccessible = true }.get(opusRenderer) as LinkedBlockingQueue<Any>
        handle.invoke(opusRenderer, opusQueue.poll()!!)
        assertEquals(
            "Opus short packet must be measured by rtpLength (2), not pooled array size (512)",
            1,
            type.getDeclaredField("shortOpusPackets").apply { isAccessible = true }.get(opusRenderer),
        )
        assertEquals(0, pool.activeLeases)

        // 6. LPCM pooled packet with rtpLength < rtp.size swaps and writes only exact rtpLength - 12 bytes.
        val lpcmRenderer = type.declaredConstructors.single { it.parameterCount == 13 }
            .apply { isAccessible = true }
            .newInstance(
                AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 100, "media"),
                false, false, 0, 0,
                AudioFocusCoordinator(null, false, false),
                0, 500, { _: String -> }, 0L, false, null, false,
            )
        type.getDeclaredField("started").apply { isAccessible = true }.set(lpcmRenderer, true)
        val lpcmBuf = pool.acquire(16) // 12-byte RTP header + 4-byte PCM (2 samples), array.size=512
        lpcmBuf.bytes.fill(0x55)
        lpcmBuf.bytes[12] = 0x12
        lpcmBuf.bytes[13] = 0x34
        lpcmBuf.bytes[14] = 0x56
        lpcmBuf.bytes[15] = 0x78
        submitPooled.invoke(lpcmRenderer, lpcmBuf, 960)
        lpcmBuf.release()
        @Suppress("UNCHECKED_CAST")
        val lpcmQueue = type.getDeclaredField("queue").apply { isAccessible = true }.get(lpcmRenderer) as LinkedBlockingQueue<Any>
        handle.invoke(lpcmRenderer, lpcmQueue.poll()!!)
        val lpcmScratch = type.getDeclaredField("lpcmScratch").apply { isAccessible = true }.get(lpcmRenderer) as ByteArray
        assertEquals("LPCM scratch must grow only to exact pcmLength (4), not pooled bucket size", 4, lpcmScratch.size)
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0x78, 0x56), lpcmScratch)
        assertEquals(0, pool.activeLeases)
    }

    @Test
    fun screenStreamOversizedVideoFrameBypassesPoolCleanly() {
        val key = ByteArray(32) { (it + 5).toByte() }
        // Tiny max bucket (1024 bytes) so a 4096-byte video frame exercises the oversized bypass path.
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(512, 1024),
            maxBuffersPerBucket = 4,
            maxPooledBytes = 4096,
        )
        val nalBody = ByteArray(4092) { (it and 0x7f).toByte() }.also { it[0] = 0x65 }
        val plain = ByteArray(4 + nalBody.size).also {
            it[0] = ((nalBody.size ushr 24) and 0xff).toByte()
            it[1] = ((nalBody.size ushr 16) and 0xff).toByte()
            it[2] = ((nalBody.size ushr 8) and 0xff).toByte()
            it[3] = (nalBody.size and 0xff).toByte()
            nalBody.copyInto(it, 4)
        }
        val bodySize = plain.size + ScreenCodec.TAG_SIZE
        val head = ByteArray(128).also {
            it[0] = (bodySize and 0xff).toByte()
            it[1] = ((bodySize ushr 8) and 0xff).toByte()
            it[2] = ((bodySize ushr 16) and 0xff).toByte()
            it[3] = ((bodySize ushr 24) and 0xff).toByte()
            it[4] = 0
        }
        val wire = head + AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(0L), plain, head)

        val received = LinkedBlockingQueue<ByteArray>()
        val stream = ScreenStream(key, InetAddress.getLoopbackAddress(), bufferPool = pool)
        try {
            val port = stream.listen(object : ScreenStream.Listener {
                override fun onFrame(frame: PooledByteBuffer, senderNanos: Long, arrivalNanos: Long) {
                    received.add(frame.copyBytes())
                }
            })
            Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
                sock.getOutputStream().write(wire)
                sock.getOutputStream().flush()
            }
            val got = received.poll(3, TimeUnit.SECONDS)
            assertNotNull(got)
            assertEquals(plain.size, got!!.size)
            assertEquals(0.toByte(), got[0])
            assertEquals(1.toByte(), got[3])
            assertEquals(0x65.toByte(), got[4])
            assertEquals(1L, pool.oversizedBypassCount)
            assertEquals("oversized frame must not inflate pooledBytes", 0, pool.pooledBytes)
            assertEquals(0, pool.activeLeases)
        } finally {
            stream.close()
        }
    }

    @Test
    fun screenStreamBuffersCoalescedReadsHandlesFragmentationCleanEofAndCloseWakeup() {
        val key = ByteArray(32) { (it + 3).toByte() }
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(16 * 1024, 64 * 1024),
            maxBuffersPerBucket = 4,
            maxPooledBytes = 128 * 1024,
        )

        fun buildSealedFrame(counter: Long, nal: ByteArray): ByteArray {
            val plain = byteArrayOf(0, 0, 0, nal.size.toByte()) + nal
            val head = ByteArray(128).also {
                val bodySize = plain.size + ScreenCodec.TAG_SIZE
                it[0] = (bodySize and 0xff).toByte()
                it[1] = ((bodySize ushr 8) and 0xff).toByte()
                it[2] = ((bodySize ushr 16) and 0xff).toByte()
                it[3] = ((bodySize ushr 24) and 0xff).toByte()
                it[4] = 0 // OP_VIDEO_FRAME
            }
            return head + AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(counter), plain, head)
        }

        // Part 1: Coalesced 10-frame burst -> BufferedInputStream collapses underlying reads far below 20.
        val underlyingReadCalls = AtomicInteger(0)
        val countingServerFactory = {
            object : ServerSocket() {
                override fun accept(): Socket {
                    val delegate = super.accept()
                    return object : Socket() {
                        private val counted = object : FilterInputStream(delegate.getInputStream()) {
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                underlyingReadCalls.incrementAndGet()
                                return super.read(b, off, len)
                            }
                        }
                        override fun getInputStream(): InputStream = counted
                        override fun getInetAddress(): InetAddress = delegate.inetAddress
                        override fun getRemoteSocketAddress() = delegate.remoteSocketAddress
                        override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
                        override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize
                        override fun setReceiveBufferSize(size: Int) { delegate.receiveBufferSize = size }
                        override fun setTrafficClass(tc: Int) { delegate.trafficClass = tc }
                        override fun close() { delegate.close() }
                    }
                }
            }
        }

        val received = LinkedBlockingQueue<ByteArray>()
        val closedCause = LinkedBlockingQueue<String>()
        val stream = ScreenStream(
            key = key,
            expectedPeer = InetAddress.getLoopbackAddress(),
            newServerSocket = countingServerFactory,
            bufferPool = pool,
        )
        try {
            val port = stream.listen(object : ScreenStream.Listener {
                override fun onFrame(frame: PooledByteBuffer, senderNanos: Long, arrivalNanos: Long) {
                    assertTrue(frame.retain())
                    received.add(frame.copyBytes())
                    frame.release()
                }
                override fun onClosed(cause: Throwable?) {
                    closedCause.add(cause?.toString() ?: "EOF")
                }
            })

            val burst = ByteArray(0).let {
                val out = java.io.ByteArrayOutputStream()
                for (i in 0 until 10) {
                    out.write(buildSealedFrame(i.toLong(), byteArrayOf(0x65, i.toByte(), 0x22)))
                }
                out.toByteArray()
            }
            Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
                sock.getOutputStream().write(burst)
                sock.getOutputStream().flush()
            }

            for (i in 0 until 10) {
                val frame = received.poll(3, TimeUnit.SECONDS)
                assertNotNull("missing frame $i", frame)
                assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, i.toByte(), 0x22), frame)
            }
            assertEquals("EOF", closedCause.poll(3, TimeUnit.SECONDS))
            assertTrue(
                "BufferedInputStream must coalesce reads for 10 frames (20 header+body reads); got ${underlyingReadCalls.get()}",
                underlyingReadCalls.get() <= 10,
            )
            assertEquals("all pooled video buffers must be returned", 0, pool.activeLeases)
            assertTrue("video pool must reuse buffers across frames", pool.reusedCount >= 8L)
        } finally {
            stream.close()
        }

        // Part 2: Fragmented TCP writes (13-byte chunks) + close() wakeup while blocked.
        val fragFrames = LinkedBlockingQueue<ByteArray>()
        val fragStream = ScreenStream(key, InetAddress.getLoopbackAddress(), bufferPool = pool)
        val port2 = fragStream.listen(object : ScreenStream.Listener {
            override fun onFrame(naluBytes: ByteArray) {
                fragFrames.add(naluBytes)
            }
        })
        Socket(InetAddress.getLoopbackAddress(), port2).use { sock ->
            val oneFrame = buildSealedFrame(0L, byteArrayOf(0x65, 0x77, 0x88.toByte()))
            val out = sock.getOutputStream()
            var offset = 0
            while (offset < oneFrame.size) {
                val chunk = minOf(13, oneFrame.size - offset)
                out.write(oneFrame, offset, chunk)
                out.flush()
                offset += chunk
            }
            assertArrayEquals(
                byteArrayOf(0, 0, 0, 1, 0x65, 0x77, 0x88.toByte()),
                fragFrames.poll(3, TimeUnit.SECONDS),
            )
            // Keep socket open while closing stream -> must wake up and exit promptly without hanging.
            val closeStart = System.nanoTime()
            fragStream.close()
            val closeMs = (System.nanoTime() - closeStart) / 1_000_000L
            assertTrue("ScreenStream.close() took too long: ${closeMs}ms", closeMs < 1_000L)
        }
        assertEquals(0, pool.activeLeases)
    }

    @Test
    fun audioStreamPoolsAndRecyclesDecryptedRtpAndHandlesReplacedListenerWithoutLeak() {
        val key = ByteArray(32) { (it + 11).toByte() }
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(512, 1024),
            maxBuffersPerBucket = 8,
            maxPooledBytes = 8 * 1024,
        )
        val received = LinkedBlockingQueue<Pair<ByteArray, Int>>()
        val stream = AudioStream(key, streamType = 100, bufferPool = pool)
        try {
            val (dataPort, _) = stream.listen(object : AudioStream.Listener {
                override val wantsPacketCapture: Boolean = false
                override fun onRtp(rtp: PooledByteBuffer, sample: Int) {
                    assertTrue(rtp.retain())
                    received.add(rtp.copyBytes() to sample)
                    rtp.release()
                }
            })

            DatagramSocket().use { sender ->
                val loopback = InetAddress.getByName("127.0.0.1")
                for (i in 0 until 6) {
                    val header = ByteArray(12).also {
                        it[0] = 0x80.toByte()
                        it[1] = 0x60.toByte()
                        it[3] = i.toByte()
                        it[7] = (i * 10).toByte()
                    }
                    val plain = byteArrayOf(0x21, i.toByte(), 0x33, 0x44)
                    val nonce8 = ByteArray(8).also { it[0] = i.toByte() }
                    val nonce12 = ByteArray(12).also { nonce8.copyInto(it, 4) }
                    val sealed = AirPlayCrypto.chachaSeal(key, nonce12, plain, header.copyOfRange(4, 12))
                    val wire = header + sealed + nonce8
                    sender.send(DatagramPacket(wire, wire.size, loopback, dataPort))
                }
            }

            for (i in 0 until 6) {
                val item = received.poll(3, TimeUnit.SECONDS)
                assertNotNull("missing audio packet $i", item)
                assertEquals(16, item!!.first.size)
                assertEquals(i * 10, item.second)
                assertEquals(i.toByte(), item.first[13])
            }
            assertEquals("all pooled audio buffers must be returned", 0, pool.activeLeases)
            assertTrue("audio pool should reuse buffers across packets", pool.reusedCount >= 4L)
        } finally {
            stream.close()
        }

        // Verify currentScreenListener drops non-current pooled frames without leaking them.
        val isCurrent = AtomicBoolean(false)
        val delivered = AtomicInteger(0)
        val sink = object : MediaSink {
            override fun onVideoFrame(type: Int, frame: PooledByteBuffer, senderNanos: Long, arrivalNanos: Long) {
                delivered.incrementAndGet()
            }
        }
        val listener = currentScreenListener(110, sink) { isCurrent.get() }
        val buf = pool.acquire(64)
        try {
            listener.onFrame(buf, 1L, 2L)
        } finally {
            buf.release()
        }
        assertEquals(0, delivered.get())
        assertEquals(0, pool.activeLeases)
    }
}
