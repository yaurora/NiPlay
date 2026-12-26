package com.shilapi.xcertplay.airplay

/**
 * ChaCha20-Poly1305 framing for the CarPlay control channel.
 *
 * Each frame is [2-byte little-endian ciphertext length][ciphertext][16-byte tag]; the length
 * header is the AEAD associated data and each direction uses an 8-byte little-endian nonce
 * counter plus its own key.
 */
class ControlCipher(private val readKey: ByteArray, private val writeKey: ByteArray) {
    data class Decrypted(val data: ByteArray, val rest: ByteArray)

    private var readCounter = 0L
    private var writeCounter = 0L
    private val readNonce = ByteArray(12)
    private val writeNonce = ByteArray(12)

    fun decrypt(buffer: ByteArray): Decrypted {
        val output = CompactingByteBuffer()
        val consumed = decryptInto(buffer, 0, buffer.size, output)
        return Decrypted(output.copyBytes(), buffer.copyOfRange(consumed, buffer.size))
    }

    internal fun decryptInto(
        source: ByteArray,
        offset: Int,
        length: Int,
        out: CompactingByteBuffer,
        maxFrames: Int = Int.MAX_VALUE,
    ): Int {
        var consumed = 0
        var frames = 0
        while (frames < maxFrames && length - consumed >= HEADER_SIZE) {
            val framePayloadLen = readU16Le(source, offset + consumed)
            val frameEnd = consumed + HEADER_SIZE + framePayloadLen + TAG_SIZE
            if (length < frameEnd) break
            AirPlayCrypto.writeNonce64(readCounter, readNonce)
            val destOffset = out.ensureTailSpace(framePayloadLen.coerceAtLeast(1))
            val written = AirPlayCrypto.chachaOpenInto(
                key = readKey,
                nonce = readNonce,
                ciphertextAndTag = source,
                ctOffset = offset + consumed + HEADER_SIZE,
                ctLength = framePayloadLen + TAG_SIZE,
                aad = source,
                aadOffset = offset + consumed,
                aadLength = HEADER_SIZE,
                output = out.data,
                outputOffset = destOffset,
            )
            out.commitTail(written)
            readCounter++
            frames++
            consumed = frameEnd
        }
        return consumed
    }

    internal fun encryptedSize(plaintextLength: Int): Int {
        require(plaintextLength >= 0) { "plaintextLength must be >= 0" }
        val chunks = if (plaintextLength == 0) 1 else (plaintextLength - 1) / MAX_PAYLOAD + 1
        val total = plaintextLength.toLong() + chunks.toLong() * FRAME_OVERHEAD
        require(total <= Int.MAX_VALUE) { "encrypted output exceeds ByteArray capacity" }
        return total.toInt()
    }

    internal fun encryptInto(
        plaintext: ByteArray,
        offset: Int,
        length: Int,
        out: ByteArray,
        outOffset: Int = 0,
    ): Int {
        require(offset >= 0 && length >= 0 && offset <= plaintext.size - length) {
            "plaintext slice out of bounds"
        }
        val totalLength = encryptedSize(length)
        require(outOffset >= 0 && outOffset <= out.size - totalLength) {
            "output buffer too small for encrypted frames"
        }
        require(plaintext !== out || length == 0 || outOffset + totalLength <= offset || offset + length <= outOffset) {
            "plaintext and output slices must not overlap"
        }
        var srcPos = offset
        val srcEnd = offset + length
        var dstPos = outOffset
        do {
            val chunkLen = minOf(MAX_PAYLOAD, srcEnd - srcPos)
            out[dstPos] = chunkLen.toByte()
            out[dstPos + 1] = (chunkLen ushr 8).toByte()
            AirPlayCrypto.writeNonce64(writeCounter, writeNonce)
            val sealedLen = AirPlayCrypto.chachaSealInto(
                key = writeKey,
                nonce = writeNonce,
                plaintext = plaintext,
                plaintextOffset = srcPos,
                plaintextLength = chunkLen,
                aad = out,
                aadOffset = dstPos,
                aadLength = HEADER_SIZE,
                output = out,
                outputOffset = dstPos + HEADER_SIZE,
            )
            writeCounter++
            srcPos += chunkLen
            dstPos += HEADER_SIZE + sealedLen
        } while (srcPos < srcEnd)
        return dstPos - outOffset
    }

    fun encrypt(plaintext: ByteArray): ByteArray {
        val output = ByteArray(encryptedSize(plaintext.size))
        val written = encryptInto(plaintext, 0, plaintext.size, output, 0)
        return if (written == output.size) output else output.copyOf(written)
    }

    private fun readU16Le(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or ((source[offset + 1].toInt() and 0xff) shl 8)

    private companion object {
        const val HEADER_SIZE = 2
        const val TAG_SIZE = 16
        const val FRAME_OVERHEAD = HEADER_SIZE + TAG_SIZE
        const val MAX_PAYLOAD = 0x4000
    }
}
