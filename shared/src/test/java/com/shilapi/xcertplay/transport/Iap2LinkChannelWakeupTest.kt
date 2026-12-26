package com.shilapi.xcertplay.transport

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2LinkChannelWakeupTest {
    @Test
    fun rfcommStreamWakeRecvUnblocksBlockedRecvPreservesLostWakeupAndPrefersInboundBytes() {
        val input = QueuedInputStream()
        val output = object : OutputStream() {
            override fun write(value: Int) = Unit
        }
        val stream = BluetoothRfcommDuplexStream(FakeRfcommSocket(input, output))
        try {
            // 1. Active blocked recv() wakes immediately on wakeRecv() and returns null.
            val recvResult = AtomicReference<ByteArray?>(byteArrayOf(1))
            val recvDone = CountDownLatch(1)
            val receiver = Thread({
                recvResult.set(stream.recv(64, 5_000L))
                recvDone.countDown()
            }, "test-rfcomm-recv").apply { start() }
            assertTrue("receiver did not enter timed wait", awaitTimedWaiting(receiver, 2_000L))

            val wakeStart = System.nanoTime()
            stream.wakeRecv()
            assertTrue("blocked recv did not wake promptly", recvDone.await(1, TimeUnit.SECONDS))
            val wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wakeStart)
            receiver.join(2_000)
            assertNull(recvResult.get())
            assertTrue("blocked recv took too long to wake: ${wakeMs}ms", wakeMs < 200L)

            // 2. Lost-wakeup prevention: wakeRecv() before recv() is retained and returns null immediately.
            stream.wakeRecv()
            val preWakeStart = System.nanoTime()
            assertNull(stream.recv(64, 5_000L))
            val preWakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - preWakeStart)
            assertTrue("pre-recv wakeup was lost: ${preWakeMs}ms", preWakeMs < 200L)

            // 3. One-shot consumption: subsequent recv() waits normally without busy-spinning.
            val quietStart = System.nanoTime()
            assertNull(stream.recv(64, 80L))
            val quietMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - quietStart)
            assertTrue("subsequent recv spun instead of waiting: ${quietMs}ms", quietMs >= 60L)

            // 4. Inbound bytes take precedence over wakeRecv() and consume the pending wakeup.
            input.enqueue(byteArrayOf(1, 2, 3))
            awaitBytesReceived(stream, 3L)
            stream.wakeRecv()
            assertArrayEquals(byteArrayOf(1, 2, 3), stream.recv(64, 1_000L))
            val afterDataStart = System.nanoTime()
            assertNull(stream.recv(64, 80L))
            val afterDataMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - afterDataStart)
            assertTrue("wakeup was not consumed when inbound bytes were delivered: ${afterDataMs}ms", afterDataMs >= 60L)
        } finally {
            stream.close()
        }
    }

    @Test
    fun iap2LinkChannelHandlesLostWakeupRaceBeforeRecvWithoutDelay() {
        val input = QueuedInputStream()
        val frameSent = CountDownLatch(1)
        val expectedPayload = byteArrayOf(0x40, 0x40, 0x00, 0x06, 0x77, 0x01)
        val output = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                for (frame in splitLinkFrames(b.copyOfRange(off, off + len))) {
                    if (frame.size > 10 &&
                        (frame[7].toInt() and 0xff) == Iap2LinkEngine.CONTROL_SESSION_ID &&
                        frame.copyOfRange(9, frame.size - 1).contentEquals(expectedPayload)
                    ) {
                        frameSent.countDown()
                    }
                }
            }
        }
        val rfcomm = BluetoothRfcommDuplexStream(FakeRfcommSocket(input, output))
        val armed = AtomicBoolean(false)
        val pausedBeforeRecv = CountDownLatch(1)
        val releaseRecv = CountDownLatch(1)
        val observed = ObservingDuplexStream(
            delegate = rfcomm,
            onRecvEnter = {
                if (armed.compareAndSet(true, false)) {
                    pausedBeforeRecv.countDown()
                    releaseRecv.await(2, TimeUnit.SECONDS)
                }
            },
        )

        val channel = Iap2LinkChannel.openWireless(observed)
        try {
            input.enqueue(IAP2_MARKER)
            input.enqueue(syncAckPacket(maxOutgoing = 4))
            assertTrue(channel.awaitReady(2_000))

            // Pause worker right before calling rfcomm.recv(8192, 100L), then sendControl() so
            // wakeRecv() lands BEFORE rfcomm.recv() enters lock.wait(100L).
            armed.set(true)
            assertTrue("worker did not reach pre-recv barrier", pausedBeforeRecv.await(2, TimeUnit.SECONDS))
            val started = System.nanoTime()
            assertTrue(channel.sendControl(expectedPayload))
            releaseRecv.countDown()

            assertTrue("lost-wakeup control frame did not flush", frameSent.await(1, TimeUnit.SECONDS))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("pre-recv wakeup was lost (stalled ${elapsedMs}ms)", elapsedMs < 60L)
        } finally {
            releaseRecv.countDown()
            channel.close()
        }
    }

    @Test
    fun iap2LinkChannelFlushesOutboundControlImmediatelyOverRfcommStream() {
        val input = QueuedInputStream()
        val writtenFrames = CopyOnWriteArrayList<ByteArray>()
        val frameLatchRef = AtomicReference<CountDownLatch?>(null)
        val output = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                val chunk = b.copyOfRange(off, off + len)
                for (frame in splitLinkFrames(chunk)) {
                    writtenFrames += frame
                    frameLatchRef.get()?.countDown()
                }
            }
        }
        val rfcomm = BluetoothRfcommDuplexStream(FakeRfcommSocket(input, output))
        val recvEnteredRef = AtomicReference<CountDownLatch?>(null)
        val observed = ObservingDuplexStream(
            delegate = rfcomm,
            onRecvEnter = { recvEnteredRef.get()?.countDown() },
        )

        val channel = Iap2LinkChannel.openWireless(observed)
        try {
            // Complete wireless iAP2 negotiation: peer marker + peer SYN+ACK.
            input.enqueue(IAP2_MARKER)
            input.enqueue(syncAckPacket(maxOutgoing = 4))
            assertTrue("wireless link did not become ready", channel.awaitReady(2_000))

            // Drain any handshake ACK output and let the worker enter its idle recv() wait.
            val totalNanos = measureSequentialControlFlushes(
                rounds = 4,
                recvEnteredRef = recvEnteredRef,
                frameLatchRef = frameLatchRef,
                writtenFrames = writtenFrames,
                send = { round, payload ->
                    if (round % 2 == 0) {
                        assertTrue(channel.sendControl(payload))
                    } else {
                        assertTrue(channel.sendControlAwaitCapacity(payload, 2_000))
                    }
                },
            )

            val totalMillis = TimeUnit.NANOSECONDS.toMillis(totalNanos)
            // Without wakeup, 4 sequential sends while blocked in 100 ms recv() take ~360-400 ms.
            assertTrue(
                "expected 4 outbound control frames to flush immediately (<120ms), took ${totalMillis}ms",
                totalMillis < 120L,
            )
        } finally {
            channel.close()
        }
    }

    @Test
    fun iap2LinkChannelPreservesSlidingWindowAndFlushesQueuedFramesOnAck() {
        val input = QueuedInputStream()
        val sentPayloads = CopyOnWriteArrayList<ByteArray>()
        val fourSent = CountDownLatch(4)
        val sixSent = CountDownLatch(6)
        val output = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                val chunk = b.copyOfRange(off, off + len)
                for (frame in splitLinkFrames(chunk)) {
                    if (frame.size > 10 && (frame[7].toInt() and 0xff) == Iap2LinkEngine.CONTROL_SESSION_ID) {
                        sentPayloads += frame.copyOfRange(9, frame.size - 1)
                        fourSent.countDown()
                        sixSent.countDown()
                    }
                }
            }
        }
        val rfcomm = BluetoothRfcommDuplexStream(FakeRfcommSocket(input, output))
        val recvCallsWhileFull = AtomicInteger(0)
        val countingRecv = AtomicBoolean(false)
        val observed = ObservingDuplexStream(
            delegate = rfcomm,
            onRecvEnter = { if (countingRecv.get()) recvCallsWhileFull.incrementAndGet() },
        )

        val channel = Iap2LinkChannel.openWireless(observed)
        try {
            input.enqueue(IAP2_MARKER)
            input.enqueue(syncAckPacket(maxOutgoing = 4))
            assertTrue(channel.awaitReady(2_000))

            for (i in 1..6) {
                assertTrue(channel.sendControl(byteArrayOf(0x40, 0x40, i.toByte())))
            }
            assertTrue("first 4 frames did not flush", fourSent.await(1_000, TimeUnit.MILLISECONDS))

            // Verify sliding window holds frames 5 and 6 AND pump does not busy-spin recv().
            countingRecv.set(true)
            Thread.sleep(120)
            countingRecv.set(false)
            assertEquals("sliding window must cap in-flight frames at 4", 4, sentPayloads.size)
            assertTrue(
                "pump busy-spun while sliding window was full (recvCalls=${recvCallsWhileFull.get()})",
                recvCallsWhileFull.get() <= 4,
            )

            // Peer ACKs seq 100 and 101 -> window opens by 2 -> frames 5 and 6 flush immediately.
            val ackStart = System.nanoTime()
            input.enqueue(ackPacket(sequence = 1, acknowledgement = 101))
            assertTrue("queued frames 5 and 6 did not flush after ACK", sixSent.await(1_000, TimeUnit.MILLISECONDS))
            val ackElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ackStart)
            assertTrue("frames 5-6 took too long after ACK: ${ackElapsedMs}ms", ackElapsedMs < 150L)
            assertEquals(6, sentPayloads.size)
            assertArrayEquals(byteArrayOf(0x40, 0x40, 5), sentPayloads[4])
            assertArrayEquals(byteArrayOf(0x40, 0x40, 6), sentPayloads[5])
        } finally {
            channel.close()
        }
    }

    @Test
    fun iap2LinkChannelConcurrentSendAndCloseNeverDeadlocks() {
        val executor = Executors.newFixedThreadPool(3)
        try {
            repeat(20) { round ->
                val input = QueuedInputStream()
                val output = object : OutputStream() {
                    override fun write(value: Int) = Unit
                    override fun write(b: ByteArray, off: Int, len: Int) = Unit
                }
                val stream = BluetoothRfcommDuplexStream(FakeRfcommSocket(input, output))
                val channel = Iap2LinkChannel.openWireless(stream)
                input.enqueue(IAP2_MARKER)
                input.enqueue(syncAckPacket(maxOutgoing = 4))
                assertTrue("round $round link ready", channel.awaitReady(2_000))

                val startGate = CountDownLatch(1)
                val sender1 = executor.submit {
                    startGate.await(2, TimeUnit.SECONDS)
                    repeat(50) { idx ->
                        channel.sendControl(byteArrayOf(0x40, 0x40, idx.toByte()))
                    }
                }
                val sender2 = executor.submit {
                    startGate.await(2, TimeUnit.SECONDS)
                    repeat(50) { idx ->
                        runCatching {
                            channel.sendControlAwaitCapacity(byteArrayOf(0x40, 0x41, idx.toByte()), 50)
                        }
                    }
                }
                val closer = executor.submit {
                    startGate.await(2, TimeUnit.SECONDS)
                    Thread.sleep((round % 5).toLong())
                    channel.close()
                }
                startGate.countDown()

                sender1.get(3, TimeUnit.SECONDS)
                sender2.get(3, TimeUnit.SECONDS)
                closer.get(3, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun iap2LinkChannelFlushesFileTransferSessionReplyImmediately() {
        val input = QueuedInputStream()
        val replySent = CountDownLatch(1)
        val output = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                val chunk = b.copyOfRange(off, off + len)
                for (frame in splitLinkFrames(chunk)) {
                    if (frame.size > 10 && (frame[7].toInt() and 0xff) == Iap2LinkEngine.FILE_TRANSFER_SESSION_ID) {
                        replySent.countDown()
                    }
                }
            }
        }
        val stream = BluetoothRfcommDuplexStream(FakeRfcommSocket(input, output))
        val recvEntered = CountDownLatch(1)
        val ready = AtomicBoolean(false)
        val observed = ObservingDuplexStream(
            delegate = stream,
            onRecvEnter = { if (ready.get()) recvEntered.countDown() },
        )

        val channel = Iap2LinkChannel.openWireless(observed)
        try {
            input.enqueue(IAP2_MARKER)
            input.enqueue(syncAckPacket(maxOutgoing = 4, includeFileTransfer = true))
            assertTrue(channel.awaitReady(2_000))
            ready.set(true)
            assertTrue(recvEntered.await(2, TimeUnit.SECONDS))

            // File Transfer Setup packet (type 0x04, id=1, 8-byte size=4) triggers an immediate Start reply.
            val setupPayload = byteArrayOf(0x01, 0x04, 0, 0, 0, 0, 0, 0, 0, 4)
            val started = System.nanoTime()
            input.enqueue(
                linkPacket(
                    control = 0x40,
                    sequence = 2,
                    acknowledgement = 99,
                    sessionId = Iap2LinkEngine.FILE_TRANSFER_SESSION_ID,
                    payload = setupPayload,
                ),
            )
            assertTrue("file transfer reply did not flush", replySent.await(1_000, TimeUnit.MILLISECONDS))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            // Without flushing after drainEvents(), reply sits in engine output during a full 100 ms recv().
            assertTrue(
                "file transfer reply waited for recv poll instead of flushing immediately: ${elapsedMs}ms",
                elapsedMs < 60L,
            )
        } finally {
            channel.close()
        }
    }

    private fun measureSequentialControlFlushes(
        rounds: Int,
        recvEnteredRef: AtomicReference<CountDownLatch?>,
        frameLatchRef: AtomicReference<CountDownLatch?>,
        writtenFrames: CopyOnWriteArrayList<ByteArray>,
        send: (Int, ByteArray) -> Unit,
    ): Long {
        var totalNanos = 0L
        for (round in 0 until rounds) {
            val entered = CountDownLatch(1)
            recvEnteredRef.set(entered)
            assertTrue("pump did not enter recv on round $round", entered.await(2, TimeUnit.SECONDS))
            recvEnteredRef.set(null)
            // Give the worker a brief moment to enter lock.wait(100) inside recv().
            Thread.sleep(5)

            val payload = byteArrayOf(0x40, 0x40, 0x00, 0x06, 0x1d, round.toByte())
            val flushed = CountDownLatch(1)
            writtenFrames.clear()
            frameLatchRef.set(flushed)

            val started = System.nanoTime()
            send(round, payload)
            assertTrue("control frame $round did not flush", flushed.await(2, TimeUnit.SECONDS))
            totalNanos += System.nanoTime() - started
            frameLatchRef.set(null)

            assertTrue(
                "written frame did not contain control payload on round $round",
                writtenFrames.any { frame ->
                    frame.size > 10 &&
                        (frame[7].toInt() and 0xff) == Iap2LinkEngine.CONTROL_SESSION_ID &&
                        frame.copyOfRange(9, frame.size - 1).contentEquals(payload)
                },
            )
        }
        return totalNanos
    }

    private fun awaitTimedWaiting(thread: Thread, timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.TIMED_WAITING) return true
            Thread.sleep(1)
        }
        return false
    }

    private fun awaitBytesReceived(stream: BluetoothRfcommDuplexStream, expectedBytes: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (stream.bytesReceived >= expectedBytes) return
            Thread.sleep(1)
        }
        assertTrue("stream did not buffer $expectedBytes bytes", stream.bytesReceived >= expectedBytes)
    }

    private class ObservingDuplexStream(
        private val delegate: BlockingDuplexByteStream,
        private val onRecvEnter: () -> Unit = {},
    ) : BlockingDuplexByteStream {
        override fun send(data: ByteArray) = delegate.send(data)

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            onRecvEnter()
            return delegate.recv(maxBytes, timeoutMillis)
        }

        override fun wakeRecv() = delegate.wakeRecv()

        override fun close() = delegate.close()
    }

    private class FakeRfcommSocket(
        private val input: InputStream,
        private val output: OutputStream,
    ) : BluetoothRfcommSocketAccess {
        override fun inputStream(): InputStream = input
        override fun outputStream(): OutputStream = output
        override fun close() {
            try {
                input.close()
            } finally {
                output.close()
            }
        }
    }

    private class QueuedInputStream : InputStream() {
        private val lock = Object()
        private val queue = ArrayDeque<ByteArray>()
        private var offset = 0
        private var closed = false

        fun enqueue(bytes: ByteArray) {
            synchronized(lock) {
                if (closed || bytes.isEmpty()) return
                queue.addLast(bytes.copyOf())
                lock.notifyAll()
            }
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count <= 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            synchronized(lock) {
                while (queue.isEmpty() && !closed) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("interrupted")
                    }
                }
                if (closed) throw IOException("closed")
                val head = queue.peekFirst() ?: return -1
                val toCopy = minOf(len, head.size - offset)
                System.arraycopy(head, offset, b, off, toCopy)
                offset += toCopy
                if (offset >= head.size) {
                    queue.removeFirst()
                    offset = 0
                }
                return toCopy
            }
        }

        override fun close() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }
    }

    private companion object {
        val IAP2_MARKER = byteArrayOf(0xff.toByte(), 0x55, 0x02, 0x00, 0xee.toByte(), 0x10)

        fun syncAckPacket(
            maxOutgoing: Int,
            includeFileTransfer: Boolean = false,
        ): ByteArray {
            val sessions = buildList {
                add(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2))
                if (includeFileTransfer) {
                    add(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, 1, 1))
                }
            }
            val sync = Iap2LinkEngine.SynchronizationPayload(
                maxOutgoing = maxOutgoing,
                maxLength = 4096,
                retransmissionTimeoutMillis = 2_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 4,
                maxAcknowledgements = 3,
                sessions = sessions,
            )
            return linkPacket(
                control = 0xc0,
                sequence = 1,
                acknowledgement = 99,
                sessionId = 0,
                payload = sync.encode(),
            )
        }

        fun ackPacket(sequence: Int, acknowledgement: Int): ByteArray =
            linkPacket(
                control = 0x40,
                sequence = sequence,
                acknowledgement = acknowledgement,
                sessionId = 0,
                payload = null,
            )

        fun linkPacket(
            control: Int,
            sequence: Int,
            acknowledgement: Int,
            sessionId: Int,
            payload: ByteArray?,
        ): ByteArray {
            val length = 9 + (payload?.let { it.size + 1 } ?: 0)
            val header = byteArrayOf(
                0xff.toByte(), 0x5a, (length ushr 8).toByte(), length.toByte(),
                control.toByte(), sequence.toByte(), acknowledgement.toByte(), sessionId.toByte(), 0,
            )
            header[8] = checksum(header.copyOf(8)).toByte()
            return if (payload == null) header else header + payload + checksum(payload).toByte()
        }

        fun splitLinkFrames(bytes: ByteArray): List<ByteArray> {
            val frames = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < bytes.size) {
                if (offset + 6 <= bytes.size && bytes.copyOfRange(offset, offset + 6).contentEquals(IAP2_MARKER)) {
                    offset += 6
                    continue
                }
                if (offset + 4 > bytes.size) break
                if (bytes[offset] != 0xff.toByte() || bytes[offset + 1] != 0x5a.toByte()) {
                    offset++
                    continue
                }
                val length = ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
                if (length < 9 || offset + length > bytes.size) break
                frames += bytes.copyOfRange(offset, offset + length)
                offset += length
            }
            return frames
        }

        fun checksum(bytes: ByteArray): Int = (-bytes.sumOf { it.toInt() and 0xff }) and 0xff
    }
}
