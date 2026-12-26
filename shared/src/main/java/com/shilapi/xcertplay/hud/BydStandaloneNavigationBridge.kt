package com.shilapi.xcertplay.hud

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.concurrent.DiPlayExecutors
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.util.concurrent.TimeUnit

internal object BydStandaloneNavigationBridge {
    private val lock = Any()
    private val route = BydHudRouteState()
    private var appContext: Context? = null
    private var output: BydStandaloneHudOutput? = null
    private var started = false

    fun initialize(context: Context) = synchronized(lock) {
        appContext = context.applicationContext
        if (output == null) output = BydStandaloneHudOutput.create(context)
        if (output != null && !started) {
            started = true
            DiPlayExecutors.scheduled.scheduleWithFixedDelay(::tick, 0, 250, TimeUnit.MILLISECONDS)
        }
    }

    fun onFrame(frame: Iap2Frame) = synchronized(lock) {
        route.accept(frame.messageId, frame.payload)
        Unit
    }

    fun clear() = synchronized(lock) {
        route.clear() // A keepalive must never resurrect ended guidance.
        output?.clear()
        Unit
    }

    private fun tick() = synchronized(lock) {
        if (BydStandaloneHudOutput.syntheticHold) return@synchronized
        try {
            val frame = if (appContext?.let(BydOutputSettings::enabled) == true)
                route.currentApple()?.let(BydClusterFrame::from) else null
            val line = appContext?.takeIf(BydOutputSettings::hudSong)
                ?.let { BydClusterSong.current() }?.takeIf { it.playing }?.line
            // Directions own the shared row. Text-only mode clears previous maneuver records first.
            when {
                frame != null -> output?.update(frame.icon, frame.roundaboutExit, frame.distanceMeters, frame.road)
                line != null -> output?.showText(line)
                else -> output?.clear()
            }
        } catch (error: Exception) {
            Log.w("DiPlay-Standalone", "HUD update/cleanup will retry", error)
        }
    }
}
