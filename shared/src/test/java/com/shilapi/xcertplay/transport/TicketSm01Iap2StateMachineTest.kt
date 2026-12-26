package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketSm01Iap2StateMachineTest {
    @Test
    fun deadEngineStopsQueueDrainWithoutInfiniteLoop() {
        val config = Iap2LinkConfig(maximumPendingOutputBytes = 40)
        val engine = negotiatedEngine(maxOutgoing = 2, config = config)
        // Queue 3 packets: first two sent (filling window), third queued.
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, ByteArray(10) { 1 }, 10)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, ByteArray(10) { 2 }, 11)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, ByteArray(10) { 3 }, 12)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, ByteArray(10) { 4 }, 13)
        // Leave output unconsumed so draining triggers maximumPendingOutputBytes -> State.DEAD.
        engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 101, sessionId = 0, payload = null), 20)
        val events = drainEvents(engine)
        assertTrue(events.any { it is Iap2LinkEngine.Event.Dead })
        assertFalse(engine.writable())
    }

    @Test
    fun retransmittedSynAckInNormalStateIsAcknowledged() {
        val engine = negotiatedEngine(maxOutgoing = 4)
        val sync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 4,
            maxLength = 4096,
            retransmissionTimeoutMillis = 1_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 4,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)),
        )
        engine.feed(packet(control = 0xc0, sequence = 1, acknowledgement = 99, sessionId = 0, payload = sync.encode()), 10)
        val out = engine.takeOutput()
        assertTrue("NORMAL state must re-ACK retransmitted SYN+ACK", out.isNotEmpty())
        assertEquals(9, out.size)
        assertEquals(0x40, out[4].toInt() and 0xff)
    }

    @Test
    fun dataFrameBeforeNormalStateIsIgnored() {
        val engine = Iap2LinkEngine()
        engine.start(wiredInitiator = true, nowMillis = 0)
        engine.takeOutput()
        // Send data frame while still NEGOTIATING (before SYN+ACK).
        engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 99, sessionId = 10, payload = byteArrayOf(7, 8)), 5)
        val events = drainEvents(engine)
        assertFalse(events.any { it is Iap2LinkEngine.Event.Control })
        assertNull(engine.nextDeadlineMillis()?.takeIf { it == 505L })
    }

    @Test
    fun maxOutgoingZeroIsRejectedAsUnusable() {
        val engine = Iap2LinkEngine()
        engine.start(wiredInitiator = true, nowMillis = 0)
        engine.takeOutput()
        val sync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 0,
            maxLength = 4096,
            retransmissionTimeoutMillis = 1_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 4,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)),
        )
        engine.feed(packet(control = 0xc0, sequence = 1, acknowledgement = 99, sessionId = 0, payload = sync.encode()), 1)
        val events = drainEvents(engine)
        assertTrue(events.any { it is Iap2LinkEngine.Event.Dead })
    }

    @Test
    fun outOfWindowAckDoesNotWipeUnacknowledgedPackets() {
        val engine = negotiatedEngine(maxOutgoing = 4, retransmissionTimeoutMillis = 1_000)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(1), 10)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(2), 11)
        engine.takeOutput()

        // Bogus ACK seq=50 (far outside 99..101).
        engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 50, sessionId = 0, payload = null), 20)
        @Suppress("UNCHECKED_CAST")
        val unacked = Iap2LinkEngine::class.java.getDeclaredField("unacknowledged")
            .apply { isAccessible = true }
            .get(engine) as List<*>
        assertEquals(2, unacked.size)
    }

    @Test
    fun maxRetransmissionsPerformsExactCountAndZeroRtoDoesNotKillImmediately() {
        val engine = negotiatedEngine(maxOutgoing = 4, retransmissionTimeoutMillis = 0, maxRetransmissions = 1)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(9), 100)
        engine.takeOutput()

        // At same timestamp 100ms, clamped 1ms RTO must not expire yet.
        engine.advanceTime(100)
        assertFalse(drainEvents(engine).any { it is Iap2LinkEngine.Event.Dead })

        // First expiry at 101ms sends the 1 permitted retransmission (must NOT die yet).
        engine.advanceTime(101)
        val retx = engine.takeOutput()
        assertTrue("expected 1 retransmission before dying", retx.isNotEmpty())
        assertFalse(drainEvents(engine).any { it is Iap2LinkEngine.Event.Dead })

        // Second expiry at 102ms kills the link.
        engine.advanceTime(102)
        assertTrue(drainEvents(engine).any { it is Iap2LinkEngine.Event.Dead })
    }

    @Test
    fun extendedAckRefreshesPacketDeadline() {
        val engine = negotiatedEngine(maxOutgoing = 4, retransmissionTimeoutMillis = 1_000, maxRetransmissions = 3)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(1), 100)
        engine.takeOutput()
        assertEquals(1_100L, engine.nextDeadlineMillis())

        // EACK for seq 100 arrives at t=500 -> deadline must refresh to 1500ms.
        engine.feed(packet(control = 0x60, sequence = 1, acknowledgement = 99, sessionId = 0, payload = byteArrayOf(100)), 500)
        engine.takeOutput()
        assertEquals(1_500L, engine.nextDeadlineMillis())
    }

    @Test
    fun falseSyncHeaderRescansFromNextByteWithoutDroppingValidFrame() {
        val engine = negotiatedEngine(maxOutgoing = 4)
        val valid = packet(control = 0x40, sequence = 2, acknowledgement = 99, sessionId = 10, payload = byteArrayOf(42))
        // Inject 0xFF 0x5A + 1 garbage byte directly before a real frame header (0x02 avoids accidental checksum 0).
        val corrupted = byteArrayOf(0xff.toByte(), 0x5a, 0x02) + valid
        engine.feed(corrupted, 10)
        val events = drainEvents(engine)
        val received = events.filterIsInstance<Iap2LinkEngine.Event.Control>()
        assertEquals(1, received.size)
        assertEquals(listOf(42.toByte()), received.single().bytes.toList())
    }

    @Test
    fun wirelessControlDeadlineUsesShortPollWhenExtended() {
        var now = 0L
        val deadline = WirelessControlDeadline(timeoutMillis = 1_000L, nowNanos = { now })
        now = 2_000L * 1_000_000L
        assertEquals(5_000L, deadline.remainingMillis(keepAlive = { true }))
        assertEquals(5_000L, deadline.remainingMillis(keepAlive = { true }))
        assertEquals(0L, deadline.remainingMillis(keepAlive = { false }))
    }

    @Test
    fun malformedWirelessUpdateDoesNotAbortControlLoop() {
        val malformed = Iap2Frame(0x4e0d, byteArrayOf(0x00, 0x01)) // truncated TLV
        val malformedTransport = Iap2Frame(0x4e0e, byteArrayOf(0x00, 0x01)) // truncated TLV
        val queue = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
                malformed,
                malformedTransport,
            ),
        )
        val progress = mutableListOf<String>()
        val session = org.mockito.Mockito.mock(com.shilapi.xcertplay.iap2.session.Iap2Session::class.java)
        org.mockito.Mockito.`when`(session.awaitReady(org.mockito.ArgumentMatchers.anyLong())).thenReturn(true)
        org.mockito.Mockito.`when`(session.recv(org.mockito.ArgumentMatchers.anyLong())).thenAnswer {
            if (queue.isEmpty()) null else queue.removeFirst()
        }
        org.mockito.Mockito.`when`(session.isClosed).thenAnswer { queue.isEmpty() }
        val client = Iap2WirelessControlClient(
            session = session,
            mfi = org.mockito.Mockito.mock(com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient::class.java),
        )
        val result = runCatching {
            client.run(
                identification = Iap2IdentificationConfig(
                    name = "test",
                    modelIdentifier = "test",
                    manufacturer = "test",
                    serialNumber = "test",
                    firmwareVersion = "1",
                    hardwareVersion = "1",
                    wireless = Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "LIVI"),
                ),
                endpoint = Iap2WirelessCarPlayEndpoint(
                    ssid = "s", passphrase = "p", channel = 36, security = Iap2WirelessSecurity.WPA3_TRANSITION,
                    ipAddresses = listOf("192.168.49.1"), airPlayPort = 7000,
                    deviceIdentifier = "00:11:22:33:44:55", publicKey = "00", sourceVersion = "366.0",
                ),
                timeoutMillis = 1_000L,
                onProgress = { progress += it },
                requireStartSession = false,
            )
        }
        assertTrue("expected graceful return on malformed 0x4e0d/0x4e0e, got $result", result.isSuccess)
        assertTrue("expected 0x4e0d malformed diagnostic, got $progress", progress.any { it.contains("0x4e0d malformed") })
        assertTrue("expected 0x4e0e malformed diagnostic, got $progress", progress.any { it.contains("0x4e0e malformed") })
    }

    private fun negotiatedEngine(
        maxOutgoing: Int,
        maxAcknowledgements: Int = 3,
        retransmissionTimeoutMillis: Int = 2_000,
        maxRetransmissions: Int = 4,
        config: Iap2LinkConfig = Iap2LinkConfig(),
    ): Iap2LinkEngine {
        val engine = Iap2LinkEngine(config)
        engine.start(wiredInitiator = true, nowMillis = 0)
        engine.takeOutput()
        val sync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = maxOutgoing,
            maxLength = 4096,
            retransmissionTimeoutMillis = retransmissionTimeoutMillis,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = maxRetransmissions,
            maxAcknowledgements = maxAcknowledgements,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)),
        )
        engine.feed(packet(control = 0xc0, sequence = 1, acknowledgement = 99, sessionId = 0, payload = sync.encode()), 1)
        drainEvents(engine)
        engine.takeOutput()
        return engine
    }

    private fun drainEvents(engine: Iap2LinkEngine): List<Iap2LinkEngine.Event> = buildList {
        while (true) {
            add(engine.pollEvent() ?: break)
        }
    }

    private fun packet(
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

    private fun checksum(bytes: ByteArray): Int = (-bytes.sumOf { it.toInt() and 0xff }) and 0xff
}
