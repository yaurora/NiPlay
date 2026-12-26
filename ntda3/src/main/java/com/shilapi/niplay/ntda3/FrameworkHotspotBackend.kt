package com.shilapi.niplay.ntda3

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import com.shilapi.xcertplay.network.CarHotspotSavedCredentials
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation

/** The platform's hidden SoftAP API, used when the vendor SDK is unavailable. */
class FrameworkHotspotBackend(
    private val context: Context,
    private val enabledTimeoutMillis: Long = ENABLED_TIMEOUT_MILLIS,
    private val pollMillis: Long = POLL_MILLIS,
    private val resetTimeoutMillis: Long = RESET_TIMEOUT_MILLIS,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : HotspotBackend {
    private val manager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        ?: throw IllegalStateException("WifiManager is unavailable")

    override fun start(): Boolean {
        // Polls briefly; only called from the session executor, never the main thread.
        // Avoid a redundant enable call when the AP is already enabled. An unreadable state
        // surfaces instead of guessing.
        var currentApState = apState()
        if (currentApState == WIFI_AP_STATE_ENABLED) return true
        val deadline = nowMillis() + enabledTimeoutMillis
        // API 19 WifiController drops CMD_SET_AP in DefaultState while STA is enabled; disable STA first.
        var sawActiveWifiState = manager.wifiState == WifiManager.WIFI_STATE_ENABLED ||
            manager.wifiState == WifiManager.WIFI_STATE_ENABLING
        var disabledStaForAp = false
        if (manager.isWifiEnabled || sawActiveWifiState) {
            if (!manager.setWifiEnabled(false)) return false
            disabledStaForAp = true
            while (manager.isWifiEnabled ||
                manager.wifiState == WifiManager.WIFI_STATE_ENABLING ||
                (sawActiveWifiState && manager.wifiState == WifiManager.WIFI_STATE_DISABLING)
            ) {
                if (nowMillis() >= deadline) {
                    runCatching { manager.setWifiEnabled(true) }
                    return false
                }
                if (!sleepInterruptibly()) {
                    runCatching { manager.setWifiEnabled(true) }
                    return false
                }
                val currentState = manager.wifiState
                if (currentState == WifiManager.WIFI_STATE_ENABLED ||
                    currentState == WifiManager.WIFI_STATE_ENABLING
                ) {
                    sawActiveWifiState = true
                }
            }
            currentApState = apState()
            if (currentApState == WIFI_AP_STATE_ENABLED) return true
        }
        while (manager.wifiState == WifiManager.WIFI_STATE_DISABLING) {
            if (nowMillis() >= deadline) {
                if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
                return false
            }
            if (!sleepInterruptibly()) {
                if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
                return false
            }
        }
        while (currentApState == WIFI_AP_STATE_DISABLING) {
            if (nowMillis() >= deadline) {
                if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
                return false
            }
            if (!sleepInterruptibly()) {
                if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
                return false
            }
            currentApState = apState()
        }
        if (currentApState != WIFI_AP_STATE_ENABLING) {
            val configuration = manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager) as? WifiConfiguration
            val accepted = manager.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
                .invoke(manager, configuration, true) as? Boolean == true
            if (!accepted) {
                if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
                return false
            }
        }
        while (nowMillis() < deadline) {
            if (apEnabled()) return true
            if (!sleepInterruptibly()) {
                if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
                return false
            }
        }
        if (disabledStaForAp) runCatching { manager.setWifiEnabled(true) }
        return false
    }

    override fun prepareWifiDirect(): Boolean {
        // The public API has no HSAE openWifi() wrapper, so perform the same role transition here.
        val deadline = nowMillis() + PREPARE_TIMEOUT_MILLIS
        if (apState() == WIFI_AP_STATE_ENABLED || apState() == WIFI_AP_STATE_ENABLING) {
            val configuration = manager.javaClass.getMethod("getWifiApConfiguration")
                .invoke(manager) as? WifiConfiguration
            val accepted = manager.javaClass.getMethod("setWifiApEnabled",
                WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
                .invoke(manager, configuration, false) as? Boolean == true
            if (!accepted) return false
        }
        while (apState() != WIFI_AP_STATE_DISABLED) {
            if (nowMillis() >= deadline) return false
            if (!sleepInterruptibly(POLL_MILLIS)) return false
        }
        if (manager.isWifiEnabled) return true
        if (!manager.setWifiEnabled(true)) return false
        while (!manager.isWifiEnabled) {
            if (nowMillis() >= deadline) return false
            if (!sleepInterruptibly(POLL_MILLIS)) return false
        }
        return true
    }

    override fun resetWifiForP2p(): WifiP2pResetResult {
        // Check readable SoftAP state before mutating Wi-Fi so an unreadable platform state surfaces.
        apState()
        val deadline = nowMillis() + resetTimeoutMillis
        var issuedDisable = false
        while (true) {
            val state = manager.wifiState
            val enabled = manager.isWifiEnabled
            if (state == WifiManager.WIFI_STATE_UNKNOWN) {
                return if (!issuedDisable) WifiP2pResetResult.UNAVAILABLE else WifiP2pResetResult.FAILED
            }
            if (state == WifiManager.WIFI_STATE_DISABLED && !enabled) break
            if (!issuedDisable && (enabled || state == WifiManager.WIFI_STATE_ENABLED)) {
                if (!manager.setWifiEnabled(false)) return WifiP2pResetResult.FAILED
                issuedDisable = true
            }
            if (nowMillis() >= deadline) {
                if (issuedDisable) runCatching { manager.setWifiEnabled(true) }
                return WifiP2pResetResult.FAILED
            }
            if (!sleepInterruptibly()) {
                if (issuedDisable) runCatching { manager.setWifiEnabled(true) }
                return WifiP2pResetResult.FAILED
            }
        }
        if (!manager.setWifiEnabled(true)) return WifiP2pResetResult.FAILED
        while (true) {
            if (manager.isWifiEnabled && apState() == WIFI_AP_STATE_DISABLED) {
                return WifiP2pResetResult.RECOVERED
            }
            if (nowMillis() >= deadline) return WifiP2pResetResult.FAILED
            if (!sleepInterruptibly()) return WifiP2pResetResult.FAILED
        }
    }

    private fun sleepInterruptibly(millis: Long = pollMillis): Boolean = try {
        Thread.sleep(millis)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    // Strict: an unusable return throws instead of being read as "disabled" and enabling blindly.
    private fun apEnabled(): Boolean = apState() == WIFI_AP_STATE_ENABLED

    private fun apState(): Int =
        manager.javaClass.getMethod("getWifiApState").invoke(manager) as Int

    override fun readCredentials(): CarHotspotSavedCredentials? {
        val configuration = manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager) as? WifiConfiguration
            ?: return null
        val ssid = unquote(configuration.SSID) ?: return null
        val passphrase = unquote(configuration.preSharedKey).orEmpty()
        if (ManualHotspotValidation.error(ssid, passphrase) != null) return null
        return CarHotspotSavedCredentials(
            ssid = ssid,
            passphrase = passphrase,
            security = ManualHotspotValidation.securityFor(passphrase),
        )
    }

    // API 19 writers may store credentials double-quoted; match ManualHotspotManager's unquote.
    private fun unquote(value: String?): String? {
        if (value == null) return null
        return if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value.substring(1, value.length - 1)
        } else {
            value
        }
    }

    private companion object {
        const val ENABLED_TIMEOUT_MILLIS = 15_000L
        /** Two-stage transition (hostapd shutdown -> STA firmware/supplicant reload) needs more headroom. */
        const val PREPARE_TIMEOUT_MILLIS = 8_000L
        /** Full STA OFF -> WaitForP2pDisable -> STA ON -> P2P enable reset window. */
        const val RESET_TIMEOUT_MILLIS = 15_000L
        const val POLL_MILLIS = 100L
        const val WIFI_AP_STATE_ENABLED = 13
        const val WIFI_AP_STATE_ENABLING = 12
        const val WIFI_AP_STATE_DISABLED = 11
        const val WIFI_AP_STATE_DISABLING = 10
    }
}
