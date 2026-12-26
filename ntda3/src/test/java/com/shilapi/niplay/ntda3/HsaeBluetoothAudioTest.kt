package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class HsaeBluetoothAudioTest {

    private class FakePhoneLinkBridge(
        var streamMode: Int = 0,
        var a2dpPlaying: Boolean = true,
        var setStreamModeResult: Int = 1,
        var disconnectResult: Int = 1,
        var hfConnectStatusValue: Int = 0,
        var connectedHfAddressValue: String? = null,
        var a2dpConnectStatusValue: Int = 0,
        var connectedA2dpAddressValue: String? = null,
        var disconnectMobileResult: Int = 1,
        var connectMobileResult: Int = 1,
    ) : HsaeBluetoothAudio.A2dpBridge {
        val setModeCalls = mutableListOf<Int>()
        var disconnectCalls = 0
        var disconnectMobileCalls = 0
        val connectMobileCalls = mutableListOf<String>()
        var closed = false

        override fun audioGetStreamMode(): Int = streamMode

        override fun audioSetStreamMode(mode: Int): Int {
            setModeCalls += mode
            if (setStreamModeResult >= 0) streamMode = mode
            return setStreamModeResult
        }

        override fun isCurrentA2dpPlaying(): Boolean = a2dpPlaying

        override fun a2dpDisconnect(): Int {
            disconnectCalls++
            if (disconnectResult >= 0) a2dpPlaying = false
            return disconnectResult
        }

        override fun hfConnectStatus(): Int = hfConnectStatusValue

        override fun connectedHfAddress(): String? = connectedHfAddressValue

        override fun a2dpConnectStatus(): Int = a2dpConnectStatusValue

        override fun connectedA2dpAddress(): String? = connectedA2dpAddressValue

        override fun disconnectMobile(): Int {
            disconnectMobileCalls++
            if (disconnectMobileResult >= 0) {
                hfConnectStatusValue = 0
                connectedHfAddressValue = null
            }
            return disconnectMobileResult
        }

        override fun connectMobile(address: String): Int {
            connectMobileCalls += address
            if (connectMobileResult >= 0) {
                hfConnectStatusValue = 1
                connectedHfAddressValue = address
            }
            return connectMobileResult
        }

        override fun close() {
            closed = true
        }
    }

    private val inlineExecutor = Executor { it.run() }

    @Test
    fun suppressMutesA2dpStreamAndDisconnectsA2dpThenRestoresOnClose() {
        val bridge = FakePhoneLinkBridge(streamMode = 0, a2dpPlaying = true)
        val statuses = mutableListOf<String>()
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = { statuses.add(it) },
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        assertEquals(listOf(1), bridge.setModeCalls)
        assertEquals(1, bridge.disconnectCalls)
        assertEquals(1, bridge.streamMode)
        assertFalse(bridge.a2dpPlaying)
        assertTrue(statuses.last().contains("0->1"))

        audio.restoreAfterCarPlay()
        assertEquals(listOf(1, 0), bridge.setModeCalls)
        assertEquals(0, bridge.streamMode)

        audio.close()
        assertTrue(bridge.closed)
        // Already restored before close; close does not repeat restore unnecessarily.
        assertEquals(listOf(1, 0), bridge.setModeCalls)
    }

    @Test
    fun repeatSuppressDuringCommandDisconnectsA2dpAgainWithoutLosingRestoreState() {
        val bridge = FakePhoneLinkBridge(streamMode = 0, a2dpPlaying = false)
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = {},
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        bridge.a2dpPlaying = true
        audio.suppressForCarPlay("command:disableBluetooth")
        audio.close()

        assertEquals(listOf(1, 0), bridge.setModeCalls)
        assertEquals(2, bridge.disconnectCalls)
        assertEquals(0, bridge.streamMode)
    }

    @Test
    fun doesNotUnmuteOnCloseIfStreamWasAlreadyMutedBeforeCarPlay() {
        val bridge = FakePhoneLinkBridge(streamMode = 1, a2dpPlaying = false)
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = {},
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        audio.close()

        assertTrue(bridge.setModeCalls.isEmpty())
        assertEquals(1, bridge.disconnectCalls)
        assertTrue(bridge.closed)
    }

    @Test
    fun reportsUnavailableBridgeLoudlyWithoutCrashing() {
        val statuses = mutableListOf<String>()
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { throw IOException("ANW PhoneLink service is unavailable") },
            onStatus = { statuses.add(it) },
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        audio.close()

        assertTrue(statuses.single().contains("unavailable"))
    }

    @Test
    fun suppressDisconnectsActiveHfpAndRestoresItOnSessionEndWithoutLoggingMac() {
        val mac = "AA:BB:CC:DD:EE:FF"
        val bridge = FakePhoneLinkBridge(
            streamMode = 0,
            a2dpPlaying = true,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = mac,
        )
        val statuses = mutableListOf<String>()
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = { statuses.add(it) },
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        assertEquals(1, bridge.disconnectMobileCalls)
        assertEquals(0, bridge.hfConnectStatusValue)
        assertTrue(statuses.last().contains("hfp=1->0"))
        assertTrue(statuses.last().contains("restoreSaved=true"))
        assertTrue(statuses.none { it.contains(mac) })

        audio.restoreAfterCarPlay()
        assertEquals(listOf(mac), bridge.connectMobileCalls)
        assertEquals(1, bridge.hfConnectStatusValue)
        assertTrue(statuses.none { it.contains(mac) })

        audio.close()
        assertEquals(listOf(mac), bridge.connectMobileCalls)
        assertTrue(bridge.closed)
    }

    @Test
    fun restoresHfpEvenWhenA2dpStreamWasAlreadyMuted() {
        val mac = "11:22:33:44:55:66"
        val bridge = FakePhoneLinkBridge(
            streamMode = 1,
            a2dpPlaying = false,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = mac,
        )
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = {},
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        assertEquals(1, bridge.disconnectMobileCalls)
        assertTrue(bridge.setModeCalls.isEmpty())

        audio.restoreAfterCarPlay()
        assertTrue(bridge.setModeCalls.isEmpty())
        assertEquals(listOf(mac), bridge.connectMobileCalls)
        audio.close()
    }

    @Test
    fun skipsHfpDisconnectWhenNotConnectedAndSkipsRestoreWhenAlreadyConnected() {
        val disconnectedBridge = FakePhoneLinkBridge(streamMode = 0, hfConnectStatusValue = 0)
        val audioWhenDown = HsaeBluetoothAudio(
            bridgeProvider = { disconnectedBridge },
            onStatus = {},
            executor = inlineExecutor,
        )
        audioWhenDown.suppressForCarPlay("telephony-start")
        assertEquals(0, disconnectedBridge.disconnectMobileCalls)
        audioWhenDown.close()

        val bridge = FakePhoneLinkBridge(
            streamMode = 0,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = "AA:BB:CC:DD:EE:FF",
        )
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = {},
            executor = inlineExecutor,
        )
        audio.suppressForCarPlay("session-active")
        bridge.hfConnectStatusValue = 1
        audio.restoreAfterCarPlay()
        assertTrue(bridge.connectMobileCalls.isEmpty())
        audio.close()
    }

    @Test
    fun closeWithoutHfpRestoreReEnablesA2dpStreamWithoutRedialingOldPhone() {
        val oldMac = "AA:BB:CC:DD:EE:FF"
        val bridge = FakePhoneLinkBridge(
            streamMode = 0,
            a2dpPlaying = true,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = oldMac,
        )
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = {},
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        assertEquals(listOf(1), bridge.setModeCalls)
        assertEquals(1, bridge.disconnectMobileCalls)

        audio.close(restoreHfp = false)
        assertEquals(listOf(1, 0), bridge.setModeCalls)
        assertEquals(0, bridge.streamMode)
        assertTrue(bridge.connectMobileCalls.isEmpty())
        assertTrue(bridge.closed)
    }

    @Test
    fun filtersAllZeroBtAddressInSuppressAndDoesNotDialZeroAddressOnRestore() {
        val bridge = FakePhoneLinkBridge(
            streamMode = 0,
            a2dpPlaying = true,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = "00:00:00:00:00:00",
        )
        val statuses = mutableListOf<String>()
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = statuses::add,
            executor = inlineExecutor,
        )

        audio.suppressForCarPlay("session-active")
        assertTrue(statuses.last().contains("restoreSaved=false"))
        audio.restoreAfterCarPlay()
        assertTrue(bridge.connectMobileCalls.isEmpty())
        audio.close()
    }

    @Test
    fun interruptedBridgeBindUnbindsConnectionAndRestoresInterruptFlag() {
        var bindCount = 0
        var unbindCount = 0
        val context = object : ContextWrapper(null) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                bindCount++
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                unbindCount++
            }
        }
        val bridge = HsaeBluetoothAudio.AnwPhoneLinkA2dpBridge(context)
        val errorRef = AtomicReference<Throwable?>()
        val interruptedAfterThrow = AtomicReference(false)
        val started = CountDownLatch(1)
        val worker = Thread {
            started.countDown()
            try {
                bridge.audioGetStreamMode()
            } catch (error: Throwable) {
                errorRef.set(error)
                interruptedAfterThrow.set(Thread.currentThread().isInterrupted)
            }
        }
        worker.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (bindCount == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(1, bindCount)
        worker.interrupt()
        worker.join(2_000)

        val thrown = errorRef.get()
        assertTrue("expected IOException but got $thrown", thrown is IOException)
        assertTrue(thrown!!.message!!.contains("Interrupted waiting for AnwPhoneLink binding"))
        assertTrue(interruptedAfterThrow.get())
        assertEquals(1, unbindCount)
    }

    @Test
    fun restoreSkippedWhenAnyBtProfileOrAddressRemainsActiveOrUnreadable() {
        val mac = "AA:BB:CC:DD:EE:FF"
        // A2DP still connected -> skip HFP redial
        val a2dpActiveBridge = FakePhoneLinkBridge(
            streamMode = 0,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = mac,
        )
        val statuses = mutableListOf<String>()
        val audioA2dp = HsaeBluetoothAudio(
            bridgeProvider = { a2dpActiveBridge },
            onStatus = statuses::add,
            executor = inlineExecutor,
        )
        audioA2dp.suppressForCarPlay("session-active")
        a2dpActiveBridge.a2dpConnectStatusValue = 1
        audioA2dp.restoreAfterCarPlay()
        assertTrue(a2dpActiveBridge.connectMobileCalls.isEmpty())
        assertTrue(statuses.last().contains("HSAE BT HFP restore skipped"))
        audioA2dp.close()

        // Query throws (-1 fallback) -> skip HFP redial (fail closed)
        val failingStatusBridge = object : HsaeBluetoothAudio.A2dpBridge {
            override fun audioGetStreamMode(): Int = 0
            override fun audioSetStreamMode(mode: Int): Int = 1
            override fun isCurrentA2dpPlaying(): Boolean = false
            override fun a2dpDisconnect(): Int = 1
            override fun hfConnectStatus(): Int = 1
            override fun connectedHfAddress(): String? = mac
            override fun a2dpConnectStatus(): Int = throw IOException("query failed")
            override fun disconnectMobile(): Int = 1
            override fun connectMobile(address: String): Int {
                error("must not redial when status query failed")
            }
            override fun close() = Unit
        }
        val audioFail = HsaeBluetoothAudio(
            bridgeProvider = { failingStatusBridge },
            onStatus = {},
            executor = inlineExecutor,
        )
        audioFail.suppressForCarPlay("session-active")
        audioFail.restoreAfterCarPlay()
        audioFail.close()
    }

    @Test
    fun closeFalseSuppressesQueuedRestoreAndDoesNotRedialHfp() {
        val mac = "AA:BB:CC:DD:EE:FF"
        val bridge = FakePhoneLinkBridge(
            streamMode = 0,
            hfConnectStatusValue = 1,
            connectedHfAddressValue = mac,
        )
        val queued = ArrayDeque<Runnable>()
        val audio = HsaeBluetoothAudio(
            bridgeProvider = { bridge },
            onStatus = {},
            executor = Executor { queued += it },
        )

        audio.suppressForCarPlay("session-active")
        queued.removeFirst().run()
        assertEquals(1, bridge.disconnectMobileCalls)

        // Queue a restore, then immediately call close(restoreHfp = false) before the restore runs.
        audio.restoreAfterCarPlay()
        audio.close(restoreHfp = false)
        while (queued.isNotEmpty()) {
            queued.removeFirst().run()
        }

        assertEquals(0, bridge.streamMode)
        assertTrue(bridge.connectMobileCalls.isEmpty())
        assertTrue(bridge.closed)
    }
}
