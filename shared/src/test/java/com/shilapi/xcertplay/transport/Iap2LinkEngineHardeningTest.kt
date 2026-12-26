package com.shilapi.xcertplay.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2LinkEngineHardeningTest {
    @Test
    fun outboundWindowAllowsExactMaxOutgoingAndPreservesFifoQueueOrder() {
        val engine = negotiatedEngine(maxOutgoing = 2, maxAcknowledgements = 2)

        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(1), 10)
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(2), 11)
        // Third packet must queue at exact maxOutgoing = 2 instead of sending 3 in flight.
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(3), 12)
        // Fourth packet must also queue behind packet 3 even after ACK frees 1 slot later.
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(4), 13)

        assertFalse(engine.writable())
        val sentFrames = splitFrames(engine.takeOutput())
        assertEquals(2, sentFrames.size)
        assertEquals(byteArrayOf(1).toList(), sentFrames[0].payload().toList())
        assertEquals(byteArrayOf(2).toList(), sentFrames[1].payload().toList())

        // ACK first packet (seq 100): opens 1 slot; packet 3 must drain before packet 4.
        engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 100, sessionId = 0, payload = null), 20)
        val afterFirstAck = splitFrames(engine.takeOutput())
        assertEquals(1, afterFirstAck.size)
        assertEquals(byteArrayOf(3).toList(), afterFirstAck[0].payload().toList())
        assertFalse(engine.writable())

        // ACK second packet (seq 101): opens 1 slot; packet 4 drains cleanly.
        engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 101, sessionId = 0, payload = null), 30)
        val afterSecondAck = splitFrames(engine.takeOutput())
        assertEquals(1, afterSecondAck.size)
        assertEquals(byteArrayOf(4).toList(), afterSecondAck[0].payload().toList())
    }

    @Test
    fun subsequentSendsDoNotPushBackEarlierPacketRetransmitDeadline() {
        val engine = negotiatedEngine(maxOutgoing = 8, retransmissionTimeoutMillis = 1_000)

        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(1), 100)
        engine.takeOutput()
        assertEquals(1_100L, engine.nextDeadlineMillis())

        // Sending another packet later must preserve the earliest unacked deadline (1_100L, not 1_500L).
        engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(2), 500)
        engine.takeOutput()
        assertEquals(1_100L, engine.nextDeadlineMillis())
    }

    @Test
    fun ackPruningUsesMaxOutgoingSlackRatherThanMaxAcknowledgements() {
        val engine = negotiatedEngine(maxOutgoing = 20, maxAcknowledgements = 2)

        for (i in 1..16) {
            engine.sendSession(Iap2LinkEngine.CONTROL_SESSION_ID, byteArrayOf(i.toByte()), 10L + i)
        }
        engine.takeOutput()

        // ACK seq 100 only; seqs 101..115 (distance 1..15) must all remain unacknowledged.
        engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 100, sessionId = 0, payload = null), 100)
        @Suppress("UNCHECKED_CAST")
        val unacked = Iap2LinkEngine::class.java.getDeclaredField("unacknowledged")
            .apply { isAccessible = true }
            .get(engine) as List<*>
        assertEquals(15, unacked.size)
    }

    @Test
    fun pureAckFramesDoNotIncrementAccumulatedAcksOrTriggerAckLoop() {
        val engine = negotiatedEngine(maxOutgoing = 8, maxAcknowledgements = 2)

        repeat(5) {
            engine.feed(packet(control = 0x40, sequence = 1, acknowledgement = 99, sessionId = 0, payload = null), 10L + it)
        }
        assertEquals(0, engine.takeOutput().size)

        // Two data frames from peer (matching maxAcknowledgements = 2) still emit an ACK.
        engine.feed(packet(control = 0x40, sequence = 2, acknowledgement = 99, sessionId = 10, payload = byteArrayOf(1)), 20)
        engine.feed(packet(control = 0x40, sequence = 3, acknowledgement = 99, sessionId = 10, payload = byteArrayOf(2)), 21)
        val output = engine.takeOutput()
        assertTrue("data frames must still trigger ACK", output.isNotEmpty())
    }

    private fun negotiatedEngine(
        maxOutgoing: Int,
        maxAcknowledgements: Int = 3,
        retransmissionTimeoutMillis: Int = 2_000,
    ): Iap2LinkEngine {
        val engine = Iap2LinkEngine()
        engine.start(wiredInitiator = true, nowMillis = 0)
        engine.takeOutput()
        val sync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = maxOutgoing,
            maxLength = 4096,
            retransmissionTimeoutMillis = retransmissionTimeoutMillis,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 4,
            maxAcknowledgements = maxAcknowledgements,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)),
        )
        engine.feed(packet(control = 0xc0, sequence = 1, acknowledgement = 99, sessionId = 0, payload = sync.encode()), 1)
        while (engine.pollEvent() != null) Unit
        engine.takeOutput()
        return engine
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

    private fun splitFrames(bytes: ByteArray): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (offset + 4 <= bytes.size) {
            val length = ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
            frames += bytes.copyOfRange(offset, offset + length)
            offset += length
        }
        return frames
    }

    private fun ByteArray.payload(): ByteArray = copyOfRange(9, size - 1)

    private fun checksum(bytes: ByteArray): Int = (-bytes.sumOf { it.toInt() and 0xff }) and 0xff
}
