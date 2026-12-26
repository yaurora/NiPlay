package com.shilapi.ntda3widi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.io.Closeable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.Inet4Address
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class WidiActionPhase {
    IDLE,
    PREPARING_RADIO,
    STARTING_GO,
    DISCOVERING,
    CONNECTING,
    STOPPING,
    RESETTING_PERSISTENT,
}

internal data class WidiPeerSummary(
    val deviceName: String,
    val deviceAddress: String,
    val primaryDeviceType: String,
    val statusCode: Int,
    val statusLabel: String,
    val isGroupOwner: Boolean,
    val wpsSummary: String,
)

internal data class WidiClientSummary(
    val deviceName: String,
    val deviceAddress: String,
    val statusLabel: String,
)

internal data class WidiGroupSummary(
    val networkName: String,
    val passphrase: String,
    val interfaceName: String,
    val networkId: Int,
    val isGroupOwner: Boolean,
    val ownerName: String,
    val ownerAddress: String,
    val liveIpv4Addresses: List<String>,
    val clients: List<WidiClientSummary>,
    val arpNeighbors: List<ArpNeighbor>,
    val groupFormed: Boolean,
    val groupOwnerAddress: String,
)

internal data class WidiUiState(
    val phase: WidiActionPhase = WidiActionPhase.IDLE,
    val selectedChannel: Int = 0,
    val radioReady: Boolean = false,
    val radioDriverName: String = "none",
    val radioDetail: String = "Not prepared yet",
    val p2pEnabled: Boolean? = null,
    val discoveryActive: Boolean? = null,
    val thisDeviceName: String = "",
    val thisDeviceAddress: String = "",
    val thisDeviceStatus: String = "unknown",
    val networkConnected: Boolean? = null,
    val networkDetail: String = "unknown",
    val group: WidiGroupSummary? = null,
    val peers: List<WidiPeerSummary> = emptyList(),
    val persistentGroupCount: Int? = null,
    val probePort: Int? = null,
    val probeUrl: String? = null,
    val probeHits: Int = 0,
    val lastProbeSummary: String = "idle",
    val lastError: String? = null,
    val logs: List<String> = emptyList(),
)

/**
 * Coordinates stock NTDA3 HSAE/Framework radio preparation and Android [WifiP2pManager] APIs
 * (plus API 19 hidden framework methods used by stock Settings `WifiDisplaySettings`/`WifiP2pSettings`)
 * for bench testing Wi-Fi Direct discovery, group ownership, and data-plane reachability.
 */
internal class StockWidiController(
    context: Context,
) : Closeable {
    private val appContext = context.applicationContext
    private val drivers: List<RadioDriver> = Ntda3RadioPreparer.defaultDrivers(appContext)
    private val p2pManager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private val p2pCallbackThread = HandlerThread("ntda3-widi-p2p-cb").apply { start() }
    private val commandExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ntda3-widi-cmd").apply { isDaemon = true }
    }
    private val refreshExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ntda3-widi-refresh").apply { isDaemon = true }
    }

    private val listeners = CopyOnWriteArraySet<(WidiUiState) -> Unit>()
    private val stateLock = Any()
    private val probeLock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var state = WidiUiState()
    private var channel: WifiP2pManager.Channel? = null
    private var receiverRegistered = false
    private val closed = AtomicBoolean(false)
    private val refreshPending = AtomicBoolean(false)
    private var probeServer: WidiProbeServer? = null
    private var lastRawGroup: WifiP2pGroup? = null
    private var lastRawInfo: WifiP2pInfo? = null
    private var lastRawPeers: List<WifiP2pDevice> = emptyList()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handleP2pBroadcast(intent)
        }
    }

    init {
        registerP2pReceiver()
        initP2pChannel()
        refreshExecutor.scheduleWithFixedDelay(
            {
                if (!closed.get() && currentState().phase == WidiActionPhase.IDLE) {
                    schedulePeriodicRefresh()
                }
            },
            REFRESH_INTERVAL_MS,
            REFRESH_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
        refreshNow()
    }

    fun addListener(listener: (WidiUiState) -> Unit) {
        listeners.add(listener)
        val snapshot = currentState()
        mainHandler.post { listener(snapshot) }
    }

    fun removeListener(listener: (WidiUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun setSelectedChannel(operatingChannel: Int) {
        updateState { it.copy(selectedChannel = operatingChannel) }
        appendLog("Selected operating channel: ${channelLabel(operatingChannel)}")
    }

    fun refreshNow() {
        enqueueCommand("refresh") {
            refreshSnapshotInternal(logResult = true)
        }
    }

    fun startAutonomousGo(operatingChannel: Int) {
        updateState { it.copy(selectedChannel = operatingChannel) }
        enqueueCommand("startAutonomousGo(oc=$operatingChannel)") {
            val activeChannel = ensureP2pChannel() ?: return@enqueueCommand
            val manager = p2pManager ?: return@enqueueCommand

            updateState {
                it.copy(
                    phase = WidiActionPhase.PREPARING_RADIO,
                    lastError = null,
                )
            }
            if (!prepareRadioForWidi()) {
                updateState { it.copy(phase = WidiActionPhase.IDLE) }
                return@enqueueCommand
            }

            updateState { it.copy(phase = WidiActionPhase.STARTING_GO) }
            if (currentState().discoveryActive == true) {
                awaitAction("stopPeerDiscovery") { listener ->
                    manager.stopPeerDiscovery(activeChannel, listener)
                }
            }
            val existingGroup = awaitGroupInfo(manager, activeChannel)
            if (existingGroup != null) {
                appendLog(
                    "Existing P2P group detected (netId=${extractGroupNetworkId(existingGroup)}, " +
                        "iface=${extractGroupInterface(existingGroup)}); removing before createGroup",
                )
                awaitAction("removeGroup(pre-create)") { listener ->
                    manager.removeGroup(activeChannel, listener)
                }
            }

            val channelSet = invokeSetWifiP2pChannels(manager, activeChannel, LISTEN_CHANNEL, operatingChannel)
            if (!channelSet.succeeded) {
                appendLog("setWifiP2pChannels(6, $operatingChannel) warning: ${channelSet.message}")
            }

            val createResult = awaitAction("createGroup") { listener ->
                manager.createGroup(activeChannel, listener)
            }
            if (!createResult.succeeded) {
                val hint = if (createResult.reasonCode == WifiP2pManager.BUSY) {
                    " (BUSY: try Stop Group or Reset Persistent)"
                } else {
                    ""
                }
                failAction("createGroup failed: ${createResult.message}$hint")
                refreshSnapshotInternal(logResult = false)
                updateState { it.copy(phase = WidiActionPhase.IDLE) }
                return@enqueueCommand
            }

            appendLog("createGroup succeeded; awaiting group/interface formation")
            refreshSnapshotInternal(logResult = true)
            // WifiP2pService brings up p2p interface IPv4 (e.g. 192.168.49.1) shortly after group creation.
            Thread.sleep(POST_ACTION_SETTLE_MS)
            refreshSnapshotInternal(logResult = true)
            updateState { it.copy(phase = WidiActionPhase.IDLE) }
        }
    }

    fun startPeerDiscovery() {
        enqueueCommand("startPeerDiscovery") {
            val activeChannel = ensureP2pChannel() ?: return@enqueueCommand
            val manager = p2pManager ?: return@enqueueCommand

            updateState {
                it.copy(
                    phase = WidiActionPhase.PREPARING_RADIO,
                    lastError = null,
                )
            }
            if (!prepareRadioForWidi()) {
                updateState { it.copy(phase = WidiActionPhase.IDLE) }
                return@enqueueCommand
            }

            updateState { it.copy(phase = WidiActionPhase.DISCOVERING) }
            val chosenOc = currentState().selectedChannel
            val channelResult = invokeSetWifiP2pChannels(manager, activeChannel, LISTEN_CHANNEL, chosenOc)
            if (!channelResult.succeeded) {
                appendLog("setWifiP2pChannels(6, $chosenOc) warning: ${channelResult.message}")
            }

            val listenResult = invokeListen(manager, activeChannel, enable = true)
            if (!listenResult.succeeded) {
                appendLog("listen(true) warning: ${listenResult.message}")
            }

            val discoverResult = awaitAction("discoverPeers") { listener ->
                manager.discoverPeers(activeChannel, listener)
            }
            if (!discoverResult.succeeded) {
                failAction("discoverPeers failed: ${discoverResult.message}")
            } else {
                appendLog("Peer discovery active (listen=${listenResult.succeeded})")
            }

            refreshSnapshotInternal(logResult = true)
            updateState { it.copy(phase = WidiActionPhase.IDLE) }
        }
    }

    fun connectToPeer(deviceAddress: String, groupOwnerIntent: Int) {
        val trimmedAddress = deviceAddress.trim()
        if (trimmedAddress.isEmpty()) {
            failAction("Cannot connect: empty peer device address")
            return
        }
        enqueueCommand("connect(${redactMac(trimmedAddress)}, intent=$groupOwnerIntent)") {
            val activeChannel = ensureP2pChannel() ?: return@enqueueCommand
            val manager = p2pManager ?: return@enqueueCommand

            updateState { it.copy(lastError = null) }
            if (!currentState().radioReady) {
                updateState { it.copy(phase = WidiActionPhase.PREPARING_RADIO) }
                if (!prepareRadioForWidi()) {
                    updateState { it.copy(phase = WidiActionPhase.IDLE) }
                    return@enqueueCommand
                }
            }

            updateState { it.copy(phase = WidiActionPhase.CONNECTING) }
            val config = WifiP2pConfig().apply {
                this.deviceAddress = trimmedAddress
                this.wps.setup = WpsInfo.PBC
                this.groupOwnerIntent = groupOwnerIntent
            }
            val result = awaitAction("connect(intent=$groupOwnerIntent)") { listener ->
                manager.connect(activeChannel, config, listener)
            }
            if (!result.succeeded) {
                failAction("connect(${redactMac(trimmedAddress)}) failed: ${result.message}")
            } else {
                appendLog("connect initiated to ${redactMac(trimmedAddress)} (intent=$groupOwnerIntent)")
            }
            refreshSnapshotInternal(logResult = true)
            updateState { it.copy(phase = WidiActionPhase.IDLE) }
        }
    }

    fun stopAll(deletePersistent: Boolean = false) {
        enqueueCommand("stopAll(deletePersistent=$deletePersistent)") {
            val activeChannel = ensureP2pChannel() ?: return@enqueueCommand
            val manager = p2pManager ?: return@enqueueCommand

            updateState {
                it.copy(
                    phase = if (deletePersistent) {
                        WidiActionPhase.RESETTING_PERSISTENT
                    } else {
                        WidiActionPhase.STOPPING
                    },
                    lastError = null,
                )
            }
            closeProbeServer()

            val listenOff = invokeListen(manager, activeChannel, enable = false)
            if (!listenOff.succeeded) {
                appendLog("listen(false) note: ${listenOff.message}")
            }
            awaitAction("stopPeerDiscovery") { listener ->
                manager.stopPeerDiscovery(activeChannel, listener)
            }
            awaitAction("cancelConnect") { listener ->
                manager.cancelConnect(activeChannel, listener)
            }
            awaitAction("removeGroup") { listener ->
                manager.removeGroup(activeChannel, listener)
            }

            if (deletePersistent) {
                deleteAllPersistentGroups(manager, activeChannel)
            }

            refreshSnapshotInternal(logResult = true)
            updateState { it.copy(phase = WidiActionPhase.IDLE) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        closeProbeServer()
        if (receiverRegistered) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
        refreshExecutor.shutdownNow()
        commandExecutor.shutdownNow()
        p2pCallbackThread.quitSafely()
        listeners.clear()
    }

    private fun schedulePeriodicRefresh() {
        if (closed.get() || !refreshPending.compareAndSet(false, true)) return
        try {
            commandExecutor.execute {
                try {
                    if (!closed.get() && currentState().phase == WidiActionPhase.IDLE) {
                        refreshSnapshotInternal(logResult = false)
                    }
                } finally {
                    refreshPending.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            refreshPending.set(false)
        }
    }

    private fun enqueueCommand(label: String, block: () -> Unit) {
        if (closed.get()) {
            return
        }
        try {
            commandExecutor.execute {
                if (closed.get()) {
                    return@execute
                }
                try {
                    block()
                } catch (t: Throwable) {
                    Log.e(TAG, "Command $label failed", t)
                    failAction("$label threw ${t.javaClass.simpleName}: ${t.message}")
                    updateState { it.copy(phase = WidiActionPhase.IDLE) }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Controller closed concurrently while enqueuing.
        }
    }

    private fun registerP2pReceiver() {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
            addAction(ACTION_PERSISTENT_GROUPS_CHANGED)
            resolvePersistentGroupsActionConstant()?.let { constant ->
                if (constant != ACTION_PERSISTENT_GROUPS_CHANGED) {
                    addAction(constant)
                }
            }
        }
        appContext.registerReceiver(receiver, filter)
        receiverRegistered = true
    }

    private fun initP2pChannel() {
        val manager = p2pManager
        if (manager == null) {
            failAction("WifiP2pManager service is null on this device")
            return
        }
        val initialized = manager.initialize(
            appContext,
            p2pCallbackThread.looper,
            WifiP2pManager.ChannelListener {
                appendLog("WifiP2pManager channel disconnected")
                synchronized(stateLock) {
                    channel = null
                }
                failAction("WifiP2pManager channel disconnected")
            },
        )
        if (initialized == null) {
            failAction("WifiP2pManager.initialize returned null")
        } else {
            synchronized(stateLock) {
                channel = initialized
            }
            appendLog("WifiP2pManager channel initialized")
        }
    }

    private fun ensureP2pChannel(): WifiP2pManager.Channel? {
        if (p2pManager == null) {
            failAction("WifiP2pManager unavailable")
            return null
        }
        synchronized(stateLock) {
            if (channel != null) {
                return channel
            }
        }
        initP2pChannel()
        return synchronized(stateLock) { channel }
    }

    private fun prepareRadioForWidi(): Boolean {
        val result = Ntda3RadioPreparer.prepare(drivers) { line ->
            appendLog(line)
        }
        updateState {
            it.copy(
                radioReady = result.ready,
                radioDriverName = result.driverName,
                radioDetail = result.detail,
            )
        }
        if (!result.ready) {
            failAction("Radio preparation failed (${result.driverName}): ${result.detail}")
        }
        return result.ready
    }

    @Suppress("DEPRECATION")
    private fun handleP2pBroadcast(intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                val p2pState = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                val enabled = p2pState == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                updateState { it.copy(p2pEnabled = enabled) }
                appendLog("Broadcast WIFI_P2P_STATE_CHANGED: enabled=$enabled ($p2pState)")
            }

            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                val device = intent.getParcelableExtra<WifiP2pDevice>(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                if (device != null) {
                    updateState {
                        it.copy(
                            thisDeviceName = device.deviceName.orEmpty(),
                            thisDeviceAddress = device.deviceAddress.orEmpty(),
                            thisDeviceStatus = deviceStatusLabel(device.status),
                        )
                    }
                    appendLog(
                        "Broadcast THIS_DEVICE: ${device.deviceName} " +
                            "(${redactMac(device.deviceAddress)}, ${deviceStatusLabel(device.status)})",
                    )
                }
            }

            WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                val discoveryState = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)
                val active = discoveryState == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED
                updateState { it.copy(discoveryActive = active) }
                appendLog("Broadcast DISCOVERY_CHANGED: active=$active ($discoveryState)")
            }

            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                val peerList = intent.getParcelableExtra<WifiP2pDeviceList>(WifiP2pManager.EXTRA_P2P_DEVICE_LIST)
                val devices = peerList?.deviceList?.toList()
                if (devices != null) {
                    synchronized(stateLock) {
                        lastRawPeers = devices
                    }
                    val mapped = mapPeers(devices)
                    updateState { it.copy(peers = mapped) }
                    appendLog("Broadcast PEERS_CHANGED: ${mapped.size} peer(s)")
                } else {
                    refreshNow()
                }
            }

            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                val p2pInfo = intent.getParcelableExtra<WifiP2pInfo>(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                val p2pGroup = intent.getParcelableExtra<WifiP2pGroup>(WifiP2pManager.EXTRA_WIFI_P2P_GROUP)
                val connected = networkInfo?.isConnected
                val netDetail = if (networkInfo == null) {
                    "null"
                } else {
                    "${networkInfo.state}/${networkInfo.detailedState}"
                }
                synchronized(stateLock) {
                    if (p2pInfo != null) {
                        lastRawInfo = p2pInfo
                    }
                    lastRawGroup = p2pGroup
                }
                updateState {
                    it.copy(
                        networkConnected = connected,
                        networkDetail = netDetail,
                    )
                }
                appendLog(
                    "Broadcast CONNECTION_CHANGED: connected=$connected ($netDetail), " +
                        "groupFormed=${p2pInfo?.groupFormed}, iface=${p2pGroup?.let(::extractGroupInterface)}",
                )
                refreshNow()
            }

            ACTION_PERSISTENT_GROUPS_CHANGED,
            resolvePersistentGroupsActionConstant(),
            -> {
                appendLog("Broadcast PERSISTENT_GROUPS_CHANGED")
                refreshNow()
            }
        }
    }

    private fun refreshSnapshotInternal(logResult: Boolean) {
        val manager = p2pManager
        val activeChannel = synchronized(stateLock) { channel }

        val driverSnapshot = drivers.joinToString("; ") { "${it.name}: ${it.snapshot()}" }
        var queriedGroup: WifiP2pGroup? = null
        var queriedInfo: WifiP2pInfo? = null
        var queriedPeers: List<WifiP2pDevice>? = null
        var persistentGroups: List<WifiP2pGroup>? = null

        if (manager != null && activeChannel != null) {
            queriedGroup = awaitGroupInfo(manager, activeChannel)
            queriedInfo = awaitConnectionInfo(manager, activeChannel)
            queriedPeers = awaitPeers(manager, activeChannel)
            persistentGroups = requestPersistentGroups(manager, activeChannel)
        }

        val rawGroup: WifiP2pGroup?
        val rawInfo: WifiP2pInfo?
        val rawPeers: List<WifiP2pDevice>
        synchronized(stateLock) {
            if (manager != null && activeChannel != null) {
                lastRawGroup = queriedGroup
                if (queriedInfo != null) {
                    lastRawInfo = queriedInfo
                }
                if (queriedPeers != null) {
                    lastRawPeers = queriedPeers
                }
            }
            rawGroup = lastRawGroup
            rawInfo = lastRawInfo
            rawPeers = lastRawPeers
        }

        val mappedPeers = mapPeers(rawPeers)
        val groupSummary = buildGroupSummary(rawGroup, rawInfo)
        val probeSnapshot = syncProbeServer(groupSummary)

        updateState { prev ->
            val keepExistingProbeSummary = probeSnapshot.reused &&
                prev.probePort == probeSnapshot.port &&
                prev.probeHits >= probeSnapshot.hits
            prev.copy(
                radioDetail = if (prev.phase == WidiActionPhase.IDLE && !driverSnapshot.isBlank()) {
                    "${prev.radioDetail.substringBefore(" | ")} | $driverSnapshot"
                } else {
                    prev.radioDetail
                },
                group = groupSummary,
                peers = mappedPeers,
                persistentGroupCount = persistentGroups?.size ?: prev.persistentGroupCount,
                probePort = probeSnapshot.port,
                probeUrl = probeSnapshot.url,
                probeHits = if (keepExistingProbeSummary) prev.probeHits else probeSnapshot.hits,
                lastProbeSummary = if (keepExistingProbeSummary) prev.lastProbeSummary else probeSnapshot.summary,
            )
        }

        if (logResult) {
            if (groupSummary == null) {
                appendLog(
                    "Snapshot: no active P2P group; peers=${mappedPeers.size}, " +
                        "persistent=${persistentGroups?.size ?: "?"}",
                )
            } else {
                appendLog(
                    "Snapshot: ssid=${groupSummary.networkName}, iface=${groupSummary.interfaceName}, " +
                        "pass=${redactPassphrase(groupSummary.passphrase)}, " +
                        "ips=${groupSummary.liveIpv4Addresses}, clients=${groupSummary.clients.size}, " +
                        "arp=${groupSummary.arpNeighbors.size}",
                )
            }
        }
    }

    private fun buildGroupSummary(
        group: WifiP2pGroup?,
        info: WifiP2pInfo?,
    ): WidiGroupSummary? {
        if (group == null && (info == null || !info.groupFormed)) {
            return null
        }
        val iface = group?.let(::extractGroupInterface).orEmpty()
        val liveIps = if (iface.isNotBlank()) {
            readInterfaceIpv4Addresses(iface).map { it.hostAddress ?: "" }.filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
        val arp = if (iface.isNotBlank()) readArpNeighbors(iface) else emptyList()
        val owner = group?.owner
        val clients = group?.clientList?.map { client ->
            WidiClientSummary(
                deviceName = client.deviceName.orEmpty(),
                deviceAddress = client.deviceAddress.orEmpty(),
                statusLabel = deviceStatusLabel(client.status),
            )
        }.orEmpty()

        return WidiGroupSummary(
            networkName = group?.networkName.orEmpty(),
            passphrase = group?.passphrase.orEmpty(),
            interfaceName = iface,
            networkId = group?.let(::extractGroupNetworkId) ?: -1,
            isGroupOwner = group?.isGroupOwner ?: (info?.isGroupOwner == true),
            ownerName = owner?.deviceName.orEmpty(),
            ownerAddress = owner?.deviceAddress.orEmpty(),
            liveIpv4Addresses = liveIps,
            clients = clients,
            arpNeighbors = arp,
            groupFormed = info?.groupFormed ?: (group != null),
            groupOwnerAddress = info?.groupOwnerAddress?.hostAddress.orEmpty(),
        )
    }

    private data class ProbeSnapshot(
        val port: Int?,
        val url: String?,
        val hits: Int,
        val summary: String,
        val reused: Boolean = false,
    )

    private fun syncProbeServer(group: WidiGroupSummary?): ProbeSnapshot = synchronized(probeLock) {
        val iface = group?.interfaceName.orEmpty()
        val ipv4 = if (iface.isNotBlank()) {
            readInterfaceIpv4Addresses(iface).firstOrNull()
        } else {
            null
        }

        if (closed.get()) {
            closeProbeServer()
            return@synchronized ProbeSnapshot(
                port = null,
                url = null,
                hits = 0,
                summary = "controller closed",
            )
        }

        if (ipv4 == null) {
            closeProbeServer()
            return@synchronized ProbeSnapshot(
                port = null,
                url = null,
                hits = 0,
                summary = if (group == null) {
                    "waiting for active P2P group"
                } else {
                    "group has no live IPv4 on ${iface.ifEmpty { "<empty iface>" }} (F46/DHCP pending)"
                },
            )
        }

        val currentServer = synchronized(stateLock) { probeServer }
        if (currentServer != null && currentServer.bindAddress == ipv4) {
            return@synchronized ProbeSnapshot(
                port = currentServer.port,
                url = "http://${ipv4.hostAddress}:${currentServer.port}/",
                hits = currentServer.hits,
                summary = currentState().lastProbeSummary,
                reused = true,
            )
        }

        closeProbeServer()
        return@synchronized try {
            val server = WidiProbeServer(
                bindAddress = ipv4,
                preferredPort = WidiProbeServer.DEFAULT_PORT,
                statusSupplier = { buildProbeStatusBody() },
                onHit = { hit ->
                    appendLog("Probe hit #${hit.totalHits} from ${hit.remoteIp}:${hit.remotePort} (${hit.requestSummary})")
                    updateState {
                        it.copy(
                            probeHits = hit.totalHits,
                            lastProbeSummary = "#${hit.totalHits} from ${hit.remoteIp} (${hit.requestSummary})",
                        )
                    }
                },
            )
            if (closed.get()) {
                server.close()
                return@synchronized ProbeSnapshot(
                    port = null,
                    url = null,
                    hits = 0,
                    summary = "controller closed",
                )
            }
            synchronized(stateLock) {
                probeServer = server
            }
            val url = "http://${ipv4.hostAddress}:${server.port}/"
            appendLog("WidiProbeServer bound to $url")
            ProbeSnapshot(
                port = server.port,
                url = url,
                hits = server.hits,
                summary = "listening on $url",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start WidiProbeServer on ${ipv4.hostAddress}", t)
            ProbeSnapshot(
                port = null,
                url = null,
                hits = 0,
                summary = "bind failed on ${ipv4.hostAddress}: ${t.message}",
            )
        }
    }

    private fun closeProbeServer() {
        val old = synchronized(probeLock) {
            synchronized(stateLock) {
                val existing = probeServer
                probeServer = null
                existing
            }
        }
        old?.close()
    }

    private fun buildProbeStatusBody(): String {
        val snap = currentState()
        val g = snap.group
        return buildString {
            append("phase=").append(snap.phase).append('\n')
            append("radio=").append(snap.radioDriverName).append(" ready=").append(snap.radioReady).append('\n')
            append("p2pEnabled=").append(snap.p2pEnabled).append('\n')
            if (g != null) {
                append("ssid=").append(g.networkName).append('\n')
                append("passphrase=").append(redactPassphrase(g.passphrase)).append('\n')
                append("iface=").append(g.interfaceName).append('\n')
                append("isGO=").append(g.isGroupOwner).append('\n')
                append("ips=").append(g.liveIpv4Addresses.joinToString(",")).append('\n')
                append("clients=").append(g.clients.size).append('\n')
                append("arp=").append(g.arpNeighbors.size).append('\n')
            } else {
                append("group=none\n")
            }
        }
    }

    private fun deleteAllPersistentGroups(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
    ) {
        val persistent = requestPersistentGroups(manager, activeChannel)
        if (persistent == null) {
            appendLog("requestPersistentGroupInfo unavailable or timed out")
            return
        }
        appendLog("Deleting ${persistent.size} persistent P2P group(s)")
        for (group in persistent) {
            val netId = extractGroupNetworkId(group)
            if (netId >= 0) {
                val res = invokeDeletePersistentGroup(manager, activeChannel, netId)
                appendLog("deletePersistentGroup(netId=$netId, ssid=${group.networkName}): ${res.succeeded} (${res.message})")
            }
        }
    }

    private fun mapPeers(devices: List<WifiP2pDevice>): List<WidiPeerSummary> {
        return devices.map { device ->
            val wpsFlags = buildList {
                if (device.wpsPbcSupported()) add("PBC")
                if (device.wpsDisplaySupported()) add("DISP")
                if (device.wpsKeypadSupported()) add("KEY")
            }.joinToString(",").ifEmpty { "none" }

            WidiPeerSummary(
                deviceName = device.deviceName.orEmpty().ifBlank { "<unnamed>" },
                deviceAddress = device.deviceAddress.orEmpty(),
                primaryDeviceType = device.primaryDeviceType.orEmpty(),
                statusCode = device.status,
                statusLabel = deviceStatusLabel(device.status),
                isGroupOwner = device.isGroupOwner,
                wpsSummary = wpsFlags,
            )
        }
    }

    private data class ActionOutcome(
        val succeeded: Boolean,
        val reasonCode: Int = -1,
        val message: String = "ok",
    )

    private fun awaitAction(
        label: String,
        call: (WifiP2pManager.ActionListener) -> Unit,
    ): ActionOutcome {
        val latch = CountDownLatch(1)
        val outcomeRef = AtomicReference<ActionOutcome>()
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                outcomeRef.set(ActionOutcome(succeeded = true))
                latch.countDown()
            }

            override fun onFailure(reason: Int) {
                outcomeRef.set(
                    ActionOutcome(
                        succeeded = false,
                        reasonCode = reason,
                        message = reasonLabel(reason),
                    ),
                )
                latch.countDown()
            }
        }
        return try {
            call(listener)
            if (!latch.await(ACTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                ActionOutcome(succeeded = false, message = "$label timed out (${ACTION_TIMEOUT_MS}ms)")
            } else {
                outcomeRef.get() ?: ActionOutcome(succeeded = false, message = "$label missing outcome")
            }
        } catch (ite: InvocationTargetException) {
            val cause = ite.cause ?: ite
            ActionOutcome(succeeded = false, message = "$label failed: ${cause.javaClass.simpleName}: ${cause.message}")
        } catch (t: Throwable) {
            ActionOutcome(succeeded = false, message = "$label failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun awaitGroupInfo(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
    ): WifiP2pGroup? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<WifiP2pGroup?>()
        try {
            manager.requestGroupInfo(activeChannel) { group ->
                ref.set(group)
                latch.countDown()
            }
            latch.await(QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        return ref.get()
    }

    private fun awaitConnectionInfo(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
    ): WifiP2pInfo? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<WifiP2pInfo?>()
        try {
            manager.requestConnectionInfo(activeChannel) { info ->
                ref.set(info)
                latch.countDown()
            }
            latch.await(QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        return ref.get()
    }

    private fun awaitPeers(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
    ): List<WifiP2pDevice>? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<List<WifiP2pDevice>?>()
        try {
            manager.requestPeers(activeChannel) { peers ->
                ref.set(peers?.deviceList?.toList().orEmpty())
                latch.countDown()
            }
            if (!latch.await(QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return null
            }
        } catch (_: Throwable) {
            return null
        }
        return ref.get()
    }

    private fun invokeSetWifiP2pChannels(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
        listenChannel: Int,
        operatingChannel: Int,
    ): ActionOutcome {
        return awaitAction("setWifiP2pChannels($listenChannel,$operatingChannel)") { listener ->
            val method = WifiP2pManager::class.java.getMethod(
                "setWifiP2pChannels",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
            method.invoke(manager, activeChannel, listenChannel, operatingChannel, listener)
        }
    }

    private fun invokeListen(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
        enable: Boolean,
    ): ActionOutcome {
        return awaitAction("listen($enable)") { listener ->
            val method = WifiP2pManager::class.java.getMethod(
                "listen",
                WifiP2pManager.Channel::class.java,
                Boolean::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
            method.invoke(manager, activeChannel, enable, listener)
        }
    }

    private fun invokeDeletePersistentGroup(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
        netId: Int,
    ): ActionOutcome {
        return awaitAction("deletePersistentGroup($netId)") { listener ->
            val method = WifiP2pManager::class.java.getMethod(
                "deletePersistentGroup",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
            method.invoke(manager, activeChannel, netId, listener)
        }
    }

    private fun requestPersistentGroups(
        manager: WifiP2pManager,
        activeChannel: WifiP2pManager.Channel,
    ): List<WifiP2pGroup>? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<List<WifiP2pGroup>?>()
        return try {
            val listenerClass = Class.forName(
                "android.net.wifi.p2p.WifiP2pManager\$PersistentGroupInfoListener",
            )
            val method = WifiP2pManager::class.java.getMethod(
                "requestPersistentGroupInfo",
                WifiP2pManager.Channel::class.java,
                listenerClass,
            )
            val proxy = Proxy.newProxyInstance(
                listenerClass.classLoader,
                arrayOf(listenerClass),
            ) { _, callbackMethod, args ->
                if (callbackMethod.name == "onPersistentGroupInfoAvailable") {
                    val groupListObj = args?.firstOrNull()
                    if (groupListObj != null) {
                        val groups = extractGroupCollection(groupListObj)
                        ref.set(groups)
                    } else {
                        ref.set(emptyList())
                    }
                    latch.countDown()
                }
                null
            }
            method.invoke(manager, activeChannel, proxy)
            if (!latch.await(QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                null
            } else {
                ref.get()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractGroupCollection(groupListObj: Any): List<WifiP2pGroup> {
        return try {
            val getGroupList = groupListObj.javaClass.getMethod("getGroupList")
            val raw = getGroupList.invoke(groupListObj) as? Collection<*>
            raw?.filterIsInstance<WifiP2pGroup>().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun extractGroupInterface(group: WifiP2pGroup): String {
        try {
            val method = WifiP2pGroup::class.java.getMethod("getInterface")
            val result = method.invoke(group) as? String
            if (!result.isNullOrBlank()) {
                return result
            }
        } catch (_: Throwable) {
        }
        return try {
            val field = WifiP2pGroup::class.java.getDeclaredField("mInterface")
            field.isAccessible = true
            (field.get(group) as? String).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun extractGroupNetworkId(group: WifiP2pGroup): Int {
        try {
            val method = WifiP2pGroup::class.java.getMethod("getNetworkId")
            val result = method.invoke(group) as? Int
            if (result != null) {
                return result
            }
        } catch (_: Throwable) {
        }
        return try {
            val field = WifiP2pGroup::class.java.getDeclaredField("mNetId")
            field.isAccessible = true
            (field.get(group) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun resolvePersistentGroupsActionConstant(): String? {
        return try {
            val field = WifiP2pManager::class.java.getField("WIFI_P2P_PERSISTENT_GROUPS_CHANGED_ACTION")
            field.get(null) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun failAction(message: String) {
        Log.w(TAG, message)
        appendLog("ERROR: $message")
        updateState { it.copy(lastError = message) }
    }

    private fun appendLog(message: String) {
        Log.i(TAG, message)
        val stamped = "${synchronized(timeFormat) { timeFormat.format(Date()) }} $message"
        updateState { prev ->
            val updated = (prev.logs + stamped).takeLast(MAX_LOG_LINES)
            prev.copy(logs = updated)
        }
    }

    private fun currentState(): WidiUiState = synchronized(stateLock) { state }

    private fun updateState(transform: (WidiUiState) -> WidiUiState) {
        val updated = synchronized(stateLock) {
            state = transform(state)
            state
        }
        mainHandler.post {
            for (listener in listeners) {
                listener(updated)
            }
        }
    }

    private fun deviceStatusLabel(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "CONNECTED"
        WifiP2pDevice.INVITED -> "INVITED"
        WifiP2pDevice.FAILED -> "FAILED"
        WifiP2pDevice.AVAILABLE -> "AVAILABLE"
        WifiP2pDevice.UNAVAILABLE -> "UNAVAILABLE"
        else -> "UNKNOWN($status)"
    }

    private fun reasonLabel(reason: Int): String = when (reason) {
        WifiP2pManager.ERROR -> "ERROR(0)"
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED(1)"
        WifiP2pManager.BUSY -> "BUSY(2)"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS(3)"
        else -> "REASON($reason)"
    }

    private fun channelLabel(operatingChannel: Int): String = when (operatingChannel) {
        0 -> "Auto (oc=0)"
        6 -> "2.4 GHz ch 6"
        36 -> "5 GHz ch 36"
        else -> "ch $operatingChannel"
    }

    private companion object {
        const val TAG = "Ntda3Widi"
        const val LISTEN_CHANNEL = 6
        const val ACTION_TIMEOUT_MS = 4_000L
        const val QUERY_TIMEOUT_MS = 1_500L
        const val POST_ACTION_SETTLE_MS = 600L
        const val REFRESH_INTERVAL_MS = 1_000L
        const val MAX_LOG_LINES = 60
        const val ACTION_PERSISTENT_GROUPS_CHANGED = "android.net.wifi.p2p.PERSISTENT_GROUPS_CHANGED"
    }
}
