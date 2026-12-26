package com.shilapi.ntda3widi

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import dalvik.system.DexClassLoader
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

internal data class RadioPrepareStepResult(
    val ready: Boolean,
    val detail: String,
)

internal data class RadioPrepareResult(
    val ready: Boolean,
    val driverName: String,
    val detail: String,
)

internal interface RadioDriver {
    val name: String
    fun prepareStaForWidi(): RadioPrepareStepResult
    fun snapshot(): String
}

/**
 * Transitions the NTDA3 BCM4339 radio from SoftAP (`hostapd` / `fw_bcmdhd_apsta.bin`) to
 * STA+P2P (`fw_bcmdhd.bin` / `bcm_supplicant`) using the stock HSAE binder first, falling back
 * to the Android framework `WifiManager` when HSAE `autosdk` is absent or fails.
 */
internal object Ntda3RadioPreparer {
    fun defaultDrivers(context: Context): List<RadioDriver> = listOfNotNull(
        HsaeRadioDriver.createIfAvailable(context),
        FrameworkRadioDriver(context),
    )

    fun prepare(
        drivers: List<RadioDriver>,
        onLog: (String) -> Unit = {},
    ): RadioPrepareResult {
        if (drivers.isEmpty()) {
            val detail = "No radio drivers configured"
            onLog(detail)
            return RadioPrepareResult(ready = false, driverName = "none", detail = detail)
        }
        val failures = mutableListOf<String>()
        for (driver in drivers) {
            try {
                onLog("Radio prepare via ${driver.name} (${driver.snapshot()})")
                val step = driver.prepareStaForWidi()
                if (step.ready) {
                    onLog("Radio ready via ${driver.name}: ${step.detail}")
                    return RadioPrepareResult(
                        ready = true,
                        driverName = driver.name,
                        detail = step.detail,
                    )
                }
                val msg = "${driver.name}: ${step.detail}"
                failures += msg
                onLog("Radio prepare failed -> $msg")
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: Throwable) {
                val message = "${driver.name} error (${error.javaClass.simpleName}): ${error.message ?: "unknown"}"
                failures += message
                onLog("Radio prepare threw -> $message")
            }
        }
        val summary = failures.joinToString("; ")
        onLog("All radio drivers failed to prepare STA+P2P: $summary")
        return RadioPrepareResult(ready = false, driverName = "none", detail = summary)
    }
}

/**
 * Stock HSAE `HaseWifiManager` seam (`com.hsae.autosdk.settings.wifi.HaseWifiManager`).
 * Enforces F30 unbound sentinel `4`, `isWifiCtrlEnabled()` gate, and single-shot `openWifi()`
 * (which serializes `closeWifiAP()` -> `setWifiEnabled(true)` in `HaseWifiCtrlManager`, F13).
 */
internal class HsaeRadioDriver internal constructor(
    private val instanceProvider: () -> Any,
    private val bindWaitMillis: Long = DEFAULT_BIND_WAIT_MILLIS,
    private val pollMillis: Long = DEFAULT_POLL_MILLIS,
    private val prepareTimeoutMillis: Long = DEFAULT_PREPARE_TIMEOUT_MILLIS,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : RadioDriver {

    override val name: String = "HSAE"

    private val methodCache = ConcurrentHashMap<String, Method>()

    override fun prepareStaForWidi(): RadioPrepareStepResult {
        val instance = instanceProvider()
        awaitBound(instance)

        val deadline = nowMillis() + prepareTimeoutMillis.coerceAtLeast(0L)
        var issuedOpenWifi = false
        var issuedCloseAp = false

        while (true) {
            val wifiState = wifiState(instance)
            val apState = wifiApState(instance)
            if (wifiState == STATE_UNBOUND || apState == STATE_UNBOUND) {
                throw IllegalStateException(
                    "HSAE HaseWifiManager unbound (wifiState=$wifiState, apState=$apState)",
                )
            }
            if (wifiState == WIFI_STATE_ENABLED && apState == WIFI_AP_STATE_DISABLED) {
                return RadioPrepareStepResult(
                    ready = true,
                    detail = "STA=enabled(3) AP=disabled(11) issuedOpenWifi=$issuedOpenWifi issuedCloseAp=$issuedCloseAp",
                )
            }
            if (isWifiCtrlReady(instance)) {
                if (wifiState != WIFI_STATE_ENABLED) {
                    // Stock HaseWifiCtrlManager.openWifi() closes SoftAP then enables STA once.
                    if (!issuedOpenWifi && wifiState != WIFI_STATE_ENABLING) {
                        invoke(instance, "openWifi")
                        issuedOpenWifi = true
                    }
                } else if (!issuedCloseAp && apState != WIFI_AP_STATE_DISABLING) {
                    invoke(instance, "closeWifiAP")
                    issuedCloseAp = true
                }
            }
            if (nowMillis() >= deadline) {
                return RadioPrepareStepResult(
                    ready = false,
                    detail = "HSAE STA+P2P switch timed out after ${prepareTimeoutMillis}ms " +
                        "(wifiState=$wifiState, apState=$apState, issuedOpenWifi=$issuedOpenWifi, issuedCloseAp=$issuedCloseAp)",
                )
            }
            sleep(pollMillis)
        }
    }

    override fun snapshot(): String = runCatching {
        val instance = instanceProvider()
        val wifiState = wifiState(instance)
        val apState = wifiApState(instance)
        val ctrlEnabled = isWifiCtrlReady(instance)
        "wifiState=$wifiState apState=$apState ctrlEnabled=$ctrlEnabled"
    }.getOrElse { error ->
        "unavailable(${error.javaClass.simpleName}: ${error.message})"
    }

    private fun awaitBound(instance: Any) {
        val deadline = nowMillis() + bindWaitMillis.coerceAtLeast(0L)
        while (true) {
            val wifiState = wifiState(instance)
            val apState = wifiApState(instance)
            if (wifiState != STATE_UNBOUND && apState != STATE_UNBOUND) return
            if (nowMillis() >= deadline) {
                throw IllegalStateException(
                    "HSAE HaseWifiManager unbound (wifiState=$wifiState, apState=$apState)",
                )
            }
            sleep(pollMillis)
        }
    }

    private fun wifiState(instance: Any): Int =
        invoke(instance, "getWifiState") as? Int ?: STATE_UNBOUND

    private fun wifiApState(instance: Any): Int =
        invoke(instance, "getWifiApState") as? Int ?: STATE_UNBOUND

    private fun isWifiCtrlReady(instance: Any): Boolean =
        runCatching { invoke(instance, "isWifiCtrlEnabled") as? Boolean }.getOrNull() ?: true

    private fun invoke(instance: Any, methodName: String): Any? {
        val method = methodCache[methodName] ?: instance.javaClass.getMethod(methodName).also {
            methodCache[methodName] = it
        }
        return try {
            method.invoke(instance)
        } catch (error: InvocationTargetException) {
            throw (error.cause ?: error)
        }
    }

    companion object {
        private const val AUTOSDK_JAR_PATH = "/system/framework/autosdk.jar"
        private const val HASE_WIFI_MANAGER_CLASS = "com.hsae.autosdk.settings.wifi.HaseWifiManager"
        private const val DEFAULT_BIND_WAIT_MILLIS = 1_000L
        private const val DEFAULT_POLL_MILLIS = 100L
        private const val DEFAULT_PREPARE_TIMEOUT_MILLIS = 8_000L

        const val STATE_UNBOUND = 4
        const val WIFI_STATE_ENABLING = 2
        const val WIFI_STATE_ENABLED = 3
        const val WIFI_AP_STATE_DISABLING = 10
        const val WIFI_AP_STATE_DISABLED = 11

        @Volatile
        private var cachedLoader: DexClassLoader? = null

        fun createIfAvailable(
            context: Context,
            autosdkFile: File = File(AUTOSDK_JAR_PATH),
        ): HsaeRadioDriver? {
            val appContext = context.applicationContext
            val classAvailable = autosdkFile.isFile ||
                runCatching { Class.forName(HASE_WIFI_MANAGER_CLASS) }.isSuccess
            if (!classAvailable) return null
            return HsaeRadioDriver(
                instanceProvider = { resolveManagerInstance(appContext, autosdkFile) },
            )
        }

        private fun resolveManagerInstance(context: Context, autosdkFile: File): Any {
            val loader = if (autosdkFile.isFile) {
                cachedAutosdkLoader(context, autosdkFile)
            } else {
                HsaeRadioDriver::class.java.classLoader
            }
            val type = Class.forName(HASE_WIFI_MANAGER_CLASS, true, loader)
            return try {
                type.getMethod("getmInstance").invoke(null)
                    ?: throw IllegalStateException("HaseWifiManager.getmInstance() returned null")
            } catch (error: InvocationTargetException) {
                throw (error.cause ?: error)
            }
        }

        @Synchronized
        private fun cachedAutosdkLoader(context: Context, autosdkFile: File): DexClassLoader =
            cachedLoader ?: DexClassLoader(
                autosdkFile.absolutePath,
                File(context.cacheDir, "hsae-dex").apply { mkdirs() }.absolutePath,
                "/system/lib",
                HsaeRadioDriver::class.java.classLoader,
            ).also { cachedLoader = it }
    }
}

internal interface FrameworkWifiOps {
    val isWifiEnabled: Boolean
    val wifiState: Int
    fun setWifiEnabled(enabled: Boolean): Boolean
    fun readWifiApState(): Int?
    fun disableWifiAp(): Boolean
}

internal class AndroidFrameworkWifiOps(private val manager: WifiManager) : FrameworkWifiOps {
    override val isWifiEnabled: Boolean
        get() = manager.isWifiEnabled

    override val wifiState: Int
        get() = manager.wifiState

    override fun setWifiEnabled(enabled: Boolean): Boolean =
        manager.setWifiEnabled(enabled)

    override fun readWifiApState(): Int? {
        val method = runCatching { manager.javaClass.getMethod("getWifiApState") }.getOrNull()
            ?: return null
        return try {
            method.invoke(manager) as? Int
        } catch (error: InvocationTargetException) {
            throw (error.cause ?: error)
        }
    }

    override fun disableWifiAp(): Boolean {
        val getConfig = runCatching { manager.javaClass.getMethod("getWifiApConfiguration") }.getOrNull()
        val setAp = runCatching {
            manager.javaClass.getMethod(
                "setWifiApEnabled",
                WifiConfiguration::class.java,
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull() ?: return false
        return try {
            val config = getConfig?.invoke(manager) as? WifiConfiguration
            setAp.invoke(manager, config, false) as? Boolean == true
        } catch (error: InvocationTargetException) {
            throw (error.cause ?: error)
        }
    }
}

/**
 * Fallback Android framework radio transition when HSAE `autosdk.jar` is unavailable or fails.
 */
internal class FrameworkRadioDriver internal constructor(
    private val ops: FrameworkWifiOps,
    private val pollMillis: Long = DEFAULT_POLL_MILLIS,
    private val prepareTimeoutMillis: Long = DEFAULT_PREPARE_TIMEOUT_MILLIS,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : RadioDriver {

    constructor(context: Context) : this(
        ops = AndroidFrameworkWifiOps(
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: throw IllegalStateException("WifiManager is unavailable"),
        ),
    )

    override val name: String = "Framework"

    override fun prepareStaForWidi(): RadioPrepareStepResult {
        val deadline = nowMillis() + prepareTimeoutMillis.coerceAtLeast(0L)
        var apState = ops.readWifiApState()
        var issuedDisableAp = false
        if (apState != null) {
            while (apState != WIFI_AP_STATE_DISABLED) {
                if (!issuedDisableAp && (apState == WIFI_AP_STATE_ENABLED || apState == WIFI_AP_STATE_ENABLING)) {
                    if (!ops.disableWifiAp()) {
                        return RadioPrepareStepResult(false, "Framework setWifiApEnabled(false) returned false")
                    }
                    issuedDisableAp = true
                }
                if (nowMillis() >= deadline) {
                    return RadioPrepareStepResult(
                        ready = false,
                        detail = "Framework SoftAP disable timed out (apState=$apState)",
                    )
                }
                sleep(pollMillis)
                apState = ops.readWifiApState() ?: break
            }
        }

        var issuedEnableSta = false
        while (!(ops.isWifiEnabled && ops.wifiState == WifiManager.WIFI_STATE_ENABLED)) {
            if (!issuedEnableSta && ops.wifiState != WifiManager.WIFI_STATE_ENABLING) {
                if (!ops.setWifiEnabled(true)) {
                    return RadioPrepareStepResult(false, "Framework setWifiEnabled(true) returned false")
                }
                issuedEnableSta = true
            }
            if (nowMillis() >= deadline) {
                return RadioPrepareStepResult(
                    ready = false,
                    detail = "Framework STA enable timed out (wifiEnabled=${ops.isWifiEnabled}, wifiState=${ops.wifiState})",
                )
            }
            sleep(pollMillis)
        }

        val finalAp = ops.readWifiApState()
        return RadioPrepareStepResult(
            ready = true,
            detail = "STA=enabled(${ops.wifiState}) apState=${finalAp?.toString() ?: "unavailable"} " +
                "issuedDisableAp=$issuedDisableAp issuedEnableSta=$issuedEnableSta",
        )
    }

    override fun snapshot(): String = runCatching {
        val ap = ops.readWifiApState()
        "wifiEnabled=${ops.isWifiEnabled} wifiState=${ops.wifiState} apState=${ap?.toString() ?: "unavailable"}"
    }.getOrElse { error ->
        "unavailable(${error.javaClass.simpleName}: ${error.message})"
    }

    companion object {
        private const val DEFAULT_POLL_MILLIS = 100L
        private const val DEFAULT_PREPARE_TIMEOUT_MILLIS = 8_000L
        const val WIFI_AP_STATE_DISABLED = 11
        const val WIFI_AP_STATE_ENABLING = 12
        const val WIFI_AP_STATE_ENABLED = 13
    }
}
