package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.anwsdk.service.IAnwSPPDataCallBack
import com.anwsdk.service.IAnwSocketDataCallBack
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Field
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// One tag for the malformed-parcel warnings and the structured evidence lines.
private const val ANW_TAG = AnwDiagnostics.TAG

/** A blank report is inconclusive (service fills nothing), not a mismatch; non-blank must match. */
internal fun anwAddressesMatch(expected: String, reported: String): Boolean {
    if (expected.isBlank() || reported.isBlank()) return true
    fun normalize(value: String) = value.filter { it != ':' }.uppercase()
    return normalize(expected) == normalize(reported)
}

/** Listen state: index -1 accepts any frame of the armed family until the first frame fixes it. */
internal fun acceptsAnwFrame(activeIndex: Int, index: Int): Boolean =
    activeIndex < 0 || index == activeIndex

/** Initial transport family selected when binding/connecting in [mode]. */
internal fun initialAnwFamily(mode: AnwBluetoothMode): AnwTransportFamily = when (mode) {
    AnwBluetoothMode.LISTEN_SOCKET,
    AnwBluetoothMode.CLIENT,
    AnwBluetoothMode.ROLE_LADDER,
    -> AnwTransportFamily.SOCKET
    AnwBluetoothMode.LISTEN_SPP -> AnwTransportFamily.SPP
}

internal class AnwInboundLink {
    @Volatile private var fixedFamily: AnwTransportFamily? = null
    @Volatile private var fixedIndex = -1

    @Volatile var isReady = false

    fun activeIndex(): Int = fixedIndex

    fun activeFamily(): AnwTransportFamily? = fixedFamily

    fun accepts(index: Int): Boolean = acceptsAnwFrame(fixedIndex, index)

    fun accepts(family: AnwTransportFamily, index: Int): Boolean {
        val currentFamily = fixedFamily
        val currentIndex = fixedIndex
        return (currentFamily == null || currentFamily == family) && acceptsAnwFrame(currentIndex, index)
    }

    /** CLIENT fixes the connect() result index directly; an early frame must not fix it. */
    @Synchronized fun fix(index: Int) {
        if (fixedIndex < 0) fixedIndex = index
    }

    /** CLIENT fixes the connect() result family and index directly; an early frame must not fix it. */
    @Synchronized fun fix(family: AnwTransportFamily, index: Int) {
        if (fixedIndex < 0) {
            fixedFamily = family
            fixedIndex = index
        }
    }

    /** LISTEN: true only for the first frame, which fixes the index for later writes. */
    @Synchronized fun fixIfFirst(index: Int): Boolean {
        if (fixedIndex >= 0) return false
        fixedIndex = index
        return true
    }

    /** LISTEN: true only for the first frame, which fixes family and index for later writes. */
    @Synchronized fun fixIfFirst(family: AnwTransportFamily, index: Int): Boolean {
        if (fixedIndex >= 0) return false
        fixedFamily = family
        fixedIndex = index
        return true
    }
}

/** Diagnostic messages exposed by [AnwSocketClient] remain concise English for logs and UI fallbacks. */
internal fun anwLinkWaitFailure(cause: IOException): IOException =
    when {
        cause is InterruptedIOException -> cause
        cause.message?.contains(ANW_PAIRING_PROMPT_HINT) == true -> cause
        else -> IOException("${cause.message}; $ANW_PAIRING_PROMPT_HINT", cause)
    }

internal fun anwNoInboundFrameTimeout(mode: AnwBluetoothMode, timeoutMillis: Long): String =
    "ANW $mode no inbound frame after ${timeoutMillis}ms; confirm the CarPlay prompt on your iPhone"

private class AnwNoInboundFrameException(message: String) : IOException(message)

/**
 * ANW PhoneLink RFCOMM transport for wireless CarPlay, over the stock AnwSdkService binder.
 *
 * Roles (policy `AnwBluetoothMode`): LISTEN_SPP / LISTEN_SOCKET / CLIENT can be overridden by debug
 * mode; ROLE_LADDER walks CLIENT -> SPP listen -> Socket listen, driven by `runAnwRoleLadder`. A
 * link is only usable after it is *ready*: CLIENT after the live Socket/SPP device query reports
 * `nConnectStatus == 1`, LISTEN after the first inbound frame. No byte is written to the vendor
 * stack before that; writes then go through `writeAnwWithRetry` and fail fast if the link drops.
 */
internal data class AnwBluetoothLaunchHint(
    val address: String,
    val verifiedAtMillis: Long,
)

internal const val LAUNCH_HINT_FRESHNESS_MS = 30_000L

internal fun isFreshAnwLaunchHint(
    hint: AnwBluetoothLaunchHint?,
    effectivePreferred: String,
    nowMillis: Long,
    freshnessMs: Long = LAUNCH_HINT_FRESHNESS_MS,
): Boolean {
    if (hint == null || hint.address.isBlank()) return false
    val ageMillis = nowMillis - hint.verifiedAtMillis
    if (ageMillis < 0L || ageMillis > freshnessMs) return false
    return effectivePreferred.isEmpty() || sameAnwBluetoothAddress(hint.address, effectivePreferred)
}

internal fun resolveAnwRemoteAddressWithHint(
    hint: AnwBluetoothLaunchHint?,
    effectivePreferred: String,
    nowMillis: Long,
    requirePowered: () -> Unit,
    saveConnectedAddress: (String) -> Unit,
    onStatus: (String) -> Unit,
    fallbackLookup: () -> String,
    freshnessMs: Long = LAUNCH_HINT_FRESHNESS_MS,
): String {
    if (isFreshAnwLaunchHint(hint, effectivePreferred, nowMillis, freshnessMs)) {
        val verifiedAddress = requireNotNull(hint).address.trim()
        requirePowered()
        saveConnectedAddress(verifiedAddress)
        onStatus("ANW Stage-0 verified target $verifiedAddress reused")
        return verifiedAddress
    }
    return fallbackLookup()
}

internal class AnwSocketClient(
    private val context: Context,
    private val mode: AnwBluetoothMode,
    private val onStatus: (String) -> Unit = { Log.i(ANW_TAG, it) },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val preferredAddress: () -> String = { "" },
    private val bindTimeoutMillis: Long = BIND_TIMEOUT_MILLIS,
    private val sessionTargetAddress: () -> String? = { null },
    private val consumeLaunchHint: () -> AnwBluetoothLaunchHint? = { null },
    private val sharedBinding: AnwSharedServiceBinding = AnwSharedServiceBinding.shared,
) : Closeable, DirectBluetoothBackend {
    private val bluetoothPreferences =
        context.getSharedPreferences("niplay_bluetooth_state", Context.MODE_PRIVATE)

    private fun getSavedDeviceAddress(): String? =
        bluetoothPreferences.getString(KEY_LAST_CONNECTED_BT_ADDRESS, null)?.takeIf { it.isNotBlank() }

    private fun saveConnectedDeviceAddress(address: String) {
        if (address.isNotBlank()) {
            bluetoothPreferences.edit().putString(KEY_LAST_CONNECTED_BT_ADDRESS, address).apply()
        }
    }

    private val bindLock = Any()
    private val closeCancelToken = BindCancelToken()
    @Volatile private var closed = false
    @Volatile private var remote: IBinder? = null
    @Volatile private var remoteFromSharedBinding = false
    @Volatile private var serviceConnection: ServiceConnection? = null
    private val ownedLinks = mutableSetOf<Pair<AnwTransportFamily, Int>>()
    private var socketCallback: AnwSocketDataCallback? = null
    private var sppCallback: AnwSppDataCallback? = null

    /** Replaced per connect()/listen segment so stale frames cannot fix the next segment. */
    @Volatile private var inboundLink = AnwInboundLink()

    /** The listen segment currently armed; only its family's first frame may fix the link. */
    @Volatile private var listenArm: ListenArm? = null
    @Volatile private var bootstrapCancelled = false
    @Volatile private var access: AnwLinkAccess? = null
    @Volatile private var socketLinkPrepared = false
    @Volatile private var socketPrepFailure: IOException? = null
    @Volatile private var onSlotsCleared: (() -> Unit)? = null

    override fun setSlotsClearedListener(listener: (() -> Unit)?) {
        onSlotsCleared = listener
    }

    // Bounded, redacted ANW evidence for one attempt (one client per attempt); see AnwDiagnostics.
    private val diagnostics = AnwDiagnosticLog()
    private val createdAtMillis = nowMillis()

    // One vendor-loading seam (HsaeAutosdk, F16 A): the checked-in IAnw*DataCallBack stubs are
    // handed to the vendor dex by parent delegation; no new DexClassLoader may appear here.
    private val autosdkLoader by lazy { HsaeAutosdk.autosdkClassLoader(context) }
    private val proxyLock = Any()
    @Volatile private var cachedAnwBinder: IBinder? = null
    @Volatile private var cachedAnwProxy: Any? = null
    private val socketInfoMeta: DeviceStructMeta by lazy {
        val type = sharedBinding.loadVendorClass(context, "com.anwsdk.service.SocketConnectInfo")
        val arrayClass = ReflectArray.newInstance(type, 0).javaClass
        DeviceStructMeta(
            type = type,
            arrayClass = arrayClass,
            addressField = runCatching { type.getField("Address") }.getOrNull(),
            connectStatusField = runCatching { type.getField("nConnectStatus") }.getOrNull(),
            uuidField = runCatching { type.getField("uuid_128b") }.getOrNull(),
            channelField = runCatching { type.getField("nChannel") }.getOrNull(),
            socketQueryParamTypes = arrayOf(INT, arrayClass),
            sppQueryParamTypes = arrayOf(INT, INT_ARRAY, STRING_ARRAY, STRING_ARRAY, arrayClass),
        )
    }
    private val sppServiceMeta: DeviceStructMeta by lazy {
        val type = sharedBinding.loadVendorClass(context, "com.anwsdk.service.BT_Service")
        val arrayClass = ReflectArray.newInstance(type, 0).javaClass
        DeviceStructMeta(
            type = type,
            arrayClass = arrayClass,
            addressField = null,
            connectStatusField = null,
            uuidField = null,
            channelField = null,
            socketQueryParamTypes = arrayOf(INT, arrayClass),
            sppQueryParamTypes = arrayOf(INT, INT_ARRAY, STRING_ARRAY, STRING_ARRAY, arrayClass),
        )
    }

    private val disconnectListener: () -> Unit = {
        synchronized(bindLock) {
            remote = null
            remoteFromSharedBinding = false
            serviceConnection = null
            socketCallback = null
            sppCallback = null
            socketLinkPrepared = false
            socketPrepFailure = null
        }
        synchronized(proxyLock) {
            cachedAnwBinder = null
            cachedAnwProxy = null
        }
    }

    private class ListenArm(
        val mode: AnwBluetoothMode,
        val family: AnwTransportFamily,
        val startedAtMillis: Long,
        val firstFrame: CountDownLatch,
    )

    fun bind() {
        if (closed) throw IOException("ANW PhoneLink client is closed")
        if (!remoteFromSharedBinding && remote != null) return
        sharedBinding.addDisconnectListener(disconnectListener)
        val binder = sharedBinding.acquireBinder(
            context = context,
            timeoutMillis = bindTimeoutMillis,
            cancelToken = closeCancelToken,
            onConnectionRegistered = { conn -> serviceConnection = conn },
        )
        synchronized(bindLock) {
            if (closed) throw IOException("ANW PhoneLink client is closed")
            remote = binder
            remoteFromSharedBinding = true
        }
    }

    override fun localAddress(): String {
        val bound = anwBoundProxy()
        val fromAnw = callOnBinderThread(BINDER_CALL_TIMEOUT_MILLIS, "ANWBT_ReadLocalAddr") {
            try {
                AnwServiceMethodCache.getMethod(
                    bound.proxy.javaClass,
                    "ANWBT_ReadLocalAddr",
                    AnwServiceMethodCache.PARAM_EMPTY,
                ).invoke(bound.proxy) as? String
            } catch (error: Throwable) {
                sharedBinding.onBinderCallFailed(bound.binder, error)
                throw error
            }
        }
        if (!fromAnw.isNullOrBlank()) return fromAnw
        val adapter = directBluetoothProxy()
        return AnwServiceMethodCache.getMethod(
            adapter.javaClass,
            "getAddress",
            AnwServiceMethodCache.PARAM_EMPTY,
        ).invoke(adapter) as? String
            ?: throw IOException("ANW local address is unavailable")
    }

    fun readBluetoothSnapshot(): AnwBluetoothSnapshot {
        val bound = anwBoundProxy()
        return try {
            readAnwBluetoothSnapshot(bound.proxy, onStatus)
        } catch (error: Throwable) {
            sharedBinding.onBinderCallFailed(bound.binder, error)
            throw error
        }
    }

    fun proactivelyConnectKnownDevice(
        preferredAddress: String = "",
        candidateIndex: Int = 0,
        allowDisconnectOther: Boolean = false,
        onDiagnostic: (String) -> Unit = onStatus,
    ): AnwProactiveBluetoothResult {
        val bound = anwBoundProxy()
        return try {
            attemptAnwProactiveBluetoothConnect(
                anw = bound.proxy,
                preferredAddress = preferredAddress,
                savedAddress = getSavedDeviceAddress(),
                candidateIndex = candidateIndex,
                allowDisconnectOther = allowDisconnectOther,
                saveConnectedAddress = ::saveConnectedDeviceAddress,
                onDiagnostic = onDiagnostic,
                sleeper = sleeper,
                nowMillis = ::nowMillis,
            )
        } catch (error: Throwable) {
            sharedBinding.onBinderCallFailed(bound.binder, error)
            throw error
        }
    }

    override fun selectRemoteAddress(): String = remoteAddress()

    private fun remoteAddress(): String {
        val effectivePreferred = sessionTargetAddress()?.trim().orEmpty().ifBlank { preferredAddress().trim() }
        val hint = consumeLaunchHint()
        return resolveAnwRemoteAddressWithHint(
            hint = hint,
            effectivePreferred = effectivePreferred,
            nowMillis = nowMillis(),
            requirePowered = {
                anwBoundProxy()
                requireBluetoothPowered()
            },
            saveConnectedAddress = ::saveConnectedDeviceAddress,
            onStatus = onStatus,
            fallbackLookup = {
                val bound = anwBoundProxy()
                try {
                    acquireAnwRemoteAddress(
                        anw = bound.proxy,
                        preferredAddress = effectivePreferred,
                        savedAddress = getSavedDeviceAddress(),
                        fallbackAddressReader = {
                            val phone = runCatching {
                                autosdkProxy(
                                    "com.hsae.autosdk.bt.phone.IBTPhoneManager\$Stub",
                                    HsaeAutosdk.service("com.hsae.auto.IBINDER_BT_PHONE_MANAGER"),
                                )
                            }.getOrNull() ?: return@acquireAnwRemoteAddress null
                            val info = runCatching {
                                AnwServiceMethodCache.getMethod(
                                    phone.javaClass,
                                    "getBTRemoteDeviceInfo",
                                    AnwServiceMethodCache.PARAM_EMPTY,
                                ).invoke(phone)
                            }.getOrNull() ?: return@acquireAnwRemoteAddress null
                            runCatching {
                                AnwServiceMethodCache.getMethod(
                                    info.javaClass,
                                    "getMacAddress",
                                    AnwServiceMethodCache.PARAM_EMPTY,
                                ).invoke(info) as? String
                            }.getOrNull()
                        },
                        saveConnectedAddress = ::saveConnectedDeviceAddress,
                        onStatus = onStatus,
                        sleeper = sleeper,
                        nowMillis = ::nowMillis,
                        allowDisconnectOther = false,
                    )
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
            },
        )
    }

    override fun connect(address: String, uuid: UUID): BlockingDuplexByteStream {
        // One driver attempt = one fresh evidence budget: the controller reuses this client for
        // its reconnect restarts, so a session-wide cap would silence every attempt after the first.
        bootstrapCancelled = false
        if (isBootstrapCancelled()) {
            throw InterruptedIOException("ANW bootstrap cancelled")
        }
        diagnostics.beginAttempt()
        disconnectOwnedLinks(allowMarkClean = false)
        socketPrepFailure = null
        onStatus("ANW mode=$mode initialFamily=${initialFamily().label}")
        requireBluetoothPowered()
        return when (mode) {
            AnwBluetoothMode.LISTEN_SPP ->
                connectListening(mode, AnwTransportFamily.SPP, uuid, LISTEN_FIRST_FRAME_TIMEOUT_MILLIS)
            AnwBluetoothMode.LISTEN_SOCKET ->
                connectListening(mode, AnwTransportFamily.SOCKET, uuid, LISTEN_FIRST_FRAME_TIMEOUT_MILLIS)
            AnwBluetoothMode.CLIENT -> connectClient(address, uuid)
            AnwBluetoothMode.ROLE_LADDER -> runRoleLadder(address, uuid)
        }
    }

    private fun initialFamily(): AnwTransportFamily = initialAnwFamily(mode)

    /** ANWBT_GetBTPowerStatus: 0=off 1=on 2=turning-on 3=turning-off (P350 smali); only 1 may go on. */
    private fun requireBluetoothPowered() {
        val status: Int = try {
            anwInt("ANWBT_GetBTPowerStatus")
        } catch (_: NoSuchMethodException) {
            onStatus("ANWBT_GetBTPowerStatus unavailable; skipping bluetooth power check")
            return
        }
        onStatus("ANW bluetooth power status=$status")
        if (status != 1) {
            val message = "ANW bluetooth is not on (powerStatus=$status, " +
                "0=off 1=on 2=turning-on 3=turning-off); enable Bluetooth and retry"
            onStatus(message)
            throw IOException(message)
        }
    }

    private fun isBootstrapCancelled(): Boolean =
        bootstrapCancelled || closed || Thread.currentThread().isInterrupted

    private fun runRoleLadder(address: String, uuid: UUID): BlockingDuplexByteStream {
        val success = try {
            runAnwRoleLadder(
                attempt = { segmentMode, timeoutMillis ->
                    if (isBootstrapCancelled()) {
                        throw InterruptedIOException("ANW bootstrap cancelled")
                    }
                    val startedAtMillis = nowMillis()
                    val result = ladderSegment(segmentMode, address, uuid, timeoutMillis)
                    onStatus("role=${segmentMode.name} result=${result.result} " +
                        "index=${result.index} elapsedMs=${nowMillis() - startedAtMillis}")
                    result
                },
                timeoutForMode = { segmentMode ->
                    if (segmentMode == AnwBluetoothMode.CLIENT) CLIENT_SEGMENT_BUDGET_MILLIS
                    else LADDER_LISTEN_TIMEOUT_MILLIS
                },
                onSegment = diagnostics::emit,
            )
        } catch (error: IOException) {
            // The policy exhaustion text carries the real elapsed time and the Chinese prompt.
            onStatus(error.message ?: "ANW role ladder failed")
            throw error
        }
        return success.value
    }

    private fun ladderSegment(
        segmentMode: AnwBluetoothMode,
        address: String,
        uuid: UUID,
        timeoutMillis: Long,
    ): AnwRoleAttemptResult<BlockingDuplexByteStream> {
        if (isBootstrapCancelled()) {
            throw InterruptedIOException("ANW bootstrap cancelled")
        }
        val connection = try {
            when (segmentMode) {
                AnwBluetoothMode.LISTEN_SPP, AnwBluetoothMode.LISTEN_SOCKET ->
                    connectListening(segmentMode, familyOf(segmentMode), uuid, timeoutMillis)
                AnwBluetoothMode.CLIENT -> connectClient(address, uuid)
                AnwBluetoothMode.ROLE_LADDER ->
                    throw IllegalStateException("ROLE_LADDER cannot nest inside itself")
            }
        } catch (error: InterruptedIOException) {
            throw error
        } catch (error: AnwNoInboundFrameException) {
            if (isBootstrapCancelled()) {
                throw InterruptedIOException("ANW bootstrap cancelled")
            }
            return AnwRoleAttemptResult(null, "no-inbound timeout", -1, AnwRoleOutcome.NO_INBOUND)
        } catch (error: IOException) {
            if (isBootstrapCancelled()) {
                throw InterruptedIOException("ANW bootstrap cancelled")
            }
            val reason = error.message?.take(MAX_FAILURE_CHARS) ?: error.javaClass.simpleName
            return AnwRoleAttemptResult(null, "failed: $reason", -1, AnwRoleOutcome.FAILED)
        }
        return AnwRoleAttemptResult(connection, "connected", inboundLink.activeIndex(),
            AnwRoleOutcome.CONNECTED)
    }

    private fun familyOf(segmentMode: AnwBluetoothMode): AnwTransportFamily =
        if (segmentMode == AnwBluetoothMode.LISTEN_SOCKET) AnwTransportFamily.SOCKET
        else AnwTransportFamily.SPP

    // ---------------------------------------------------------------- CLIENT

    override fun cancelBootstrap() {
        releaseBootstrap()
    }

    override fun releaseBootstrap() {
        bootstrapCancelled = true
        val wasReady = inboundLink.isReady
        inboundLink.isReady = false
        val arm = listenArm
        listenArm = null
        arm?.firstFrame?.countDown()
        access?.closePipes()
        access = null
        disconnectOwnedLinks(allowMarkClean = wasReady)
    }

    /** Two GUID routes Socket+GUID -> SPP+GUID, failing over across both connect and readiness. */
    private fun connectClient(address: String, uuid: UUID): BlockingDuplexByteStream {
        if (isBootstrapCancelled()) {
            throw InterruptedIOException("ANW bootstrap cancelled")
        }
        // On-demand 0..29 orphan cleanup: runs on first connect of the process or after any unclean
        // state, and skips the 30-slot serial scan on routine reconnects after verified clean teardown.
        val scanDecision = sharedBinding.slotScanPolicy.decideBeforeConnect()
        val skippedPreScan = !scanDecision.shouldScan
        if (scanDecision.shouldScan) {
            runOrphanCarPlaySocketScan(address, uuid, scanDecision.reason, swallowNonCancelErrors = true)
        } else {
            notifySlotsCleared()
        }
        var retriedAfterConflictScan = false
        return connectAnwClientRoutes(
            isCancelled = ::isBootstrapCancelled,
            attemptConnect = { route, timeoutMillis ->
                callOnBinderThread(
                    timeoutMillis,
                    route.diagnostic,
                    onLateSuccess = { attempt ->
                        if (attempt.status >= 0 && attempt.index >= 0) {
                            if (route.family == AnwTransportFamily.SOCKET) {
                                sharedBinding.slotScanPolicy.markDirty()
                            }
                            disconnectAnwIndex(
                                route.family,
                                attempt.index,
                                onStatus,
                                ::vendorCall,
                                onDiagnostic = diagnostics::emit,
                                elapsedMillis = ::elapsedSinceStart,
                            )
                        }
                    },
                ) { attemptRoute(route, address, uuid) }
            },
            awaitReadyAndBuild = { route, index, readyTimeoutMillis ->
                onStatus("ANW RFCOMM connected route=${route.diagnostic} index=$index address=$address")
                inboundLink = AnwInboundLink()
                inboundLink.fix(route.family, index)
                ownLink(route.family, index)
                access = AnwLinkAccess()
                val polls = awaitLinkReady(route, index, timeoutMillis = readyTimeoutMillis)
                onStatus("ANW link ready route=${route.diagnostic} connectStatus=1 polls=$polls")
                selfCheck(route, index, address)
                inboundLink.isReady = true
                stream(route.family, index)
            },
            cleanupFailedRoute = { route, index ->
                inboundLink.isReady = false
                access?.closePipes()
                access = null
                if (index >= 0) {
                    ownLink(route.family, index)
                }
                if (route.family == AnwTransportFamily.SOCKET) {
                    sharedBinding.slotScanPolicy.markDirty()
                }
                disconnectOwnedLinks(allowMarkClean = false)
            },
            onRoute = diagnostics::emit,
            onRouteFailedBeforeFallback = { route, error ->
                if (route.family == AnwTransportFamily.SOCKET) {
                    val shouldRecover = sharedBinding.slotScanPolicy.shouldRunConflictRecoveryScan(
                        skippedPreScan = skippedPreScan,
                        alreadyRetriedAfterScan = retriedAfterConflictScan,
                        errorOrConflict = true,
                    )
                    if (shouldRecover && !isBootstrapCancelled()) {
                        retriedAfterConflictScan = true
                        onStatus(
                            "ANW Socket+GUID failed after skipped pre-scan (${error.message}); " +
                                "running on-demand 0..29 orphan scan and retrying once",
                        )
                        runOrphanCarPlaySocketScan(
                            address = address,
                            uuid = uuid,
                            reason = AnwSlotScanReason.CONFLICT_RETRY,
                            swallowNonCancelErrors = true,
                        )
                        !isBootstrapCancelled()
                    } else {
                        false
                    }
                } else {
                    false
                }
            },
        )
    }

    private fun attemptRoute(
        route: AnwConnectionRoute,
        address: String,
        uuid: UUID,
    ): AnwConnectAttemptResult {
        val uuidBytes = when (route.encoding) {
            AnwUuidEncoding.GUID -> uuidToGuidBytes(uuid)
        }
        return when (route.family) {
            AnwTransportFamily.SOCKET -> {
                ensureSocketLinkPrepared()
                sharedBinding.slotScanPolicy.recordSocketConnectStarted()
                val index = IntArray(1) { -1 }
                val status = anwInt(
                    "ANWBT_SocketConnect",
                    arrayOf(INT, STRING, BYTE_ARRAY, INT, LONG, LONG, INT_ARRAY),
                    SOCKET_TYPE_RFCOMM, address, uuidBytes, 0, 0L, 0L, index,
                )
                AnwConnectAttemptResult(status, index[0])
            }
            AnwTransportFamily.SPP -> {
                val initStatus = anwInt("ANWBT_SPPInit", arrayOf(BYTE_ARRAY), uuidBytes)
                registerSppDataCallback()
                val initReady = anwBoolean("ANWBT_GetSPPInitStatus")
                if (initStatus < 0 || !initReady) {
                    throw IOException("ANW SPP init failed status=$initStatus initReady=$initReady")
                }
                val index = IntArray(1) { -1 }
                val status = anwInt(
                    "ANWBT_SPPConnect",
                    arrayOf(STRING, BYTE_ARRAY, INT_ARRAY),
                    address, uuidBytes, index,
                )
                AnwConnectAttemptResult(status, index[0])
            }
        }
    }

    /** Socket prep failure is charged to both Socket routes; the SPP routes still run (T02 B). */
    private fun ensureSocketLinkPrepared() {
        if (socketLinkPrepared) return
        socketPrepFailure?.let { throw it }
        try {
            // The data callback is registered before SocketInit: the author's HSAE-compatible
            // sample uses this order so no SocketDataIND fired during init can be missed.
            registerSocketDataCallback()
            val initStatus = anwInt("ANWBT_SocketInit")
            val initReady = anwBoolean("ANWBT_GetSocketInitStatus")
            if (initStatus < 1 || !initReady) {
                throw IOException("ANW socket init failed status=$initStatus initReady=$initReady")
            }
            socketLinkPrepared = true
        } catch (failure: IOException) {
            socketPrepFailure = failure
            throw failure
        }
    }

    private fun runOrphanCarPlaySocketScan(
        address: String?,
        uuid: UUID,
        reason: AnwSlotScanReason?,
        swallowNonCancelErrors: Boolean,
    ) {
        onStatus("ANW orphan socket slot scan reason=${reason?.name ?: "ON_DEMAND"}")
        try {
            ensureSocketLinkPrepared()
            if (isBootstrapCancelled()) {
                throw InterruptedIOException("ANW bootstrap cancelled")
            }
            val result = clearOrphanedCarPlaySocketSlots(address, uuid)
            sharedBinding.slotScanPolicy.recordFullScanResult(
                succeeded = true,
                timedOutSlots = result.timedOut,
                queryErrors = result.queryErrors,
            )
        } catch (error: Throwable) {
            sharedBinding.slotScanPolicy.recordFullScanResult(succeeded = false)
            if (error is InterruptedIOException || isBootstrapCancelled()) {
                throw (error as? InterruptedIOException ?: InterruptedIOException("ANW bootstrap cancelled"))
            }
            if (!swallowNonCancelErrors) {
                throw error
            }
        }
    }

    private fun clearOrphanedCarPlaySocketSlots(address: String?, uuid: UUID): AnwOrphanSlotScanResult =
        releaseOrphanedCarPlaySocketSlotsWithResult(
            targetAddress = address,
            carPlayUuid = uuid,
            ownedIndices = ownedSocketIndices(),
            querySlot = ::querySocketDevice,
            disconnectSlot = { slot ->
                disconnectAnwIndex(
                    AnwTransportFamily.SOCKET,
                    slot,
                    onStatus,
                    ::vendorCall,
                    onDiagnostic = diagnostics::emit,
                    elapsedMillis = ::elapsedSinceStart,
                )
            },
            onDiagnostic = diagnostics::emit,
        ).also { notifySlotsCleared() }

    private fun notifySlotsCleared() {
        runCatching { onSlotsCleared?.invoke() }.onFailure { Log.w(ANW_TAG, "slots-cleared listener failed", it) }
    }

    private fun ownedSocketIndices(): Set<Int> =
        synchronized(ownedLinks) {
            ownedLinks.mapNotNullTo(mutableSetOf()) { (family, index) ->
                if (family == AnwTransportFamily.SOCKET) index else null
            }
        }

    /**
     * CLIENT readiness: a connect() success index says nothing about the link. Per route family,
     * poll the live native device query every 200ms — Socket via ANWBT_SocketGetDeviceInfobyIndexEx,
     * SPP via ANWBT_SPPGetDeviceInfobyIndexEx (bypassing the broken 4-slot GetConnectStatus array
     * m_nSPPConnectStatus[0..3]) — and log every status change with the raw values.
     */
    private fun awaitLinkReady(
        route: AnwConnectionRoute,
        index: Int,
        timeoutMillis: Long = ANW_CLIENT_TOTAL_BUDGET_MILLIS,
    ): Int {
        var lastLoggedStatus: Int? = null
        var lastQueryStatus: Int? = null
        var lastReportedConnectStatus: Int? = null
        var lastAddress = ""
        var sawValidSlot = false
        var consecutiveSlotMissing = 0
        try {
            return awaitAnwLinkReady(
                timeoutMillis = timeoutMillis,
                readStatus = {
                    val snapshot = if (route.family == AnwTransportFamily.SOCKET) {
                        querySocketDevice(index)
                    } else {
                        querySppDevice(index)
                    }
                    lastQueryStatus = snapshot.queryStatus
                    lastAddress = snapshot.address
                    lastReportedConnectStatus = snapshot.nConnectStatus
                    if (snapshot.queryStatus == ANW_QUERY_STATUS_SLOT_MISSING) {
                        consecutiveSlotMissing += 1
                    } else {
                        consecutiveSlotMissing = 0
                        if (snapshot.queryStatus >= 0) {
                            sawValidSlot = true
                        }
                    }
                    // Failed native queries or an absent field keep "not ready" without claiming it.
                    if (snapshot.queryStatus >= 0) {
                        snapshot.nConnectStatus ?: NOT_REPORTED_CONNECT_STATUS
                    } else {
                        NOT_REPORTED_CONNECT_STATUS
                    }
                },
                onWaiting = {
                    onStatus("ANW link wait route=${route.diagnostic} index=$index; " +
                        ANW_PAIRING_PROMPT_HINT)
                },
                onPoll = { _, status ->
                    if (lastLoggedStatus != status) {
                        lastLoggedStatus = status
                        onStatus("ANW link poll route=${route.diagnostic} index=$index " +
                            "queryStatus=$lastQueryStatus nConnectStatus=$status address=$lastAddress")
                    }
                },
                abortReason = {
                    // Query status 2006 (0x7d6) means the native slot object no longer exists;
                    // abort instead of waiting the full 20 s on a torn-down link.
                    if (lastQueryStatus == ANW_QUERY_STATUS_SLOT_MISSING &&
                        (sawValidSlot || consecutiveSlotMissing >= 2)
                    ) {
                        "ANW link closed before ready route=${route.diagnostic} index=$index " +
                            "queryStatus=$ANW_QUERY_STATUS_SLOT_MISSING"
                    } else {
                        null
                    }
                },
                onOutcome = { polls, error ->
                    AnwDiagnostics.report {
                        diagnostics.emit(AnwDiagnostics.ready("client", route, index, polls,
                            queryStatus = lastQueryStatus.takeIf { polls > 0 },
                            nConnectStatus = lastReportedConnectStatus.takeIf { polls > 0 },
                            error = error))
                    }
                },
                isCancelled = ::isBootstrapCancelled,
            )
        } catch (error: IOException) {
            throw anwLinkWaitFailure(error)
        }
    }

    /** Post-ready self-check: read back the device the stack reports behind our index. */
    private fun selfCheck(route: AnwConnectionRoute, index: Int, expectedAddress: String) {
        val snapshot = if (route.family == AnwTransportFamily.SOCKET) {
            querySocketDevice(index)
        } else {
            querySppDevice(index)
        }
        val matches = anwAddressesMatch(expectedAddress, snapshot.address)
        onStatus("ANW device selfCheck route=${route.diagnostic} index=$index " +
            "queryStatus=${snapshot.queryStatus} address=${snapshot.address} " +
            "nConnectStatus=${snapshot.nConnectStatus ?: NOT_REPORTED_CONNECT_STATUS} " +
            "addressMatches=$matches")
        if (!matches) {
            throw IOException("ANW device selfCheck failed route=${route.diagnostic}: " +
                "expected=$expectedAddress reported=${snapshot.address}")
        }
    }

    private fun querySocketDevice(index: Int): AnwDeviceSnapshot =
        querySocketDevice(index, allowWhileClosing = false)

    private fun querySocketDevice(index: Int, allowWhileClosing: Boolean): AnwDeviceSnapshot {
        val meta = socketInfoMeta
        val bound = anwBoundProxy(allowWhileClosing = allowWhileClosing)
        val method = AnwServiceMethodCache.getMethod(
            bound.proxy.javaClass,
            "ANWBT_SocketGetDeviceInfobyIndexEx",
            meta.socketQueryParamTypes,
        )
        return callOnBinderThread(BINDER_CALL_TIMEOUT_MILLIS, "ANWBT_SocketGetDeviceInfobyIndexEx") {
            AnwQueryOutBuffers.withSocketInfoArray(meta.type) { infos ->
                val queryStatus = try {
                    method.invoke(bound.proxy, index, infos) as Int
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
                val info = ReflectArray.get(infos, 0)
                val address = info?.let { runCatching { meta.addressField?.get(it) }.getOrNull() } as? String
                val nConnectStatus = info?.let { runCatching { meta.connectStatusField?.get(it) }.getOrNull() } as? Int
                val uuidBytes =
                    (info?.let { runCatching { meta.uuidField?.get(it) }.getOrNull() } as? ByteArray)?.copyOf()
                val channel = info?.let { runCatching { meta.channelField?.get(it) }.getOrNull() } as? Int
                AnwDeviceSnapshot(queryStatus, address ?: "", nConnectStatus, uuidBytes, channel)
            }
        }
    }

    private fun querySppDevice(index: Int): AnwDeviceSnapshot =
        querySppDevice(index, allowWhileClosing = false)

    private fun querySppDevice(index: Int, allowWhileClosing: Boolean): AnwDeviceSnapshot {
        if (index < 0 || index >= MAX_BT_SPP_CNT) {
            return AnwDeviceSnapshot(-1, "", 0)
        }
        val meta = sppServiceMeta
        val bound = anwBoundProxy(allowWhileClosing = allowWhileClosing)
        val method = AnwServiceMethodCache.getMethod(
            bound.proxy.javaClass,
            "ANWBT_SPPGetDeviceInfobyIndexEx",
            meta.sppQueryParamTypes,
        )
        return callOnBinderThread(BINDER_CALL_TIMEOUT_MILLIS, "ANWBT_SPPGetDeviceInfobyIndexEx") {
            AnwQueryOutBuffers.withSppQueryBuffers(meta.type) { connectStatus, addresses, names, services ->
                val queryStatus = try {
                    method.invoke(bound.proxy, index, connectStatus, addresses, names, services) as Int
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
                AnwDeviceSnapshot(queryStatus, addresses[0] ?: "", connectStatus[0])
            }
        }
    }

    private fun isSlotConnected(family: AnwTransportFamily, index: Int): Boolean {
        if (!inboundLink.isReady || remote == null) return false
        return runCatching {
            val snapshot = if (family == AnwTransportFamily.SOCKET) {
                querySocketDevice(index)
            } else {
                querySppDevice(index)
            }
            snapshot.queryStatus >= 0 && snapshot.nConnectStatus == 1
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- LISTEN

    /**
     * Arms one listen segment and blocks until its first inbound frame. SPP registers the
     * service record (no SPPListen exists on the binder face); Socket calls SocketListen.
     * GUID bytes: the same byte order the same-model HSAE CarPlay build feeds this stack.
     */
    private fun connectListening(
        segmentMode: AnwBluetoothMode,
        family: AnwTransportFamily,
        uuid: UUID,
        firstFrameTimeoutMillis: Long,
    ): BlockingDuplexByteStream {
        if (isBootstrapCancelled()) {
            throw InterruptedIOException("ANW bootstrap cancelled")
        }
        val uuidBytes = uuidToGuidBytes(uuid)
        inboundLink = AnwInboundLink()
        access = AnwLinkAccess()
        val arm = ListenArm(segmentMode, family, nowMillis(), CountDownLatch(1))
        listenArm = arm
        try {
            when (family) {
                AnwTransportFamily.SOCKET -> {
                    ensureSocketLinkPrepared()
                    val scanDecision = sharedBinding.slotScanPolicy.decideBeforeConnect()
                    val skippedPreScan = !scanDecision.shouldScan
                    if (scanDecision.shouldScan) {
                        runOrphanCarPlaySocketScan(
                            address = null,
                            uuid = uuid,
                            reason = scanDecision.reason,
                            swallowNonCancelErrors = false,
                        )
                    }
                    fun startSocketListen(): Pair<Int, Int> {
                        sharedBinding.slotScanPolicy.recordSocketConnectStarted()
                        val listenIndex = IntArray(1) { -1 }
                        // scn=0 lets the stack pick a free RFCOMM channel; MTU and Flag are passed
                        // through to the native stack untouched (spp-dex.md §2).
                        val status = anwInt(
                            "ANWBT_SocketListen",
                            arrayOf(INT, BYTE_ARRAY, INT, LONG, LONG, INT_ARRAY),
                            SOCKET_TYPE_RFCOMM, uuidBytes, 0, 0L, 0L, listenIndex,
                        )
                        return status to listenIndex[0]
                    }
                    var (status, index) = startSocketListen()
                    onStatus("ANW SocketListen status=$status index=$index")
                    if ((status < 0 || index < 0) &&
                        sharedBinding.slotScanPolicy.shouldRunConflictRecoveryScan(
                            skippedPreScan = skippedPreScan,
                            alreadyRetriedAfterScan = false,
                            errorOrConflict = true,
                        ) &&
                        !isBootstrapCancelled()
                    ) {
                        onStatus("ANW SocketListen failed after skipped pre-scan; running full 0..29 orphan scan and retrying once")
                        runOrphanCarPlaySocketScan(
                            address = null,
                            uuid = uuid,
                            reason = AnwSlotScanReason.CONFLICT_RETRY,
                            swallowNonCancelErrors = false,
                        )
                        val retry = startSocketListen()
                        status = retry.first
                        index = retry.second
                        onStatus("ANW SocketListen retry status=$status index=$index")
                    }
                    if (status < 0 || index < 0) {
                        sharedBinding.slotScanPolicy.markDirty()
                        throw IOException("ANW SocketListen failed status=$status index=$index")
                    }
                    // The listen index is owned (disconnectable) even if no frame ever arrives.
                    ownLink(AnwTransportFamily.SOCKET, index)
                }
                AnwTransportFamily.SPP -> {
                    val initStatus = anwInt("ANWBT_SPPInit", arrayOf(BYTE_ARRAY), uuidBytes)
                    registerSppDataCallback()
                    val initReady = anwBoolean("ANWBT_GetSPPInitStatus")
                    if (initStatus < 0 || !initReady) {
                        throw IOException("ANW SPP init failed status=$initStatus initReady=$initReady")
                    }
                    // The UUID bytes go in as-is: the vendor stack builds the SDP record from
                    // them; there is no SPPListen to call and no inbound-request callback to
                    // accept (SPPAccept/BTSocketConnectResponse stay uncalled — no evidence).
                    val status = anwInt("ANWBT_SPPAddService", arrayOf(BYTE_ARRAY), uuidBytes)
                    onStatus("ANW SPPAddService status=$status")
                    if (status < 0) throw IOException("ANW SPPAddService failed status=$status")
                }
            }
            val arrived = arm.firstFrame.await(firstFrameTimeoutMillis, TimeUnit.MILLISECONDS)
            if (isBootstrapCancelled()) {
                throw InterruptedIOException("ANW bootstrap cancelled")
            }
            if (!arrived) {
                val message = anwNoInboundFrameTimeout(segmentMode, firstFrameTimeoutMillis)
                onStatus(message)
                throw AnwNoInboundFrameException(message)
            }
        } catch (failure: Exception) {
            abandonListenSegment()
            throw failure
        }
        return stream(family, inboundLink.activeIndex())
    }

    /** Drops this segment's armed state and owned listen index; stale frames lose their target. */
    private fun abandonListenSegment() {
        listenArm = null
        access?.closePipes()
        access = null
        inboundLink = AnwInboundLink()
        disconnectOwnedLinks(allowMarkClean = false)
    }

    // ---------------------------------------------------------------- inbound

    private fun registerSocketDataCallback() {
        if (socketCallback != null) return
        val callback = AnwSocketDataCallback(
            { inboundLink.activeIndex() },
            ::handleSocketInboundFrame,
            onDiagnostic = diagnostics::emit,
            acceptsFamily = {
                val active = inboundLink.activeFamily()
                active == null || active == AnwTransportFamily.SOCKET
            },
        )
        anwInvoke("ANWBT_RegistrySocketDataCallback", arrayOf(SOCKET_CALLBACK), callback)
        socketCallback = callback
        AnwDiagnostics.report {
            diagnostics.emit(AnwDiagnostics.registry(AnwTransportFamily.SOCKET,
                AnwRegistryAction.REGISTER, elapsedSinceStart()))
        }
    }

    private fun registerSppDataCallback() {
        if (sppCallback != null) return
        val callback = AnwSppDataCallback(
            { inboundLink.activeIndex() },
            ::handleSppInboundFrame,
            onDiagnostic = diagnostics::emit,
            acceptsFamily = {
                val active = inboundLink.activeFamily()
                active == null || active == AnwTransportFamily.SPP
            },
        )
        anwInvoke("ANWBT_RegistrySPPDataCallback", arrayOf(SPP_CALLBACK), callback)
        sppCallback = callback
        AnwDiagnostics.report {
            diagnostics.emit(AnwDiagnostics.registry(AnwTransportFamily.SPP,
                AnwRegistryAction.REGISTER, elapsedSinceStart()))
        }
    }

    private fun handleSocketInboundFrame(index: Int, bytes: ByteArray) =
        handleInboundFrame(AnwTransportFamily.SOCKET, index, bytes)

    private fun handleSppInboundFrame(index: Int, bytes: ByteArray) =
        handleInboundFrame(AnwTransportFamily.SPP, index, bytes)

    private fun handleInboundFrame(family: AnwTransportFamily, index: Int, bytes: ByteArray) {
        val link = inboundLink
        val arm = listenArm
        if (arm != null && arm.family == family && link.fixIfFirst(family, index)) {
            ownLink(family, index)
            link.isReady = true
            val elapsedMs = nowMillis() - arm.startedAtMillis
            onStatus("ANW inbound index=$index bytes=${bytes.size} mode=${arm.mode} " +
                "elapsedMs=$elapsedMs")
            AnwDiagnostics.report {
                diagnostics.emit(AnwDiagnostics.firstFrame(family, index, bytes.size, elapsedMs))
            }
            arm.firstFrame.countDown()
            access?.writeIncoming(bytes)
            return
        }
        if (link.activeIndex() >= 0 && link.accepts(family, index)) {
            access?.writeIncoming(bytes)
        }
    }

    // ---------------------------------------------------------------- stream

    private fun stream(family: AnwTransportFamily, index: Int): BlockingDuplexByteStream {
        val linkAccess = access ?: throw IOException("ANW link access is unavailable")
        return anwVendorDuplexStream(
            family, index, linkAccess,
            isReady = { inboundLink.isReady },
            onStatus = onStatus,
            vendorInvoke = ::vendorCall,
            isLinkAlive = { isSlotConnected(family, index) },
        )
    }

    // ---------------------------------------------------------------- binder plumbing

    internal fun <T> callOnBinderThread(
        timeoutMillis: Long,
        description: String,
        onLateSuccess: ((T) -> Unit)? = null,
        call: () -> T,
    ): T = sharedBinding.callOnBinderThread(timeoutMillis, description, onLateSuccess, call)

    private fun anwInvoke(
        name: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
        allowWhileClosing: Boolean = false,
    ): Any? {
        val bound = anwBoundProxy(allowWhileClosing = allowWhileClosing)
        val method = AnwServiceMethodCache.getMethod(bound.proxy.javaClass, name, parameterTypes)
        return callOnBinderThread(BINDER_CALL_TIMEOUT_MILLIS, name) {
            try {
                method.invoke(bound.proxy, *args)
            } catch (error: Throwable) {
                sharedBinding.onBinderCallFailed(bound.binder, error)
                throw error
            }
        }
    }

    private fun anwInt(name: String, parameterTypes: Array<Class<*>> = EMPTY_TYPES, vararg args: Any?): Int =
        anwInvoke(name, parameterTypes, *args) as Int

    /** The vendor seam (AnwVendorLink.kt) calls into the timed binder funnel through here. */
    private fun vendorCall(
        name: String,
        parameterTypes: Array<Class<*>>,
        args: Array<out Any?>,
    ): Any? = anwInvoke(name, parameterTypes, *args)

    private fun vendorCallWhileClosing(
        name: String,
        parameterTypes: Array<Class<*>>,
        args: Array<out Any?>,
    ): Any? = anwInvoke(name, parameterTypes, *args, allowWhileClosing = true)

    private fun anwBoolean(name: String): Boolean = anwInvoke(name, EMPTY_TYPES) as Boolean

    private fun anwBoundProxy(allowWhileClosing: Boolean = false): AnwBoundProxy {
        if (closed && !allowWhileClosing) {
            throw IOException("ANW PhoneLink client is closed")
        }
        synchronized(proxyLock) {
            val injectedBinder = remote
            val injectedProxy = cachedAnwProxy
            if (!remoteFromSharedBinding && injectedBinder != null && injectedProxy != null &&
                cachedAnwBinder === injectedBinder
            ) {
                return AnwBoundProxy(injectedBinder, injectedProxy)
            }
        }
        if (allowWhileClosing) {
            val binder = remote ?: throw IOException("ANW PhoneLink service is unavailable")
            val proxy = sharedBinding.currentProxyIfAlive(binder)
                ?: synchronized(proxyLock) {
                    cachedAnwProxy?.takeIf { cachedAnwBinder === binder }
                }
                ?: throw IOException("ANW PhoneLink service is unavailable")
            return AnwBoundProxy(binder, proxy)
        }
        sharedBinding.addDisconnectListener(disconnectListener)
        val bound = sharedBinding.acquireProxy(
            context = context,
            timeoutMillis = bindTimeoutMillis,
            cancelToken = closeCancelToken,
            onConnectionRegistered = { conn -> serviceConnection = conn },
        )
        synchronized(bindLock) {
            if (closed) throw IOException("ANW PhoneLink client is closed")
            remote = bound.binder
            remoteFromSharedBinding = true
        }
        synchronized(proxyLock) {
            cachedAnwBinder = bound.binder
            cachedAnwProxy = bound.proxy
        }
        return bound
    }

    private fun autosdkProxy(stubName: String, binder: IBinder): Any {
        val stubClass = autosdkLoader.loadClass(stubName)
        return AnwServiceMethodCache.getMethod(
            stubClass,
            "asInterface",
            AnwServiceMethodCache.PARAM_IBINDER,
        ).invoke(null, binder)!!
    }

    private fun directBluetoothProxy(): Any {
        // system_server publishes the adapter binder as "bluetooth", not under the descriptor.
        val binder = HsaeAutosdk.service(IBLUETOOTH_SERVICE)
        val stubClass = Class.forName("android.bluetooth.IBluetooth\$Stub")
        return AnwServiceMethodCache.getMethod(
            stubClass,
            "asInterface",
            AnwServiceMethodCache.PARAM_IBINDER,
        ).invoke(null, binder)!!
    }

    private fun nowMillis(): Long = clockMillis()

    private fun elapsedSinceStart(): Long = nowMillis() - createdAtMillis

    private fun ownLink(family: AnwTransportFamily, index: Int) {
        synchronized(ownedLinks) { ownedLinks += family to index }
    }

    private fun disconnectOwnedLinks(
        allowMarkClean: Boolean = false,
        allowWhileClosing: Boolean = false,
    ) {
        val links = synchronized(ownedLinks) { ownedLinks.toList().also { ownedLinks.clear() } }
        val hasSocketLinks = links.any { it.first == AnwTransportFamily.SOCKET }
        val invoker: AnwVendorInvoke = if (allowWhileClosing) ::vendorCallWhileClosing else ::vendorCall
        links.forEach { (family, index) ->
            disconnectAnwIndex(family, index, onStatus, invoker,
                onDiagnostic = diagnostics::emit, elapsedMillis = ::elapsedSinceStart)
        }
        var timedOut = false
        var queryFailed = false
        val hadRemote = remote != null
        if (links.isNotEmpty() && hadRemote) {
            awaitAnwSlotsReleased(
                slots = links,
                timeoutMillis = 1_500L,
                pollIntervalMillis = 50L,
                isReleased = { (family, index) ->
                    isAnwOwnedSlotReleased(
                        family = family,
                        index = index,
                        allowWhileClosing = allowWhileClosing,
                        onQueryError = { queryFailed = true },
                    )
                },
                onTimeout = { pending ->
                    timedOut = true
                    onStatus("ANW disconnect wait timed out slots=$pending")
                },
            )
        }
        sharedBinding.slotScanPolicy.recordSocketDisconnectOutcome(
            hadSocketLinks = hasSocketLinks,
            allConfirmedReleased = hadRemote && !timedOut && !queryFailed,
            allowMarkClean = allowMarkClean,
        )
    }

    private fun isAnwOwnedSlotReleased(
        family: AnwTransportFamily,
        index: Int,
        allowWhileClosing: Boolean = false,
        onQueryError: () -> Unit = {},
    ): Boolean {
        if (remote == null) {
            onQueryError()
            return true
        }
        return runCatching {
            val snapshot = if (family == AnwTransportFamily.SOCKET) {
                querySocketDevice(index, allowWhileClosing = allowWhileClosing)
            } else {
                querySppDevice(index, allowWhileClosing = allowWhileClosing)
            }
            snapshot.queryStatus == ANW_QUERY_STATUS_SLOT_MISSING ||
                snapshot.queryStatus < 0 ||
                (family == AnwTransportFamily.SPP && snapshot.nConnectStatus != 1)
        }.getOrElse {
            onQueryError()
            true
        }
    }

    override fun close() {
        bootstrapCancelled = true
        val wasReady = inboundLink.isReady
        inboundLink.isReady = false
        synchronized(bindLock) {
            closed = true
        }
        closeCancelToken.cancel()
        val arm = listenArm
        listenArm = null
        arm?.firstFrame?.countDown()
        try {
            // Never call the vendor Denit entry points: they tear down process-wide state shared
            // with the stock service's factory clients. Disconnect only the indices we own.
            disconnectOwnedLinks(allowMarkClean = wasReady, allowWhileClosing = true)
            if (remote != null) {
                socketCallback?.let {
                    val outcome = runCatching {
                        anwInvoke(
                            "ANWBT_UnRegistrySocketDataCallback",
                            arrayOf(SOCKET_CALLBACK),
                            it,
                            allowWhileClosing = true,
                        )
                    }
                    AnwDiagnostics.report {
                        diagnostics.emit(AnwDiagnostics.registry(AnwTransportFamily.SOCKET,
                            AnwRegistryAction.UNREGISTER, elapsedSinceStart(), outcome.exceptionOrNull()))
                    }
                }
                sppCallback?.let {
                    val outcome = runCatching {
                        anwInvoke(
                            "ANWBT_UnRegistrySPPDataCallback",
                            arrayOf(SPP_CALLBACK),
                            it,
                            allowWhileClosing = true,
                        )
                    }
                    AnwDiagnostics.report {
                        diagnostics.emit(AnwDiagnostics.registry(AnwTransportFamily.SPP,
                            AnwRegistryAction.UNREGISTER, elapsedSinceStart(), outcome.exceptionOrNull()))
                    }
                }
            }
        } finally {
            sharedBinding.removeDisconnectListener(disconnectListener)
            socketCallback = null
            sppCallback = null
            val remainingArm = listenArm
            listenArm = null
            remainingArm?.firstFrame?.countDown()
            access?.closePipes()
            access = null
            synchronized(bindLock) {
                remote = null
                remoteFromSharedBinding = false
                serviceConnection = null
            }
            synchronized(proxyLock) {
                cachedAnwBinder = null
                cachedAnwProxy = null
            }
            diagnostics.close()
        }
    }

    private class DeviceStructMeta(
        val type: Class<*>,
        val arrayClass: Class<*>,
        val addressField: Field?,
        val connectStatusField: Field?,
        val uuidField: Field?,
        val channelField: Field?,
        val socketQueryParamTypes: Array<Class<*>>,
        val sppQueryParamTypes: Array<Class<*>>,
    )

    internal companion object {
        const val ACTION = AnwSharedServiceBinding.ACTION
        const val IBLUETOOTH_SERVICE = "bluetooth"
        const val BIND_TIMEOUT_MILLIS = AnwSharedServiceBinding.DEFAULT_BIND_TIMEOUT_MILLIS
        const val BINDER_CALL_TIMEOUT_MILLIS = 3_000L

        /** The device-info object had no nConnectStatus field; keeps "not ready" without claiming it. */
        const val NOT_REPORTED_CONNECT_STATUS = -1

        /** Forced listen modes keep the 20s first-frame window; ladder listens use 10s. */
        const val LISTEN_FIRST_FRAME_TIMEOUT_MILLIS = 20_000L
        const val LADDER_LISTEN_TIMEOUT_MILLIS = 10_000L

        /** Two GUID client routes (within 10s budget) plus the 20s ready wait. */
        const val CLIENT_SEGMENT_BUDGET_MILLIS = 30_000L
        const val SOCKET_TYPE_RFCOMM = 1
        const val MAX_FAILURE_CHARS = 160

        val SOCKET_CALLBACK: Class<*> = IAnwSocketDataCallBack::class.java
        val SPP_CALLBACK: Class<*> = IAnwSPPDataCallBack::class.java
        val EMPTY_TYPES = AnwServiceMethodCache.PARAM_EMPTY

        /** Side-effect-free snapshot for settings UI off the main thread; returns null if service unavailable. */
        fun readBluetoothSnapshot(
            context: Context,
            sharedBinding: AnwSharedServiceBinding = AnwSharedServiceBinding.shared,
        ): AnwBluetoothSnapshot? = runCatching {
            val appContext = safeProcessBindContext(context)
            if (!sharedBinding.isServiceReachable(appContext)) return@runCatching null
            val bound = sharedBinding.acquireProxy(appContext, BIND_TIMEOUT_MILLIS)
            sharedBinding.callOnBinderThread(BINDER_CALL_TIMEOUT_MILLIS, "readBluetoothSnapshot") {
                try {
                    readAnwBluetoothSnapshot(bound.proxy)
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
            }
        }.getOrNull()

        /** Reads the unit's authentic ANW local Bluetooth MAC for wired-assisted wireless pairing, or null. */
        fun readLocalBluetoothMac(
            context: Context,
            sharedBinding: AnwSharedServiceBinding = AnwSharedServiceBinding.shared,
        ): String? = runCatching {
            val appContext = safeProcessBindContext(context)
            if (!sharedBinding.isServiceReachable(appContext)) return@runCatching null
            val bound = sharedBinding.acquireProxy(appContext, BIND_TIMEOUT_MILLIS)
            val raw = sharedBinding.callOnBinderThread(BINDER_CALL_TIMEOUT_MILLIS, "ANWBT_ReadLocalAddr") {
                try {
                    val fromAnw = AnwServiceMethodCache.getMethod(
                        bound.proxy.javaClass,
                        "ANWBT_ReadLocalAddr",
                        AnwServiceMethodCache.PARAM_EMPTY,
                    ).invoke(bound.proxy) as? String
                    if (!fromAnw.isNullOrBlank()) return@callOnBinderThread fromAnw
                    val binder = HsaeAutosdk.service(IBLUETOOTH_SERVICE)
                    val stubClass = Class.forName("android.bluetooth.IBluetooth\$Stub")
                    val adapter = AnwServiceMethodCache.getMethod(
                        stubClass,
                        "asInterface",
                        AnwServiceMethodCache.PARAM_IBINDER,
                    ).invoke(null, binder)!!
                    AnwServiceMethodCache.getMethod(
                        adapter.javaClass,
                        "getAddress",
                        AnwServiceMethodCache.PARAM_EMPTY,
                    ).invoke(adapter) as? String
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
            }
            normalizeLocalBluetoothMac(raw)
        }.getOrNull()

        internal fun normalizeLocalBluetoothMac(raw: String?): String? {
            val candidate = raw?.trim()?.uppercase(java.util.Locale.US) ?: return null
            if (!isValidAnwBluetoothAddress(candidate)) return null
            return candidate.takeIf { VALID_BLUETOOTH_MAC_REGEX.matches(it) }
        }

        private val VALID_BLUETOOTH_MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

        /** Proactively dials a known paired phone via ANW PhoneLink off the main thread. */
        fun proactivelyConnectKnownDevice(
            context: Context,
            preferredAddress: String = "",
            candidateIndex: Int = 0,
            allowDisconnectOther: Boolean = false,
            onDiagnostic: (String) -> Unit = {},
            sharedBinding: AnwSharedServiceBinding = AnwSharedServiceBinding.shared,
        ): AnwProactiveBluetoothResult {
            val appContext = safeProcessBindContext(context)
            if (!sharedBinding.isServiceReachable(appContext)) {
                return AnwProactiveBluetoothResult.ServiceUnavailable
            }
            return try {
                val bound = sharedBinding.acquireProxy(appContext, BIND_TIMEOUT_MILLIS)
                val prefs = appContext.getSharedPreferences("niplay_bluetooth_state", Context.MODE_PRIVATE)
                val savedAddress = prefs.getString(KEY_LAST_CONNECTED_BT_ADDRESS, null)
                    ?.takeIf { it.isNotBlank() }
                try {
                    attemptAnwProactiveBluetoothConnect(
                        anw = bound.proxy,
                        preferredAddress = preferredAddress,
                        savedAddress = savedAddress,
                        candidateIndex = candidateIndex,
                        allowDisconnectOther = allowDisconnectOther,
                        saveConnectedAddress = { address ->
                            if (address.isNotBlank()) {
                                prefs.edit().putString(KEY_LAST_CONNECTED_BT_ADDRESS, address).apply()
                            }
                        },
                        onDiagnostic = onDiagnostic,
                    )
                } catch (error: Throwable) {
                    sharedBinding.onBinderCallFailed(bound.binder, error)
                    throw error
                }
            } catch (error: Throwable) {
                onDiagnostic("ANW BT proactive connect failed: ${error.javaClass.simpleName}: ${error.message}")
                AnwProactiveBluetoothResult.ServiceUnavailable
            }
        }
    }
}

internal class AnwSocketDataCallback(
    private val activeIndex: () -> Int,
    private val onFrame: (index: Int, bytes: ByteArray) -> Unit,
    private val onDiagnostic: (String) -> Unit = {},
    private val acceptsFamily: () -> Boolean = { true },
) : IAnwSocketDataCallBack.Stub() {
    private val dropReported = AtomicBoolean(false)

    override fun SocketDataIND(index: Int, data: ByteArray?, length: Int) {
        val active = activeIndex()
        if (!acceptsFamily() || !acceptsAnwFrame(active, index)) {
            reportDroppedFrame(index, active)
            return
        }
        if (data == null || length !in 0..data.size) {
            Log.w(ANW_TAG,
                "ANW socket data dropped index=$index length=$length available=${data?.size ?: -1}")
            return
        }
        runCatching { onFrame(index, data.copyOf(length)) }
    }

    /** Once per callback: a wrong target must be visible without logging every packet. */
    internal fun reportDroppedFrame(index: Int, active: Int) {
        if (!dropReported.compareAndSet(false, true)) return
        AnwDiagnostics.report {
            onDiagnostic(AnwDiagnostics.droppedFrame(AnwTransportFamily.SOCKET, index, active))
        }
    }
}

internal class AnwSppDataCallback(
    private val activeIndex: () -> Int,
    private val onFrame: (index: Int, bytes: ByteArray) -> Unit,
    private val onDiagnostic: (String) -> Unit = {},
    private val acceptsFamily: () -> Boolean = { true },
) : IAnwSPPDataCallBack.Stub() {
    private val dropReported = AtomicBoolean(false)

    override fun SPPDataIND(index: Int, data: ByteArray?, length: Int) {
        val active = activeIndex()
        if (!acceptsFamily() || !acceptsAnwFrame(active, index)) {
            reportDroppedFrame(index, active)
            return
        }
        if (data == null || length !in 0..data.size) {
            Log.w(ANW_TAG,
                "ANW SPP data dropped index=$index length=$length available=${data?.size ?: -1}")
            return
        }
        runCatching { onFrame(index, data.copyOf(length)) }
    }

    internal fun reportDroppedFrame(index: Int, active: Int) {
        if (!dropReported.compareAndSet(false, true)) return
        AnwDiagnostics.report {
            onDiagnostic(AnwDiagnostics.droppedFrame(AnwTransportFamily.SPP, index, active))
        }
    }
}

internal data class AnwConnectedDevice(
    val address: String,
    val name: String?,
)

internal data class AnwLiveConnectionState(
    val device: AnwConnectedDevice?,
    val hfConnected: Boolean,
    val a2dpConnected: Boolean,
) {
    val anyConnected: Boolean
        get() = device != null || hfConnected || a2dpConnected
}

internal data class AnwBluetoothSnapshot(
    val powered: Boolean?,
    val connectedAddress: String?,
    val connectedName: String?,
    val pairedDevices: List<AnwPairedDevice>,
)

private fun normalizeAnwBluetoothAddress(address: String?): String =
    address?.trim()?.replace(":", "")?.replace("-", "")?.uppercase().orEmpty()

internal fun sameAnwBluetoothAddress(a: String?, b: String?): Boolean {
    val normA = normalizeAnwBluetoothAddress(a)
    val normB = normalizeAnwBluetoothAddress(b)
    return normA.isNotEmpty() && normA == normB
}

internal fun isValidAnwBluetoothAddress(address: String?): Boolean {
    val trimmed = address?.trim() ?: return false
    return trimmed.isNotEmpty() && !trimmed.equals(ZERO_BLUETOOTH_ADDRESS, ignoreCase = true)
}

private data class AnwProfileQuery(
    val status: Int,
    val device: AnwConnectedDevice?,
)

private fun queryAnwProfileInfo(anw: Any, profile: Int): AnwProfileQuery {
    // Vendor out-param order is (profile, addr, name, index): the first array receives
    // jni_strConnectedAddr, the second jni_strConnectedName (AnwSdkService dex @019a90).
    val method = AnwServiceMethodCache.getMethod(
        anw.javaClass,
        "ANWBT_GetConnectedDeviceInfo",
        AnwServiceMethodCache.PARAM_PROFILE_INFO,
    )
    return AnwQueryOutBuffers.withProfileInfoBuffers { address, name ->
        val status = method.invoke(anw, profile, address, name, 0) as Int
        if (status < 0) return@withProfileInfoBuffers AnwProfileQuery(status, null)
        val rawAddr = address[0]?.trim()
        if (!isValidAnwBluetoothAddress(rawAddr)) return@withProfileInfoBuffers AnwProfileQuery(status, null)
        AnwProfileQuery(
            status = status,
            device = AnwConnectedDevice(
                address = requireNotNull(rawAddr),
                name = name[0]?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
    }
}

/**
 * Queries `ANWBT_GetConnectedDeviceInfo(profile, addr, name, 0)` for [profile] (`0 = HF`, `2 = A2DP`).
 * Filters negative statuses as well as blank or `"00:00:00:00:00:00"` placeholders.
 */
internal fun readAnwConnectedProfileDevice(anw: Any, profile: Int): AnwConnectedDevice? =
    queryAnwProfileInfo(anw, profile).device

internal fun readAnwProfileConnectStatus(anw: Any, profile: Int): Int? = try {
    val method = AnwServiceMethodCache.getMethodOrNull(
        anw.javaClass,
        "ANWBT_GetConnectStatus",
        AnwServiceMethodCache.PARAM_INT_INT,
    ) ?: return null
    method.invoke(anw, profile, 0) as? Int
} catch (error: Throwable) {
    if (isDeadObjectException(error)) throw error
    null
}

/**
 * Reads joint live BT connection state across HFP (`profile=0`) and A2DP (`profile=2`), combining
 * `ANWBT_GetConnectedDeviceInfo` out-params/status with `ANWBT_GetConnectStatus` when available.
 */
internal fun readAnwLiveConnectionState(anw: Any): AnwLiveConnectionState {
    fun queryProfile(profile: Int): Pair<AnwConnectedDevice?, Boolean> {
        val query = try {
            queryAnwProfileInfo(anw, profile)
        } catch (error: Throwable) {
            if (isDeadObjectException(error)) throw error
            null
        }
        val device = query?.device
        val status = query?.status
        val connected = device != null ||
            status == 1 ||
            readAnwProfileConnectStatus(anw, profile) == 1
        return device to connected
    }
    val (hfDevice, hfConnected) = queryProfile(ANW_PROFILE_HF)
    val (a2dpDevice, a2dpConnected) = queryProfile(ANW_PROFILE_A2DP)
    return AnwLiveConnectionState(
        device = hfDevice ?: a2dpDevice,
        hfConnected = hfConnected,
        a2dpConnected = a2dpConnected,
    )
}

/**
 * The live HFP link, read from the ANW stack that owns the controller
 * (ANWBT_GetConnectedDeviceInfo profile 0 = HF: fills name/address only while
 * m_nHFConnectStatus == 1, -1 when the radio is off). The HSAE phone manager's
 * BTRemoteDeviceInfo is a listener-refreshed cache that can stay null with the
 * phone connected, so it must not be the only source.
 */
internal fun readAnwConnectedHfDevice(anw: Any): AnwConnectedDevice? =
    readAnwConnectedProfileDevice(anw, profile = ANW_PROFILE_HF)

/**
 * Reads the connected phone from HFP (`profile=0`) first and falls back to A2DP (`profile=2`)
 * when HFP is suppressed or transiently empty while Classic BT is already connected.
 */
internal fun readAnwConnectedDevice(anw: Any): AnwConnectedDevice? {
    val hf = try {
        readAnwConnectedProfileDevice(anw, profile = ANW_PROFILE_HF)
    } catch (error: Throwable) {
        if (isDeadObjectException(error)) throw error
        null
    }
    if (hf != null) return hf
    return try {
        readAnwConnectedProfileDevice(anw, profile = ANW_PROFILE_A2DP)
    } catch (error: Throwable) {
        if (isDeadObjectException(error)) throw error
        null
    }
}

internal fun readAnwConnectedHfAddress(anw: Any): String? =
    readAnwConnectedHfDevice(anw)?.address

internal fun readAnwBtPowerStatus(anw: Any): Int? {
    val method = AnwServiceMethodCache.getMethodOrNull(
        anw.javaClass,
        "ANWBT_GetBTPowerStatus",
        AnwServiceMethodCache.PARAM_EMPTY,
    ) ?: return null
    return method.invoke(anw) as? Int
}

internal fun readAnwBluetoothSnapshot(
    anw: Any,
    onDiagnostic: (String) -> Unit = {},
): AnwBluetoothSnapshot {
    val powerStatus = readAnwBtPowerStatus(anw)
    val powered = powerStatus?.let { it == 1 }
    if (powerStatus != null && powerStatus != 1) {
        return AnwBluetoothSnapshot(
            powered = false,
            connectedAddress = null,
            connectedName = null,
            pairedDevices = emptyList(),
        )
    }
    val connected = runCatching { readAnwConnectedDevice(anw) }.getOrNull()
    val paired = readAnwPairedDevices(anw, onDiagnostic = onDiagnostic)
    return AnwBluetoothSnapshot(
        powered = powered,
        connectedAddress = connected?.address,
        connectedName = connected?.name,
        pairedDevices = paired,
    )
}

internal fun resolveAnwTargetCandidates(
    liveAddress: String?,
    pairedDevices: List<AnwPairedDevice>,
    savedAddress: String?,
    preferredAddress: String = "",
): List<String> {
    val trimmedPreferred = preferredAddress.trim()
    if (trimmedPreferred.isNotEmpty()) {
        if (!liveAddress.isNullOrBlank() && sameAnwBluetoothAddress(liveAddress, trimmedPreferred)) {
            return listOf(liveAddress)
        }
        val matched = pairedDevices.firstOrNull {
            sameAnwBluetoothAddress(it.address, trimmedPreferred)
        }?.address ?: trimmedPreferred
        return listOf(matched)
    }
    if (!liveAddress.isNullOrBlank()) return listOf(liveAddress)

    val ordered = mutableListOf<String>()
    fun addUnique(addr: String?) {
        val trimmed = addr?.trim().orEmpty()
        if (trimmed.isNotEmpty() && ordered.none { sameAnwBluetoothAddress(it, trimmed) }) {
            ordered += trimmed
        }
    }
    val trimmedSaved = savedAddress?.trim().orEmpty()
    if (trimmedSaved.isNotEmpty() && pairedDevices.any { sameAnwBluetoothAddress(it.address, trimmedSaved) }) {
        addUnique(trimmedSaved)
    }
    pairedDevices.asReversed().forEach { addUnique(it.address) }
    addUnique(trimmedSaved)
    return ordered
}

internal fun resolveAnwTargetAddress(
    liveAddress: String?,
    pairedDevices: List<AnwPairedDevice>,
    savedAddress: String?,
    preferredAddress: String = "",
): String? = resolveAnwTargetCandidates(
    liveAddress = liveAddress,
    pairedDevices = pairedDevices,
    savedAddress = savedAddress,
    preferredAddress = preferredAddress,
).firstOrNull()

internal fun acquireAnwRemoteAddress(
    anw: Any,
    preferredAddress: String = "",
    savedAddress: String? = null,
    fallbackAddressReader: () -> String? = { null },
    saveConnectedAddress: (String) -> Unit = {},
    onStatus: (String) -> Unit = {},
    sleeper: (Long) -> Unit = { Thread.sleep(it) },
    nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    allowDisconnectOther: Boolean = true,
): String {
    val preferred = preferredAddress.trim()
    var live = readAnwLiveConnectionState(anw)
    if (live.device == null && live.anyConnected) {
        onStatus(
            "ANW live profile connected (hf=${live.hfConnected}, a2dp=${live.a2dpConnected}) " +
                "with empty address; waiting up to ${CONNECTED_ADDRESS_SETTLE_TIMEOUT_MILLIS}ms without dialing",
        )
        val settleDeadline = nowMillis() + CONNECTED_ADDRESS_SETTLE_TIMEOUT_MILLIS
        while (nowMillis() < settleDeadline) {
            try {
                sleeper(DISCONNECT_POLL_INTERVAL_MILLIS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("ANW Bluetooth remote address lookup interrupted").apply { initCause(error) }
            }
            live = readAnwLiveConnectionState(anw)
            if (live.device != null || !live.anyConnected) break
        }
        if (live.device == null && live.anyConnected) {
            val settlePaired = readAnwPairedDevices(anw, onDiagnostic = onStatus)
            val settleCandidates = resolveAnwTargetCandidates(
                liveAddress = null,
                pairedDevices = settlePaired,
                savedAddress = savedAddress,
                preferredAddress = preferred,
            )
            val singleKnownDevice = resolveAnwTargetCandidates(
                liveAddress = null,
                pairedDevices = settlePaired,
                savedAddress = savedAddress,
                preferredAddress = "",
            ).size == 1
            if (singleKnownDevice && settleCandidates.size == 1 &&
                (preferred.isEmpty() || sameAnwBluetoothAddress(settleCandidates[0], preferred))
            ) {
                onStatus("ANW live profile connected with empty address; converging on ${settleCandidates[0]}")
                saveConnectedAddress(settleCandidates[0])
                return settleCandidates[0]
            }
            throw IOException(
                "ANW Bluetooth is connected (hf=${live.hfConnected}, a2dp=${live.a2dpConnected}) " +
                    "but address is unreadable across ${settleCandidates.size} candidates",
            )
        }
    }

    val liveAddress = live.device?.address
    if (!liveAddress.isNullOrBlank()) {
        if (preferred.isEmpty() || sameAnwBluetoothAddress(liveAddress, preferred)) {
            onStatus("ANW HFP already connected to $liveAddress; skipping dial")
            saveConnectedAddress(liveAddress)
            return liveAddress
        }
        if (!allowDisconnectOther) {
            throw IOException(
                "Another Bluetooth phone ($liveAddress) is connected; switch to $preferred to reconnect",
            )
        }
        onStatus("ANW HFP connected to $liveAddress; disconnecting to switch to $preferred")
        val discRc = anwDisconnectMobile(anw)
        if (discRc < 0) {
            onStatus("ANWBT_DisconnectMobile returned $discRc while switching to $preferred")
        } else {
            val disconnectDeadline = nowMillis() + DISCONNECT_TIMEOUT_MILLIS
            while (nowMillis() < disconnectDeadline) {
                if (!readAnwLiveConnectionState(anw).anyConnected) break
                try {
                    sleeper(DISCONNECT_POLL_INTERVAL_MILLIS)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("ANW Bluetooth remote address lookup interrupted").apply { initCause(error) }
                }
            }
        }
        val postDiscLive = readAnwLiveConnectionState(anw)
        val postDiscAddress = postDiscLive.device?.address
        if (!postDiscAddress.isNullOrBlank() && sameAnwBluetoothAddress(postDiscAddress, preferred)) {
            onStatus("ANW HFP switched to $postDiscAddress after disconnect")
            saveConnectedAddress(postDiscAddress)
            return postDiscAddress
        }
        if (postDiscLive.anyConnected) {
            throw IOException(
                "Another Bluetooth phone is still connected; failed to disconnect before switching to $preferred",
            )
        }
    }

    var powerStatus = readAnwBtPowerStatus(anw)
    if (powerStatus == BT_POWER_TURNING_ON) {
        onStatus("ANW bluetooth is turning on (powerStatus=2); waiting up to ${BT_POWER_ON_WAIT_MILLIS}ms")
        val powerDeadline = nowMillis() + BT_POWER_ON_WAIT_MILLIS
        while (powerStatus == BT_POWER_TURNING_ON && nowMillis() < powerDeadline) {
            try {
                sleeper(POLL_INTERVAL_MILLIS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("ANW Bluetooth remote address lookup interrupted").apply { initCause(error) }
            }
            powerStatus = readAnwBtPowerStatus(anw)
        }
    }
    if (powerStatus != null && powerStatus != BT_POWER_ON) {
        val message = "ANW bluetooth is not on (powerStatus=$powerStatus, " +
            "0=off 1=on 2=turning-on 3=turning-off); enable Bluetooth and retry"
        onStatus(message)
        throw IOException(message)
    }

    val paired = readAnwPairedDevices(anw, onDiagnostic = onStatus)
    val candidates = resolveAnwTargetCandidates(
        liveAddress = null,
        pairedDevices = paired,
        savedAddress = savedAddress,
        preferredAddress = preferred,
    )
    val singleKnownDevice = resolveAnwTargetCandidates(
        liveAddress = null,
        pairedDevices = paired,
        savedAddress = savedAddress,
        preferredAddress = "",
    ).size == 1
    onStatus(
        "ANW BT auto-connect: power=${powerStatus ?: "unknown"} " +
            "paired=${paired.size} candidates=${candidates.size}",
    )

    var lastOutcome = if (candidates.isEmpty()) "no_candidates" else "unattempted"
    if (candidates.isNotEmpty()) {
        val totalBudget = if (candidates.size > 1) AUTO_CONNECT_TOTAL_TIMEOUT_MILLIS else AUTO_CONNECT_TIMEOUT_MILLIS
        val overallDeadline = nowMillis() + totalBudget
        val perCandidateBudget = if (candidates.size > 1) MULTI_CANDIDATE_TIMEOUT_MILLIS else AUTO_CONNECT_TIMEOUT_MILLIS

        for (candidate in candidates) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("ANW Bluetooth remote address lookup interrupted")
            }
            val remainingTotal = overallDeadline - nowMillis()
            if (remainingTotal <= 0L) break

            val iterLive = readAnwLiveConnectionState(anw)
            val iterAddr = iterLive.device?.address
            if (!iterAddr.isNullOrBlank()) {
                if (preferred.isEmpty() || sameAnwBluetoothAddress(iterAddr, preferred)) {
                    onStatus("ANW already connected to $iterAddr before dialing $candidate")
                    saveConnectedAddress(iterAddr)
                    return iterAddr
                }
                onStatus("ANW another phone ($iterAddr) connected during candidate loop; stopping dial")
                lastOutcome = "otherConnected=$iterAddr"
                break
            }
            if (iterLive.anyConnected) {
                onStatus("ANW live profile became active before dialing $candidate; stopping dial")
                lastOutcome = "connectedUnreadable"
                break
            }

            val attemptStart = nowMillis()
            var connectResult = anwConnectMobile(anw, candidate, onDiagnostic = onStatus)
            lastOutcome = "rc=$connectResult"
            when {
                connectResult < 0 -> {
                    onStatus("ANWBT_ConnectMobile($candidate) refused with $connectResult")
                }
                connectResult == ANW_CONNECT_ALREADY_CONNECTED -> {
                    val connected = runCatching { readAnwConnectedDevice(anw)?.address }.getOrNull()
                    if (!connected.isNullOrBlank() &&
                        (preferred.isEmpty() || sameAnwBluetoothAddress(connected, preferred))
                    ) {
                        onStatus("ANW HFP already connected to $connected (code=109)")
                        saveConnectedAddress(connected)
                        return connected
                    }
                    if (connected.isNullOrBlank() &&
                        (preferred.isEmpty() || sameAnwBluetoothAddress(candidate, preferred)) &&
                        singleKnownDevice
                    ) {
                        onStatus("ANW HFP already connected (code=109, out-param empty); using $candidate")
                        saveConnectedAddress(candidate)
                        return candidate
                    }
                    lastOutcome = "rc=109_unreadable"
                }
                connectResult == ANW_CONNECT_ALREADY_CONNECTING -> {
                    onStatus("ANW HFP already connecting ($candidate, code=121); awaiting completion...")
                }
                else -> {
                    onStatus("ANWBT_ConnectMobile($candidate) result=$connectResult; waiting for connection...")
                }
            }

            if (connectResult >= 0 && connectResult != ANW_CONNECT_ALREADY_CONNECTED) {
                val candidateDeadline = minOf(overallDeadline, attemptStart + perCandidateBudget)
                var redialedAfterBusy = false
                var abortedOnBusyLive = false
                while (nowMillis() < candidateDeadline) {
                    try {
                        sleeper(POLL_INTERVAL_MILLIS)
                    } catch (error: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("ANW Bluetooth remote address lookup interrupted").apply { initCause(error) }
                    }
                    val connected = runCatching { readAnwConnectedDevice(anw)?.address }.getOrNull()
                    if (!connected.isNullOrBlank() &&
                        (preferred.isEmpty() || sameAnwBluetoothAddress(connected, preferred))
                    ) {
                        onStatus("ANW auto-connected successfully to $connected")
                        saveConnectedAddress(connected)
                        return connected
                    }
                    if (connectResult == ANW_CONNECT_ALREADY_CONNECTING &&
                        !redialedAfterBusy &&
                        nowMillis() - attemptStart >= REDIAL_AFTER_BUSY_MILLIS
                    ) {
                        val busyLive = readAnwLiveConnectionState(anw)
                        val busyAddr = busyLive.device?.address
                        if (!busyAddr.isNullOrBlank()) {
                            if (preferred.isEmpty() || sameAnwBluetoothAddress(busyAddr, preferred)) {
                                onStatus("ANW auto-connected to $busyAddr during busy 121 wait")
                                saveConnectedAddress(busyAddr)
                                return busyAddr
                            }
                            onStatus("ANW another phone ($busyAddr) connected during busy 121 wait; skipping redial")
                            lastOutcome = "otherConnected=$busyAddr"
                            abortedOnBusyLive = true
                            break
                        }
                        if (busyLive.anyConnected) {
                            onStatus("ANW live profile active with unreadable address during busy 121 wait; skipping redial")
                            lastOutcome = "connectedUnreadable=busy"
                            abortedOnBusyLive = true
                            break
                        }
                        redialedAfterBusy = true
                        connectResult = anwConnectMobile(anw, candidate, onDiagnostic = onStatus)
                        lastOutcome = "retryRc=$connectResult"
                        onStatus("ANWBT_ConnectMobile retry after busy 121 -> $connectResult ($candidate)")
                        if (connectResult == ANW_CONNECT_ALREADY_CONNECTED) {
                            val retryConnected = runCatching { readAnwConnectedDevice(anw)?.address }.getOrNull()
                            if (!retryConnected.isNullOrBlank() &&
                                (preferred.isEmpty() || sameAnwBluetoothAddress(retryConnected, preferred))
                            ) {
                                onStatus("ANW HFP already connected to $retryConnected (code=109)")
                                saveConnectedAddress(retryConnected)
                                return retryConnected
                            }
                            if (retryConnected.isNullOrBlank() &&
                                (preferred.isEmpty() || sameAnwBluetoothAddress(candidate, preferred)) &&
                                singleKnownDevice
                            ) {
                                onStatus("ANW HFP already connected on retry (code=109, out-param empty); using $candidate")
                                saveConnectedAddress(candidate)
                                return candidate
                            }
                            lastOutcome = "rc=109_unreadable"
                            break
                        } else if (connectResult < 0) {
                            break
                        }
                    }
                }
                if (lastOutcome.startsWith("rc=1") || lastOutcome.startsWith("retryRc=")) {
                    lastOutcome = "timedOut($lastOutcome)"
                }
                onStatus("ANW auto-connect to $candidate ended ($lastOutcome)")
                if (abortedOnBusyLive || connectResult == ANW_CONNECT_ALREADY_CONNECTING) {
                    break
                }
            }
        }
    }

    val fallbackMac = fallbackAddressReader()?.takeIf { it.isNotBlank() }
    if (fallbackMac != null && (preferred.isEmpty() || sameAnwBluetoothAddress(fallbackMac, preferred))) {
        saveConnectedAddress(fallbackMac)
        return fallbackMac
    }

    throw IOException(
        "ANW Bluetooth remote device is unavailable " +
            "(paired=${paired.size}, tried=${candidates.size}, last=$lastOutcome)",
    )
}

internal data class AnwPairedDevice(
    val address: String,
    val name: String,
    val cod: Int,
)

internal fun readAnwPairedDevices(
    anw: Any,
    onDiagnostic: (String) -> Unit = {},
): List<AnwPairedDevice> {
    val method = AnwServiceMethodCache.getMethodOrNull(
        anw.javaClass,
        "ANWBT_GetPairedList",
        AnwServiceMethodCache.PARAM_PAIRED_LIST,
    ) ?: run {
        onDiagnostic("ANWBT_GetPairedList failed: NoSuchMethodException")
        return emptyList()
    }
    return try {
        AnwQueryOutBuffers.withPairedListBuffers { count, names, addresses, cods ->
            val status = method.invoke(anw, count, names, addresses, cods) as? Int ?: -1
            if (status < 0) {
                onDiagnostic("ANWBT_GetPairedList returned status=$status")
                return@withPairedListBuffers emptyList()
            }
            val total = count[0].coerceIn(0, addresses.size)
            val devices = mutableListOf<AnwPairedDevice>()
            for (i in 0 until total) {
                val addr = addresses[i]?.trim().orEmpty()
                val name = names[i]?.trim().orEmpty()
                if (addr.isNotEmpty()) {
                    devices.add(AnwPairedDevice(addr, name, cods[i]))
                }
            }
            devices
        }
    } catch (error: Throwable) {
        if (isDeadObjectException(error)) throw error
        val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
        onDiagnostic("ANWBT_GetPairedList failed: ${cause.javaClass.simpleName}: ${cause.message}")
        emptyList()
    }
}

internal fun anwConnectMobile(
    anw: Any,
    address: String,
    onDiagnostic: (String) -> Unit = {},
): Int {
    val method = AnwServiceMethodCache.getMethodOrNull(
        anw.javaClass,
        "ANWBT_ConnectMobile",
        AnwServiceMethodCache.PARAM_STRING,
    ) ?: run {
        onDiagnostic("ANWBT_ConnectMobile failed: NoSuchMethodException")
        return -1
    }
    return try {
        method.invoke(anw, address) as? Int ?: -1
    } catch (error: Throwable) {
        if (isDeadObjectException(error)) throw error
        val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
        onDiagnostic("ANWBT_ConnectMobile failed: ${cause.javaClass.simpleName}: ${cause.message}")
        -1
    }
}

internal fun anwDisconnectMobile(anw: Any): Int {
    val method = AnwServiceMethodCache.getMethodOrNull(
        anw.javaClass,
        "ANWBT_DisconnectMobile",
        AnwServiceMethodCache.PARAM_EMPTY,
    ) ?: return -1
    return try {
        method.invoke(anw) as? Int ?: -1
    } catch (error: Throwable) {
        if (isDeadObjectException(error)) throw error
        -1
    }
}

internal const val ANW_CONNECT_ALREADY_CONNECTED = 109
internal const val MAX_BT_SPP_CNT = 4
internal const val ANW_CONNECT_ALREADY_CONNECTING = 121
private const val BT_POWER_ON = 1
private const val BT_POWER_TURNING_ON = 2
private const val BT_POWER_ON_WAIT_MILLIS = 5_000L
private const val KEY_LAST_CONNECTED_BT_ADDRESS = "last_connected_bt_address"
private const val AUTO_CONNECT_TIMEOUT_MILLIS = 12_000L
private const val MULTI_CANDIDATE_TIMEOUT_MILLIS = 8_000L
private const val AUTO_CONNECT_TOTAL_TIMEOUT_MILLIS = 18_000L
private const val REDIAL_AFTER_BUSY_MILLIS = 3_000L
private const val POLL_INTERVAL_MILLIS = 500L
private const val DISCONNECT_TIMEOUT_MILLIS = 5_000L
private const val DISCONNECT_POLL_INTERVAL_MILLIS = 250L
private const val CONNECTED_ADDRESS_SETTLE_POLLS = 2
private const val CONNECTED_ADDRESS_SETTLE_TIMEOUT_MILLIS = 3_000L
private const val ANW_PROFILE_HF = 0
private const val ANW_PROFILE_A2DP = 2
private const val ZERO_BLUETOOTH_ADDRESS = "00:00:00:00:00:00"

internal sealed class AnwProactiveBluetoothResult {
    object ServiceUnavailable : AnwProactiveBluetoothResult()
    data class BluetoothOff(val powerStatus: Int) : AnwProactiveBluetoothResult()
    object BluetoothTurningOn : AnwProactiveBluetoothResult()
    data class Connected(
        val address: String,
        val name: String?,
        val snapshot: AnwBluetoothSnapshot,
    ) : AnwProactiveBluetoothResult()

    data class OtherDeviceConnected(
        val connectedAddress: String,
        val preferredAddress: String,
        val snapshot: AnwBluetoothSnapshot,
    ) : AnwProactiveBluetoothResult()

    data class NoKnownDevices(val snapshot: AnwBluetoothSnapshot) : AnwProactiveBluetoothResult()
    data class Dialing(
        val address: String,
        val name: String?,
        val candidateIndex: Int,
        val candidateCount: Int,
        val alreadyConnecting: Boolean,
        val snapshot: AnwBluetoothSnapshot,
    ) : AnwProactiveBluetoothResult()

    data class Refused(
        val address: String,
        val name: String?,
        val code: Int,
        val snapshot: AnwBluetoothSnapshot,
    ) : AnwProactiveBluetoothResult()
}

internal fun AnwProactiveBluetoothResult.snapshotOrNull(): AnwBluetoothSnapshot? = when (this) {
    is AnwProactiveBluetoothResult.Connected -> snapshot
    is AnwProactiveBluetoothResult.OtherDeviceConnected -> snapshot
    is AnwProactiveBluetoothResult.NoKnownDevices -> snapshot
    is AnwProactiveBluetoothResult.Dialing -> snapshot
    is AnwProactiveBluetoothResult.Refused -> snapshot
    AnwProactiveBluetoothResult.ServiceUnavailable,
    is AnwProactiveBluetoothResult.BluetoothOff,
    AnwProactiveBluetoothResult.BluetoothTurningOn -> null
}

/**
 * Performs a single HFP/A2DP check/dial pass for foreground auto-connect or explicit launch:
 * disconnects an existing non-preferred phone only when [allowDisconnectOther] is true, and
 * cycles across known paired candidates using [candidateIndex].
 */
internal fun attemptAnwProactiveBluetoothConnect(
    anw: Any,
    preferredAddress: String = "",
    savedAddress: String? = null,
    candidateIndex: Int = 0,
    allowDisconnectOther: Boolean = false,
    saveConnectedAddress: (String) -> Unit = {},
    onDiagnostic: (String) -> Unit = {},
    sleeper: (Long) -> Unit = { Thread.sleep(it) },
    nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
): AnwProactiveBluetoothResult {
    val preferred = preferredAddress.trim()
    val powerStatus = readAnwBtPowerStatus(anw)
    if (powerStatus == BT_POWER_TURNING_ON) {
        onDiagnostic("ANW BT proactive: powerStatus=2 (turning on)")
        return AnwProactiveBluetoothResult.BluetoothTurningOn
    }
    if (powerStatus != null && powerStatus != BT_POWER_ON) {
        onDiagnostic("ANW BT proactive: bluetooth off powerStatus=$powerStatus")
        return AnwProactiveBluetoothResult.BluetoothOff(powerStatus)
    }

    var live = readAnwLiveConnectionState(anw)
    val paired = readAnwPairedDevices(anw, onDiagnostic = onDiagnostic)
    fun snapshotWith(device: AnwConnectedDevice?) = AnwBluetoothSnapshot(
        powered = powerStatus?.let { it == BT_POWER_ON },
        connectedAddress = device?.address,
        connectedName = device?.name,
        pairedDevices = paired,
    )

    if (live.device == null && live.anyConnected) {
        onDiagnostic(
            "ANW BT proactive: live profile connected (hf=${live.hfConnected}, a2dp=${live.a2dpConnected}) " +
                "with empty address; waiting without dialing",
        )
        for (poll in 0 until CONNECTED_ADDRESS_SETTLE_POLLS) {
            try {
                sleeper(DISCONNECT_POLL_INTERVAL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            live = readAnwLiveConnectionState(anw)
            if (live.device != null || !live.anyConnected) break
        }
        if (live.device == null && live.anyConnected) {
            val settleCandidates = resolveAnwTargetCandidates(
                liveAddress = null,
                pairedDevices = paired,
                savedAddress = savedAddress,
                preferredAddress = preferred,
            )
            val singleKnownDevice = resolveAnwTargetCandidates(
                liveAddress = null,
                pairedDevices = paired,
                savedAddress = savedAddress,
                preferredAddress = "",
            ).size == 1
            if (settleCandidates.isEmpty()) {
                return AnwProactiveBluetoothResult.NoKnownDevices(snapshotWith(null))
            }
            val settleIdx = ((candidateIndex % settleCandidates.size) + settleCandidates.size) % settleCandidates.size
            val settleTarget = settleCandidates[settleIdx]
            val settleTargetName = paired.firstOrNull {
                sameAnwBluetoothAddress(it.address, settleTarget)
            }?.name?.takeIf { it.isNotBlank() }
            if (singleKnownDevice && settleCandidates.size == 1 &&
                (preferred.isEmpty() || sameAnwBluetoothAddress(settleTarget, preferred))
            ) {
                saveConnectedAddress(settleTarget)
                return AnwProactiveBluetoothResult.Connected(
                    settleTarget,
                    settleTargetName,
                    snapshotWith(AnwConnectedDevice(settleTarget, settleTargetName)),
                )
            }
            return AnwProactiveBluetoothResult.Dialing(
                address = settleTarget,
                name = settleTargetName,
                candidateIndex = settleIdx,
                candidateCount = settleCandidates.size,
                alreadyConnecting = true,
                snapshot = snapshotWith(null),
            )
        }
    }

    val connectedDevice = live.device
    if (connectedDevice != null) {
        if (preferred.isEmpty() || sameAnwBluetoothAddress(connectedDevice.address, preferred)) {
            saveConnectedAddress(connectedDevice.address)
            return AnwProactiveBluetoothResult.Connected(
                connectedDevice.address,
                connectedDevice.name,
                snapshotWith(connectedDevice),
            )
        }
        if (!allowDisconnectOther) {
            onDiagnostic("ANW BT proactive: another phone is connected; skipping background disconnect")
            return AnwProactiveBluetoothResult.OtherDeviceConnected(
                connectedDevice.address,
                preferred,
                snapshotWith(connectedDevice),
            )
        }
        val previousAddr = connectedDevice.address
        onDiagnostic("ANW BT proactive: another phone ($previousAddr) connected; disconnecting to switch to $preferred")
        val discRc = anwDisconnectMobile(anw)
        if (discRc < 0) {
            onDiagnostic("ANWBT_DisconnectMobile returned $discRc while switching to $preferred")
        } else {
            val disconnectDeadline = nowMillis() + DISCONNECT_TIMEOUT_MILLIS
            while (nowMillis() < disconnectDeadline) {
                if (!readAnwLiveConnectionState(anw).anyConnected) break
                try {
                    sleeper(DISCONNECT_POLL_INTERVAL_MILLIS)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("ANW Bluetooth remote address lookup interrupted").apply { initCause(error) }
                }
            }
        }
        val postLive = readAnwLiveConnectionState(anw)
        val postDevice = postLive.device
        if (postDevice != null) {
            if (sameAnwBluetoothAddress(postDevice.address, preferred)) {
                saveConnectedAddress(postDevice.address)
                return AnwProactiveBluetoothResult.Connected(
                    postDevice.address,
                    postDevice.name,
                    snapshotWith(postDevice),
                )
            }
            return AnwProactiveBluetoothResult.OtherDeviceConnected(
                postDevice.address,
                preferred,
                snapshotWith(postDevice),
            )
        }
        if (postLive.anyConnected) {
            return AnwProactiveBluetoothResult.OtherDeviceConnected(
                connectedAddress = previousAddr,
                preferredAddress = preferred,
                snapshot = snapshotWith(null),
            )
        }
    }

    val snapshot = snapshotWith(null)
    val candidates = resolveAnwTargetCandidates(
        liveAddress = null,
        pairedDevices = paired,
        savedAddress = savedAddress,
        preferredAddress = preferred,
    )
    val singleKnownDevice = resolveAnwTargetCandidates(
        liveAddress = null,
        pairedDevices = paired,
        savedAddress = savedAddress,
        preferredAddress = "",
    ).size == 1
    if (candidates.isEmpty()) {
        onDiagnostic("ANW BT proactive: no known/paired devices")
        return AnwProactiveBluetoothResult.NoKnownDevices(snapshot)
    }

    val idx = ((candidateIndex % candidates.size) + candidates.size) % candidates.size
    val target = candidates[idx]
    val targetName = paired.firstOrNull {
        sameAnwBluetoothAddress(it.address, target)
    }?.name?.takeIf { it.isNotBlank() }

    val rc = anwConnectMobile(anw, target, onDiagnostic = onDiagnostic)
    return when {
        rc == ANW_CONNECT_ALREADY_CONNECTED -> {
            val postConnected = runCatching { readAnwConnectedDevice(anw) }.getOrNull()
            val postSnapshot = snapshot.copy(
                connectedAddress = postConnected?.address,
                connectedName = postConnected?.name,
            )
            when {
                postConnected != null &&
                    (preferred.isEmpty() || sameAnwBluetoothAddress(postConnected.address, preferred)) -> {
                    saveConnectedAddress(postConnected.address)
                    onDiagnostic("ANW BT proactive: already connected (109) name=${postConnected.name.orEmpty()}")
                    AnwProactiveBluetoothResult.Connected(postConnected.address, postConnected.name, postSnapshot)
                }
                postConnected != null -> {
                    onDiagnostic("ANW BT proactive: another phone already connected (109)")
                    AnwProactiveBluetoothResult.OtherDeviceConnected(postConnected.address, preferred, postSnapshot)
                }
                singleKnownDevice && (preferred.isEmpty() || sameAnwBluetoothAddress(target, preferred)) -> {
                    saveConnectedAddress(target)
                    onDiagnostic("ANW BT proactive: already connected (109, out-param empty); using target")
                    AnwProactiveBluetoothResult.Connected(
                        target,
                        targetName,
                        snapshot.copy(connectedAddress = target, connectedName = targetName),
                    )
                }
                else -> {
                    val reason = if (!singleKnownDevice) "multiple paired devices" else "does not match preferred"
                    onDiagnostic("ANW BT proactive: already connected (109, out-param empty, $reason)")
                    AnwProactiveBluetoothResult.OtherDeviceConnected(
                        connectedAddress = if (!singleKnownDevice) "" else target,
                        preferredAddress = preferred,
                        snapshot = snapshot,
                    )
                }
            }
        }
        rc == ANW_CONNECT_ALREADY_CONNECTING -> {
            onDiagnostic("ANW BT proactive: candidate ${idx + 1}/${candidates.size} already connecting (121)")
            AnwProactiveBluetoothResult.Dialing(
                address = target,
                name = targetName,
                candidateIndex = idx,
                candidateCount = candidates.size,
                alreadyConnecting = true,
                snapshot = snapshot,
            )
        }
        rc >= 0 -> {
            onDiagnostic("ANW BT proactive: dialing candidate ${idx + 1}/${candidates.size} rc=$rc")
            AnwProactiveBluetoothResult.Dialing(
                address = target,
                name = targetName,
                candidateIndex = idx,
                candidateCount = candidates.size,
                alreadyConnecting = false,
                snapshot = snapshot,
            )
        }
        else -> {
            onDiagnostic("ANW BT proactive: connect refused rc=$rc candidate=${idx + 1}/${candidates.size}")
            AnwProactiveBluetoothResult.Refused(target, targetName, rc, snapshot)
        }
    }
}
