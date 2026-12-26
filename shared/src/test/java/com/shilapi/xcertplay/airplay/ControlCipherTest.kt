package com.shilapi.xcertplay.airplay

import org.bouncycastle.crypto.InvalidCipherTextException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.AEADBadTagException
import kotlin.random.Random

class ControlCipherTest {
    private val random = Random(2026)

    @Test
    fun encryptAndDecryptRoundTripAcrossEmptySmallExactAndMultiChunkBoundaries() {
        val readKey = random.nextBytes(32)
        val writeKey = random.nextBytes(32)
        val sender = ControlCipher(readKey = readKey, writeKey = writeKey)
        val receiver = ControlCipher(readKey = writeKey, writeKey = readKey)
        val streamReceiver = ControlCipher(readKey = writeKey, writeKey = readKey)

        val sizes = listOf(0, 1, 24, 187, 0x3fff, 0x4000, 0x4001, 2 * 0x4000, 2 * 0x4000 + 137)
        val expectedFrames = listOf(1, 1, 1, 1, 1, 1, 2, 2, 3)

        var expectedWriteCounter = 0L
        for ((index, size) in sizes.withIndex()) {
            val payload = random.nextBytes(size)
            val wire = sender.encrypt(payload)
            val frames = expectedFrames[index]
            assertEquals("wire size for payload $size", size + frames * 18, wire.size)

            // Verify 2-byte LE frame headers sum to payload size and each chunk is <= 0x4000.
            var cursor = 0
            var parsedFrames = 0
            var totalPayload = 0
            while (cursor < wire.size) {
                val chunkLen = (wire[cursor].toInt() and 0xff) or ((wire[cursor + 1].toInt() and 0xff) shl 8)
                assertTrue("chunkLen $chunkLen > 0x4000", chunkLen <= 0x4000)
                totalPayload += chunkLen
                cursor += 2 + chunkLen + 16
                parsedFrames++
            }
            assertEquals(wire.size, cursor)
            assertEquals(frames, parsedFrames)
            assertEquals(size, totalPayload)

            // Verify one-shot decrypt().
            val decrypted = receiver.decrypt(wire)
            assertEquals(0, decrypted.rest.size)
            assertArrayEquals("round-trip payload size $size", payload, decrypted.data)

            // Verify streaming decryptInto() across unaligned slices.
            val encBuf = CompactingByteBuffer()
            val plainBuf = CompactingByteBuffer()
            var pos = 0
            while (pos < wire.size) {
                val end = minOf(pos + 257, wire.size)
                encBuf.append(wire, pos, end - pos)
                pos = end
                val consumed = streamReceiver.decryptInto(encBuf.data, encBuf.head, encBuf.size, plainBuf)
                encBuf.consume(consumed)
            }
            assertEquals(0, encBuf.size)
            assertArrayEquals("stream round-trip payload size $size", payload, plainBuf.copyBytes())

            // Verify independent tag authenticity against exact nonce counter progression.
            var verifyPos = 0
            var chunkOffset = 0
            repeat(frames) {
                val chunkLen = (wire[verifyPos].toInt() and 0xff) or ((wire[verifyPos + 1].toInt() and 0xff) shl 8)
                val opened = AirPlayCrypto.chachaOpen(
                    key = writeKey,
                    nonce = AirPlayCrypto.nonce64(expectedWriteCounter),
                    ciphertextAndTag = wire.copyOfRange(verifyPos + 2, verifyPos + 2 + chunkLen + 16),
                    aad = wire.copyOfRange(verifyPos, verifyPos + 2),
                )
                assertArrayEquals(payload.copyOfRange(chunkOffset, chunkOffset + chunkLen), opened)
                expectedWriteCounter++
                verifyPos += 2 + chunkLen + 16
                chunkOffset += chunkLen
            }
        }
    }

    @Test
    fun tamperedHeaderCiphertextOrTagFailsAuthentication() {
        val readKey = random.nextBytes(32)
        val writeKey = random.nextBytes(32)
        val sender = ControlCipher(readKey = readKey, writeKey = writeKey)
        val wire = sender.encrypt(random.nextBytes(200))

        // Tamper ciphertext byte
        val badCt = wire.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }
        assertAuthFailure { ControlCipher(readKey = writeKey, writeKey = readKey).decrypt(badCt) }

        // Tamper Poly1305 tag byte
        val badTag = wire.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0x80).toByte() }
        assertAuthFailure { ControlCipher(readKey = writeKey, writeKey = readKey).decrypt(badTag) }

        // Tamper length header AAD (keeping buffer long enough so frame parses and fails tag check)
        val badAad = (wire.copyOf() + ByteArray(256)).also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertAuthFailure { ControlCipher(readKey = writeKey, writeKey = readKey).decrypt(badAad) }
    }

    @Test
    fun encryptRoutesThroughNativeSliceSealWhenPlatformCipherIsAbsent() {
        @Suppress("UNCHECKED_CAST")
        val platformState = AirPlayCrypto::class.java
            .getDeclaredField("platformState").apply { isAccessible = true }.get(null) as ThreadLocal<Any?>
        val savedState = platformState.get()
        val savedSeal = AirPlayCrypto.nativeSealFn
        val savedSealSlice = AirPlayCrypto.nativeSealSliceFn
        val wholeSealCalls = intArrayOf(0)
        val sliceSealCalls = intArrayOf(0)
        try {
            platformState.set(null)
            AirPlayCrypto.nativeSealFn = { key, nonce, plain, aad ->
                wholeSealCalls[0] += 1
                AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plain, aad)
            }
            AirPlayCrypto.nativeSealSliceFn = AirPlayCrypto.NativeSealSlice { k, n, p, pOff, pLen, a, aOff, aLen, out, outOff ->
                sliceSealCalls[0] += 1
                AirPlayCrypto.chachaSealBouncyCastleInto(k, n, p, pOff, pLen, a, aOff, aLen, out, outOff)
            }

            val readKey = random.nextBytes(32)
            val writeKey = random.nextBytes(32)
            val sender = ControlCipher(readKey = readKey, writeKey = writeKey)
            val receiver = ControlCipher(readKey = writeKey, writeKey = readKey)

            for (size in listOf(0, 187, 0x4000, 2 * 0x4000 + 5)) {
                val payload = random.nextBytes(size)
                val encrypted = sender.encrypt(payload)
                assertEquals("NativeC", AirPlayCrypto.chachaImplementation)
                assertArrayEquals(payload, receiver.decrypt(encrypted).data)
            }
            assertEquals("ControlCipher.encrypt must not use allocating chachaSeal", 0, wholeSealCalls[0])
            assertEquals("Expected 1 + 1 + 1 + 3 native slice seal calls", 6, sliceSealCalls[0])
        } finally {
            AirPlayCrypto.nativeSealFn = savedSeal
            AirPlayCrypto.nativeSealSliceFn = savedSealSlice
            platformState.set(savedState)
        }
    }

    @Test
    fun encryptIntoReusesDirtyBufferAtNonZeroOffsetsAndRejectsInvalidBoundsWithoutAdvancingCounter() {
        val readKey = random.nextBytes(32)
        val writeKey = random.nextBytes(32)
        val intoSender = ControlCipher(readKey = readKey, writeKey = writeKey)
        val refSender = ControlCipher(readKey = readKey, writeKey = writeKey)
        val receiver = ControlCipher(readKey = writeKey, writeKey = readKey)
        val reusableOut = ByteArray(2 * 0x4000 + 1024)

        for (size in listOf(0, 48, 0x4000, 0x4000 + 99)) {
            val payload = random.nextBytes(size)
            val paddedSrc = ByteArray(13 + size + 7) { 0x3A }
            payload.copyInto(paddedSrc, 13)
            val outOffset = 11
            val expectedLen = intoSender.encryptedSize(size)

            reusableOut.fill(0xCC.toByte())
            val written = intoSender.encryptInto(paddedSrc, 13, size, reusableOut, outOffset)
            assertEquals(expectedLen, written)

            // Verify surrounding sentinel bytes were not clobbered.
            for (i in 0 until outOffset) assertEquals(0xCC.toByte(), reusableOut[i])
            for (i in outOffset + written until outOffset + written + 8) {
                assertEquals(0xCC.toByte(), reusableOut[i])
            }

            val expectedWire = refSender.encrypt(payload)
            assertArrayEquals(expectedWire, reusableOut.copyOfRange(outOffset, outOffset + written))
            assertArrayEquals(payload, receiver.decrypt(reusableOut.copyOfRange(outOffset, outOffset + written)).data)
        }

        // Invalid / overflowing / overlapping bounds must fail without advancing writeCounter.
        val sample = random.nextBytes(64)
        val tinyOut = ByteArray(17)
        assertIllegalArgument { intoSender.encryptedSize(-1) }
        assertIllegalArgument { intoSender.encryptInto(sample, -1, 1, reusableOut, 0) }
        assertIllegalArgument { intoSender.encryptInto(sample, 0, -1, reusableOut, 0) }
        assertIllegalArgument { intoSender.encryptInto(sample, Int.MAX_VALUE, 1, reusableOut, 0) }
        assertIllegalArgument { intoSender.encryptInto(sample, 0, 0, tinyOut, 0) }
        assertIllegalArgument { intoSender.encryptInto(sample, 0, 1, reusableOut, Int.MAX_VALUE) }
        assertIllegalArgument { intoSender.encryptInto(reusableOut, 10, 32, reusableOut, 20) }

        // Next valid call must still stay in lock-step with refSender and receiver.
        val followUp = random.nextBytes(33)
        val followUpWire = intoSender.encrypt(followUp)
        assertArrayEquals(refSender.encrypt(followUp), followUpWire)
        assertArrayEquals(followUp, receiver.decrypt(followUpWire).data)
    }

    private fun assertAuthFailure(block: () -> Unit) {
        try {
            block()
        } catch (_: AEADBadTagException) {
            return
        } catch (_: InvalidCipherTextException) {
            return
        }
        fail("expected authentication failure")
    }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("expected IllegalArgumentException")
    }
}
