package com.shilapi.niplay.ntda3

import java.io.Closeable
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Passive reverse-gear sensing (F13/F14). The reverse picture is composited below Android
 * (/dev/fastcamera, GPIO), no broadcast or Activity exists, and the only Android-side
 * notification surface is the stock autosdk binder: AutoCore publishes
 * com.hsae.auto.IBINDER_REVERSE and fans gear state out through
 * com.hsae.autosdk.reverse.Reverse as ReverseStateListener.onReverseStateChanged(boolean).
 *
 * Read-only by construction: this seam only registers and unregisters a listener. It never
 * renders, never touches audio, and never calls any setReverse or AVM control — we do not
 * own the reverse display path and must not fight it.
 */
open class HsaeReverseStatus(
    private val classLoader: ClassLoader,
    private val onDiagnostic: (String) -> Unit,
) : Closeable {

    /** Reversing gear state as seen through the vendor callback; UNKNOWN until first event. */
    enum class State { IN_REVERSE, NOT_IN_REVERSE, UNKNOWN }

    private var diagnosticCallback: ((String) -> Unit)? = onDiagnostic
    private var reverse: Any? = null
    private var listener: Any? = null
    @Volatile private var state: State = State.UNKNOWN
    @Volatile private var onStateChange: ((State) -> Unit)? = null

    val currentState: State get() = state

    /** Registers the listener; false — with a loud diagnostic — when unavailable. */
    open fun start(onStateChange: (State) -> Unit): Boolean {
        this.onStateChange = onStateChange
        if (!HsaeAutosdk.binderPublished(REVERSE_BINDER)) {
            return unavailable("service $REVERSE_BINDER is not published")
        }
        return try {
            val reverseClass = classLoader.loadClass(REVERSE_CLASS)
            val listenerClass = classLoader.loadClass(REVERSE_LISTENER_CLASS)
            reverse = reverseClass.getMethod("getInstance").invoke(null)
            listener = Proxy.newProxyInstance(classLoader, arrayOf(listenerClass)) { proxy, method, args ->
                if (method.declaringClass == Any::class.java) {
                    return@newProxyInstance HsaeAutosdk.handleProxyObjectMethod(
                        proxy,
                        method,
                        args,
                        "HsaeReverseStatusListener",
                    )
                }
                if (method.name == ON_REVERSE_STATE_CHANGED && args != null && args.isNotEmpty()) {
                    (args[0] as? Boolean)?.let(::onReverseStateChanged)
                }
                null
            }
            reverseClass.getMethod(METHOD_REGISTER, listenerClass).invoke(reverse, listener)
            true
        } catch (error: Throwable) {
            unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * The vendor `Reverse` class exposes no unregister method at all (28 public methods, none of
     * them a release path), so there is nothing to call. Closing just silences the listener and
     * drops retained callbacks so no session/Activity outlives close().
     */
    override fun close() {
        closed = true
        onStateChange = null
        diagnosticCallback = null
        reverse = null
        listener = null
    }

    @Volatile private var closed = false

    /** One timestamped diagnostic line per transition; repeated equal states stay silent. */
    internal fun onReverseStateChanged(reversing: Boolean) {
        if (closed) return
        val next = if (reversing) State.IN_REVERSE else State.NOT_IN_REVERSE
        if (next == state) return
        state = next
        diagnosticCallback?.invoke("Reverse state ${timestamp()}: " +
            if (reversing) "reversing" else "driving")
        onStateChange?.invoke(next)
    }

    private fun unavailable(reason: String): Boolean {
        diagnosticCallback?.invoke("Reverse state unavailable: $reason")
        return false
    }

    private companion object {
        const val REVERSE_BINDER = "com.hsae.auto.IBINDER_REVERSE"
        const val REVERSE_CLASS = "com.hsae.autosdk.reverse.Reverse"
        const val REVERSE_LISTENER_CLASS = "com.hsae.autosdk.reverse.Reverse\$ReverseStateListener"
        const val ON_REVERSE_STATE_CHANGED = "onReverseStateChanged"
        const val METHOD_REGISTER = "registerStateListener"
        private fun timestamp(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    }
}
