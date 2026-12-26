package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.Iap2LinkChannel
import com.shilapi.xcertplay.transport.Iap2LinkEngine
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlaySessionEventWakeupTest {
    @Test
    fun sendIapMessageWakesImmediatelyWhenEventChannelBecomesReady() {
        val secret = ByteArray(32) { (it + 7).toByte() }
        val writeKey = AirPlayCrypto.hkdfSha512(
            secret,
            "Events-Salt".toByteArray(Charsets.US_ASCII),
            "Events-Write-Encryption-Key".toByteArray(Charsets.US_ASCII),
            32,
        )
        val readKey = AirPlayCrypto.hkdfSha512(
            secret,
            "Events-Salt".toByteArray(Charsets.US_ASCII),
            "Events-Read-Encryption-Key".toByteArray(Charsets.US_ASCII),
            32,
        )

        var totalWakeNanos = 0L
        val rounds = 6
        for (round in 0 until rounds) {
            withLoopbackSession(secret = secret) { session ->
                val eventPort = openEvent(session)
                val payload = byteArrayOf(0x10, 0x20, round.toByte(), 0x7f)
                val sentResult = AtomicReference<Boolean?>(null)
                val finishedNanos = AtomicReference<Long>(0L)
                val finished = CountDownLatch(1)

                val sender = Thread({
                    val ok = session.sendIapMessage(payload, 5_000L)
                    finishedNanos.set(System.nanoTime())
                    sentResult.set(ok)
                    finished.countDown()
                }, "test-iap-sender-$round").apply { start() }

                assertTrue(
                    "sender did not park in sendIapMessage wait on round $round",
                    awaitTimedWaiting(sender, 2_000L),
                )

                val peerCipher = ControlCipher(readKey = writeKey, writeKey = readKey)
                val connectStarted = System.nanoTime()
                Socket(InetAddress.getByName("127.0.0.1"), eventPort).use { peer ->
                    peer.soTimeout = 2_000
                    assertTrue("sendIapMessage did not wake on round $round", finished.await(2, TimeUnit.SECONDS))
                    totalWakeNanos += (finishedNanos.get() - connectStarted).coerceAtLeast(0L)
                    assertEquals(true, sentResult.get())

                    // Verify the encrypted RTSP POST /command carrying iAPSendMessage arrived intact.
                    val encrypted = CompactingByteBuffer()
                    val plaintext = CompactingByteBuffer()
                    val buf = ByteArray(4096)
                    var parsed: RtspMessage.Request? = null
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (parsed == null && System.nanoTime() < deadline) {
                        val read = peer.getInputStream().read(buf)
                        assertTrue("unexpected EOF on event socket", read > 0)
                        encrypted.append(buf, 0, read)
                        val consumed = peerCipher.decryptInto(encrypted.data, encrypted.head, encrypted.size, plaintext)
                        encrypted.consume(consumed)
                        val result = RtspMessage.parseOne(plaintext.data, plaintext.head, plaintext.tail)
                        if (result.messages.isNotEmpty()) {
                            parsed = result.messages.first()
                        }
                    }
                    val request = requireNotNull(parsed) { "no RTSP command decrypted on round $round" }
                    assertEquals("POST", request.method)
                    assertEquals("/command", request.path)
                    @Suppress("UNCHECKED_CAST")
                    val dict = BplistCodec.decode(request.body) as Map<String, Any?>
                    assertEquals("iAPSendMessage", dict["type"])
                    @Suppress("UNCHECKED_CAST")
                    val params = dict["params"] as Map<String, Any?>
                    assertArrayEquals(payload, params["data"] as ByteArray)
                }
                sender.join(2_000)
            }
        }

        val totalWakeMs = TimeUnit.NANOSECONDS.toMillis(totalWakeNanos)
        // With 25 ms polling, 6 sequential waits pay ~120-150 ms of sleep tails; event notification wakes in <60 ms.
        assertTrue(
            "expected $rounds event-ready wakeups to complete quickly (<75ms total), took ${totalWakeMs}ms",
            totalWakeMs < 75L,
        )
    }

    @Test
    fun closeWakesWaitingSendIapMessageBeforeMediaOnSessionClosed() {
        val senderExited = CountDownLatch(1)
        val senderResult = AtomicReference<Boolean?>(null)
        val senderExitedBeforeMediaClosed = AtomicBoolean(false)

        val media = object : AirPlayMediaHandler {
            override fun onSessionClosed(session: AirPlaySession) {
                // If close() waits until teardown() after onSessionClosed() to notify eventWriteLock,
                // this await deadlocks/times out for the full 5s sendIapMessage timeout.
                senderExitedBeforeMediaClosed.set(senderExited.await(500, TimeUnit.MILLISECONDS))
            }
        }

        withLoopbackSession(media = media) { session ->
            val sender = Thread({
                senderResult.set(session.sendIapMessage(byteArrayOf(1, 2, 3), 5_000L))
                senderExited.countDown()
            }, "test-iap-close-waiter").apply { start() }

            assertTrue("sender did not enter timed wait", awaitTimedWaiting(sender, 2_000L))

            val closeStart = System.nanoTime()
            session.close()
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart)

            sender.join(2_000)
            assertEquals(false, senderResult.get())
            assertTrue(
                "sendIapMessage must wake when close() runs before media.onSessionClosed() finishes",
                senderExitedBeforeMediaClosed.get(),
            )
            assertTrue("close() stalled waiting on sendIapMessage: ${closeMs}ms", closeMs < 400L)
        }
    }

    @Test
    fun sendIapMessageReturnsFalseOnTimeoutAndWhenClosedOrZeroTimeout() {
        withLoopbackSession { session ->
            assertFalse(session.sendIapMessage(byteArrayOf(1), 0L))

            val started = System.nanoTime()
            assertFalse(session.sendIapMessage(byteArrayOf(1, 2), 60L))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("sendIapMessage returned early before timeout: ${elapsedMs}ms", elapsedMs >= 45L)
            assertTrue("sendIapMessage exceeded timeout excessively: ${elapsedMs}ms", elapsedMs < 1_000L)

            session.close()
            val closedStart = System.nanoTime()
            assertFalse(session.sendIapMessage(byteArrayOf(1, 2), 5_000L))
            val closedElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closedStart)
            assertTrue("closed session waited instead of returning false immediately: ${closedElapsedMs}ms", closedElapsedMs < 100L)
        }
    }

    @Test
    fun sendIapMessageReturnsFalseAndRestoresInterruptFlagWhenInterrupted() {
        withLoopbackSession { session ->
            val result = AtomicReference<Boolean?>(null)
            val interruptedAfter = AtomicBoolean(false)
            val done = CountDownLatch(1)

            val sender = Thread({
                result.set(session.sendIapMessage(byteArrayOf(9, 8, 7), 5_000L))
                interruptedAfter.set(Thread.currentThread().isInterrupted)
                done.countDown()
            }, "test-iap-interrupt").apply { start() }

            assertTrue("sender did not enter timed wait", awaitTimedWaiting(sender, 2_000L))
            sender.interrupt()

            assertTrue("interrupted sender did not exit promptly", done.await(1, TimeUnit.SECONDS))
            sender.join(2_000)
            assertEquals(false, result.get())
            assertTrue("interrupt status must be preserved", interruptedAfter.get())
        }
    }

    @Test
    fun iap2LinkChannelFlushesOutboundControlImmediatelyOverAirPlayTunnelStream() {
        withLoopbackSession { session ->
            val sentFrames = CopyOnWriteArrayList<ByteArray>()
            val frameLatchRef = AtomicReference<CountDownLatch?>(null)
            val tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1"))
            val tunnelStream = AirPlayIapTunnelStream(
                session = session,
                tunnel = tunnel,
                sendCommand = { data, _ ->
                    for (frame in splitLinkFrames(data)) {
                        sentFrames += frame
                        frameLatchRef.get()?.countDown()
                    }
                    true
                },
                eventReady = { true },
            )
            val recvEnteredRef = AtomicReference<CountDownLatch?>(null)
            val observed = object : BlockingDuplexByteStream {
                override fun send(data: ByteArray) = tunnelStream.send(data)
                override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                    recvEnteredRef.get()?.countDown()
                    return tunnelStream.recv(maxBytes, timeoutMillis)
                }
                override fun wakeRecv() = tunnelStream.wakeRecv()
                override fun close() = tunnelStream.close()
            }

            val port = tunnelStream.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { peerSocket ->
                val channel = Iap2LinkChannel.openTunnel(observed)
                try {
                    // Deliver peer SYN+ACK directly into the tunnel inbound queue (same path as IapTunnel.onIap).
                    offerInbound(tunnelStream, syncAckPacket(maxOutgoing = 4))
                    assertTrue("tunnel link did not become ready", channel.awaitReady(2_000))

                    var totalNanos = 0L
                    for (round in 0 until 4) {
                        val entered = CountDownLatch(1)
                        recvEnteredRef.set(entered)
                        assertTrue("tunnel pump did not enter recv on round $round", entered.await(2, TimeUnit.SECONDS))
                        recvEnteredRef.set(null)
                        Thread.sleep(5)

                        val payload = byteArrayOf(0x40, 0x40, 0x00, 0x06, 0x2a, round.toByte())
                        val flushed = CountDownLatch(1)
                        sentFrames.clear()
                        frameLatchRef.set(flushed)

                        val started = System.nanoTime()
                        if (round % 2 == 0) {
                            assertTrue(channel.sendControl(payload))
                        } else {
                            assertTrue(channel.sendControlAwaitCapacity(payload, 2_000))
                        }
                        assertTrue("tunnel control frame $round did not flush", flushed.await(2, TimeUnit.SECONDS))
                        totalNanos += System.nanoTime() - started
                        frameLatchRef.set(null)

                        assertTrue(
                            "tunnel frame did not carry control payload on round $round",
                            sentFrames.any { frame ->
                                frame.size > 10 &&
                                    (frame[7].toInt() and 0xff) == Iap2LinkEngine.CONTROL_SESSION_ID &&
                                    frame.copyOfRange(9, frame.size - 1).contentEquals(payload)
                            },
                        )
                    }

                    val totalMs = TimeUnit.NANOSECONDS.toMillis(totalNanos)
                    assertTrue(
                        "expected 4 tunnel control frames to flush immediately (<120ms), took ${totalMs}ms",
                        totalMs < 120L,
                    )
                } finally {
                    channel.close()
                }
                assertTrue(peerSocket.isConnected)
            }
        }
    }

    @Test
    fun airPlayIapTunnelStreamWakeRecvUnblocksBlockedRecvPreservesLostWakeupAndPrefersInboundBytes() {
        withLoopbackSession { session ->
            val tunnelStream = AirPlayIapTunnelStream(
                session = session,
                tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
                sendCommand = { _, _ -> true },
                eventReady = { true },
            )
            try {
                val recvResult = AtomicReference<ByteArray?>(byteArrayOf(1))
                val recvDone = CountDownLatch(1)
                val receiver = Thread({
                    recvResult.set(tunnelStream.recv(64, 5_000L))
                    recvDone.countDown()
                }, "test-tunnel-recv").apply { start() }
                assertTrue("tunnel receiver did not enter timed wait", awaitTimedWaiting(receiver, 2_000L))

                val wakeStart = System.nanoTime()
                tunnelStream.wakeRecv()
                assertTrue("blocked tunnel recv did not wake promptly", recvDone.await(1, TimeUnit.SECONDS))
                val wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wakeStart)
                receiver.join(2_000)
                assertNull(recvResult.get())
                assertTrue("blocked tunnel recv took too long to wake: ${wakeMs}ms", wakeMs < 200L)

                // Lost-wakeup prevention: wakeRecv() before recv() returns null immediately.
                tunnelStream.wakeRecv()
                val preWakeStart = System.nanoTime()
                assertNull(tunnelStream.recv(64, 5_000L))
                val preWakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - preWakeStart)
                assertTrue("pre-recv tunnel wakeup was lost: ${preWakeMs}ms", preWakeMs < 200L)

                // One-shot consumption: next recv() waits for its timeout.
                val quietStart = System.nanoTime()
                assertNull(tunnelStream.recv(64, 80L))
                val quietMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - quietStart)
                assertTrue("subsequent tunnel recv spun instead of waiting: ${quietMs}ms", quietMs >= 60L)

                // Inbound bytes take precedence over wakeRecv() and consume the wakeup.
                offerInbound(tunnelStream, byteArrayOf(4, 5, 6))
                tunnelStream.wakeRecv()
                assertArrayEquals(byteArrayOf(4, 5, 6), tunnelStream.recv(64, 1_000L))
                val afterDataStart = System.nanoTime()
                assertNull(tunnelStream.recv(64, 80L))
                val afterDataMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - afterDataStart)
                assertTrue("tunnel wakeup was not consumed when inbound bytes arrived: ${afterDataMs}ms", afterDataMs >= 60L)
            } finally {
                tunnelStream.close()
            }
        }
    }

    @Test
    fun airPlayTunnelChannelConcurrentSendAndCloseNeverDeadlocks() {
        val executor = Executors.newFixedThreadPool(3)
        try {
            repeat(10) { round ->
                withLoopbackSession { session ->
                    val tunnelStream = AirPlayIapTunnelStream(
                        session = session,
                        tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
                        sendCommand = { _, _ -> true },
                        eventReady = { true },
                    )
                    val port = tunnelStream.listen()
                    Socket(InetAddress.getByName("127.0.0.1"), port).use {
                        val channel = Iap2LinkChannel.openTunnel(tunnelStream)
                        offerInbound(tunnelStream, syncAckPacket(maxOutgoing = 4))
                        assertTrue("round $round tunnel ready", channel.awaitReady(2_000))

                        val startGate = CountDownLatch(1)
                        val sender1 = executor.submit {
                            startGate.await(2, TimeUnit.SECONDS)
                            repeat(30) { idx ->
                                channel.sendControl(byteArrayOf(0x40, 0x40, idx.toByte()))
                            }
                        }
                        val sender2 = executor.submit {
                            startGate.await(2, TimeUnit.SECONDS)
                            repeat(30) { idx ->
                                runCatching {
                                    channel.sendControlAwaitCapacity(byteArrayOf(0x40, 0x41, idx.toByte()), 50)
                                }
                            }
                        }
                        val closer = executor.submit {
                            startGate.await(2, TimeUnit.SECONDS)
                            Thread.sleep((round % 4).toLong())
                            channel.close()
                        }
                        startGate.countDown()

                        sender1.get(3, TimeUnit.SECONDS)
                        sender2.get(3, TimeUnit.SECONDS)
                        closer.get(3, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun openEvent(session: AirPlaySession): Int {
        val method = AirPlaySession::class.java.getDeclaredMethod("openEvent").apply { isAccessible = true }
        return method.invoke(session) as Int
    }

    private fun offerInbound(stream: AirPlayIapTunnelStream, bytes: ByteArray) {
        val method = AirPlayIapTunnelStream::class.java
            .getDeclaredMethod("offer", ByteArray::class.java)
            .apply { isAccessible = true }
        method.invoke(stream, bytes)
    }

    private fun awaitTimedWaiting(thread: Thread, timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.TIMED_WAITING) return true
            Thread.sleep(1)
        }
        return false
    }

    private fun withLoopbackSession(
        secret: ByteArray? = null,
        media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
        block: (AirPlaySession) -> Unit,
    ) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { control ->
            val client = Socket(InetAddress.getByName("127.0.0.1"), control.localPort)
            val accepted = control.accept()
            val session = AirPlaySession(
                socket = client,
                config = AirPlayConfig(
                    deviceName = "test",
                    deviceId = "02:00:00:00:00:02",
                    btMac = "02:00:00:00:00:01",
                    sourceVersion = "366.0",
                    main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
                ),
                identity = AirPlayIdentity.generate(),
                pairings = PairingStore(),
                mfi = null,
                listener = object : AirPlaySessionListener {},
                media = media,
            )
            if (secret != null) session.markAuthenticatedForTest(secret)
            try {
                block(session)
            } finally {
                session.close()
                accepted.close()
            }
        }
    }

    private companion object {
        val IAP2_MARKER = byteArrayOf(0xff.toByte(), 0x55, 0x02, 0x00, 0xee.toByte(), 0x10)

        fun syncAckPacket(maxOutgoing: Int): ByteArray {
            val sync = Iap2LinkEngine.SynchronizationPayload(
                maxOutgoing = maxOutgoing,
                maxLength = 4096,
                retransmissionTimeoutMillis = 2_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 4,
                maxAcknowledgements = 3,
                sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)),
            )
            val payload = sync.encode()
            val length = 9 + payload.size + 1
            val header = byteArrayOf(
                0xff.toByte(), 0x5a, (length ushr 8).toByte(), length.toByte(),
                0xc0.toByte(), 1, 99, 0, 0,
            )
            header[8] = checksum(header.copyOf(8)).toByte()
            return header + payload + checksum(payload).toByte()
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
