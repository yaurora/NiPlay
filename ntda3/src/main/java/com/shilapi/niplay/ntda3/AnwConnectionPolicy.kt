package com.shilapi.niplay.ntda3

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.UUID

internal const val ANW_BT_MODE_OVERRIDE_PATH = "/data/local/tmp/niplay-bt-mode"
internal const val ANW_PAIRING_PROMPT_HINT = "confirm the CarPlay pairing prompt on your iPhone"
internal const val ANW_SOCKET_SLOT_COUNT = 30

/** Native `libAnwManagerS.so` error code `0x7d6` returned when a Socket slot is empty/freed. */
internal const val ANW_QUERY_STATUS_SLOT_MISSING = 2006

// ROLE_LADDER is the default when no valid mode token is configured in ANW_BT_MODE_OVERRIDE_PATH.
internal enum class AnwBluetoothMode {
    LISTEN_SPP,
    LISTEN_SOCKET,
    CLIENT,
    ROLE_LADDER,
}

internal fun selectAnwBluetoothMode(
    readOverride: (String) -> String? = { path ->
        runCatching { File(path).takeIf { it.isFile }?.readText() }.getOrNull()
    },
): AnwBluetoothMode = when (readOverride(ANW_BT_MODE_OVERRIDE_PATH)?.trim()?.uppercase(Locale.US)) {
    "LISTEN_SPP" -> AnwBluetoothMode.LISTEN_SPP
    "LISTEN_SOCKET" -> AnwBluetoothMode.LISTEN_SOCKET
    "CLIENT" -> AnwBluetoothMode.CLIENT
    else -> AnwBluetoothMode.ROLE_LADDER
}

/**
 * CLIENT first: the one run that actually reached iAP2 identification on the bench (2026-11-08) was
 * a plain client connect to the paired iPhone while the phone was initiating CarPlay. The two listen
 * rungs cost 20 s before the client is even tried, and in that window the phone gives up — keep them
 * as fallbacks for a firmware that wants the accessory to be the SPP/L2CAP server.
 */
internal val ANW_ROLE_LADDER = listOf(
    AnwBluetoothMode.CLIENT,
    AnwBluetoothMode.LISTEN_SPP,
    AnwBluetoothMode.LISTEN_SOCKET,
)

internal data class AnwRoleAttemptResult<T>(
    val connection: T?,
    val result: String,
    val index: Int,
    val outcome: AnwRoleOutcome = AnwRoleOutcome.FAILED,
)

internal data class AnwRoleLadderSuccess<T>(
    val value: T,
    val mode: AnwBluetoothMode,
    val attempts: List<AnwRoleAttemptResult<T>>,
)

// Each segment reports its own result/index; the ladder stops at the first segment that connected.
internal fun <T> runAnwRoleLadder(
    attempt: (AnwBluetoothMode, Long) -> AnwRoleAttemptResult<T>,
    timeoutForMode: (AnwBluetoothMode) -> Long = { 10_000L },
    nowMillis: () -> Long = ::monotonicNowMillis,
    onSegment: (String) -> Unit = {},
): AnwRoleLadderSuccess<T> {
    val startedAtMillis = nowMillis()
    val attempts = mutableListOf<AnwRoleAttemptResult<T>>()
    for (mode in ANW_ROLE_LADDER) {
        val segmentStartedAtMillis = nowMillis()
        val result = attempt(mode, timeoutForMode(mode))
        attempts += result
        AnwDiagnostics.report {
            onSegment(
                AnwDiagnostics.segment(
                    mode,
                    result.outcome,
                    result.connection?.let { result.index },
                    nowMillis() - segmentStartedAtMillis,
                ),
            )
        }
        if (result.connection != null) {
            return AnwRoleLadderSuccess(result.connection, mode, attempts.toList())
        }
    }
    val elapsedMillis = nowMillis() - startedAtMillis
    throw IOException(
        "ANW role ladder exhausted after=${formatAnwElapsed(elapsedMillis)}: " +
            ANW_ROLE_LADDER.zip(attempts) { mode, attemptResult ->
                "role=${mode.name} result=${attemptResult.result} index=${attemptResult.index}"
            }.joinToString("; ") +
            "; confirm the CarPlay prompt on your iPhone",
    )
}

private fun formatAnwElapsed(elapsedMillis: Long): String {
    val wholeSeconds = elapsedMillis / 1_000
    val tenths = (elapsedMillis % 1_000) / 100
    return if (tenths == 0L) "${wholeSeconds}s" else "$wholeSeconds.${tenths}s"
}

internal enum class AnwTransportFamily(val label: String, val profileType: Int) {
    SOCKET("Socket", 17),
    SPP("SPP", 4),
}

internal enum class AnwUuidEncoding {
    GUID,
}

internal data class AnwConnectionRoute(
    val family: AnwTransportFamily,
    val encoding: AnwUuidEncoding,
) {
    val diagnostic: String get() = "${family.label}+${encoding.name}"
}

/**
 * Stock HSAE `AnwManagerS` expects Microsoft mixed-endian GUID byte order on both Socket and SPP;
 * feeding RFC byte order into `ANWBT_SPPInit` poisons process-global `m_bSPPInit` with the wrong
 * UUID bytes.
 */
internal val ANW_CONNECTION_ROUTES = listOf(
    AnwConnectionRoute(AnwTransportFamily.SOCKET, AnwUuidEncoding.GUID),
    AnwConnectionRoute(AnwTransportFamily.SPP, AnwUuidEncoding.GUID),
)

internal fun uuidToBytes(uuid: UUID): ByteArray {
    val bytes = ByteArray(16)
    var mostSignificantBits = uuid.mostSignificantBits
    var leastSignificantBits = uuid.leastSignificantBits
    for (index in 7 downTo 0) {
        bytes[index] = mostSignificantBits.toByte()
        bytes[index + 8] = leastSignificantBits.toByte()
        mostSignificantBits = mostSignificantBits ushr 8
        leastSignificantBits = leastSignificantBits ushr 8
    }
    return bytes
}

internal fun uuidToGuidBytes(uuid: UUID): ByteArray {
    val rfc = uuidToBytes(uuid)
    return byteArrayOf(
        rfc[3], rfc[2], rfc[1], rfc[0],
        rfc[5], rfc[4],
        rfc[7], rfc[6],
        rfc[8], rfc[9], rfc[10], rfc[11], rfc[12], rfc[13], rfc[14], rfc[15],
    )
}

internal data class AnwConnectAttemptResult(val status: Int, val index: Int)

internal data class AnwConnectedRoute(val route: AnwConnectionRoute, val index: Int)

internal fun connectAnwWithFallback(
    attempt: (AnwConnectionRoute, Long) -> AnwConnectAttemptResult,
    nowMillis: () -> Long = ::monotonicNowMillis,
    perAttemptTimeoutMillis: Long = 3_000,
    totalBudgetMillis: Long = 10_000,
    onRoute: (String) -> Unit = {},
): AnwConnectedRoute {
    val startedAtMillis = nowMillis()
    val diagnostics = mutableListOf<String>()
    for (route in ANW_CONNECTION_ROUTES) {
        val attemptStartedAtMillis = nowMillis()
        val remainingMillis = totalBudgetMillis - (nowMillis() - startedAtMillis)
        if (remainingMillis <= 0) {
            diagnostics += "${route.diagnostic} error=TimeoutException: " +
                "total budget ${totalBudgetMillis}ms exhausted"
            AnwDiagnostics.report {
                onRoute(AnwDiagnostics.connect("client", route, result = null, elapsedMs = 0L,
                    budgetSkipped = true))
            }
            continue
        }
        try {
            val result = attempt(route, minOf(perAttemptTimeoutMillis, remainingMillis))
            if (result.status >= 0 && result.index >= 0) {
                val elapsedMs = nowMillis() - attemptStartedAtMillis
                AnwDiagnostics.report {
                    onRoute(AnwDiagnostics.connect("client", route, result, elapsedMs = elapsedMs))
                }
                return AnwConnectedRoute(route, result.index)
            }
            diagnostics += "${route.diagnostic} status=${result.status} index=${result.index}"
            val elapsedMs = nowMillis() - attemptStartedAtMillis
            AnwDiagnostics.report {
                onRoute(AnwDiagnostics.connect("client", route, result, elapsedMs = elapsedMs))
            }
        } catch (error: Exception) {
            diagnostics += "${route.diagnostic} error=${error.javaClass.simpleName}: ${error.message}"
            val elapsedMs = nowMillis() - attemptStartedAtMillis
            AnwDiagnostics.report {
                onRoute(AnwDiagnostics.connect("client", route, result = null, error = error,
                    elapsedMs = elapsedMs))
            }
        }
    }
    throw IOException("ANW RFCOMM connect failed: ${diagnostics.joinToString("; ")}")
}

internal const val ANW_CLIENT_TOTAL_BUDGET_MILLIS = 20_000L
internal const val ANW_CLIENT_ROUTE_READY_CAP_MILLIS = 10_000L

/**
 * Tries each client route (`Socket+GUID`, then `SPP+GUID`) through BOTH vendor connect and async
 * readiness (`nConnectStatus == 1` + address self-check). Because `ANWBT_SocketConnect` returns
 * synchronously with `status=1, index>=0` before native `SocketConnectProc` connects, an async
 * `queryStatus=2006` or timeout cleans up that slot before falling back to `SPP+GUID`.
 */
internal fun <T> connectAnwClientRoutes(
    routes: List<AnwConnectionRoute> = ANW_CONNECTION_ROUTES,
    totalBudgetMillis: Long = ANW_CLIENT_TOTAL_BUDGET_MILLIS,
    connectAttemptTimeoutMillis: Long = 3_000L,
    routeReadyCapMillis: Long = ANW_CLIENT_ROUTE_READY_CAP_MILLIS,
    nowMillis: () -> Long = ::monotonicNowMillis,
    isCancelled: () -> Boolean = { false },
    attemptConnect: (AnwConnectionRoute, Long) -> AnwConnectAttemptResult,
    awaitReadyAndBuild: (AnwConnectionRoute, Int, Long) -> T,
    cleanupFailedRoute: (AnwConnectionRoute, Int) -> Unit,
    onRoute: (String) -> Unit = {},
    onRouteFailedBeforeFallback: ((AnwConnectionRoute, IOException) -> Boolean)? = null,
): T {
    val startedAtMillis = nowMillis()
    val diagnostics = mutableListOf<String>()
    var lastReadyFailure: IOException? = null
    for ((position, route) in routes.withIndex()) {
        var routeRetried = false
        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("ANW bootstrap cancelled")
            }
            val attemptStartedAtMillis = nowMillis()
            val remainingMillis = totalBudgetMillis - (nowMillis() - startedAtMillis)
            if (remainingMillis <= 0L) {
                diagnostics += "${route.diagnostic} error=TimeoutException: " +
                    "total budget ${totalBudgetMillis}ms exhausted"
                AnwDiagnostics.report {
                    onRoute(AnwDiagnostics.connect("client", route, result = null, elapsedMs = 0L,
                        budgetSkipped = true))
                }
                break
            }
            var connectFailure: IOException? = null
            val connectedIndex = try {
                val result = attemptConnect(route, minOf(connectAttemptTimeoutMillis, remainingMillis))
                val elapsedMs = nowMillis() - attemptStartedAtMillis
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    if (result.status >= 0 && result.index >= 0) {
                        runCatching { cleanupFailedRoute(route, result.index) }
                    }
                    throw InterruptedIOException("ANW bootstrap cancelled")
                }
                if (result.status < 0 || result.index < 0) {
                    val detail = "${route.diagnostic} status=${result.status} index=${result.index}"
                    diagnostics += detail
                    AnwDiagnostics.report {
                        onRoute(AnwDiagnostics.connect("client", route, result, elapsedMs = elapsedMs))
                    }
                    connectFailure = IOException(detail)
                    -1
                } else {
                    AnwDiagnostics.report {
                        onRoute(AnwDiagnostics.connect("client", route, result, elapsedMs = elapsedMs))
                    }
                    result.index
                }
            } catch (error: Exception) {
                if (error is InterruptedIOException) throw error
                if (error is InterruptedException || isCancelled() || Thread.currentThread().isInterrupted) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    throw InterruptedIOException("ANW bootstrap cancelled").apply { initCause(error) }
                }
                val detail = "${route.diagnostic} error=${error.javaClass.simpleName}: ${error.message}"
                diagnostics += detail
                val elapsedMs = nowMillis() - attemptStartedAtMillis
                AnwDiagnostics.report {
                    onRoute(AnwDiagnostics.connect("client", route, result = null, error = error,
                        elapsedMs = elapsedMs))
                }
                connectFailure = error as? IOException ?: IOException(detail, error)
                -1
            }

            if (connectFailure != null) {
                if (!routeRetried && !isCancelled() && !Thread.currentThread().isInterrupted &&
                    onRouteFailedBeforeFallback?.invoke(route, connectFailure) == true
                ) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("ANW bootstrap cancelled")
                    }
                    routeRetried = true
                    continue
                }
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("ANW bootstrap cancelled")
                }
                break
            }

            if (isCancelled() || Thread.currentThread().isInterrupted) {
                runCatching { cleanupFailedRoute(route, connectedIndex) }
                throw InterruptedIOException("ANW bootstrap cancelled")
            }
            val remainingAfterConnect = (totalBudgetMillis - (nowMillis() - startedAtMillis)).coerceAtLeast(1L)
            val readyTimeout = if (position < routes.lastIndex) {
                minOf(routeReadyCapMillis, remainingAfterConnect)
            } else {
                remainingAfterConnect
            }
            try {
                return awaitReadyAndBuild(route, connectedIndex, readyTimeout)
            } catch (error: Throwable) {
                runCatching { cleanupFailedRoute(route, connectedIndex) }
                if (error is InterruptedIOException) throw error
                if (error is InterruptedException || isCancelled() || Thread.currentThread().isInterrupted) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    throw InterruptedIOException("ANW bootstrap cancelled").apply { initCause(error) }
                }
                val ioError = error as? IOException
                    ?: IOException(error.message ?: error.javaClass.simpleName, error)
                lastReadyFailure = ioError
                diagnostics += "${route.diagnostic} readyFailed=${ioError.message}"
                if (!routeRetried && !isCancelled() && !Thread.currentThread().isInterrupted &&
                    onRouteFailedBeforeFallback?.invoke(route, ioError) == true
                ) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("ANW bootstrap cancelled")
                    }
                    routeRetried = true
                    continue
                }
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("ANW bootstrap cancelled")
                }
                break
            }
        }
    }
    throw anwLinkWaitFailure(
        IOException("ANW RFCOMM connect failed: ${diagnostics.joinToString("; ")}", lastReadyFailure),
    )
}

internal fun awaitAnwLinkReady(
    timeoutMillis: Long = 20_000,
    pollIntervalMillis: Long = 50,
    nowMillis: () -> Long = ::monotonicNowMillis,
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    readStatus: () -> Int,
    onWaiting: () -> Unit = {},
    onPoll: (poll: Int, status: Int) -> Unit = { _, _ -> },
    onOutcome: (polls: Int, error: Throwable?) -> Unit = { _, _ -> },
    abortReason: () -> String? = { null },
    isCancelled: () -> Boolean = { false },
): Int {
    val startedAtMillis = nowMillis()
    onWaiting()
    var poll = 0
    var lastStatus = 0
    while (true) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            val cancelled = InterruptedIOException("ANW bootstrap cancelled")
            AnwDiagnostics.report { onOutcome(poll, cancelled) }
            throw cancelled
        }
        if (poll > 0 && nowMillis() - startedAtMillis >= timeoutMillis) break
        poll += 1
        lastStatus = readStatus()
        onPoll(poll, lastStatus)
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            val cancelled = InterruptedIOException("ANW bootstrap cancelled")
            AnwDiagnostics.report { onOutcome(poll, cancelled) }
            throw cancelled
        }
        if (lastStatus == 1) {
            AnwDiagnostics.report { onOutcome(poll, null) }
            return poll
        }
        abortReason()?.let { reason ->
            val aborted = IOException(reason)
            AnwDiagnostics.report { onOutcome(poll, aborted) }
            throw aborted
        }
        val remainingMillis = timeoutMillis - (nowMillis() - startedAtMillis)
        if (remainingMillis <= 0) break
        try {
            sleep(minOf(pollIntervalMillis, remainingMillis))
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            val interrupted = InterruptedIOException("ANW link wait interrupted").apply { initCause(error) }
            AnwDiagnostics.report { onOutcome(poll, interrupted) }
            throw interrupted
        }
    }
    val timeout = IOException(
        "ANW link not ready after ${timeoutMillis}ms; lastConnectStatus=$lastStatus; " +
            ANW_PAIRING_PROMPT_HINT,
    )
    AnwDiagnostics.report { onOutcome(poll, timeout) }
    throw timeout
}

internal data class AnwVendorWriteResult(val status: Int, val written: Int)

internal fun writeAnwWithRetry(
    family: AnwTransportFamily,
    length: Int,
    isReady: () -> Boolean,
    write: () -> AnwVendorWriteResult,
    isLinkAlive: () -> Boolean = { true },
    timeoutMillis: Long = 20_000,
    nowMillis: () -> Long = ::monotonicNowMillis,
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    onRetry: (retry: Int, delayMillis: Long, result: AnwVendorWriteResult) -> Unit = { _, _, _ -> },
): AnwVendorWriteResult {
    if (!isReady()) {
        throw IOException("ANW link is not ready; confirm the CarPlay pairing prompt on your iPhone")
    }
    val startedAtMillis = nowMillis()
    var retries = 0
    while (true) {
        val result = write()
        if (result.status >= 0 && result.written == length) return result
        if (!isReady() || !isLinkAlive()) {
            throw IOException(
                "ANW ${family.label} link disconnected during write " +
                    "status=${result.status} written=${result.written}/$length",
            )
        }
        val remainingMillis = timeoutMillis - (nowMillis() - startedAtMillis)
        val delayMillis = when (retries) {
            0 -> 200L
            1 -> 500L
            2 -> 1_000L
            else -> 2_000L
        }
        if (remainingMillis <= delayMillis) {
            throw IOException(
                "ANW ${family.label} write failed after $retries retries " +
                    "status=${result.status} written=${result.written}/$length",
            )
        }
        retries += 1
        onRetry(retries, delayMillis, result)
        try {
            sleep(delayMillis)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("ANW ${family.label} write interrupted", error)
        }
    }
}

private fun monotonicNowMillis(): Long = System.nanoTime() / 1_000_000L

/**
 * One ANW device-info query: Socket `SocketConnectInfo` or SPP out-parameters. [nConnectStatus] is
 * null when the firmware's info object has no such field — absent state is not a reported status.
 */
internal data class AnwDeviceSnapshot(
    val queryStatus: Int,
    val address: String,
    val nConnectStatus: Int?,
    val uuidBytes: ByteArray? = null,
    val channel: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnwDeviceSnapshot) return false
        return queryStatus == other.queryStatus &&
            address == other.address &&
            nConnectStatus == other.nConnectStatus &&
            uuidBytes.contentEqualsNullable(other.uuidBytes) &&
            channel == other.channel
    }

    override fun hashCode(): Int {
        var result = queryStatus
        result = 31 * result + address.hashCode()
        result = 31 * result + (nConnectStatus ?: 0)
        result = 31 * result + (uuidBytes?.contentHashCode() ?: 0)
        result = 31 * result + (channel ?: 0)
        return result
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
    when {
        this === other -> true
        this == null || other == null -> false
        else -> this.contentEquals(other)
    }

internal fun isMatchingCarPlaySocketSlot(
    snapshot: AnwDeviceSnapshot,
    targetAddress: String?,
    carPlayUuid: UUID,
): Boolean {
    val slotUuid = snapshot.uuidBytes ?: return false
    val matchesUuid =
        slotUuid.contentEquals(uuidToGuidBytes(carPlayUuid)) ||
            slotUuid.contentEquals(uuidToBytes(carPlayUuid))
    if (!matchesUuid) return false
    return targetAddress.isNullOrBlank() ||
        snapshot.address.isBlank() ||
        targetAddress.equals(snapshot.address, ignoreCase = true)
}

internal enum class AnwSlotScanReason {
    FIRST_CONNECT,
    UNCLEAN_PREVIOUS_STATE,
    CONFLICT_RETRY,
}

internal data class AnwSlotScanDecision(
    val shouldScan: Boolean,
    val reason: AnwSlotScanReason?,
)

internal data class AnwOrphanSlotScanResult(
    val matched: Int,
    val reclaimed: Int,
    val timedOut: Int,
    val queryErrors: Int,
) {
    val isClean: Boolean
        get() = timedOut == 0 && queryErrors == 0
}

/**
 * Tracks process-scoped cleanliness of `AnwSdkService`'s 30-slot Socket table (`0..29`).
 *
 * `AnwSdkService` has no client `DeathRecipient` (`PROTOCOL_SUPPORT.md`), so the first connect of
 * a process must scan all 30 slots to clear orphans left by a previous dead process. Once a full
 * scan completes cleanly and subsequent owned Socket slots are confirmed released on disconnect,
 * routine reconnects skip the redundant 30-slot serial IPC scan. Any abnormal teardown, Binder
 * disconnect, or Socket connect/2006 conflict dirties state and triggers an on-demand full scan.
 */
internal class AnwOrphanSlotScanPolicy {
    private val lock = Any()
    private var initialized = false
    private var clean = false

    fun decideBeforeConnect(): AnwSlotScanDecision = synchronized(lock) {
        when {
            !initialized -> AnwSlotScanDecision(shouldScan = true, reason = AnwSlotScanReason.FIRST_CONNECT)
            !clean -> AnwSlotScanDecision(shouldScan = true, reason = AnwSlotScanReason.UNCLEAN_PREVIOUS_STATE)
            else -> AnwSlotScanDecision(shouldScan = false, reason = null)
        }
    }

    fun recordFullScanResult(succeeded: Boolean, timedOutSlots: Int = 0, queryErrors: Int = 0) =
        synchronized(lock) {
            if (succeeded && timedOutSlots == 0 && queryErrors == 0) {
                initialized = true
                clean = true
            } else {
                clean = false
            }
        }

    fun recordSocketConnectStarted() = synchronized(lock) {
        clean = false
    }

    fun recordSocketDisconnectOutcome(
        hadSocketLinks: Boolean,
        allConfirmedReleased: Boolean,
        allowMarkClean: Boolean,
    ) = synchronized(lock) {
        if (!hadSocketLinks) return@synchronized
        clean = allowMarkClean && initialized && allConfirmedReleased
    }

    fun markDirty() = synchronized(lock) {
        clean = false
    }

    fun shouldRunConflictRecoveryScan(
        skippedPreScan: Boolean,
        alreadyRetriedAfterScan: Boolean,
        errorOrConflict: Boolean,
    ): Boolean = synchronized(lock) {
        if (errorOrConflict) {
            clean = false
        }
        skippedPreScan && !alreadyRetriedAfterScan && errorOrConflict
    }

    fun reset() = synchronized(lock) {
        initialized = false
        clean = false
    }
}

/**
 * Scans `AnwSdkService`'s global Socket slot table (`0..29`) and disconnects any unowned CarPlay
 * slot left occupied after an earlier client process died without closing its link.
 */
internal fun releaseOrphanedCarPlaySocketSlots(
    targetAddress: String?,
    carPlayUuid: UUID,
    ownedIndices: Set<Int> = emptySet(),
    querySlot: (Int) -> AnwDeviceSnapshot,
    disconnectSlot: (Int) -> Unit,
    onDiagnostic: (String) -> Unit,
    disconnectWaitTimeoutMillis: Long = 3_000L,
    pollIntervalMillis: Long = 50L,
    nowMillis: () -> Long = ::monotonicNowMillis,
    sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
): Int = releaseOrphanedCarPlaySocketSlotsWithResult(
    targetAddress = targetAddress,
    carPlayUuid = carPlayUuid,
    ownedIndices = ownedIndices,
    querySlot = querySlot,
    disconnectSlot = disconnectSlot,
    onDiagnostic = onDiagnostic,
    disconnectWaitTimeoutMillis = disconnectWaitTimeoutMillis,
    pollIntervalMillis = pollIntervalMillis,
    nowMillis = nowMillis,
    sleepMillis = sleepMillis,
).reclaimed

internal fun releaseOrphanedCarPlaySocketSlotsWithResult(
    targetAddress: String?,
    carPlayUuid: UUID,
    ownedIndices: Set<Int> = emptySet(),
    querySlot: (Int) -> AnwDeviceSnapshot,
    disconnectSlot: (Int) -> Unit,
    onDiagnostic: (String) -> Unit,
    disconnectWaitTimeoutMillis: Long = 3_000L,
    pollIntervalMillis: Long = 50L,
    nowMillis: () -> Long = ::monotonicNowMillis,
    sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
): AnwOrphanSlotScanResult {
    val pending = mutableListOf<Int>()
    var queryErrors = 0
    for (slot in 0 until ANW_SOCKET_SLOT_COUNT) {
        if (slot in ownedIndices) continue
        val snapshot = runCatching { querySlot(slot) }.getOrElse { err ->
            queryErrors += 1
            onDiagnostic("ANW slot scan skipped slot=$slot error=${err.message}")
            continue
        }
        if (snapshot.queryStatus == ANW_QUERY_STATUS_SLOT_MISSING || snapshot.queryStatus < 0) continue
        val matches = isMatchingCarPlaySocketSlot(snapshot, targetAddress, carPlayUuid)
        onDiagnostic(
            "ANW unowned occupied socket slot=$slot queryStatus=${snapshot.queryStatus} " +
                "addr=${snapshot.address.ifBlank { "<blank>" }} channel=${snapshot.channel} " +
                "connectStatus=${snapshot.nConnectStatus} matchesCarPlay=$matches"
        )
        if (!matches) continue
        runCatching { disconnectSlot(slot) }.onFailure { err ->
            onDiagnostic("ANW orphan disconnect failed slot=$slot error=${err.message}")
        }
        pending += slot
    }
    if (pending.isEmpty()) {
        return AnwOrphanSlotScanResult(
            matched = 0,
            reclaimed = 0,
            timedOut = 0,
            queryErrors = queryErrors,
        )
    }

    var timedOutCount = 0
    val reclaimed = awaitAnwSlotsReleased(
        slots = pending,
        timeoutMillis = disconnectWaitTimeoutMillis,
        pollIntervalMillis = pollIntervalMillis,
        nowMillis = nowMillis,
        sleepMillis = sleepMillis,
        isReleased = { slot ->
            val status = runCatching { querySlot(slot).queryStatus }
                .getOrDefault(ANW_QUERY_STATUS_SLOT_MISSING)
            if (status == ANW_QUERY_STATUS_SLOT_MISSING || status < 0) {
                onDiagnostic("ANW orphaned socket slot released slot=$slot queryStatus=$status")
                true
            } else {
                false
            }
        },
        onTimeout = { remaining ->
            timedOutCount = remaining.size
            onDiagnostic("ANW orphaned socket slot release timed out slots=$remaining")
        },
    )
    return AnwOrphanSlotScanResult(
        matched = pending.size,
        reclaimed = reclaimed,
        timedOut = timedOutCount,
        queryErrors = queryErrors,
    )
}

/**
 * Polls [isReleased] across [slots] up to [timeoutMillis] so asynchronous native
 * `ANWBT_*Disconnect` teardown finishes freeing its slot before a subsequent connect runs.
 */
internal fun <K> awaitAnwSlotsReleased(
    slots: List<K>,
    timeoutMillis: Long = 1_500L,
    pollIntervalMillis: Long = 50L,
    nowMillis: () -> Long = ::monotonicNowMillis,
    sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
    isReleased: (K) -> Boolean,
    onTimeout: (Set<K>) -> Unit = {},
): Int {
    if (slots.isEmpty()) return 0
    val deadline = nowMillis() + timeoutMillis.coerceAtLeast(0L)
    val remaining = slots.toMutableSet()
    while (remaining.isNotEmpty()) {
        val iter = remaining.iterator()
        while (iter.hasNext()) {
            if (isReleased(iter.next())) iter.remove()
        }
        if (remaining.isEmpty() || nowMillis() >= deadline) break
        if (pollIntervalMillis > 0L) {
            try {
                sleepMillis(pollIntervalMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }
    if (remaining.isNotEmpty()) {
        onTimeout(remaining.toSet())
    }
    return slots.size - remaining.size
}
