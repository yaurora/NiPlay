package com.shilapi.xcertplay.network

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayBonjourTeardownTest {
    @After
    fun clearCompanionPendingCloseThreads() {
        val lock = CarPlayBonjour::class.java.getDeclaredField("pendingCloseLock")
            .apply { isAccessible = true }
            .get(null)!!
        @Suppress("UNCHECKED_CAST")
        val threads = CarPlayBonjour::class.java.getDeclaredField("pendingCloseThreads")
            .apply { isAccessible = true }
            .get(null) as MutableList<Thread>
        synchronized(lock) { threads.clear() }
    }

    @Test
    fun newInstanceStartJoinsPreviousPendingCloseThreadAndCloseReleasesLockBeforeMdnsClose() {
        val nsdManager = mock(NsdManager::class.java)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.NSD_SERVICE) nsdManager else super.getSystemService(name)
        }

        val closeEntered = CountDownLatch(1)
        val allowCloseFinish = CountDownLatch(1)
        val closeCompleted = AtomicBoolean(false)
        val blockingBackend = Rfc6762MdnsBackend(
            transportFactory = object : MdnsTransportFactory {
                override fun open(localAddress: InetAddress): MdnsSocketTransport = object : MdnsSocketTransport {
                    override val localAddress: InetAddress = localAddress
                    override val multicastGroup: InetAddress = InetAddress.getByAddress(Rfc6762DnsCodec.MDNS_IPV4_GROUP_BYTES)
                    override val multicastPort: Int = Rfc6762DnsCodec.MDNS_PORT
                    override val networkInterface: NetworkInterface? = null
                    private val rxLatch = CountDownLatch(1)

                    override fun send(payload: ByteArray, destinationAddress: InetAddress, destinationPort: Int) = Unit

                    override fun receive(buffer: ByteArray): MdnsReceivedPacket? {
                        runCatching { rxLatch.await() }
                        return null
                    }

                    override fun close() {
                        closeEntered.countDown()
                        assertTrue(allowCloseFinish.await(3, TimeUnit.SECONDS))
                        rxLatch.countDown()
                        closeCompleted.set(true)
                    }
                }
            },
            announceRepeatDelaysMillis = emptyList(),
            browseRefreshInitialDelayMillis = 0L,
        )

        val first = newBonjour(
            context = context,
            useInterfaceMdns = true,
            mdnsBackend = blockingBackend,
        )
        first.start()

        // close() must return immediately without holding lifecycleLock across backend.close().
        first.close()
        assertTrue("async mDNS close thread should start promptly", closeEntered.await(2, TimeUnit.SECONDS))
        assertFalse(closeCompleted.get())

        val second = newBonjour(context = context, useInterfaceMdns = false)
        val startThread = Thread {
            runCatching { second.start() }
        }.apply { start() }

        // While first's backend.close() is blocked, second.start() waits on companion pendingCloseThreads.
        Thread.sleep(150)
        assertTrue("second.start() should wait for previous pendingCloseThread", startThread.isAlive)
        assertFalse(closeCompleted.get())

        allowCloseFinish.countDown()
        startThread.join(3_000)
        assertTrue(closeCompleted.get())
        second.close()
    }

    private fun newBonjour(
        context: Context,
        useInterfaceMdns: Boolean,
        mdnsBackend: CarPlayMdnsBackend? = null,
    ): CarPlayBonjour = CarPlayBonjour(
        context = context,
        config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "366.0",
            main = AirPlayDisplayConfig(800, 480),
        ),
        identity = AirPlayIdentity.generate(),
        advertisedHost = "192.168.49.1",
        useInterfaceMdns = useInterfaceMdns,
        mdnsBackend = mdnsBackend,
    )
}
