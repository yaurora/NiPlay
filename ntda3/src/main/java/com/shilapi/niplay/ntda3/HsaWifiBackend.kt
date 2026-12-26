package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.network.CarHotspotSavedCredentials
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/** HSAE's factory Wi-Fi manager, reached by reflection so the app has no vendor jar dependency. */
class HsaWifiBackend private constructor(
    private val instance: Any,
    private val bindWaitMillis: Long = DEFAULT_BIND_WAIT_MILLIS,
    private val pollMillis: Long = POLL_MILLIS,
    private val enabledTimeoutMillis: Long = ENABLED_TIMEOUT_MILLIS,
    private val resetTimeoutMillis: Long = RESET_TIMEOUT_MILLIS,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : HotspotBackend {
    private val methodCache = ConcurrentHashMap<String, Method>()
    private val wifiCtrlEnabledMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        runCatching { instance.javaClass.getMethod("isWifiCtrlEnabled") }.getOrNull()
    }

    override fun start(): Boolean {
        // Polls briefly; only called from the session executor, never the main thread.
        // The factory settings app shares this manager; don't re-open an AP that is already on.
        if (awaitApBound() == WIFI_AP_STATE_ENABLED) return true
        val deadline = nowMillis() + enabledTimeoutMillis
        var issuedOpenAp = false
        while (true) {
            val apState = wifiApState()
            if (apState == WIFI_AP_STATE_UNBOUND) {
                throw IllegalStateException("HSAE HaseWifiManager unbound (getWifiApState=4)")
            }
            if (apState == WIFI_AP_STATE_ENABLED) return true
            if (!issuedOpenAp &&
                apState != WIFI_AP_STATE_ENABLING &&
                apState != WIFI_AP_STATE_DISABLING &&
                isWifiCtrlReady()
            ) {
                invoke("openWifiAP")
                issuedOpenAp = true
            }
            if (nowMillis() >= deadline) return false
            if (!sleepInterruptibly()) return false
        }
    }

    override fun prepareWifiDirectResult(): WifiDirectPrepareResult {
        var mutated = false
        return try {
            awaitWifiAndApBound()
            val deadline = nowMillis() + PREPARE_TIMEOUT_MILLIS
            var issuedOpenWifi = false
            var issuedCloseAp = false
            while (true) {
                val wifiState = wifiState()
                val apState = wifiApState()
                if (wifiState == WIFI_STATE_UNBOUND || apState == WIFI_STATE_UNBOUND) {
                    if (!mutated) {
                        throw IllegalStateException(
                            "HSAE HaseWifiManager unbound (wifiState=$wifiState, apState=$apState)",
                        )
                    }
                    return WifiDirectPrepareResult.FAILED
                }
                if (wifiState == WIFI_STATE_ENABLED && apState == WIFI_AP_STATE_DISABLED) {
                    return WifiDirectPrepareResult.READY
                }
                if (isWifiCtrlReady()) {
                    if (wifiState != WIFI_STATE_ENABLED) {
                        // P350 HaseWifiCtrlManager.openWifi() performs closeWifiAP() and then setWifiEnabled(true)
                        // in one serialized runnable. Do not add a second closeWifiAP() on the normal transition.
                        if (!issuedOpenWifi &&
                            wifiState != WIFI_STATE_ENABLING &&
                            wifiState != WIFI_STATE_DISABLING
                        ) {
                            mutated = true
                            invoke("openWifi")
                            issuedOpenWifi = true
                        }
                    } else if (!issuedCloseAp && apState != WIFI_AP_STATE_DISABLING) {
                        // Only an inconsistent already-on STA + live AP state needs a separate AP close.
                        mutated = true
                        invoke("closeWifiAP")
                        issuedCloseAp = true
                    }
                }
                if (nowMillis() >= deadline) return WifiDirectPrepareResult.FAILED
                if (!sleepInterruptibly()) return WifiDirectPrepareResult.FAILED
            }
            @Suppress("UNREACHABLE_CODE")
            WifiDirectPrepareResult.FAILED
        } catch (error: IllegalStateException) {
            if (Thread.currentThread().isInterrupted || mutated) WifiDirectPrepareResult.FAILED
            else throw error
        }
    }

    override fun prepareWifiDirect(): Boolean =
        when (prepareWifiDirectResult()) {
            WifiDirectPrepareResult.READY -> true
            WifiDirectPrepareResult.FAILED, WifiDirectPrepareResult.UNAVAILABLE -> false
        }

    override fun resetWifiForP2p(): WifiP2pResetResult {
        awaitWifiAndApBound()
        val hasResetMethods = runCatching {
            instance.javaClass.getMethod("closeWifi")
            instance.javaClass.getMethod("openWifi")
        }.isSuccess
        if (!hasResetMethods) return WifiP2pResetResult.UNAVAILABLE

        val deadline = nowMillis() + resetTimeoutMillis
        var issuedCloseWifi = false
        while (true) {
            val wifiState = wifiState()
            val apState = wifiApState()
            if (wifiState == WIFI_STATE_UNBOUND || apState == WIFI_AP_STATE_UNBOUND) {
                if (!issuedCloseWifi) {
                    throw IllegalStateException(
                        "HSAE HaseWifiManager unbound (wifiState=$wifiState, apState=$apState)",
                    )
                }
                return WifiP2pResetResult.FAILED
            }
            if (wifiState == WIFI_STATE_DISABLED) break
            if (!issuedCloseWifi && wifiState == WIFI_STATE_ENABLED && isWifiCtrlReady()) {
                invoke("closeWifi")
                issuedCloseWifi = true
            }
            if (nowMillis() >= deadline) return WifiP2pResetResult.FAILED
            if (!sleepInterruptibly()) return WifiP2pResetResult.FAILED
        }

        var issuedOpenWifi = false
        while (true) {
            val wifiState = wifiState()
            val apState = wifiApState()
            if (wifiState == WIFI_STATE_UNBOUND || apState == WIFI_AP_STATE_UNBOUND) {
                return WifiP2pResetResult.FAILED
            }
            if (wifiState == WIFI_STATE_ENABLED && apState == WIFI_AP_STATE_DISABLED) {
                return WifiP2pResetResult.RECOVERED
            }
            if (!issuedOpenWifi &&
                wifiState == WIFI_STATE_DISABLED &&
                wifiState != WIFI_STATE_DISABLING &&
                isWifiCtrlReady()
            ) {
                invoke("openWifi")
                issuedOpenWifi = true
            }
            if (nowMillis() >= deadline) {
                if (!issuedOpenWifi && wifiState == WIFI_STATE_DISABLED && isWifiCtrlReady()) {
                    runCatching { invoke("openWifi") }
                }
                return WifiP2pResetResult.FAILED
            }
            if (!sleepInterruptibly()) return WifiP2pResetResult.FAILED
        }
    }

    override fun readCredentials(): CarHotspotSavedCredentials? {
        if (wifiApState() == WIFI_AP_STATE_UNBOUND) {
            throw IllegalStateException("HSAE HaseWifiManager unbound (getWifiApState=4)")
        }
        val ssid = invoke("getWifiApSSID") as? String ?: return null
        val passphrase = invoke("getWifiApPSW") as? String ?: return null
        if (ManualHotspotValidation.error(ssid, passphrase) != null) return null
        return CarHotspotSavedCredentials(
            ssid = ssid,
            passphrase = passphrase,
            security = ManualHotspotValidation.securityFor(passphrase),
        )
    }

    private fun awaitApBound(): Int {
        val bindDeadline = nowMillis() + bindWaitMillis
        while (true) {
            val apState = wifiApState()
            if (apState != WIFI_AP_STATE_UNBOUND) return apState
            if (nowMillis() >= bindDeadline) {
                throw IllegalStateException("HSAE HaseWifiManager unbound (getWifiApState=4)")
            }
            if (!sleepInterruptibly()) {
                throw IllegalStateException("Interrupted waiting for HSAE HaseWifiManager")
            }
        }
    }

    private fun awaitWifiAndApBound() {
        val bindDeadline = nowMillis() + bindWaitMillis
        while (true) {
            val wifiState = wifiState()
            val apState = wifiApState()
            if (wifiState != WIFI_STATE_UNBOUND && apState != WIFI_AP_STATE_UNBOUND) return
            if (nowMillis() >= bindDeadline) {
                throw IllegalStateException(
                    "HSAE HaseWifiManager unbound (wifiState=$wifiState, apState=$apState)",
                )
            }
            if (!sleepInterruptibly()) {
                throw IllegalStateException("Interrupted waiting for HSAE HaseWifiManager")
            }
        }
    }

    private fun sleepInterruptibly(): Boolean = try {
        Thread.sleep(pollMillis)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun wifiState(): Int = invoke("getWifiState") as? Int ?: WIFI_STATE_UNBOUND

    private fun wifiApState(): Int = invoke("getWifiApState") as? Int ?: WIFI_AP_STATE_UNBOUND

    private fun isWifiCtrlReady(): Boolean = (wifiCtrlEnabledMethod?.invoke(instance) as? Boolean) ?: true

    private fun invoke(name: String): Any? {
        val method = methodCache[name] ?: instance.javaClass.getMethod(name).also {
            methodCache[name] = it
        }
        return method.invoke(instance)
    }

    companion object {
        private const val DEFAULT_BIND_WAIT_MILLIS = 1_000L
        /** STA teardown + hostapd startup can exceed 3 s on API 19 when netd/wpa_supplicant stall. */
        private const val ENABLED_TIMEOUT_MILLIS = 15_000L
        /** Two-stage transition (hostapd shutdown -> STA firmware/supplicant reload) needs more headroom. */
        private const val PREPARE_TIMEOUT_MILLIS = 8_000L
        /** Full STA OFF -> WaitForP2pDisable -> STA ON -> P2P enable reset window. */
        private const val RESET_TIMEOUT_MILLIS = 15_000L
        private const val POLL_MILLIS = 100L
        private const val WIFI_AP_STATE_DISABLING = 10
        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLING = 12
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val WIFI_AP_STATE_UNBOUND = 4
        private const val WIFI_STATE_DISABLING = 0
        private const val WIFI_STATE_DISABLED = 1
        private const val WIFI_STATE_ENABLING = 2
        private const val WIFI_STATE_ENABLED = 3
        private const val WIFI_STATE_UNBOUND = 4

        @JvmOverloads
        fun create(
            context: Context? = null,
            bindWaitMillis: Long = DEFAULT_BIND_WAIT_MILLIS,
            pollMillis: Long = POLL_MILLIS,
            enabledTimeoutMillis: Long = ENABLED_TIMEOUT_MILLIS,
            resetTimeoutMillis: Long = RESET_TIMEOUT_MILLIS,
            nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
        ): HsaWifiBackend {
            val loader = if (context != null && context.cacheDir != null) {
                HsaeAutosdk.autosdkClassLoader(context)
            } else {
                null
            }
            val type = loader?.loadClass("com.hsae.autosdk.settings.wifi.HaseWifiManager")
                ?: Class.forName("com.hsae.autosdk.settings.wifi.HaseWifiManager")
            val instance = type.getMethod("getmInstance").invoke(null)
                ?: error("HSAE Wi-Fi manager is unavailable")
            return HsaWifiBackend(
                instance,
                bindWaitMillis = bindWaitMillis,
                pollMillis = pollMillis,
                enabledTimeoutMillis = enabledTimeoutMillis,
                resetTimeoutMillis = resetTimeoutMillis,
                nowMillis = nowMillis,
            )
        }
    }
}
