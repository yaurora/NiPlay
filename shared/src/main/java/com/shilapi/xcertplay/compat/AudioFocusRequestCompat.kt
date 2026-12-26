package com.shilapi.xcertplay.compat

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * One audio focus request that works on every supported Android version.
 * API 26+ uses [AudioFocusRequest]. Android 4.4–7.x uses the stream-based calls, whose callbacks are
 * moved to [handler] so that all paths deliver them on the same thread without loading API 21+ classes
 * on KitKat.
 */
class AudioFocusRequestCompat(
    val gain: Int,
    val attributes: Any?,
    private val listener: AudioManager.OnAudioFocusChangeListener,
    private val handler: Handler,
    private val fallbackStreamType: Int = AudioManager.STREAM_MUSIC,
) {
    private val platformRequest: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Api26AudioFocus.build(gain, attributes, listener, handler)
    } else {
        null
    }

    private val legacyListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (Looper.myLooper() == handler.looper) listener.onAudioFocusChange(change)
        else handler.post { listener.onAudioFocusChange(change) }
    }

    fun request(manager: AudioManager): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26AudioFocus.request(manager, platformRequest!!)
        } else {
            val stream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                legacyStreamType(Api21AudioAttributes.usage(attributes))
            } else {
                fallbackStreamType
            }
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(legacyListener, stream, gain)
        }

    fun abandon(manager: AudioManager): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26AudioFocus.abandon(manager, platformRequest!!)
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(legacyListener)
        }

    @TargetApi(Build.VERSION_CODES.LOLLIPOP)
    private object Api21AudioAttributes {
        fun usage(attributes: Any?): Int? = (attributes as? AudioAttributes)?.usage
    }

    @TargetApi(Build.VERSION_CODES.O)
    private object Api26AudioFocus {
        fun build(
            gain: Int,
            attributes: Any?,
            listener: AudioManager.OnAudioFocusChangeListener,
            handler: Handler,
        ): AudioFocusRequest = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(requireNotNull(attributes as? AudioAttributes))
            .setOnAudioFocusChangeListener(listener, handler)
            .build()

        fun request(manager: AudioManager, request: Any): Int =
            manager.requestAudioFocus(request as AudioFocusRequest)

        fun abandon(manager: AudioManager, request: Any): Int =
            manager.abandonAudioFocusRequest(request as AudioFocusRequest)
    }

    internal companion object {
        // Numeric AudioAttributes.USAGE_* constants keep KitKat (API 19) verifier-clean.
        private const val USAGE_VOICE_COMMUNICATION = 2
        private const val USAGE_ALARM = 4
        private const val USAGE_NOTIFICATION = 5
        private const val USAGE_NOTIFICATION_RINGTONE = 6

        /** The stream Android 4.4–7.x derives from these usages for its own focus bookkeeping. */
        fun legacyStreamType(usage: Int?): Int = when (usage) {
            USAGE_VOICE_COMMUNICATION -> AudioManager.STREAM_VOICE_CALL
            USAGE_ALARM -> AudioManager.STREAM_ALARM
            USAGE_NOTIFICATION_RINGTONE -> AudioManager.STREAM_RING
            USAGE_NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_MUSIC
        }
    }
}
