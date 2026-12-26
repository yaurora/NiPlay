package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Ntda3AsyncVendorSeamsAndLaunchHintTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        identityDirectory = LocalMfiAuthenticationClient.directory(context())
        identityDirectory.mkdirs()
        context().getSharedPreferences("niplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        identityDirectory.deleteRecursively()
        context().getSharedPreferences("niplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun wirelessStartInvokesControllerStartWithoutWaitingForSlowVendorSeams() {
        val loaderEntered = CountDownLatch(1)
        val releaseSeams = CountDownLatch(1)
        val controllerStartCalled = CountDownLatch(1)
        val vendorSeamsReadyRecorded = CountDownLatch(1)
        val hmiKeys = FakeHmiKeys()
        val handoff = AtomicReference<FakeVoiceKeyHandoff?>()
        val reverse = FakeReverseStatus()
        val controller = mock(CarPlayController::class.java) { invocation ->
            when (invocation.method.name) {
                "start" -> {
                    controllerStartCalled.countDown()
                    null
                }
                "recordWirelessVendorSeamsReady" -> {
                    vendorSeamsReadyRecorded.countDown()
                    null
                }
                else -> RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> controller },
            hotspotBackends = listOf(noopHotspotBackend()),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = {
                    loaderEntered.countDown()
                    releaseSeams.await(5, TimeUnit.SECONDS)
                    ClassLoader.getSystemClassLoader()
                },
                createHmiKeys = { _, _, _ -> hmiKeys },
                createVoiceKeyHandoff = { _, _, isActive, onPressed ->
                    FakeVoiceKeyHandoff(isActive, onPressed).also(handoff::set)
                },
                createReverseStatus = { _, _ -> reverse },
                createAudioSource = { _, _ -> FakeAudioSource() },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
                createMicrophoneGate = { _, _ -> FakeMicrophoneGate() },
            ),
        )
        val startReturned = CountDownLatch(1)
        val starter = Thread({
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            startReturned.countDown()
        }, "test-wireless-start").apply { start() }
        try {
            assertTrue(
                "controller.start() must run immediately without waiting for slow vendor seams",
                controllerStartCalled.await(2, TimeUnit.SECONDS),
            )
            assertTrue(
                "session.start() must return while vendor seams initialize asynchronously",
                startReturned.await(2, TimeUnit.SECONDS),
            )
            assertTrue("vendor seam worker should have started loading", loaderEntered.await(2, TimeUnit.SECONDS))
            assertEquals("seams should not have finished while blocked", 0, hmiKeys.starts.get())

            releaseSeams.countDown()
            assertTrue(
                "VENDOR_SEAMS timing should be recorded once async seams complete",
                vendorSeamsReadyRecorded.await(3, TimeUnit.SECONDS),
            )
            awaitCondition { hmiKeys.starts.get() == 1 && reverse.starts.get() == 1 && handoff.get()?.starts?.get() == 1 }
        } finally {
            releaseSeams.countDown()
            starter.join(3_000)
            session.close()
        }
    }

    @Test
    fun earlyCloseAndStopForReconnectCleanUpLateConstructedVendorSeamsWithoutLeakingIntoNextGeneration() {
        val btCreateEntered = CountDownLatch(1)
        val releaseBtCreate = CountDownLatch(1)
        val gen1Hmi = FakeHmiKeys()
        val gen1Handoff = AtomicReference<FakeVoiceKeyHandoff?>()
        val gen1Reverse = FakeReverseStatus()
        val gen1Audio = FakeAudioSource()
        val gen1Bt = FakeBluetoothAudio()
        val gen1Mic = FakeMicrophoneGate()
        val gen2Hmi = FakeHmiKeys()
        val gen2Bt = FakeBluetoothAudio()
        val btCreateCount = AtomicInteger(0)
        val hmiCreateCount = AtomicInteger(0)

        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, _, _, _ -> mock(CarPlayController::class.java) },
            hotspotBackends = listOf(noopHotspotBackend()),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = { ClassLoader.getSystemClassLoader() },
                createHmiKeys = { _, _, _ ->
                    if (hmiCreateCount.incrementAndGet() == 1) gen1Hmi else gen2Hmi
                },
                createVoiceKeyHandoff = { _, _, isActive, onPressed ->
                    FakeVoiceKeyHandoff(isActive, onPressed).also {
                        if (gen1Handoff.get() == null) gen1Handoff.set(it)
                    }
                },
                createReverseStatus = { _, _ -> gen1Reverse },
                createAudioSource = { _, _ -> gen1Audio },
                createBluetoothAudio = { _, _ ->
                    if (btCreateCount.incrementAndGet() == 1) {
                        btCreateEntered.countDown()
                        releaseBtCreate.await(5, TimeUnit.SECONDS)
                        gen1Bt
                    } else {
                        gen2Bt
                    }
                },
                createMicrophoneGate = { _, _ -> gen1Mic },
            ),
        )
        try {
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            assertEquals("session.start() must return while createBluetoothAudio is still blocked", 1L, releaseBtCreate.count)
            assertTrue("gen1 async worker should reach createBluetoothAudio", btCreateEntered.await(3, TimeUnit.SECONDS))

            // Early stopForReconnect(restoreBluetoothHfp = false) while gen1 is mid-initialization.
            session.stopForReconnect(restoreBluetoothHfp = false)
            assertEquals("already-started gen1 hmiKeys must close", 1, gen1Hmi.closes.get())
            assertEquals("already-started gen1 voiceKeyHandoff must close", 1, gen1Handoff.get()!!.closes.get())
            assertEquals("already-started gen1 reverseStatus must close", 1, gen1Reverse.closes.get())
            assertEquals("already-created gen1 microphoneGate must close", 1, gen1Mic.closes.get())

            // Start gen2 BEFORE gen1's late createBluetoothAudio even returns.
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            awaitCondition { gen2Hmi.starts.get() == 1 }

            // Now let gen1's late createBluetoothAudio return: it must close immediately with restoreHfp=false
            // and must NOT overwrite gen2's bluetoothAudio.
            releaseBtCreate.countDown()
            awaitCondition { gen1Bt.closes.get() == 1 }
            assertEquals(false, gen1Bt.lastCloseRestoreHfp.get())
            assertEquals(0, gen2Bt.closes.get())

            session.close()
            awaitCondition { gen2Bt.closes.get() == 1 && gen2Hmi.closes.get() == 1 }
            assertEquals(true, gen2Bt.lastCloseRestoreHfp.get())
        } finally {
            releaseBtCreate.countDown()
            session.close()
        }
    }

    @Test
    fun pendingAudioSourceAndBluetoothSuppressionApplyWhenVendorSeamsFinishAfterSessionActive() {
        val loaderEntered = CountDownLatch(1)
        val releaseSeams = CountDownLatch(1)
        val audioSource = FakeAudioSource()
        val bluetoothAudio = FakeBluetoothAudio()
        lateinit var listener: AirPlaySessionListener
        lateinit var statusReporter: (CarPlayStatus) -> Unit
        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, sListener, _, report ->
                listener = sListener
                statusReporter = report
                mock(CarPlayController::class.java)
            },
            hotspotBackends = listOf(noopHotspotBackend()),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = {
                    loaderEntered.countDown()
                    releaseSeams.await(5, TimeUnit.SECONDS)
                    ClassLoader.getSystemClassLoader()
                },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed -> FakeVoiceKeyHandoff(isActive, onPressed) },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> audioSource },
                createBluetoothAudio = { _, _ -> bluetoothAudio },
                createMicrophoneGate = { _, _ -> FakeMicrophoneGate() },
                enableWheelKeyLogReader = false,
            ),
        )
        try {
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            assertTrue(loaderEntered.await(2, TimeUnit.SECONDS))

            // Callbacks arrive BEFORE async vendor seams finish initializing.
            val airPlay = mock(AirPlaySession::class.java)
            listener.onSessionActive(airPlay)
            statusReporter(CarPlayStatus.WirelessActive)
            session.onTelephonyAudioStarted()
            assertEquals(0, audioSource.switchCalls.get())
            assertTrue(bluetoothAudio.suppressReasons.isEmpty())

            // Once async vendor seams finish, pending audio switch and BT suppression apply cleanly.
            releaseSeams.countDown()
            awaitCondition {
                audioSource.switchCalls.get() >= 1 &&
                    bluetoothAudio.suppressReasons.contains("wireless-handoff-complete") &&
                    bluetoothAudio.suppressReasons.contains("telephony-start")
            }
        } finally {
            releaseSeams.countDown()
            session.close()
        }
    }

    @Test
    fun sessionEndedBeforeVendorSeamsFinishSkipsAudioSwitchAndAppliesRestore() {
        val loaderEntered = CountDownLatch(1)
        val releaseSeams = CountDownLatch(1)
        val audioSource = FakeAudioSource()
        val bluetoothAudio = FakeBluetoothAudio()
        val controller = mock(CarPlayController::class.java)
        `when`(controller.willRecoverWirelessAutomatically()).thenReturn(false)
        lateinit var listener: AirPlaySessionListener
        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, sListener, _, _ ->
                listener = sListener
                controller
            },
            hotspotBackends = listOf(noopHotspotBackend()),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = {
                    loaderEntered.countDown()
                    releaseSeams.await(5, TimeUnit.SECONDS)
                    ClassLoader.getSystemClassLoader()
                },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed -> FakeVoiceKeyHandoff(isActive, onPressed) },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> audioSource },
                createBluetoothAudio = { _, _ -> bluetoothAudio },
                createMicrophoneGate = { _, _ -> FakeMicrophoneGate() },
                enableWheelKeyLogReader = false,
            ),
        )
        try {
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            assertTrue(loaderEntered.await(2, TimeUnit.SECONDS))

            val airPlay = mock(AirPlaySession::class.java)
            listener.onSessionActive(airPlay)
            listener.onSessionEnded(airPlay)

            releaseSeams.countDown()
            awaitCondition { bluetoothAudio.restoreArgs.isNotEmpty() }
            assertEquals("Ended session must not spuriously switch to Android audio", 0, audioSource.switchCalls.get())
            assertEquals(listOf(true), bluetoothAudio.restoreArgs.toList())
        } finally {
            releaseSeams.countDown()
            session.close()
        }
    }

    @Test
    fun beforeMicrophoneStartWaitsForAsyncMicrophoneGateToPreserveF60() {
        val loaderEntered = CountDownLatch(1)
        val releaseSeams = CountDownLatch(1)
        val fakeGate = FakeMicrophoneGate().apply { acquireResult = false }
        lateinit var capturedEngine: CarPlayMediaEngine
        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            controllerFactory = { _, _, _, _, _, media, _ ->
                capturedEngine = media
                mock(CarPlayController::class.java)
            },
            hotspotBackends = listOf(noopHotspotBackend()),
            vendorSeams = Ntda3VendorSeams(
                hsaeLoader = {
                    loaderEntered.countDown()
                    releaseSeams.await(5, TimeUnit.SECONDS)
                    ClassLoader.getSystemClassLoader()
                },
                createHmiKeys = { _, _, _ -> FakeHmiKeys() },
                createVoiceKeyHandoff = { _, _, isActive, onPressed -> FakeVoiceKeyHandoff(isActive, onPressed) },
                createReverseStatus = { _, _ -> FakeReverseStatus() },
                createAudioSource = { _, _ -> FakeAudioSource() },
                createBluetoothAudio = { _, _ -> FakeBluetoothAudio() },
                createMicrophoneGate = { _, _ -> fakeGate },
                enableWheelKeyLogReader = false,
            ),
        )
        try {
            session.start(
                widthPixels = 1280,
                heightPixels = 720,
                transport = CarPlayTransport.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
            )
            assertTrue(loaderEntered.await(2, TimeUnit.SECONDS))

            val countingSink = CarPlayMediaEngine::class.java.getDeclaredField("sink")
                .apply { isAccessible = true }.get(capturedEngine)
            val realSink = FrameCountingMediaSink::class.java.getDeclaredField("sink")
                .apply { isAccessible = true }.get(countingSink) as AndroidMediaSink
            @Suppress("UNCHECKED_CAST")
            val beforeStart = AndroidMediaSink::class.java.getDeclaredField("beforeMicrophoneStart")
                .apply { isAccessible = true }
                .get(realSink) as (AudioStreamId, MicrophoneConfig) -> Boolean

            val streamId = AudioStreamId(100, "telephony")
            val micConfig = MicrophoneConfig(
                audioType = "telephony",
                sampleRate = 16_000,
                channels = 1,
                payloadType = 100,
                frameMillis = 20,
                host = InetAddress.getLoopbackAddress(),
                port = 9,
                key = ByteArray(32),
            )
            val result = AtomicReference<Boolean?>()
            val finished = CountDownLatch(1)
            val worker = Thread({
                result.set(beforeStart(streamId, micConfig))
                finished.countDown()
            }, "test-mic-acquire").apply { start() }

            // Must wait for the in-flight microphoneGate instead of bypassing F60 with true.
            assertFalse("beforeMicrophoneStart must not bypass async microphoneGate", finished.await(80, TimeUnit.MILLISECONDS))
            releaseSeams.countDown()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            worker.join(2_000)
            assertEquals(false, result.get())
            assertEquals(listOf("100:telephony"), fakeGate.acquiredKeys.toList())
        } finally {
            releaseSeams.countDown()
            session.close()
        }
    }

    @Test
    fun stage0LaunchHintSurvivesSlowHotspotPrepButStillExpiresAndClearsForUnrelatedStarts() {
        var powerChecks = 0
        var fullLookups = 0
        val reused = resolveAnwRemoteAddressWithHint(
            hint = AnwBluetoothLaunchHint("11:22:33:44:55:66", verifiedAtMillis = 1_000L),
            effectivePreferred = "11:22:33:44:55:66",
            nowMillis = 16_000L, // 15 s spent in hotspot / teardown prep
            requirePowered = { powerChecks++ },
            saveConnectedAddress = {},
            onStatus = {},
            fallbackLookup = {
                fullLookups++
                "AA:BB:CC:DD:EE:FF"
            },
        )
        assertEquals("11:22:33:44:55:66", reused)
        assertEquals(1, powerChecks)
        assertEquals(0, fullLookups)

        val expired = resolveAnwRemoteAddressWithHint(
            hint = AnwBluetoothLaunchHint("11:22:33:44:55:66", verifiedAtMillis = 1_000L),
            effectivePreferred = "11:22:33:44:55:66",
            nowMillis = 1_000L + LAUNCH_HINT_FRESHNESS_MS + 1L,
            requirePowered = { powerChecks++ },
            saveConnectedAddress = {},
            onStatus = {},
            fallbackLookup = {
                fullLookups++
                "11:22:33:44:55:66"
            },
        )
        assertEquals("11:22:33:44:55:66", expired)
        assertEquals(1, fullLookups)

        val session = Ntda3CarPlaySession(context(), {}, {})
        session.recordBluetoothLaunchTarget("11:22:33:44:55:66")
        session.recordBluetoothLaunchTarget(null)
        assertNull("Unverified start must clear any unconsumed Stage-0 hint", session.consumeBluetoothLaunchHint())
    }

    private fun awaitCondition(timeoutMillis: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!predicate() && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("Condition not met within ${timeoutMillis}ms", predicate())
    }

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private fun noopHotspotBackend() = object : HotspotBackend {
        override fun start(): Boolean = false
        override fun prepareWifiDirect(): Boolean = true
        override fun readCredentials() = null
    }

    private enum class FakeApp { RADIO, USB_MUSIC }

    private class FakeSourceApi {
        @Suppress("unused")
        fun getCurrentSource(): FakeApp = FakeApp.RADIO
    }

    private class FakeAudioSource : HsaeAudioSource(FakeSourceApi::class.java, FakeApp::class.java, {}) {
        val switchCalls = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)
        override fun switchToAndroidAudio(): Boolean {
            switchCalls.incrementAndGet()
            return true
        }

        override fun releaseAndroidAudio(): Boolean {
            releaseCalls.incrementAndGet()
            return true
        }
    }

    private class FakeBluetoothAudio : HsaeBluetoothAudio(
        bridgeProvider = { error("unused") },
        onStatus = {},
        executor = Executor { it.run() },
    ) {
        val suppressReasons = Collections.synchronizedList(mutableListOf<String>())
        val restoreArgs = Collections.synchronizedList(mutableListOf<Boolean>())
        val closes = AtomicInteger(0)
        val lastCloseRestoreHfp = AtomicReference<Boolean?>(null)
        override fun suppressForCarPlay(reason: String) {
            suppressReasons += reason
        }

        override fun restoreAfterCarPlay() = restoreAfterCarPlay(true)
        override fun restoreAfterCarPlay(restoreHfp: Boolean) {
            restoreArgs += restoreHfp
        }

        override fun close(restoreHfp: Boolean) {
            closes.incrementAndGet()
            lastCloseRestoreHfp.set(restoreHfp)
        }
    }

    private class FakeHmiKeys : HsaeHmiKeys(ClassLoader.getSystemClassLoader(), {}, {}) {
        val starts = AtomicInteger(0)
        val closes = AtomicInteger(0)
        override fun start(): Boolean {
            starts.incrementAndGet()
            return true
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class FakeVoiceKeyHandoff(
        val isActive: () -> Boolean,
        val onPressed: () -> Unit,
    ) : HsaeVoiceKeyHandoff(ClassLoader.getSystemClassLoader(), {}, isActive, onPressed, scheduleDelayed = { _, _ -> }) {
        val starts = AtomicInteger(0)
        val closes = AtomicInteger(0)
        override fun start(): Boolean {
            starts.incrementAndGet()
            return true
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class FakeReverseStatus : HsaeReverseStatus(ClassLoader.getSystemClassLoader(), {}) {
        val starts = AtomicInteger(0)
        val closes = AtomicInteger(0)
        override fun start(onStateChange: (State) -> Unit): Boolean {
            starts.incrementAndGet()
            return true
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class FakeMicrophoneGate : HsaeMicrophoneGate(
        classLoader = ClassLoader.getSystemClassLoader(),
        onDiagnostic = {},
        voiceBinderPublished = { false },
        readCaptureStatus = { null },
        customRunAsync = { it() },
    ) {
        @Volatile var acquireResult = true
        val acquiredKeys = Collections.synchronizedList(mutableListOf<String>())
        val closes = AtomicInteger(0)
        override fun acquire(streamKey: String): Boolean {
            acquiredKeys += streamKey
            return acquireResult
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }
}
