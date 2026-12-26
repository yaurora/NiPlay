package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Ntda3BluetoothAutoConnectorTest {

    @Test
    fun startDialsImmediatelyAndFiresOnConnectedWhenPollShowsHfpUp() {
        var connecting = false
        var active = false
        var dialCalls = 0
        var pollCalls = 0
        var connectedCallbacks = 0
        val dialedNames = mutableListOf<String?>()
        val snapshots = mutableListOf<AnwBluetoothSnapshot>()
        val scheduledDelays = mutableListOf<Long>()

        val initialSnapshot = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )
        val connectedSnapshot = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = "90:B7:90:ED:99:8A",
            connectedName = "iPhone16",
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { active },
            isSessionConnecting = { connecting },
            connectAttempt = { _, index, _ ->
                dialCalls++
                AnwProactiveBluetoothResult.Dialing(
                    address = "90:B7:90:ED:99:8A",
                    name = "iPhone16",
                    candidateIndex = index,
                    candidateCount = 1,
                    alreadyConnecting = false,
                    snapshot = initialSnapshot,
                )
            },
            pollSnapshot = {
                pollCalls++
                if (pollCalls >= 2) connectedSnapshot else initialSnapshot
            },
            onSnapshotUpdated = { snapshots += it },
            onDialing = { dialedNames += it },
            onConnected = { connectedCallbacks++ },
            schedule = { delay, action ->
                scheduledDelays += delay
                if (delay == 0L) action()
            },
            sleeper = {},
        )

        connector.start()

        assertEquals(1, dialCalls)
        assertEquals(listOf<String?>("iPhone16"), dialedNames)
        assertEquals(2, pollCalls)
        assertEquals(1, connectedCallbacks)
        assertEquals("90:B7:90:ED:99:8A", snapshots.last().connectedAddress)
        assertEquals(listOf(0L), scheduledDelays)
    }

    @Test
    fun cyclesAcrossMultiplePairedDevicesWhenFirstDoesNotAnswer() {
        val candidateIndices = mutableListOf<Int>()
        val pendingTasks = ArrayDeque<Pair<Long, () -> Unit>>()
        val twoPhones = listOf(
            AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
        )
        val idleSnapshot = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = twoPhones,
        )
        val connectedSnapshot = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = "74:29:59:A5:23:48",
            connectedName = "iPhoneX",
            pairedDevices = twoPhones,
        )
        var connectedCount = 0

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                candidateIndices += idx
                val dev = if (idx == 0) twoPhones[1] else twoPhones[0]
                AnwProactiveBluetoothResult.Dialing(
                    address = dev.address,
                    name = dev.name,
                    candidateIndex = idx,
                    candidateCount = 2,
                    alreadyConnecting = false,
                    snapshot = idleSnapshot,
                )
            },
            pollSnapshot = {
                if (candidateIndices.size >= 2) connectedSnapshot else idleSnapshot
            },
            onConnected = { connectedCount++ },
            schedule = { delay, action -> pendingTasks += delay to action },
            sleeper = {},
            maxAttempts = 4,
            postDialPollCount = 2,
        )

        connector.start()
        while (pendingTasks.isNotEmpty()) {
            pendingTasks.removeFirst().second.invoke()
        }

        assertEquals(listOf(0, 1), candidateIndices)
        assertEquals(1, connectedCount)
    }

    @Test
    fun neverDialsWhileCarPlayIsActiveToProtectCallAudioHfpSuppression() {
        var dialCalls = 0
        val pendingTasks = ArrayDeque<() -> Unit>()

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { true },
            isSessionConnecting = { true },
            connectAttempt = { _, _, _ ->
                dialCalls++
                AnwProactiveBluetoothResult.ServiceUnavailable
            },
            pollSnapshot = { null },
            schedule = { _, action -> pendingTasks += action },
            sleeper = {},
        )

        connector.start()
        connector.nudge()
        while (pendingTasks.isNotEmpty()) {
            pendingTasks.removeFirst().invoke()
        }

        assertEquals(0, dialCalls)
    }

    @Test
    fun stopCancelsPendingRetriesAndPostDialPolling() {
        var dialCalls = 0
        var connectedCalls = 0
        var stopDuringPoll = false
        val pendingTasks = ArrayDeque<() -> Unit>()
        val snap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )

        lateinit var connector: Ntda3BluetoothAutoConnector
        connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                dialCalls++
                AnwProactiveBluetoothResult.Dialing(
                    address = "90:B7:90:ED:99:8A",
                    name = "iPhone16",
                    candidateIndex = idx,
                    candidateCount = 1,
                    alreadyConnecting = false,
                    snapshot = snap,
                )
            },
            pollSnapshot = {
                if (stopDuringPoll) connector.stop()
                snap.copy(connectedAddress = "90:B7:90:ED:99:8A", connectedName = "iPhone16")
            },
            onConnected = { connectedCalls++ },
            schedule = { delay, action ->
                if (delay == 0L) action() else pendingTasks += action
            },
            sleeper = { stopDuringPoll = true },
        )

        connector.start()
        while (pendingTasks.isNotEmpty()) {
            pendingTasks.removeFirst().invoke()
        }

        assertEquals(1, dialCalls)
        assertEquals(0, connectedCalls)
    }

    @Test
    fun turningOnRetriesQuicklyAndServiceUnavailableStopsCleanly() {
        var checks = 0
        val delays = mutableListOf<Long>()
        val pending = ArrayDeque<() -> Unit>()

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, _, _ ->
                checks++
                when (checks) {
                    1 -> AnwProactiveBluetoothResult.BluetoothTurningOn
                    2 -> AnwProactiveBluetoothResult.BluetoothOff(0)
                    else -> AnwProactiveBluetoothResult.ServiceUnavailable
                }
            },
            pollSnapshot = { null },
            schedule = { delay, action ->
                delays += delay
                pending += action
            },
            sleeper = {},
        )

        connector.start()
        while (pending.isNotEmpty()) {
            pending.removeFirst().invoke()
        }

        assertEquals(3, checks)
        assertEquals(
            listOf(
                0L,
                Ntda3BluetoothAutoConnector.TURNING_ON_RETRY_MILLIS,
                Ntda3BluetoothAutoConnector.DEFAULT_RETRY_INTERVAL_MILLIS,
            ),
            delays,
        )
    }

    @Test
    fun nudgeAfterCarPlayFailureRestartsBudgetAndDialing() {
        var connecting = true
        var dialCalls = 0
        val pending = ArrayDeque<() -> Unit>()
        val snap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = emptyList(),
        )

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { connecting },
            connectAttempt = { _, _, _ ->
                dialCalls++
                AnwProactiveBluetoothResult.NoKnownDevices(snap)
            },
            pollSnapshot = { null },
            schedule = { _, action -> pending += action },
            sleeper = {},
            maxAttempts = 1,
        )

        connector.start()
        assertTrue(pending.isNotEmpty())
        pending.removeFirst().invoke()
        assertEquals(0, dialCalls)

        // CarPlay failure resets isSessionConnecting to false and nudges (dropping stale retry).
        connecting = false
        connector.nudge()
        while (pending.isNotEmpty()) {
            pending.removeFirst().invoke()
        }
        assertEquals(1, dialCalls)

        // A subsequent nudge restarts the exhausted maxAttempts=1 budget and dials again.
        connector.nudge()
        while (pending.isNotEmpty()) {
            pending.removeFirst().invoke()
        }
        assertEquals(2, dialCalls)
    }

    @Test
    fun wirelessBluetoothGateSeparatesReadyWaitAndOffDecisions() {
        val snap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )
        assertEquals(
            WirelessBluetoothGateDecision.ProceedToCarPlay,
            decideWirelessBluetoothGate(AnwProactiveBluetoothResult.ServiceUnavailable),
        )
        assertEquals(
            WirelessBluetoothGateDecision.ProceedToCarPlay,
            decideWirelessBluetoothGate(
                AnwProactiveBluetoothResult.Connected("90:B7:90:ED:99:8A", "iPhone16", snap),
            ),
        )
        assertEquals(
            WirelessBluetoothGateDecision.FailOtherDeviceConnected("11:22:33:44:55:66", "90:B7:90:ED:99:8A"),
            decideWirelessBluetoothGate(
                AnwProactiveBluetoothResult.OtherDeviceConnected("11:22:33:44:55:66", "90:B7:90:ED:99:8A", snap),
            ),
        )
        assertEquals(
            WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = null, noKnownDevices = false),
            decideWirelessBluetoothGate(AnwProactiveBluetoothResult.BluetoothTurningOn),
        )
        assertEquals(
            WirelessBluetoothGateDecision.FailBluetoothOff(0),
            decideWirelessBluetoothGate(AnwProactiveBluetoothResult.BluetoothOff(0)),
        )
        assertEquals(
            WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = null, noKnownDevices = true),
            decideWirelessBluetoothGate(AnwProactiveBluetoothResult.NoKnownDevices(snap)),
        )
        assertEquals(
            WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = "iPhone16", noKnownDevices = false),
            decideWirelessBluetoothGate(
                AnwProactiveBluetoothResult.Refused("90:B7:90:ED:99:8A", "iPhone16", -1, snap),
            ),
        )
        assertEquals(
            WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = "iPhone16", noKnownDevices = false),
            decideWirelessBluetoothGate(
                AnwProactiveBluetoothResult.Dialing("90:B7:90:ED:99:8A", "iPhone16", 0, 2, false, snap),
            ),
        )
    }

    @Test
    fun watchAfterGateResultPollsAndAdvancesToSecondCandidateWithoutDoubleDialingZero() {
        val dialedIndices = mutableListOf<Int>()
        val pendingTasks = ArrayDeque<Pair<Long, () -> Unit>>()
        val phones = listOf(
            AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
        )
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = phones,
        )
        val connectedSnap = idleSnap.copy(
            connectedAddress = "74:29:59:A5:23:48",
            connectedName = "iPhoneX",
        )
        var connectedCalls = 0
        var pollRound = 0

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                dialedIndices += idx
                AnwProactiveBluetoothResult.Dialing(
                    address = phones[idx].address,
                    name = phones[idx].name,
                    candidateIndex = idx,
                    candidateCount = phones.size,
                    alreadyConnecting = false,
                    snapshot = idleSnap,
                )
            },
            pollSnapshot = {
                pollRound++
                if (dialedIndices.contains(1) && pollRound >= 4) connectedSnap else idleSnap
            },
            onConnected = { connectedCalls++ },
            schedule = { delay, action -> pendingTasks += delay to action },
            sleeper = {},
            maxAttempts = 4,
            postDialPollCount = 2,
        )

        connector.start()
        pendingTasks.clear() // Simulate gate handling candidate 0 instead of background startup cycle.

        connector.watchAfterGateResult(
            AnwProactiveBluetoothResult.Dialing(
                address = phones[1].address,
                name = phones[1].name,
                candidateIndex = 0,
                candidateCount = phones.size,
                alreadyConnecting = false,
                snapshot = idleSnap,
            ),
        )

        while (pendingTasks.isNotEmpty()) {
            pendingTasks.removeFirst().second.invoke()
        }

        assertEquals(listOf(1), dialedIndices)
        assertEquals(1, connectedCalls)
    }

    @Test
    fun watchAfterGateResultBeforeStartIsDeliveredOnStartAndCancelPendingDropsIt() {
        val pendingTasks = ArrayDeque<() -> Unit>()
        var dialCalls = 0
        var connectedCalls = 0
        val phone = AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(phone),
        )
        val connectedSnap = idleSnap.copy(connectedAddress = phone.address, connectedName = phone.name)

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { phone.address },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, _, _ ->
                dialCalls++
                AnwProactiveBluetoothResult.ServiceUnavailable
            },
            pollSnapshot = { connectedSnap },
            onConnected = { connectedCalls++ },
            schedule = { _, action -> pendingTasks += action },
            sleeper = {},
            postDialPollCount = 1,
        )

        // Calling watchAfterGateResult before start() queues the result and consumes it on start() without dialing again.
        connector.watchAfterGateResult(
            AnwProactiveBluetoothResult.Dialing(
                address = phone.address,
                name = phone.name,
                candidateIndex = 0,
                candidateCount = 1,
                alreadyConnecting = false,
                snapshot = idleSnap,
            ),
        )
        connector.start()
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        assertEquals(0, dialCalls)
        assertEquals(1, connectedCalls)

        // cancelPending() drops a queued result while stopped.
        connector.stop()
        connector.watchAfterGateResult(
            AnwProactiveBluetoothResult.Connected(phone.address, phone.name, connectedSnap),
        )
        connector.cancelPending()
        connector.start()
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        assertEquals(1, dialCalls) // Fell back to normal runCycle rather than queued Connected.
        assertEquals(1, connectedCalls)
    }

    @Test
    fun onWaitEndedReportsAllTerminalStopReasons() {
        val reasons = mutableListOf<BluetoothWaitStopReason>()
        val phone = AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)
        val snap = AnwBluetoothSnapshot(powered = true, connectedAddress = null, connectedName = null, pairedDevices = listOf(phone))
        var nextResult: AnwProactiveBluetoothResult = AnwProactiveBluetoothResult.ServiceUnavailable

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { phone.address },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, _, _ -> nextResult },
            pollSnapshot = { snap },
            schedule = { _, action -> action() },
            sleeper = {},
            maxAttempts = 1,
            postDialPollCount = 1,
            onWaitEnded = { reasons += it },
        )

        connector.start()
        nextResult = AnwProactiveBluetoothResult.OtherDeviceConnected("74:29:59:A5:23:48", phone.address, snap)
        connector.nudge()
        nextResult = AnwProactiveBluetoothResult.BluetoothOff(0)
        connector.nudge()
        nextResult = AnwProactiveBluetoothResult.NoKnownDevices(snap)
        connector.nudge()

        assertEquals(
            listOf(
                BluetoothWaitStopReason.SERVICE_UNAVAILABLE,
                BluetoothWaitStopReason.OTHER_DEVICE_CONNECTED,
                BluetoothWaitStopReason.BLUETOOTH_OFF,
                BluetoothWaitStopReason.EXHAUSTED,
            ),
            reasons,
        )
    }

    @Test
    fun postDialPollingUsesLatestPreferredAddressWhenUserSwitchesPhoneMidWait() {
        val pending = ArrayDeque<() -> Unit>()
        var preferred = "74:29:59:A5:23:48"
        var connectedCalls = 0
        val idleSnap = AnwBluetoothSnapshot(powered = true, connectedAddress = null, connectedName = null, pairedDevices = emptyList())
        val phoneBSnap = idleSnap.copy(connectedAddress = "90:B7:90:ED:99:8A", connectedName = "iPhone16")

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { preferred },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, _, _ -> AnwProactiveBluetoothResult.ServiceUnavailable },
            pollSnapshot = { phoneBSnap },
            onConnected = { connectedCalls++ },
            schedule = { _, action -> pending += action },
            sleeper = { preferred = "90:B7:90:ED:99:8A" },
            maxAttempts = 1,
            postDialPollCount = 1,
        )

        connector.start()
        pending.clear()
        connector.watchAfterGateResult(
            AnwProactiveBluetoothResult.Dialing("74:29:59:A5:23:48", "iPhoneX", 0, 1, false, idleSnap),
        )
        while (pending.isNotEmpty()) pending.removeFirst().invoke()

        assertEquals(1, connectedCalls)
    }

    @Test
    fun dialingAlreadyConnectingDoesNotAdvanceCandidateIndexToOtherPhone() {
        val dialedIndices = mutableListOf<Int>()
        val pending = ArrayDeque<() -> Unit>()
        val phones = listOf(
            AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
        )
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = phones,
        )

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, index, _ ->
                dialedIndices += index
                AnwProactiveBluetoothResult.Dialing(
                    address = phones[index].address,
                    name = phones[index].name,
                    candidateIndex = index,
                    candidateCount = phones.size,
                    alreadyConnecting = true,
                    snapshot = idleSnap,
                )
            },
            pollSnapshot = { idleSnap },
            schedule = { _, action -> pending += action },
            sleeper = {},
            maxAttempts = 2,
            postDialPollCount = 1,
        )

        connector.start()
        while (pending.isNotEmpty()) pending.removeFirst().invoke()

        assertEquals(listOf(0, 0), dialedIndices)
    }

    @Test
    fun postDialPollingStopsImmediatelyWhenDifferentPhoneIsConnected() {
        val pending = ArrayDeque<() -> Unit>()
        var connectedCalls = 0
        var pollCalls = 0
        val stopReasons = mutableListOf<BluetoothWaitStopReason>()
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(
                AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
                AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
            ),
        )
        val otherSnap = idleSnap.copy(connectedAddress = "74:29:59:A5:23:48", connectedName = "iPhoneX")

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "90:B7:90:ED:99:8A" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, _, _ -> AnwProactiveBluetoothResult.ServiceUnavailable },
            pollSnapshot = {
                pollCalls++
                otherSnap
            },
            onConnected = { connectedCalls++ },
            schedule = { _, action -> pending += action },
            sleeper = {},
            maxAttempts = 3,
            postDialPollCount = 5,
            onWaitEnded = { stopReasons += it },
        )

        connector.start()
        pending.clear()
        connector.watchAfterGateResult(
            AnwProactiveBluetoothResult.Dialing("90:B7:90:ED:99:8A", "iPhone16", 0, 1, false, idleSnap),
        )
        while (pending.isNotEmpty()) pending.removeFirst().invoke()

        assertEquals(1, pollCalls)
        assertEquals(0, connectedCalls)
        assertEquals(listOf(BluetoothWaitStopReason.OTHER_DEVICE_CONNECTED), stopReasons)
    }

    @Test
    fun adaptivePostDialPollDetectsFastPhoneOnShortInitialStepsAndPreservesTenSecondTotalBudget() {
        val fastSleeps = mutableListOf<Long>()
        var fastElapsed = 0L
        var fastConnected = 0
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )
        val connectedSnap = idleSnap.copy(connectedAddress = "90:B7:90:ED:99:8A", connectedName = "iPhone16")

        val fastConnector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                AnwProactiveBluetoothResult.Dialing(
                    address = "90:B7:90:ED:99:8A",
                    name = "iPhone16",
                    candidateIndex = idx,
                    candidateCount = 1,
                    alreadyConnecting = false,
                    snapshot = idleSnap,
                )
            },
            pollSnapshot = {
                // Phone connects at 400 ms -> detected on poll #2 at 300 + 400 = 700 ms (< 2000 ms).
                if (fastElapsed >= 400L) connectedSnap else idleSnap
            },
            onConnected = { fastConnected++ },
            schedule = { delay, action -> if (delay == 0L) action() },
            sleeper = { delay ->
                fastSleeps += delay
                fastElapsed += delay
            },
        )
        fastConnector.start()
        assertEquals(1, fastConnected)
        assertEquals(listOf(300L, 400L), fastSleeps)
        assertEquals(700L, fastElapsed)

        // When phone never answers, full adaptive schedule consumes exact 10,000 ms budget
        // and schedules next cycle at retryIntervalMillis - 10,000 = 5,000 ms.
        val exhaustedSleeps = mutableListOf<Long>()
        val scheduledDelays = mutableListOf<Long>()
        val slowConnector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                AnwProactiveBluetoothResult.Dialing(
                    address = "90:B7:90:ED:99:8A",
                    name = "iPhone16",
                    candidateIndex = idx,
                    candidateCount = 1,
                    alreadyConnecting = false,
                    snapshot = idleSnap,
                )
            },
            pollSnapshot = { idleSnap },
            schedule = { delay, action ->
                scheduledDelays += delay
                if (delay == 0L) action()
            },
            sleeper = { exhaustedSleeps += it },
            maxAttempts = 2,
        )
        slowConnector.start()
        assertEquals(
            Ntda3BluetoothAutoConnector.DEFAULT_POST_DIAL_POLL_DELAYS_MILLIS,
            exhaustedSleeps,
        )
        assertEquals(10_000L, exhaustedSleeps.sum())
        assertEquals(listOf(0L, 5_000L), scheduledDelays)
    }

    @Test
    fun adaptivePostDialPollSupportsExplicitScheduleAndLegacyFixedDelayOverride() {
        val explicitSleeps = mutableListOf<Long>()
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )
        val explicitConnector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                AnwProactiveBluetoothResult.Dialing("90:B7:90:ED:99:8A", "iPhone16", idx, 1, false, idleSnap)
            },
            pollSnapshot = { idleSnap },
            schedule = { delay, action -> if (delay == 0L) action() },
            sleeper = { explicitSleeps += it },
            maxAttempts = 1,
            postDialPollDelaysMillis = listOf(100L, 250L, 650L),
        )
        explicitConnector.start()
        assertEquals(listOf(100L, 250L, 650L), explicitSleeps)

        val fixedSleeps = mutableListOf<Long>()
        val fixedConnector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { false },
            connectAttempt = { _, idx, _ ->
                AnwProactiveBluetoothResult.Dialing("90:B7:90:ED:99:8A", "iPhone16", idx, 1, false, idleSnap)
            },
            pollSnapshot = { idleSnap },
            schedule = { delay, action -> if (delay == 0L) action() },
            sleeper = { fixedSleeps += it },
            maxAttempts = 1,
            postDialPollDelayMillis = 750L,
            postDialPollCount = 3,
        )
        fixedConnector.start()
        assertEquals(listOf(750L, 750L, 750L), fixedSleeps)
    }

    @Test
    fun adaptivePostDialPollAbortsImmediatelyWhenSessionStartsConnecting() {
        var connecting = false
        var pollCalls = 0
        var connectedCalls = 0
        val sleeps = mutableListOf<Long>()
        val idleSnap = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
        )
        val connectedSnap = idleSnap.copy(connectedAddress = "90:B7:90:ED:99:8A", connectedName = "iPhone16")

        val connector = Ntda3BluetoothAutoConnector(
            preferredAddress = { "" },
            isCarPlayActive = { false },
            isSessionConnecting = { connecting },
            connectAttempt = { _, idx, _ ->
                AnwProactiveBluetoothResult.Dialing("90:B7:90:ED:99:8A", "iPhone16", idx, 1, false, idleSnap)
            },
            pollSnapshot = {
                pollCalls++
                connectedSnap
            },
            onConnected = { connectedCalls++ },
            schedule = { delay, action -> if (delay == 0L) action() },
            sleeper = { delay ->
                sleeps += delay
                connecting = true
            },
        )
        connector.start()

        assertEquals(listOf(300L), sleeps)
        assertEquals(0, pollCalls)
        assertEquals(0, connectedCalls)
    }
}
