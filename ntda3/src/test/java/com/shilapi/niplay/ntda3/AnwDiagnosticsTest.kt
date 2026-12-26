package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/**
 * The ANW evidence lines are the only ANW text allowed into logcat, so their shape is pinned here:
 * a fixed, reviewed field set with no identifiers, payloads or vendor messages, and an explicit
 * "missing" wherever the firmware reports nothing.
 */
@RunWith(RobolectricTestRunner::class)
class AnwDiagnosticsTest {

    @Test
    fun callbackLineNamesTheChannelTheFirmwareDoesNotReportAsMissing() {
        assertEquals(
            "anw event=callback-first family=Socket index=2 channel=missing bytes=210 elapsedMs=553",
            AnwDiagnostics.firstFrame(AnwTransportFamily.SOCKET, index = 2, bytes = 210, elapsedMs = 553),
        )
    }

    @Test
    fun droppedFrameLineNamesTheArmedIndexWithoutInventingAnUnarmedCase() {
        assertEquals(
            "anw event=callback-dropped family=SPP index=7 activeIndex=2 reason=wrong-index",
            AnwDiagnostics.droppedFrame(AnwTransportFamily.SPP, index = 7, activeIndex = 2),
        )
    }

    @Test
    fun registrationAndCleanupLinesCarryTimingAndOutcomeOnly() {
        assertEquals(
            "anw event=registry family=Socket action=register elapsedMs=120",
            AnwDiagnostics.registry(AnwTransportFamily.SOCKET, AnwRegistryAction.REGISTER, 120L),
        )
        assertEquals(
            "anw event=registry family=SPP action=unregister elapsedMs=4210 errorClass=IllegalStateException",
            AnwDiagnostics.registry(AnwTransportFamily.SPP, AnwRegistryAction.UNREGISTER, 4_210L,
                IllegalStateException("74:29:59:A5:23:48 password=hunter2")),
        )
        assertEquals(
            "anw event=cleanup family=SPP index=3 elapsedMs=4300",
            AnwDiagnostics.cleanup(AnwTransportFamily.SPP, index = 3, elapsedMs = 4_300L),
        )
        assertEquals(
            "anw event=cleanup family=Socket index=2 elapsedMs=4300 errorClass=IOException",
            AnwDiagnostics.cleanup(AnwTransportFamily.SOCKET, index = 2, elapsedMs = 4_300L,
                java.io.IOException("ssid=CarAP passphrase=s3cret")),
        )
    }

    /** Every value stays inside the reviewed character set, so no address, payload or message leaks. */
    @Test
    fun everyLineUsesOnlyTheReviewedFieldsAndSafeValues() {
        val lines = listOf(
            AnwDiagnostics.connect("client", route(AnwTransportFamily.SOCKET, AnwUuidEncoding.GUID),
                AnwConnectAttemptResult(status = -1, index = 4), elapsedMs = 12),
            AnwDiagnostics.connect("client", route(AnwTransportFamily.SPP, AnwUuidEncoding.GUID),
                result = null, error = java.io.IOException("74:29:59:A5:23:48 password=hunter2"),
                elapsedMs = 3_000),
            AnwDiagnostics.connect("client", route(AnwTransportFamily.SPP, AnwUuidEncoding.GUID),
                result = null, error = null, elapsedMs = 0, budgetSkipped = true),
            AnwDiagnostics.segment(AnwBluetoothMode.LISTEN_SPP, AnwRoleOutcome.NO_INBOUND, index = null,
                elapsedMs = 10_000),
            AnwDiagnostics.ready("client", route(AnwTransportFamily.SPP, AnwUuidEncoding.GUID), index = 3,
                polls = 100, queryStatus = null, nConnectStatus = 0,
                error = java.io.IOException("lastConnectStatus=0")),
            AnwDiagnostics.firstFrame(AnwTransportFamily.SOCKET, index = 2, bytes = 210, elapsedMs = 553),
            AnwDiagnostics.droppedFrame(AnwTransportFamily.SPP, index = 7, activeIndex = 2),
            AnwDiagnostics.registry(AnwTransportFamily.SOCKET, AnwRegistryAction.REGISTER, 1L),
            AnwDiagnostics.cleanup(AnwTransportFamily.SPP, index = 3, elapsedMs = 4_300L),
            AnwDiagnostics.attempt(2),
            AnwDiagnostics.suppressed(attempt = 1, count = 5),
        )
        val allowedKeys = setOf("event", "stage", "route", "role", "result", "status", "index",
            "elapsedMs", "errorClass", "ready", "polls", "queryStatus", "nConnectStatus", "family",
            "channel", "bytes", "activeIndex", "reason", "action", "count", "attempt")
        val safeValue = Regex("^[A-Za-z0-9_+.-]+$")

        for (line in lines) {
            assertTrue("prefix: $line", line.startsWith("anw "))
            for (field in line.removePrefix("anw ").split(' ')) {
                val key = field.substringBefore('=')
                val value = field.substringAfter('=', missingDelimiterValue = "")
                assertTrue("unreviewed key in \"$line\"", key in allowedKeys)
                assertTrue("unsafe value in \"$line\"", safeValue.matches(value))
            }
            assertTrue("no vendor text in \"$line\"", !line.contains("74:") && !line.contains("hunter2") &&
                !line.contains("CarAP") && !line.contains("s3cret"))
        }
    }

    @Test
    fun eachAttemptGetsItsOwnBudgetAndThePreviousAttemptsDroppedCount() {
        val written = mutableListOf<String>()
        val log = AnwDiagnosticLog(maxLines = 2, sink = written::add)

        log.beginAttempt()
        repeat(4) { log.emit("anw event=ready stage=client route=Socket+GUID index=0 ready=false") }
        log.beginAttempt()
        repeat(2) { log.emit("anw event=ready stage=client route=SPP+GUID index=1 ready=false") }
        log.close()
        log.emit("anw event=cleanup family=SPP index=1 elapsedMs=1")

        assertEquals("anw event=attempt index=1", written[0])
        assertEquals(2, written.count { it.contains("route=Socket+GUID") })
        // The second attempt starts with a fresh budget, so its evidence is not silenced.
        assertEquals(2, written.count { it.contains("route=SPP+GUID") })
        assertEquals("anw event=diagnostics-suppressed attempt=1 count=2", written[3])
        assertEquals("anw event=attempt index=2", written[4])
        assertEquals(7, written.size)
    }

    @Test
    fun aLogClosedBeforeTheNextAttemptReportsTheLastAttemptsDroppedCount() {
        val written = mutableListOf<String>()
        val log = AnwDiagnosticLog(maxLines = 1, sink = written::add)

        log.beginAttempt()
        repeat(3) { log.emit("anw event=ready stage=client route=Socket+GUID index=0 ready=false") }
        log.close()
        log.close()

        assertEquals("anw event=diagnostics-suppressed attempt=1 count=2", written.last())
        assertEquals(3, written.size)
    }

    /** Diagnostics are observational: a broken sink must not fail or interrupt the caller. */
    @Test
    fun aMinusOneIndexIsNotReportedAsAVendorIndex() {
        val rejected = AnwDiagnostics.connect("client",
            AnwConnectionRoute(AnwTransportFamily.SOCKET, AnwUuidEncoding.GUID),
            AnwConnectAttemptResult(status = 0, index = -1), elapsedMs = 3)

        assertEquals(
            "anw event=connect stage=client route=Socket+GUID result=rejected status=0 " +
                "index=missing elapsedMs=3",
            rejected,
        )
        // The status itself is a vendor return value, so it is reported verbatim.
        assertEquals(true, rejected.contains("status=0"))
    }

    @Test
    fun aSinkThatThrowsNeverEscapesTheLog() {
        var calls = 0
        val log = AnwDiagnosticLog(maxLines = 2, sink = {
            calls++
            throw IllegalStateException("sink is broken")
        })

        log.beginAttempt()
        repeat(4) { log.emit("anw event=ready stage=client route=Socket+GUID index=0 ready=false") }
        log.close()

        // beginAttempt + two inside the cap + the closing suppression summary; nothing escaped.
        assertEquals(4, calls)
    }

    @Test
    fun theDefaultSinkWritesUnderTheAnwLogcatTag() {
        ShadowLog.clear()

        val log = AnwDiagnosticLog()
        log.beginAttempt()
        log.emit("anw event=cleanup family=SPP index=1 elapsedMs=1")

        val lines = ShadowLog.getLogs().filter { it.tag == AnwDiagnostics.TAG }.map { it.msg }
        assertEquals(listOf("anw event=attempt index=1",
            "anw event=cleanup family=SPP index=1 elapsedMs=1"), lines)
    }

    private fun route(family: AnwTransportFamily, encoding: AnwUuidEncoding) =
        AnwConnectionRoute(family, encoding)
}
