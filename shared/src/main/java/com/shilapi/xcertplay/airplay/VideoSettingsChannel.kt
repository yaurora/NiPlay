package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The "CarPlayVideo Settings App" data stream (type 130, [VideoInCar.SETTINGS_CHANNEL_UUID]) the iPhone
 * opens once video in car is declared; it tears the session down when this stream is refused. Framing
 * as the iAP tunnel: ChaCha20-Poly1305 frames with a 2-byte little-endian length, carrying packages
 * with a 32-byte header (size, 12-byte type such as "sync"/"rply", 4-byte command, 8-byte sequence
 * number) and a body. Each "sync" is answered with an empty "rply", as AirPlay data streams expect;
 * the bodies are not needed to play.
 */
class VideoSettingsChannel(
    private val readKey: ByteArray,
    private val writeKey: ByteArray,
    private val expectedPeer: InetAddress,
    private val log: (String) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val stateLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    private var readCounter = 0L
    private var writeCounter = 0L

    fun listen(bindAddress: InetAddress): Int {
        if (closed.get()) throw java.io.IOException("VideoSettingsChannel closed")
        val bound = ServerSocket()
        try {
            bound.reuseAddress = true
            bound.bind(InetSocketAddress(bindAddress, 0))
        } catch (error: Throwable) {
            runCatching { bound.close() }
            throw error
        }
        synchronized(stateLock) {
            if (closed.get()) {
                runCatching { bound.close() }
                throw java.io.IOException("VideoSettingsChannel closed")
            }
            server = bound
        }
        Thread({ accept(bound) }, "diplay-video-settings").apply { isDaemon = true }.start()
        return bound.localPort
    }

    private fun accept(bound: ServerSocket) {
        try {
            val accepted = bound.acceptFrom(expectedPeer) { log("video settings channel rejected sender outside the control session") }
            synchronized(stateLock) {
                if (closed.get()) {
                    runCatching { accepted.close() }
                    return
                }
                socket = accepted
            }
            log("video settings channel connected")
            run(accepted)
        } catch (error: Exception) {
            if (!closed.get()) log("video settings channel ended: ${error.message}")
        } finally {
            close()
        }
    }

    private fun run(sock: Socket) {
        val input = sock.getInputStream()
        val output = sock.getOutputStream()
        val buffer = ByteArray(16 * 1024)
        val ciphertext = CompactingByteBuffer()
        val plaintext = CompactingByteBuffer()
        val readNonce = ByteArray(12)
        val writeNonce = ByteArray(12)
        val replyHeader = ByteArray(HEADER).apply {
            this[3] = HEADER.toByte()
            "rply".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
        }
        val replyOut = ByteArray(2 + HEADER + TAG).apply {
            this[0] = (HEADER and 0xff).toByte()
            this[1] = (HEADER shr 8).toByte()
        }
        while (!closed.get()) {
            val read = input.read(buffer)
            if (read < 0) return
            ciphertext.append(buffer, 0, read)
            while (ciphertext.size >= 2) {
                val head = ciphertext.head
                val length = (ciphertext.data[head].toInt() and 0xff) or
                    ((ciphertext.data[head + 1].toInt() and 0xff) shl 8)
                val frame = 2 + length + TAG
                if (ciphertext.size < frame) break
                AirPlayCrypto.writeNonce64(readCounter++, readNonce)
                val destOffset = plaintext.ensureTailSpace(length.coerceAtLeast(1))
                val written = AirPlayCrypto.chachaOpenInto(
                    key = readKey,
                    nonce = readNonce,
                    ciphertextAndTag = ciphertext.data,
                    ctOffset = head + 2,
                    ctLength = length + TAG,
                    aad = ciphertext.data,
                    aadOffset = head,
                    aadLength = 2,
                    output = plaintext.data,
                    outputOffset = destOffset,
                )
                plaintext.commitTail(written)
                ciphertext.consume(frame)
            }
            handlePackages(plaintext, output, writeNonce, replyHeader, replyOut)
        }
    }

    private fun handlePackages(
        plaintext: CompactingByteBuffer,
        output: OutputStream,
        writeNonce: ByteArray,
        replyHeader: ByteArray,
        replyOut: ByteArray,
    ) {
        while (plaintext.size >= HEADER) {
            val head = plaintext.head
            val size = u32(plaintext.data, head)
            if (size < HEADER || size > MAX_PACKAGE) throw IllegalStateException("bad package size $size")
            if (plaintext.size < size) break
            if (isSyncMessageType(plaintext.data, head + 4)) {
                reply(output, plaintext.data, head + 20, writeNonce, replyHeader, replyOut)
            }
            plaintext.consume(size)
        }
    }

    private fun reply(
        output: OutputStream,
        seqSource: ByteArray,
        seqOffset: Int,
        writeNonce: ByteArray,
        replyHeader: ByteArray,
        replyOut: ByteArray,
    ) {
        seqSource.copyInto(replyHeader, 20, seqOffset, seqOffset + 8)
        AirPlayCrypto.writeNonce64(writeCounter++, writeNonce)
        AirPlayCrypto.chachaSealInto(
            key = writeKey,
            nonce = writeNonce,
            plaintext = replyHeader,
            plaintextOffset = 0,
            plaintextLength = HEADER,
            aad = replyOut,
            aadOffset = 0,
            aadLength = 2,
            output = replyOut,
            outputOffset = 2,
        )
        output.write(replyOut)
        output.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        runCatching { server?.close() }
    }

    private fun u32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    private fun isSyncMessageType(b: ByteArray, o: Int): Boolean {
        if (b[o] != 's'.code.toByte() || b[o + 1] != 'y'.code.toByte() ||
            b[o + 2] != 'n'.code.toByte() || b[o + 3] != 'c'.code.toByte()) return false
        for (i in o + 4 until o + 12) {
            if (b[i] != 0.toByte()) return false
        }
        return true
    }

    private companion object {
        const val HEADER = 32
        const val TAG = 16
        const val MAX_PACKAGE = 8 * 1024 * 1024
    }
}
