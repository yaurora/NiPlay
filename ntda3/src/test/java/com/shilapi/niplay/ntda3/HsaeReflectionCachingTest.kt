package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class HsaeReflectionCachingTest {

    enum class TestApp { RADIO, USB_MUSIC, BT_MUSIC }

    class CountingSource {
        init {
            constructorCalls.incrementAndGet()
        }

        @Suppress("unused")
        fun getCurrentSource(): TestApp = current

        @Suppress("unused")
        fun getCurrentAudioFocus(): TestApp = currentFocus

        @Suppress("unused")
        fun getCurrentAudioCard(): Int = audioCard

        @Suppress("unused")
        fun getSoundCardType(): Int = 2

        @Suppress("unused")
        fun tryToSwitchSource(app: TestApp): Boolean {
            if (throwOnNextTrySwitch) {
                throwOnNextTrySwitch = false
                throw IllegalStateException("injected dead binder")
            }
            return true
        }

        @Suppress("unused")
        fun mainAudioChanged(app: TestApp, active: Boolean) {
            if (active) {
                current = app
                audioCard = HsaeAudioSource.AUDIO_CARD_MEDIA
            }
        }

        @Suppress("unused")
        fun setAudioCardMode(appId: Int, band: Int) {
            audioCard = HsaeAudioSource.AUDIO_CARD_MEDIA
        }

        @Suppress("unused")
        fun notifyAudioSourceToMcu(ordinal: Int) {
            currentFocus = TestApp.entries[ordinal]
        }

        companion object {
            val constructorCalls = AtomicInteger(0)
            var current: TestApp = TestApp.RADIO
            var currentFocus: TestApp = TestApp.RADIO
            var audioCard: Int = 0
            var throwOnNextTrySwitch = false

            fun reset() {
                constructorCalls.set(0)
                current = TestApp.RADIO
                currentFocus = TestApp.RADIO
                audioCard = 0
                throwOnNextTrySwitch = false
            }
        }
    }

    /** Minimal vendor source missing optional audio focus/card/type getters. */
    class MinimalSource {
        init {
            constructorCalls.incrementAndGet()
        }

        @Suppress("unused")
        fun getCurrentSource(): TestApp = current

        @Suppress("unused")
        fun tryToSwitchSource(app: TestApp): Boolean = true

        @Suppress("unused")
        fun mainAudioChanged(app: TestApp, active: Boolean) {
            if (active) current = app
        }

        @Suppress("unused")
        fun notifyAudioSourceToMcu(ordinal: Int) = Unit

        companion object {
            val constructorCalls = AtomicInteger(0)
            var current: TestApp = TestApp.RADIO

            fun reset() {
                constructorCalls.set(0)
                current = TestApp.RADIO
            }
        }
    }

    /** Broken vendor class missing required tryToSwitchSource method. */
    class BrokenSource {
        @Suppress("unused")
        fun getCurrentSource(): TestApp = TestApp.RADIO
    }

    class FakeA2dpProxy {
        var mode = 0
        var playing = false
        var hfStatus = 0
        var a2dpStatus = 0

        @Suppress("unused")
        fun ANWBT_AudioGetStreamMode(): Int = mode

        @Suppress("unused")
        fun ANWBT_AudioSetStreamMode(newMode: Int): Int {
            mode = newMode
            return 1
        }

        @Suppress("unused")
        fun ANWBT_IsCurrentA2DPPlaying(): Boolean = playing

        @Suppress("unused")
        fun ANWBT_A2DPDisconnect(): Int {
            playing = false
            return 1
        }

        @Suppress("unused")
        fun ANWBT_GetConnectStatus(profileId: Int, index: Int): Int =
            if (profileId == 0) hfStatus else a2dpStatus

        @Suppress("unused")
        fun ANWBT_GetConnectedDeviceInfo(profileId: Int, addr: Array<String?>, name: Array<String?>, index: Int): Int = -1

        @Suppress("unused")
        fun ANWBT_DisconnectMobile(): Int = 1

        @Suppress("unused")
        fun ANWBT_ConnectMobile(address: String): Int = 1
    }

    /** Older firmware proxy lacking ANWBT_DisconnectMobile. */
    class PartialA2dpProxy {
        var mode = 0

        @Suppress("unused")
        fun ANWBT_AudioGetStreamMode(): Int = mode

        @Suppress("unused")
        fun ANWBT_AudioSetStreamMode(newMode: Int): Int {
            mode = newMode
            return 1
        }

        @Suppress("unused")
        fun ANWBT_IsCurrentA2DPPlaying(): Boolean = false

        @Suppress("unused")
        fun ANWBT_A2DPDisconnect(): Int = 1
    }

    @Before
    fun setUp() {
        CountingSource.reset()
        MinimalSource.reset()
        HsaeAudioSource.clearReflectionCacheForTesting()
        AnwServiceMethodCache.clearForTesting()
    }

    @After
    fun tearDown() {
        HsaeAudioSource.clearReflectionCacheForTesting()
        AnwServiceMethodCache.clearForTesting()
    }

    @Test
    fun audioSourceCachesConstructorInstanceAndReflectionMethodsAcrossRepeatedCallsAndInstances() {
        val statuses = mutableListOf<String>()
        val source1 = HsaeAudioSource(CountingSource::class.java, TestApp::class.java, statuses::add)

        assertTrue(source1.switchToAndroidAudio())
        assertEquals(1, CountingSource.constructorCalls.get())
        val lookupsAfterFirstSwitch = source1.reflectionLookupCountForTesting()
        assertTrue(lookupsAfterFirstSwitch > 0)

        // Repeated checks, releases, and switches reuse the SAME Source instance & cached Methods.
        repeat(5) {
            assertTrue(source1.switchToAndroidAudio())
            assertTrue(source1.releaseAndroidAudio())
            assertTrue(source1.switchToAndroidAudio())
        }
        assertEquals("Source instance must be reused across calls", 1, CountingSource.constructorCalls.get())
        assertEquals(
            "no additional reflective lookups after initial resolution",
            lookupsAfterFirstSwitch,
            source1.reflectionLookupCountForTesting(),
        )

        // A new HsaeAudioSource for the same vendor classes reuses cached reflection handles (0 new lookups).
        val source2 = HsaeAudioSource(CountingSource::class.java, TestApp::class.java, statuses::add)
        assertTrue(source2.switchToAndroidAudio())
        assertEquals(2, CountingSource.constructorCalls.get())
        assertEquals(lookupsAfterFirstSwitch, source2.reflectionLookupCountForTesting())
    }

    @Test
    fun audioSourceNegativeCachesMissingOptionalMethodsAndDegradesExplicitlyOnMissingRequiredMethods() {
        val statuses = mutableListOf<String>()
        val minimal = HsaeAudioSource(MinimalSource::class.java, TestApp::class.java, statuses::add)
        assertTrue(minimal.switchToAndroidAudio())
        val lookupsAfterFirst = minimal.reflectionLookupCountForTesting()
        assertTrue(minimal.releaseAndroidAudio())
        assertTrue(minimal.switchToAndroidAudio())
        assertEquals(
            "absent optional getters must be negative-cached instead of re-looked up every readState()",
            lookupsAfterFirst,
            minimal.reflectionLookupCountForTesting(),
        )
        assertEquals(1, MinimalSource.constructorCalls.get())

        val brokenStatuses = mutableListOf<String>()
        val broken = HsaeAudioSource(BrokenSource::class.java, TestApp::class.java, brokenStatuses::add)
        assertFalse(broken.switchToAndroidAudio())
        assertTrue(brokenStatuses.last().contains("Audio source switch failed"))
        val brokenLookups = broken.reflectionLookupCountForTesting()
        assertFalse(broken.switchToAndroidAudio())
        assertEquals(brokenLookups, broken.reflectionLookupCountForTesting())
    }

    @Test
    fun audioSourceRecreatesCachedInstanceAfterTransientVendorErrorAndIsThreadSafe() {
        val statuses = mutableListOf<String>()
        val source = HsaeAudioSource(CountingSource::class.java, TestApp::class.java, statuses::add)
        CountingSource.throwOnNextTrySwitch = true

        assertFalse(source.switchToAndroidAudio())
        assertEquals(1, CountingSource.constructorCalls.get())
        assertTrue(statuses.last().contains("Audio source switch failed"))

        // Error invalidates the cached vendor proxy so the next attempt self-heals with a fresh instance.
        assertTrue(source.switchToAndroidAudio())
        assertEquals(2, CountingSource.constructorCalls.get())

        // Concurrent switch/release calls must stay safe and reuse the healthy instance.
        val executor = Executors.newFixedThreadPool(4)
        val gate = CountDownLatch(1)
        try {
            val futures = (0 until 4).map {
                executor.submit(Callable {
                    gate.await(5, TimeUnit.SECONDS)
                    repeat(20) {
                        assertTrue(source.switchToAndroidAudio())
                    }
                })
            }
            gate.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(2, CountingSource.constructorCalls.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun bluetoothAudioBridgeCachesProxyMethodsAndDegradesCleanlyOnMissingOptionalMethods() {
        val binder = object : Binder() {
            override fun isBinderAlive(): Boolean = true
            override fun pingBinder(): Boolean = true
        }
        val proxy = FakeA2dpProxy()
        val bindContext = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                conn.onServiceConnected(
                    android.content.ComponentName("com.anwsdk.service", "com.anwsdk.service.AnwPhoneLinkService"),
                    binder,
                )
                return true
            }
            override fun unbindService(conn: ServiceConnection) = Unit
        }
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "test-a2dp-bridge").apply { isDaemon = true } }
        try {
            worker.submit(Callable {
                val binding = AnwSharedServiceBinding(
                    resolveBindContext = { it },
                    asInterface = { _, _ -> proxy },
                )
                val bridge = HsaeBluetoothAudio.AnwPhoneLinkA2dpBridge(bindContext, sharedBinding = binding)
                try {
                    assertEquals(0, bridge.audioGetStreamMode())
                    assertEquals(1, bridge.audioSetStreamMode(1))
                    assertFalse(bridge.isCurrentA2dpPlaying())
                    assertEquals(1, bridge.a2dpDisconnect())
                    assertEquals(0, bridge.hfConnectStatus())
                    assertEquals(null, bridge.connectedHfAddress())
                    assertEquals(1, bridge.disconnectMobile())
                    assertEquals(1, bridge.connectMobile("AA:BB:CC:DD:EE:FF"))

                    val missesAfterFirst = AnwServiceMethodCache.missCountForTesting()
                    assertTrue(missesAfterFirst > 0)

                    repeat(5) {
                        assertEquals(1, bridge.audioGetStreamMode())
                        assertEquals(1, bridge.audioSetStreamMode(1))
                        assertFalse(bridge.isCurrentA2dpPlaying())
                        assertEquals(1, bridge.a2dpDisconnect())
                        assertEquals(0, bridge.hfConnectStatus())
                        assertEquals(null, bridge.connectedHfAddress())
                        assertEquals(1, bridge.disconnectMobile())
                        assertEquals(1, bridge.connectMobile("AA:BB:CC:DD:EE:FF"))
                    }
                    assertEquals(missesAfterFirst, AnwServiceMethodCache.missCountForTesting())
                } finally {
                    bridge.close()
                    binding.resetForTesting()
                }

                // Partial proxy missing ANWBT_DisconnectMobile still supports A2DP controls and fails explicitly on disconnectMobile().
                val partialProxy = PartialA2dpProxy()
                val partialBinding = AnwSharedServiceBinding(
                    resolveBindContext = { it },
                    asInterface = { _, _ -> partialProxy },
                )
                val partialBridge = HsaeBluetoothAudio.AnwPhoneLinkA2dpBridge(bindContext, sharedBinding = partialBinding)
                try {
                    assertEquals(0, partialBridge.audioGetStreamMode())
                    assertEquals(1, partialBridge.audioSetStreamMode(1))
                    var missingThrown = false
                    try {
                        partialBridge.disconnectMobile()
                    } catch (_: NoSuchMethodException) {
                        missingThrown = true
                    }
                    assertTrue("missing vendor method must fail loudly with NoSuchMethodException", missingThrown)
                } finally {
                    partialBridge.close()
                    partialBinding.resetForTesting()
                }
            }).get(10, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
    }
}
