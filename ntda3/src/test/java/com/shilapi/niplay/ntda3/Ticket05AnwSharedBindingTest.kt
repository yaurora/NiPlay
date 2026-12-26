package com.shilapi.niplay.ntda3

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import com.anwsdk.service.IAnwSPPDataCallBack
import com.anwsdk.service.IAnwSocketDataCallBack
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class Ticket05AnwSharedBindingTest {

    @Before
    fun setUp() {
        AnwSharedServiceBinding.resetForTesting()
        AnwServiceMethodCache.clearForTesting()
    }

    @After
    fun tearDown() {
        AnwSharedServiceBinding.resetForTesting()
        AnwServiceMethodCache.clearForTesting()
    }

    @Test
    fun sharedBindingReusesSingleBindAcrossSocketClientsAndA2dpBridge() {
        val context = RecordingBindContext(RuntimeEnvironment.getApplication())
        val binder = LiveFakeBinder()
        val proxy = FakeFullAnwProxy()
        context.bindHandler = { _, conn, _ ->
            conn.onServiceConnected(COMPONENT, binder)
            true
        }
        val binding = newTestBinding(proxyForBinder = { proxy })

        val client1 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        assertEquals("4C:BC:42:1E:AF:33", client1.localAddress())
        val snap = client1.readBluetoothSnapshot()
        assertEquals(true, snap.powered)
        assertEquals("90:B7:90:ED:99:8A", snap.connectedAddress)
        client1.close()

        // Closing client1 must keep the process-scoped shared binding alive.
        assertEquals(1, context.bindCalls)
        assertEquals(0, context.unbindCalls)
        assertEquals(1, context.activeConnections.size)

        // HsaeBluetoothAudio A2DP bridge reuses the exact same binding without another bindService.
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { HsaeBluetoothAudio.AnwPhoneLinkA2dpBridge(context, binding) },
            onStatus = {},
            executor = Executor { it.run() },
        )
        audio.suppressForCarPlay("session-active")
        assertEquals(1, proxy.streamMode)
        assertEquals(1, proxy.a2dpDisconnectCalls)
        audio.restoreAfterCarPlay()
        assertEquals(0, proxy.streamMode)
        audio.close()

        assertEquals(1, context.bindCalls)
        assertEquals(0, context.unbindCalls)

        // A second AnwSocketClient and companion helpers also reuse the exact same binding.
        val client2 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        assertEquals("4C:BC:42:1E:AF:33", client2.localAddress())
        client2.close()

        val companionSnap = AnwSocketClient.readBluetoothSnapshot(context, binding)
        assertEquals("90:B7:90:ED:99:8A", companionSnap?.connectedAddress)
        assertEquals("4C:BC:42:1E:AF:33", AnwSocketClient.readLocalBluetoothMac(context, binding))
        val companionProactive = AnwSocketClient.proactivelyConnectKnownDevice(
            context = context,
            sharedBinding = binding,
        )
        assertTrue(companionProactive is AnwProactiveBluetoothResult.Connected)
        assertEquals(1, context.bindCalls)
        assertEquals(0, context.unbindCalls)

        // Explicit teardown/reset cleanly unbinds the shared ServiceConnection.
        binding.resetForTesting()
        assertEquals(1, context.unbindCalls)
        assertTrue(context.activeConnections.isEmpty())
    }

    @Test
    fun sharedBindingRecoversAfterServiceDisconnectedDeadBinderAndDeadObjectException() {
        val context = RecordingBindContext(RuntimeEnvironment.getApplication())
        val binders = mutableListOf<LiveFakeBinder>()
        val connections = mutableListOf<ServiceConnection>()
        val proxy = FakeFullAnwProxy()
        context.bindHandler = { _, conn, _ ->
            val b = LiveFakeBinder()
            binders += b
            connections += conn
            conn.onServiceConnected(COMPONENT, b)
            true
        }
        val binding = newTestBinding(proxyForBinder = { proxy })

        val client1 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        client1.bind()
        binding.slotScanPolicy.recordFullScanResult(succeeded = true, timedOutSlots = 0)
        assertFalse(binding.slotScanPolicy.decideBeforeConnect().shouldScan)
        assertEquals(1, context.bindCalls)

        // (1) onServiceDisconnected tears down dead binding, marks slot scan dirty, and next use rebinds.
        connections.last().onServiceDisconnected(COMPONENT)
        assertEquals(1, context.unbindCalls)
        assertTrue(context.activeConnections.isEmpty())
        assertTrue(binding.slotScanPolicy.decideBeforeConnect().shouldScan)

        assertEquals("4C:BC:42:1E:AF:33", client1.localAddress())
        assertEquals(2, context.bindCalls)
        assertEquals(1, context.activeConnections.size)

        // (2) Binder.isBinderAlive == false detected before next use -> tears down and rebinds transparently.
        binders.last().alive = false
        val bridge = HsaeBluetoothAudio.AnwPhoneLinkA2dpBridge(context, binding)
        assertEquals(0, runOffMainThread { bridge.audioGetStreamMode() })
        assertEquals(2, context.unbindCalls)
        assertEquals(3, context.bindCalls)

        // (3) DeadObjectException during IPC invalidates binding so next call rebinds cleanly.
        proxy.throwDeadObjectNext = true
        assertThrows(Exception::class.java) { runOffMainThread { bridge.audioGetStreamMode() } }
        assertEquals(3, context.unbindCalls)
        assertTrue(context.activeConnections.isEmpty())

        proxy.throwDeadObjectNext = false
        assertEquals(0, runOffMainThread { bridge.audioGetStreamMode() })
        assertEquals(4, context.bindCalls)
        assertEquals(1, context.activeConnections.size)

        // (4) Binder whose linkToDeath throws DeadObjectException during connect fails cleanly and unbinds.
        val dyingBinder = object : Binder() {
            override fun isBinderAlive(): Boolean = false
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                throw DeadObjectException("already dead at connect")
            }
        }
        binding.resetForTesting()
        val unbindsBeforeDying = context.unbindCalls
        val bindsBeforeDying = context.bindCalls
        context.bindHandler = { _, conn, _ ->
            conn.onServiceConnected(COMPONENT, dyingBinder)
            true
        }
        val diedErr = assertThrows(IOException::class.java) {
            binding.acquireBinder(context, timeoutMillis = 500L)
        }
        assertTrue(diedErr.message!!.contains("died during connect"))
        assertEquals(bindsBeforeDying + 1, context.bindCalls)
        assertEquals(unbindsBeforeDying + 1, context.unbindCalls)
        assertTrue(context.activeConnections.isEmpty())

        bridge.close()
        client1.close()
        binding.resetForTesting()
    }

    @Test
    fun sharedBindingCoalescesConcurrentBindsAndDoesNotUnbindWhileAnotherWaiterRemains() {
        val context = RecordingBindContext(RuntimeEnvironment.getApplication())
        val bindStarted = CountDownLatch(1)
        val capturedConn = AtomicReference<ServiceConnection?>()
        context.bindHandler = { _, conn, _ ->
            capturedConn.set(conn)
            bindStarted.countDown()
            true
        }
        val binding = newTestBinding(proxyForBinder = { FakeFullAnwProxy() })

        val token1 = BindCancelToken()
        val token2 = BindCancelToken()
        val err1 = AtomicReference<Throwable?>()
        val res2 = AtomicReference<IBinder?>()
        val err2 = AtomicReference<Throwable?>()

        val t1 = Thread {
            try {
                binding.acquireBinder(context, timeoutMillis = 5_000L, cancelToken = token1)
            } catch (t: Throwable) {
                err1.set(t)
            }
        }
        val t2 = Thread {
            try {
                res2.set(binding.acquireBinder(context, timeoutMillis = 5_000L, cancelToken = token2))
            } catch (t: Throwable) {
                err2.set(t)
            }
        }
        t1.start()
        assertTrue(bindStarted.await(2, TimeUnit.SECONDS))
        t2.start()
        Thread.sleep(40)
        assertEquals(1, context.bindCalls)

        // Cancelling waiter 1 wakes t1 immediately without unbinding out from under t2.
        token1.cancel()
        t1.join(2_000)
        assertFalse(t1.isAlive)
        assertTrue(err1.get() is IOException)
        assertEquals(0, context.unbindCalls)
        assertEquals(1, context.activeConnections.size)

        // Delivering onServiceConnected resolves waiter 2.
        val binder = LiveFakeBinder()
        capturedConn.get()!!.onServiceConnected(COMPONENT, binder)
        t2.join(2_000)
        assertFalse(t2.isAlive)
        assertNull(err2.get())
        assertSame(binder, res2.get())
        assertEquals(1, context.bindCalls)

        binding.resetForTesting()
    }

    @Test
    fun onDemandSlotScanRunsOnFirstConnectSkipsCleanReconnectAndTriggersOn2006Conflict() {
        val context = RecordingBindContext(RuntimeEnvironment.getApplication())
        val binder = LiveFakeBinder()
        val carPlayUuid = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val proxy = FakeFullAnwProxy(carPlayUuid = carPlayUuid)
        // Seed an orphaned CarPlay slot left over from an earlier dead process.
        proxy.slots[7] = FakeSocketConnectInfo(
            Address = "90:B7:90:ED:99:8A",
            uuid_128b = uuidToGuidBytes(carPlayUuid),
            nChannel = 1,
            nConnectStatus = 1,
        )
        context.bindHandler = { _, conn, _ ->
            conn.onServiceConnected(COMPONENT, binder)
            true
        }
        val binding = newTestBinding(proxyForBinder = { proxy })

        // 1) First connect of process -> MUST scan all 30 slots 0..29 and reclaim orphan slot 7.
        val client1 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        client1.connect("90:B7:90:ED:99:8A", carPlayUuid)
        assertEquals((0 until ANW_SOCKET_SLOT_COUNT).toSet(), proxy.queriedSocketSlots.toSet())
        assertTrue(7 in proxy.disconnectedSocketSlots)
        // Verified clean disconnect restores clean slot state.
        client1.releaseBootstrap()
        client1.close()

        // 2) Routine reconnect after verified clean disconnect -> SKIPS 30-slot pre-scan!
        proxy.queriedSocketSlots.clear()
        proxy.disconnectedSocketSlots.clear()
        val client2 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        client2.connect("90:B7:90:ED:99:8A", carPlayUuid)
        // Only the newly allocated slot (slot 0) was queried for readiness + selfCheck; never 0..29!
        assertEquals(setOf(0), proxy.queriedSocketSlots.toSet())
        assertEquals(0, proxy.sppConnectCalls)
        client2.releaseBootstrap()
        client2.close()

        // 3) Conflict on skipped pre-scan (2006 / 0x14 teardown) -> triggers on-demand 0..29 scan & retries Socket+GUID!
        proxy.queriedSocketSlots.clear()
        proxy.disconnectedSocketSlots.clear()
        proxy.slots[5] = FakeSocketConnectInfo(
            Address = "90:B7:90:ED:99:8A",
            uuid_128b = uuidToGuidBytes(carPlayUuid),
            nChannel = 1,
            nConnectStatus = 1,
        )
        proxy.failNextSocketConnectWith2006 = true
        val client3 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        client3.connect("90:B7:90:ED:99:8A", carPlayUuid)
        // Full 0..29 scan ran on demand and reclaimed slot 5, then Socket+GUID succeeded without SPP fallback!
        assertEquals((0 until ANW_SOCKET_SLOT_COUNT).toSet(), proxy.queriedSocketSlots.toSet())
        assertTrue(5 in proxy.disconnectedSocketSlots)
        assertEquals(0, proxy.sppConnectCalls)

        // 4) Abnormal disconnect (slot fails to release) -> next connect MUST run full 0..29 pre-scan.
        proxy.ignoreSocketDisconnect = true
        client3.releaseBootstrap()
        client3.close()
        proxy.ignoreSocketDisconnect = false

        proxy.queriedSocketSlots.clear()
        val client4 = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )
        client4.connect("90:B7:90:ED:99:8A", carPlayUuid)
        assertEquals((0 until ANW_SOCKET_SLOT_COUNT).toSet(), proxy.queriedSocketSlots.toSet())
        client4.releaseBootstrap()
        client4.close()

        // One shared bindService served all 4 sequential AnwSocketClient lifecycles.
        assertEquals(1, context.bindCalls)
        binding.resetForTesting()
    }

    @Test
    fun methodCacheAvoidsRepeatedLookupsAndOutParamReuseNeverLeaksStaleSlotData() {
        val context = RecordingBindContext(RuntimeEnvironment.getApplication())
        val binder = LiveFakeBinder()
        val carPlayUuid = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val proxy = FakeFullAnwProxy(carPlayUuid = carPlayUuid)
        context.bindHandler = { _, conn, _ ->
            conn.onServiceConnected(COMPONENT, binder)
            true
        }
        val binding = newTestBinding(proxyForBinder = { proxy })
        val client = AnwSocketClient(
            context = context,
            mode = AnwBluetoothMode.CLIENT,
            bindTimeoutMillis = 500L,
            sharedBinding = binding,
        )

        // Prime cache with first pass.
        client.readBluetoothSnapshot()
        readAnwLiveConnectionState(proxy)
        val missesAfterFirstPass = AnwServiceMethodCache.missCountForTesting()
        assertTrue(missesAfterFirstPass > 0)

        // Repeating high-frequency polls must incur ZERO additional reflective getMethod() lookups.
        repeat(10) {
            client.readBluetoothSnapshot()
            readAnwLiveConnectionState(proxy)
        }
        assertEquals(missesAfterFirstPass, AnwServiceMethodCache.missCountForTesting())

        // Verify out-param array reuse and zero stale data leakage across slots:
        // Slot 0 returns populated device info; Slot 1 returns 2006 WITHOUT writing info[0].
        proxy.slots[0] = FakeSocketConnectInfo(
            Address = "AA:BB:CC:DD:EE:FF",
            uuid_128b = uuidToGuidBytes(carPlayUuid),
            nChannel = 2,
            nConnectStatus = 1,
        )
        proxy.leaveOutParamUntouchedOnMissingSlot = true

        val querySocket = AnwSocketClient::class.java
            .getDeclaredMethod("querySocketDevice", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val snap0 = querySocket.invoke(client, 0) as AnwDeviceSnapshot
        val snap1 = querySocket.invoke(client, 1) as AnwDeviceSnapshot

        assertEquals(1, snap0.queryStatus)
        assertEquals("AA:BB:CC:DD:EE:FF", snap0.address)
        assertEquals(1, snap0.nConnectStatus)
        assertEquals(2, snap0.channel)
        assertNotNull(snap0.uuidBytes)

        // Slot 1 MUST NOT see any stale field from Slot 0!
        assertEquals(ANW_QUERY_STATUS_SLOT_MISSING, snap1.queryStatus)
        assertEquals("", snap1.address)
        assertNull(snap1.nConnectStatus)
        assertNull(snap1.uuidBytes)
        assertNull(snap1.channel)

        // Verify the reusable out-param array was actually reused (same array identity on the worker thread).
        assertTrue(proxy.observedSocketInfoArrays.size >= 2)
        assertSame(proxy.observedSocketInfoArrays[0], proxy.observedSocketInfoArrays[1])

        // Also verify SPP query out-param zero leakage.
        val querySpp = AnwSocketClient::class.java
            .getDeclaredMethod("querySppDevice", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        proxy.sppConnectedSlot0 = true
        val spp0 = querySpp.invoke(client, 0) as AnwDeviceSnapshot
        assertEquals(1, spp0.queryStatus)
        assertEquals("90:B7:90:ED:99:8A", spp0.address)
        assertEquals(1, spp0.nConnectStatus)

        val spp1 = querySpp.invoke(client, 1) as AnwDeviceSnapshot
        assertEquals(ANW_QUERY_STATUS_SLOT_MISSING, spp1.queryStatus)
        assertEquals("", spp1.address)
        assertEquals(0, spp1.nConnectStatus)

        // Verify profile-info out-param zero leakage (HFP populates addr, A2DP returns -1 untouched).
        proxy.leaveProfileOutParamUntouchedOnNegative = true
        val live = readAnwLiveConnectionState(proxy)
        assertEquals("90:B7:90:ED:99:8A", live.device?.address)
        assertNull(readAnwConnectedProfileDevice(proxy, 2))

        client.close()
        binding.resetForTesting()
    }

    private fun <T> runOffMainThread(block: () -> T): T {
        val result = AtomicReference<T?>()
        val error = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                result.set(block())
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        worker.start()
        worker.join(3_000)
        assertFalse("worker thread hung", worker.isAlive)
        error.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }

    private fun newTestBinding(proxyForBinder: (IBinder) -> Any): AnwSharedServiceBinding =
        AnwSharedServiceBinding(
            asInterface = { _, binder -> proxyForBinder(binder) },
            loadAnwClass = { _, className ->
                when (className) {
                    "com.anwsdk.service.SocketConnectInfo" -> FakeSocketConnectInfo::class.java
                    "com.anwsdk.service.BT_Service" -> FakeBtService::class.java
                    else -> throw ClassNotFoundException(className)
                }
            },
        )

    private class LiveFakeBinder : Binder() {
        @Volatile var alive: Boolean = true
        override fun isBinderAlive(): Boolean = alive
    }

    private class RecordingBindContext(base: Context) : ContextWrapper(base) {
        val activeConnections: MutableSet<ServiceConnection> = Collections.synchronizedSet(mutableSetOf())
        @Volatile var bindCalls = 0
        @Volatile var unbindCalls = 0
        @Volatile var bindHandler: (Intent, ServiceConnection, Int) -> Boolean = { _, _, _ -> false }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCalls++
            activeConnections += conn
            val bound = bindHandler(service, conn, flags)
            if (!bound) activeConnections.remove(conn)
            return bound
        }

        override fun unbindService(conn: ServiceConnection) {
            unbindCalls++
            if (!activeConnections.remove(conn)) {
                throw IllegalArgumentException("Service not registered: $conn")
            }
        }
    }

    @Suppress("unused")
    class FakeSocketConnectInfo(
        @JvmField var Address: String = "",
        @JvmField var uuid_128b: ByteArray = ByteArray(16),
        @JvmField var nChannel: Int = 0,
        @JvmField var nConnectStatus: Int = 0,
    )

    @Suppress("unused")
    class FakeBtService

    @Suppress("unused")
    private class FakeFullAnwProxy(
        private val carPlayUuid: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe"),
    ) {
        var streamMode = 0
        var a2dpPlaying = true
        var a2dpDisconnectCalls = 0
        var sppConnectCalls = 0
        var throwDeadObjectNext = false
        var failNextSocketConnectWith2006 = false
        var ignoreSocketDisconnect = false
        var leaveOutParamUntouchedOnMissingSlot = false
        var leaveProfileOutParamUntouchedOnNegative = false
        var sppConnectedSlot0 = false

        val slots = Collections.synchronizedMap(mutableMapOf<Int, FakeSocketConnectInfo>())
        val queriedSocketSlots = Collections.synchronizedList(mutableListOf<Int>())
        val disconnectedSocketSlots = Collections.synchronizedList(mutableListOf<Int>())
        val observedSocketInfoArrays = Collections.synchronizedList(mutableListOf<Any>())
        private val connectAttemptCount = AtomicInteger(0)

        private fun checkAlive() {
            if (throwDeadObjectNext) throw DeadObjectException("simulated remote death")
        }

        fun ANWBT_ReadLocalAddr(): String {
            checkAlive()
            return "4C:BC:42:1E:AF:33"
        }

        fun ANWBT_GetBTPowerStatus(): Int {
            checkAlive()
            return 1
        }

        fun ANWBT_GetConnectStatus(profile: Int, index: Int): Int {
            checkAlive()
            return if (profile == 0) 1 else 0
        }

        fun ANWBT_GetConnectedDeviceInfo(
            profile: Int,
            address: Array<String?>,
            name: Array<String?>,
            index: Int,
        ): Int {
            checkAlive()
            if (profile == 0) {
                address[0] = "90:B7:90:ED:99:8A"
                name[0] = "iPhone16"
                return 1
            }
            if (!leaveProfileOutParamUntouchedOnNegative) {
                address[0] = ""
                name[0] = ""
            }
            return -1
        }

        fun ANWBT_GetPairedList(
            count: IntArray,
            name: Array<String?>,
            address: Array<String?>,
            cod: IntArray,
        ): Int {
            checkAlive()
            count[0] = 1
            address[0] = "90:B7:90:ED:99:8A"
            name[0] = "iPhone16"
            cod[0] = 1234
            return 1
        }

        fun ANWBT_AudioGetStreamMode(): Int {
            checkAlive()
            return streamMode
        }

        fun ANWBT_AudioSetStreamMode(mode: Int): Int {
            checkAlive()
            streamMode = mode
            return 1
        }

        fun ANWBT_IsCurrentA2DPPlaying(): Boolean {
            checkAlive()
            return a2dpPlaying
        }

        fun ANWBT_A2DPDisconnect(): Int {
            checkAlive()
            a2dpDisconnectCalls++
            a2dpPlaying = false
            return 1
        }

        fun ANWBT_DisconnectMobile(): Int {
            checkAlive()
            return 1
        }

        fun ANWBT_ConnectMobile(address: String): Int {
            checkAlive()
            return 1
        }

        fun ANWBT_RegistrySocketDataCallback(cb: IAnwSocketDataCallBack?): Int {
            checkAlive()
            return 1
        }

        fun ANWBT_UnRegistrySocketDataCallback(cb: IAnwSocketDataCallBack?): Int {
            checkAlive()
            return 1
        }

        fun ANWBT_SocketInit(): Int {
            checkAlive()
            return 1
        }

        fun ANWBT_GetSocketInitStatus(): Boolean {
            checkAlive()
            return true
        }

        fun ANWBT_SocketConnect(
            type: Int,
            address: String,
            uuid: ByteArray,
            scn: Int,
            mtu: Long,
            flags: Long,
            outIndex: IntArray,
        ): Int {
            checkAlive()
            val slot = 0
            outIndex[0] = slot
            connectAttemptCount.incrementAndGet()
            if (failNextSocketConnectWith2006) {
                failNextSocketConnectWith2006 = false
                slots.remove(slot)
            } else {
                slots[slot] = FakeSocketConnectInfo(
                    Address = address,
                    uuid_128b = uuid.copyOf(),
                    nChannel = 1,
                    nConnectStatus = 1,
                )
            }
            return 1
        }

        fun ANWBT_SocketGetDeviceInfobyIndexEx(index: Int, info: Array<FakeSocketConnectInfo?>): Int {
            checkAlive()
            queriedSocketSlots.add(index)
            observedSocketInfoArrays.add(info)
            val entry = slots[index]
            if (entry == null) {
                if (!leaveOutParamUntouchedOnMissingSlot) {
                    info[0] = null
                }
                return ANW_QUERY_STATUS_SLOT_MISSING
            }
            info[0] = entry
            return 1
        }

        fun ANWBT_SocketDisconnect(index: Int): Int {
            checkAlive()
            disconnectedSocketSlots += index
            if (!ignoreSocketDisconnect) {
                slots.remove(index)
            }
            return 1
        }

        fun ANWBT_SPPInit(uuid: ByteArray): Int = 1
        fun ANWBT_GetSPPInitStatus(): Boolean = true
        fun ANWBT_RegistrySPPDataCallback(cb: IAnwSPPDataCallBack?): Int = 1
        fun ANWBT_UnRegistrySPPDataCallback(cb: IAnwSPPDataCallBack?): Int = 1
        fun ANWBT_SPPConnect(address: String, uuid: ByteArray, outIndex: IntArray): Int {
            sppConnectCalls++
            outIndex[0] = 0
            return 1
        }

        fun ANWBT_SPPGetDeviceInfobyIndexEx(
            index: Int,
            connectStatus: IntArray,
            address: Array<String?>,
            name: Array<String?>,
            services: Array<FakeBtService?>,
        ): Int {
            checkAlive()
            if (index == 0 && sppConnectedSlot0) {
                connectStatus[0] = 1
                address[0] = "90:B7:90:ED:99:8A"
                name[0] = "iPhone16"
                services[0] = FakeBtService()
                return 1
            }
            // Deliberately leave out-params untouched on missing slot to prove caller cleared them!
            return ANW_QUERY_STATUS_SLOT_MISSING
        }

        fun ANWBT_SPPDisconnect(index: Int): Int = 1
    }

    private companion object {
        val COMPONENT = ComponentName("com.anwsdk.service", "AnwPhoneLink")
    }
}
