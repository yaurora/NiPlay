package com.shilapi.niplay.ntda3

import android.content.Context
import android.os.Looper
import java.io.Closeable
import java.io.IOException
import java.lang.reflect.Method
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Suppresses HSAE `AnwSdkService` Classic Bluetooth A2DP and HFP call hijack during active CarPlay
 * sessions (wired or wireless) so iOS routes media and cellular/Teams CallKit audio through CarPlay IP
 * (`AudioTrack`) instead of losing sound to A2DP or `BluetoothContactsService.showCallingActivityOrPop()`,
 * and restores the prior stream mode and HFP link when CarPlay ends.
 *
 * Firmware contract (`AnwSdkService.apk`, `BluetoothContacts.apk`, `AutoCore.apk`, F45 / F57):
 * - `IAnwPhoneLink.ANWBT_AudioGetStreamMode()` / `ANWBT_AudioSetStreamMode(mode)`: `0` = enabled,
 *   `1` = disabled/muted (mirrors stock `BluetoothMusicModel.audioSetStreamMode`).
 * - `IAnwPhoneLink.ANWBT_A2DPDisconnect()`: runs `AudioStremDisconnect()` (`m_bA2DPPlaying = false`)
 *   without touching Classic SPP/Socket links used by wireless CarPlay bootstrap.
 * - `IAnwPhoneLink.ANWBT_GetConnectStatus(0, 0)` == `1` (`m_nHFConnectStatus`): when Classic BT HFP
 *   stays connected, any cellular or Teams CallKit call triggers `BluetoothContactsService.showCallingActivityOrPop()`
 *   (`0e0ab0..0e0ee6`), which calls `Source.isBTPhoneComing(true, false)` (moving sound card away from `265`)
 *   and `Source.switchAudioI2SMode(BT_PHONE, true, 0)`. Stock `BluetoothContactsService.disconnectBTInCarplay()`
 *   (`0df1be`) calls `ANWBT_DisconnectMobile()` (`libAnwManagerS.so` `0x11d7f4`), which tears down HFP/A2DP
 *   without deleting pairings or `linkkey` and without triggering `autoConnect`.
 */
open class HsaeBluetoothAudio(
    private val bridgeProvider: () -> A2dpBridge,
    private val onStatus: (String) -> Unit,
    private val executor: Executor = newSerialExecutor(),
) : Closeable {

    interface A2dpBridge : Closeable {
        fun audioGetStreamMode(): Int
        fun audioSetStreamMode(mode: Int): Int
        fun isCurrentA2dpPlaying(): Boolean
        fun a2dpDisconnect(): Int
        fun hfConnectStatus(): Int = 0
        fun connectedHfAddress(): String? = null
        fun a2dpConnectStatus(): Int = 0
        fun connectedA2dpAddress(): String? = null
        fun disconnectMobile(): Int = -1
        fun connectMobile(address: String): Int = -1
    }

    @Volatile private var cachedBridge: A2dpBridge? = null
    @Volatile private var savedStreamMode: Int? = null
    @Volatile private var disconnectedHfpAddress: String? = null
    @Volatile private var suppressHfpRestore = false
    @Volatile private var closed = false
    private val bridgeCloseLock = Any()

    open fun suppressForCarPlay(reason: String) {
        if (closed) return
        runOnSerialExecutor {
            if (closed) return@runOnSerialExecutor
            runCatching {
                val bridge = obtainBridge()
                val beforeMode = bridge.audioGetStreamMode()
                val beforePlaying = bridge.isCurrentA2dpPlaying()
                if (savedStreamMode == null && beforeMode == STREAM_MODE_ENABLED) {
                    savedStreamMode = STREAM_MODE_ENABLED
                }
                var setResult = -1
                if (beforeMode != STREAM_MODE_MUTED) {
                    setResult = bridge.audioSetStreamMode(STREAM_MODE_MUTED)
                }
                val afterMode = bridge.audioGetStreamMode()
                val discResult = bridge.a2dpDisconnect()
                val afterPlaying = bridge.isCurrentA2dpPlaying()
                val beforeHf = runCatching { bridge.hfConnectStatus() }.getOrDefault(-1)
                val hfSummary = if (beforeHf == HF_CONNECTED) {
                    if (disconnectedHfpAddress == null) {
                        disconnectedHfpAddress = runCatching { bridge.connectedHfAddress() }
                            .getOrNull()?.trim()?.takeIf(::isValidAnwBluetoothAddress)
                    }
                    val mobileDisc = runCatching { bridge.disconnectMobile() }.getOrDefault(-1)
                    val afterHf = runCatching { bridge.hfConnectStatus() }.getOrDefault(-1)
                    "hfp=$beforeHf->$afterHf (discMobile=$mobileDisc, restoreSaved=${disconnectedHfpAddress != null})"
                } else {
                    "hfp=$beforeHf"
                }
                onStatus(
                    "HSAE BT A2DP suppress ($reason): mode $beforeMode->$afterMode " +
                        "(set=$setResult), a2dpPlaying $beforePlaying->$afterPlaying (disc=$discResult), $hfSummary",
                )
            }.onFailure { error ->
                onStatus(
                    "HSAE BT A2DP suppress ($reason) unavailable: " +
                        (error.message ?: error.javaClass.simpleName),
                )
            }
        }
    }

    open fun restoreAfterCarPlay() = restoreAfterCarPlay(restoreHfp = true)

    open fun restoreAfterCarPlay(restoreHfp: Boolean) {
        if (closed) return
        runOnSerialExecutor {
            if (closed) return@runOnSerialExecutor
            restoreLocked(restoreHfp = restoreHfp && !suppressHfpRestore)
        }
    }

    override fun close() = close(restoreHfp = true)

    open fun close(restoreHfp: Boolean) {
        if (!restoreHfp) suppressHfpRestore = true
        if (closed) return
        closed = true
        val currentExecutor = executor
        if (currentExecutor is ExecutorService) {
            val future = runCatching {
                currentExecutor.submit(Runnable {
                    restoreLocked(restoreHfp = restoreHfp && !suppressHfpRestore)
                    closeBridgeLocked()
                })
            }.getOrNull()
            currentExecutor.shutdown()
            val onMainThread = isOnMainThread()
            if (future == null) {
                currentExecutor.shutdownNow()
                closeBridgeLocked()
            } else if (!onMainThread) {
                val completed = runCatching {
                    future.get(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    true
                }.getOrDefault(false)
                currentExecutor.shutdownNow()
                if (!completed) {
                    closeBridgeLocked()
                }
            }
        } else {
            runCatching {
                currentExecutor.execute {
                    restoreLocked(restoreHfp = restoreHfp && !suppressHfpRestore)
                    closeBridgeLocked()
                }
            }.onFailure {
                closeBridgeLocked()
            }
        }
    }

    private fun runOnSerialExecutor(task: () -> Unit) {
        runCatching { executor.execute(task) }
    }

    private fun obtainBridge(): A2dpBridge =
        cachedBridge ?: bridgeProvider().also { cachedBridge = it }

    private fun restoreLocked(restoreHfp: Boolean = true) {
        val restoreMode = savedStreamMode
        savedStreamMode = null
        val restoreAddress = disconnectedHfpAddress
        disconnectedHfpAddress = null
        val hfpToRestore = if (restoreHfp && !suppressHfpRestore) restoreAddress else null
        if (restoreMode == null && hfpToRestore == null) return
        val bridge = cachedBridge ?: return
        if (restoreMode != null) {
            runCatching {
                val setResult = bridge.audioSetStreamMode(restoreMode)
                val afterMode = bridge.audioGetStreamMode()
                onStatus("HSAE BT A2DP restore: mode ->$afterMode (set=$setResult)")
            }.onFailure { error ->
                onStatus(
                    "HSAE BT A2DP restore failed: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
        if (hfpToRestore != null) {
            runCatching {
                val hfNow = runCatching { bridge.hfConnectStatus() }.getOrDefault(-1)
                val a2dpNow = runCatching { bridge.a2dpConnectStatus() }.getOrDefault(-1)
                val hfAddr = runCatching { bridge.connectedHfAddress() }.getOrNull()
                    ?.trim()?.takeIf(::isValidAnwBluetoothAddress)
                val a2dpAddr = runCatching { bridge.connectedA2dpAddress() }.getOrNull()
                    ?.trim()?.takeIf(::isValidAnwBluetoothAddress)
                if (hfNow == 0 && a2dpNow == 0 && hfAddr == null && a2dpAddr == null) {
                    val connResult = bridge.connectMobile(hfpToRestore)
                    onStatus("HSAE BT HFP restore: connectMobile=$connResult")
                } else {
                    onStatus(
                        "HSAE BT HFP restore skipped: hf=$hfNow a2dp=$a2dpNow " +
                            "hfAddr=${hfAddr != null} a2dpAddr=${a2dpAddr != null}",
                    )
                }
            }.onFailure { error ->
                onStatus(
                    "HSAE BT HFP restore failed: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    private fun isOnMainThread(): Boolean {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
        return Looper.myLooper() === mainLooper
    }

    private fun closeBridgeLocked() {
        val bridge = synchronized(bridgeCloseLock) {
            cachedBridge.also { cachedBridge = null }
        }
        runCatching { bridge?.close() }
    }

    internal class AnwPhoneLinkA2dpBridge(
        private val context: Context,
        private val sharedBinding: AnwSharedServiceBinding = AnwSharedServiceBinding.shared,
    ) : A2dpBridge {
        private class ProxyMethods(val proxyClass: Class<*>) {
            val audioGetStreamMode: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_AudioGetStreamMode",
                AnwServiceMethodCache.PARAM_EMPTY,
            )
            val audioSetStreamMode: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_AudioSetStreamMode",
                AnwServiceMethodCache.PARAM_INT,
            )
            val isCurrentA2dpPlaying: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_IsCurrentA2DPPlaying",
                AnwServiceMethodCache.PARAM_EMPTY,
            )
            val a2dpDisconnect: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_A2DPDisconnect",
                AnwServiceMethodCache.PARAM_EMPTY,
            )
            val getConnectStatus: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_GetConnectStatus",
                AnwServiceMethodCache.PARAM_INT_INT,
            )
            val getConnectedDeviceInfo: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_GetConnectedDeviceInfo",
                AnwServiceMethodCache.PARAM_PROFILE_INFO,
            )
            val disconnectMobile: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_DisconnectMobile",
                AnwServiceMethodCache.PARAM_EMPTY,
            )
            val connectMobile: Method? = AnwServiceMethodCache.getMethodOrNull(
                proxyClass,
                "ANWBT_ConnectMobile",
                AnwServiceMethodCache.PARAM_STRING,
            )
        }

        private val closeCancelToken = BindCancelToken()
        @Volatile private var unbound = false
        @Volatile private var cachedMethods: ProxyMethods? = null

        private fun methodsFor(proxyClass: Class<*>): ProxyMethods {
            val current = cachedMethods
            if (current != null && current.proxyClass === proxyClass) return current
            return ProxyMethods(proxyClass).also { cachedMethods = it }
        }

        private fun requireMethod(proxyClass: Class<*>, name: String, method: Method?): Method =
            method ?: throw NoSuchMethodException("${proxyClass.name}.$name")

        private fun isOnMainThread(): Boolean {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
            return Looper.myLooper() === mainLooper
        }

        private fun acquireBoundProxy(): AnwBoundProxy {
            if (unbound) throw IOException("ANW A2DP bridge closed")
            if (!sharedBinding.isBoundFor(context) && isOnMainThread()) {
                throw IOException("Cannot bind AnwPhoneLink synchronously on main thread")
            }
            val bound = sharedBinding.acquireProxy(
                context = context,
                timeoutMillis = BIND_TIMEOUT_MILLIS,
                cancelToken = closeCancelToken,
            )
            if (unbound) throw IOException("ANW A2DP bridge closed")
            return bound
        }

        private fun <T> withBoundProxy(description: String, block: (Any, ProxyMethods) -> T): T {
            val bound = acquireBoundProxy()
            return sharedBinding.callOnBinderThread(BIND_TIMEOUT_MILLIS, description) {
                try {
                    block(bound.proxy, methodsFor(bound.proxy.javaClass))
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
            }
        }

        override fun audioGetStreamMode(): Int = withBoundProxy("ANWBT_AudioGetStreamMode") { target, methods ->
            requireMethod(target.javaClass, "ANWBT_AudioGetStreamMode", methods.audioGetStreamMode)
                .invoke(target) as Int
        }

        override fun audioSetStreamMode(mode: Int): Int = withBoundProxy("ANWBT_AudioSetStreamMode") { target, methods ->
            requireMethod(target.javaClass, "ANWBT_AudioSetStreamMode", methods.audioSetStreamMode)
                .invoke(target, mode) as Int
        }

        override fun isCurrentA2dpPlaying(): Boolean = withBoundProxy("ANWBT_IsCurrentA2DPPlaying") { target, methods ->
            requireMethod(target.javaClass, "ANWBT_IsCurrentA2DPPlaying", methods.isCurrentA2dpPlaying)
                .invoke(target) as Boolean
        }

        override fun a2dpDisconnect(): Int = withBoundProxy("ANWBT_A2DPDisconnect") { target, methods ->
            requireMethod(target.javaClass, "ANWBT_A2DPDisconnect", methods.a2dpDisconnect)
                .invoke(target) as Int
        }

        override fun hfConnectStatus(): Int = connectStatusForProfile(HF_PROFILE_ID)

        override fun connectedHfAddress(): String? = connectedAddressForProfile(HF_PROFILE_ID)

        override fun a2dpConnectStatus(): Int = connectStatusForProfile(A2DP_PROFILE_ID)

        override fun connectedA2dpAddress(): String? = connectedAddressForProfile(A2DP_PROFILE_ID)

        private fun connectStatusForProfile(profileId: Int): Int =
            withBoundProxy("ANWBT_GetConnectStatus") { target, methods ->
                requireMethod(target.javaClass, "ANWBT_GetConnectStatus", methods.getConnectStatus)
                    .invoke(target, profileId, 0) as Int
            }

        private fun connectedAddressForProfile(profileId: Int): String? =
            withBoundProxy("ANWBT_GetConnectedDeviceInfo") { target, methods ->
                val method = requireMethod(
                    target.javaClass,
                    "ANWBT_GetConnectedDeviceInfo",
                    methods.getConnectedDeviceInfo,
                )
                AnwQueryOutBuffers.withProfileInfoBuffers { addr, name ->
                    val status = method.invoke(target, profileId, addr, name, 0) as Int
                    if (status >= 0) addr[0]?.trim()?.takeIf(::isValidAnwBluetoothAddress) else null
                }
            }

        override fun disconnectMobile(): Int = withBoundProxy("ANWBT_DisconnectMobile") { target, methods ->
            requireMethod(target.javaClass, "ANWBT_DisconnectMobile", methods.disconnectMobile)
                .invoke(target) as Int
        }

        override fun connectMobile(address: String): Int = withBoundProxy("ANWBT_ConnectMobile") { target, methods ->
            requireMethod(target.javaClass, "ANWBT_ConnectMobile", methods.connectMobile)
                .invoke(target, address) as Int
        }

        override fun close() {
            unbound = true
            cachedMethods = null
            closeCancelToken.cancel()
        }
    }

    companion object {
        private const val BIND_TIMEOUT_MILLIS = AnwSharedServiceBinding.DEFAULT_BIND_TIMEOUT_MILLIS
        private const val CLOSE_TIMEOUT_MILLIS = 1_500L
        private const val STREAM_MODE_ENABLED = 0
        private const val STREAM_MODE_MUTED = 1
        private const val HF_PROFILE_ID = 0
        private const val A2DP_PROFILE_ID = 2
        private const val HF_CONNECTED = 1

        private fun newSerialExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "ntda3-hsae-bt-audio").apply { isDaemon = true }
            }

        fun create(context: Context, onStatus: (String) -> Unit): HsaeBluetoothAudio =
            HsaeBluetoothAudio(
                bridgeProvider = { AnwPhoneLinkA2dpBridge(safeProcessBindContext(context)) },
                onStatus = onStatus,
            )
    }
}
