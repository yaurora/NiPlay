package com.shilapi.niplay.ntda3

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import android.view.Surface

/** Receives frames drawn by the repository's external map-host sample onto a shared Surface. */
internal class ExternalMapClient(
    private val activity: Activity,
    private val onVisibility: (Boolean) -> Unit,
    private val onFirstFrame: (SurfaceTexture, Long) -> Unit,
    private val reconnectScheduler: (Long, () -> Unit) -> Unit = { delay, action ->
        Handler(Looper.getMainLooper()).postDelayed(action, delay)
    },
) {
    private val state = ExternalMapPanelState()
    private var service: Messenger? = null
    private var replies: Messenger? = null
    private var connection: ServiceConnection? = null
    private var bound = false
    private var surfaceTexture: SurfaceTexture? = null
    private var surfaceTextureHandedOff = false
    private var surface: Surface? = null
    private var visible = false
    private var reconnectAttempts = 0
    private var reconnectScheduled = false

    fun start() {
        if (bound) return
        val generation = state.onStart()
        publishVisibility()
        val intent = Intent(ACTION).setPackage(MAP_HOST_PACKAGE)
        // Check availability before allocating binder/Surface/GPU resources when map host is absent.
        // Stock API 19 can return null here; Kotlin sees a platform type, so guard it.
        val available = activity.packageManager.queryIntentServices(intent, 0)?.isNotEmpty() == true
        if (!available) return
        replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (state.isCurrent(generation)) {
                when (message.what) {
                    MSG_ATTACHED -> state.onAttached(generation)
                    MSG_FRAME -> onFrame(generation, message.data.getLong(KEY_FRAME_TIME_NANOS))
                    MSG_ERROR -> reconnect()
                }
            }
            true
        })
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (!state.isCurrent(generation)) return
                service = Messenger(binder)
                attach(generation)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (!state.isCurrent(generation)) return
                reconnect()
            }
        }
        if (surface == null) {
            val texture = runCatching { SurfaceTexture(0) }.getOrNull() ?: return
            surfaceTexture = texture
            surface = Surface(texture)
        }
        bound = runCatching {
            activity.bindService(intent, connection!!, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
    }

    private fun attach(generation: Long) {
        val target = service ?: return
        val sharedSurface = surface ?: return
        state.onAttachStarted(generation, System.nanoTime())
        send(target, MSG_ATTACH, Bundle().apply { putParcelable(KEY_SURFACE, sharedSurface) })
    }

    private fun onFrame(generation: Long, senderNanos: Long) {
        val timing = state.onFrame(generation, senderNanos, System.nanoTime()) ?: return
        Log.d(TAG, "External map frame transportMs=${timing.transportLatencyMillis}")
        if (timing.firstFrameLatencyMillis != null) {
            reconnectAttempts = 0
            surfaceTexture?.let {
                surfaceTextureHandedOff = true
                onFirstFrame(it, timing.firstFrameLatencyMillis)
            }
        }
        publishVisibility()
    }

    private fun reconnect() {
        if (reconnectScheduled) return
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            disconnect()
            return
        }
        reconnectAttempts++
        reconnectScheduled = true
        val generation = disconnect()
        reconnectScheduler(reconnectAttempts * 1_000L) {
            reconnectScheduled = false
            if (state.isCurrent(generation)) start()
        }
    }

    private fun disconnect(): Long {
        val generation = state.onDisconnected()
        service = null
        val oldConnection = connection
        connection = null
        replies = null
        val wasBound = bound
        bound = false
        if (wasBound && oldConnection != null) {
            runCatching { activity.unbindService(oldConnection) }
        }
        publishVisibility()
        return generation
    }

    private fun publishVisibility() {
        if (visible == state.visible) return
        visible = state.visible
        onVisibility(visible)
    }

    fun stop() {
        service?.let { send(it, MSG_DETACH, Bundle(), reconnectOnFailure = false) }
        disconnect()
        reconnectAttempts = 0
        reconnectScheduled = false
        surface?.release()
        surface = null
        if (!surfaceTextureHandedOff) surfaceTexture?.release()
        surfaceTexture = null
        surfaceTextureHandedOff = false
    }

    private fun send(target: Messenger, what: Int, data: Bundle, reconnectOnFailure: Boolean = true) {
        val reply = replies ?: return
        try {
            target.send(Message.obtain(null, what).apply {
                this.data = data
                replyTo = reply
            })
        } catch (_: RemoteException) {
            if (reconnectOnFailure) reconnect()
        }
    }

    internal companion object {
        const val ACTION = "com.niplay.maphost.action.STREAM_MAP"
        const val MAP_HOST_PACKAGE = "com.diplay.maphost"
        const val MSG_ATTACH = 1
        const val MSG_DETACH = 2
        const val MSG_ATTACHED = 101
        const val MSG_FRAME = 102
        const val MSG_ERROR = 199
        const val KEY_SURFACE = "surface"
        const val KEY_FRAME_TIME_NANOS = "frameTimeNanos"
        private const val TAG = "DiPlay-ExternalMap"
        private const val MAX_RECONNECT_ATTEMPTS = 3
    }
}
