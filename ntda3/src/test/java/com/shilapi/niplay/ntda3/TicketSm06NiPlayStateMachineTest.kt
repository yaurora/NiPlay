package com.shilapi.niplay.ntda3

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class TicketSm06NiPlayStateMachineTest {

    @Test
    fun anwLinkWaitFailurePreservesInterruptedIOException() {
        val interrupted = InterruptedIOException("cancelled")
        assertSame(interrupted, anwLinkWaitFailure(interrupted))

        val regular = IOException("link down")
        val wrapped = anwLinkWaitFailure(regular)
        assertFalse(wrapped is InterruptedIOException)
        assertTrue(wrapped.message.orEmpty().contains(ANW_PAIRING_PROMPT_HINT))
        assertSame(regular, wrapped.cause)
    }

    @Test
    fun multiPairedDevicesDoNotConvergeOnEmpty109OrEmptyLiveProfile() {
        val multiPaired = listOf(
            "90:B7:90:ED:99:8A" to "Phone A",
            "74:29:59:A5:23:48" to "Phone B",
        )
        val fake109 = FakeAnwMulti(
            pairedDevices = multiPaired,
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTED,
        )
        val acquire109Err = runCatching {
            acquireAnwRemoteAddress(
                anw = fake109,
                preferredAddress = "74:29:59:A5:23:48",
                sleeper = {},
            )
        }.exceptionOrNull()
        assertTrue(acquire109Err is IOException)

        val proactive109 = attemptAnwProactiveBluetoothConnect(
            anw = fake109,
            preferredAddress = "74:29:59:A5:23:48",
        )
        assertTrue(proactive109 is AnwProactiveBluetoothResult.OtherDeviceConnected)
        assertEquals(
            "",
            (proactive109 as AnwProactiveBluetoothResult.OtherDeviceConnected).connectedAddress,
        )

        val fakeLiveEmpty = FakeAnwMulti(
            pairedDevices = multiPaired,
            hfStatus = 1,
        )
        val acquireLiveErr = runCatching {
            acquireAnwRemoteAddress(
                anw = fakeLiveEmpty,
                preferredAddress = "74:29:59:A5:23:48",
                sleeper = {},
            )
        }.exceptionOrNull()
        assertTrue(acquireLiveErr is IOException)

        val proactiveLive = attemptAnwProactiveBluetoothConnect(
            anw = fakeLiveEmpty,
            preferredAddress = "74:29:59:A5:23:48",
        )
        assertFalse(proactiveLive is AnwProactiveBluetoothResult.Connected)
        assertTrue(proactiveLive is AnwProactiveBluetoothResult.Dialing)
    }

    @Test
    fun serviceDisconnectResetsSocketLinkPreparedAndPrepFailure() {
        val context = RuntimeEnvironment.getApplication()
        val client = AnwSocketClient(context, mode = AnwBluetoothMode.CLIENT, bindTimeoutMillis = 500L)
        val preparedField = AnwSocketClient::class.java.getDeclaredField("socketLinkPrepared")
        preparedField.isAccessible = true
        val failureField = AnwSocketClient::class.java.getDeclaredField("socketPrepFailure")
        failureField.isAccessible = true
        val connField = AnwSocketClient::class.java.getDeclaredField("serviceConnection")
        connField.isAccessible = true

        preparedField.setBoolean(client, true)
        failureField.set(client, IOException("prep failed"))
        val fakeConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: android.os.IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        // Trigger real bind() so onServiceDisconnected belongs to AnwSocketClient.
        try {
            val worker = Executors.newSingleThreadExecutor()
            try {
                val future = worker.submit { runCatching { client.bind() } }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                var realConn: ServiceConnection? = null
                while (realConn == null && System.nanoTime() < deadline) {
                    realConn = connField.get(client) as? ServiceConnection
                    if (realConn == null) Thread.sleep(5L)
                }
                assertNotNull("bind() should register ServiceConnection", realConn ?: fakeConnection)
                assertNotNull("real ServiceConnection required", realConn)
                preparedField.setBoolean(client, true)
                failureField.set(client, IOException("prep failed"))
                realConn!!.onServiceDisconnected(ComponentName("com.anwsdk.service", "AnwSdkService"))
                assertFalse(preparedField.getBoolean(client))
                assertNull(failureField.get(client))
                client.close()
                future.cancel(true)
            } finally {
                worker.shutdownNow()
            }
        } catch (error: Throwable) {
            client.close()
            throw error
        }
    }

    @Test
    fun vendorKeySeamsInitializeBeforeControllerStart() {
        val order = mutableListOf<String>()
        val controller = mock(CarPlayController::class.java)
        doAnswer { order += "controller.start" }.`when`(controller).start()
        val session = createSession(
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createAudioSource = { _, _ ->
                    order += "audioSource"
                    FakeAudioSource()
                },
                createBluetoothAudio = { _, _ ->
                    order += "bluetoothAudio"
                    FakeBluetoothAudio()
                },
                createHmiKeys = { _, _, _ ->
                    order += "hmiKeys"
                    FakeHmiKeys()
                },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
        )
        session.start(800, 480)
        assertTrue(order.indexOf("audioSource") in 0 until order.indexOf("controller.start"))
        assertTrue(order.indexOf("bluetoothAudio") in 0 until order.indexOf("controller.start"))
        assertTrue(order.indexOf("hmiKeys") in 0 until order.indexOf("controller.start"))
        session.close()
    }

    @Test
    fun reconnectClearsTerminalStatusAndResetsFirstFrameFlag() {
        val firstFrames = mutableListOf<Long>()
        val controller = mock(CarPlayController::class.java)
        lateinit var listener: AirPlaySessionListener
        lateinit var statusReporter: (CarPlayStatus) -> Unit
        val session = createSession(
            onFirstFrame = { firstFrames += it },
            controllerFactory = { _, _, _, _, sListener, _, onStatus ->
                listener = sListener
                statusReporter = onStatus
                controller
            },
            scheduleRecovery = { _, _ -> },
        )
        session.start(800, 480, CarPlayTransport.WIRED)
        val airPlay = mock(AirPlaySession::class.java)
        listener.onVideoFrameRendered(airPlay)
        listener.onVideoFrameRendered(airPlay)
        assertEquals(1, firstFrames.size)

        statusReporter(CarPlayStatus.Failed("cable glitch"))
        assertFalse(session.isSessionActiveOrConnecting)

        session.reconnect(800, 480, CarPlayTransport.WIRED)
        verify(controller).reconnectIphone()
        assertTrue(session.isSessionActiveOrConnecting)

        listener.onVideoFrameRendered(airPlay)
        assertEquals(2, firstFrames.size)
        session.close()
    }

    @Test
    fun closeBumpsRecoveryGenerationBeforeBlockingBluetoothClose() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val controller = mock(CarPlayController::class.java)
        lateinit var statusReporter: (CarPlayStatus) -> Unit
        val btAudio = FakeBluetoothAudio(onClose = {
            scheduled.forEach { it.second.invoke() }
        })
        val session = createSession(
            controllerFactory = { _, _, _, _, _, _, onStatus ->
                statusReporter = onStatus
                controller
            },
            scheduleRecovery = { delay, action -> scheduled += delay to action },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createBluetoothAudio = { _, _ -> btAudio },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
        )
        session.start(800, 480, CarPlayTransport.WIRED)
        statusReporter(CarPlayStatus.Failed("transient"))
        assertEquals(1, scheduled.size)

        session.close()
        verify(controller, never()).recoverIphoneAutomatically()
    }

    @Test
    fun onSessionEndedAlignsHfpRestoreWithControllerRecoveryAndRestoresOnTerminalTransportError() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val btAudio = FakeBluetoothAudio()
        val controller = mock(CarPlayController::class.java)
        var willRecover = true
        `when`(controller.willRecoverWirelessAutomatically()).thenAnswer { willRecover }
        lateinit var listener: AirPlaySessionListener
        val session = createSession(
            controllerFactory = { _, _, _, _, sListener, _, _ ->
                listener = sListener
                controller
            },
            scheduleRecovery = { delay, action -> scheduled += delay to action },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createBluetoothAudio = { _, _ -> btAudio },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
            ),
            hotspotBackends = listOf(object : HotspotBackend {
                override fun start(): Boolean = false
                override fun prepareWifiDirect(): Boolean = true
                override fun readCredentials() = null
            }),
        )
        session.start(800, 480, CarPlayTransport.WIRELESS, WirelessHotspotMode.WIFI_P2P)
        assertTrue(session.awaitVendorSeamsForTest(3_000L))
        val airPlay = mock(AirPlaySession::class.java)

        listener.onSessionActive(airPlay)
        listener.onSessionEnded(airPlay)
        assertTrue(scheduled.isEmpty())
        assertEquals(false, btAudio.lastRestoreHfpArg)

        willRecover = false
        listener.onSessionActive(airPlay)
        listener.onSessionEnded(airPlay)
        assertTrue(scheduled.isEmpty())
        assertEquals(true, btAudio.lastRestoreHfpArg)

        willRecover = true
        listener.onTransportError("socket closed")
        assertTrue(scheduled.isEmpty())
        assertEquals(true, btAudio.lastRestoreHfpArg)

        willRecover = false
        listener.onTransportError("terminal socket closed")
        assertTrue(scheduled.isEmpty())
        assertEquals(true, btAudio.lastRestoreHfpArg)
        session.close()
    }

    @Test
    fun serializedSessionCallbacksAvoidStaleTeardownAndReaderLeaks() {
        val activeReaders = AtomicInteger(0)
        val createdReaders = mutableListOf<TrackingWheelKeyLogReader>()
        val controller = mock(CarPlayController::class.java)
        lateinit var listener: AirPlaySessionListener
        val session = createSession(
            controllerFactory = { _, _, _, _, sListener, _, _ ->
                listener = sListener
                controller
            },
            scheduleRecovery = { _, _ -> },
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceProbe = { _, _ -> FakeVoiceProbe() },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createWheelKeyLogReader = { _, _, isActive, onAction ->
                    TrackingWheelKeyLogReader(isActive, onAction, activeReaders).also {
                        synchronized(createdReaders) { createdReaders += it }
                    }
                },
                enableWheelKeyLogReader = true,
            ),
        )
        session.start(800, 480)
        val sessionA = mock(AirPlaySession::class.java)
        val sessionB = mock(AirPlaySession::class.java)
        listener.onSessionActive(sessionA)
        val worker = Executors.newFixedThreadPool(2)
        try {
            val gate = CountDownLatch(1)
            val f1 = worker.submit {
                gate.await()
                listener.onSessionActive(sessionB)
            }
            val f2 = worker.submit {
                gate.await()
                listener.onSessionEnded(sessionA)
            }
            gate.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
        assertTrue(session.isCarPlayActive)
        assertEquals("only one reader should stay active after concurrent B-active / A-end", 1, activeReaders.get())
        session.close()
        assertEquals(0, activeReaders.get())
    }

    @Test
    fun niPlayActivityGuardsWiredFlagAndPreservesStatusOnVpnCancel() {
        org.mockito.Mockito.mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().single()
            `when`(session.isCarPlayActive).thenReturn(true)
            `when`(session.isSessionActiveOrConnecting).thenReturn(true)
            val wiredFlagField = NiPlayActivity::class.java.getDeclaredField("wiredLaunchInFlightGeneration")
            wiredFlagField.isAccessible = true
            val pendingWiredField = NiPlayActivity::class.java.getDeclaredField("pendingWiredGeneration")
            pendingWiredField.isAccessible = true
            val lastStatusField = NiPlayActivity::class.java.getDeclaredField("lastCarPlayStatus")
            lastStatusField.isAccessible = true
            val autoConnectorField = NiPlayActivity::class.java.getDeclaredField("bluetoothAutoConnector")
            autoConnectorField.isAccessible = true
            val isConnectingField = Ntda3BluetoothAutoConnector::class.java.getDeclaredField("isSessionConnecting")
            isConnectingField.isAccessible = true

            `when`(session.isSessionActiveOrConnecting).thenReturn(false)
            @Suppress("UNCHECKED_CAST")
            val isSessionConnecting = isConnectingField.get(autoConnectorField.get(activity)) as () -> Boolean
            wiredFlagField.setLong(activity, 99L)
            assertTrue(isSessionConnecting())
            wiredFlagField.setLong(activity, 0L)
            pendingWiredField.setLong(activity, 7L)
            assertTrue(isSessionConnecting())
            pendingWiredField.setLong(activity, 0L)

            // Switching to wireless while wired launch flag is set clears wiredLaunchInFlightGeneration.
            wiredFlagField.setLong(activity, 42L)
            val launchWireless = NiPlayActivity::class.java.getDeclaredMethod(
                "launchWirelessCarPlay",
                WirelessHotspotMode::class.java,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                Boolean::class.javaPrimitiveType,
            )
            launchWireless.isAccessible = true
            launchWireless.invoke(activity, WirelessHotspotMode.WIFI_P2P, false, null, null, false)
            assertEquals(0L, wiredFlagField.getLong(activity))

            // Denying VPN consent over an active wireless session preserves WirelessActive instead of Idle.
            `when`(session.isCarPlayActive).thenReturn(true)
            `when`(session.isSessionActiveOrConnecting).thenReturn(true)
            lastStatusField.set(activity, CarPlayStatus.WirelessActive)
            val startWired = NiPlayActivity::class.java.getDeclaredMethod("startWiredCarPlay")
            startWired.isAccessible = true
            startWired.invoke(activity)
            val onActivityResult = NiPlayActivity::class.java.getDeclaredMethod(
                "onActivityResult",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                android.content.Intent::class.java,
            )
            onActivityResult.isAccessible = true
            val requestCode = NiPlayActivity::class.java.getDeclaredField("VPN_CONSENT_REQUEST")
                .apply { isAccessible = true }.getInt(null)
            onActivityResult.invoke(activity, requestCode, android.app.Activity.RESULT_CANCELED, null)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(0L, wiredFlagField.getLong(activity))
            assertEquals(CarPlayStatus.WirelessActive, lastStatusField.get(activity))

            activity.finish()
        }
    }

    private fun createSession(
        onFirstFrame: (Long) -> Unit = {},
        controllerFactory: (
            com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig,
            com.shilapi.xcertplay.airplay.AirPlayConfig,
            com.shilapi.xcertplay.airplay.AirPlayIdentity,
            com.shilapi.xcertplay.airplay.PairingStore,
            AirPlaySessionListener,
            CarPlayMediaEngine,
            (CarPlayStatus) -> Unit,
        ) -> CarPlayController,
        scheduleRecovery: (Long, () -> Unit) -> Unit = { _, _ -> },
        vendorSeams: Ntda3VendorSeams = Ntda3VendorSeams(
            hsaeLoader = { ClassLoader.getSystemClassLoader() },
            createHmiKeys = { _, _, _ -> FakeHmiKeys() },
            createVoiceProbe = { _, _ -> FakeVoiceProbe() },
            createReverseStatus = { _, _ -> FakeReverseStatus() },
        ),
        hotspotBackends: List<HotspotBackend>? = null,
    ): Ntda3CarPlaySession {
        val context: Context = RuntimeEnvironment.getApplication()
        val idDir = File(context.cacheDir, "sm06-mfi").apply { mkdirs() }
        return Ntda3CarPlaySession(
            context = context,
            onStatus = {},
            onFirstFrame = onFirstFrame,
            installIdentity = { idDir },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = controllerFactory,
            scheduleRecovery = scheduleRecovery,
            hotspotBackends = hotspotBackends,
            vendorSeams = vendorSeams,
        )
    }

    @Suppress("unused")
    private class FakeAnwMulti(
        private val pairedDevices: List<Pair<String, String>>,
        private val hfStatus: Int = 0,
        private val a2dpStatus: Int = 0,
        private val connectReturnCode: Int = 0,
    ) {
        fun ANWBT_GetBTPowerStatus(): Int = 1
        fun ANWBT_GetConnectStatus(profile: Int, index: Int): Int =
            when (profile) {
                0 -> hfStatus
                2 -> a2dpStatus
                else -> 0
            }

        fun ANWBT_GetConnectedDeviceInfo(
            profile: Int,
            name: Array<String?>,
            address: Array<String?>,
            index: Int,
        ): Int {
            name[0] = ""
            address[0] = ""
            return -1
        }

        fun ANWBT_GetPairedList(
            names: Array<String?>,
            addresses: Array<String?>,
            count: IntArray,
        ): Int {
            count[0] = pairedDevices.size
            for (i in pairedDevices.indices) {
                if (i < names.size && i < addresses.size) {
                    addresses[i] = pairedDevices[i].first
                    names[i] = pairedDevices[i].second
                }
            }
            return 0
        }

        fun ANWBT_ConnectMobile(target: String): Int = connectReturnCode
        fun ANWBT_DisconnectMobile(): Int = 0
    }

    private enum class FakeApp { RADIO, USB_MUSIC }

    private class FakeSourceApi {
        @Suppress("unused")
        fun getCurrentSource(): FakeApp = FakeApp.RADIO
    }

    private class FakeAudioSource : HsaeAudioSource(FakeSourceApi::class.java, FakeApp::class.java, {}) {
        override fun switchToAndroidAudio(): Boolean = true
        override fun releaseAndroidAudio(): Boolean = true
    }

    private class FakeBluetoothAudio(
        private val onClose: () -> Unit = {},
    ) : HsaeBluetoothAudio(
        bridgeProvider = { error("unused") },
        onStatus = {},
        executor = java.util.concurrent.Executor { it.run() },
    ) {
        var lastRestoreHfpArg: Boolean? = null
        override fun suppressForCarPlay(reason: String) = Unit
        override fun restoreAfterCarPlay() = restoreAfterCarPlay(true)
        override fun restoreAfterCarPlay(restoreHfp: Boolean) {
            lastRestoreHfpArg = restoreHfp
        }
        override fun close(restoreHfp: Boolean) {
            onClose()
        }
    }

    private class FakeHmiKeys : HsaeHmiKeys(ClassLoader.getSystemClassLoader(), {}, {}) {
        override fun start(): Boolean = true
        override fun close() = Unit
    }

    private class FakeVoiceProbe : HsaeVoiceProbe(ClassLoader.getSystemClassLoader(), {}) {
        override fun start(): Boolean = true
        override fun close() = Unit
    }

    private class FakeReverseStatus : HsaeReverseStatus(ClassLoader.getSystemClassLoader(), {}) {
        override fun start(onStateChange: (HsaeReverseStatus.State) -> Unit): Boolean = true
        override fun close() = Unit
    }

    private class TrackingWheelKeyLogReader(
        isActive: () -> Boolean,
        onAction: (HsaeWheelKeyLogReader.WheelKeyAction) -> Unit,
        private val activeCount: AtomicInteger,
    ) : HsaeWheelKeyLogReader(
        packageName = "com.shilapi.niplay.ntda3",
        hasPermission = { false },
        onDiagnostic = {},
        isCarPlayActive = isActive,
        onWheelKey = onAction,
    ) {
        private val closed = AtomicBoolean(false)
        override fun start(): Boolean {
            activeCount.incrementAndGet()
            return true
        }
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                activeCount.decrementAndGet()
            }
        }
    }
}
