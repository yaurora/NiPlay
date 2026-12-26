package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.PipedReader
import java.io.PipedWriter
import java.io.StringReader
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HsaeWheelKeyLogReaderTest {

    @Test
    fun logcatCommandUsesKitKatCompatibleFlagsWithoutSpacesOrClear() {
        assertEquals(
            listOf(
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
            ),
            HsaeWheelKeyLogReader.LOGCAT_COMMAND,
        )
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("art:S"))
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("xcertplay-usb:S"))
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("DiPlay-AudioStats:S"))
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("DiPlay-VideoStats:S"))
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("NiPlay:S"))
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("dalvikvm:S"))
        assertFalse(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("-T"))
        assertFalse(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("-c"))
        assertFalse(HsaeWheelKeyLogReader.LOGCAT_COMMAND.contains("-s"))
        assertTrue(HsaeWheelKeyLogReader.LOGCAT_COMMAND.none { it.contains(' ') })
    }

    @Test
    fun missingPermissionReportsPmGrantGuidanceWithoutOpeningLogcat() {
        val diagnostics = mutableListOf<String>()
        var openCalls = 0
        val reader = HsaeWheelKeyLogReader(
            packageName = "com.shilapi.niplay.ntda3",
            hasPermission = { false },
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { true },
            onWheelKey = {},
            openLogStream = {
                openCalls++
                error("should not open log stream")
            },
        )

        assertFalse(reader.start())
        assertFalse(reader.isLive)
        assertEquals(0, openCalls)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single().contains("READ_LOGS"))
        assertTrue(diagnostics.single().contains("adb shell pm grant com.shilapi.niplay.ntda3 android.permission.READ_LOGS"))
    }

    @Test
    fun skipsBacklogBeforeSyncMarkerThenDispatchesAllFourPhysicalButtons() {
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        val dispatched = Collections.synchronizedList(mutableListOf<HsaeWheelKeyLogReader.WheelKeyAction>())
        val done = CountDownLatch(1)
        val syncToken = "NIPLAY_WHEEL_SYNC_TEST_1"

        val lines = listOf(
            // Pre-start ring-buffer backlog must be ignored completely.
            "I/NTDA 180411: HmiManager inputEventEx keyCode 26 action 1",
            "I/NTDA 180411: HmiManager inputEventEx keyCode 33 action 1",
            // Sync marker emitted at start().
            "I/${HsaeWheelKeyLogReader.SYNC_TAG}: $syncToken",
            // Spoofed/ignored lines must not trigger.
            "I/EvilApp: HmiManager inputEventEx keyCode 33 action 1",
            "I/NTDA 180411: HmiManager inputEventEx keyCode 26 action 4", // SHORT_DOWN ignored
            "I/NTDA 180411: HmiManager inputEventEx keyCode 27 action 2", // LONG_UP ignored
            "I/NTDA 180411: HmiManager inputEventEx keyCode 19 action 1", // POWER ignored
            // Valid live physical steering-wheel buttons.
            "I/NTDA 180411: HmiManager inputEventEx keyCode 26 action 1", // W_SEEK_UP SHORT_UP -> PREVIOUS_TRACK
            "I/NTDA 180411: HmiManager inputEventEx keyCode 27 action 1", // W_SEEK_DOWN SHORT_UP -> NEXT_TRACK
            "I/NTDA 180411: HmiManager inputEventEx keyCode 32 action 3", // ANSWER_CALL LONG_DOWN -> SIRI
            "I/NTDA 180411: HmiManager inputEventEx keyCode 32 action 1", // ANSWER_CALL SHORT_UP -> CALL_OR_VOICE_SHORT_PRESS
            "I/HmiManager: inputEventEx keyCode 33 action 1", // non-aggregated END_CALL SHORT_UP -> END_CALL
        ).joinToString("\n")

        var streamClosed = false
        var now = 1_000L
        val reader = HsaeWheelKeyLogReader(
            packageName = "com.shilapi.niplay.ntda3",
            hasPermission = { true },
            onDiagnostic = diagnostics::add,
            isCarPlayActive = { true },
            onWheelKey = { action ->
                dispatched.add(action)
                if (dispatched.size == 5) done.countDown()
            },
            emitSyncMarker = {},
            openLogStream = {
                object : HsaeWheelKeyLogReader.LogStream {
                    override val reader: BufferedReader = BufferedReader(StringReader(lines))
                    override fun close() {
                        streamClosed = true
                    }
                }
            },
            syncTokenFactory = { syncToken },
            nowMillis = {
                now += 1_000L
                now
            },
        )

        assertTrue(reader.start())
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                HsaeWheelKeyLogReader.WheelKeyAction.PREVIOUS_TRACK,
                HsaeWheelKeyLogReader.WheelKeyAction.NEXT_TRACK,
                HsaeWheelKeyLogReader.WheelKeyAction.SIRI,
                HsaeWheelKeyLogReader.WheelKeyAction.CALL_OR_VOICE_SHORT_PRESS,
                HsaeWheelKeyLogReader.WheelKeyAction.END_CALL,
            ),
            dispatched,
        )
        assertTrue(diagnostics.any { it.contains("all 4 physical keys enabled") })

        reader.close()
        assertTrue(streamClosed)
        assertFalse(reader.isLive)
    }

    @Test
    fun dropsEventsWhenCarPlayIsInactiveAndDebouncesPerAction() {
        val pipeOut = PipedWriter()
        val pipeIn = PipedReader(pipeOut)
        val dispatched = Collections.synchronizedList(mutableListOf<HsaeWheelKeyLogReader.WheelKeyAction>())
        val liveLatch = CountDownLatch(1)
        val thirdEventLatch = CountDownLatch(1)

        var active = false
        var now = 10_000L
        val reader = HsaeWheelKeyLogReader(
            packageName = "com.shilapi.niplay.ntda3",
            hasPermission = { true },
            onDiagnostic = { msg -> if (msg.contains("reader live")) liveLatch.countDown() },
            isCarPlayActive = { active },
            onWheelKey = { action ->
                dispatched.add(action)
                if (action == HsaeWheelKeyLogReader.WheelKeyAction.PREVIOUS_TRACK && dispatched.size >= 2) {
                    thirdEventLatch.countDown()
                }
            },
            emitSyncMarker = {},
            openLogStream = {
                object : HsaeWheelKeyLogReader.LogStream {
                    override val reader: BufferedReader = BufferedReader(pipeIn)
                    override fun close() {
                        runCatching { pipeOut.close() }
                        runCatching { reader.close() }
                    }
                }
            },
            syncTokenFactory = { "TOKEN_XYZ" },
            nowMillis = { now },
        )

        assertTrue(reader.start())
        pipeOut.write("I/${HsaeWheelKeyLogReader.SYNC_TAG}: TOKEN_XYZ\n")
        pipeOut.flush()
        assertTrue(liveLatch.await(2, TimeUnit.SECONDS))

        // Inactive CarPlay drops key.
        pipeOut.write("I/NTDA 180411: HmiManager inputEventEx keyCode 27 action 1\n")
        pipeOut.flush()

        // Active CarPlay accepts NEXT_TRACK, drops duplicate inside 500ms, accepts distinct action.
        active = true
        now = 20_000L
        pipeOut.write("I/NTDA 180411: HmiManager inputEventEx keyCode 27 action 1\n")
        pipeOut.flush()
        now = 20_200L
        pipeOut.write("I/NTDA 180411: HmiManager inputEventEx keyCode 27 action 1\n")
        pipeOut.flush()
        now = 20_250L
        pipeOut.write("I/NTDA 180411: HmiManager inputEventEx keyCode 26 action 1\n")
        pipeOut.flush()

        assertTrue(thirdEventLatch.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                HsaeWheelKeyLogReader.WheelKeyAction.NEXT_TRACK,
                HsaeWheelKeyLogReader.WheelKeyAction.PREVIOUS_TRACK,
            ),
            dispatched,
        )

        reader.close()
    }

    @Test
    fun permissionDeniedBeforeSyncReportsRestartGuidance() {
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val reader = HsaeWheelKeyLogReader(
            packageName = "com.shilapi.niplay.ntda3",
            hasPermission = { true },
            onDiagnostic = { msg ->
                diagnostics.add(msg)
                if (msg.contains("stopped before sync")) exitLatch.countDown()
            },
            isCarPlayActive = { true },
            onWheelKey = {},
            emitSyncMarker = {},
            openLogStream = {
                object : HsaeWheelKeyLogReader.LogStream {
                    override val reader: BufferedReader = BufferedReader(
                        StringReader("Unable to open log device '/dev/log/main': Permission denied\n"),
                    )
                    override fun close() {}
                }
            },
        )

        assertTrue(reader.start())
        assertTrue(exitLatch.await(2, TimeUnit.SECONDS))
        assertFalse(reader.isLive)
        val msg = diagnostics.first { it.contains("stopped before sync") }
        assertTrue(msg.contains("Permission denied"))
        assertTrue(msg.contains("restart NiPlay"))
        reader.close()
    }

    @Test
    fun parseInputEventLineRejectsUnrelatedAndMalformedLines() {
        assertNull(HsaeWheelKeyLogReader.parseInputEventLine("D/NTDA 180411: HmiManager inputEventEx keyCode 26 action 1"))
        assertNull(HsaeWheelKeyLogReader.parseInputEventLine("I/EvilTag: HmiManager inputEventEx keyCode 33 action 1"))
        assertEquals(
            HsaeWheelKeyLogReader.ParsedInputEvent(32, 3),
            HsaeWheelKeyLogReader.parseInputEventLine("I/NTDA 180411: HmiManager inputEventEx keyCode 32 action 3"),
        )
        assertEquals(
            HsaeWheelKeyLogReader.ParsedInputEvent(33, 1),
            HsaeWheelKeyLogReader.parseInputEventLine("I/HmiManager: inputEventEx keyCode 33 action 1"),
        )
    }

    @Test
    fun restartsUpToMaxEofRestartsAfterUnexpectedEofOnceSyncedAndStopsAtCap() {
        val openCount = AtomicInteger(0)
        val tokenCounter = AtomicInteger(0)
        val delays = Collections.synchronizedList(mutableListOf<Long>())
        val dispatched = Collections.synchronizedList(mutableListOf<HsaeWheelKeyLogReader.WheelKeyAction>())
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        val exitedLatch = CountDownLatch(1)
        var now = 1_000L

        val reader = HsaeWheelKeyLogReader(
            packageName = "com.shilapi.niplay.ntda3",
            hasPermission = { true },
            onDiagnostic = { msg ->
                diagnostics += msg
                if (msg.contains("exited unexpectedly")) exitedLatch.countDown()
            },
            isCarPlayActive = { true },
            onWheelKey = { dispatched += it },
            emitSyncMarker = {},
            openLogStream = {
                val attempt = openCount.incrementAndGet()
                val token = "TOKEN_$attempt"
                val content = buildString {
                    append("I/${HsaeWheelKeyLogReader.SYNC_TAG}: $token\n")
                    append("I/NTDA 180411: HmiManager inputEventEx keyCode 26 action 1\n")
                }
                object : HsaeWheelKeyLogReader.LogStream {
                    override val reader: BufferedReader = BufferedReader(StringReader(content))
                    override fun close() {}
                }
            },
            syncTokenFactory = { "TOKEN_${tokenCounter.incrementAndGet()}" },
            nowMillis = {
                now += 1_000L
                now
            },
            sleepMillis = { delays += it },
        )

        assertTrue(reader.start())
        assertTrue(exitedLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1 + HsaeWheelKeyLogReader.MAX_EOF_RESTARTS, openCount.get())
        assertEquals(
            List(HsaeWheelKeyLogReader.MAX_EOF_RESTARTS) { HsaeWheelKeyLogReader.EOF_RESTART_DELAY_MILLIS },
            delays,
        )
        assertEquals(1 + HsaeWheelKeyLogReader.MAX_EOF_RESTARTS, dispatched.size)
        reader.close()
    }
}
