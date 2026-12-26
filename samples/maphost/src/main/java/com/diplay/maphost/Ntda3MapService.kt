package com.diplay.maphost

import android.annotation.TargetApi
import android.app.Service
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.view.Surface

/** API-19 map producer: draws sample navigation frames onto NiPlay's cross-process Surface. */
class Ntda3MapService : Service() {
    private var drawer: MapDrawer? = null
    private var activeClient: Messenger? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            MSG_ATTACH -> attach(message)
            MSG_DETACH -> detach(message)
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onUnbind(intent: Intent): Boolean {
        stopDrawer()
        return false
    }

    override fun onDestroy() {
        stopDrawer()
        super.onDestroy()
    }

    private fun attach(message: Message) {
        val client = message.replyTo ?: return
        @Suppress("DEPRECATION") val surface = message.data.getParcelable<Surface>(KEY_SURFACE)
        if (!isAuthorizedCaller(message)) {
            surface?.release()
            send(client, MSG_ERROR, System.nanoTime())
            return
        }
        if (surface == null) {
            send(client, MSG_ERROR, System.nanoTime())
            return
        }
        stopDrawer()
        if (!send(client, MSG_ATTACHED, System.nanoTime())) {
            surface.release()
            return
        }
        activeClient = client
        drawer = MapDrawer(surface, client).also { it.start() }
    }

    private fun detach(message: Message) {
        if (!isAuthorizedCaller(message)) return
        val current = activeClient
        if (current != null && message.replyTo != null && message.replyTo != current) return
        stopDrawer()
    }

    private fun isAuthorizedCaller(message: Message): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return true
        val uid = Api21MessageUid.sendingUid(message)
        if (uid <= 0) return true
        val packages = packageManager.getPackagesForUid(uid) ?: return false
        return packages.any { it in ALLOWED_CALLERS || it == packageName }
    }

    private fun stopDrawer() {
        val existing = drawer
        drawer = null
        activeClient = null
        if (existing != null) {
            existing.running = false
            existing.interrupt()
            try {
                existing.join(DRAWER_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.LOLLIPOP)
    private object Api21MessageUid {
        fun sendingUid(message: Message): Int = message.sendingUid
    }

    private class MapDrawer(
        private val surface: Surface,
        private val client: Messenger,
    ) : Thread("diplay-sample-map") {
        @Volatile var running = true
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun run() {
            try {
                while (running) {
                    val canvas = surface.lockCanvas(null) ?: throw IllegalStateException("Map surface is unavailable")
                    try {
                        drawMap(canvas)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                    if (!running) break
                    if (!send(client, MSG_FRAME, System.nanoTime())) break
                    try {
                        sleep(100)
                    } catch (_: InterruptedException) {
                        if (!running) break
                    }
                }
            } catch (_: Throwable) {
                if (running) send(client, MSG_ERROR, System.nanoTime())
            } finally {
                running = false
                surface.release()
            }
        }

        private fun drawMap(canvas: Canvas) {
            val width = canvas.width.toFloat()
            val height = canvas.height.toFloat()
            canvas.drawColor(Color.rgb(20, 30, 38))
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.rgb(42, 58, 66)
            for (index in 1 until 8) {
                val x = width * index / 8
                canvas.drawLine(x, 0f, x, height, paint)
            }
            for (index in 1 until 6) {
                val y = height * index / 6
                canvas.drawLine(0f, y, width, y, paint)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = width.coerceAtMost(height) * 0.07f
            paint.color = Color.rgb(65, 105, 225)
            val path = android.graphics.Path().apply {
                moveTo(width * 0.10f, height * 0.85f)
                lineTo(width * 0.36f, height * 0.62f)
                lineTo(width * 0.50f, height * 0.66f)
                lineTo(width * 0.68f, height * 0.35f)
                lineTo(width * 0.88f, height * 0.20f)
            }
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            val progress = (System.nanoTime() / 1_000_000_000.0 % 1.0).toFloat()
            canvas.drawCircle(width * (0.15f + progress * 0.65f), height * 0.58f,
                width.coerceAtMost(height) * 0.035f, paint)
            paint.color = Color.rgb(10, 132, 255)
            canvas.drawCircle(width * 0.50f, height * 0.58f, width.coerceAtMost(height) * 0.025f, paint)
        }
    }

    private companion object {
        const val MSG_ATTACH = 1
        const val MSG_DETACH = 2
        const val MSG_ATTACHED = 101
        const val MSG_FRAME = 102
        const val MSG_ERROR = 199
        const val KEY_SURFACE = "surface"
        const val KEY_FRAME_TIME_NANOS = "frameTimeNanos"
        const val DRAWER_JOIN_TIMEOUT_MS = 1_000L
        val ALLOWED_CALLERS = setOf(
            "com.shilapi.niplay.ntda3",
            "com.shihab.diplay",
            "com.shihab.diplay.hudtest",
        )

        fun send(client: Messenger, what: Int, timestamp: Long): Boolean = try {
            client.send(Message.obtain(null, what).apply {
                data = Bundle().apply { putLong(KEY_FRAME_TIME_NANOS, timestamp) }
            })
            true
        } catch (_: RemoteException) {
            false
        }
    }
}
