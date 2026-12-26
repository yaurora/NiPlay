package com.shilapi.niplay.ntda3

import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * READ-ONLY observation of the vendor (iFlytek) VR state.
 *
 * It exists to answer exactly one on-car question: does the steering-wheel voice key
 * start the vendor VR at all? That decides whether "sense VR start, then hand off to
 * requestSiri()" (see the 2026-11 key investigation) has a trigger. This probe NEVER
 * calls startVR/stopVR/hideVR and never touches the microphone — the only vendor
 * methods it can invoke are [TOUCHED_VENDOR_METHODS].
 *
 * Callback-based on purpose: VoiceAdapter's ResponseManager keeps listeners in a
 * RemoteCallbackList, so registering ours cannot clobber the vendor's own listener.
 */
open class HsaeVoiceProbe(
    private val classLoader: ClassLoader,
    private val onDiagnostic: (String) -> Unit,
) : Closeable {

    @Volatile private var voiceProxy: Any? = null
    @Volatile private var listener: Any? = null
    @Volatile private var closed = false
    private val stateLock = Any()
    private var lastState: Int? = null

    /** Registers the listener; false — with a loud diagnostic — when unavailable. */
    open fun start(): Boolean {
        if (!HsaeAutosdk.binderPublished(VOICE_BINDER)) return unavailable("service $VOICE_BINDER is not published")
        return try {
            val proxyClass = classLoader.loadClass(VOICE_PROXY_CLASS)
            val listenerClass = classLoader.loadClass(VR_LISTENER_CLASS)
            voiceProxy = proxyClass.getMethod("getInstance").invoke(null)
            listener = HsaeAutosdk.newVrListenerProxy(
                classLoader = classLoader,
                listenerClass = listenerClass,
                label = "HsaeVoiceProbeListener",
                onVrState = ::onVrStateChanged,
                onSyncVrState = ::onVrStateChanged,
            )
            proxyClass.getMethod(METHOD_SET, listenerClass).invoke(voiceProxy, listener)
            true
        } catch (error: Throwable) {
            unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    override fun close() {
        closed = true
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

    /** One diagnostic line per state change; repeated equal states stay silent. */
    internal fun onVrStateChanged(state: Int) {
        val changed = synchronized(stateLock) {
            if (closed || state == lastState) {
                false
            } else {
                lastState = state
                true
            }
        }
        if (!changed) return
        onDiagnostic("Vendor VR state ${formatTimestamp()}: $state")
    }

    private fun unavailable(reason: String): Boolean {
        onDiagnostic("Vendor VR probe unavailable: $reason")
        return false
    }

    internal companion object {
        const val VOICE_BINDER = "com.hsae.auto.IBINDER_VOICE_MANAGER"
        const val VOICE_PROXY_CLASS = "com.hsae.autosdk.voice.VoiceProxy"
        const val VR_LISTENER_CLASS = "com.hsae.autosdk.voice.IVRListener"
        const val METHOD_SET = "setVRListener"
        const val METHOD_RESET = "resetVRListener"
        private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        }

        fun formatTimestamp(): String = timestampFormat.get()!!.format(Date())

        /** The only vendor methods this class may ever invoke; read-only by construction. */
        val TOUCHED_VENDOR_METHODS = setOf(METHOD_SET, METHOD_RESET)
    }
}
