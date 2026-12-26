package com.shilapi.ntda3widi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ntda3RadioPreparerTest {
    private class FakeHsaeManager(
        var wifiStateValue: Int,
        var wifiApStateValue: Int,
        var ctrlEnabled: Boolean = true,
        private val onTick: (Int) -> Unit = {},
    ) {
        var openWifiCalls = 0
        var closeWifiApCalls = 0
        private var ticks = 0

        fun getWifiState(): Int = wifiStateValue

        fun getWifiApState(): Int = wifiApStateValue

        fun isWifiCtrlEnabled(): Boolean = ctrlEnabled

        fun openWifi() {
            openWifiCalls++
            wifiApStateValue = HsaeRadioDriver.WIFI_AP_STATE_DISABLING
            wifiStateValue = HsaeRadioDriver.WIFI_STATE_ENABLING
        }

        fun closeWifiAP() {
            closeWifiApCalls++
            wifiApStateValue = HsaeRadioDriver.WIFI_AP_STATE_DISABLING
        }

        fun tick() {
            ticks++
            onTick(ticks)
        }
    }

    private class FakeFrameworkOps(
        override var wifiState: Int,
        var apState: Int?,
        private val apDisableSucceeds: Boolean = true,
        private val setWifiSucceeds: Boolean = true,
        private val onTick: (Int) -> Unit = {},
    ) : FrameworkWifiOps {
        override val isWifiEnabled: Boolean
            get() = wifiState == 3
        var disableApCalls = 0
        var setWifiEnabledCalls = 0
        private var ticks = 0

        override fun setWifiEnabled(enabled: Boolean): Boolean {
            setWifiEnabledCalls++
            if (!setWifiSucceeds) return false
            wifiState = if (enabled) 2 else 0
            return true
        }

        override fun readWifiApState(): Int? = apState

        override fun disableWifiAp(): Boolean {
            disableApCalls++
            if (!apDisableSucceeds) return false
            apState = 10
            return true
        }

        fun tick() {
            ticks++
            onTick(ticks)
        }
    }

    @Test
    fun hsaeIdempotentWhenStaEnabledAndApDisabled() {
        val hsae = FakeHsaeManager(
            wifiStateValue = HsaeRadioDriver.WIFI_STATE_ENABLED,
            wifiApStateValue = HsaeRadioDriver.WIFI_AP_STATE_DISABLED,
        )
        var now = 0L
        val driver = HsaeRadioDriver(
            instanceProvider = { hsae },
            sleep = { now += it },
            nowMillis = { now },
        )

        val result = Ntda3RadioPreparer.prepare(listOf(driver))
        assertTrue(result.ready)
        assertEquals("HSAE", result.driverName)
        assertEquals(0, hsae.openWifiCalls)
        assertEquals(0, hsae.closeWifiApCalls)
    }

    @Test
    fun hsaeRespectsCtrlGateAndCallsOpenWifiAtMostOnce() {
        lateinit var hsae: FakeHsaeManager
        hsae = FakeHsaeManager(
            wifiStateValue = 1,
            wifiApStateValue = 13,
            ctrlEnabled = false,
            onTick = { tick ->
                when (tick) {
                    2 -> hsae.ctrlEnabled = true
                    4 -> hsae.wifiApStateValue = HsaeRadioDriver.WIFI_AP_STATE_DISABLED
                    5 -> hsae.wifiStateValue = HsaeRadioDriver.WIFI_STATE_ENABLED
                }
            },
        )
        var now = 0L
        val driver = HsaeRadioDriver(
            instanceProvider = { hsae },
            bindWaitMillis = 500L,
            pollMillis = 100L,
            prepareTimeoutMillis = 2_000L,
            sleep = {
                now += it
                hsae.tick()
            },
            nowMillis = { now },
        )

        val result = Ntda3RadioPreparer.prepare(listOf(driver))
        assertTrue(result.detail, result.ready)
        assertEquals(1, hsae.openWifiCalls)
        assertEquals(0, hsae.closeWifiApCalls)
    }

    @Test
    fun hsaeClosesApOnceWhenStaAlreadyEnabled() {
        lateinit var hsae: FakeHsaeManager
        hsae = FakeHsaeManager(
            wifiStateValue = HsaeRadioDriver.WIFI_STATE_ENABLED,
            wifiApStateValue = 13,
            ctrlEnabled = true,
            onTick = { tick ->
                if (tick == 2) {
                    hsae.wifiApStateValue = HsaeRadioDriver.WIFI_AP_STATE_DISABLED
                }
            },
        )
        var now = 0L
        val driver = HsaeRadioDriver(
            instanceProvider = { hsae },
            pollMillis = 100L,
            prepareTimeoutMillis = 1_000L,
            sleep = {
                now += it
                hsae.tick()
            },
            nowMillis = { now },
        )

        val result = driver.prepareStaForWidi()
        assertTrue(result.ready)
        assertEquals(0, hsae.openWifiCalls)
        assertEquals(1, hsae.closeWifiApCalls)
    }

    @Test
    fun hsaeUnboundSentinelFourFailsLoudlyAndFallsBackToFramework() {
        val unboundHsae = FakeHsaeManager(
            wifiStateValue = HsaeRadioDriver.STATE_UNBOUND,
            wifiApStateValue = HsaeRadioDriver.STATE_UNBOUND,
        )
        var now = 0L
        val hsaeDriver = HsaeRadioDriver(
            instanceProvider = { unboundHsae },
            bindWaitMillis = 200L,
            pollMillis = 100L,
            sleep = { now += it },
            nowMillis = { now },
        )

        lateinit var ops: FakeFrameworkOps
        ops = FakeFrameworkOps(
            wifiState = 1,
            apState = 13,
            onTick = { tick ->
                when (tick) {
                    1 -> ops.apState = 11
                    2 -> ops.wifiState = 3
                }
            },
        )
        val frameworkDriver = FrameworkRadioDriver(
            ops = ops,
            pollMillis = 100L,
            prepareTimeoutMillis = 1_000L,
            sleep = {
                now += it
                ops.tick()
            },
            nowMillis = { now },
        )

        val logs = mutableListOf<String>()
        val result = Ntda3RadioPreparer.prepare(listOf(hsaeDriver, frameworkDriver), onLog = { logs += it })
        assertTrue(result.detail, result.ready)
        assertEquals("Framework", result.driverName)
        assertEquals(1, ops.disableApCalls)
        assertEquals(1, ops.setWifiEnabledCalls)
        assertTrue(logs.any { it.contains("unbound") })
    }

    @Test
    fun allDriversFailSurfacesExplicitError() {
        val unboundHsae = FakeHsaeManager(
            wifiStateValue = HsaeRadioDriver.STATE_UNBOUND,
            wifiApStateValue = HsaeRadioDriver.STATE_UNBOUND,
        )
        var now = 0L
        val hsaeDriver = HsaeRadioDriver(
            instanceProvider = { unboundHsae },
            bindWaitMillis = 100L,
            pollMillis = 50L,
            sleep = { now += it },
            nowMillis = { now },
        )
        val failingOps = FakeFrameworkOps(
            wifiState = 1,
            apState = 13,
            apDisableSucceeds = false,
            setWifiSucceeds = false,
        )
        val frameworkDriver = FrameworkRadioDriver(
            ops = failingOps,
            pollMillis = 50L,
            prepareTimeoutMillis = 150L,
            sleep = { now += it },
            nowMillis = { now },
        )

        val result = Ntda3RadioPreparer.prepare(listOf(hsaeDriver, frameworkDriver))
        assertFalse(result.ready)
        assertEquals("none", result.driverName)
        assertTrue(result.detail.contains("HSAE"))
        assertTrue(result.detail.contains("Framework"))
    }
}
