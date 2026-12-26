package com.shilapi.niplay.ntda3

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import dalvik.system.DexClassLoader
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * THE vendor-loading seam (one seam per domain, AGENTS.md): every class loaded from stock
 * firmware jars, and every ServiceManager binder lookup, goes through here. No class in
 * this module may build its own DexClassLoader or call ServiceManager directly.
 *
 * PARENT-DELEGATION CONTRACT (F16 A): every loader's parent is the app class loader. The
 * vendor dex from /system/app/AnwSdkService.apk references
 * com.anwsdk.service.IAnwSPPDataCallBack, and that FQCN is supplied to the vendor code by
 * parent delegation from the app's own checked-in stub
 * (ntda3/src/main/java/com/anwsdk/service/IAnwSPPDataCallBack.java). That silent handshake
 * is why AnwSocketClient's callback registration works at all. Change the loader parent, or
 * move/rename any FQCN on either side (vendor jar or checked-in stub), and every reflective
 * getMethod misses with no compile-time signal — the whole SPP transport dies far from the
 * change site. One instance per jar is shared per process so the vendor sees one class
 * identity per dex.
 */
internal object HsaeAutosdk {

    @Volatile private var autosdkLoader: DexClassLoader? = null
    @Volatile private var anwSdkLoader: DexClassLoader? = null
    @Volatile private var autoCoreLoader: DexClassLoader? = null

    /**
     * Loads /system/framework/autosdk.jar explicitly: the manifest's <uses-library> may or
     * may not resolve the jar on a given build, and an explicit DexClassLoader behaves
     * identically everywhere. Reflection then never depends on compile-time vendor types.
     */
    @Synchronized
    fun autosdkClassLoader(context: Context): DexClassLoader = autosdkLoader ?: DexClassLoader(
        "/system/framework/autosdk.jar",
        File(context.cacheDir, "hsae-dex").apply { mkdirs() }.absolutePath,
        "/system/lib",
        HsaeAutosdk::class.java.classLoader,
    ).also { autosdkLoader = it }

    /** Loads the AnwSdkService APK (the IAnwPhoneLink SPP transport); same sharing rules. */
    @Synchronized
    fun anwSdkClassLoader(context: Context): DexClassLoader = anwSdkLoader ?: DexClassLoader(
        "/system/app/AnwSdkService.apk",
        File(context.cacheDir, "anw-dex").apply { mkdirs() }.absolutePath,
        "/system/lib",
        HsaeAutosdk::class.java.classLoader,
    ).also { anwSdkLoader = it }

    /** Loads AutoCore.apk (com.hsae.uart.McuManager, the MCU media-text channel); same rules. */
    @Synchronized
    fun autoCoreClassLoader(context: Context): DexClassLoader = autoCoreLoader ?: DexClassLoader(
        "/system/app/AutoCore.apk",
        File(context.cacheDir, "autocore-dex").apply { mkdirs() }.absolutePath,
        "/system/lib",
        HsaeAutosdk::class.java.classLoader,
    ).also { autoCoreLoader = it }

    /** The named system binder (ServiceManager.getService); loud IOException when absent. */
    fun service(name: String): IBinder =
        @Suppress("PrivateApi")
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder ?: throw IOException("ANW service unavailable: $name")

    /** True when the named system binder service is published (ServiceManager.getService). */
    fun binderPublished(name: String): Boolean = runCatching { service(name) != null }.getOrDefault(false)

    /** Standard Object semantics for dynamic Proxy listeners stored in vendor collections. */
    fun handleProxyObjectMethod(
        proxy: Any,
        method: java.lang.reflect.Method,
        args: Array<out Any?>?,
        label: String,
    ): Any? = when (method.name) {
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "$label@${Integer.toHexString(System.identityHashCode(proxy))}"
        else -> null
    }

    /**
     * Wraps a reflective `com.hsae.autosdk.voice.IVRListener` dynamic [Proxy] around a real
     * [Binder] stub speaking all 7 P350 `IVRListener$Stub` `oneway` transaction codes (F63).
     *
     * `VoiceProxy.setVRListener` forwards the listener straight to `IVoiceManager$Stub$Proxy`,
     * which calls `listener.asBinder()` and writes a strong Binder into `Parcel`. A bare dynamic
     * proxy returns `null` from `asBinder()`, causing `ResponseManager.setVRListener` to drop
     * registration silently while returning cleanly.
     */
    fun newVrListenerProxy(
        classLoader: ClassLoader,
        listenerClass: Class<*>,
        label: String,
        onVrState: (Int) -> Unit,
        onSyncVrState: ((Int) -> Unit)? = null,
    ): Any {
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                return when (code) {
                    IBinder.INTERFACE_TRANSACTION -> {
                        reply?.writeString(VR_LISTENER_DESCRIPTOR)
                        true
                    }
                    TX_ON_PROGRESS, TX_ON_VR_ITEM_SELECTED, TX_ON_SR_STATE -> {
                        data.enforceInterface(VR_LISTENER_DESCRIPTOR)
                        data.readInt()
                        true
                    }
                    TX_ON_VR_PAGE_UP, TX_ON_VR_PAGE_DOWN -> {
                        data.enforceInterface(VR_LISTENER_DESCRIPTOR)
                        true
                    }
                    TX_ON_VR_STATE -> {
                        data.enforceInterface(VR_LISTENER_DESCRIPTOR)
                        onVrState(data.readInt())
                        true
                    }
                    TX_SYNC_VR_STATE -> {
                        data.enforceInterface(VR_LISTENER_DESCRIPTOR)
                        val state = data.readInt()
                        onSyncVrState?.invoke(state)
                        true
                    }
                    else -> super.onTransact(code, data, reply, flags)
                }
            }
        }
        val proxy = Proxy.newProxyInstance(classLoader, arrayOf(listenerClass)) { self, method, args ->
            if (method.declaringClass == Any::class.java) {
                return@newProxyInstance handleProxyObjectMethod(self, method, args, label)
            }
            if (method.name == "asBinder" && (args == null || args.isEmpty())) {
                return@newProxyInstance binder
            }
            if (method.name == "onVrState" && args != null && args.isNotEmpty()) {
                (args[0] as? Int)?.let(onVrState)
            } else if (method.name == "syncVrState" && args != null && args.isNotEmpty()) {
                (args[0] as? Int)?.let { onSyncVrState?.invoke(it) }
            }
            null
        }
        if (proxy is IInterface) {
            binder.attachInterface(proxy, VR_LISTENER_DESCRIPTOR)
        }
        return proxy
    }

    internal const val VR_LISTENER_DESCRIPTOR = "com.hsae.autosdk.voice.IVRListener"
    internal const val TX_ON_PROGRESS = 1
    internal const val TX_ON_VR_ITEM_SELECTED = 2
    internal const val TX_ON_VR_PAGE_UP = 3
    internal const val TX_ON_VR_PAGE_DOWN = 4
    internal const val TX_ON_VR_STATE = 5
    internal const val TX_ON_SR_STATE = 6
    internal const val TX_SYNC_VR_STATE = 7
}

/** Maps a vendor HMI key index (HmiConst$HMI ordinal) to a CarPlay media key, or null. */
internal fun wheelMediaKey(hmiIndex: Int, seekUpOrdinal: Int, seekDownOrdinal: Int): Int? = when (hmiIndex) {
    seekUpOrdinal -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
    seekDownOrdinal -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
    else -> null
}

/** Drops a repeat of the same media key within a short window so one press stays one skip. */
internal class MediaKeyDedup(private val nowMillis: () -> Long = System::currentTimeMillis) {
    private var lastKey = 0
    private var lastAt = 0L

    @Synchronized
    fun shouldDispatch(keyCode: Int): Boolean {
        val at = nowMillis()
        if (keyCode == lastKey && at - lastAt < DEDUP_WINDOW_MILLIS) return false
        lastKey = keyCode
        lastAt = at
        return true
    }

    private companion object {
        const val DEDUP_WINDOW_MILLIS = 300L
    }
}
