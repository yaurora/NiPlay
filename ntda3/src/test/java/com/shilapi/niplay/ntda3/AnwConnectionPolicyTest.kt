package com.shilapi.niplay.ntda3

import java.io.IOException
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AnwConnectionPolicyTest {

    @Test
    fun uuidToBytesUsesRfc128BitByteOrder() {
        val bytes = uuidToBytes(TEST_UUID)

        assertArrayEquals(byteArrayOfHex("00 00 00 00 de ca fa de de ca de af de ca ca fe"), bytes)
    }

    @Test
    fun uuidToGuidBytesUsesMicrosoftLittleEndianFields() {
        val bytes = uuidToGuidBytes(TEST_UUID)

        assertArrayEquals(byteArrayOfHex("00 00 00 00 ca de de fa de ca de af de ca ca fe"), bytes)
    }

    @Test
    fun connectionRoutesUseSocketGuidThenSppGuidWithoutRfcPoisoning() {
        assertEquals(
            listOf("Socket+GUID", "SPP+GUID"),
            ANW_CONNECTION_ROUTES.map { it.diagnostic },
        )
        assertEquals(listOf(17, 4), ANW_CONNECTION_ROUTES.map { it.family.profileType })
    }

    @Test
    fun firstValidConnectionResultStopsRemainingRoutes() {
        val attemptedRoutes = mutableListOf<AnwConnectionRoute>()

        val connected = connectAnwWithFallback(
            attempt = { route, _ ->
                attemptedRoutes += route
                if (attemptedRoutes.size == 1) {
                    AnwConnectAttemptResult(status = 0, index = -1)
                } else {
                    AnwConnectAttemptResult(status = 0, index = 7)
                }
            },
            nowMillis = { 0L },
        )

        assertEquals(ANW_CONNECTION_ROUTES[1], connected.route)
        assertEquals(7, connected.index)
        assertEquals(ANW_CONNECTION_ROUTES.take(2), attemptedRoutes)
    }

    @Test
    fun allConnectionFailuresHaveExactTwoRouteDiagnostic() {
        val error = assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { _, _ -> AnwConnectAttemptResult(status = -1, index = -1) },
                nowMillis = { 0L },
            )
        }

        assertEquals(
            "ANW RFCOMM connect failed: Socket+GUID status=-1 index=-1; " +
                "SPP+GUID status=-1 index=-1",
            error.message,
        )
    }

    @Test
    fun connectionExceptionsAreIncludedAndFallbackContinues() {
        val error = assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { route, _ ->
                    when (route.family) {
                        AnwTransportFamily.SOCKET -> throw IOException("${route.diagnostic} refused")
                        AnwTransportFamily.SPP -> AnwConnectAttemptResult(status = 1, index = -1)
                    }
                },
                nowMillis = { 0L },
            )
        }

        assertEquals(
            "ANW RFCOMM connect failed: Socket+GUID error=IOException: Socket+GUID refused; " +
                "SPP+GUID status=1 index=-1",
            error.message,
        )
    }

    @Test
    fun exhaustedConnectionBudgetSkipsAttemptsAndDiagnosesEveryRemainingRoute() {
        var now = 0L
        var calls = 0

        val error = assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { _, _ ->
                    calls += 1
                    now = 10_000L
                    AnwConnectAttemptResult(status = -1, index = -1)
                },
                nowMillis = { now },
            )
        }

        assertEquals(1, calls)
        assertEquals(
            "ANW RFCOMM connect failed: Socket+GUID status=-1 index=-1; " +
                "SPP+GUID error=TimeoutException: total budget 10000ms exhausted",
            error.message,
        )
    }

    @Test
    fun connectionAttemptTimeoutsUsePerRouteAndRemainingBudgetMinimum() {
        var now = 0L
        val timeouts = mutableListOf<Long>()

        assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { _, timeoutMillis ->
                    timeouts += timeoutMillis
                    now += timeoutMillis
                    AnwConnectAttemptResult(status = -1, index = -1)
                },
                totalBudgetMillis = 5_000L,
                nowMillis = { now },
            )
        }

        assertEquals(listOf(3_000L, 2_000L), timeouts)
    }

    @Test
    fun missingOrBlankBluetoothOverrideDefaultsToRoleLadder() {
        val queriedPaths = mutableListOf<String>()
        assertEquals(
            AnwBluetoothMode.ROLE_LADDER,
            selectAnwBluetoothMode { path ->
                queriedPaths += path
                null
            },
        )
        assertEquals(listOf(ANW_BT_MODE_OVERRIDE_PATH), queriedPaths)
        assertEquals(AnwBluetoothMode.ROLE_LADDER, selectAnwBluetoothMode { "   \n" })
        assertEquals(AnwBluetoothMode.ROLE_LADDER, selectAnwBluetoothMode { "UNKNOWN_MODE" })
    }

    @Test
    fun roleLadderTriesTheClientFirstThenTheListenRungs() {
        // Order changed after the bench run that reached iAP2 identification with a plain client
        // connect: the two listen rungs burn 20 s before the client is even tried.
        assertEquals(
            listOf(
                AnwBluetoothMode.CLIENT,
                AnwBluetoothMode.LISTEN_SPP,
                AnwBluetoothMode.LISTEN_SOCKET,
            ),
            ANW_ROLE_LADDER,
        )
    }

    @Test
    fun roleLadderStopsAtTheFirstSuccessAndNeverRunsTheRest() {
        val attemptedModes = mutableListOf<AnwBluetoothMode>()

        val success = runAnwRoleLadder(
            attempt = { mode, _ ->
                attemptedModes += mode
                AnwRoleAttemptResult(connection = "client-ok", result = "status=0", index = 3)
            },
            nowMillis = { 0L },
        )

        assertEquals(AnwBluetoothMode.CLIENT, success.mode)
        assertEquals("client-ok", success.value)
        assertEquals(3, success.attempts.single().index)
        assertEquals(listOf(AnwBluetoothMode.CLIENT), attemptedModes)
    }

    @Test
    fun roleLadderFallsBackToListenSppAfterTheClientFailsAndNeverReachesTheRest() {
        val attemptedModes = mutableListOf<AnwBluetoothMode>()
        val results = listOf(
            AnwRoleAttemptResult<String>(connection = null, result = "status=-1", index = -1),
            AnwRoleAttemptResult(connection = "spp-ok", result = "status=0", index = 5),
        )

        val success = runAnwRoleLadder(
            attempt = { mode, _ ->
                attemptedModes += mode
                results[attemptedModes.size - 1]
            },
            nowMillis = { 0L },
        )

        assertEquals(AnwBluetoothMode.LISTEN_SPP, success.mode)
        assertEquals("spp-ok", success.value)
        assertEquals(listOf("status=-1", "status=0"), success.attempts.map { it.result })
        assertEquals(listOf(AnwBluetoothMode.CLIENT, AnwBluetoothMode.LISTEN_SPP), attemptedModes)
    }

    @Test
    fun roleLadderPassesTimeoutForModeToEachSegment() {
        val seen = mutableListOf<Pair<AnwBluetoothMode, Long>>()

        assertThrowsIOException {
            runAnwRoleLadder(
                attempt = { mode, timeoutMillis ->
                    seen += mode to timeoutMillis
                    AnwRoleAttemptResult<String>(connection = null, result = "timeout", index = -1)
                },
                timeoutForMode = { mode ->
                    when (mode) {
                        AnwBluetoothMode.LISTEN_SPP -> 1_000L
                        AnwBluetoothMode.LISTEN_SOCKET -> 2_000L
                        AnwBluetoothMode.CLIENT -> 3_000L
                        AnwBluetoothMode.ROLE_LADDER -> 4_000L
                    }
                },
                nowMillis = { 0L },
            )
        }

        assertEquals(
            listOf(
                AnwBluetoothMode.CLIENT to 3_000L,
                AnwBluetoothMode.LISTEN_SPP to 1_000L,
                AnwBluetoothMode.LISTEN_SOCKET to 2_000L,
            ),
            seen,
        )
    }

    @Test
    fun roleLadderExhaustionReportsTotalElapsedPerSegmentAndPairingGuidance() {
        var now = 0L
        var calls = 0

        val error = assertThrowsIOException {
            runAnwRoleLadder(
                attempt = { _, _ ->
                    calls += 1
                    now += 10_000L
                    AnwRoleAttemptResult<String>(connection = null, result = "status=-1", index = -1)
                },
                nowMillis = { now },
            )
        }

        assertEquals(3, calls)
        assertEquals(
            "ANW role ladder exhausted after=30s: role=CLIENT result=status=-1 index=-1; " +
                "role=LISTEN_SPP result=status=-1 index=-1; " +
                "role=LISTEN_SOCKET result=status=-1 index=-1; confirm the CarPlay prompt on your iPhone",
            error.message,
        )
    }

    @Test
    fun clientBluetoothOverrideTokenSelectsClientMode() {
        assertEquals(AnwBluetoothMode.CLIENT, selectAnwBluetoothMode { "CLIENT" })
        assertEquals(AnwBluetoothMode.CLIENT, selectAnwBluetoothMode { " client \n" })
    }

    @Test
    fun listenSocketBluetoothOverrideTokenSelectsListenSocketMode() {
        assertEquals(AnwBluetoothMode.LISTEN_SOCKET, selectAnwBluetoothMode { "LISTEN_SOCKET" })
    }

    @Test
    fun listenSppBluetoothOverrideTokenSelectsListenSppMode() {
        assertEquals(AnwBluetoothMode.LISTEN_SPP, selectAnwBluetoothMode { "LISTEN_SPP" })
    }

    @Test
    fun linkReadyPollingReturnsThirdPollForZeroZeroOne() {
        var now = 0L
        var waitingCalls = 0
        val statuses = mutableListOf(0, 0, 1)
        val polls = mutableListOf<Pair<Int, Int>>()
        val sleeps = mutableListOf<Long>()

        val poll = awaitAnwLinkReady(
            nowMillis = { now },
            sleep = { delayMillis ->
                sleeps += delayMillis
                now += delayMillis
            },
            readStatus = { statuses.removeAt(0) },
            onWaiting = { waitingCalls += 1 },
            onPoll = { number, status -> polls += number to status },
        )

        assertEquals(3, poll)
        assertEquals(1, waitingCalls)
        assertEquals(listOf(1 to 0, 2 to 0, 3 to 1), polls)
        assertEquals(listOf(50L, 50L), sleeps)
    }

    @Test
    fun linkReadyTimeoutHasExactTwentySecondPairingGuidance() {
        var now = 0L
        var polls = 0

        val error = assertThrowsIOException {
            awaitAnwLinkReady(
                nowMillis = { now },
                sleep = { now += it },
                readStatus = { 0 },
                onPoll = { _, _ -> polls += 1 },
            )
        }

        assertEquals(400, polls)
        assertEquals(
            "ANW link not ready after 20000ms; lastConnectStatus=0; " +
                "confirm the CarPlay pairing prompt on your iPhone",
            error.message,
        )
        assertEquals(
            error.message,
            anwLinkWaitFailure(error).message,
        )
    }

    @Test
    fun destroyedNativeSlotAbortsLinkReadyPollingImmediately() {
        var now = 0L
        var polls = 0
        var sawMissing = false

        val error = assertThrowsIOException {
            awaitAnwLinkReady(
                nowMillis = { now },
                sleep = { now += it },
                readStatus = {
                    polls += 1
                    if (polls == 1) 0 else {
                        sawMissing = true
                        -1
                    }
                },
                abortReason = {
                    if (sawMissing) "ANW link closed before ready route=Socket+GUID index=1 queryStatus=2006" else null
                },
            )
        }

        assertEquals(2, polls)
        assertEquals(50L, now)
        assertEquals(
            "ANW link closed before ready route=Socket+GUID index=1 queryStatus=2006; " +
                "confirm the CarPlay pairing prompt on your iPhone",
            anwLinkWaitFailure(error).message,
        )
    }

    @Test
    fun interruptedLinkReadySleepRestoresInterruptAndThrowsIOException() {
        val error = assertThrowsIOException {
            awaitAnwLinkReady(
                nowMillis = { 0L },
                sleep = { throw InterruptedException("interrupted") },
                readStatus = { 0 },
            )
        }

        try {
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(error.cause is InterruptedException)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun notReadyWriteDoesNotCallVendorWrite() {
        var calls = 0

        val error = assertThrowsIOException {
            writeAnwWithRetry(
                family = AnwTransportFamily.SOCKET,
                length = 6,
                isReady = { false },
                write = {
                    calls += 1
                    AnwVendorWriteResult(status = 0, written = 6)
                },
            )
        }

        assertEquals(0, calls)
        assertEquals(
            "ANW link is not ready; confirm the CarPlay pairing prompt on your iPhone",
            error.message,
        )
    }

    @Test
    fun fourthWriteSuccessUsesThreeRetriesAndExpectedDelays() {
        var now = 0L
        var calls = 0
        val retries = mutableListOf<Int>()
        val delays = mutableListOf<Long>()

        val result = writeAnwWithRetry(
            family = AnwTransportFamily.SOCKET,
            length = 6,
            isReady = { true },
            write = {
                calls += 1
                if (calls < 4) AnwVendorWriteResult(status = 1, written = 0)
                else AnwVendorWriteResult(status = 1, written = 6)
            },
            nowMillis = { now },
            sleep = { now += it },
            onRetry = { retry, delayMillis, _ ->
                retries += retry
                delays += delayMillis
            },
        )

        assertEquals(AnwVendorWriteResult(status = 1, written = 6), result)
        assertEquals(4, calls)
        assertEquals(listOf(1, 2, 3), retries)
        assertEquals(listOf(200L, 500L, 1_000L), delays)
    }

    @Test
    fun writeTimeoutIncludesRetriesStatusWrittenAndLength() {
        var now = 0L
        var calls = 0

        val error = assertThrowsIOException {
            writeAnwWithRetry(
                family = AnwTransportFamily.SOCKET,
                length = 6,
                isReady = { true },
                write = {
                    calls += 1
                    AnwVendorWriteResult(status = 1, written = 0)
                },
                nowMillis = { now },
                sleep = { now += it },
            )
        }

        assertEquals(13, calls)
        assertEquals("ANW Socket write failed after 12 retries status=1 written=0/6", error.message)
    }

    @Test
    fun interruptedWriteSleepRestoresInterruptAndThrowsIOException() {
        val error = assertThrowsIOException {
            writeAnwWithRetry(
                family = AnwTransportFamily.SPP,
                length = 6,
                isReady = { true },
                write = { AnwVendorWriteResult(status = 1, written = 0) },
                nowMillis = { 0L },
                sleep = { throw InterruptedException("interrupted") },
            )
        }

        try {
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(error.cause is InterruptedException)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun writeFailsImmediatelyWithoutSleepingWhenLinkDisconnects() {
        var calls = 0
        val sleeps = mutableListOf<Long>()
        var alive = true

        val error = assertThrowsIOException {
            writeAnwWithRetry(
                family = AnwTransportFamily.SPP,
                length = 6,
                isReady = { true },
                isLinkAlive = { alive },
                write = {
                    calls += 1
                    alive = false
                    AnwVendorWriteResult(status = -1, written = 0)
                },
                sleep = { sleeps += it },
            )
        }

        assertEquals(1, calls)
        assertTrue(sleeps.isEmpty())
        assertEquals("ANW SPP link disconnected during write status=-1 written=0/6", error.message)
    }

    @Test
    fun routeObserverNamesEveryAttemptIncludingTheSuccessfulOne() {
        val recorded = mutableListOf<String>()
        var calls = 0

        connectAnwWithFallback(
            attempt = { _, _ ->
                calls += 1
                if (calls == 1) AnwConnectAttemptResult(status = -1, index = 4)
                else AnwConnectAttemptResult(status = 0, index = 2)
            },
            nowMillis = { 0L },
            onRoute = recorded::add,
        )

        assertEquals(
            listOf(
                "anw event=connect stage=client route=Socket+GUID result=rejected status=-1 index=4 elapsedMs=0",
                "anw event=connect stage=client route=SPP+GUID result=ok status=0 index=2 elapsedMs=0",
            ),
            recorded,
        )
    }

    @Test
    fun routeObserverRecordsOnlyTheErrorClassNotTheVendorText() {
        val recorded = mutableListOf<String>()

        assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { _, _ -> throw IOException("74:29:59:A5:23:48 password=hunter2") },
                nowMillis = { 0L },
                onRoute = recorded::add,
            )
        }

        assertEquals(2, recorded.size)
        assertEquals(
            "anw event=connect stage=client route=Socket+GUID result=error " +
                "status=missing index=missing elapsedMs=0 errorClass=IOException",
            recorded.first(),
        )
        assertTrue(recorded.none { it.contains("74:") || it.contains("password") })
    }

    @Test
    fun routeObserverMarksBudgetSkippedRoutesWithoutInventingStatusOrIndex() {
        var now = 0L
        val recorded = mutableListOf<String>()

        assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { _, _ ->
                    now = 10_000L
                    AnwConnectAttemptResult(status = -1, index = -1)
                },
                nowMillis = { now },
                onRoute = recorded::add,
            )
        }

        assertEquals(2, recorded.size)
        assertTrue(recorded[0], recorded[0].contains("route=Socket+GUID result=rejected status=-1 index=missing"))
        assertEquals(1, recorded.count { it.contains("result=budget-skipped status=missing index=missing") })
    }

    @Test
    fun readyOutcomeRecordsPollCountAndTheReportedConnectStatus() {
        val recorded = mutableListOf<String>()
        val statuses = mutableListOf(0, 1)
        var lastReadyStatus = 0

        awaitAnwLinkReady(
            nowMillis = { 0L },
            sleep = { },
            readStatus = { statuses.removeAt(0).also { lastReadyStatus = it } },
            onOutcome = { polls, error ->
                recorded += AnwDiagnostics.ready("client",
                    AnwConnectionRoute(AnwTransportFamily.SOCKET, AnwUuidEncoding.GUID), index = 2,
                    polls = polls, queryStatus = 0, nConnectStatus = lastReadyStatus, error = error)
            },
        )

        assertEquals(
            listOf("anw event=ready stage=client route=Socket+GUID index=2 ready=true polls=2 " +
                "queryStatus=0 nConnectStatus=1"),
            recorded,
        )
    }

    @Test
    fun readyTimeoutKeepsTheQueryResultAndTheConnectStatusSeparate() {
        var now = 0L
        val recorded = mutableListOf<String>()
        var lastTimeoutStatus = 0

        assertThrowsIOException {
            awaitAnwLinkReady(
                nowMillis = { now },
                sleep = { now += it },
                readStatus = { 0.also { lastTimeoutStatus = it } },
                onOutcome = { polls, error ->
                    recorded += AnwDiagnostics.ready("client",
                        AnwConnectionRoute(AnwTransportFamily.SPP, AnwUuidEncoding.GUID), index = 3,
                        polls = polls, queryStatus = null, nConnectStatus = lastTimeoutStatus, error = error)
                },
            )
        }

        val line = recorded.single()
        assertTrue(line, line.startsWith(
            "anw event=ready stage=client route=SPP+GUID index=3 ready=false polls=400"))
        assertTrue(line, line.contains("queryStatus=missing nConnectStatus=0 errorClass=IOException"))
    }

    @Test
    fun segmentObserverRecordsEachRoleOutcomeWithoutTheVendorText() {
        val recorded = mutableListOf<String>()
        val results = listOf(
            AnwRoleAttemptResult<String>(null, "failed: 74:29:59:A5:23:48 refused", -1, AnwRoleOutcome.FAILED),
            AnwRoleAttemptResult(null, "no-inbound timeout", -1, AnwRoleOutcome.NO_INBOUND),
            AnwRoleAttemptResult(null, "failed: status=-1", -1, AnwRoleOutcome.FAILED),
        ).iterator()

        assertThrowsIOException {
            runAnwRoleLadder(
                attempt = { _, _ -> results.next() },
                nowMillis = { 0L },
                onSegment = recorded::add,
            )
        }

        assertEquals(
            listOf(
                "anw event=connect stage=ladder role=CLIENT result=failed status=missing index=missing elapsedMs=0",
                "anw event=connect stage=ladder role=LISTEN_SPP result=no-inbound status=missing index=missing elapsedMs=0",
                "anw event=connect stage=ladder role=LISTEN_SOCKET result=failed status=missing index=missing elapsedMs=0",
            ),
            recorded,
        )
        assertTrue(recorded.none { it.contains("74:") })
    }

    /** A vendor index is never negative, so the out-parameter's -1 must not look like one. */
    @Test
    fun routeObserverNeverReportsTheMinusOneIndexSentinelAsAVendorIndex() {
        val recorded = mutableListOf<String>()

        assertThrowsIOException {
            connectAnwWithFallback(
                attempt = { _, _ -> AnwConnectAttemptResult(status = 0, index = -1) },
                nowMillis = { 0L },
                onRoute = recorded::add,
            )
        }

        assertTrue(recorded.first(), recorded.first().contains(
            "route=Socket+GUID result=rejected status=0 index=missing"))
    }

    /** Diagnostics never change what the caller observes, even when the observer itself fails. */
    @Test
    fun aThrowingRouteObserverCannotTurnAConnectedRouteIntoAFailure() {
        val connected = connectAnwWithFallback(
            attempt = { _, _ -> AnwConnectAttemptResult(status = 0, index = 2) },
            nowMillis = { 0L },
            onRoute = { throw IllegalStateException("observer is broken") },
        )

        assertEquals(2, connected.index)
        assertEquals(AnwTransportFamily.SOCKET, connected.route.family)
        assertEquals(AnwUuidEncoding.GUID, connected.route.encoding)
    }

    @Test
    fun aThrowingSegmentObserverCannotChangeTheLadderOutcome() {
        val success = runAnwRoleLadder(
            attempt = { mode, _ ->
                if (mode == AnwBluetoothMode.LISTEN_SPP) {
                    AnwRoleAttemptResult(connection = "spp-ok", result = "connected", index = 5,
                        outcome = AnwRoleOutcome.CONNECTED)
                } else {
                    AnwRoleAttemptResult(null, "failed: refused", -1)
                }
            },
            nowMillis = { 0L },
            onSegment = { throw IllegalStateException("observer is broken") },
        )

        assertEquals(AnwBluetoothMode.LISTEN_SPP, success.mode)
        assertEquals("spp-ok", success.value)
    }

    @Test
    fun aThrowingReadyObserverCannotChangeTheReadyResultOrTheTimeout() {
        val polls = awaitAnwLinkReady(
            nowMillis = { 0L },
            sleep = { },
            readStatus = { 1 },
            onOutcome = { _, _ -> throw IllegalStateException("observer is broken") },
        )

        assertEquals(1, polls)

        var now = 0L
        val error = assertThrowsIOException {
            awaitAnwLinkReady(
                nowMillis = { now },
                sleep = { now += it },
                readStatus = { 0 },
                onOutcome = { _, _ -> throw IllegalStateException("observer is broken") },
            )
        }

        assertEquals(
            "ANW link not ready after 20000ms; lastConnectStatus=0; " +
                "confirm the CarPlay pairing prompt on your iPhone",
            error.message,
        )
        assertEquals(
            error.message,
            anwLinkWaitFailure(error).message,
        )
    }

    @Test
    fun `releaseOrphanedCarPlaySocketSlots disconnects only matching unowned CarPlay slots and waits for 2006`() {
        val guidBytes = uuidToGuidBytes(TEST_UUID)
        val bigEndianBytes = uuidToBytes(TEST_UUID)
        val otherUuidBytes = ByteArray(16) { 0x42 }
        val pollsPerSlot = mutableMapOf<Int, Int>()
        val disconnectedSlots = mutableListOf<Int>()
        val diagnostics = mutableListOf<String>()
        var now = 0L

        val reclaimed = releaseOrphanedCarPlaySocketSlots(
            targetAddress = "74:29:59:A5:23:48",
            carPlayUuid = TEST_UUID,
            ownedIndices = setOf(4),
            querySlot = { slot ->
                val pollCount = (pollsPerSlot[slot] ?: 0) + 1
                pollsPerSlot[slot] = pollCount
                when (slot) {
                    // Orphaned CarPlay slot (GUID bytes, lowercase MAC): freed on 3rd poll.
                    0 -> if (pollCount >= 3 && 0 in disconnectedSlots) {
                        AnwDeviceSnapshot(ANW_QUERY_STATUS_SLOT_MISSING, "", null)
                    } else {
                        AnwDeviceSnapshot(1, "74:29:59:a5:23:48", 1, guidBytes, 1)
                    }
                    // Foreign device sharing CarPlay UUID: must not be touched.
                    1 -> AnwDeviceSnapshot(1, "AA:BB:CC:DD:EE:FF", 1, guidBytes, 1)
                    // Matching address with unrelated HSAE UUID: must not be touched.
                    2 -> AnwDeviceSnapshot(1, "74:29:59:A5:23:48", 1, otherUuidBytes, 5)
                    // Matching blank-addr CarPlay big-endian UUID slot: freed immediately after disconnect.
                    3 -> if (3 in disconnectedSlots && pollCount >= 2) {
                        AnwDeviceSnapshot(-1, "", null)
                    } else {
                        AnwDeviceSnapshot(1, "", 0, bigEndianBytes, 1)
                    }
                    // Owned slot: skipped even though address & UUID match.
                    4 -> AnwDeviceSnapshot(1, "74:29:59:A5:23:48", 1, guidBytes, 1)
                    else -> AnwDeviceSnapshot(ANW_QUERY_STATUS_SLOT_MISSING, "", null)
                }
            },
            disconnectSlot = { disconnectedSlots += it },
            onDiagnostic = { diagnostics += it },
            disconnectWaitTimeoutMillis = 1_000L,
            pollIntervalMillis = 50L,
            nowMillis = { now },
            sleepMillis = { now += it },
        )

        assertEquals(listOf(0, 3), disconnectedSlots)
        assertEquals(2, reclaimed)
        assertTrue(diagnostics.any { it.contains("slot=0") && it.contains("matchesCarPlay=true") })
        assertTrue(diagnostics.any { it.contains("slot=1") && it.contains("matchesCarPlay=false") })
        assertTrue(diagnostics.any { it.contains("released slot=0") && it.contains("queryStatus=2006") })
    }

    @Test
    fun `releaseOrphanedCarPlaySocketSlots stops cleanly when async disconnect times out`() {
        val guidBytes = uuidToGuidBytes(TEST_UUID)
        val disconnectedSlots = mutableListOf<Int>()
        val diagnostics = mutableListOf<String>()
        var now = 0L

        val reclaimed = releaseOrphanedCarPlaySocketSlots(
            targetAddress = "74:29:59:A5:23:48",
            carPlayUuid = TEST_UUID,
            querySlot = { slot ->
                if (slot == 0) AnwDeviceSnapshot(1, "74:29:59:A5:23:48", 0, guidBytes, 1)
                else AnwDeviceSnapshot(ANW_QUERY_STATUS_SLOT_MISSING, "", null)
            },
            disconnectSlot = { disconnectedSlots += it },
            onDiagnostic = { diagnostics += it },
            disconnectWaitTimeoutMillis = 150L,
            pollIntervalMillis = 50L,
            nowMillis = { now },
            sleepMillis = { now += it },
        )

        assertEquals(listOf(0), disconnectedSlots)
        assertEquals(0, reclaimed)
        assertTrue(diagnostics.any { it.contains("timed out") && it.contains("[0]") })
    }

    @Test
    fun `connectAnwClientRoutes cleans up async 2006 failure on Socket+GUID and falls back to SPP+GUID`() {
        var now = 0L
        val attempted = mutableListOf<String>()
        val cleaned = mutableListOf<Pair<String, Int>>()
        val readyTimeouts = mutableListOf<Long>()

        val result = connectAnwClientRoutes(
            nowMillis = { now },
            attemptConnect = { route, _ ->
                attempted += route.diagnostic
                now += 100L
                AnwConnectAttemptResult(status = 1, index = if (route.family == AnwTransportFamily.SOCKET) 0 else 2)
            },
            awaitReadyAndBuild = { route, index, readyTimeoutMillis ->
                readyTimeouts += readyTimeoutMillis
                if (route.family == AnwTransportFamily.SOCKET) {
                    now += 400L
                    throw IOException("ANW link closed before ready route=${route.diagnostic} index=$index queryStatus=2006")
                }
                "spp-stream-$index"
            },
            cleanupFailedRoute = { route, index ->
                now += 500L
                cleaned += route.diagnostic to index
            },
        )

        assertEquals("spp-stream-2", result)
        assertEquals(listOf("Socket+GUID", "SPP+GUID"), attempted)
        assertEquals(listOf("Socket+GUID" to 0), cleaned)
        assertEquals(listOf(ANW_CLIENT_ROUTE_READY_CAP_MILLIS, 18_900L), readyTimeouts)
    }

    @Test
    fun `awaitAnwSlotsReleased polls until disconnected or times out cleanly`() {
        var polls = 0
        var now = 0L
        val timeouts = mutableListOf<Set<Int>>()

        val released = awaitAnwSlotsReleased(
            slots = listOf(1, 2),
            timeoutMillis = 500L,
            pollIntervalMillis = 50L,
            nowMillis = { now },
            sleepMillis = { now += it },
            isReleased = { slot ->
                polls += 1
                slot == 1 || now >= 150L
            },
            onTimeout = { timeouts += it },
        )

        assertEquals(2, released)
        assertTrue(timeouts.isEmpty())
        assertTrue(polls >= 4)

        var stallNow = 0L
        val stuckTimeouts = mutableListOf<Set<Int>>()
        val stuckReleased = awaitAnwSlotsReleased(
            slots = listOf(3),
            timeoutMillis = 120L,
            pollIntervalMillis = 50L,
            nowMillis = { stallNow },
            sleepMillis = { stallNow += it },
            isReleased = { false },
            onTimeout = { stuckTimeouts += it },
        )

        assertEquals(0, stuckReleased)
        assertEquals(listOf(setOf(3)), stuckTimeouts)
    }

    private fun assertThrowsIOException(block: () -> Unit): IOException {
        try {
            block()
            fail("Expected IOException")
            throw AssertionError("unreachable")
        } catch (error: IOException) {
            return error
        }
    }

    private fun byteArrayOfHex(hex: String): ByteArray =
        hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        val TEST_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
    }

    @Test
    fun `connectAnwClientRoutes aborts immediately with InterruptedIOException without SPP fallback when cancelled`() {
        var cancelled = false
        val attempted = mutableListOf<String>()
        val cleaned = mutableListOf<Pair<String, Int>>()

        val error = try {
            connectAnwClientRoutes<String>(
                isCancelled = { cancelled },
                attemptConnect = { route, _ ->
                    attempted += route.diagnostic
                    AnwConnectAttemptResult(status = 1, index = 0)
                },
                awaitReadyAndBuild = { _, _, _ ->
                    cancelled = true
                    throw IOException("await failed after cancellation")
                },
                cleanupFailedRoute = { route, index -> cleaned += route.diagnostic to index },
            )
            null
        } catch (t: Throwable) {
            t
        }

        assertTrue("Expected InterruptedIOException but got $error", error is java.io.InterruptedIOException)
        assertEquals(listOf("Socket+GUID"), attempted)
        assertEquals(listOf("Socket+GUID" to 0), cleaned)
    }

    @Test
    fun `orphan slot scan policy scans on first connect, skips after clean disconnect, and rescan after unclean or conflict`() {
        val policy = AnwOrphanSlotScanPolicy()

        // 1) Process cold start always scans.
        val first = policy.decideBeforeConnect()
        assertTrue(first.shouldScan)
        assertEquals(AnwSlotScanReason.FIRST_CONNECT, first.reason)

        // Failed or timed-out full scan keeps state dirty.
        policy.recordFullScanResult(succeeded = true, timedOutSlots = 1)
        assertTrue(policy.decideBeforeConnect().shouldScan)

        // Clean full scan marks process initialized & clean.
        policy.recordFullScanResult(succeeded = true, timedOutSlots = 0)
        val afterScan = policy.decideBeforeConnect()
        assertEquals(false, afterScan.shouldScan)
        assertEquals(null, afterScan.reason)

        // Active socket connect dirties state until clean confirmed disconnect.
        policy.recordSocketConnectStarted()
        val whileActive = policy.decideBeforeConnect()
        assertTrue(whileActive.shouldScan)
        assertEquals(AnwSlotScanReason.UNCLEAN_PREVIOUS_STATE, whileActive.reason)

        // Unconfirmed / timed-out disconnect leaves state dirty.
        policy.recordSocketDisconnectOutcome(
            hadSocketLinks = true,
            allConfirmedReleased = false,
            allowMarkClean = true,
        )
        assertTrue(policy.decideBeforeConnect().shouldScan)

        // Confirmed clean disconnect restores clean state so routine reconnect skips 30-slot scan.
        policy.recordSocketDisconnectOutcome(
            hadSocketLinks = true,
            allConfirmedReleased = true,
            allowMarkClean = true,
        )
        assertEquals(false, policy.decideBeforeConnect().shouldScan)

        // Service disconnect invalidates clean state.
        policy.markDirty()
        assertEquals(
            AnwSlotScanDecision(shouldScan = true, reason = AnwSlotScanReason.UNCLEAN_PREVIOUS_STATE),
            policy.decideBeforeConnect(),
        )

        // Conflict recovery after skipped pre-scan triggers once and marks dirty.
        policy.recordFullScanResult(succeeded = true, timedOutSlots = 0)
        assertEquals(false, policy.decideBeforeConnect().shouldScan)
        assertTrue(
            policy.shouldRunConflictRecoveryScan(
                skippedPreScan = true,
                alreadyRetriedAfterScan = false,
                errorOrConflict = true,
            ),
        )
        assertTrue(policy.decideBeforeConnect().shouldScan)
        assertEquals(
            false,
            policy.shouldRunConflictRecoveryScan(
                skippedPreScan = true,
                alreadyRetriedAfterScan = true,
                errorOrConflict = true,
            ),
        )
        assertEquals(
            false,
            policy.shouldRunConflictRecoveryScan(
                skippedPreScan = false,
                alreadyRetriedAfterScan = false,
                errorOrConflict = true,
            ),
        )

        // Failure-path disconnect (allowMarkClean=false) must never mark clean.
        policy.recordSocketDisconnectOutcome(
            hadSocketLinks = true,
            allConfirmedReleased = true,
            allowMarkClean = false,
        )
        assertTrue(policy.decideBeforeConnect().shouldScan)
    }

    @Test
    fun `connectAnwClientRoutes retries Socket+GUID once after conflict recovery scan before SPP fallback`() {
        var now = 0L
        val attempted = mutableListOf<String>()
        val cleaned = mutableListOf<Pair<String, Int>>()
        var conflictScans = 0

        val result = connectAnwClientRoutes(
            nowMillis = { now },
            attemptConnect = { route, _ ->
                attempted += route.diagnostic
                now += 50L
                AnwConnectAttemptResult(status = 1, index = if (attempted.size == 1) 0 else 1)
            },
            awaitReadyAndBuild = { route, index, _ ->
                if (attempted.size == 1) {
                    now += 100L
                    throw IOException("ANW link closed before ready route=${route.diagnostic} index=$index queryStatus=2006")
                }
                "recovered-${route.diagnostic}-$index"
            },
            cleanupFailedRoute = { route, index ->
                cleaned += route.diagnostic to index
            },
            onRouteFailedBeforeFallback = { route, _ ->
                if (route.family == AnwTransportFamily.SOCKET && conflictScans == 0) {
                    conflictScans++
                    true
                } else {
                    false
                }
            },
        )

        assertEquals("recovered-Socket+GUID-1", result)
        assertEquals(1, conflictScans)
        assertEquals(listOf("Socket+GUID", "Socket+GUID"), attempted)
        assertEquals(listOf("Socket+GUID" to 0), cleaned)
    }

    @Test
    fun `connectAnwClientRoutes bounds conflict retry to at most once and falls back to SPP+GUID`() {
        var now = 0L
        val attempted = mutableListOf<String>()
        var callbackCalls = 0

        val result = connectAnwClientRoutes(
            nowMillis = { now },
            attemptConnect = { route, _ ->
                attempted += route.diagnostic
                now += 50L
                if (route.family == AnwTransportFamily.SOCKET) {
                    AnwConnectAttemptResult(status = -1, index = -1)
                } else {
                    AnwConnectAttemptResult(status = 1, index = 2)
                }
            },
            awaitReadyAndBuild = { route, index, _ -> "${route.diagnostic}-$index" },
            cleanupFailedRoute = { _, _ -> },
            onRouteFailedBeforeFallback = { _, _ ->
                callbackCalls++
                true // Even if callback always returns true, policy must cap retry at 1 per route.
            },
        )

        assertEquals("SPP+GUID-2", result)
        assertEquals(1, callbackCalls)
        assertEquals(listOf("Socket+GUID", "Socket+GUID", "SPP+GUID"), attempted)
    }
}
