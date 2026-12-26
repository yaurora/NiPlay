package com.hsae.autosdk.settings.wifi

/** Test double with the factory class and method names used by HsaWifiBackend. */
class HaseWifiManager {
    var openCount = 0
    var closeCount = 0
    var openWifiCount = 0
    var closeWifiCount = 0
    var state = 13
    @JvmField var wifiState = 1
    var ssid = "CarAP"
    var password = "password"
    var wifiCtrlEnabled = true
    var onStatePoll: (() -> Unit)? = null

    fun openWifiAP() {
        openCount++
        state = 13
    }

    fun closeWifiAP() {
        closeCount++
        state = 11
    }

    /** The stock openWifi runnable closes SoftAP before enabling STA. */
    fun openWifi() {
        openWifiCount++
        state = 11
        wifiState = 3
    }

    fun closeWifi() {
        closeWifiCount++
        wifiState = 1
    }

    fun getWifiState(): Int {
        onStatePoll?.invoke()
        return wifiState
    }

    fun getWifiApSSID(): String = ssid

    fun getWifiApPSW(): String = password

    fun getWifiApState(): Int {
        onStatePoll?.invoke()
        return state
    }

    fun isWifiCtrlEnabled(): Boolean = wifiCtrlEnabled

    companion object {
        @JvmStatic
        val instance = HaseWifiManager()

        @JvmStatic
        fun getmInstance(): HaseWifiManager = instance
    }
}
