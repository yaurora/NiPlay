package com.shilapi.niplay.ntda3

import android.os.SystemClock
import java.io.Closeable
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Coordinates ALSA capture handoff between vendor `IflytekSpeechClient` always-on voice wakeup
 * and CarPlay's `AudioRecord` (`telephony` calls and `speechrecognition` Siri) on NTDA3 P350 (`F60`).
 *
 * Firmware contract (live `NTDA3_P350` + P350 binary disassembly):
 * - `com.iflytek.cutefly.speechclient` keeps `/dev/snd/pcmC0D0c` and `/dev/snd/pcmC1D0c` open
 *   continuously at 44.1 kHz stereo via `libhsaerecord.so` (`CRecord::open`).
 * - `libtinyalsa.so` `pcm_open()` opens `/dev/snd/pcmC0D0c` (`O_RDWR`, blocking, no `O_NONBLOCK`)
 *   while `audio.primary.imx6.so` `in_read()` holds `adev->lock` (`0x3fc4`), deadlocking
 *   `FastMixer`/`AudioOut_2` `out_write()` (`0x38be`) and freezing all playback whenever an app
 *   opens `AudioRecord` while ALSA capture is occupied.
 * - `VoiceProxy.stopWakeRecord()` (`autosdk.jar` `05137c`) routes through `VoiceAdapter`
 *   (`PlatformHelper.IvwOff` `0c166c`) -> `IflytekSpeechClient` (`ay.b(9)` -> `dq.f` -> `eo.c` ->
 *   `fc.c` -> `dt.b(1)` -> `CRecord::stop` `msleep(200)` + `pcm_close`) without changing
 *   `SourceManager` audio source or `audioCard = 265`. If `IflytekSpeechClient` is mid-SR
 *   (`fc.c` `IvwType_Recognition` skip), `VoiceProxy.stopVR()` clears interaction first.
 * - `VoiceProxy.reStartWakeRecord()` (`050eb0`) sleeps `500 ms` inside `VoiceManageBinder` and
 *   is dispatched asynchronously only after all CarPlay `AudioRecord` uplinks have closed.
 */
internal open class HsaeMicrophoneGate(
    private val classLoader: ClassLoader,
    private val onDiagnostic: (String) -> Unit,
    private val voiceBinderPublished: () -> Boolean = { HsaeAutosdk.binderPublished(VOICE_BINDER) },
    private val readCaptureStatus: () -> String? = ::readPrimaryAlsaCaptureStatus,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
    customRunAsync: ((() -> Unit) -> Unit)? = null,
) : Closeable {

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = java.lang.Object()
    private val heldStreams = mutableSetOf<String>()
    private var wakeRecordStoppedByUs = false
    private var restoreGeneration = 0L
    private var restoreInFlight = false
    private var closed = false

    private val ownedExecutor: ExecutorService? = if (customRunAsync == null) {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "niplay-mic-gate").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val dispatchAsync: (() -> Unit) -> Unit = customRunAsync ?: { task ->
        try {
            ownedExecutor?.execute(task)
        } catch (_: RejectedExecutionException) {
            // Closed concurrently; caller handles fallback when needed.
        }
    }

    /**
     * Ensures ALSA primary capture (`/dev/snd/pcmC0D0c`) is free before CarPlay creates an
     * `AudioRecord`. Returns `false` if capture stays busy so the caller can skip uplink creation
     * without deadlocking `AudioFlinger` playback.
     */
    open fun acquire(streamKey: String): Boolean {
        var entryGen: Long
        val (alreadyHeld, alreadyStoppedByUs) = synchronized(lock) {
            if (!awaitRestoreSettledLocked(streamKey)) return false
            entryGen = ++restoreGeneration
            (streamKey in heldStreams) to (wakeRecordStoppedByUs && heldStreams.isNotEmpty())
        }
        if (alreadyHeld) return true
        if (alreadyStoppedByUs) {
            val status = readCaptureStatus()
            if (status == null || isAlsaCaptureClosed(status)) {
                val admitted = synchronized(lock) {
                    if (!closed && wakeRecordStoppedByUs && !restoreInFlight && restoreGeneration == entryGen) {
                        heldStreams.add(streamKey)
                        true
                    } else {
                        false
                    }
                }
                if (admitted) return true
                if (isClosed()) {
                    restoreIfClosedBeforeAdmit()
                    return false
                }
                synchronized(lock) {
                    if (!awaitRestoreSettledLocked(streamKey)) return false
                    entryGen = ++restoreGeneration
                }
            }
        }

        val initialStatus = readCaptureStatus()
        if (voiceBinderPublished()) {
            if (stopWakeRecord()) {
                synchronized(lock) { wakeRecordStoppedByUs = true }
            }
            val afterPrimaryWait = awaitAlsaCaptureClosed(PRIMARY_WAIT_MILLIS)
            if (!isClosed() && afterPrimaryWait != null && !isAlsaCaptureClosed(afterPrimaryWait)) {
                onDiagnostic(
                    "Microphone gate escalating stream=$streamKey: ALSA capture still busy " +
                        "(${summarizeAlsaStatus(afterPrimaryWait)}); calling stopVR + stopWakeRecord",
                )
                stopVr()
                if (stopWakeRecord()) {
                    synchronized(lock) { wakeRecordStoppedByUs = true }
                }
                awaitAlsaCaptureClosed(RETRY_WAIT_MILLIS)
            }
        }

        val finalStatus = readCaptureStatus()
        if (finalStatus != null && !isAlsaCaptureClosed(finalStatus)) {
            onDiagnostic(
                "Microphone gate blocked stream=$streamKey: ALSA capture busy " +
                    "(${summarizeAlsaStatus(finalStatus)}); skipping AudioRecord to protect AudioFlinger playback",
            )
            scheduleRestoreIfUnheld("acquire-blocked:$streamKey")
            return false
        }

        val admitted = synchronized(lock) {
            if (closed || restoreInFlight || restoreGeneration != entryGen) false else {
                heldStreams.add(streamKey)
                true
            }
        }
        if (!admitted) {
            if (isClosed()) {
                restoreIfClosedBeforeAdmit()
            } else {
                onDiagnostic(
                    "Microphone gate acquire raced with restore stream=$streamKey; " +
                        "skipping AudioRecord to protect AudioFlinger playback",
                )
                scheduleRestoreIfUnheld("acquire-raced:$streamKey")
            }
            return false
        }
        onDiagnostic(
            "Microphone gate acquired stream=$streamKey " +
                "capture=${finalStatus?.let(::summarizeAlsaStatus) ?: "unreadable"} " +
                "before=${initialStatus?.let(::summarizeAlsaStatus) ?: "unreadable"}",
        )
        return true
    }

    /** Marks [streamKey] released and asynchronously restores vendor wake record when refcount hits zero. */
    open fun release(streamKey: String) {
        val gen = synchronized(lock) {
            heldStreams.remove(streamKey)
            if (heldStreams.isNotEmpty() || !wakeRecordStoppedByUs) return
            wakeRecordStoppedByUs = false
            ++restoreGeneration
        }
        scheduleAsyncRestore(gen, "released:$streamKey")
    }

    override fun close() {
        val restoreGen = synchronized(lock) {
            if (closed) return
            closed = true
            heldStreams.clear()
            (lock as Object).notifyAll()
            if (wakeRecordStoppedByUs) {
                wakeRecordStoppedByUs = false
                ++restoreGeneration
            } else {
                null
            }
        }
        if (restoreGen != null) {
            scheduleAsyncRestore(restoreGen, "close")
        }
        ownedExecutor?.shutdown()
    }

    protected open fun stopWakeRecord(): Boolean = invokeVoiceProxyMethod(METHOD_STOP_WAKE_RECORD)

    protected open fun stopVr(): Boolean = invokeVoiceProxyMethod(METHOD_STOP_VR)

    protected open fun reStartWakeRecord(): Boolean = invokeVoiceProxyMethod(METHOD_RESTART_WAKE_RECORD)

    protected open fun isWakeUpStarted(): Boolean? = runCatching {
        val proxyClass = classLoader.loadClass(VOICE_PROXY_CLASS)
        val proxy = proxyClass.getMethod("getInstance").invoke(null) ?: return null
        proxyClass.getMethod(METHOD_IS_WAKE_UP_STARTED).invoke(proxy) as? Boolean
    }.getOrNull()

    private fun invokeVoiceProxyMethod(methodName: String): Boolean = runCatching {
        val proxyClass = classLoader.loadClass(VOICE_PROXY_CLASS)
        val proxy = proxyClass.getMethod("getInstance").invoke(null) ?: return false
        proxyClass.getMethod(methodName).invoke(proxy)
        true
    }.getOrElse { error ->
        onDiagnostic("VoiceProxy.$methodName failed: ${error.message ?: error.javaClass.simpleName}")
        false
    }

    private fun awaitAlsaCaptureClosed(timeoutMillis: Long): String? {
        val status = readCaptureStatus()
        if (status == null) {
            if (isWakeUpStarted() != false) sleepMillis(UNREADABLE_SETTLE_MILLIS)
            return null
        }
        if (isAlsaCaptureClosed(status)) return status
        val deadline = nowMillis() + timeoutMillis
        var latest = status
        while (nowMillis() < deadline) {
            if (isClosed()) return latest
            sleepMillis(POLL_MILLIS)
            latest = readCaptureStatus() ?: return null
            if (isAlsaCaptureClosed(latest)) return latest
        }
        return latest
    }

    private fun awaitRestoreSettledLocked(streamKey: String): Boolean {
        val waitDeadline = nowMillis() + RESTORE_WAIT_MILLIS
        while (restoreInFlight && !closed) {
            val remaining = waitDeadline - nowMillis()
            if (remaining <= 0L) break
            try {
                lock.wait(remaining)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (closed) return false
        if (restoreInFlight) {
            onDiagnostic(
                "Microphone gate aborted stream=$streamKey: wake-record restore still in flight",
            )
            return false
        }
        return true
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun scheduleRestoreIfUnheld(reason: String) {
        val gen = synchronized(lock) {
            if (heldStreams.isNotEmpty() || !wakeRecordStoppedByUs) return
            wakeRecordStoppedByUs = false
            ++restoreGeneration
        }
        if (isClosed()) {
            val ok = reStartWakeRecord()
            onDiagnostic("Microphone gate $reason: reStartWakeRecord=$ok")
            return
        }
        scheduleAsyncRestore(gen, reason)
    }

    private fun restoreIfClosedBeforeAdmit() {
        val shouldRestore = synchronized(lock) {
            val pending = wakeRecordStoppedByUs
            wakeRecordStoppedByUs = false
            pending
        }
        if (shouldRestore) {
            val ok = reStartWakeRecord()
            onDiagnostic("Microphone gate aborted on close: reStartWakeRecord=$ok")
        }
    }

    private fun scheduleAsyncRestore(generation: Long, reason: String) {
        dispatchAsync {
            val shouldRun = synchronized(lock) {
                if (restoreGeneration != generation || heldStreams.isNotEmpty()) {
                    false
                } else {
                    restoreInFlight = true
                    true
                }
            }
            if (!shouldRun) return@dispatchAsync
            val ok = try {
                reStartWakeRecord()
            } finally {
                synchronized(lock) {
                    restoreInFlight = false
                    lock.notifyAll()
                }
            }
            onDiagnostic("Microphone gate $reason: reStartWakeRecord=$ok")
        }
    }

    internal companion object {
        const val ALSA_PRIMARY_CAPTURE_STATUS_PATH = "/proc/asound/card0/pcm0c/sub0/status"
        const val VOICE_BINDER = "com.hsae.auto.IBINDER_VOICE_MANAGER"
        const val VOICE_PROXY_CLASS = "com.hsae.autosdk.voice.VoiceProxy"
        const val METHOD_STOP_WAKE_RECORD = "stopWakeRecord"
        const val METHOD_RESTART_WAKE_RECORD = "reStartWakeRecord"
        const val METHOD_IS_WAKE_UP_STARTED = "isWakeUpStarted"
        const val METHOD_STOP_VR = "stopVR"
        const val PRIMARY_WAIT_MILLIS = 800L
        const val RETRY_WAIT_MILLIS = 800L
        const val POLL_MILLIS = 50L
        const val UNREADABLE_SETTLE_MILLIS = 250L
        const val RESTORE_WAIT_MILLIS = 1_500L
        private const val MAX_SUMMARY_CHARS = 80

        /** Explicit allowlist of vendor methods this seam can ever call. */
        val TOUCHED_VENDOR_METHODS = setOf(
            METHOD_STOP_WAKE_RECORD,
            METHOD_RESTART_WAKE_RECORD,
            METHOD_IS_WAKE_UP_STARTED,
            METHOD_STOP_VR,
        )

        fun isAlsaCaptureClosed(status: String): Boolean =
            status.trim().equals("closed", ignoreCase = true)

        fun summarizeAlsaStatus(status: String): String {
            val trimmed = status.trim()
            if (trimmed.equals("closed", ignoreCase = true)) return "closed"
            val parts = mutableListOf<String>()
            var state: String? = null
            var ownerPid: String? = null
            for (line in trimmed.lineSequence()) {
                val sep = line.indexOf(':')
                if (sep <= 0) continue
                val key = line.substring(0, sep).trim()
                val value = line.substring(sep + 1).trim()
                when (key) {
                    "state" -> state = value
                    "owner_pid" -> ownerPid = value
                }
            }
            if (!state.isNullOrEmpty()) parts += "state=$state"
            if (!ownerPid.isNullOrEmpty()) parts += "owner_pid=$ownerPid"
            val summary = if (parts.isNotEmpty()) parts.joinToString(" ") else {
                trimmed.replace(Regex("\\s+"), " ")
            }
            return summary.take(MAX_SUMMARY_CHARS)
        }

        fun readPrimaryAlsaCaptureStatus(): String? = runCatching {
            val file = File(ALSA_PRIMARY_CAPTURE_STATUS_PATH)
            if (file.canRead()) file.readText() else null
        }.getOrNull()
    }
}
