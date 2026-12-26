package com.shilapi.niplay.ntda3

/**
 * Decision from the Stage 0 → Stage 1 Bluetooth pre-gate before starting wireless CarPlay Wi-Fi.
 *
 * Apple Wireless CarPlay uses Classic Bluetooth HFP/RFCOMM solely for Stage 0/1 discovery and
 * iAP2 credential exchange. Waiting for Bluetooth to connect in Stage 0 avoids burning Wi-Fi
 * Direct / hotspot setup and restart budgets when no iPhone is reachable on Bluetooth yet.
 */
internal sealed class WirelessBluetoothGateDecision {
    object ProceedToCarPlay : WirelessBluetoothGateDecision()
    data class WaitForBluetooth(
        val deviceName: String?,
        val noKnownDevices: Boolean,
    ) : WirelessBluetoothGateDecision()
    data class FailBluetoothOff(val powerStatus: Int) : WirelessBluetoothGateDecision()
    data class FailOtherDeviceConnected(
        val connectedAddress: String,
        val preferredAddress: String,
    ) : WirelessBluetoothGateDecision()
}

internal enum class BluetoothWaitStopReason {
    BLUETOOTH_OFF,
    OTHER_DEVICE_CONNECTED,
    SERVICE_UNAVAILABLE,
    EXHAUSTED,
}

internal fun decideWirelessBluetoothGate(
    result: AnwProactiveBluetoothResult,
): WirelessBluetoothGateDecision = when (result) {
    AnwProactiveBluetoothResult.ServiceUnavailable,
    is AnwProactiveBluetoothResult.Connected -> WirelessBluetoothGateDecision.ProceedToCarPlay

    is AnwProactiveBluetoothResult.OtherDeviceConnected ->
        WirelessBluetoothGateDecision.FailOtherDeviceConnected(
            connectedAddress = result.connectedAddress,
            preferredAddress = result.preferredAddress,
        )

    AnwProactiveBluetoothResult.BluetoothTurningOn ->
        WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = null, noKnownDevices = false)

    is AnwProactiveBluetoothResult.BluetoothOff ->
        WirelessBluetoothGateDecision.FailBluetoothOff(result.powerStatus)

    is AnwProactiveBluetoothResult.NoKnownDevices ->
        WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = null, noKnownDevices = true)

    is AnwProactiveBluetoothResult.Refused ->
        WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = result.name, noKnownDevices = false)

    is AnwProactiveBluetoothResult.Dialing ->
        WirelessBluetoothGateDecision.WaitForBluetooth(deviceName = result.name, noKnownDevices = false)
}

/**
 * Foreground proactive Bluetooth auto-connector for NTDA3.
 *
 * Stock `BluetoothContactsService` only retries `lastDeviceAddress` 6 times on boot and aborts if
 * that single MAC differs or BT came up late. When NiPlay is in foreground and CarPlay is not
 * active (protecting `ISS-AUD-05` active-call HFP suppression), this coordinator checks HFP and
 * actively dials known paired iPhones across candidates until one connects, then notifies
 * [onConnected] so wireless CarPlay can start automatically.
 */
internal class Ntda3BluetoothAutoConnector(
    private val preferredAddress: () -> String,
    private val isCarPlayActive: () -> Boolean,
    private val isSessionConnecting: () -> Boolean,
    private val connectAttempt: (
        preferredAddress: String,
        candidateIndex: Int,
        onDiagnostic: (String) -> Unit,
    ) -> AnwProactiveBluetoothResult,
    private val pollSnapshot: () -> AnwBluetoothSnapshot?,
    private val onSnapshotUpdated: (AnwBluetoothSnapshot) -> Unit = {},
    private val onDialing: (deviceName: String?) -> Unit = {},
    private val onConnected: () -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val schedule: (delayMillis: Long, action: () -> Unit) -> Unit,
    private val sleeper: (Long) -> Unit = Thread::sleep,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryIntervalMillis: Long = DEFAULT_RETRY_INTERVAL_MILLIS,
    private val turningOnRetryMillis: Long = TURNING_ON_RETRY_MILLIS,
    private val postDialPollDelayMillis: Long = POST_DIAL_POLL_DELAY_MILLIS,
    private val postDialPollCount: Int = POST_DIAL_POLL_COUNT,
    private val postDialPollDelaysMillis: List<Long>? = null,
    private val onWaitEnded: (BluetoothWaitStopReason) -> Unit = {},
) {
    private val resolvedPostDialPollDelays: List<Long> = resolvePostDialPollSchedule(
        postDialPollDelaysMillis = postDialPollDelaysMillis,
        postDialPollDelayMillis = postDialPollDelayMillis,
        postDialPollCount = postDialPollCount,
    )
    private val lock = Any()
    private var started = false
    private var generation = 0L
    private var attempts = 0
    private var turningOnChecks = 0
    private var nextCandidateIndex = 0
    private var pendingGateResult: AnwProactiveBluetoothResult? = null

    fun start() {
        val gen: Long
        val pending: AnwProactiveBluetoothResult?
        synchronized(lock) {
            started = true
            attempts = 0
            turningOnChecks = 0
            pending = pendingGateResult
            pendingGateResult = null
            gen = ++generation
        }
        if (pending != null) {
            val preferred = preferredAddress().trim()
            schedule(0L) {
                if (!isCurrent(gen) || isCarPlayActive() || isSessionConnecting()) return@schedule
                handleResult(gen, preferred, pending)
            }
        } else {
            schedule(0L) { runCycle(gen) }
        }
    }

    fun nudge() {
        val gen: Long
        synchronized(lock) {
            if (!started || isCarPlayActive() || isSessionConnecting()) return
            attempts = 0
            turningOnChecks = 0
            gen = ++generation
        }
        schedule(0L) { runCycle(gen) }
    }

    /**
     * Continues observing a non-ready [result] produced by the Stage 0 wireless pre-gate without
     * immediately re-dialing candidate 0, advancing cleanly through post-dial polling and remaining
     * paired devices.
     */
    fun watchAfterGateResult(result: AnwProactiveBluetoothResult) {
        val gen: Long
        val preferred = preferredAddress().trim()
        synchronized(lock) {
            if (!started) {
                pendingGateResult = result
                return
            }
            if (isCarPlayActive() || isSessionConnecting()) return
            pendingGateResult = null
            attempts = 0
            turningOnChecks = 0
            nextCandidateIndex = 0
            gen = ++generation
        }
        schedule(0L) {
            if (!isCurrent(gen) || isCarPlayActive() || isSessionConnecting()) return@schedule
            handleResult(gen, preferred, result)
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            pendingGateResult = null
            generation++
        }
    }

    fun stop() {
        synchronized(lock) {
            started = false
            pendingGateResult = null
            generation++
        }
    }

    private fun isCurrent(gen: Long): Boolean = synchronized(lock) {
        started && generation == gen
    }

    private fun runCycle(gen: Long) {
        if (!isCurrent(gen) || isCarPlayActive()) return

        if (isSessionConnecting()) {
            scheduleIfCurrent(gen, retryIntervalMillis) {
                runCycle(gen)
            }
            return
        }

        val exhausted = synchronized(lock) { attempts >= maxAttempts }
        if (exhausted) {
            onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
            return
        }

        val candidateIdx = synchronized(lock) { nextCandidateIndex }
        val preferred = preferredAddress().trim()
        val result = connectAttempt(preferred, candidateIdx, onDiagnostic)

        if (!isCurrent(gen) || isCarPlayActive()) return

        handleResult(gen, preferred, result)
    }

    private fun handleResult(
        gen: Long,
        preferred: String,
        result: AnwProactiveBluetoothResult,
    ) {
        if (!isCurrent(gen) || isCarPlayActive()) return

        when (result) {
            AnwProactiveBluetoothResult.ServiceUnavailable -> {
                onWaitEnded(BluetoothWaitStopReason.SERVICE_UNAVAILABLE)
                return
            }
            is AnwProactiveBluetoothResult.Connected -> {
                onSnapshotUpdated(result.snapshot)
                onConnected()
                return
            }
            is AnwProactiveBluetoothResult.OtherDeviceConnected -> {
                onSnapshotUpdated(result.snapshot)
                onWaitEnded(BluetoothWaitStopReason.OTHER_DEVICE_CONNECTED)
                return
            }
            AnwProactiveBluetoothResult.BluetoothTurningOn -> {
                val canRetry = synchronized(lock) {
                    turningOnChecks++
                    if (turningOnChecks >= MAX_TURNING_ON_CHECKS) {
                        turningOnChecks = 0
                        attempts++
                        attempts < maxAttempts
                    } else {
                        true
                    }
                }
                if (canRetry) {
                    scheduleIfCurrent(gen, turningOnRetryMillis) {
                        runCycle(gen)
                    }
                } else {
                    onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
                }
                return
            }
            is AnwProactiveBluetoothResult.BluetoothOff -> {
                val canRetry = synchronized(lock) {
                    turningOnChecks = 0
                    attempts++
                    attempts < maxAttempts
                }
                if (canRetry) {
                    scheduleIfCurrent(gen, retryIntervalMillis) {
                        runCycle(gen)
                    }
                } else {
                    onWaitEnded(BluetoothWaitStopReason.BLUETOOTH_OFF)
                }
                return
            }
            is AnwProactiveBluetoothResult.NoKnownDevices -> {
                onSnapshotUpdated(result.snapshot)
                val canRetry = synchronized(lock) {
                    turningOnChecks = 0
                    attempts++
                    attempts < maxAttempts
                }
                if (canRetry) {
                    scheduleIfCurrent(gen, retryIntervalMillis) {
                        runCycle(gen)
                    }
                } else {
                    onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
                }
                return
            }
            is AnwProactiveBluetoothResult.Refused -> {
                onSnapshotUpdated(result.snapshot)
                val canRetry = synchronized(lock) {
                    turningOnChecks = 0
                    attempts++
                    nextCandidateIndex++
                    attempts < maxAttempts
                }
                if (canRetry) {
                    scheduleIfCurrent(gen, retryIntervalMillis) {
                        runCycle(gen)
                    }
                } else {
                    onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
                }
                return
            }
            is AnwProactiveBluetoothResult.Dialing -> {
                onSnapshotUpdated(result.snapshot)
                val count = result.candidateCount.coerceAtLeast(1)
                val canRetry = synchronized(lock) {
                    turningOnChecks = 0
                    attempts++
                    nextCandidateIndex = if (result.alreadyConnecting) {
                        result.candidateIndex
                    } else {
                        (result.candidateIndex + 1) % count
                    }
                    attempts < maxAttempts
                }
                if (!isSessionConnecting()) {
                    onDialing(result.name)
                    var elapsedPolledMillis = 0L
                    for (delayMillis in resolvedPostDialPollDelays) {
                        try {
                            sleeper(delayMillis)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                        elapsedPolledMillis += delayMillis
                        if (!isCurrent(gen) || isCarPlayActive() || isSessionConnecting()) return
                        val snap = pollSnapshot()
                        if (!isCurrent(gen) || isCarPlayActive() || isSessionConnecting()) return
                        if (snap != null) {
                            onSnapshotUpdated(snap)
                            val addr = snap.connectedAddress
                            val currentPreferred = preferredAddress().trim()
                            if (!addr.isNullOrBlank()) {
                                if (currentPreferred.isEmpty() || sameAnwBluetoothAddress(addr, currentPreferred)) {
                                    onConnected()
                                    return
                                }
                                onDiagnostic("ANW BT auto-connect: other phone ($addr) connected instead of $currentPreferred")
                                onWaitEnded(BluetoothWaitStopReason.OTHER_DEVICE_CONNECTED)
                                return
                            }
                        }
                    }
                    if (canRetry) {
                        val remainingDelay =
                            (retryIntervalMillis - elapsedPolledMillis)
                                .coerceAtLeast(MIN_POST_POLL_DELAY_MILLIS)
                        scheduleIfCurrent(gen, remainingDelay) {
                            runCycle(gen)
                        }
                    } else {
                        onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
                    }
                } else if (canRetry) {
                    scheduleIfCurrent(gen, retryIntervalMillis) {
                        runCycle(gen)
                    }
                } else {
                    onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
                }
            }
        }
    }

    private fun scheduleIfCurrent(gen: Long, delayMillis: Long, action: () -> Unit) {
        if (!isCurrent(gen) || isCarPlayActive()) return
        schedule(delayMillis, action)
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 20
        const val DEFAULT_RETRY_INTERVAL_MILLIS = 15_000L
        const val TURNING_ON_RETRY_MILLIS = 2_000L

        /**
         * Adaptive post-dial polling schedule totaling 10,000 ms (matching the prior 5 x 2,000 ms
         * budget) so fast-connecting phones are detected in 300-700 ms instead of waiting 2,000 ms.
         */
        val DEFAULT_POST_DIAL_POLL_DELAYS_MILLIS: List<Long> = listOf(
            300L,
            400L,
            500L,
            800L,
            1_000L,
            1_500L,
            2_000L,
            2_000L,
            1_500L,
        )
        const val POST_DIAL_POLL_DELAY_MILLIS = 2_000L
        const val POST_DIAL_POLL_COUNT = 9
        private const val MAX_TURNING_ON_CHECKS = 5
        private const val MIN_POST_POLL_DELAY_MILLIS = 1_000L

        internal fun resolvePostDialPollSchedule(
            postDialPollDelaysMillis: List<Long>?,
            postDialPollDelayMillis: Long,
            postDialPollCount: Int,
        ): List<Long> {
            if (postDialPollDelaysMillis != null) {
                return postDialPollDelaysMillis.map { it.coerceAtLeast(0L) }
            }
            val count = postDialPollCount.coerceAtLeast(0)
            if (postDialPollDelayMillis != POST_DIAL_POLL_DELAY_MILLIS) {
                val fixed = postDialPollDelayMillis.coerceAtLeast(0L)
                return List(count) { fixed }
            }
            if (count == DEFAULT_POST_DIAL_POLL_DELAYS_MILLIS.size) {
                return DEFAULT_POST_DIAL_POLL_DELAYS_MILLIS
            }
            if (count == 0) return emptyList()
            val tail = DEFAULT_POST_DIAL_POLL_DELAYS_MILLIS.last()
            return List(count) { index ->
                DEFAULT_POST_DIAL_POLL_DELAYS_MILLIS.getOrElse(index) { tail }
            }
        }
    }
}
