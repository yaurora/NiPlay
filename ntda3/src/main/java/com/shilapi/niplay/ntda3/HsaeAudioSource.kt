package com.shilapi.niplay.ntda3

import java.lang.ref.SoftReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Selects AutoCore's IMX6 Android PCM audio route (`USB_MUSIC`) when CarPlay is active.
 *
 * Firmware path (P360 AutoCore.apk `SourceManager` + `libmcud.so`, verified 2026-11):
 * - `Source.tryToSwitchSource(...)` only checks `!isCallIn()` and performs no MCU or sound-card change.
 * - `SourceConst$App.BT_MUSIC` (ordinal 4) switches the MCU to mode `5` (external BT chip audio pins,
 *   bypassing Android `AudioTrack`) and `CARPLAY_MUSIC` is unmapped in `SourceManager$9` (`RADIO` / no-op).
 * - `SourceConst$App.USB_MUSIC` (ordinal 2) is the Android `AudioTrack` (`STREAM_MUSIC`) path used by
 *   stock `UsbMedia`: when leaving `RADIO`/`EMPTY`, `mainAudioChanged(USB_MUSIC, true)` runs
 *   `/dev/hsaed531mc` ioctls `0x103`/`0x109` (`audioCard = 265`), and
 *   `notifyAudioSourceToMcu(USB_MUSIC.ordinal)` broadcasts focus + calls `McuManager.reqSwitchMode(3)`.
 * - However, `SourceManager.mainAudioChanged` (`03bf68-03bf9a`) skips `setAudioCardMode(USB_MUSIC, 0)`
 *   when `mainAudioApp` is already `USB_MUSIC` or another `isMediaAudio` (`BT_MUSIC`), leaving
 *   `getCurrentAudioCard()` != `265` (`0x109`, `SourceManager.setAudioCardMode` @ `03ca2a-03ca38`).
 *   `switchToAndroidAudio()` therefore verifies `getCurrentAudioCard() == 265` and explicitly calls
 *   `Source.setAudioCardMode(USB_MUSIC.ordinal, 0)` when needed.
 */
open class HsaeAudioSource(
    private val sourceClass: Class<*>,
    private val appClass: Class<*>,
    private val onStatus: (String) -> Unit,
) {
    private val usbMusic = appClass.enumConstants
        ?.first { (it as Enum<*>).name == USB_MUSIC_NAME }
        ?: error("${appClass.name} has no enum constants")
    private val usbMusicOrdinal = (usbMusic as Enum<*>).ordinal
    private val api: ReflectedApi = cachedApi(sourceClass, appClass)

    private val lock = Any()
    private var cachedSource: Any? = null
    @Volatile private var activatedByUs = false

    /**
     * Verifies no call is active, enables the Android sound card and MCU PCM route via `USB_MUSIC`,
     * and re-reads source/focus/card state. Failures are reported via [onStatus], never swallowed.
     */
    open fun switchToAndroidAudio(): Boolean = synchronized(lock) { runCatching {
        val source = obtainSourceLocked()
        val before = readState(source)
        if (
            activatedByUs &&
            before.source == usbMusic &&
            (before.focus == null || before.focus == usbMusic) &&
            (before.card == null || before.card == AUDIO_CARD_MEDIA)
        ) {
            onStatus("Audio source is already USB_MUSIC ($before)")
            return@runCatching true
        }
        val canSwitch = api.tryToSwitchSource().invoke(source, usbMusic) as Boolean
        if (!canSwitch) {
            onStatus("Audio source switch to USB_MUSIC rejected ($before)")
            return@runCatching false
        }
        api.mainAudioChanged().invoke(source, usbMusic, true)
        api.notifyAudioSourceToMcu().invoke(source, usbMusicOrdinal)
        var after = readState(source)
        if (after.card != null && after.card != AUDIO_CARD_MEDIA) {
            api.setAudioCardMode().invoke(source, usbMusicOrdinal, 0)
            after = readState(source)
        }
        activatedByUs = true
        if (after.card != null && after.card != AUDIO_CARD_MEDIA) {
            onStatus("Audio source switched to USB_MUSIC with unexpected card: before($before) after($after)")
            return@runCatching false
        }
        onStatus("Audio source switched to USB_MUSIC: before($before) after($after)")
        true
    }.getOrElse { error ->
        // Drop the cached vendor proxy on invocation failure so a stale binder can self-heal on retry.
        cachedSource = null
        onStatus("Audio source switch failed: ${error.message ?: error.javaClass.simpleName}")
        false
    } }

    /**
     * Marks `USB_MUSIC` inactive when this session activated it and the driver has not already
     * switched to another source. Leaves another active source undisturbed.
     */
    open fun releaseAndroidAudio(): Boolean = synchronized(lock) {
        if (!activatedByUs) return true
        activatedByUs = false
        return runCatching {
            val source = obtainSourceLocked()
            val current = readState(source)
            if (current.source == usbMusic) {
                api.mainAudioChanged().invoke(source, usbMusic, false)
                onStatus("Audio source released USB_MUSIC ($current)")
            } else {
                onStatus("Audio source release skipped: driver moved to ${enumName(current.source)}")
            }
            true
        }.getOrElse { error ->
            cachedSource = null
            onStatus("Audio source release failed: ${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun obtainSourceLocked(): Any =
        cachedSource ?: api.constructor().newInstance().also { cachedSource = it }

    private fun readState(source: Any): AudioSourceState {
        val current = api.getCurrentSource().invoke(source)
        val focus = invokeOptional(source, api.getCurrentAudioFocus())
        val card = invokeOptional(source, api.getCurrentAudioCard()) as? Int
        val soundCardType = invokeOptional(source, api.getSoundCardType()) as? Int
        return AudioSourceState(current, focus, card, soundCardType)
    }

    private fun invokeOptional(source: Any, method: Method?): Any? {
        if (method == null) return null
        return runCatching { method.invoke(source) }.getOrNull()
    }

    internal fun reflectionLookupCountForTesting(): Int = api.lookupCount.get()

    private class AudioSourceState(
        val source: Any?,
        val focus: Any?,
        val card: Int?,
        val soundCardType: Int?,
    ) {
        override fun toString(): String =
            "src=${enumName(source)},focus=${enumName(focus)},card=${card ?: "?"}" +
                (if (soundCardType != null) ",type=$soundCardType" else "")
    }

    private sealed class MemberLookup<out T> {
        class Found<T>(val value: T) : MemberLookup<T>()
        class Missing(val detail: String) : MemberLookup<Nothing>()
    }

    /**
     * Per-(sourceClass, appClass) lazy reflection cache. Lazily resolves each constructor/method
     * once (including negative-caching absent optional/required methods) so test subclasses with
     * minimal dummy APIs still construct cleanly and runtime calls avoid repeated reflection scans.
     */
    private class ReflectedApi(
        private val sourceClass: Class<*>,
        private val appClass: Class<*>,
    ) {
        val lookupCount = AtomicInteger(0)
        private val resolveLock = Any()

        @Volatile private var ctor: MemberLookup<Constructor<*>>? = null
        @Volatile private var currentSource: MemberLookup<Method>? = null
        @Volatile private var trySwitch: MemberLookup<Method>? = null
        @Volatile private var mainAudioChanged: MemberLookup<Method>? = null
        @Volatile private var notifyMcu: MemberLookup<Method>? = null
        @Volatile private var setAudioCardMode: MemberLookup<Method>? = null
        @Volatile private var currentAudioFocus: MemberLookup<Method>? = null
        @Volatile private var currentAudioCard: MemberLookup<Method>? = null
        @Volatile private var soundCardType: MemberLookup<Method>? = null

        fun constructor(): Constructor<*> {
            val cached = ctor ?: synchronized(resolveLock) {
                ctor ?: resolveConstructor().also { ctor = it }
            }
            return when (cached) {
                is MemberLookup.Found -> cached.value
                is MemberLookup.Missing -> throw NoSuchMethodException(cached.detail)
            }
        }

        fun getCurrentSource(): Method = requireMethod(
            currentSource ?: synchronized(resolveLock) {
                currentSource ?: resolveMethod("getCurrentSource").also { currentSource = it }
            },
        )

        fun tryToSwitchSource(): Method = requireMethod(
            trySwitch ?: synchronized(resolveLock) {
                trySwitch ?: resolveMethod("tryToSwitchSource", appClass).also { trySwitch = it }
            },
        )

        fun mainAudioChanged(): Method = requireMethod(
            mainAudioChanged ?: synchronized(resolveLock) {
                mainAudioChanged ?: resolveMethod("mainAudioChanged", appClass, BOOL_TYPE).also {
                    mainAudioChanged = it
                }
            },
        )

        fun notifyAudioSourceToMcu(): Method = requireMethod(
            notifyMcu ?: synchronized(resolveLock) {
                notifyMcu ?: resolveMethod("notifyAudioSourceToMcu", INT_TYPE).also { notifyMcu = it }
            },
        )

        fun setAudioCardMode(): Method = requireMethod(
            setAudioCardMode ?: synchronized(resolveLock) {
                setAudioCardMode ?: resolveMethod("setAudioCardMode", INT_TYPE, INT_TYPE).also {
                    setAudioCardMode = it
                }
            },
        )

        fun getCurrentAudioFocus(): Method? = optionalMethod(
            currentAudioFocus ?: synchronized(resolveLock) {
                currentAudioFocus ?: resolveMethod("getCurrentAudioFocus").also { currentAudioFocus = it }
            },
        )

        fun getCurrentAudioCard(): Method? = optionalMethod(
            currentAudioCard ?: synchronized(resolveLock) {
                currentAudioCard ?: resolveMethod("getCurrentAudioCard").also { currentAudioCard = it }
            },
        )

        fun getSoundCardType(): Method? = optionalMethod(
            soundCardType ?: synchronized(resolveLock) {
                soundCardType ?: resolveMethod("getSoundCardType").also { soundCardType = it }
            },
        )

        private fun resolveConstructor(): MemberLookup<Constructor<*>> {
            lookupCount.incrementAndGet()
            return try {
                MemberLookup.Found(sourceClass.getConstructor())
            } catch (error: NoSuchMethodException) {
                MemberLookup.Missing(error.message ?: "${sourceClass.name}.<init>()")
            }
        }

        private fun resolveMethod(name: String, vararg paramTypes: Class<*>): MemberLookup<Method> {
            lookupCount.incrementAndGet()
            return try {
                MemberLookup.Found(sourceClass.getMethod(name, *paramTypes))
            } catch (error: NoSuchMethodException) {
                MemberLookup.Missing(error.message ?: "${sourceClass.name}.$name")
            }
        }

        private fun requireMethod(result: MemberLookup<Method>): Method = when (result) {
            is MemberLookup.Found -> result.value
            is MemberLookup.Missing -> throw NoSuchMethodException(result.detail)
        }

        private fun optionalMethod(result: MemberLookup<Method>): Method? =
            (result as? MemberLookup.Found)?.value
    }

    companion object {
        private const val USB_MUSIC_NAME = "USB_MUSIC"
        internal const val AUDIO_CARD_MEDIA = 265
        private val INT_TYPE: Class<*> = java.lang.Integer.TYPE
        private val BOOL_TYPE: Class<*> = java.lang.Boolean.TYPE

        private val apiCacheLock = Any()
        // Nested WeakHashMaps keyed by (sourceClass, appClass) with SoftReference values so
        // unloaded test/dynamic ClassLoaders never leak while active sessions reuse resolved handles.
        private val apiCache = WeakHashMap<Class<*>, WeakHashMap<Class<*>, SoftReference<ReflectedApi>>>()

        private fun cachedApi(sourceClass: Class<*>, appClass: Class<*>): ReflectedApi =
            synchronized(apiCacheLock) {
                var byApp = apiCache[sourceClass]
                if (byApp == null) {
                    byApp = WeakHashMap()
                    apiCache[sourceClass] = byApp
                }
                val existing = byApp[appClass]?.get()
                if (existing != null) return@synchronized existing
                ReflectedApi(sourceClass, appClass).also {
                    byApp[appClass] = SoftReference(it)
                }
            }

        internal fun clearReflectionCacheForTesting() {
            synchronized(apiCacheLock) {
                apiCache.clear()
            }
        }

        private fun enumName(value: Any?): String = (value as? Enum<*>)?.name ?: value?.toString() ?: "none"

        fun create(loader: ClassLoader, onStatus: (String) -> Unit): HsaeAudioSource =
            HsaeAudioSource(
                loader.loadClass("com.hsae.autosdk.source.Source"),
                loader.loadClass("com.hsae.autosdk.source.SourceConst\$App"),
                onStatus,
            )
    }
}
