package com.shilapi.niplay.ntda3

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable

/**
 * Hands off the Nissan steering-wheel `📞+🗣️` (`ANSWER_CALL` / VR) key from vendor iFlytek VR
 * into CarPlay while CarPlay is active, leaving stock VR intact whenever CarPlay is inactive.
 *
 * Firmware contract (`autosdk.jar` + `AutoCore.apk` + `VoiceAdapter.apk`, F58, F63):
 * - `VoiceProxy.setVRListener(IVRListener)` (`0510f0`) forwards the caller's `IVRListener` directly
 *   to `IVoiceManager$Stub$Proxy.setVRListener` (`05035c`), which calls `asBinder()` and writes a
 *   strong Binder into `Parcel`. Passing a bare `Proxy` whose `asBinder()` returns `null` causes
 *   `ResponseManager.setVRListener` (`0c0068`) to silently ignore registration. Use
 *   [HsaeAutosdk.newVrListenerProxy] so registration and unregistration share one real `Binder`.
 * - When `BtPhoneProxy.getPhoneState() == 0` (idle CarPlay or CarPlay IP/Teams call),
 *   `HmiManager.onTelOn()` (`020054..0201a0`) invokes `VoiceProxy.startVR()`.
 * - `VoiceAdapter` `PlatformAdapterClient.onRequestAudioFocus` (`0c142a..0c1498`) calls
 *   `ResponseManager.setVrState(true)` (emitting `IVRListener.onVrState(1)`), **then** switches
 *   `SourceManager.mainAudioApp = VOICE` and `audioCard = 260` (`0x104`), and sleeps `600 ms`.
 * - `VoiceManageBinder.stopVR()` (`0c3780`) is gated by `Source.tryToSwitchSource(VOICE)` and
 *   `PlatformHelper.SpeechOff()` (`0c1744`) is gated by `getWakeState() == true` without calling
 *   `abandonAudioFocus()` or `setVrState(false)`. By contrast, `VoiceProxy.stopSrView()` (`051284`)
 *   -> `PlatformHelper.SrOff()` (`0c19c4`) has no anti-shake, source, or wake-state gate and
 *   unconditionally calls `abandonAudioFocus()`, `setVrState(false)` (`onVrState(2)`), and
 *   `systemStateChange(11)` (`STATE_SROFF`). Fall back to `stopVR()` then `hideVR()` only if
 *   `stopSrView` is absent.
 * - Because firing CarPlay `requestSiri()` or audio recovery immediately on `onVrState(1)` races
 *   with iFlytek's `audioCard = 260` override and active `AudioRecord`, this handoff invokes
 *   `stopSrView()` immediately on `onVrState(1)` and waits for `onVrState(2)` (or a `1200 ms`
 *   safety fallback timer) before notifying [onVoiceKeyPressed], which must restore Android PCM
 *   routing (and re-assert after iFlytek's `600 ms` sleep).
 */
open class HsaeVoiceKeyHandoff(
    private val classLoader: ClassLoader,
    private val onDiagnostic: (String) -> Unit,
    private val isCarPlayActive: () -> Boolean,
    private val onVoiceKeyPressed: () -> Unit,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val scheduleDelayed: (delayMillis: Long, action: () -> Unit) -> Unit = { delay, action ->
        Handler(Looper.getMainLooper()).postDelayed(action, delay)
    },
) : Closeable {

    @Volatile private var voiceProxy: Any? = null
    @Volatile private var listener: Any? = null
    private val handoffLock = Any()
    private var handoffGeneration = 0L
    private var pendingGeneration = 0L
    private var shortPressGeneration = 0L
    private var pendingShortPressGeneration = 0L
    @Volatile private var closed = false
    private var lastState: Int? = null
    private var lastTriggerAtMillis: Long = Long.MIN_VALUE

    /** Registers the VR listener; returns false with an explicit diagnostic when unavailable. */
    open fun start(): Boolean {
        if (!HsaeAutosdk.binderPublished(VOICE_BINDER)) {
            return unavailable("service $VOICE_BINDER is not published")
        }
        return try {
            val proxyClass = classLoader.loadClass(VOICE_PROXY_CLASS)
            val listenerClass = classLoader.loadClass(VR_LISTENER_CLASS)
            voiceProxy = proxyClass.getMethod("getInstance").invoke(null)
            listener = HsaeAutosdk.newVrListenerProxy(
                classLoader = classLoader,
                listenerClass = listenerClass,
                label = "HsaeVoiceKeyHandoffListener",
                onVrState = ::onVrStateChanged,
            )
            proxyClass.getMethod(METHOD_SET, listenerClass).invoke(voiceProxy, listener)
            true
        } catch (error: Throwable) {
            unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    override fun close() {
        synchronized(handoffLock) {
            closed = true
            lastState = null
            handoffGeneration++
            pendingGeneration = 0L
            shortPressGeneration++
            pendingShortPressGeneration = 0L
        }
        val localProxy = voiceProxy ?: return
        val localListener = listener ?: return
        runCatching {
            classLoader.loadClass(VOICE_PROXY_CLASS)
                .getMethod(METHOD_RESET, classLoader.loadClass(VR_LISTENER_CLASS))
                .invoke(localProxy, localListener)
        }
        voiceProxy = null
        listener = null
    }

    /** Processes an `IVRListener.onVrState` transition and hands off to CarPlay once settled. */
    internal fun onVrStateChanged(state: Int) {
        val transitioned = synchronized(handoffLock) {
            if (closed || state == lastState) return
            lastState = state
            true
        }
        if (!transitioned) return
        val active = isCarPlayActive()
        onDiagnostic("Vendor VR state changed: $state (carPlayActive=$active)")
        if (state == VR_STATE_IDLE) {
            val readyToComplete = synchronized(handoffLock) {
                if (closed || pendingGeneration == 0L) {
                    false
                } else {
                    pendingGeneration = 0L
                    true
                }
            }
            if (readyToComplete && active) {
                completeHandoff("vr-idle")
            }
            return
        }
        if (state != VR_STATE_ACTIVE || !active) return
        val now = nowMillis()
        val generation = synchronized(handoffLock) {
            if (closed) return
            // Always supersede an armed wheel short-press fallback even if this VR active hits debounce.
            pendingShortPressGeneration = 0L
            if (lastTriggerAtMillis != Long.MIN_VALUE && now - lastTriggerAtMillis < DEBOUNCE_MILLIS) {
                return
            }
            lastTriggerAtMillis = now
            val next = ++handoffGeneration
            pendingGeneration = next
            next
        }
        scheduleDelayed(SETTLE_FALLBACK_MILLIS) {
            val shouldFire = synchronized(handoffLock) {
                if (closed || pendingGeneration != generation) {
                    false
                } else {
                    pendingGeneration = 0L
                    lastState = null
                    true
                }
            }
            if (shouldFire && isCarPlayActive()) {
                completeHandoff("settle-timeout")
            }
        }
        val dismissed = try {
            dismissVendorVr()
        } catch (error: Throwable) {
            synchronized(handoffLock) {
                if (pendingGeneration == generation) pendingGeneration = 0L
            }
            throw error
        }
        onDiagnostic("Vendor VR handoff: dismiss=$dismissed")
    }

    /**
     * Fallback armed when logcat sees an idle `📞+🗣️` short-press that deferred to VR handoff:
     * if `onVrState(1)` never arrives (for example, vendor `isVrStarted()` was already true),
     * dismiss vendor VR defensively and complete the handoff after [SHORT_PRESS_FALLBACK_MILLIS].
     */
    open fun onWheelShortPressObserved() {
        val now = nowMillis()
        val generation = synchronized(handoffLock) {
            if (closed || !isCarPlayActive() || pendingGeneration != 0L) return
            if (lastTriggerAtMillis != Long.MIN_VALUE && now - lastTriggerAtMillis < DEBOUNCE_MILLIS) {
                return
            }
            val next = ++shortPressGeneration
            pendingShortPressGeneration = next
            next
        }
        scheduleDelayed(SHORT_PRESS_FALLBACK_MILLIS) {
            val shouldFire = synchronized(handoffLock) {
                if (closed || pendingShortPressGeneration != generation || pendingGeneration != 0L) {
                    false
                } else {
                    pendingShortPressGeneration = 0L
                    lastState = null
                    lastTriggerAtMillis = nowMillis()
                    true
                }
            }
            if (shouldFire && isCarPlayActive()) {
                val dismissed = runCatching { dismissVendorVr() }.getOrElse { error ->
                    "failed:${error.message ?: error.javaClass.simpleName}"
                }
                onDiagnostic("Vendor VR handoff fallback: dismiss=$dismissed")
                completeHandoff("wheel-short-press-fallback")
            }
        }
    }

    private fun completeHandoff(reason: String) {
        onDiagnostic("Vendor VR handoff ready ($reason)")
        onVoiceKeyPressed()
    }

    protected open fun dismissVendorVr(): String {
        val localProxy = voiceProxy ?: return "no-proxy"
        return try {
            val proxyClass = localProxy.javaClass
            for (methodName in DISMISS_METHOD_ORDER) {
                try {
                    proxyClass.getMethod(methodName).invoke(localProxy)
                    return methodName
                } catch (_: NoSuchMethodException) {
                    // Try next fallback method.
                }
            }
            "unavailable"
        } catch (error: Throwable) {
            "failed:${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun unavailable(reason: String): Boolean {
        onDiagnostic("Steering-wheel voice key handoff unavailable: $reason")
        return false
    }

    internal companion object {
        const val VOICE_BINDER = "com.hsae.auto.IBINDER_VOICE_MANAGER"
        const val VOICE_PROXY_CLASS = "com.hsae.autosdk.voice.VoiceProxy"
        const val VR_LISTENER_CLASS = "com.hsae.autosdk.voice.IVRListener"
        const val METHOD_SET = "setVRListener"
        const val METHOD_RESET = "resetVRListener"
        const val METHOD_STOP_SR_VIEW = "stopSrView"
        const val METHOD_STOP_VR = "stopVR"
        const val METHOD_HIDE_VR = "hideVR"
        const val VR_STATE_ACTIVE = 1
        const val VR_STATE_IDLE = 2
        const val DEBOUNCE_MILLIS = 800L
        const val SHORT_PRESS_FALLBACK_MILLIS = 900L
        const val SETTLE_FALLBACK_MILLIS = 1_200L

        private val DISMISS_METHOD_ORDER = listOf(METHOD_STOP_SR_VIEW, METHOD_STOP_VR, METHOD_HIDE_VR)

        /** Explicit allowlist of vendor methods this seam can ever call. */
        val TOUCHED_VENDOR_METHODS = setOf(
            METHOD_SET,
            METHOD_RESET,
            METHOD_STOP_SR_VIEW,
            METHOD_STOP_VR,
            METHOD_HIDE_VR,
        )
    }
}
