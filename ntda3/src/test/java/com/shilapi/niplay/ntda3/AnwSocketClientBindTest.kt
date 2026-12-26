package com.shilapi.niplay.ntda3

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.anwsdk.service.IAnwSPPDataCallBack
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AnwSocketClientBindTest {

    @Before
    fun setUp() {
        AnwSharedServiceBinding.resetForTesting()
    }

    @After
    fun tearDown() {
        AnwSharedServiceBinding.resetForTesting()
    }

    @Test
    fun bindThrowsIoExceptionAndUnbindsOnTimeoutThenAllowsLaterRetry() {
        val context = FakeBindContext(RuntimeEnvironment.getApplication())
        val binder = mock(IBinder::class.java)
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.ROLE_LADDER,
            bindTimeoutMillis = 50L,
        )
        try {
            context.bindHandler = { _, _, _ -> true }
            val error = assertThrows(IOException::class.java) { client.bind() }
            assertEquals("Timed out waiting for AnwPhoneLink binding", error.message)
            assertEquals(1, context.bindCalls)
            assertEquals(1, context.unbindCalls)
            assertTrue(context.activeConnections.isEmpty())

            context.bindHandler = { _, conn, _ ->
                Thread {
                    conn.onServiceConnected(
                        ComponentName("com.anwsdk.service", "AnwPhoneLink"),
                        binder,
                    )
                }.start()
                true
            }
            client.bind()
            assertEquals(2, context.bindCalls)
            assertEquals(1, context.activeConnections.size)

            // Closing an individual client retains the process-scoped shared binding for reuse.
            client.close()
            assertEquals(1, context.unbindCalls)
            assertEquals(1, context.activeConnections.size)

            AnwSharedServiceBinding.resetForTesting()
            assertEquals(2, context.unbindCalls)
            assertTrue(context.activeConnections.isEmpty())
        } finally {
            client.close()
            AnwSharedServiceBinding.resetForTesting()
        }
    }

    @Test
    fun bindThrowsIoExceptionWhenBindServiceReturnsFalseAndAllowsRetry() {
        val context = FakeBindContext(RuntimeEnvironment.getApplication())
        val binder = mock(IBinder::class.java)
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.ROLE_LADDER,
            bindTimeoutMillis = 500L,
        )
        try {
            context.bindHandler = { _, _, _ -> false }
            val error = assertThrows(IOException::class.java) { client.bind() }
            assertTrue(error.message!!.contains("bindService returned false"))
            assertEquals(0, context.unbindCalls)
            assertTrue(context.activeConnections.isEmpty())

            context.bindHandler = { _, conn, _ ->
                conn.onServiceConnected(
                    ComponentName("com.anwsdk.service", "AnwPhoneLink"),
                    binder,
                )
                true
            }
            client.bind()
            assertEquals(2, context.bindCalls)
            assertEquals(1, context.activeConnections.size)
        } finally {
            client.close()
        }
        assertEquals(0, context.unbindCalls)
        assertEquals(1, context.activeConnections.size)
        AnwSharedServiceBinding.resetForTesting()
        assertEquals(1, context.unbindCalls)
        assertTrue(context.activeConnections.isEmpty())
    }

    @Test
    fun bindThrowsIoExceptionUnbindsAndRestoresInterruptFlagWhenInterrupted() {
        val context = FakeBindContext(RuntimeEnvironment.getApplication())
        val boundLatch = CountDownLatch(1)
        context.boundLatch = boundLatch
        context.bindHandler = { _, _, _ -> true }
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.ROLE_LADDER,
            bindTimeoutMillis = 5_000L,
        )
        val failure = AtomicReference<Throwable?>()
        val interruptedPreserved = AtomicBoolean(false)
        val worker = Thread {
            try {
                client.bind()
            } catch (error: Throwable) {
                failure.set(error)
                interruptedPreserved.set(Thread.currentThread().isInterrupted)
            }
        }
        try {
            worker.start()
            assertTrue(boundLatch.await(2, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(2_000)

            assertFalse(worker.isAlive)
            val thrown = failure.get()
            assertTrue(thrown is IOException)
            assertTrue(thrown!!.message!!.contains("Interrupted waiting for AnwPhoneLink binding"))
            assertTrue(interruptedPreserved.get())
            assertEquals(1, context.unbindCalls)
            assertTrue(context.activeConnections.isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun closeUnblocksPendingBindImmediatelyAndUnbinds() {
        val context = FakeBindContext(RuntimeEnvironment.getApplication())
        val boundLatch = CountDownLatch(1)
        context.boundLatch = boundLatch
        context.bindHandler = { _, _, _ -> true }
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.ROLE_LADDER,
            bindTimeoutMillis = 5_000L,
        )
        val failure = AtomicReference<Throwable?>()
        val startedAtNanos = System.nanoTime()
        val worker = Thread {
            try {
                client.bind()
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            worker.start()
            assertTrue(boundLatch.await(2, TimeUnit.SECONDS))
            client.close()
            worker.join(2_000)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)

            assertFalse(worker.isAlive)
            assertTrue("expected close() to unblock bind quickly, took ${elapsedMs}ms", elapsedMs < 1_500L)
            val thrown = failure.get()
            assertTrue(thrown is IOException)
            assertTrue(thrown!!.message!!.contains("closed"))
            assertTrue(context.unbindCalls >= 1)
            assertTrue(context.activeConnections.isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun localAddressBindsLazilyWhenNotPreBound() {
        val context = FakeBindContext(RuntimeEnvironment.getApplication())
        context.bindHandler = { _, _, _ -> false }
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.ROLE_LADDER,
            bindTimeoutMillis = 50L,
        )
        try {
            val error = assertThrows(IOException::class.java) { client.localAddress() }
            assertEquals(1, context.bindCalls)
            assertTrue(error.message!!.contains("bindService returned false"))
        } finally {
            client.close()
        }
    }

    @Suppress("unused")
    class FakeSppListenProxy(
        private val sppServiceAdded: CountDownLatch,
        private val socketListenCalls: AtomicInteger,
    ) {
        fun ANWBT_GetBTPowerStatus(): Int = 1
        fun ANWBT_SPPInit(uuid: ByteArray): Int = 0
        fun ANWBT_GetSPPInitStatus(): Boolean = true
        fun ANWBT_SPPAddService(uuid: ByteArray): Int {
            sppServiceAdded.countDown()
            return 0
        }

        fun ANWBT_RegistrySPPDataCallback(callback: IAnwSPPDataCallBack?): Int = 0
        fun ANWBT_UnRegistrySPPDataCallback(callback: IAnwSPPDataCallBack?): Int = 0
        fun ANWBT_DisconnectMobile(): Int = 0
        fun ANWBT_SocketListen(
            type: Int,
            uuid: ByteArray,
            scn: Int,
            mtu: Long,
            flags: Long,
            index: IntArray,
        ): Int {
            socketListenCalls.incrementAndGet()
            return 0
        }
    }

    @Test
    fun releaseBootstrapUnblocksConnectListeningImmediatelyWithoutWaitingForTimeout() {
        val context = FakeBindContext(RuntimeEnvironment.getApplication())
        val sppServiceAdded = CountDownLatch(1)
        val socketListenCalls = AtomicInteger(0)
        val fakeProxy = FakeSppListenProxy(sppServiceAdded, socketListenCalls)
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.LISTEN_SPP,
            bindTimeoutMillis = 500L,
        )
        val fakeBinder = mock(IBinder::class.java)
        AnwSocketClient::class.java.getDeclaredField("remote").apply { isAccessible = true }.set(client, fakeBinder)
        AnwSocketClient::class.java.getDeclaredField("cachedAnwBinder").apply { isAccessible = true }.set(client, fakeBinder)
        AnwSocketClient::class.java.getDeclaredField("cachedAnwProxy").apply { isAccessible = true }.set(client, fakeProxy)
        AnwSocketClient::class.java.getDeclaredField("sppCallback").apply { isAccessible = true }
            .set(client, AnwSppDataCallback({ 0 }, { _, _ -> }, {}))

        val errRef = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val worker = Thread {
            try {
                client.connect("11:22:33:44:55:66", UUID.randomUUID())
            } catch (t: Throwable) {
                errRef.set(t)
            } finally {
                done.countDown()
            }
        }
        val startNanos = System.nanoTime()
        worker.start()
        assertTrue("sppServiceAdded missed; err=${errRef.get()}", sppServiceAdded.await(2, TimeUnit.SECONDS))
        Thread.sleep(20)
        client.releaseBootstrap()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue("Expected immediate cancel (<2000ms), took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertTrue("Expected InterruptedIOException but got ${errRef.get()}", errRef.get() is InterruptedIOException)
        assertEquals(0, socketListenCalls.get())
        client.close()
    }

    private class FakeBindContext(base: Context) : ContextWrapper(base) {
        val activeConnections: MutableSet<ServiceConnection> = Collections.synchronizedSet(mutableSetOf())
        @Volatile var bindCalls = 0
        @Volatile var unbindCalls = 0
        @Volatile var boundLatch: CountDownLatch? = null
        @Volatile var bindHandler: (Intent, ServiceConnection, Int) -> Boolean = { _, _, _ -> false }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCalls++
            val bound = bindHandler(service, conn, flags)
            if (bound) {
                activeConnections += conn
                boundLatch?.countDown()
            }
            return bound
        }

        override fun unbindService(conn: ServiceConnection) {
            unbindCalls++
            if (!activeConnections.remove(conn)) {
                throw IllegalArgumentException("Service not registered: $conn")
            }
        }
    }
}
