package com.shilapi.niplay.ntda3

import android.os.SystemClock
import com.shilapi.xcertplay.transport.VehicleGear
import com.shilapi.xcertplay.transport.VehicleSpeedReading
import com.shilapi.xcertplay.transport.VehicleSpeedSample
import com.shilapi.xcertplay.transport.VehicleSpeedSource
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Samples un-gated polled HSAE vehicle signals into iAP2 `$PASCD` speed samples on an
 * API-19-safe single-thread daemon scheduler without touching main/iAP2 threads.
 */
internal class Ntda3VehicleSpeedSource(
    private val vehicleSignalsProvider: () -> VehicleSignals?,
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
) : VehicleSpeedSource {
    private val lock = Any()
    private val samples = ArrayList<VehicleSpeedSample>(MAX_BUFFERED_SAMPLES)
    private var executor: ScheduledExecutorService? = null
    private var future: ScheduledFuture<*>? = null
    private var lastGear: VehicleGear = VehicleGear.NEUTRAL
    private var missingReason: String? = "waiting for vehicle speed sample"

    override fun start() {
        synchronized(lock) {
            if (executor != null) return
            val created = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "ntda3-vehicle-speed").apply { isDaemon = true }
            }
            executor = created
            future = created.scheduleAtFixedRate(
                { sampleOnce() },
                0L,
                SAMPLE_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    override fun stop() {
        val scheduledFuture: ScheduledFuture<*>?
        val exec: ScheduledExecutorService?
        synchronized(lock) {
            scheduledFuture = future
            future = null
            exec = executor
            executor = null
            samples.clear()
        }
        scheduledFuture?.cancel(false)
        exec?.shutdownNow()
    }

    internal fun sampleOnce() {
        val signals = runCatching { vehicleSignalsProvider() }.getOrNull()
        val now = elapsedRealtimeMillis()
        synchronized(lock) {
            if (signals == null) {
                missingReason = "no vehicle signals yet"
                return
            }
            val speedKmh = signals.speedKmh
            if (speedKmh == null || speedKmh < 0) {
                missingReason = "65H.AUTO_SPEED unavailable (speedKmh=${speedKmh ?: "null"})"
                return
            }
            missingReason = null
            lastGear = inferVehicleGear(signals, speedKmh)
            if (samples.size >= MAX_BUFFERED_SAMPLES) {
                samples.removeAt(0)
            }
            samples.add(
                VehicleSpeedSample(
                    elapsedMillis = now,
                    metersPerSecond = speedKmh / KMH_PER_MPS,
                ),
            )
        }
    }

    override fun drain(): VehicleSpeedReading? = synchronized(lock) {
        if (samples.isEmpty()) return null
        val snapshot = ArrayList(samples)
        samples.clear()
        VehicleSpeedReading(lastGear, snapshot)
    }

    override fun status(): String? = synchronized(lock) {
        if (samples.isEmpty()) missingReason else null
    }

    companion object {
        internal const val SAMPLE_INTERVAL_MILLIS = 500L
        internal const val MAX_BUFFERED_SAMPLES = 20
        private const val KMH_PER_MPS = 3.6

        /**
         * Infers CarPlay gear purely from un-gated P350 signals (P350 AutoCore does not broadcast
         * the gated `Gear` callback).
         */
        internal fun inferVehicleGear(
            signals: VehicleSignals,
            speedKmh: Int = signals.speedKmh ?: 0,
        ): VehicleGear = when {
            signals.reverseBinderState == true || (signals.reverseState ?: 0) > 0 -> VehicleGear.REVERSE
            ((signals.handbrakeState ?: 0) > 0 || (signals.parkState ?: 0) > 0) && speedKmh == 0 ->
                VehicleGear.PARK
            speedKmh > 0 -> VehicleGear.DRIVE
            else -> VehicleGear.NEUTRAL
        }
    }
}
