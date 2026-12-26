package com.shilapi.xcertplay.airplay

import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayStreamTeardownRacesTest {

    @Test
    fun lengthPrefixedToAnnexBRejectsOverflowingNalLength() {
        val malformed = byteArrayOf(0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x67, 0x01)
        val result = ScreenCodec.lengthPrefixedToAnnexB(malformed.copyOf())
        assertArrayEquals(malformed, result)
    }

    @Test
    fun screenStreamClosesServerSocketOnPeerEof() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val stream = ScreenStream(ByteArray(32), loopback)
        val serverField = ScreenStream::class.java.getDeclaredField("server").apply { isAccessible = true }
        val closedLatch = CountDownLatch(1)
        val port = stream.listen(
            object : ScreenStream.Listener {
                override fun onClosed(cause: Throwable?) {
                    closedLatch.countDown()
                }
            },
        )
        val server = serverField.get(stream) as ServerSocket
        try {
            Socket(loopback, port).use { it.shutdownOutput() }
            assertTrue("Expected ScreenStream onClosed on EOF", closedLatch.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 2_000L
            while (!server.isClosed && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("Expected ScreenStream to close its bound ServerSocket after EOF", server.isClosed)
        } finally {
            stream.close()
        }
    }

    @Test
    fun closedAudioVideoAndIapStreamsRejectLateListen() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val audio = AudioStream(ByteArray(32))
        audio.close()
        try {
            audio.listen(object : AudioStream.Listener {})
            fail("Expected IOException from closed AudioStream.listen")
        } catch (_: IOException) {
            // Expected
        }

        val videoSettings = VideoSettingsChannel(ByteArray(32), ByteArray(32), loopback) {}
        videoSettings.close()
        try {
            videoSettings.listen(loopback)
            fail("Expected IOException from closed VideoSettingsChannel.listen")
        } catch (_: IOException) {
            // Expected
        }

        val tunnel = IapTunnel(ByteArray(32), loopback, loopback)
        tunnel.close()
        try {
            tunnel.listen(object : IapTunnel.Listener {})
            fail("Expected IOException from closed IapTunnel.listen")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun airPlaySessionRejectsSetupAfterCloseAndReplacesPreviousPorts() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val client = Socket("127.0.0.1", server.localPort)
        val accepted = server.accept()
        val session = AirPlaySession(
            socket = accepted,
            config = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
            identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test"),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = object : AirPlayMediaHandler {},
        )
        try {
            val openKeepAlive = AirPlaySession::class.java.getDeclaredMethod("openKeepAlive").apply { isAccessible = true }
            val openEvent = AirPlaySession::class.java.getDeclaredMethod("openEvent").apply { isAccessible = true }
            val keepAliveField = AirPlaySession::class.java.getDeclaredField("keepAliveSocket").apply { isAccessible = true }
            val eventServerField = AirPlaySession::class.java.getDeclaredField("eventServer").apply { isAccessible = true }

            openKeepAlive.invoke(session)
            val firstKeepAlive = keepAliveField.get(session) as DatagramSocket
            openKeepAlive.invoke(session)
            val secondKeepAlive = keepAliveField.get(session) as DatagramSocket
            assertTrue(firstKeepAlive.isClosed)
            assertFalse(secondKeepAlive.isClosed)

            openEvent.invoke(session)
            val firstEvent = eventServerField.get(session) as ServerSocket
            openEvent.invoke(session)
            val secondEvent = eventServerField.get(session) as ServerSocket
            assertTrue(firstEvent.isClosed)
            assertFalse(secondEvent.isClosed)

            session.close()
            assertTrue(secondKeepAlive.isClosed)
            assertTrue(secondEvent.isClosed)

            try {
                openKeepAlive.invoke(session)
                fail("Expected IOException after close")
            } catch (error: java.lang.reflect.InvocationTargetException) {
                assertTrue(error.cause is IOException)
            }
            try {
                openEvent.invoke(session)
                fail("Expected IOException after close")
            } catch (error: java.lang.reflect.InvocationTargetException) {
                assertTrue(error.cause is IOException)
            }
        } finally {
            session.close()
            client.close()
            accepted.close()
            server.close()
        }
    }

    @Test
    fun audioPacketCaptureConcurrentRecordAndCloseNeverThrows() {
        val dir = Files.createTempDirectory("audio-cap-race").toFile()
        try {
            val capture = AudioPacketCapture(dir, streamType = 100)
            val error = AtomicReference<Throwable?>(null)
            val pool = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            val writer = pool.submit {
                start.await()
                try {
                    repeat(500) { capture.record(byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6), it, null) }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                }
            }
            val closer = pool.submit {
                start.await()
                try {
                    Thread.sleep(2)
                    capture.close()
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                }
            }
            start.countDown()
            writer.get(5, TimeUnit.SECONDS)
            closer.get(5, TimeUnit.SECONDS)
            pool.shutdownNow()
            assertEquals(null, error.get())
        } finally {
            dir.deleteRecursively()
        }
    }
}
