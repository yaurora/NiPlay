package com.shilapi.xcertplay.airplay

import java.lang.reflect.Modifier
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlaySessionEventLockTest {
    private val config = AirPlayConfig(
        deviceName = "test",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02",
        sourceVersion = "366.0",
        main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
    )

    @Test
    fun eventSocketAndEventCipherAreVolatile() {
        val socketField = AirPlaySession::class.java.getDeclaredField("eventSocket")
        val cipherField = AirPlaySession::class.java.getDeclaredField("eventCipher")
        assertTrue(Modifier.isVolatile(socketField.modifiers))
        assertTrue(Modifier.isVolatile(cipherField.modifiers))
    }

    @Test
    fun closeEventResourcesAcquiresEventWriteLockAndAtomicallyClearsBothFieldsBeforeClosing() {
        val socket = object : Socket() {
            val closedFlag = AtomicBoolean(false)
            override fun close() {
                closedFlag.set(true)
            }
        }
        val session = newSession()
        try {
            val lock = getField(session, "eventWriteLock")
            setField(session, "eventSocket", socket)
            setField(session, "eventCipher", ControlCipher(ByteArray(32), ByteArray(32)))

            val lockHeld = CountDownLatch(1)
            val closeExited = CountDownLatch(1)
            val worker = Thread {
                synchronized(lock) {
                    lockHeld.countDown()
                    Thread.sleep(150)
                }
            }.apply { start() }
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS))

            val closer = Thread {
                val closeResources = AirPlaySession::class.java.getDeclaredMethod("closeEventResources")
                    .apply { isAccessible = true }
                closeResources.invoke(session)
                closeExited.countDown()
            }.apply { start() }

            // Must wait for eventWriteLock to clear eventSocket/eventCipher atomically, then close outside lock.
            assertFalse(closeExited.await(50, TimeUnit.MILLISECONDS))
            worker.join(2_000)
            closer.join(2_000)
            assertTrue(socket.closedFlag.get())
            assertNull(getFieldOrNull(session, "eventSocket"))
            assertNull(getFieldOrNull(session, "eventCipher"))
        } finally {
            session.close()
        }
    }

    @Test
    fun staleRunEventReadExitDoesNotClearNewerEventCipherOrEventSocket() {
        val staleSocket = Socket()
        val newerSocket = Socket()
        val newerCipher = ControlCipher(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        val session = newSession()
        try {
            setField(session, "eventSocket", newerSocket)
            setField(session, "eventCipher", newerCipher)

            val runEventRead = AirPlaySession::class.java.getDeclaredMethod("runEventRead", Socket::class.java)
                .apply { isAccessible = true }
            // staleSocket.getInputStream() throws because it is unconnected; finally runs with staleSocket.
            runEventRead.invoke(session, staleSocket)

            assertSame(newerSocket, getFieldOrNull(session, "eventSocket"))
            assertSame(newerCipher, getFieldOrNull(session, "eventCipher"))
            assertNotNull(getFieldOrNull(session, "eventCipher"))
            assertFalse(session.isClosed)
        } finally {
            session.close()
        }
    }

    private fun newSession(): AirPlaySession = AirPlaySession(
        socket = Socket(),
        config = config,
        identity = AirPlayIdentity.generate(),
        pairings = PairingStore(),
        mfi = null,
        listener = object : AirPlaySessionListener {},
        media = object : AirPlayMediaHandler {},
    )

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)!!

    private fun getFieldOrNull(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
