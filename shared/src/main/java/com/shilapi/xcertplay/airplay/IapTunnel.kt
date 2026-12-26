package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receive-only iAP2-over-CarPlay DataStream tunnel (stream type 130).
 *
 * The TCP stream is NetSocketChaCha20Poly1305 framed, then carries APTransportPackage records.
 * iAP2 bodies (messageType "comm") are emitted verbatim for the wired iAP2 relay.
 */
class IapTunnel(
    private val readKey: ByteArray,
    private val expectedPeer: InetAddress,
    bindAddress: InetAddress = InetAddress.getByName("0.0.0.0"),
) : Closeable {
    interface Listener {
        fun onOpen(remoteAddress: String?) {}
        fun onIap(bytes: ByteArray) {}
        fun onDebug(message: String) {}
        fun onClosed(cause: Throwable?) {}
    }

    private val closed = AtomicBoolean(false)
    private val stateLock = Any()
    private val bindAddress =
        if (bindAddress is Inet4Address) InetAddress.getByName("0.0.0.0") else bindAddress
    private val servers = mutableListOf<ServerSocket>()
    @Volatile private var socket: Socket? = null
    private val threads = mutableListOf<Thread>()
    private val hasPeerConnected = AtomicBoolean(false)
    private val peerConnected = CountDownLatch(1)
    @Volatile private var listener: Listener = object : Listener {}

    fun listen(listener: Listener): Int {
        this.listener = listener
        if (closed.get()) throw java.io.IOException("AirPlay iAP tunnel closed")
        val bound = bindAny()
        listener.onDebug("AirPlay iAP tunnel listener bound port=${bound.localPort}")
        val secondaryAddress = if (bindAddress is java.net.Inet6Address) {
            InetAddress.getByName("0.0.0.0")
        } else {
            BindCompat.wildcardAddress()
        }
        val secondary = ServerSocket()
        val boundSecondary = runCatching {
            secondary.apply {
                reuseAddress = true
                bind(InetSocketAddress(secondaryAddress, bound.localPort))
            }
        }.onSuccess {
            listener.onDebug(
                "AirPlay iAP tunnel secondary listener bound port=${it.localPort}",
            )
        }.onFailure { error ->
            safeClose(secondary)
            // The bind message and the exception text both quote addresses; keep the outcome only.
            listener.onDebug(
                "AirPlay iAP tunnel secondary listener unavailable port=${bound.localPort} " +
                    "cause=${error.javaClass.simpleName}",
            )
        }.getOrNull()
        val toStart = mutableListOf<Thread>()
        synchronized(stateLock) {
            if (closed.get()) {
                safeClose(bound)
                safeClose(boundSecondary)
                throw java.io.IOException("AirPlay iAP tunnel closed")
            }
            servers += bound
            boundSecondary?.let { servers += it }
            servers.forEach { server ->
                val thread = Thread({ accept(server) }, "airplay-iap-tunnel").apply { isDaemon = true }
                threads += thread
                toStart += thread
            }
        }
        toStart.forEach(Thread::start)
        return bound.localPort
    }

    private fun bindAny(): ServerSocket =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, 0))
        }

    override fun close() {
        val activeSocket: Socket?
        val serversToClose: List<ServerSocket>
        val threadsToInterrupt: List<Thread>
        synchronized(stateLock) {
            if (!closed.compareAndSet(false, true)) return
            activeSocket = socket
            socket = null
            serversToClose = servers.toList()
            servers.clear()
            threadsToInterrupt = threads.toList()
            threads.clear()
        }
        safeClose(activeSocket)
        serversToClose.forEach(::safeClose)
        threadsToInterrupt.forEach(Thread::interrupt)
        peerConnected.countDown()
    }

    /** Waits until the iPhone has connected to the advertised dataPort. */
    fun awaitPeerConnection(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        return try {
            peerConnected.await(timeoutMillis, TimeUnit.MILLISECONDS) && hasPeerConnected.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun accept(bound: ServerSocket) {
        // A listener that is waiting is not a peer connection; onOpen is the only connect signal.
        listener.onDebug(
            "AirPlay iAP tunnel listener accepting port=${bound.localPort}",
        )
        while (!closed.get()) {
            val accepted = try {
                bound.accept()
            } catch (error: Exception) {
                if (!closed.get()) listener.onClosed(error)
                return
            }
            if (closed.get()) {
                safeClose(accepted)
                return
            }
            if (accepted.inetAddress != expectedPeer) {
                safeClose(accepted)
                listener.onDebug("AirPlay iAP tunnel rejected sender outside the control session")
                continue
            }
            accepted.setSoLinger(true, 0)
            val previousSocket: Socket?
            synchronized(stateLock) {
                if (closed.get()) {
                    safeClose(accepted)
                    return
                }
                previousSocket = socket
                socket = accepted
            }
            safeClose(previousSocket)
            hasPeerConnected.set(true)
            peerConnected.countDown()
            listener.onOpen(accepted.remoteSocketAddress?.toString())
            run(accepted)
        }
    }

    private fun run(sock: Socket) {
        val ciphertext = CompactingByteBuffer()
        val plaintext = CompactingByteBuffer()
        val readNonce = ByteArray(12)
        var readCounter = 0L
        var failure: Throwable? = null
        var announcedData = false
        try {
            val input = sock.getInputStream()
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!closed.get()) {
                val read = input.read(buffer)
                if (read < 0) {
                    listener.onDebug("AirPlay iAP tunnel peer EOF")
                    break
                }
                if (!announcedData) {
                    announcedData = true
                    listener.onDebug("AirPlay iAP tunnel received data")
                }
                ciphertext.append(buffer, 0, read)
                readCounter = decryptFrames(ciphertext, plaintext, readNonce, readCounter)
                parsePackages(plaintext)
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            val wasCurrent = synchronized(stateLock) {
                if (socket === sock) {
                    socket = null
                    true
                } else {
                    false
                }
            }
            safeClose(sock)
            if (wasCurrent && !closed.get() && failure != null) listener.onClosed(failure)
        }
    }

    private fun decryptFrames(
        ciphertext: CompactingByteBuffer,
        plaintext: CompactingByteBuffer,
        readNonce: ByteArray,
        initialCounter: Long,
    ): Long {
        var readCounter = initialCounter
        while (ciphertext.size >= FRAME_HEADER_LEN) {
            val head = ciphertext.head
            val length = readU16Le(ciphertext.data, head)
            val frameLength = FRAME_HEADER_LEN + length + TAG_SIZE
            if (ciphertext.size < frameLength) break
            AirPlayCrypto.writeNonce64(readCounter, readNonce)
            val destOffset = plaintext.ensureTailSpace(length.coerceAtLeast(1))
            val written = AirPlayCrypto.chachaOpenInto(
                key = readKey,
                nonce = readNonce,
                ciphertextAndTag = ciphertext.data,
                ctOffset = head + FRAME_HEADER_LEN,
                ctLength = length + TAG_SIZE,
                aad = ciphertext.data,
                aadOffset = head,
                aadLength = FRAME_HEADER_LEN,
                output = plaintext.data,
                outputOffset = destOffset,
            )
            plaintext.commitTail(written)
            readCounter++
            ciphertext.consume(frameLength)
        }
        return readCounter
    }

    private fun parsePackages(plaintext: CompactingByteBuffer) {
        while (plaintext.size >= PACKAGE_HEADER_LEN) {
            val head = plaintext.head
            val size = readU32Be(plaintext.data, head)
            if (size < PACKAGE_HEADER_LEN || size > MAX_PACKAGE) throw IllegalStateException("bad package size $size")
            if (plaintext.size < size) break
            val messageType = readU32Be(plaintext.data, head + MESSAGE_TYPE_OFFSET)
            if (messageType == MSG_TYPE_COMM) {
                listener.onDebug(
                    "AirPlay iAP tunnel package type=comm body=${size - PACKAGE_HEADER_LEN}",
                )
                listener.onIap(plaintext.data.copyOfRange(head + PACKAGE_HEADER_LEN, head + size))
            }
            plaintext.consume(size)
        }
    }

    private fun readU16Le(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or ((source[offset + 1].toInt() and 0xff) shl 8)

    private fun readU32Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 24) or
            ((source[offset + 1].toInt() and 0xff) shl 16) or
            ((source[offset + 2].toInt() and 0xff) shl 8) or
            (source[offset + 3].toInt() and 0xff)

    private companion object {
        const val FRAME_HEADER_LEN = 2
        const val TAG_SIZE = 16
        const val PACKAGE_HEADER_LEN = 32
        const val MESSAGE_TYPE_OFFSET = 16
        const val MSG_TYPE_COMM = 0x636f6d6d
        const val MAX_PACKAGE = 4 * 1024 * 1024
        const val READ_CHUNK_BYTES = 16 * 1024
    }
}
