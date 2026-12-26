package com.shilapi.niplay.ntda3

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.util.UUID

/**
 * Observes all four physical Nissan steering-wheel buttons from `AutoCore`'s main-buffer logcat
 * output (`HmiManager.inputEventEx`, `LogUtil.i` -> tag `NTDA 180411`) when `READ_LOGS` is granted.
 *
 * Firmware & KitKat `logcat` contract (P350 offline audit, F58):
 * - `AutoCore.apk` `HmiManager.inputEventEx` logs `Log.i("NTDA 180411", "HmiManager inputEventEx keyCode <k> action <a>")`
 *   before any key-specific skip/drop logic (physical `W_SEEK_UP=26`, `W_SEEK_DOWN=27`,
 *   `ANSWER_CALL=32`, `END_CALL=33`).
 * - P350 KitKat `/system/bin/logcat` does not support `-T` (`getopt` is `cdt:gsQf:r::n:v:b:B`,
 *   and `-t` implies `-d` and exits). Furthermore, P350 `liblog.so` `android_log_addFilterString`
 *   splits filterspecs on spaces (`" \t,"`), so `-s "NTDA 180411:I"` breaks into `"NTDA"` +
 *   `"180411:I"` and silently drops every line. Therefore this reader uses `*:I` and filters in
 *   process memory, synchronized past the ring-buffer backlog via a fresh unique [Log.i] token
 *   without ever invoking `logcat -c`.
 */
open class HsaeWheelKeyLogReader internal constructor(
    private val packageName: String,
    private val hasPermission: () -> Boolean,
    private val onDiagnostic: (String) -> Unit,
    private val isCarPlayActive: () -> Boolean,
    private val onWheelKey: (WheelKeyAction) -> Unit,
    private val emitSyncMarker: (String) -> Unit = { token -> Log.i(SYNC_TAG, token) },
    private val openLogStream: (List<String>) -> LogStream = ::openProcessLogStream,
    private val syncTokenFactory: () -> String = ::defaultSyncToken,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) : Closeable {

    constructor(
        context: Context,
        onDiagnostic: (String) -> Unit,
        isCarPlayActive: () -> Boolean,
        onWheelKey: (WheelKeyAction) -> Unit,
    ) : this(
        packageName = context.packageName,
        hasPermission = {
            context.checkCallingOrSelfPermission(Manifest.permission.READ_LOGS) ==
                PackageManager.PERMISSION_GRANTED
        },
        onDiagnostic = onDiagnostic,
        isCarPlayActive = isCarPlayActive,
        onWheelKey = onWheelKey,
    )

    internal interface LogStream : Closeable {
        val reader: BufferedReader
    }

    enum class WheelKeyAction {
        PREVIOUS_TRACK,
        NEXT_TRACK,
        SIRI,
        CALL_OR_VOICE_SHORT_PRESS,
        END_CALL,
    }

    internal data class ParsedInputEvent(val keyCode: Int, val action: Int)

    private val lock = Any()
    private val lastDispatchByAction = HashMap<WheelKeyAction, Long>()
    private var started = false
    @Volatile private var closed = false
    private var activeStream: LogStream? = null
    private var readerThread: Thread? = null

    @Volatile var isLive: Boolean = false
        private set

    /**
     * Starts streaming `main` logcat and dispatching live steering-wheel key events once synced
     * past any backlog. Returns `false` loudly when permission is absent or process launch fails.
     */
    open fun start(): Boolean {
        synchronized(lock) {
            if (closed || started) return started
            if (!hasPermission()) {
                onDiagnostic(
                    "Steering-wheel logcat keys disabled: READ_LOGS not granted " +
                        "(run once: adb shell pm grant $packageName android.permission.READ_LOGS, " +
                        "then restart NiPlay)",
                )
                return false
            }
            val syncToken = syncTokenFactory()
            val stream = try {
                emitSyncMarker(syncToken)
                openLogStream(LOGCAT_COMMAND)
            } catch (error: Throwable) {
                onDiagnostic(
                    "Steering-wheel logcat reader failed to start: " +
                        "${error.message ?: error.javaClass.simpleName}",
                )
                return false
            }
            started = true
            activeStream = stream
            val thread = Thread(
                { readLoop(stream, syncToken) },
                "niplay-wheel-logcat",
            ).apply {
                isDaemon = true
            }
            readerThread = thread
            thread.start()
            return true
        }
    }

    private fun readLoop(initialStream: LogStream, initialSyncToken: String) {
        com.shilapi.xcertplay.compat.ThreadPriorityPolicy.apply(
            com.shilapi.xcertplay.compat.ThreadPriorityPolicy.ThreadRole.BACKGROUND_IO,
        )
        var currentStream = initialStream
        var currentSyncToken = initialSyncToken
        var eofRestarts = 0
        try {
            while (!closed) {
                var synced = false
                var firstError: String? = null
                try {
                    val reader = currentStream.reader
                    while (!closed) {
                        val line = reader.readLine() ?: break
                        if (!synced) {
                            if (firstError == null && isOpenLogError(line)) {
                                firstError = line.trim()
                            }
                            if (isSyncMarkerLine(line, currentSyncToken)) {
                                synced = true
                                isLive = true
                                onDiagnostic("Steering-wheel logcat reader live (all 4 physical keys enabled)")
                            }
                            continue
                        }
                        val parsed = parseInputEventLine(line) ?: continue
                        val mapped = mapToAction(parsed.keyCode, parsed.action) ?: continue
                        if (!isCarPlayActive()) continue
                        if (!shouldDispatch(mapped)) continue
                        onWheelKey(mapped)
                    }
                } catch (error: IOException) {
                    if (!closed && firstError == null) {
                        firstError = error.message ?: error.javaClass.simpleName
                    }
                } catch (error: Throwable) {
                    if (!closed && firstError == null) {
                        firstError = error.message ?: error.javaClass.simpleName
                    }
                } finally {
                    isLive = false
                    runCatching { currentStream.close() }
                }
                if (closed) break
                if (!synced) {
                    onDiagnostic(
                        "Steering-wheel logcat reader stopped before sync (${firstError ?: "eof"}): " +
                            "if READ_LOGS was just granted, restart NiPlay so the log group takes effect",
                    )
                    break
                }
                if (eofRestarts >= MAX_EOF_RESTARTS) {
                    onDiagnostic("Steering-wheel logcat reader exited unexpectedly")
                    break
                }
                eofRestarts++
                onDiagnostic(
                    "Steering-wheel logcat reader hit ${firstError ?: "eof"}; " +
                        "restarting ($eofRestarts/$MAX_EOF_RESTARTS)",
                )
                try {
                    sleepMillis(EOF_RESTART_DELAY_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (closed) break
                val nextToken = syncTokenFactory()
                val nextStream = try {
                    emitSyncMarker(nextToken)
                    openLogStream(LOGCAT_COMMAND)
                } catch (error: Throwable) {
                    onDiagnostic(
                        "Steering-wheel logcat reader failed to restart: " +
                            "${error.message ?: error.javaClass.simpleName}",
                    )
                    break
                }
                val accepted = synchronized(lock) {
                    if (closed) {
                        false
                    } else {
                        activeStream = nextStream
                        true
                    }
                }
                if (!accepted) {
                    runCatching { nextStream.close() }
                    break
                }
                currentStream = nextStream
                currentSyncToken = nextToken
            }
        } finally {
            isLive = false
            synchronized(lock) {
                if (activeStream === currentStream) activeStream = null
                if (readerThread === Thread.currentThread()) readerThread = null
            }
        }
    }

    private fun shouldDispatch(action: WheelKeyAction): Boolean {
        val now = nowMillis()
        synchronized(lastDispatchByAction) {
            val prev = lastDispatchByAction[action]
            if (prev != null && now - prev < DEBOUNCE_MILLIS) return false
            lastDispatchByAction[action] = now
            return true
        }
    }

    override fun close() {
        val streamToClose: LogStream?
        val threadToInterrupt: Thread?
        synchronized(lock) {
            if (closed) return
            closed = true
            isLive = false
            streamToClose = activeStream
            activeStream = null
            threadToInterrupt = readerThread
            readerThread = null
        }
        runCatching { streamToClose?.close() }
        threadToInterrupt?.interrupt()
    }

    internal companion object {
        const val SYNC_TAG = "NiPlayWheelSync"
        const val DEBOUNCE_MILLIS = 500L
        const val MAX_EOF_RESTARTS = 3
        const val EOF_RESTART_DELAY_MILLIS = 1_000L

        const val KEY_W_SEEK_UP = 26
        const val KEY_W_SEEK_DOWN = 27
        const val KEY_ANSWER_CALL = 32
        const val KEY_END_CALL = 33

        const val ACTION_SHORT_UP = 1
        const val ACTION_LONG_UP = 2
        const val ACTION_LONG_DOWN = 3
        const val ACTION_SHORT_DOWN = 4

        // `art:S` has no spaces (safe for P350 liblog.so filterspec splitting) and drops
        // continuous W/art & I/art spam (~150 lines/s from IflytekSpeechClient) before the pipe.
        val LOGCAT_COMMAND: List<String> = listOf(
            "/system/bin/logcat",
            "-b",
            "main",
            "-v",
            "tag",
            "*:I",
            "art:S",
            "xcertplay-usb:S",
            "DiPlay-AudioStats:S",
            "DiPlay-VideoStats:S",
            "NiPlay:S",
            "dalvikvm:S",
        )

        private val INPUT_EVENT_REGEX = Regex(
            """^I/(?:NTDA 180411\s*:\s*HmiManager|HmiManager\s*:)\s+inputEventEx keyCode (\d+) action (\d+)\s*$""",
        )

        private fun defaultSyncToken(): String = "NIPLAY_WHEEL_SYNC_${UUID.randomUUID()}"

        internal fun isSyncMarkerLine(line: String, syncToken: String): Boolean =
            line.contains(syncToken)

        internal fun isOpenLogError(line: String): Boolean =
            line.contains("Unable to open log device", ignoreCase = true) ||
                line.contains("Permission denied", ignoreCase = true)

        internal fun parseInputEventLine(line: String): ParsedInputEvent? {
            if (!line.contains("inputEventEx keyCode ")) return null
            val match = INPUT_EVENT_REGEX.matchEntire(line.trimEnd()) ?: return null
            val keyCode = match.groupValues[1].toIntOrNull() ?: return null
            val action = match.groupValues[2].toIntOrNull() ?: return null
            return ParsedInputEvent(keyCode, action)
        }

        internal fun mapToAction(keyCode: Int, action: Int): WheelKeyAction? = when {
            keyCode == KEY_W_SEEK_UP && action == ACTION_SHORT_UP -> WheelKeyAction.PREVIOUS_TRACK
            keyCode == KEY_W_SEEK_DOWN && action == ACTION_SHORT_UP -> WheelKeyAction.NEXT_TRACK
            keyCode == KEY_ANSWER_CALL && action == ACTION_LONG_DOWN -> WheelKeyAction.SIRI
            keyCode == KEY_ANSWER_CALL && action == ACTION_SHORT_UP -> WheelKeyAction.CALL_OR_VOICE_SHORT_PRESS
            keyCode == KEY_END_CALL && action == ACTION_SHORT_UP -> WheelKeyAction.END_CALL
            else -> null
        }

        private fun openProcessLogStream(command: List<String>): LogStream {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            runCatching { process.outputStream.close() }
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            return object : LogStream {
                override val reader: BufferedReader = reader
                override fun close() {
                    runCatching { process.destroy() }
                    runCatching { reader.close() }
                }
            }
        }
    }
}
