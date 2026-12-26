package com.shilapi.xcertplay.network

import android.content.Context
import android.content.ContextWrapper
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class TicketSm04NetworkLifecycleTest {
    @Test
    fun ncmCloseWaitsForInFlightBulkTransferBeforeClosingConnection() {
        val connection = mock(UsbDeviceConnection::class.java)
        val inEp = mock(UsbEndpoint::class.java)
        val outEp = mock(UsbEndpoint::class.java)
        `when`(inEp.maxPacketSize).thenReturn(512)
        `when`(outEp.maxPacketSize).thenReturn(512)

        val writeEntered = CountDownLatch(1)
        val allowWriteExit = CountDownLatch(1)
        val writeExited = AtomicBoolean(false)
        val closeCalledWhileWriting = AtomicBoolean(false)

        `when`(connection.bulkTransfer(any(), any(), anyInt(), anyInt())).thenAnswer {
            writeEntered.countDown()
            assertTrue(allowWriteExit.await(2, TimeUnit.SECONDS))
            writeExited.set(true)
            100
        }
        doAnswer {
            if (!writeExited.get()) closeCalledWhileWriting.set(true)
            null
        }.`when`(connection).close()

        val bridge = NcmUsbBridge(
            connection = connection,
            outEndpoint = outEp,
            inEndpoint = inEp,
            statusEndpoint = null,
            claimedInterfaces = emptyList(),
            descriptorHostMac = ByteArray(6),
        )
        val writer = Thread {
            runCatching { bridge.send(ByteArray(14), timeoutMillis = 2_000) }
        }.apply { start() }
        assertTrue(writeEntered.await(2, TimeUnit.SECONDS))

        val closer = Thread { bridge.close() }.apply { start() }
        Thread.sleep(100)
        assertTrue("close() must wait for in-flight send()", closer.isAlive)
        assertFalse(closeCalledWhileWriting.get())

        allowWriteExit.countDown()
        writer.join(2_000)
        closer.join(2_000)
        assertFalse(closeCalledWhileWriting.get())
    }

    @Test
    fun vpnOnRevokeReleasesWiredTunnelAndNotifiesListenerButIgnoresWireless() {
        val controller = Robolectric.buildService(CarPlayVpnService::class.java).create()
        val service = controller.get()
        val errorLatch = CountDownLatch(1)
        val errorMessage = AtomicReference<String?>(null)
        val listener = object : AirPlaySessionListener {
            override fun onTransportError(message: String) {
                errorMessage.set(message)
                errorLatch.countDown()
            }
        }
        val activeField = CarPlayVpnService::class.java.getDeclaredField("active").apply { isAccessible = true }
        val tunField = CarPlayVpnService::class.java.getDeclaredField("tun").apply { isAccessible = true }
        val attachmentField = CarPlayVpnService::class.java.getDeclaredField("attachment").apply { isAccessible = true }
        val attachmentClass = Class.forName("com.shilapi.xcertplay.network.CarPlayVpnService\$AirPlayAttachment")
        val ctor = attachmentClass.declaredConstructors.first { it.parameterTypes.size == 9 }.apply { isAccessible = true }
        val attachment = ctor.newInstance(
            InetAddress.getLoopbackAddress(),
            AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1.0", AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity.generate(),
            com.shilapi.xcertplay.airplay.PairingStore(),
            null,
            listener,
            object : com.shilapi.xcertplay.airplay.AirPlayMediaHandler {},
            emptyList<InetAddress>(),
            null,
        )

        // Wireless (tun == null): onRevoke must be ignored.
        (activeField.get(service) as java.util.concurrent.atomic.AtomicBoolean).set(true)
        attachmentField.set(service, attachment)
        service.onRevoke()
        assertFalse(errorLatch.await(150, TimeUnit.MILLISECONDS))
        assertTrue((activeField.get(service) as java.util.concurrent.atomic.AtomicBoolean).get())

        // Wired (tun != null): onRevoke must release and report transport error.
        val tmp = File.createTempFile("sm04-tun", ".bin")
        val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_WRITE)
        try {
            tunField.set(service, pfd)
            service.onRevoke()
            assertTrue("onRevoke must notify listener.onTransportError", errorLatch.await(2, TimeUnit.SECONDS))
            assertTrue(errorMessage.get()!!.contains("revoked", ignoreCase = true))
            assertFalse((activeField.get(service) as java.util.concurrent.atomic.AtomicBoolean).get())
        } finally {
            runCatching { pfd.close() }
            tmp.delete()
        }
    }

    @Test
    fun bonjourSeenServicesTracksHostAndPortAndJoinsAllPendingCloseThreads() {
        val nsdManager = mock(NsdManager::class.java)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.NSD_SERVICE) nsdManager else super.getSystemService(name)
        }
        val bonjour = newBonjour(context)
        try {
            val createListener = CarPlayBonjour::class.java.getDeclaredMethod("createMdnsListener", Function0::class.java)
                .apply { isAccessible = true }
            val mdnsListener = createListener.invoke(bonjour, {}) as CarPlayMdnsListener
            @Suppress("UNCHECKED_CAST")
            val queue = CarPlayBonjour::class.java.getDeclaredField("interfaceServices")
                .apply { isAccessible = true }.get(bonjour) as java.util.Queue<*>
            val registryAddress = InetAddress.getByName("192.168.49.1")

            fun resolved(host: String, port: Int) = CarPlayMdnsResolvedService(
                serviceName = "iPhone",
                registryAddress = registryAddress,
                addresses = listOf(InetAddress.getByName(host)),
                port = port,
                bluetoothId = null,
            )

            mdnsListener.onServiceResolved(resolved("192.168.49.2", 7000))
            mdnsListener.onServiceResolved(resolved("192.168.49.2", 7000)) // duplicate
            mdnsListener.onServiceResolved(resolved("192.168.49.2", 7001)) // changed port
            mdnsListener.onServiceResolved(resolved("192.168.49.3", 7000)) // changed host
            assertEquals(3, queue.size)

            mdnsListener.onServiceRemoved("iPhone")
            @Suppress("UNCHECKED_CAST")
            val seen = CarPlayBonjour::class.java.getDeclaredField("seenServices")
                .apply { isAccessible = true }.get(bonjour) as Set<String>
            assertTrue("serviceRemoved must clear all host/port entries for service name", seen.isEmpty())

            // Verify start() waits for ALL pending close threads, not just the latest one.
            val gate1 = CountDownLatch(1)
            val gate2 = CountDownLatch(1)
            val done1 = AtomicBoolean(false)
            val done2 = AtomicBoolean(false)
            val t1 = Thread {
                gate1.await(2, TimeUnit.SECONDS)
                done1.set(true)
            }.apply { start() }
            val t2 = Thread {
                gate2.await(2, TimeUnit.SECONDS)
                done2.set(true)
            }.apply { start() }
            val lock = CarPlayBonjour::class.java.getDeclaredField("pendingCloseLock")
                .apply { isAccessible = true }.get(null)!!
            @Suppress("UNCHECKED_CAST")
            val pending = CarPlayBonjour::class.java.getDeclaredField("pendingCloseThreads")
                .apply { isAccessible = true }.get(null) as MutableList<Thread>
            synchronized(lock) {
                pending.add(t1)
                pending.add(t2)
            }
            val startThread = Thread { runCatching { bonjour.start() } }.apply { start() }
            gate2.countDown()
            t2.join(2_000)
            Thread.sleep(100)
            assertTrue("start() must keep waiting for older pending close thread t1", startThread.isAlive)
            gate1.countDown()
            startThread.join(3_000)
            assertTrue(done1.get())
            assertTrue(done2.get())
            synchronized(lock) { pending.clear() }
        } finally {
            bonjour.close()
        }
    }

    @Test
    fun bonjourNsdFailedResolveClearsSeenServices() {
        val nsdManager = mock(NsdManager::class.java)
        doAnswer { invocation ->
            val listener = invocation.getArgument<NsdManager.ResolveListener>(1)
            val info = invocation.getArgument<NsdServiceInfo>(0)
            listener.onResolveFailed(info, NsdManager.FAILURE_INTERNAL_ERROR)
            null
        }.`when`(nsdManager).resolveService(any(), any())
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.NSD_SERVICE) nsdManager else super.getSystemService(name)
        }
        val bonjour = newBonjour(context)
        try {
            val discovery = CarPlayBonjour::class.java.getDeclaredField("discoveryListener")
                .apply { isAccessible = true }.get(bonjour) as NsdManager.DiscoveryListener
            val svc = NsdServiceInfo().apply {
                serviceName = "iPhone"
                serviceType = "_carplay-ctrl._tcp"
            }
            discovery.onServiceFound(svc)
            val handle = CarPlayBonjour::class.java.getDeclaredMethod("handleService", NsdServiceInfo::class.java)
                .apply { isAccessible = true }
            handle.invoke(bonjour, svc)
            @Suppress("UNCHECKED_CAST")
            val seen = CarPlayBonjour::class.java.getDeclaredField("seenServices")
                .apply { isAccessible = true }.get(bonjour) as Set<String>
            assertTrue("failed resolve must remove entry from seenServices", seen.isEmpty())
        } finally {
            bonjour.close()
        }
    }

    @Test
    fun wifiP2pLateCreateSuccessDuringCloseUsesTempChannelAndRemovesOnce() {
        val p2p = mock(WifiP2pManager::class.java)
        val tempChannel = mock(WifiP2pManager.Channel::class.java)
        val tempRemoveCalls = AtomicInteger(0)
        val ownedGroup = mock(android.net.wifi.p2p.WifiP2pGroup::class.java)
        `when`(ownedGroup.isGroupOwner).thenReturn(true)
        `when`(ownedGroup.networkName).thenReturn("DIRECT-sm04-test")
        `when`(p2p.initialize(any(), any(), any())).thenReturn(tempChannel)
        doAnswer { invocation ->
            val listener = invocation.getArgument<WifiP2pManager.GroupInfoListener>(1)
            listener.onGroupInfoAvailable(ownedGroup)
            null
        }.`when`(p2p).requestGroupInfo(any(), any())
        doAnswer { invocation ->
            val ch = invocation.getArgument<WifiP2pManager.Channel>(0)
            if (ch === tempChannel) tempRemoveCalls.incrementAndGet()
            val listener = invocation.getArgument<WifiP2pManager.ActionListener>(1)
            listener.onSuccess()
            null
        }.`when`(p2p).removeGroup(any(), any())
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.WIFI_P2P_SERVICE) p2p else super.getSystemService(name)
        }
        val manager = WifiP2pGroupManager(context)
        manager.javaClass.getDeclaredField("observedCreatedName").apply { isAccessible = true }.set(manager, "DIRECT-sm04-test")
        val attemptClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$StartAttempt")
        val reqClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$CreateRequest")
        val attempt = attemptClass.declaredConstructors.first().apply { isAccessible = true }.newInstance()
        val request = reqClass.declaredConstructors.first().apply { isAccessible = true }.newInstance()
        val cleanupInProgress = attemptClass.getDeclaredField("cleanupInProgress").apply { isAccessible = true }
        val activeChannel = mock(WifiP2pManager.Channel::class.java)
        val thread = HandlerThread("test-p2p").apply { start() }
        try {
            attemptClass.getDeclaredField("channel").apply { isAccessible = true }.set(attempt, activeChannel)
            attemptClass.getDeclaredField("thread").apply { isAccessible = true }.set(attempt, thread)
            attemptClass.getDeclaredField("request").apply { isAccessible = true }.set(attempt, request)
            cleanupInProgress.setBoolean(attempt, true)
            manager.javaClass.getDeclaredField("closed").apply { isAccessible = true }.setBoolean(manager, true)

            val createListenerMethod = WifiP2pGroupManager::class.java.getDeclaredMethod(
                "createActionListener", attemptClass, reqClass,
            ).apply { isAccessible = true }
            val listener = createListenerMethod.invoke(manager, attempt, request) as WifiP2pManager.ActionListener
            listener.onSuccess()
            listener.onSuccess() // idempotent guard
            assertEquals("late onSuccess during cleanupInProgress must remove via temp channel exactly once", 1, tempRemoveCalls.get())
        } finally {
            thread.quitSafely()
        }
    }

    private fun newBonjour(context: Context): CarPlayBonjour = CarPlayBonjour(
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
        useInterfaceMdns = false,
    )
}
