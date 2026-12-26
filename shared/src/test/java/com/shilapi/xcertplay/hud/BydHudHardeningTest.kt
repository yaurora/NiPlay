package com.shilapi.xcertplay.hud

import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class BydHudHardeningTest {
    @Test
    fun ambientLightClientCloseIsIdempotentAndPostCloseApplyFailsFutureWithoutThrowing() {
        val client = BydAmbientLightClient(RuntimeEnvironment.getApplication())
        client.close()
        client.close()
        // Wait for async close completion on its serial executor.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (client.status().phase != BydAmbientLightClient.Phase.CLOSED && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        val future = client.apply(area = 1, color = 1, rawBrightness = 1)
        val failed = try {
            future.get(2, TimeUnit.SECONDS)
            false
        } catch (_: ExecutionException) {
            true
        }
        assertTrue("apply() after close must fail the returned future, not throw synchronously", failed)
    }

    @Test
    fun musicRhythmHelperSendBandsWithoutActiveShellReturnsFalseWithoutOpeningAdb() {
        val sent = BydCarMusicRhythmHelper.sendBands(RuntimeEnvironment.getApplication(), intArrayOf(1, 2, 3))
        assertFalse(sent)
    }

    @Test
    fun wheelSpeedRapidRestartUsesDistinctShellPerSession() {
        val source = BydWheelSpeedSource.attach(RuntimeEnvironment.getApplication())
        val shellField = BydWheelSpeedSource::class.java.getDeclaredField("activeShell").apply { isAccessible = true }
        try {
            source.start()
            val first = shellField.get(source)
            source.stop()
            source.start()
            val second = shellField.get(source)
            assertNotSame("rapid restart must allocate a fresh shell instance", first, second)
        } finally {
            source.stop()
        }
    }

    @Test
    fun hudBridgeRetriesStartWhenBinderIsConnectedButNotStarted() {
        val bridge = BydHudBridge
        val lockField = bridge.javaClass.getDeclaredField("lock").apply { isAccessible = true }
        val binderField = bridge.javaClass.getDeclaredField("binder").apply { isAccessible = true }
        val startedField = bridge.javaClass.getDeclaredField("started").apply { isAccessible = true }
        val nextBindField = bridge.javaClass.getDeclaredField("nextBindAtMillis").apply { isAccessible = true }
        val tickMethod = bridge.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }
        val refusedField = bridge.javaClass.getDeclaredField("refusedBinds").apply { isAccessible = true }
        val fakeBinder = object : android.os.Binder() {
            var calls = 0
            override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
                calls++
                reply?.writeNoException()
                reply?.writeInt(if (calls >= 2) 0 else -1)
                return true
            }
        }
        synchronized(lockField.get(bridge)!!) {
            val prevBinder = binderField.get(bridge)
            val prevStarted = startedField.getBoolean(bridge)
            val prevNextBind = nextBindField.getLong(bridge)
            val prevRefused = refusedField.getInt(bridge)
            try {
                binderField.set(bridge, fakeBinder)
                startedField.setBoolean(bridge, false)
                nextBindField.setLong(bridge, 0L)
                refusedField.setInt(bridge, 0)
                tickMethod.invoke(bridge)
                assertTrue("tick() must retry registration/start when binder is connected but not started", fakeBinder.calls > 0)
            } finally {
                binderField.set(bridge, prevBinder)
                startedField.setBoolean(bridge, prevStarted)
                nextBindField.setLong(bridge, prevNextBind)
                refusedField.setInt(bridge, prevRefused)
            }
        }
    }
}
