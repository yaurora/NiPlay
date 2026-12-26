package com.shilapi.xcertplay.network

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.annotation.TargetApi
import com.shilapi.xcertplay.compat.closeCompat
import com.shilapi.xcertplay.compat.isLocationEnabledCompat
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Creates a temporary Wi-Fi Direct group owner, preferring 5 GHz, that can also be joined as a legacy AP.
 *
 * Android 10+ creates a temporary group. Android 9's public overload can create or reuse a
 * persistent system profile; [close] removes the active group without deleting saved profiles.
 */
class WifiP2pGroupManager(
    context: Context,
    private val diagnostic: (String) -> Unit = {},
    private val preferredChannel: Int = WifiP2pChannels.AUTO,
    private val require5GHz: Boolean = false,
    private val interfaceAddressReader: (String) -> List<InetAddress> = ::readInterfaceAddresses,
    private val validateReadyTimeoutMillis: Long = VALIDATE_READY_TIMEOUT_MILLIS,
    private val legacyCleanupQueryTimeoutMillis: Long = LEGACY_CHANNEL_CLEANUP_QUERY_TIMEOUT_MILLIS,
) : WirelessHotspotManager {
    init {
        require(WifiP2pChannels.isValid(preferredChannel)) { "Unsupported Wi-Fi Direct channel: $preferredChannel" }
        require(validateReadyTimeoutMillis > 0) { "validateReadyTimeoutMillis must be positive" }
        require(legacyCleanupQueryTimeoutMillis > 0) { "legacyCleanupQueryTimeoutMillis must be positive" }
    }
    private val appContext = context.applicationContext
    private val p2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        ?: throw IllegalStateException("WifiP2pManager is unavailable")
    private val stateLock = Object()
    // The legacy channel API changes shared supplicant state, rather than this Channel object.
    // Keep selection, compensation and Channel.close ordered even when startup is cancelled.
    private val legacyChannelLock = Any()
    private var legacyRestrictionOwned = false
    private val random = SecureRandom()
    private val configurationMemory = P2pConfigurationMemory(appContext)
    private var rememberedAttempt: P2pConfigurationMemory.Record? = null
    private var pendingSuccess: (() -> Boolean)? = null
    private var carPlayConfirmed = false
    private val ownership = appContext.getSharedPreferences("carplay_wifi_p2p", Context.MODE_PRIVATE)
    private val ssidPrefix by lazy {
        // ANDROID_ID is scoped to the signing key, user and device on our supported OS versions.
        val id = runCatching { Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID) }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: ownership.getString("fallback_id", null)
            ?: java.util.UUID.randomUUID().toString().also {
                check(ownership.edit().putString("fallback_id", it).commit())
            }
        P2pOwnership.prefix(appContext.packageName, id)
    }

    private var channel: WifiP2pManager.Channel? = null
    private var callbackThread: HandlerThread? = null
    private var created = false
    private var activeGroup: WirelessHotspotInfo? = null
    private var closed = false
    private var startAttempt: StartAttempt? = null
    @Volatile private var observedCreatedName: String? = null
    @Volatile private var requestedName: String? = null

    override fun connectionDiagnosticSnapshot(): String = when (val query = queryActiveGroup(synchronized(stateLock) { if (closed) null else channel })) {
        GroupQuery.Unavailable -> "p2pGroup=unavailable association=unknown"
        GroupQuery.Timeout -> "p2pGroup=callback_timeout association=unknown"
        GroupQuery.Interrupted -> "p2pGroup=interrupted association=unknown"
        is GroupQuery.Failed -> "p2pGroup=unavailable failureClass=${query.failureClass} association=unknown"
        is GroupQuery.Answered -> {
            val group = query.group
            if (group == null) "p2pGroup=absent association=unknown"
            else "p2pGroup=present owner=${group.isGroupOwner} " +
                "sameGroup=${group.networkName == observedCreatedName} " +
                "reportedP2pClients=${group.clientList.size} association=unknown legacyClients=not_exposed"
        }
    }

    override fun hasAssociatedClient(): Boolean {
        val current = synchronized(stateLock) { if (closed) null else channel } ?: return false
        val expectedName = observedCreatedName
        val query = queryActiveGroup(current) as? GroupQuery.Answered ?: return false
        val group = query.group ?: return false
        return group.isGroupOwner &&
            (expectedName == null || group.networkName == expectedName) &&
            group.clientList.isNotEmpty()
    }

    private fun queryActiveGroup(current: WifiP2pManager.Channel?): GroupQuery {
        if (current == null) return GroupQuery.Unavailable
        val result = AtomicReference<WifiP2pGroup?>()
        val latch = CountDownLatch(1)
        return try {
            p2pManager.requestGroupInfo(current) { result.set(it); latch.countDown() }
            if (!latch.await(500, TimeUnit.MILLISECONDS)) {
                GroupQuery.Timeout
            } else {
                GroupQuery.Answered(result.get())
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            GroupQuery.Interrupted
        } catch (error: RuntimeException) {
            GroupQuery.Failed(error.javaClass.simpleName)
        }
    }

    private sealed interface GroupQuery {
        data class Answered(val group: WifiP2pGroup?) : GroupQuery
        data object Unavailable : GroupQuery
        data object Timeout : GroupQuery
        data object Interrupted : GroupQuery
        data class Failed(val failureClass: String) : GroupQuery
    }

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        val legacyChannels = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        if (legacyChannels) {
            diagnostic("Wi-Fi P2P legacy channel API sdk=${Build.VERSION.SDK_INT}")
        }
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "WifiP2pGroupManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        val attempt = StartAttempt()
        synchronized(stateLock) {
            check(!closed) { "WifiP2pGroupManager is closed" }
            check(startAttempt == null && !created) {
                "A Wi-Fi P2P group is already starting or active"
            }
            startAttempt = attempt
        }

        val thread = HandlerThread("xcertplay-wifi-p2p").apply { start() }
        attempt.thread = thread
        val deadlineNanos = deadlineAfter(timeoutMillis)
        val credentials = if (legacyChannels) null else randomCredentials()

        try {
            val station = readStation()
            val stationFrequency = station.alignmentFrequency
            val fiveGhz = checkPrerequisites(station)
            if (!fiveGhz && preferredChannel == WifiP2pChannels.AUTO) {
                diagnostic("Wi-Fi P2P 5 GHz skipped: the Wi-Fi chip reports no 5 GHz band")
            }
            val remembered = configurationMemory.read()
            val preferred = remembered?.takeIf {
                preferredChannel == WifiP2pChannels.AUTO && it.stationMHz == stationFrequency
            }
            diagnostic("Wi-Fi P2P channel preference=${WifiP2pChannels.describe(preferredChannel)} " +
                "frequencyMHz=${WifiP2pChannels.frequencyMhz(preferredChannel) ?: "auto"}")
            diagnostic(when {
                WifiP2pChannels.band(preferredChannel) != null -> "Wi-Fi P2P remembered skipped=band_preference"
                preferredChannel != WifiP2pChannels.AUTO -> "Wi-Fi P2P remembered skipped=manual_channel"
                preferred != null -> {
                    val position = if (P2pStartupRecovery.plan(stationFrequency, preferred.request).first() == preferred.request)
                        "first" else "deferred"
                    "Wi-Fi P2P remembered $position mode=${preferred.request.mode} frequencyMHz=${preferred.request.frequencyMHz ?: "auto"}"
                }
                remembered != null -> "Wi-Fi P2P remembered skipped=station_channel_changed"
                else -> "Wi-Fi P2P remembered unavailable"
            })
            val p2pChannel = p2pManager.initialize(
                appContext,
                thread.looper,
                createChannelListener(attempt),
            )
            attempt.channel = p2pChannel
            synchronized(stateLock) {
                ensureStartActiveLocked(attempt)
                channel = p2pChannel
                callbackThread = thread
            }

            if (!legacyChannels) logP2pState(attempt, p2pChannel)
            // Preferences disappear on reinstall, but the scoped namespace survives.
            val existing = requestGroupInfo(
                attempt,
                p2pChannel,
                minOf(remainingNanos(deadlineNanos), INITIAL_GROUP_QUERY_TIMEOUT_NANOS),
                requireResponse = true,
            )
            diagnostic("Wi-Fi P2P existingGroup=${existing != null}")
            var staleUnformedGroupName: String? = null
            if (existing != null) {
                if (!P2pOwnership.canReclaim(existing.isGroupOwner, existing.networkName,
                        ownership.getString("owned_ssid", null), ssidPrefix)) {
                    throw P2pResetRequiredException()
                }
                val reused = tryReuseExistingGroup(
                    attempt = attempt,
                    channel = p2pChannel,
                    existing = existing,
                    legacyChannels = legacyChannels,
                    fiveGhz = fiveGhz,
                    stationFrequency = stationFrequency,
                    deadlineNanos = deadlineNanos,
                )
                if (reused != null) return reused
                diagnostic("Wi-Fi P2P reclaiming retained owned group")
                val reclaimStarted = System.nanoTime()
                val removeFailureReason = removeGroupBlocking(p2pChannel, existing.networkName)
                if (legacyChannels && removeFailureReason == WifiP2pManager.BUSY &&
                    isStaleUnformedLegacyGroup(attempt, p2pChannel, existing)
                ) {
                    // API 19 InactiveState holds the pre-reset unformed mGroup and rejects REMOVE_GROUP with BUSY
                    // until a new createGroup overwrites it (F55).
                    staleUnformedGroupName = existing.networkName
                    diagnostic("Wi-Fi P2P bypassing stale unformed legacy group after remove BUSY")
                } else {
                    val removalDeadline = minOf(deadlineNanos, deadlineAfter(REMOVE_GROUP_TIMEOUT_MILLIS))
                    // The framework can hold group info back until the old interface is down: about
                    // 0.6 s on a Galaxy Note20 (Android 13), longer than one poll. Wait up to the
                    // removal deadline for each answer instead of calling the wait a failure.
                    while (requestGroupInfo(attempt, p2pChannel, remainingNanos(removalDeadline), requireResponse = true) != null) {
                        if (remainingNanos(removalDeadline) == 0L) throw IOException("Wi-Fi Direct reset did not finish")
                        synchronized(stateLock) { waitNanos(TimeUnit.MILLISECONDS.toNanos(100)) }
                    }
                    diagnostic("Wi-Fi P2P retained group removed afterMs=${(System.nanoTime() - reclaimStarted) / NANOS_PER_MILLISECOND}")
                }
            }

            val creation = P2pStartupRecovery.create(
                stationFrequency = stationFrequency,
                preferred = preferred?.request,
                preferredChannel = preferredChannel,
                // Band-only requests need the API 29 WifiP2pConfig; the legacy path pins channels.
                bandRequests = !legacyChannels,
                fiveGhz = fiveGhz,
                beforeRetry = {
                    ensureStartActive(attempt)
                    // Do not cancel discovery, toggle Wi-Fi, or remove a newly observed group.
                    // A competing app may have acquired the radio since our rejected request.
                    synchronized(stateLock) { waitNanos(TimeUnit.MILLISECONDS.toNanos(500)) }
                    ensureStartActive(attempt)
                    checkPrerequisites(readStation())
                    val observed = requestGroupInfo(
                        attempt,
                        p2pChannel,
                        minOf(remainingNanos(deadlineNanos), INITIAL_GROUP_QUERY_TIMEOUT_NANOS),
                        requireResponse = true,
                    )
                    if (observed != null) {
                        val sameStaleGhost = legacyChannels &&
                            staleUnformedGroupName != null &&
                            observed.isGroupOwner &&
                            observed.networkName == staleUnformedGroupName &&
                            isStaleUnformedLegacyGroup(attempt, p2pChannel, observed)
                        if (!sameStaleGhost) {
                            throw P2pResetRequiredException()
                        }
                    }
                },
                busyCause = { rejection ->
                    P2pHotspotConflict.failure(Build.VERSION.SDK_INT, CarHotspotStatus.isEnabled(appContext), rejection)
                        ?.also { diagnostic("Wi-Fi P2P refused beside the car hotspot replyMs=${rejection.replyMillis}; not asking again") }
                },
                request = { selection ->
                    ensureStartActive(attempt)
                    if (remainingNanos(deadlineNanos) == 0L) throw IOException("Wi-Fi Direct startup timed out")
                    if (legacyChannels) requestLegacyOperatingChannel(attempt, p2pChannel, selection)
                    val config = if (legacyChannels || selection.mode == P2pCreationMode.SYSTEM_DEFAULT) null else {
                        val targetCredentials = requireNotNull(credentials)
                        P2pConfigBuildDiagnostics.build(Build.VERSION.SDK_INT, selection, diagnostic) {
                            val builder = WifiP2pConfig.Builder()
                                .setNetworkName(targetCredentials.ssid)
                                .setPassphrase(targetCredentials.passphrase)
                            when (selection.mode) {
                                P2pCreationMode.BAND_5_GHZ -> builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                                P2pCreationMode.BAND_2_GHZ -> builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                                else -> builder.setGroupOperatingFrequency(requireNotNull(selection.frequencyMHz))
                            }
                            builder.build()
                        }
                    }
                    if (config != null && !ownership.edit().putString("owned_ssid", requireNotNull(credentials).ssid).commit()) {
                        throw IOException("Could not record Wi-Fi P2P group ownership")
                    }
                    val request = CreateRequest()
                    // Keep the requested SSID from the value we supplied. Some Android 10
                    // vendor frameworks omit WifiP2pConfig.getNetworkName(), even though they
                    // support the API 29 Builder methods used above. Reading config.networkName
                    // therefore throws NoSuchMethodError on those devices.
                    requestedName = if (config == null) null else requireNotNull(credentials).ssid
                    synchronized(stateLock) {
                        ensureStartActiveLocked(attempt)
                        attempt.request = request
                    }
                    diagnostic("Wi-Fi P2P create mode=${selection.mode} frequencyMHz=${selection.frequencyMHz ?: "auto"}")
                    // The API 29 overload with null config uses system-generated credentials
                    // without requesting a persistent group, unlike the older two-argument API.
                    val usingRemembered = preferred?.request == selection
                    if (usingRemembered) synchronized(stateLock) { rememberedAttempt = preferred }
                    try {
                        if (legacyChannels) {
                            p2pManager.createGroup(p2pChannel, createActionListener(attempt, request))
                        } else {
                            p2pManager.createGroup(p2pChannel, config, createActionListener(attempt, request))
                        }
                        awaitGroupCreated(attempt, request, deadlineNanos, timeoutMillis)
                    } catch (failure: P2pCreateRejected) {
                        if (usingRemembered && failure.reason == WifiP2pManager.ERROR && preferred != null) {
                            if (configurationMemory.forget(preferred)) diagnostic("Wi-Fi P2P remembered cleared=create_rejected")
                        }
                        throw failure
                    }
                },
            )
            val started = if (legacyChannels) {
                awaitUsableGroupLegacy(
                    attempt = attempt,
                    channel = p2pChannel,
                    creation = creation,
                    deadlineNanos = deadlineNanos,
                    timeoutMillis = timeoutMillis,
                    awaitGroupFormedFirst = staleUnformedGroupName != null,
                )
            } else {
                awaitUsableGroup(
                    attempt = attempt,
                    channel = p2pChannel,
                    creation = creation,
                    credentials = if (creation.mode == P2pCreationMode.SYSTEM_DEFAULT) null else credentials,
                    deadlineNanos = deadlineNanos,
                    timeoutMillis = timeoutMillis,
                )
            }
            val group = started.info
            recordOwnedGroup(
                ssid = group.ssid,
                channel = group.channel,
                frequencyMHz = group.frequencyMHz,
                bandLabel = group.bandLabel,
                channelHint = group.iap2ChannelHint,
            )
            diagnostic("Wi-Fi P2P ready mode=${creation.mode} band=${group.bandLabel} channel=${group.channel} " +
                "frequencyMHz=${group.frequencyMHz} verified=${!legacyChannels}")
            diagnostic(P2pBandVerification.diagnostic(
                creation,
                started.actual,
                acceptedBySupplicant = legacyChannels && creation.frequencyMHz != null,
            ))
            if (!legacyChannels) {
                val band = WifiP2pChannels.band(preferredChannel)
                if (band != null) {
                    // Any channel inside the chosen band is acceptable; the other band is not.
                    if (!band.contains(group.frequencyMHz)) {
                        throw P2pChannelUnavailableException(preferredChannel,
                            "The car selected channel ${group.channel} (${group.bandLabel}) instead.")
                    }
                } else if (preferredChannel != WifiP2pChannels.AUTO && group.frequencyMHz != creation.frequencyMHz) {
                    throw P2pChannelUnavailableException(preferredChannel,
                        "The car selected channel ${group.channel} instead.")
                }
            }
            synchronized(stateLock) {
                ensureStartActiveLocked(attempt)
                created = true
                activeGroup = group
                startAttempt = null
                // Manual experiments must not replace the proven automatic configuration.
                pendingSuccess = if (!legacyChannels && preferredChannel == WifiP2pChannels.AUTO) {
                    {
                        configurationMemory.remember(creation, requireNotNull(group.frequencyMHz), stationFrequency)
                    }
                } else null
            }
            return group
        } catch (failure: Exception) {
            diagnostic("Wi-Fi P2P startup stopped type=${failure.javaClass.simpleName}")
            cleanupFailedStart(attempt)
            throw failure
        }
    }

    override fun onCarPlayConfirmed() = synchronized(stateLock) {
        if (closed || !created || carPlayConfirmed) return@synchronized
        val save = pendingSuccess ?: return@synchronized
        // Storage failure must not interrupt a working CarPlay session.
        carPlayConfirmed = true
        val saved = runCatching { save() }.getOrDefault(false)
        diagnostic("Wi-Fi P2P remembered saved=$saved proof=authenticated_first_frame")
    }

    override fun close() {
        val attempt: StartAttempt?
        val activeChannel: WifiP2pManager.Channel?
        val activeThread: HandlerThread?
        val cancelInFlight: Boolean
        val removeGroup: Boolean
        val ownsAttemptCleanup: Boolean
        synchronized(stateLock) {
            if (closed) return
            closed = true
            if (!carPlayConfirmed) rememberedAttempt?.let {
                if (configurationMemory.forget(it)) diagnostic("Wi-Fi P2P remembered cleared=session_unconfirmed")
            }
            pendingSuccess = null
            attempt = startAttempt
            attempt?.stopped = true
            ownsAttemptCleanup = attempt == null || !attempt.cleanedUp
            if (attempt != null && ownsAttemptCleanup) attempt.cleanedUp = true
            stateLock.notifyAll()
            activeChannel = channel ?: attempt?.channel
            activeThread = callbackThread ?: attempt?.thread
            cancelInFlight = ownsAttemptCleanup && attempt?.request?.let { !it.completed } == true
            removeGroup = ownsAttemptCleanup && (created || attempt?.createSucceeded == true)
            channel = null
            callbackThread = null
            startAttempt = null
            activeGroup = null
        }
        if (!ownsAttemptCleanup) return

        synchronized(legacyChannelLock) {
            attempt?.cleanupInProgress = true
        }
        if (cancelInFlight && activeChannel != null) {
            cancelConnectBlocking(activeChannel)
        }
        val effectiveRemoveGroup = synchronized(stateLock) {
            removeGroup || attempt?.createSucceeded == true
        }
        val allowUnidentifiedLegacyOwned =
            effectiveRemoveGroup && (observedCreatedName ?: requestedName).isNullOrBlank()
        if (effectiveRemoveGroup && activeChannel != null &&
            (attempt == null || attempt.detachedGroupRemoved.compareAndSet(false, true))
        ) {
            removeGroupBlocking(
                activeChannel,
                allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
            )
        }
        val shouldReleaseLegacy = synchronized(legacyChannelLock) { legacyRestrictionOwned }
        if (shouldReleaseLegacy && activeChannel != null) {
            releaseLegacyChannelRestriction(
                activeChannel,
                allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
            )
        }
        synchronized(legacyChannelLock) {
            activeChannel?.closeCompat()
            attempt?.channelClosed = true
        }
        activeThread?.quitSafely()
    }

    private fun createChannelListener(
        attempt: StartAttempt,
    ): WifiP2pManager.ChannelListener = object : WifiP2pManager.ChannelListener {
        override fun onChannelDisconnected() {
            failAttempt(attempt, IOException("Wi-Fi P2P channel disconnected"))
        }
    }

    private fun createActionListener(
        attempt: StartAttempt,
        request: CreateRequest,
    ): WifiP2pManager.ActionListener = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            val activeChannel = attempt.channel
            val removeDetachedGroup = synchronized(stateLock) {
                if (request.completed) return
                request.completed = true
                attempt.createSucceeded = true
                if (startAttempt === attempt && attempt.request === request && !attempt.stopped && !closed) {
                    created = true
                    stateLock.notifyAll()
                    false
                } else true
            }
            if (removeDetachedGroup && attempt.detachedGroupRemoved.compareAndSet(false, true)) {
                val allowUnidentifiedLegacyOwned = (observedCreatedName ?: requestedName).isNullOrBlank()
                val useTempChannel = synchronized(legacyChannelLock) {
                    attempt.cleanupInProgress || attempt.channelClosed || activeChannel == null
                }
                if (!useTempChannel && activeChannel != null) {
                    removeGroup(
                        activeChannel,
                        waitForCallback = false,
                        allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
                    )
                } else {
                    cleanupDetachedGroupOnTempChannel(allowUnidentifiedLegacyOwned)
                }
            }
        }

        override fun onFailure(reason: Int) {
            val replyMillis = (System.nanoTime() - request.createdNanos) / NANOS_PER_MILLISECOND
            synchronized(stateLock) {
                if (request.completed || attempt.request !== request) return
                request.completed = true
                request.failure = P2pCreateRejected(reason,
                    "Wi-Fi P2P createGroup failed: ${failureReason(reason)} (code=$reason)", replyMillis)
                stateLock.notifyAll()
            }
            diagnostic("Wi-Fi P2P create rejected code=$reason reason=${failureReason(reason)} replyMs=$replyMillis")
        }
    }

    private fun failAttempt(attempt: StartAttempt, failure: IOException) {
        synchronized(stateLock) {
            if (startAttempt === attempt && !attempt.stopped && !closed) {
                if (attempt.failure == null) attempt.failure = failure
                stateLock.notifyAll()
            }
        }
    }

    private fun requestLegacyOperatingChannel(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        selection: P2pCreationRequest,
    ) {
        synchronized(legacyChannelLock) {
            ensureStartActive(attempt)
            val requested = selection.frequencyMHz
            if (requested == null) {
                // A failed creation can leave our successful pin behind. Default creation
                // must not inherit it, or reset a restriction this manager never applied.
                if (legacyRestrictionOwned && !clearLegacyChannelRestriction(channel)) {
                    throw IOException("Wi-Fi Direct could not clear its previous channel restriction")
                }
                return
            }
            val operatingChannel = WifiP2pLegacyChannels.operatingChannelFor(requested)
                ?: throw P2pCreateRejected(
                    WifiP2pManager.ERROR,
                    "Wi-Fi Direct cannot request ${requested}MHz on this Android release",
                )
            val accepted = try {
                WifiP2pLegacyChannels.apply(p2pManager, channel, operatingChannel, diagnostic)
            } catch (unknown: LegacyChannelOutcomeUnknown) {
                legacyRestrictionOwned = true
                throw unknown
            }
            if (!accepted) {
                throw P2pCreateRejected(
                    WifiP2pManager.ERROR,
                    "Wi-Fi Direct could not pin channel $operatingChannel on this Android release",
                )
            }
            legacyRestrictionOwned = true
            ensureStartActive(attempt)
            diagnostic("Wi-Fi P2P legacy channel applied channel=$operatingChannel frequencyMHz=$requested")
        }
    }

    /** Releases any owned legacy channel pin without holding [legacyChannelLock] during blocking IPC. */
    private fun releaseLegacyChannelRestriction(
        channel: WifiP2pManager.Channel,
        allowUnidentifiedLegacyOwned: Boolean = false,
    ) {
        if (!synchronized(legacyChannelLock) { legacyRestrictionOwned }) return
        // Startup interruption must not prevent compensation of its submitted command.
        // Restore the caller's interrupt status after the bounded cleanup attempt.
        val wasInterrupted = Thread.interrupted()
        val result = AtomicReference<WifiP2pGroup?>()
        val reply = CountDownLatch(1)
        try {
            p2pManager.requestGroupInfo(channel) { result.set(it); reply.countDown() }
            if (!await(reply, TimeUnit.MILLISECONDS.toNanos(legacyCleanupQueryTimeoutMillis))) {
                diagnostic("Wi-Fi P2P legacy channel cleanup skipped=group_unknown")
                return
            }
            val current = result.get()
            val expectedName = observedCreatedName ?: requestedName
            val ours = current == null || (
                current.isGroupOwner && if (!expectedName.isNullOrBlank()) {
                    current.networkName == expectedName
                } else {
                    isLegacyUnidentifiedOwnedGroup(current, allowUnidentifiedLegacyOwned)
                }
            )
            if (!ours) {
                diagnostic("Wi-Fi P2P legacy channel cleanup skipped=another_app_owns_group")
                return
            }
            clearLegacyChannelRestriction(channel)
        } catch (failure: Exception) {
            diagnostic("Wi-Fi P2P legacy channel cleanup failed failureClass=${failure.javaClass.simpleName}")
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    private fun clearLegacyChannelRestriction(channel: WifiP2pManager.Channel): Boolean {
        val cleared = WifiP2pLegacyChannels.apply(p2pManager, channel, 0, diagnostic)
        if (cleared) synchronized(legacyChannelLock) { legacyRestrictionOwned = false }
        diagnostic("Wi-Fi P2P legacy channel restriction cleared=$cleared")
        return cleared
    }

    private fun awaitGroupCreated(
        attempt: StartAttempt,
        request: CreateRequest,
        deadlineNanos: Long,
        timeoutMillis: Long,
    ) {
        synchronized(stateLock) {
            while (true) {
                ensureStartActiveLocked(attempt)
                attempt.failure?.let { throw it }
                request.failure?.let { throw it }
                if (attempt.createSucceeded) return

                val remainingNanos = remainingNanos(deadlineNanos)
                if (remainingNanos <= 0) {
                    throw IOException(
                        "Timed out after ${timeoutMillis}ms waiting for Wi-Fi P2P group creation",
                    )
                }
                waitNanos(remainingNanos)
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun awaitUsableGroup(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        creation: P2pCreationRequest,
        credentials: Credentials?,
        deadlineNanos: Long,
        timeoutMillis: Long,
    ): StartedGroup {
        var lastReason = "group information was not available"
        while (true) {
            ensureStartActive(attempt)
            val remainingNanos = remainingNanos(deadlineNanos)
            if (remainingNanos <= 0) {
                throw IOException(
                    "Timed out after ${timeoutMillis}ms waiting for a usable Wi-Fi P2P group: " +
                        lastReason,
                )
            }

            val group = requestGroupInfo(
                attempt = attempt,
                channel = channel,
                timeoutNanos = minOf(remainingNanos, REQUEST_POLL_NANOS),
            )
            if (group == null) continue
            if (!group.isGroupOwner) {
                throw IOException("Wi-Fi P2P device became a group client instead of owner")
            }

            val networkName = group.networkName?.takeIf { it.isNotBlank() }
            if (credentials != null && networkName != null && networkName != credentials.ssid) {
                throw IOException("Wi-Fi Direct returned an unexpected group")
            }
            if (networkName != null && observedCreatedName == null) {
                observedCreatedName = networkName
            }
            val passphrase = group.passphrase?.takeIf { it.isNotBlank() }
                ?: credentials?.passphrase
            val interfaceName = group.getInterface()?.takeIf { it.isNotBlank() }
            val frequencyMHz = group.frequency
            val channelNumber = wifiFrequencyMhzToChannel(frequencyMHz)
            val actual = P2pBandVerification.fromFrequency(frequencyMHz)
            if (
                networkName == null || passphrase == null ||
                interfaceName == null ||
                frequencyMHz <= 0 ||
                channelNumber == null
            ) {
                // An incomplete group is a transient poll result, not a verdict: enforcing the
                // required band here would fail a group that simply has not reported yet.
                lastReason = "incomplete group details frequencyMHz=$frequencyMHz"
                continue
            }
            enforceRequiredBand(creation, actual)
            val band = when {
                is5Ghz(frequencyMHz) -> "5 GHz"
                frequencyMHz in 2412..2484 -> "2.4 GHz"
                else -> throw IOException("Wi-Fi P2P returned an unsupported band at ${frequencyMHz}MHz")
            }

            val hostAddress = awaitInterfaceAddress(attempt, interfaceName, deadlineNanos)
                ?: requestConnectionAddress(
                    attempt = attempt,
                    channel = channel,
                    timeoutNanos = minOf(remainingNanos(deadlineNanos), REQUEST_POLL_NANOS),
                )
            if (hostAddress == null) {
                lastReason = "interface $interfaceName has no usable IPv6 or IPv4 address"
                continue
            }

            return StartedGroup(
                info = WirelessHotspotInfo(
                    ssid = networkName,
                    passphrase = passphrase,
                    security = groupSecurity(group),
                    channel = channelNumber,
                    frequencyMHz = frequencyMHz,
                    bssid = interfaceHardwareAddress(interfaceName)
                        ?: group.owner?.deviceAddress?.takeIf { it.isNotBlank() },
                    interfaceName = interfaceName,
                    hostAddress = hostAddress,
                    bandLabel = band,
                    backend = WirelessHotspotBackend.WIFI_P2P,
                ),
                actual = actual,
            )
        }
    }

    private fun awaitUsableGroupLegacy(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        creation: P2pCreationRequest,
        deadlineNanos: Long,
        timeoutMillis: Long,
        awaitGroupFormedFirst: Boolean = false,
    ): StartedGroup {
        var lastReason = "group information was not available"
        var groupFormedConfirmed = !awaitGroupFormedFirst
        while (true) {
            ensureStartActive(attempt)
            val remainingNanos = remainingNanos(deadlineNanos)
            if (remainingNanos <= 0) {
                throw IOException(
                    "Timed out after ${timeoutMillis}ms waiting for a usable Wi-Fi P2P group: " +
                        lastReason,
                )
            }
            if (!groupFormedConfirmed) {
                val connectionInfo = requestConnectionInfoState(
                    attempt = attempt,
                    channel = channel,
                    timeoutNanos = minOf(remainingNanos, REQUEST_POLL_NANOS),
                )
                if (connectionInfo == null || !connectionInfo.groupFormed || !connectionInfo.isGroupOwner) {
                    lastReason = "group formation has not completed"
                    pauseLegacyGroupPoll(deadlineNanos)
                    continue
                }
                groupFormedConfirmed = true
            }

            val group = requestGroupInfo(
                attempt = attempt,
                channel = channel,
                timeoutNanos = minOf(remainingNanos, REQUEST_POLL_NANOS),
            )
            if (group == null) {
                pauseLegacyGroupPoll(deadlineNanos)
                continue
            }
            if (!group.isGroupOwner) {
                throw IOException("Wi-Fi P2P device became a group client instead of owner")
            }

            val networkName = group.networkName?.takeIf { it.isNotBlank() }
            if (networkName != null && observedCreatedName == null) {
                observedCreatedName = networkName
            }
            val passphrase = group.passphrase?.takeIf { it.isNotBlank() }
            val interfaceName = legacyGroupInterface(group)
            if (networkName == null || passphrase == null || interfaceName == null) {
                lastReason = "incomplete group details ssid=${networkName != null} " +
                    "passphrase=${passphrase != null} interface=${interfaceName != null}"
                pauseLegacyGroupPoll(deadlineNanos)
                continue
            }
            val actual = P2pBandVerification.fromGroup(group)
            enforceRequiredBand(creation, actual)

            val hostAddress = awaitInterfaceAddress(attempt, interfaceName, deadlineNanos)
                ?: requestConnectionAddress(
                    attempt = attempt,
                    channel = channel,
                    timeoutNanos = minOf(remainingNanos(deadlineNanos), REQUEST_POLL_NANOS),
                )
            if (hostAddress == null) {
                lastReason = "interface $interfaceName has no usable IPv6 or IPv4 address"
                pauseLegacyGroupPoll(deadlineNanos)
                continue
            }

            val legacyChannelHint = actual.channel
                ?: creation.frequencyMHz?.let(WifiP2pLegacyChannels::operatingChannelFor)
                ?: 0

            return StartedGroup(
                info = WirelessHotspotInfo(
                    ssid = networkName,
                    passphrase = passphrase,
                    security = groupSecurity(group),
                    channel = actual.channel ?: 0,
                    frequencyMHz = actual.frequencyMHz,
                    bssid = interfaceHardwareAddress(interfaceName)
                        ?: group.owner?.deviceAddress?.takeIf { it.isNotBlank() },
                    interfaceName = interfaceName,
                    hostAddress = hostAddress,
                    bandLabel = actual.band?.label ?: "Unknown",
                    backend = WirelessHotspotBackend.WIFI_P2P,
                    iap2ChannelHint = legacyChannelHint,
                ),
                actual = actual,
            )
        }
    }

    private fun pauseLegacyGroupPoll(deadlineNanos: Long) {
        synchronized(stateLock) {
            val sleepNanos = minOf(remainingNanos(deadlineNanos), LEGACY_GROUP_POLL_NANOS)
            if (sleepNanos > 0) waitNanos(sleepNanos)
        }
    }

    private fun enforceRequiredBand(
        creation: P2pCreationRequest,
        actual: P2pBandVerification.Observation,
    ) {
        if (!require5GHz) return
        val failure = P2pBandVerification.require5GHzFailure(actual) ?: return
        diagnostic(P2pBandVerification.diagnostic(creation, actual))
        throw IOException(failure)
    }

    private fun requestGroupInfo(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        timeoutNanos: Long,
        requireResponse: Boolean = false,
    ): WifiP2pGroup? {
        val result = AtomicReference<WifiP2pGroup?>()
        val latch = CountDownLatch(1)
        p2pManager.requestGroupInfo(channel) {
            // Keep the first identity returned after our successful creation. A later global
            // broadcast may describe a replacement group belonging to another app.
            if (attempt.createSucceeded && observedCreatedName == null && it?.isGroupOwner == true &&
                (requestedName == null || it.networkName == requestedName)) {
                observedCreatedName = it.networkName
            }
            result.set(it)
            latch.countDown()
        }
        if (!await(latch, timeoutNanos)) {
            if (requireResponse) throw IOException("Wi-Fi Direct did not respond")
            return null
        }
        ensureStartActive(attempt)
        return result.get()
    }

    private fun tryReuseExistingGroup(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        existing: WifiP2pGroup,
        legacyChannels: Boolean,
        fiveGhz: Boolean,
        stationFrequency: Int?,
        deadlineNanos: Long,
    ): WirelessHotspotInfo? {
        if (!existing.isGroupOwner) return null
        val networkName = existing.networkName?.takeIf { it.isNotBlank() } ?: return null
        val passphrase = existing.passphrase?.takeIf { it.isNotBlank() } ?: return null
        val interfaceName = (if (legacyChannels) legacyGroupInterface(existing) else existing.getInterface())
            ?.takeIf { it.isNotBlank() } ?: return null

        val frequencyMHz: Int?
        val channelNumber: Int
        val bandLabel: String
        val iap2ChannelHint: Int
        if (legacyChannels) {
            val obs = P2pBandVerification.fromGroup(existing)
            val plan = resolveLegacyReuseChannelPlan(
                existingSsid = networkName,
                ownedSsid = ownership.getString(KEY_OWNED_SSID, null),
                ownedPreferredChannel = if (ownership.contains(KEY_OWNED_PREFERRED_CHANNEL)) {
                    ownership.getInt(KEY_OWNED_PREFERRED_CHANNEL, Int.MIN_VALUE)
                } else {
                    null
                },
                ownedChannel = ownership.getInt(KEY_OWNED_CHANNEL, 0),
                ownedFrequencyMHz = ownership.getInt(KEY_OWNED_FREQUENCY_MHZ, 0).takeIf { it > 0 },
                ownedBandLabel = ownership.getString(KEY_OWNED_BAND_LABEL, null),
                preferredChannel = preferredChannel,
                require5GHz = require5GHz,
                stationFrequency = stationFrequency,
                observedChannel = obs.channel,
                observedFrequencyMHz = obs.frequencyMHz,
                observedBandLabel = obs.band?.label,
                ownedChannelHint = ownership.getInt(KEY_OWNED_CHANNEL_HINT, 0),
            ) ?: return null
            frequencyMHz = plan.frequencyMHz
            channelNumber = plan.channel
            bandLabel = plan.bandLabel
            iap2ChannelHint = plan.iap2ChannelHint
        } else {
            val obs = P2pBandVerification.fromGroup(existing)
            if (require5GHz && P2pBandVerification.require5GHzFailure(obs) != null) return null
            val freq = obs.frequencyMHz ?: return null
            val ch = obs.channel ?: return null
            val requestedBand = WifiP2pChannels.band(preferredChannel)
            val requestedFreq = WifiP2pChannels.frequencyMhz(preferredChannel)
            val matchesPlan = when {
                requestedBand != null -> requestedBand.contains(freq)
                requestedFreq != null -> freq == requestedFreq
                stationFrequency != null -> freq == stationFrequency
                fiveGhz -> is5Ghz(freq)
                else -> freq in 2412..2484
            }
            if (!matchesPlan) return null
            bandLabel = obs.band?.label ?: return null
            frequencyMHz = freq
            channelNumber = ch
            iap2ChannelHint = 0
        }

        val remaining = remainingNanos(deadlineNanos)
        if (remaining <= 0L) return null
        val connectionInfo = requestConnectionInfoState(attempt, channel, minOf(remaining, REQUEST_POLL_NANOS))
            ?: return null
        if (!connectionInfo.groupFormed || !connectionInfo.isGroupOwner) return null

        val selected = HotspotAddressPolicy.select(interfaceAddressReader(interfaceName)) ?: return null
        val hostAddress = if (selected is Inet6Address) {
            val nif = networkInterface(interfaceName)
            if (nif != null && selected.scopeId != nif.index) {
                runCatching { Inet6Address.getByAddress(null, selected.address, nif) }.getOrDefault(selected)
            } else {
                selected
            }
        } else {
            selected
        }

        observedCreatedName = networkName
        recordOwnedGroup(
            ssid = networkName,
            channel = channelNumber,
            frequencyMHz = frequencyMHz,
            bandLabel = bandLabel,
            channelHint = iap2ChannelHint,
        )
        val info = WirelessHotspotInfo(
            ssid = networkName,
            passphrase = passphrase,
            security = groupSecurity(existing),
            channel = channelNumber,
            frequencyMHz = frequencyMHz,
            bssid = interfaceHardwareAddress(interfaceName)
                ?: existing.owner?.deviceAddress?.takeIf { it.isNotBlank() },
            interfaceName = interfaceName,
            hostAddress = hostAddress,
            bandLabel = bandLabel,
            backend = WirelessHotspotBackend.WIFI_P2P,
            iap2ChannelHint = iap2ChannelHint,
        )
        diagnostic("Wi-Fi P2P reusing ready owned group band=${info.bandLabel} channel=${info.channel} " +
            "frequencyMHz=${info.frequencyMHz} verified=${!legacyChannels}")
        synchronized(stateLock) {
            ensureStartActiveLocked(attempt)
            created = true
            activeGroup = info
            startAttempt = null
            pendingSuccess = null
        }
        return info
    }

    private fun requestConnectionAddress(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        timeoutNanos: Long,
    ): InetAddress? {
        val info = requestConnectionInfoState(attempt, channel, timeoutNanos) ?: return null
        if (!info.groupFormed) return null
        return info.groupOwnerAddress?.takeUnless(InetAddress::isAnyLocalAddress)
    }

    private fun requestConnectionInfoState(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        timeoutNanos: Long,
    ): WifiP2pInfo? {
        val result = AtomicReference<WifiP2pInfo?>()
        val latch = CountDownLatch(1)
        p2pManager.requestConnectionInfo(channel) {
            result.set(it)
            latch.countDown()
        }
        if (!await(latch, timeoutNanos)) return null
        ensureStartActive(attempt)
        return result.get()
    }

    private fun await(latch: CountDownLatch, timeoutNanos: Long): Boolean = try {
        val waitNanos = timeoutNanos.coerceAtLeast(1L)
        latch.await(waitNanos, TimeUnit.NANOSECONDS)
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Interrupted while waiting for Wi-Fi P2P", interrupted)
    }

    private fun interfaceAddress(interfaceName: String): InetAddress? {
        val networkInterface = networkInterface(interfaceName) ?: return null
        val address = HotspotAddressPolicy.select(Collections.list(networkInterface.inetAddresses))
            ?: return null
        if (address !is Inet6Address || address.scopeId == networkInterface.index) return address
        return runCatching { Inet6Address.getByAddress(null, address.address, networkInterface) }
            .getOrDefault(address)
    }

    private fun awaitInterfaceAddress(
        attempt: StartAttempt,
        interfaceName: String,
        startupDeadlineNanos: Long,
    ): InetAddress? {
        val addressDeadline = minOf(startupDeadlineNanos, deadlineAfter(2_000))
        while (true) {
            ensureStartActive(attempt)
            val address = interfaceAddress(interfaceName)
            if (address is Inet4Address) return address
            // Publish only the current interface snapshot. A link-local address seen earlier
            // may disappear while DHCP/group configuration is still changing.
            if (remainingNanos(addressDeadline) <= 0) return address
            Thread.sleep(100)
        }
    }

    private data class Station(val state: SupplicantState?, val reportedFrequency: Int?) {
        // A vendor may retain the last frequency after disconnecting. Only align to an
        // established Wi-Fi association; internet validation is deliberately irrelevant.
        val alignmentFrequency: Int?
            get() = reportedFrequency?.takeIf { state == SupplicantState.COMPLETED && it > 0 }
    }

    @Suppress("DEPRECATION")
    private fun readStation(): Station = runCatching {
        val info = (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
        Station(info?.supplicantState, info?.frequency?.takeIf { it > 0 })
    }.getOrDefault(Station(null, null))

    /** Returns false only when Wi-Fi is on and reports no 5 GHz band; it also reads false while Wi-Fi is off. */
    private fun checkPrerequisites(station: Station): Boolean {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val fiveGhzSupported = runCatching { wifi?.is5GHzBandSupported }.getOrNull()
        val wifiEnabled = runCatching { wifi?.isWifiEnabled }.getOrNull()
        val locationEnabled = runCatching {
            (appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabledCompat()
        }.getOrNull()
        val required = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        val granted = if (Build.VERSION.SDK_INT >= 23) {
            appContext.checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED
        } else {
            appContext.packageManager.checkPermission(required, appContext.packageName) == PackageManager.PERMISSION_GRANTED
        }
        val locationAccessMode = if (Build.VERSION.SDK_INT in 29..32) runCatching {
            appContext.getSystemService(AppOpsManager::class.java)?.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_FINE_LOCATION, android.os.Process.myUid(), appContext.packageName)
        }.getOrNull() else null
        diagnostic("Wi-Fi P2P preflight wifiEnabled=$wifiEnabled locationEnabled=$locationEnabled permissionGranted=$granted locationAccessMode=${locationAccessMode ?: "unknown"} stationMHz=${station.alignmentFrequency ?: "unknown"} stationState=${station.state ?: "unknown"} reportedStationMHz=${station.reportedFrequency ?: "unknown"} fiveGhzSupported=${fiveGhzSupported ?: "unknown"}")
        if (!granted) throw IOException(if (Build.VERSION.SDK_INT >= 33)
            "Allow Nearby devices for DiPlay in the head unit's app permissions"
            else "Allow precise Location for DiPlay in the head unit's app permissions")
        if (wifiEnabled == false) throw IOException("Turn on Wi-Fi in the head unit's settings, then reconnect")
        // Location mode is diagnostic only: AOSP createGroup does not require it to be on.
        // Do not block firmware where Wi-Fi Direct works with Location services disabled.
        return !(wifiEnabled == true && fiveGhzSupported == false)
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun logP2pState(attempt: StartAttempt, channel: WifiP2pManager.Channel) {
        val result = AtomicReference<Int?>()
        val latch = CountDownLatch(1)
        p2pManager.requestP2pState(channel) { state -> result.set(state); latch.countDown() }
        await(latch, REQUEST_POLL_NANOS)
        ensureStartActive(attempt)
        diagnostic("Wi-Fi P2P frameworkState=${result.get() ?: "unknown"}")
    }

    private fun interfaceHardwareAddress(interfaceName: String): String? =
        networkInterface(interfaceName)
            ?.hardwareAddress
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun networkInterface(interfaceName: String): NetworkInterface? = try {
        NetworkInterface.getByName(interfaceName)
    } catch (_: SocketException) {
        null
    }

    private fun groupSecurity(group: WifiP2pGroup): Iap2WirelessSecurity {
        if (Build.VERSION.SDK_INT < 36) return Iap2WirelessSecurity.WPA_WPA2
        return when (group.securityType) {
            WifiP2pGroup.SECURITY_TYPE_WPA2_PSK -> Iap2WirelessSecurity.WPA_WPA2
            WifiP2pGroup.SECURITY_TYPE_WPA3_COMPATIBILITY ->
                Iap2WirelessSecurity.WPA3_TRANSITION
            WifiP2pGroup.SECURITY_TYPE_WPA3_SAE -> Iap2WirelessSecurity.WPA3_ONLY
            // Several vendor supplicants report an authentication key management the framework
            // cannot classify, which surfaces as UNKNOWN rather than as a concrete cipher suite.
            // The group itself is still the plain WPA2-PSK group this device creates by default,
            // so keep the assumption every older Android release relies on instead of aborting a
            // bring-up that has already resolved its SSID, band, interface and host address.
            WifiP2pGroup.SECURITY_TYPE_UNKNOWN -> {
                diagnostic("Wi-Fi P2P security type not reported by the framework; assuming WPA2-PSK")
                Iap2WirelessSecurity.WPA_WPA2
            }
            else -> throw IOException(
                "Unsupported Wi-Fi P2P security type: ${group.securityType}",
            )
        }
    }

    private fun randomCredentials(): Credentials = Credentials(
        ssid = "$ssidPrefix${randomToken(4)}",
        passphrase = randomToken(16),
    )

    private fun randomToken(length: Int): String =
        buildString(length) {
            repeat(length) {
                append(TOKEN_ALPHABET[random.nextInt(TOKEN_ALPHABET.length)])
            }
        }

    private fun ensureStartActive(attempt: StartAttempt) {
        synchronized(stateLock) {
            ensureStartActiveLocked(attempt)
        }
    }

    private fun ensureStartActiveLocked(attempt: StartAttempt) {
        if (closed) throw IOException("WifiP2pGroupManager closed while starting")
        if (startAttempt !== attempt) throw IOException("Wi-Fi P2P startup was cancelled")
        if (attempt.stopped) throw IOException("Wi-Fi P2P group stopped before startup completed")
        attempt.failure?.let { throw it }
    }

    private fun cleanupFailedStart(attempt: StartAttempt) {
        val failedChannel: WifiP2pManager.Channel?
        val failedThread: HandlerThread?
        val cancelInFlight: Boolean
        val removeGroup: Boolean
        synchronized(stateLock) {
            if (startAttempt === attempt) startAttempt = null
            attempt.stopped = true
            val ownsAttemptCleanup = !attempt.cleanedUp
            if (ownsAttemptCleanup) attempt.cleanedUp = true
            stateLock.notifyAll()
            if (!ownsAttemptCleanup) return
            failedChannel = attempt.channel
            failedThread = attempt.thread
            cancelInFlight = attempt.request?.let { !it.completed } == true
            removeGroup = attempt.createSucceeded
            created = false
            activeGroup = null
            if (channel === failedChannel) channel = null
            if (callbackThread === failedThread) callbackThread = null
        }
        synchronized(legacyChannelLock) {
            attempt.cleanupInProgress = true
        }
        if (cancelInFlight && failedChannel != null) {
            cancelConnectBlocking(failedChannel)
        }
        val effectiveRemoveGroup = synchronized(stateLock) {
            removeGroup || attempt.createSucceeded
        }
        val allowUnidentifiedLegacyOwned =
            effectiveRemoveGroup && (observedCreatedName ?: requestedName).isNullOrBlank()
        if (effectiveRemoveGroup && failedChannel != null &&
            attempt.detachedGroupRemoved.compareAndSet(false, true)
        ) {
            removeGroupBlocking(
                failedChannel,
                allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
            )
        }
        val shouldReleaseLegacy = synchronized(legacyChannelLock) { legacyRestrictionOwned }
        if (shouldReleaseLegacy && failedChannel != null) {
            releaseLegacyChannelRestriction(
                failedChannel,
                allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
            )
        }
        synchronized(legacyChannelLock) {
            failedChannel?.closeCompat()
            attempt.channelClosed = true
        }
        failedThread?.quitSafely()
    }

    private fun cancelConnectBlocking(channel: WifiP2pManager.Channel) {
        val latch = CountDownLatch(1)
        try {
            p2pManager.cancelConnect(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    diagnostic("Wi-Fi P2P cancelConnect code=$reason reason=${failureReason(reason)}")
                    latch.countDown()
                }
            })
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Wi-Fi P2P cancelConnect could not be issued", failure)
            latch.countDown()
        }
        try {
            latch.await(CANCEL_CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun cleanupDetachedGroupOnTempChannel(allowUnidentifiedLegacyOwned: Boolean) {
        val tempThread = HandlerThread("diplay-p2p-detached-cleanup").apply { start() }
        var tempChannel: WifiP2pManager.Channel? = null
        try {
            tempChannel = runCatching { p2pManager.initialize(appContext, tempThread.looper, null) }.getOrNull()
            if (tempChannel != null) {
                removeGroupBlocking(
                    tempChannel,
                    allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
                )
                synchronized(legacyChannelLock) {
                    releaseLegacyChannelRestriction(
                        tempChannel,
                        allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
                    )
                }
            }
        } finally {
            runCatching { tempChannel?.closeCompat() }
            tempThread.quitSafely()
        }
    }

    internal fun isLegacyUnidentifiedOwnedGroup(
        current: WifiP2pGroup,
        allowUnidentifiedLegacyOwned: Boolean,
    ): Boolean =
        allowUnidentifiedLegacyOwned &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            current.isGroupOwner &&
            !current.networkName.isNullOrBlank() &&
            current.networkName.startsWith("DIRECT-")

    private fun isStaleUnformedLegacyGroup(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        existing: WifiP2pGroup,
    ): Boolean {
        val connectionInfo = requestConnectionInfoState(attempt, channel, REQUEST_POLL_NANOS)
            ?: return false
        if (connectionInfo.groupFormed) return false
        val interfaceName = legacyGroupInterface(existing) ?: return true
        return interfaceAddressReader(interfaceName).isEmpty()
    }

    private fun removeGroupBlocking(
        channel: WifiP2pManager.Channel,
        expectedName: String? = observedCreatedName ?: requestedName,
        allowUnidentifiedLegacyOwned: Boolean = false,
    ): Int? = removeGroup(
        channel,
        waitForCallback = true,
        expectedName = expectedName,
        allowUnidentifiedLegacyOwned = allowUnidentifiedLegacyOwned,
    )

    private fun removeGroup(
        channel: WifiP2pManager.Channel,
        waitForCallback: Boolean,
        expectedName: String? = observedCreatedName ?: requestedName,
        allowUnidentifiedLegacyOwned: Boolean = false,
    ): Int? {
        val latch = CountDownLatch(1)
        val failureReason = AtomicReference<Int?>()
        try {
            p2pManager.requestGroupInfo(channel) { current ->
                if (current == null) {
                    latch.countDown()
                    return@requestGroupInfo
                }
                // Cleanup needs this attempt's exact identity. The reinstall namespace used at
                // startup is broader and could also match a newer DiPlay session.
                val ours = current.isGroupOwner && if (!expectedName.isNullOrBlank()) {
                    current.networkName == expectedName
                } else {
                    isLegacyUnidentifiedOwnedGroup(current, allowUnidentifiedLegacyOwned)
                }
                if (!ours) {
                    diagnostic("Wi-Fi P2P cleanup skipped=another_app_owns_group")
                    latch.countDown()
                    return@requestGroupInfo
                }
                p2pManager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        latch.countDown()
                    }

                    override fun onFailure(reason: Int) {
                        failureReason.set(reason)
                        diagnostic("Wi-Fi P2P remove rejected code=$reason reason=${failureReason(reason)}")
                        latch.countDown()
                    }
                })
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Wi-Fi P2P removeGroup could not be issued", failure)
            latch.countDown()
        }
        if (!waitForCallback) return null
        try {
            latch.await(REMOVE_GROUP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return failureReason.get()
    }

    override fun validateReady() {
        // Keep the proven API29+ group lifecycle unchanged. This additional pre-publication
        // gate is only for the legacy path, whose framework cannot report the actual frequency.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        val requiredPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        val permissionGranted = if (Build.VERSION.SDK_INT >= 23) {
            appContext.checkSelfPermission(requiredPermission) == PackageManager.PERMISSION_GRANTED
        } else {
            appContext.packageManager.checkPermission(requiredPermission, appContext.packageName) ==
                PackageManager.PERMISSION_GRANTED
        }
        if (!permissionGranted) throw IOException("Wi-Fi P2P permission is no longer granted")
        val currentChannel: WifiP2pManager.Channel
        val expected: WirelessHotspotInfo
        synchronized(stateLock) {
            if (closed || !created) throw IOException("Wi-Fi P2P group is not active")
            currentChannel = channel ?: throw IOException("Wi-Fi P2P channel is not active")
            expected = activeGroup ?: throw IOException("Wi-Fi P2P group details are unavailable")
        }
        val result = AtomicReference<WifiP2pGroup?>()
        val latch = CountDownLatch(1)
        try {
            p2pManager.requestGroupInfo(currentChannel) {
                result.set(it)
                latch.countDown()
            }
        } catch (failure: RuntimeException) {
            throw IOException("Wi-Fi P2P group validation failed", failure)
        }
        awaitValidationResponse(latch, currentChannel, expected)
        synchronized(stateLock) {
            if (closed || !created || channel !== currentChannel || activeGroup !== expected) {
                throw IOException("Wi-Fi P2P group changed during validation")
            }
        }
        val interfaceName = expected.interfaceName
            ?: throw IOException("Wi-Fi P2P group interface is unavailable")
        val addresses = interfaceAddressReader(interfaceName)
        legacyP2pReadinessFailure(expected, result.get(), addresses)?.let { throw IOException(it) }
    }

    private fun awaitValidationResponse(
        latch: CountDownLatch,
        currentChannel: WifiP2pManager.Channel,
        expected: WirelessHotspotInfo,
    ) {
        val deadlineNanos = deadlineAfter(validateReadyTimeoutMillis)
        while (true) {
            val stepNanos = minOf(remainingNanos(deadlineNanos), VALIDATE_POLL_STEP_NANOS)
            if (stepNanos > 0L && await(latch, stepNanos)) return
            synchronized(stateLock) {
                if (closed || !created || channel !== currentChannel || activeGroup !== expected) {
                    throw IOException("Wi-Fi P2P group changed during validation")
                }
            }
            if (remainingNanos(deadlineNanos) <= 0L) {
                throw IOException("Wi-Fi P2P group validation timed out")
            }
        }
    }

    private fun waitNanos(nanos: Long) {
        val millis = nanos / NANOS_PER_MILLISECOND
        val remainder = (nanos % NANOS_PER_MILLISECOND).toInt()
        try {
            stateLock.wait(millis, remainder)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while waiting for Wi-Fi P2P", interrupted)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingNanos(deadlineNanos: Long): Long =
        (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)

    private fun failureReason(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi P2P is unsupported"
        WifiP2pManager.BUSY -> "Wi-Fi P2P is busy"
        WifiP2pManager.ERROR -> "generic error"
        WifiP2pManager.NO_PERMISSION -> "permission denied"
        else -> "reason $reason"
    }

    private fun is5Ghz(frequencyMHz: Int): Boolean = frequencyMHz in 5150..5895

    private fun recordOwnedGroup(
        ssid: String,
        channel: Int,
        frequencyMHz: Int?,
        bandLabel: String,
        channelHint: Int = 0,
    ) {
        if (!ownership.edit()
                .putString(KEY_OWNED_SSID, ssid)
                .putInt(KEY_OWNED_PREFERRED_CHANNEL, preferredChannel)
                .putInt(KEY_OWNED_CHANNEL, channel)
                .putInt(KEY_OWNED_FREQUENCY_MHZ, frequencyMHz ?: 0)
                .putString(KEY_OWNED_BAND_LABEL, bandLabel)
                .putInt(KEY_OWNED_CHANNEL_HINT, channelHint)
                .commit()
        ) {
            throw IOException("Could not record Wi-Fi P2P group ownership")
        }
    }

    private data class StartedGroup(
        val info: WirelessHotspotInfo,
        val actual: P2pBandVerification.Observation,
    )

    private class StartAttempt {
        var channel: WifiP2pManager.Channel? = null
        var thread: HandlerThread? = null
        var createSucceeded = false
        var request: CreateRequest? = null
        var failure: IOException? = null
        var stopped = false
        var cleanupInProgress = false
        var channelClosed = false
        var cleanedUp = false
        val detachedGroupRemoved = AtomicBoolean(false)
    }

    private class CreateRequest {
        val createdNanos = System.nanoTime()
        var completed = false
        var failure: P2pCreateRejected? = null
    }

    private class Credentials(
        val ssid: String,
        val passphrase: String,
    )

    private companion object {
        const val TAG = "xcertplay-usb"
        const val KEY_OWNED_SSID = "owned_ssid"
        const val KEY_OWNED_PREFERRED_CHANNEL = "owned_preferred_channel"
        const val KEY_OWNED_CHANNEL = "owned_channel"
        const val KEY_OWNED_FREQUENCY_MHZ = "owned_frequency_mhz"
        const val KEY_OWNED_BAND_LABEL = "owned_band_label"
        const val KEY_OWNED_CHANNEL_HINT = "owned_channel_hint"
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val REMOVE_GROUP_TIMEOUT_MILLIS = 2_000L
        const val CANCEL_CONNECT_TIMEOUT_MILLIS = 750L
        const val VALIDATE_READY_TIMEOUT_MILLIS = 5_000L
        const val LEGACY_CHANNEL_CLEANUP_QUERY_TIMEOUT_MILLIS = 2_000L
        val REQUEST_POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(500)
        val INITIAL_GROUP_QUERY_TIMEOUT_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(2_000)
        val LEGACY_GROUP_POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(100)
        val VALIDATE_POLL_STEP_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(100)
        const val TOKEN_ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    }
}

internal data class LegacyReuseChannelPlan(
    val channel: Int,
    val frequencyMHz: Int?,
    val bandLabel: String,
    val iap2ChannelHint: Int = 0,
)

/**
 * Legacy API < 29 `WifiP2pGroup` objects rarely carry the operating frequency. Reusing a group
 * when a non-AUTO [preferredChannel] (such as [WifiP2pChannels.AUTO_5_GHZ]) is requested is safe
 * only when persisted ownership proves this exact SSID was created for that same [preferredChannel].
 */
internal fun resolveLegacyReuseChannelPlan(
    existingSsid: String,
    ownedSsid: String?,
    ownedPreferredChannel: Int?,
    ownedChannel: Int,
    ownedFrequencyMHz: Int?,
    ownedBandLabel: String?,
    preferredChannel: Int,
    require5GHz: Boolean,
    stationFrequency: Int?,
    observedChannel: Int?,
    observedFrequencyMHz: Int?,
    observedBandLabel: String?,
    ownedChannelHint: Int = 0,
): LegacyReuseChannelPlan? {
    if (require5GHz || stationFrequency != null) return null
    if (preferredChannel != WifiP2pChannels.AUTO) {
        if (existingSsid != ownedSsid || ownedPreferredChannel != preferredChannel) return null
        val requestedBand = WifiP2pChannels.band(preferredChannel)
        val requestedFreq = WifiP2pChannels.frequencyMhz(preferredChannel)
        if (observedFrequencyMHz != null) {
            val matchesObserved = when {
                requestedBand != null -> requestedBand.contains(observedFrequencyMHz)
                requestedFreq != null -> observedFrequencyMHz == requestedFreq
                else -> true
            }
            if (!matchesObserved) return null
        }
        return LegacyReuseChannelPlan(
            channel = observedChannel ?: ownedChannel,
            frequencyMHz = observedFrequencyMHz ?: ownedFrequencyMHz,
            bandLabel = observedBandLabel ?: ownedBandLabel ?: "Unknown",
            iap2ChannelHint = observedChannel ?: ownedChannelHint,
        )
    }
    return LegacyReuseChannelPlan(
        channel = observedChannel ?: 0,
        frequencyMHz = observedFrequencyMHz,
        bandLabel = observedBandLabel ?: "Unknown",
        iap2ChannelHint = observedChannel ?: ownedChannelHint,
    )
}

private fun readInterfaceAddresses(interfaceName: String): List<InetAddress> = try {
    NetworkInterface.getByName(interfaceName)?.let { Collections.list(it.inetAddresses) } ?: emptyList()
} catch (_: SocketException) {
    emptyList()
}

internal fun legacyP2pReadinessFailure(
    expected: WirelessHotspotInfo,
    current: WifiP2pGroup?,
    currentAddresses: List<InetAddress>,
): String? {
    if (current == null) return "Wi-Fi P2P group disappeared before wireless configuration"
    if (!current.isGroupOwner) return "Wi-Fi P2P device is no longer the group owner"
    if (current.networkName != expected.ssid) {
        return "Wi-Fi P2P group was replaced before wireless configuration"
    }
    if (current.passphrase != expected.passphrase) {
        return "Wi-Fi P2P group credentials changed before wireless configuration"
    }
    if (legacyGroupInterface(current) != expected.interfaceName) {
        return "Wi-Fi P2P group interface changed before wireless configuration"
    }
    val hostAddress = expected.hostAddress
        ?: return "Wi-Fi P2P selected address is unavailable before wireless configuration"
    if (hostAddress !in currentAddresses) {
        return "Wi-Fi P2P address ${hostAddress.hostAddress} is no longer on ${expected.interfaceName}"
    }
    return null
}

// getInterface became public on Android 9. API 19 still parcels the group-owned mInterface,
// so use that exact value when the getter is absent rather than guessing from active p2p NICs.
internal fun legacyGroupInterface(group: WifiP2pGroup): String? {
    val direct = runCatching { group.getInterface()?.takeIf { it.isNotBlank() } }
    if (direct.exceptionOrNull() !is NoSuchMethodError) return direct.getOrNull()
    return runCatching {
        (WifiP2pGroup::class.java.getDeclaredField("mInterface").apply { isAccessible = true }.get(group) as? String)
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
}
