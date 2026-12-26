package com.shilapi.xcertplay.airplay

import javax.crypto.AEADBadTagException

/**
 * Native RFC 8439 ChaCha20-Poly1305 JNI bridge (`libairplay_chacha.so`) for platforms without a
 * Conscrypt ChaCha20-Poly1305 cipher (notably Android API < 28). Returns `null` when the native
 * library is unavailable (such as host JVM unit tests), allowing clean fallback.
 */
internal object NativeAirPlayChacha {
    private const val TAG_BYTES = 16
    private const val RC_TAG_MISMATCH = -2

    val isAvailable: Boolean = runCatching {
        System.loadLibrary("airplay_chacha")
        true
    }.getOrDefault(false)

    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray? {
        if (!isAvailable) return null
        val output = ByteArray(plaintext.size + TAG_BYTES)
        val rc = nativeSeal(key, nonce, plaintext, aad, output)
        return if (rc == 0) output else null
    }

    /**
     * Seals a plaintext slice into [output] starting at [outputOffset] using native ChaCha20-Poly1305.
     * Returns `plaintextLength + TAG_BYTES` on success, or `-1` when the native library is unavailable
     * or rejects the inputs.
     */
    fun sealInto(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        plaintextOffset: Int,
        plaintextLength: Int,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        output: ByteArray,
        outputOffset: Int,
    ): Int {
        if (!isAvailable) return -1
        if (plaintextLength < 0 || plaintextLength > Int.MAX_VALUE - TAG_BYTES) return -1
        val rc = nativeSealSlice(
            key,
            nonce,
            plaintext,
            plaintextOffset,
            plaintextLength,
            aad,
            aadOffset,
            aadLength,
            output,
            outputOffset,
        )
        return if (rc == 0) plaintextLength + TAG_BYTES else -1
    }

    fun open(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        if (!isAvailable) return null
        if (ciphertextAndTag.size < TAG_BYTES) {
            throw AEADBadTagException("ciphertext shorter than Poly1305 tag")
        }
        val output = ByteArray(ciphertextAndTag.size - TAG_BYTES)
        return when (nativeOpen(key, nonce, ciphertextAndTag, aad, output)) {
            0 -> output
            RC_TAG_MISMATCH -> throw AEADBadTagException("mac check in ChaCha20Poly1305 failed")
            else -> null
        }
    }

    fun openInto(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        ctOffset: Int,
        ctLength: Int,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        output: ByteArray,
        outputOffset: Int,
    ): Int? {
        if (!isAvailable) return null
        if (ctLength < TAG_BYTES) {
            throw AEADBadTagException("ciphertext shorter than Poly1305 tag")
        }
        return when (
            nativeOpenSlice(
                key,
                nonce,
                ciphertextAndTag,
                ctOffset,
                ctLength,
                aad,
                aadOffset,
                aadLength,
                output,
                outputOffset,
            )
        ) {
            0 -> ctLength - TAG_BYTES
            RC_TAG_MISMATCH -> throw AEADBadTagException("mac check in ChaCha20Poly1305 failed")
            else -> null
        }
    }

    @JvmStatic
    private external fun nativeSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
        output: ByteArray,
    ): Int

    @JvmStatic
    private external fun nativeOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
        output: ByteArray,
    ): Int

    @JvmStatic
    private external fun nativeSealSlice(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        plaintextOffset: Int,
        plaintextLength: Int,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        output: ByteArray,
        outputOffset: Int,
    ): Int

    @JvmStatic
    private external fun nativeOpenSlice(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        ctOffset: Int,
        ctLength: Int,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        output: ByteArray,
        outputOffset: Int,
    ): Int
}
