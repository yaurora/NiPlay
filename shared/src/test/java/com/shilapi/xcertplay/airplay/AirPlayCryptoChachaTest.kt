package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.bouncycastle.crypto.InvalidCipherTextException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import kotlin.random.Random

class AirPlayCryptoChachaTest {
    private val random = Random(7)
    private fun bytes(size: Int) = random.nextBytes(size)

    @Test fun rfc8439VectorSealsTheSame() {
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("070000004041424344454647")
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val plaintext = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip " +
            "for the future, sunscreen would be it.").toByteArray(Charsets.US_ASCII)
        val sealed = AirPlayCrypto.chachaSeal(key, nonce, plaintext, aad)
        assertEquals("1ae10b594f09e26a7e902ecbd0600691", sealed.copyOfRange(sealed.size - 16, sealed.size).hex())
        assertArrayEquals(plaintext, AirPlayCrypto.chachaOpen(key, nonce, sealed, aad))
    }

    @Test fun platformAndBouncyCastleOpenEachOther() {
        // Cover the old Android array path and the newer native direct-buffer path.
        for (direct in listOf(false, true)) for (size in listOf(0, 1, 63, 64, 65, 1400, 500_000, 17, 300_000, 2_000_001, 0)) {
            val key = bytes(32)
            val nonce = AirPlayCrypto.nonce64(size.toLong())
            val aad = if (size % 2 == 0) ByteArray(0) else bytes(12)
            val plaintext = bytes(size)
            // Call the platform path itself, so a silent fallback to BouncyCastle fails here.
            val sealed = AirPlayCrypto.platformChacha(Cipher.ENCRYPT_MODE, key, nonce, plaintext, aad, direct)
            assertNotNull("platform ChaCha20-Poly1305 refused to seal $size bytes", sealed)
            assertNotEquals("BouncyCastle", AirPlayCrypto.chachaImplementation)
            assertArrayEquals(AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plaintext, aad), sealed)
            assertArrayEquals(plaintext, AirPlayCrypto.chachaOpenBouncyCastle(key, nonce, sealed!!, aad))
            val bouncySealed = AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plaintext, aad)
            assertArrayEquals(plaintext, AirPlayCrypto.platformChacha(Cipher.DECRYPT_MODE, key, nonce, bouncySealed, aad, direct))
            assertArrayEquals(plaintext, AirPlayCrypto.chachaOpen(key, nonce, sealed, aad))
        }
    }

    @Test fun aChangedByteOrAadFailsToOpen() {
        val key = bytes(32)
        val nonce = AirPlayCrypto.nonce64(1)
        val aad = bytes(8)
        val sealed = AirPlayCrypto.chachaSeal(key, nonce, bytes(100), aad)
        val tampered = sealed.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertFails { AirPlayCrypto.chachaOpen(key, nonce, tampered, aad) }
        assertFails { AirPlayCrypto.chachaOpen(key, nonce, sealed, bytes(8)) }
        for (direct in listOf(false, true)) {
            assertFails { AirPlayCrypto.platformChacha(Cipher.DECRYPT_MODE, key, nonce, tampered, aad, direct) }
            assertArrayEquals(AirPlayCrypto.chachaOpenBouncyCastle(key, nonce, sealed, aad),
                AirPlayCrypto.platformChacha(Cipher.DECRYPT_MODE, key, nonce, sealed, aad, direct))
        }
        // A failed tag must not leave the per-thread cipher unusable.
        assertArrayEquals(AirPlayCrypto.chachaOpenBouncyCastle(key, nonce, sealed, aad),
            AirPlayCrypto.chachaOpen(key, nonce, sealed, aad))
    }

    @Test fun sealingTheSameKeyAndNonceTwiceStillWorks() {
        val key = bytes(32)
        val nonce = AirPlayCrypto.nonceLabel("PV-Msg02")
        val first = AirPlayCrypto.chachaSeal(key, nonce, byteArrayOf(1, 2, 3))
        assertArrayEquals(first, AirPlayCrypto.chachaSeal(key, nonce, byteArrayOf(1, 2, 3)))
        assertEquals("BouncyCastle", AirPlayCrypto.chachaImplementation)
        assertArrayEquals(byteArrayOf(1, 2, 3), AirPlayCrypto.chachaOpen(key, nonce, first))
        assertNotEquals("BouncyCastle", AirPlayCrypto.chachaImplementation)
    }

    @Test fun absentPlatformFallsBackWithoutAcceptingATamperedTag() {
        val state = platformState()
        val saved = state.get()
        state.set(null)
        try {
            val key = bytes(32)
            val nonce = AirPlayCrypto.nonce64(2)
            val aad = bytes(8)
            val plain = bytes(128)
            val sealed = AirPlayCrypto.chachaSeal(key, nonce, plain, aad)
            assertEquals("BouncyCastle", AirPlayCrypto.chachaImplementation)
            assertArrayEquals(AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plain, aad), sealed)
            assertArrayEquals(plain, AirPlayCrypto.chachaOpen(key, nonce, sealed, aad))
            val tampered = sealed.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            try {
                AirPlayCrypto.chachaOpen(key, nonce, tampered, aad)
                fail("fallback accepted a changed tag")
            } catch (_: InvalidCipherTextException) { }
        } finally { state.set(saved) }
    }

    @Test fun largeFramesDoNotRetainLargeDirectBuffers() {
        val key = bytes(32)
        val nonce = AirPlayCrypto.nonce64(3)
        val plain = bytes(2_000_001)
        val sealed = AirPlayCrypto.platformChacha(Cipher.ENCRYPT_MODE, key, nonce, plain, ByteArray(0), true)
        assertNotNull(sealed)
        assertArrayEquals(plain,
            AirPlayCrypto.platformChacha(Cipher.DECRYPT_MODE, key, nonce, sealed!!, ByteArray(0), true))
        val state = platformState().get()!!
        for (field in listOf("input", "output")) {
            val retained = state.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(state) as ByteBuffer
            assertTrue("retained $field buffer exceeded the per-thread cap", retained.capacity() <= 1024 * 1024)
        }
    }

    @Test fun concurrentCallsKeepKeysAadAndBuffersOnTheirOwnThread() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val workers = (0..3).map { worker ->
                pool.submit {
                    val key = ByteArray(32) { worker.toByte() }
                    val aad = byteArrayOf(worker.toByte())
                    repeat(20) { counter ->
                        val plain = ByteArray(if (counter % 2 == 0) 128 else 65_537) { (worker + it).toByte() }
                        val nonce = AirPlayCrypto.nonce64(counter.toLong())
                        val direct = worker % 2 == 0
                        val sealed = AirPlayCrypto.platformChacha(Cipher.ENCRYPT_MODE, key, nonce, plain, aad, direct)
                        assertNotNull(sealed)
                        assertArrayEquals(plain,
                            AirPlayCrypto.platformChacha(Cipher.DECRYPT_MODE, key, nonce, sealed!!, aad, direct))
                    }
                }
            }
            workers.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
    }

    @Test fun nativeChachaIsUsedBeforeBouncyCastleWhenPlatformCipherIsAbsent() {
        val state = platformState()
        val savedState = state.get()
        val savedSeal = AirPlayCrypto.nativeSealFn
        val savedOpen = AirPlayCrypto.nativeOpenFn
        val sealCalled = intArrayOf(0)
        val openCalled = intArrayOf(0)
        try {
            state.set(null)
            AirPlayCrypto.nativeSealFn = { key, nonce, plain, aad ->
                sealCalled[0] += 1
                AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plain, aad)
            }
            AirPlayCrypto.nativeOpenFn = { key, nonce, ct, aad ->
                openCalled[0] += 1
                AirPlayCrypto.chachaOpenBouncyCastle(key, nonce, ct, aad)
            }
            val key = ByteArray(32) { it.toByte() }
            val nonce = AirPlayCrypto.nonce64(9)
            val plain = "native-frame".encodeToByteArray()
            val aad = "aad".encodeToByteArray()

            val sealed = AirPlayCrypto.chachaSeal(key, nonce, plain, aad)
            assertEquals("NativeC", AirPlayCrypto.chachaImplementation)
            assertArrayEquals(plain, AirPlayCrypto.chachaOpen(key, nonce, sealed, aad))
            assertEquals("NativeC", AirPlayCrypto.chachaImplementation)
            assertEquals(1, sealCalled[0])
            assertEquals(1, openCalled[0])
        } finally {
            AirPlayCrypto.nativeSealFn = savedSeal
            AirPlayCrypto.nativeOpenFn = savedOpen
            state.set(savedState)
        }
    }

    @Test fun writeNonce64MatchesNonce64WithoutAllocating() {
        val out = ByteArray(12) { 0x5a }
        for (counter in listOf(0L, 1L, 0x0102030405060708L, -1L)) {
            AirPlayCrypto.writeNonce64(counter, out)
            assertArrayEquals(AirPlayCrypto.nonce64(counter), out)
        }
    }

    @Test fun chachaOpenIntoDecryptsSlicesAcrossPlatformNativeAndBouncyCastle() {
        val key = bytes(32)
        val nonce = AirPlayCrypto.nonce64(42)
        val plain = bytes(300)
        val aad = bytes(12)
        val sealed = AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plain, aad)

        val paddedCt = ByteArray(10 + sealed.size + 7) { 0x11 }
        sealed.copyInto(paddedCt, 10)
        val paddedAad = ByteArray(5 + aad.size + 3) { 0x22 }
        aad.copyInto(paddedAad, 5)
        val tamperedCt = paddedCt.copyOf().also { it[10 + sealed.lastIndex] = (it[10 + sealed.lastIndex].toInt() xor 1).toByte() }

        // 1. Platform path (both array and direct-buffer modes)
        for (direct in listOf(false, true)) {
            val out = ByteArray(8 + plain.size + 4) { 0x33 }
            val written = AirPlayCrypto.platformChachaSlice(
                key, nonce, paddedCt, 10, sealed.size, paddedAad, 5, aad.size, out, 8, direct,
            )
            assertEquals(plain.size, written)
            assertArrayEquals(plain, out.copyOfRange(8, 8 + plain.size))
            assertFails {
                AirPlayCrypto.platformChachaSlice(
                    key, nonce, tamperedCt, 10, sealed.size, paddedAad, 5, aad.size, out, 8, direct,
                )
            }
        }

        // 2. Native slice hook + BouncyCastle slice fallback when platform cipher is absent
        val state = platformState()
        val savedState = state.get()
        val savedOpenSlice = AirPlayCrypto.nativeOpenSliceFn
        val nativeCalls = intArrayOf(0)
        try {
            state.set(null)
            AirPlayCrypto.nativeOpenSliceFn = { k, n, ct, ctOff, ctLen, a, aOff, aLen, out, outOff ->
                nativeCalls[0] += 1
                AirPlayCrypto.chachaOpenBouncyCastleInto(k, n, ct, ctOff, ctLen, a, aOff, aLen, out, outOff)
            }
            val nativeOut = ByteArray(6 + plain.size + 2)
            assertEquals(
                plain.size,
                AirPlayCrypto.chachaOpenInto(
                    key, nonce, paddedCt, 10, sealed.size, paddedAad, 5, aad.size, nativeOut, 6,
                ),
            )
            assertEquals("NativeC", AirPlayCrypto.chachaImplementation)
            assertEquals(1, nativeCalls[0])
            assertArrayEquals(plain, nativeOut.copyOfRange(6, 6 + plain.size))

            AirPlayCrypto.nativeOpenSliceFn = { _, _, _, _, _, _, _, _, _, _ -> null }
            val bcOut = ByteArray(4 + plain.size + 5)
            assertEquals(
                plain.size,
                AirPlayCrypto.chachaOpenInto(
                    key, nonce, paddedCt, 10, sealed.size, paddedAad, 5, aad.size, bcOut, 4,
                ),
            )
            assertEquals("BouncyCastle", AirPlayCrypto.chachaImplementation)
            assertArrayEquals(plain, bcOut.copyOfRange(4, 4 + plain.size))
            try {
                AirPlayCrypto.chachaOpenInto(
                    key, nonce, tamperedCt, 10, sealed.size, paddedAad, 5, aad.size, bcOut, 4,
                )
                fail("BouncyCastle slice fallback accepted a tampered tag")
            } catch (_: InvalidCipherTextException) { }
        } finally {
            AirPlayCrypto.nativeOpenSliceFn = savedOpenSlice
            state.set(savedState)
        }
    }

    @Test fun chachaSealIntoUsesNativeSliceBeforeBouncyCastleWhenPlatformCipherIsAbsent() {
        val state = platformState()
        val savedState = state.get()
        val savedSealSlice = AirPlayCrypto.nativeSealSliceFn
        try {
            state.set(null)
            val key = bytes(32)
            for ((plainSize, aadSize, sameAadAndOut) in listOf(
                Triple(0, 0, false),
                Triple(0, 8, true),
                Triple(1, 0, false),
                Triple(64, 2, true),
                Triple(320, 8, true),
                Triple(4080, 12, false),
                Triple(4097, 2, true),
            )) {
                val nonce = AirPlayCrypto.nonce64(plainSize.toLong() + aadSize * 31L)
                val plain = bytes(plainSize)
                val aad = bytes(aadSize)
                val expected = AirPlayCrypto.chachaSealBouncyCastle(key, nonce, plain, aad)

                val paddedPlain = ByteArray(7 + plainSize + 5) { 0x41 }
                plain.copyInto(paddedPlain, 7)

                val nativeCalls = intArrayOf(0)
                AirPlayCrypto.nativeSealSliceFn = AirPlayCrypto.NativeSealSlice { k, n, p, pOff, pLen, a, aOff, aLen, out, outOff ->
                    nativeCalls[0] += 1
                    AirPlayCrypto.chachaSealBouncyCastleInto(k, n, p, pOff, pLen, a, aOff, aLen, out, outOff)
                }

                val out = ByteArray(9 + aadSize + expected.size + 4) { 0x55 }
                val aadArray: ByteArray
                val aadOffset: Int
                val outOffset: Int
                if (sameAadAndOut) {
                    aad.copyInto(out, 9)
                    aadArray = out
                    aadOffset = 9
                    outOffset = 9 + aadSize
                } else {
                    aadArray = ByteArray(3 + aadSize + 2) { 0x33 }.also { aad.copyInto(it, 3) }
                    aadOffset = 3
                    outOffset = 9
                }

                val written = AirPlayCrypto.chachaSealInto(
                    key = key,
                    nonce = nonce,
                    plaintext = paddedPlain,
                    plaintextOffset = 7,
                    plaintextLength = plainSize,
                    aad = aadArray,
                    aadOffset = aadOffset,
                    aadLength = aadSize,
                    output = out,
                    outputOffset = outOffset,
                )
                assertEquals(expected.size, written)
                assertEquals(1, nativeCalls[0])
                assertEquals("NativeC", AirPlayCrypto.chachaImplementation)
                assertArrayEquals(expected, out.copyOfRange(outOffset, outOffset + written))

                val opened = ByteArray(plainSize)
                val openedLen = AirPlayCrypto.chachaOpenInto(
                    key = key,
                    nonce = nonce,
                    ciphertextAndTag = out,
                    ctOffset = outOffset,
                    ctLength = written,
                    aad = aadArray,
                    aadOffset = aadOffset,
                    aadLength = aadSize,
                    output = opened,
                    outputOffset = 0,
                )
                assertEquals(plainSize, openedLen)
                assertArrayEquals(plain, opened)

                // Native slice failure (< 0) or malformed length falls back to BouncyCastle and updates implementation tag.
                for (badNativeReturn in listOf(-1, 0)) {
                    AirPlayCrypto.nativeSealSliceFn = AirPlayCrypto.NativeSealSlice { _, _, _, _, _, _, _, _, _, _ -> badNativeReturn }
                    val fallbackOut = ByteArray(out.size) { 0x22 }
                    if (sameAadAndOut) aad.copyInto(fallbackOut, 9)
                    val fallbackWritten = AirPlayCrypto.chachaSealInto(
                        key = key,
                        nonce = nonce,
                        plaintext = paddedPlain,
                        plaintextOffset = 7,
                        plaintextLength = plainSize,
                        aad = if (sameAadAndOut) fallbackOut else aadArray,
                        aadOffset = aadOffset,
                        aadLength = aadSize,
                        output = fallbackOut,
                        outputOffset = outOffset,
                    )
                    assertEquals(expected.size, fallbackWritten)
                    assertEquals("BouncyCastle", AirPlayCrypto.chachaImplementation)
                    assertArrayEquals(expected, fallbackOut.copyOfRange(outOffset, outOffset + fallbackWritten))
                }
            }
        } finally {
            AirPlayCrypto.nativeSealSliceFn = savedSealSlice
            state.set(savedState)
        }
    }

    @Test fun chachaSealIntoRejectsInvalidAndOverflowingBounds() {
        val key = bytes(32)
        val nonce = AirPlayCrypto.nonce64(1)
        val plain = ByteArray(16)
        val aad = ByteArray(8)
        val out = ByteArray(32)

        assertIllegalArgument { AirPlayCrypto.chachaSealInto(ByteArray(31), nonce, plain, 0, 16, aad, 0, 8, out, 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, ByteArray(11), plain, 0, 16, aad, 0, 8, out, 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, -1, 1, aad, 0, 0, out, 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, 0, -1, aad, 0, 0, out, 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, Int.MAX_VALUE, 1, aad, 0, 0, out, 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, 0, 0, aad, Int.MAX_VALUE, 1, out, 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, 0, 16, aad, 0, 8, out, 1) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, 0, 0, aad, 0, 0, ByteArray(15), 0) }
        assertIllegalArgument { AirPlayCrypto.chachaSealInto(key, nonce, plain, 0, 1, aad, 0, 0, out, Int.MAX_VALUE) }
    }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("expected IllegalArgumentException")
    }

    @Suppress("UNCHECKED_CAST")
    private fun platformState(): ThreadLocal<Any?> = AirPlayCrypto::class.java
        .getDeclaredField("platformState").apply { isAccessible = true }.get(null) as ThreadLocal<Any?>

    /** The platform cipher is present on the test JVM, so a bad tag must surface as its exception. */
    private fun assertFails(block: () -> Unit) {
        try {
            block()
        } catch (_: AEADBadTagException) {
            return
        }
        fail("expected the platform tag check to throw AEADBadTagException")
    }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
