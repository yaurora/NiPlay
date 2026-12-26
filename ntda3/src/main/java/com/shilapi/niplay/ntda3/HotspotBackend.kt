package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pManager
import com.shilapi.xcertplay.network.CarHotspotSavedCredentials

enum class WifiP2pResetResult {
    /** Wi-Fi was cycled OFF -> ON and STA Wi-Fi is back enabled. */
    RECOVERED,
    /** Backend was unavailable/unbound and did not mutate the radio; next backend may try. */
    UNAVAILABLE,
    /** Radio mutation was attempted or timed out and failed; stop without retrying another backend. */
    FAILED,
}

enum class WifiDirectPrepareResult {
    READY,
    UNAVAILABLE,
    FAILED,
}

internal data class WifiP2pRecoveryConfig(
    val settleTimeoutMillis: Long = HotspotBackendSelector.P2P_SETTLE_TIMEOUT_MILLIS,
    val recoveryTimeoutMillis: Long = HotspotBackendSelector.P2P_RECOVERY_TIMEOUT_MILLIS,
    val pollMillis: Long = HotspotBackendSelector.P2P_POLL_MILLIS,
)

/** Reads the authoritative sticky P2P state broadcast by P350 WifiP2pService (F55). */
internal fun readStickyWifiP2pState(context: Context): Int? = runCatching {
    val app = context.applicationContext ?: context
    val sticky = app.registerReceiver(null, IntentFilter(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION))
    sticky?.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)?.takeIf {
        it == WifiP2pManager.WIFI_P2P_STATE_ENABLED || it == WifiP2pManager.WIFI_P2P_STATE_DISABLED
    }
}.getOrNull()

/** One way to start the car's saved hotspot and read its credentials. */
interface HotspotBackend {
    fun start(): Boolean
    fun readCredentials(): CarHotspotSavedCredentials?
    /** Fail closed unless this backend can switch from SoftAP to the STA role used by Wi-Fi Direct. */
    fun prepareWifiDirect(): Boolean = false

    fun prepareWifiDirectResult(): WifiDirectPrepareResult =
        if (prepareWifiDirect()) WifiDirectPrepareResult.READY else WifiDirectPrepareResult.FAILED

    /**
     * Performs one bounded Wi-Fi OFF -> ON cycle to recover from Android 4.4 WifiP2pService
     * P2pDisabledState deadlock (F55). Returns [WifiP2pResetResult.UNAVAILABLE] only when the
     * backend did not mutate the radio.
     */
    fun resetWifiForP2p(): WifiP2pResetResult = WifiP2pResetResult.UNAVAILABLE
}

data class HotspotStartResult(
    val credentials: CarHotspotSavedCredentials,
)

class HotspotStartException(message: String) : Exception(message)

object HotspotBackendSelector {
    const val P2P_SETTLE_TIMEOUT_MILLIS = 1_500L
    const val P2P_RECOVERY_TIMEOUT_MILLIS = 5_000L
    const val P2P_POLL_MILLIS = 100L

    /** Wi-Fi Direct uses STA/P2P, not the SoftAP role; only a verified transition may proceed. */
    fun prepareWifiDirect(backends: List<HotspotBackend>, onDiagnostic: (String) -> Unit = {}): Boolean {
        for (backend in backends) {
            if (Thread.currentThread().isInterrupted) return false
            val result = try {
                @Suppress("UNNECESSARY_SAFE_CALL")
                val prepared: WifiDirectPrepareResult? = backend.prepareWifiDirectResult()
                prepared ?: if (backend.prepareWifiDirect()) {
                    WifiDirectPrepareResult.READY
                } else {
                    WifiDirectPrepareResult.FAILED
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } catch (error: Throwable) {
                onDiagnostic("Wi-Fi Direct radio switch failed: ${error.message ?: error.javaClass.simpleName}")
                WifiDirectPrepareResult.UNAVAILABLE
            }
            if (Thread.currentThread().isInterrupted) return false
            when (result) {
                WifiDirectPrepareResult.READY -> return true
                WifiDirectPrepareResult.FAILED -> {
                    onDiagnostic("Wi-Fi Direct radio switch failed or timed out; stopping without fallback")
                    return false
                }
                WifiDirectPrepareResult.UNAVAILABLE -> Unit
            }
        }
        return false
    }

    /**
     * Detects when P2P is stuck in [WifiP2pManager.WIFI_P2P_STATE_DISABLED] while Wi-Fi STA is on
     * (F55) and recovers via at most one bounded Wi-Fi OFF -> ON cycle when [allowReset] permits.
     */
    fun ensureWifiP2pReady(
        backends: List<HotspotBackend>,
        p2pStateReader: () -> Int?,
        onDiagnostic: (String) -> Unit = {},
        allowReset: () -> Boolean = { true },
        settleTimeoutMillis: Long = P2P_SETTLE_TIMEOUT_MILLIS,
        recoveryTimeoutMillis: Long = P2P_RECOVERY_TIMEOUT_MILLIS,
        pollMillis: Long = P2P_POLL_MILLIS,
        isCancelled: () -> Boolean = { false },
        nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ): Boolean {
        val initialState = runCatching(p2pStateReader).getOrNull()
        if (initialState != WifiP2pManager.WIFI_P2P_STATE_DISABLED) return true

        val stepMillis = pollMillis.coerceAtLeast(1L)
        val settleDeadline = nowMillis() + settleTimeoutMillis.coerceAtLeast(0L)
        while (nowMillis() < settleDeadline) {
            if (isCancelled()) return false
            try {
                Thread.sleep(stepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (isCancelled()) return false
            if (runCatching(p2pStateReader).getOrNull() != WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                return true
            }
        }
        if (isCancelled()) return false
        if (!allowReset()) {
            onDiagnostic("Wi-Fi P2P remained disabled; skipping repeated Wi-Fi reset in this reconnect cycle")
            return false
        }

        onDiagnostic("Wi-Fi P2P stuck in WIFI_P2P_STATE_DISABLED while Wi-Fi is enabled; resetting Wi-Fi once")
        var recovered = false
        for (backend in backends) {
            if (isCancelled()) return false
            val result = try {
                backend.resetWifiForP2p()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } catch (error: Throwable) {
                onDiagnostic(
                    "Wi-Fi P2P radio reset backend failed: " +
                        (error.message ?: error.javaClass.simpleName),
                )
                WifiP2pResetResult.UNAVAILABLE
            }
            when (result as WifiP2pResetResult?) {
                WifiP2pResetResult.RECOVERED -> {
                    recovered = true
                    break
                }
                WifiP2pResetResult.FAILED -> {
                    onDiagnostic("Wi-Fi P2P radio reset did not complete; stopping without retrying")
                    return false
                }
                WifiP2pResetResult.UNAVAILABLE, null -> Unit
            }
        }
        if (!recovered) {
            onDiagnostic("No Wi-Fi backend could reset Wi-Fi P2P")
            return false
        }

        val recoveryDeadline = nowMillis() + recoveryTimeoutMillis.coerceAtLeast(0L)
        while (true) {
            if (isCancelled()) return false
            val state = runCatching(p2pStateReader).getOrNull()
            if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                onDiagnostic("Wi-Fi P2P recovered to WIFI_P2P_STATE_ENABLED")
                return true
            }
            if (nowMillis() >= recoveryDeadline) {
                onDiagnostic(
                    "Wi-Fi P2P remained disabled (state=${state ?: "null"}) after single Wi-Fi reset",
                )
                return false
            }
            try {
                Thread.sleep(stepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun start(backends: List<HotspotBackend>, onDiagnostic: (String) -> Unit = {}): HotspotStartResult {
        for (backend in backends) {
            if (Thread.currentThread().isInterrupted) {
                throw HotspotStartException("Interrupted while starting car hotspot")
            }
            val started = try {
                backend.start()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HotspotStartException("Interrupted while starting car hotspot").apply { initCause(error) }
            } catch (error: Throwable) {
                onDiagnostic("hotspot start failed: ${error.message ?: error.javaClass.simpleName}")
                false
            }
            if (Thread.currentThread().isInterrupted) {
                throw HotspotStartException("Interrupted while starting car hotspot")
            }
            if (!started) continue
            val credentials = try {
                backend.readCredentials()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HotspotStartException("Interrupted while reading hotspot credentials").apply { initCause(error) }
            } catch (error: Throwable) {
                onDiagnostic("hotspot credential read failed: ${error.message ?: error.javaClass.simpleName}")
                null
            }
            if (Thread.currentThread().isInterrupted) {
                throw HotspotStartException("Interrupted while reading hotspot credentials")
            }
            if (credentials != null) return HotspotStartResult(credentials)
        }
        throw HotspotStartException("Start the car hotspot manually in car settings")
    }
}
