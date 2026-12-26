package com.shilapi.niplay.ntda3

import java.io.Closeable
import java.lang.reflect.Proxy

/**
 * Bezel touch seek keys (⏮/⏭) forwarded from the HSAE HMI service into CarPlay.
 *
 * Firmware contract (`AutoCore.apk` `HmiManager` + `UsbMedia.apk` + `VoiceAdapter.apk`, F58):
 * - `HmiManager.onSeekKeyChanged` (`01fe88: if-eqz v9, 0071`) only fans out
 *   `IHmiCallback.onVirtualInputKeyEvent(HmiConst$HMI.ordinal, down)` for capacitive bezel touch
 *   keys (`TOUCH_KEYCODE_SEEK_*`, `isTouchKey == true`), over un-gated `com.hsae.auto.IBINDER_HMI`.
 * - Physical steering-wheel seek buttons (`W_SEEK_UP`/`W_SEEK_DOWN`) pass `isTouchKey = false`, so
 *   `AutoCore` skips `onVirtualInputKeyEvent` and dispatches solely to closed system source binders
 *   (`UsbMedia` `MusicKeyService`, `VoiceAdapter` `KuWoApi`/`KaoLaApi`). All four physical
 *   steering-wheel buttons (`W_SEEK_UP`, `W_SEEK_DOWN`, `ANSWER_CALL`, `END_CALL`) are instead
 *   observed via [HsaeWheelKeyLogReader] when `READ_LOGS` is granted, with [HsaeVoiceKeyHandoff]
 *   providing short-press `ANSWER_CALL` VR handoff and audio-card restoration.
 */
open class HsaeHmiKeys(
    private val classLoader: ClassLoader,
    private val onDiagnostic: (String) -> Unit,
    private val onMediaKey: (keyCode: Int) -> Unit,
    private var seekUpOrdinal: Int = -1,
    private var seekDownOrdinal: Int = -1,
) : Closeable {

    private var hmi: Any? = null
    private var listener: Any? = null
    private val dedup = MediaKeyDedup()

    /** Registers the listener; false — with a loud diagnostic — when unavailable. */
    open fun start(): Boolean {
        if (!HsaeAutosdk.binderPublished(HMI_BINDER)) return unavailable("service $HMI_BINDER is not published")
        return try {
            val hmiClass = classLoader.loadClass(HMI_CLASS)
            val listenerClass = classLoader.loadClass(HMI_LISTENER_CLASS)
            val keyClass = classLoader.loadClass(HMI_KEY_CLASS)
            seekUpOrdinal = ordinalOf(keyClass, "SEEKUP")
            seekDownOrdinal = ordinalOf(keyClass, "SEEKDOWN")
            hmi = hmiClass.getMethod("getInstance").invoke(null)
            listener = Proxy.newProxyInstance(classLoader, arrayOf(listenerClass)) { proxy, method, args ->
                if (method.declaringClass == Any::class.java) {
                    return@newProxyInstance HsaeAutosdk.handleProxyObjectMethod(
                        proxy,
                        method,
                        args,
                        "HsaeHmiKeysListener",
                    )
                }
                if (method.name == ON_VIRTUAL_KEY && args != null && args.size == 2) {
                    onVirtualKey(args[0] as Int, args[1] as Boolean)
                }
                null
            }
            hmiClass.getMethod("registerHmiListener", listenerClass).invoke(hmi, listener)
            true
        } catch (error: Throwable) {
            unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    override fun close() {
        val localHmi = hmi ?: return
        val localListener = listener ?: return
        runCatching {
            classLoader.loadClass(HMI_CLASS)
                .getMethod("unRegisterHmiListener", classLoader.loadClass(HMI_LISTENER_CLASS))
                .invoke(localHmi, localListener)
        }
        hmi = null
        listener = null
    }

    /**
     * One physical press must produce one CarPlay HID press: act on key-up only, and let
     * [MediaKeyDedup] drop a same-key repeat inside its window. The window exists in case
     * a future firmware build ALSO injects the seek keys as Android KeyEvents — with the
     * current build they are not injected, so the window is pure insurance.
     */
    internal fun onVirtualKey(hmiIndex: Int, down: Boolean) {
        val keyCode = wheelMediaKey(hmiIndex, seekUpOrdinal, seekDownOrdinal) ?: return
        if (down) return
        if (!dedup.shouldDispatch(keyCode)) return
        onMediaKey(keyCode)
    }

    private fun unavailable(reason: String): Boolean {
        onDiagnostic("HMI key callbacks unavailable: $reason")
        return false
    }

    private companion object {
        const val HMI_BINDER = "com.hsae.auto.IBINDER_HMI"
        const val HMI_CLASS = "com.hsae.autosdk.hmi.Hmi"
        const val HMI_LISTENER_CLASS = "com.hsae.autosdk.hmi.Hmi\$HmiListener"
        const val HMI_KEY_CLASS = "com.hsae.autosdk.hmi.HmiConst\$HMI"
        const val ON_VIRTUAL_KEY = "onVirtualInputKeyEvent"
    }
}

/** Resolves the ordinal of an autosdk enum constant by name; throws when the class differs. */
private fun ordinalOf(keyClass: Class<*>, name: String): Int =
    @Suppress("UNCHECKED_CAST")
    (keyClass.getMethod("valueOf", String::class.java).invoke(null, name) as Enum<*>).ordinal
