package com.shilapi.xcertplay.orchestration

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.shilapi.xcertplay.BluetoothDiagnosticSnapshot
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.VideoInCar
import com.shilapi.xcertplay.airplay.VideoPlaybackDelivery
import com.shilapi.xcertplay.hud.BydBluetoothSuspend
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.CarPlayCallState
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.RemoteMfiAuthenticationClient
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.CarPlayBonjour
import com.shilapi.xcertplay.network.CarPlayBonjourStartGate
import com.shilapi.xcertplay.network.diagnosticSummary
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.network.LocalOnlyHotspotManager
import com.shilapi.xcertplay.network.ManualHotspotManager
import com.shilapi.xcertplay.network.ExistingWifiManager
import com.shilapi.xcertplay.network.HotspotAddressPolicy
import com.shilapi.xcertplay.network.HotspotAddressRecovery
import com.shilapi.xcertplay.network.WifiP2pGroupManager
import com.shilapi.xcertplay.network.WifiScanPause
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.network.WirelessInterfaceDiagnostics
import com.shilapi.xcertplay.network.WirelessReceiveDiagnostics
import com.shilapi.xcertplay.network.WirelessStartupPolicy
import com.shilapi.xcertplay.network.WirelessStartupException
import com.shilapi.xcertplay.network.WirelessStartupFailure
import com.shilapi.xcertplay.network.WirelessStartupDiagnostics
import com.shilapi.xcertplay.transport.DirectBluetoothBackend
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.BluetoothLinkCheck
import com.shilapi.xcertplay.transport.BluetoothRadioCheck
import com.shilapi.xcertplay.transport.BluetoothRfcommDuplexStream
import com.shilapi.xcertplay.transport.Ch341DeviceMatcher
import com.shilapi.xcertplay.transport.Ch341I2cTransport
import com.shilapi.xcertplay.transport.Ch341UsbHost
import com.shilapi.xcertplay.transport.Ch341UsbSession
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import com.shilapi.xcertplay.transport.Iap2UsbMuxHost
import com.shilapi.xcertplay.transport.Iap2UsbSession
import com.shilapi.xcertplay.transport.Iap2WiredCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WiredControlClient
import com.shilapi.xcertplay.transport.Iap2WiredControlTerminal
import com.shilapi.xcertplay.transport.Iap2WirelessCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WirelessControlClient
import com.shilapi.xcertplay.transport.Iap2WirelessControlTerminal
import com.shilapi.xcertplay.transport.Iap2WirelessIdentification
import com.shilapi.xcertplay.transport.Iap2WirelessLinkRole
import com.shilapi.xcertplay.transport.forWirelessLink
import com.shilapi.xcertplay.transport.I2cTransport
import com.shilapi.xcertplay.transport.I2cTransportException
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration
import com.shilapi.xcertplay.transport.IphoneUsbAdbGrant
import com.shilapi.xcertplay.transport.IphoneUsbException
import com.shilapi.xcertplay.transport.IphoneUsbHost
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import com.shilapi.xcertplay.transport.LinuxI2cTransport
import com.shilapi.xcertplay.transport.LockdownCarKitClient
import com.shilapi.xcertplay.transport.LockdownPairingClient
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.transport.NcmFunctionDiscovery
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed class CarPlayStatus {
    data object DiscoveringMfi : CarPlayStatus()
    data object WaitingForMfi : CarPlayStatus()
    data object RequestingMfiPermission : CarPlayStatus()
    data object MfiReady : CarPlayStatus()
    data object StartingHotspot : CarPlayStatus()
    data class HotspotReady(
        val ssid: String,
        val band: String,
        val channel: Int,
        val bssid: String,
        val address: String,
        val backend: String,
    ) : CarPlayStatus()
    data object WaitingForPairedIphone : CarPlayStatus()
    data object ConnectingBluetooth : CarPlayStatus()
    data object RunningWireless : CarPlayStatus()
    data object WirelessActive : CarPlayStatus()
    data object WirelessActiveFallback : CarPlayStatus()
    data object DiscoveringIphone : CarPlayStatus()
    data object WaitingForIphone : CarPlayStatus()
    data class IphoneNotListed(val nonHubDeviceListed: Boolean) : CarPlayStatus()
    data object RequestingIphonePermission : CarPlayStatus()
    data object WaitingForReenumeration : CarPlayStatus()
    data object SelectingConfiguration : CarPlayStatus()
    data object OpeningDataPaths : CarPlayStatus()
    data object Pairing : CarPlayStatus()
    data object ConnectingControl : CarPlayStatus()
    data object AttachingNetwork : CarPlayStatus()
    data object RunningControl : CarPlayStatus()
    data object ControlEnded : CarPlayStatus()
    data class Failed(val message: String, val wifiResetRequired: Boolean = false,
        val startupFailure: WirelessStartupFailure? = null, val knownCause: ConnectionFailureCause? = null) : CarPlayStatus()
}

internal fun isWirelessHandoffInProgress(
    handoffRequested: Boolean,
    tunnelActive: Boolean,
    sessionActive: Boolean,
): Boolean = handoffRequested || tunnelActive || sessionActive

/**
 * Wires the complete wired or wireless CarPlay path: MFi coprocessor discovery, iPhone bring-up,
 * iAP2 control, transport setup, and the AirPlay media/input sessions.
 *
 * All blocking USB/I2C work runs on one worker executor. Status callbacks are delivered on the
 * main thread. This class is the integration seam only and is not evidence of hardware operation.
 */
class CarPlayController(
    context: Context,
    private val config: CarPlayRuntimeConfig,
    private val airPlayConfig: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,
    reportStatus: (CarPlayStatus) -> Unit,
    private val loadPairRecord: () -> LockdownPairRecord? = { null },
    private val savePairRecord: (LockdownPairRecord) -> Unit = {},
    private val clearPairRecord: () -> Unit = {},
    private val locationProvider: Iap2LocationProvider? = null,
    private val vehicleStatusProvider: com.shilapi.xcertplay.transport.VehicleStatusProvider? = null,
    private val directBluetooth: DirectBluetoothBackend? = null,
    private val prepareWifiP2p: ((isCancelled: () -> Boolean, diagnostic: (String) -> Unit) -> Unit)? = null,
    private val hotspotManagerFactory: ((WirelessHotspotMode, Int) -> WirelessHotspotManager)? = null,
    private val onWirelessAutoReconnecting: ((attempt: Int, maxAttempts: Int, delayMillis: Long) -> Unit)? = null,
    private val wirelessRestartBackoffMillis: LongArray = WIRELESS_RESTART_BACKOFF_MILLIS,
    private val wirelessTimings: WirelessBringupTimings = WirelessBringupTimings(),
) : Closeable {
    init {
        require(!config.locationReportingEnabled || locationProvider != null) {
            "A location provider is required when location reporting is enabled"
        }
        vendorIntegration {
            WifiScanPause.restoreIfNeeded(context.applicationContext)
            BydNavigationOutputs.start(context.applicationContext)
            BydNavigationOutputs.setClusterStreamControl(::applyClusterUi)
        }
    }

    private val wirelessRestartLock = Any()
    private val wirelessRestartFailures = java.util.concurrent.atomic.AtomicInteger(0)
    private var pendingAutomaticRestartGeneration: Int? = null

    /** BYD vendor integrations do not apply on direct-Bluetooth vendor hosts or below API 24. */
    private inline fun vendorIntegration(block: () -> Unit) {
        if (directBluetooth == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) block()
    }

    private inline fun <T> vendorIntegrationValue(default: T, block: () -> T): T =
        if (directBluetooth == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) block() else default


    private enum class Phase { IDLE, MFI, WIRELESS, IPHONE, REENUMERATION, DATAPATHS, CONTROL }

    private val appContext = context.applicationContext
    private val diagnosticAttempt = diagnosticAttempts.incrementAndGet()
    private val diagnosticRun = AtomicInteger()
    private val usbManager: UsbManager? = context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private fun currentBluetoothAdapter(): BluetoothAdapter? =
        runCatching { appContext.getSystemService(BluetoothManager::class.java)?.adapter }
            .getOrNull() ?: runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()

    private fun awaitBluetoothEnabled(adapter: BluetoothAdapter, timeoutMillis: Long = 3_000L): Boolean {
        if (adapter.isEnabled) return true
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = runCatching { adapter.state }.getOrNull()
            if (state == BluetoothAdapter.STATE_ON || adapter.isEnabled) return true
            if (state != BluetoothAdapter.STATE_TURNING_ON) break
            SystemClock.sleep(100)
        }
        return adapter.isEnabled
    }
    private val iphoneHost by lazy {
        IphoneUsbHost(
            appContext,
            requireUsbManager(),
            if (config.iphoneDevices.isNotEmpty()) {
                IphoneUsbMatcher(config.iphoneDevices)
            } else {
                IphoneUsbMatcher.appleVendor()
            },
            onDiagnostic = ::connectionDiagnostic,
        )
    }
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val audioClaimExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "carplay-audio-claim-exec").apply { isDaemon = true }
    }
    private val touchExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val tunnelExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostId = UUID.randomUUID().toString().uppercase(Locale.US)
    private val systemBuid = UUID.randomUUID().toString().uppercase(Locale.US)
    private val lifecycleLock = Any()
    @Volatile private var uiListener: AirPlaySessionListener? = listener
    @Volatile private var uiStatusReporter: ((CarPlayStatus) -> Unit)? = reportStatus
    private val permissionGrant = AtomicBoolean(false)
    private val availabilityPollGeneration = AtomicInteger(0)
    private val permissionPollGeneration = AtomicInteger(0)
    private var reenumerationAttempts = 0
    @Volatile private var wiredDeviceName: String? = null
    private val usbAdbGrantAttempts: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private val pendingUsbAdbGrants: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    @Volatile private var activePermissionDeviceKey: String? = null
    private var lastReportedStatus: CarPlayStatus? = null
    private var mfiResetLogged = false

    @Volatile private var closed = false
    @Volatile private var phase = Phase.IDLE
    @Volatile private var ch341Host: Ch341UsbHost? = null
    @Volatile private var mfiSession: MfiSession? = null
    @Volatile private var mux: Iap2UsbMuxHost? = null
    @Volatile private var csm: Iap2Session? = null
    @Volatile private var activeSession: AirPlaySession? = null
    private val audioClaimLock = Any()
    private var fallbackAudioClaimSession: AirPlaySession? = null
    private var modesChangedAudioClaimSession: AirPlaySession? = null
    private var modesChangedAudioClaimAttempts = 0
    @Volatile private var requestedDashboardUrl: String? = airPlayConfig.cluster?.initialUrl
    private val clusterUiLock = Any()
    private var clusterUiStream: Pair<AirPlaySession, Int>? = null
    private var clusterUiShown = true
    // Immutable snapshots keep accessibility key filtering away from the network-writing UI lock.
    @Volatile private var clusterUiVisibility: Pair<Pair<AirPlaySession, Int>, Boolean>? = null
    @Volatile private var dashboardMapOutputVisible = false
    private val dashboardMapEpoch = AtomicInteger()
    private val playbackStatus = com.shilapi.xcertplay.media.CarPlayPlaybackStatus()
    private val callState = CarPlayCallState()

    private val albumReplayLock = Any()
    private var initialArtworkReplay: com.shilapi.xcertplay.transport.Iap2ArtworkTransfer? = null

    fun isInCall(): Boolean = callState.current() != null

    fun nowPlayingSnapshot(): com.shilapi.xcertplay.media.CarPlayNowPlaying =
        synchronized(playbackStatus) { playbackStatus.nowPlaying }

    /** One bounded payload, never a nearest-cover guess when a reference is absent. */
    fun matchingArtworkSnapshot(id: Int?): com.shilapi.xcertplay.transport.Iap2ArtworkTransfer? =
        synchronized(albumReplayLock) { initialArtworkReplay?.takeIf { id != null && it.id == id } }


    /** Told when the iPhone starts or stops playing media; may run on any thread. */
    @Volatile var playbackListener: ((Boolean) -> Unit)? = null

    /** Told when retained iPhone now-playing metadata changes; may run on any thread. */
    @Volatile var nowPlayingListener: ((com.shilapi.xcertplay.media.CarPlayNowPlaying) -> Unit)? = null

    /** Told when an iAP2 Now Playing artwork transfer completes; may run on the link worker. */
    @Volatile var artworkListener: ((Int, ByteArray) -> Unit)? = null

    /** Route-guidance and related iAP2 frames for a host-owned navigation overlay. */
    @Volatile var routeGuidanceListener: ((com.shilapi.xcertplay.iap2.wire.Iap2Frame) -> Unit)? = null

    /** Video in car; set before [start] to offer it to the iPhone (with AirPlayConfig.videoInCar). */
    @Volatile var videoListener: CarPlayVideoListener? = null
    @Volatile private var videoGate: VideoInCarGate? = null

    /** Answers the iPhone on a video in car remote control session; a network write, any thread. */
    fun sendVideoMessage(streamId: Long, message: Map<String, Any?>): Boolean =
        activeSession?.sendRemoteControlMessage(streamId, message) ?: false

    @Volatile private var hotspot: WirelessHotspotManager? = null
    @Volatile private var wifiScanPause: WifiScanPause? = null
    @Volatile private var bonjour: CarPlayBonjour? = null
    private val wirelessResourceLock = Any()
    private var activeWirelessBringupCancel: Pair<Int, () -> Unit>? = null
    private val wirelessFailureReported = AtomicBoolean(false)
    @Volatile private var instantBluetoothLink: InstantBluetoothLink? = null
    @Volatile private var firstTcpWatchdog: FirstTcpWatchdog? = null
    @Volatile private var wiredStartWatchdog: WiredStartWatchdog? = null
    @Volatile private var wiredSessionActive = false
    @Volatile private var wiredStartSentAtNanos: Long? = null
    private val wiredFailureReported = AtomicBoolean(false)
    private val wiredRestartInProgress = AtomicBoolean(false)
    private val wiredGeneration = AtomicInteger(0)
    @Volatile private var wiredWorkerFinished = CountDownLatch(0)
    @Volatile private var wiredCleanupFinished = CountDownLatch(0)
    @Volatile private var wirelessHotspotInfo: WirelessHotspotInfo? = null
    @Volatile private var wirelessPublishedAddress: InetAddress? = null
    @Volatile private var wirelessAlternateAddress: InetAddress? = null
    @Volatile private var wirelessAddressRecovery: HotspotAddressRecovery? = null
    private val startupTimer = java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "diplay-first-tcp-timeout").apply { isDaemon = true }
    }.apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) removeOnCancelPolicy = true
    }
    @Volatile private var wirelessDiagnostics: WirelessStartupDiagnostics? = null
    @Volatile private var bluetoothSocket: BluetoothSocket? = null
    @Volatile private var bluetoothStream: BlockingDuplexByteStream? = null
    @Volatile private var wirelessTunnelChannel: Iap2Session? = null
    private val wirelessTunnelGeneration = AtomicInteger(0)
    @Volatile private var wirelessRuntimeIdentification: Iap2IdentificationConfig? = null
    @Volatile private var wirelessAirPlayEndpoint: Iap2WirelessCarPlayEndpoint? = null
    @Volatile private var vpnService: CarPlayVpnService? = null
    @Volatile private var vpnBound = false
    private val wirelessHandoffRequested = AtomicBoolean(false)
    private val wirelessTunnelReady = AtomicBoolean(false)
    private val wirelessActiveReported = AtomicBoolean(false)
    /** Set when the handoff fell back and kept Bluetooth as the only iAP2 channel. */
    private val wirelessHandoffFellBack = AtomicBoolean(false)
    private val wirelessGeneration = AtomicInteger(0)
    private val wirelessConnectionProof = WirelessConnectionProof<AirPlaySession>()

    private val vpnLock = Any()
    private var permissionCloseable: Closeable? = null
    private var attachCloseable: Closeable? = null
    private var ch341PermissionCloseable: Closeable? = null
    private var lastCh341Listing: String? = null
    private var lastIphoneListing: String? = null
    private var iphoneWaitStartedAt: Long? = null
    private var vpnLatch = CountDownLatch(1)
    private val teardownComplete = CountDownLatch(1)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? CarPlayVpnService.LocalBinder)?.service
            val latchToWake: CountDownLatch
            val unbindBecauseClosed: Boolean
            synchronized(vpnLock) {
                vpnService = service
                latchToWake = vpnLatch
                unbindBecauseClosed = closed
            }
            latchToWake.countDown()
            if (unbindBecauseClosed) unbindVpn()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(vpnLock) {
                vpnService = null
                vpnLatch = CountDownLatch(1)
            }
            fail(IphoneUsbException.DeviceUnavailable("CarPlay VPN service disconnected"))
        }
    }

    private data class SessionCornerMask(val session: AirPlaySession, val png: ByteArray, val width: Int)
    @Volatile private var currentCornerMask: SessionCornerMask? = null

    /** The live AirPlay session, for a new host that adopts the running stream without a session-active callback. */
    fun activeAirPlaySession(): AirPlaySession? = activeSession?.takeIf { !closed && !it.isClosed }

    /** The video session can outlive its Activity; the new host must be able to replay the mask. */
    fun activeIphoneCornerMask(): Triple<AirPlaySession, ByteArray, Int>? {
        val current = currentCornerMask ?: return null
        if (closed || activeSession !== current.session || current.session.isClosed) return null
        return Triple(current.session, current.png.copyOf(), current.width)
    }

    private val sessionListener = object : AirPlaySessionListener {
        // Trace lines reach logcat and the UI; build them only for `setprop log.tag.DiPlayTrace VERBOSE` or a UI that wants them.
        override val wantsTrace: Boolean
            get() = uiListener?.wantsTrace == true || Log.isLoggable(TRACE_LOG_TAG, Log.VERBOSE)

        override fun onVideoFrameRendered(session: AirPlaySession) {
            if (!closed && !session.isClosed && activeSession === session) {
                uiListener?.onVideoFrameRendered(session)
            }
        }

        override fun onCornerMask(session: AirPlaySession, png: ByteArray, displayWidth: Int) {
            if (closed || session.isClosed) return
            if (activeSession != null && activeSession !== session) return
            currentCornerMask = SessionCornerMask(session, png.copyOf(), displayWidth)
            uiListener?.onCornerMask(session, png, displayWidth)
        }
        override fun onSessionActive(session: AirPlaySession) {
            wiredSessionActive = true
            wiredStartWatchdog?.sessionActive()
            if (currentCornerMask?.session !== session) currentCornerMask = null
            val replacement = activeSession !== session
            activeSession = session
            if (replacement) {
                synchronized(touchLock) {
                    lastTouch = null
                    pendingMove = null
                }
                vendorIntegration {
                    BydNavigationOutputs.start(appContext)
                    BydNavigationOutputs.carPlaySessionStarted()
                }
                com.shilapi.xcertplay.glance.CarPlayGlance.setConnected(true)
                // Re-read after publishing activeSession so no concurrent VideoInCarGate flip is lost.
                if (videoListener != null) {
                    val allowed = VideoInCar.allowed
                    val delivery = session.setVideoPlaybackAllowed(allowed)
                    debugLog("video in car session allowed=$allowed delivery=$delivery")
                }
            }
            val btPrefs = appContext.getSharedPreferences("xcertplay_airplay", android.content.Context.MODE_PRIVATE)
            if (btPrefs.getBoolean("bt_suspend_during_carplay", false)) {
                vendorIntegration {
                    // close() marks [closed], and a closing session marks itself before onSessionEnded
                    // clears it, ahead of each resume; the pause checks all three under resume's lock.
                    BydBluetoothSuspend.suspend(appContext, this@CarPlayController, btSuspendDelayMs(btPrefs),
                        log = { debugLog(it) }) {
                        !closed && activeSession === session && !session.isClosed
                    }
                }
            }
            if (replacement) restoreDashboardContent(session)
            scheduleFallbackMainAudioClaim(session)
            debugLog(
                "AirPlay session active controller=${session.controllerId ?: "unknown"} " +
                    "peer=${session.host}",
            )
            uiListener?.onSessionActive(session)
        }

        override fun onSessionEnded(session: AirPlaySession) {
            if (currentCornerMask?.session === session) currentCornerMask = null
            synchronized(touchLock) {
                if (activeSession === session || pendingMove?.session === session) {
                    lastTouch = null
                    pendingMove = null
                }
            }
            synchronized(audioClaimLock) {
                if (fallbackAudioClaimSession === session) fallbackAudioClaimSession = null
                if (modesChangedAudioClaimSession === session) {
                    modesChangedAudioClaimSession = null
                    modesChangedAudioClaimAttempts = 0
                }
            }
            if (activeSession === session) {
                activeSession = null
                callState.clear()
                synchronized(albumReplayLock) { initialArtworkReplay = null }
                vendorIntegration {
                    BydNavigationOutputs.endNow(preserveTurnOverlay = !closed && config.transport == CarPlayTransport.WIRELESS)
                    BydBluetoothSuspend.resume(appContext, this@CarPlayController) { debugLog(it) }
                }
                com.shilapi.xcertplay.glance.CarPlayGlance.setConnected(false)
                videoListener?.onVideoSessionEnded()
                synchronized(playbackStatus) {
                    val wasPlaying = playbackStatus.playing
                    playbackStatus.clearAll()?.let { it to wasPlaying }
                }?.let { (cleared, wasPlaying) ->
                    nowPlayingListener?.invoke(cleared)
                    if (wasPlaying) playbackListener?.invoke(false)
                }
            }
            debugLog("AirPlay session ended peer=${session.host}")
            uiListener?.onSessionEnded(session)
        }

        override fun onTransportError(message: String) {
            debugLog("AirPlay transport error: $message")
            uiListener?.onTransportError(message)
        }

        override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
            debugLog(
                "AirPlay device info name=${info.name} deviceId=${info.deviceId} " +
                    "wifiMac=${info.wifiMac} model=${info.model}",
            )
            uiListener?.onDeviceInfo(session, info)
        }

        // The user tapped the car icon in CarPlay: show the head unit's own menu, like its Home button.
        // The session keeps running in the background, so returning to DiPlay resumes CarPlay.
        override fun onHostUiRequested(session: AirPlaySession) {
            if (config.launchSystemHomeOnHostUiRequest) {
                debugLog("CarPlay requested the car UI; opening the head-unit home screen")
                runCatching {
                    appContext.startActivity(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { debugLog("Car home screen could not open: ${it.javaClass.simpleName}") }
            } else {
                debugLog("CarPlay requested the host UI; delegating to listener")
            }
            uiListener?.onHostUiRequested(session)
        }

        override fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) {
            if (activeSession === session) videoListener?.onVideoMessage(streamId, message)
        }

        override fun onVideoPlaybackUiRequested(session: AirPlaySession) {
            debugLog("CarPlay requested the car's video player")
            if (activeSession === session) videoListener?.onVideoUiRequested()
        }

        override fun onVideoPlaybackNegotiated(session: AirPlaySession, negotiated: Boolean) {
            if (!closed && !session.isClosed && (activeSession == null || activeSession === session)) {
                videoListener?.onVideoNegotiated(negotiated)
            }
        }

        override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
            debugLog(
                "AirPlay command type=$type params=${params.keys.sorted().joinToString(",")}",
            )
            if (
                config.transport == CarPlayTransport.WIRELESS &&
                !closed &&
                activeSession === session &&
                isBluetoothHandoffCommand(type) &&
                wirelessHandoffRequested.compareAndSet(false, true)
            ) {
                debugLog(
                    "wireless CarPlay Bluetooth handoff requested; " +
                        "waiting for tunnel iAP2 readiness",
                )
                armWirelessHandoffWatchdog(wirelessGeneration.get())
                maybeCompleteWirelessHandoff()
            }
            if (type.equals("modesChanged", ignoreCase = true)) {
                maybeClaimMainAudio(session, params)
            }
            uiListener?.onCommand(session, type, params)
        }

        override fun onDebugLog(message: String) {
            if (message.startsWith("TRACE ")) {
                Log.v(IphoneCarPlayConfiguration.TAG, message)
            }
            try {
                uiListener?.onDebugLog(message)
            } catch (error: Exception) {
                Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", error)
            }
        }
    }

    private fun maybeClaimMainAudio(session: AirPlaySession, params: Map<String, Any?>) {
        val resources = params["resources"] as? List<*> ?: return
        var screenEntity: Int? = null
        var audioEntity: Int? = null
        for (entry in resources) {
            val map = entry as? Map<*, *> ?: continue
            val id = (map["resourceID"] as? Number)?.toInt() ?: continue
            val entity = (map["entity"] as? Number)?.toInt() ?: continue
            when (id) {
                1 -> screenEntity = entity
                2 -> audioEntity = entity
            }
        }
        debugLog("AirPlay modesChanged screen=${screenEntity ?: "?"} audio=${audioEntity ?: "?"}")
        val shouldClaim = synchronized(audioClaimLock) {
            if (
                closed ||
                session.isClosed ||
                airPlayConfig.disableAudioOutput ||
                (activeSession != null && activeSession !== session) ||
                session.hasMainAudioSetup() ||
                screenEntity != 1 ||
                audioEntity == null ||
                audioEntity == 1
            ) {
                false
            } else {
                if (modesChangedAudioClaimSession !== session) {
                    modesChangedAudioClaimSession = session
                    modesChangedAudioClaimAttempts = 0
                }
                if (modesChangedAudioClaimAttempts >= MAX_MODES_CHANGED_AUDIO_CLAIMS) {
                    false
                } else {
                    modesChangedAudioClaimAttempts++
                    true
                }
            }
        }
        if (!shouldClaim) return
        runCatching {
            audioClaimExecutor.execute {
                if (!closed && !session.isClosed && !session.hasMainAudioSetup()) {
                    val sent = session.sendCommand(AirPlayInfoPlist.takeAudioModeCommand())
                    debugLog("AirPlay changeModes mainAudio take sent=$sent reason=modesChanged")
                }
            }
        }
    }

    private fun scheduleFallbackMainAudioClaim(session: AirPlaySession) {
        val alreadyClaimedOrDisabled = synchronized(audioClaimLock) {
            closed ||
                airPlayConfig.disableAudioOutput ||
                session.hasMainAudioSetup() ||
                fallbackAudioClaimSession === session ||
                (modesChangedAudioClaimSession === session && modesChangedAudioClaimAttempts > 0)
        }
        if (alreadyClaimedOrDisabled) return
        runCatching {
            startupTimer.schedule(
                {
                    val shouldClaim = synchronized(audioClaimLock) {
                        if (
                            closed ||
                            activeSession !== session ||
                            session.isClosed ||
                            session.hasMainAudioSetup() ||
                            fallbackAudioClaimSession === session ||
                            (modesChangedAudioClaimSession === session && modesChangedAudioClaimAttempts > 0)
                        ) {
                            false
                        } else {
                            fallbackAudioClaimSession = session
                            true
                        }
                    }
                    if (shouldClaim) {
                        runCatching {
                            audioClaimExecutor.execute {
                                if (!closed && !session.isClosed && !session.hasMainAudioSetup()) {
                                    val sent = session.sendCommand(AirPlayInfoPlist.takeAudioModeCommand())
                                    debugLog("AirPlay changeModes mainAudio take sent=$sent reason=activeNoAudioSetup")
                                }
                            }
                        }
                    }
                },
                MAIN_AUDIO_CLAIM_FALLBACK_DELAY_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    fun attachUi(
        listener: AirPlaySessionListener,
        reportStatus: (CarPlayStatus) -> Unit,
    ) {
        uiListener = listener
        uiStatusReporter = reportStatus
        mainHandler.post {
            if (uiListener === listener) lastReportedStatus?.let(reportStatus)
        }
    }

    fun isClosed(): Boolean = closed

    /** Nonblocking identity for wheel controls: only an unclosed phone with an accepted primary stream. */
    fun activeAirPlaySessionToken(): Any? {
        if (closed) return null
        val session = activeSession ?: return null
        val token = session.mainScreenSessionToken() ?: return null
        return token.takeIf { !closed && activeSession === session && session.mainScreenSessionToken() === token }
    }

    fun hasActiveAirPlayAttachment(): Boolean = synchronized(lifecycleLock) {
        !closed && vpnService?.isAttached() == true
    }

    /** Seeds pre-controller monotonic timestamps (e.g. Stage 0 BT gate / vendor seams) for the next wireless start. */
    fun seedNextWirelessAttempt(seed: WirelessBringupTimings.PreStartSeed) {
        wirelessTimings.seedNextAttempt(seed)
    }

    /** Records asynchronous host vendor-seam completion for the initial wireless bring-up timeline. */
    fun recordWirelessVendorSeamsReady(atNanos: Long = System.nanoTime()) {
        if (closed || config.transport != CarPlayTransport.WIRELESS) return
        wirelessTimings.recordFirstGenerationStageOrPendingSeed(
            stage = WirelessBringupTimings.Stage.VENDOR_SEAMS,
            atNanos = atNanos,
        )?.let(::emitWirelessTimingSummary)
    }

    /** Returns the latest finalized wireless bring-up timing summary line, if any. */
    fun latestWirelessTimingSummary(): String? =
        wirelessTimings.latestTerminalSnapshot()?.formatSummaryLine()

    /** Returns the latest finalized or live in-progress wireless timing summary line, if any. */
    fun currentWirelessTimingSummary(): String? =
        wirelessTimings.currentSnapshot()?.formatSummaryLine()

    fun start() {
        synchronized(lifecycleLock) {
            if (closed) return
            connectionDiagnostic("start transport=${config.transport}")
            if (config.transport == CarPlayTransport.WIRELESS) {
                wirelessTimings.ensurePendingSeedOrigin()
            }
            if (!hasRequiredUsbService()) return
            videoListener?.let { listener ->
                videoGate = VideoInCarGate(
                    readParked = listener::readParked,
                    onChanged = { allowed ->
                        val delivery = activeSession?.setVideoPlaybackAllowed(allowed)
                            ?: VideoPlaybackDelivery.QUEUED
                        debugLog("video in car allowed=$allowed delivery=$delivery")
                        listener.onVideoAllowedChanged(allowed)
                    },
                    onObserved = { parked ->
                        debugLog("video in car gear=${when (parked) { true -> "P"; false -> "not-P"; null -> "unknown" }}")
                    },
                ).also { it.start() }
            }
            if (config.transport == CarPlayTransport.WIRED) {
                permissionCloseable = iphoneHost.registerPermissionReceiver(::onIphonePermission)
                attachCloseable = iphoneHost.registerAttachReceiver(::onIphoneAttached)
            }
            startMfi()
        }
    }

    /** Reopens the CH341/MFi path without restarting the app. */
    fun reconnectMfi() = synchronized(lifecycleLock) {
        if (closed) return
        closeMfiSession()
        startMfi()
    }

    /** Re-runs iPhone discovery/bring-up using the already-open MFi session. */
    fun reconnectIphone() = synchronized(lifecycleLock) {
        if (closed) return
        if (mfiSession == null) {
            startMfi()
        } else if (config.transport == CarPlayTransport.WIRELESS) {
            // A driver reconnect buys a new automatic-restart budget.
            resetWirelessRestartBudget()
            restartWireless(manual = true)
        } else {
            restartWired()
        }
    }

    /** Automatic recovery restarts wireless without resetting the exponential-backoff failure budget. */
    fun recoverIphoneAutomatically() = synchronized(lifecycleLock) {
        if (closed) return
        if (mfiSession == null) {
            startMfi()
        } else if (config.transport == CarPlayTransport.WIRELESS) {
            restartWireless()
        } else {
            restartWired()
        }
    }

    /** True once automatic wireless restarts hit the configured cap until a manual reconnect or active session resets it. */
    fun isAutomaticWirelessRestartExhausted(): Boolean = synchronized(wirelessRestartLock) {
        config.transport == CarPlayTransport.WIRELESS &&
            wirelessRestartFailures.get() >= config.maxAutomaticWirelessRestarts
    }

    /** True when controller-owned automatic wireless recovery is enabled and still has budget left. */
    fun willRecoverWirelessAutomatically(): Boolean = synchronized(wirelessRestartLock) {
        config.transport == CarPlayTransport.WIRELESS &&
            config.automaticWirelessRecoveryEnabled &&
            !closed &&
            wirelessRestartFailures.get() < config.maxAutomaticWirelessRestarts
    }

    private fun isRecoverableWirelessFailure(error: Throwable, status: CarPlayStatus.Failed): Boolean =
        !status.wifiResetRequired &&
            error !is SecurityException &&
            !status.message.contains("permission was denied")

    /** A queued move that a newer move of the same fingers may still overwrite. */
    private class PendingMove(val session: AirPlaySession, var contacts: List<AirPlayContact>)

    private val touchLock = Any()
    private var lastTouch: List<AirPlayContact>? = null
    private var pendingMove: PendingMove? = null

    /**
     * A move keeps the same fingers down. Behind a slow write it replaces the move still waiting in
     * the queue, so only the newest position is sent. Presses and releases are never merged.
     */
    fun sendTouch(contacts: List<AirPlayContact>): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            synchronized(touchLock) {
                val isMove = contacts.isNotEmpty() && contacts.all { it.down } &&
                    lastTouch?.filter { it.down }?.map { it.id }?.toSet() == contacts.map { it.id }.toSet()
                lastTouch = contacts
                val pending = pendingMove
                if (isMove && pending != null && pending.session === session) {
                    pending.contacts = contacts
                    return true
                }
                if (!isMove) {
                    pendingMove = null
                    touchExecutor.execute { session.sendTouch(contacts) }
                } else {
                    val move = PendingMove(session, contacts)
                    touchExecutor.execute {
                        val latest = synchronized(touchLock) {
                            if (pendingMove === move) pendingMove = null
                            move.contacts
                        }
                        session.sendTouch(latest)
                    }
                    // Set only after execute() accepted the task, and still under touchLock, which the task needs to start.
                    pendingMove = move
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Moves CarPlay on the main screen to its declared view area [index], for example another dock edge. */
    fun showViewArea(index: Int): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        val token = session.mainScreenSessionToken() ?: return false
        return try {
            touchExecutor.execute {
                if (!closed && activeSession === session && session.mainScreenSessionToken() === token) {
                    debugLog("View area $index sent=${session.showViewArea(index)}")
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Sends a CarPlay day/night appearance update off the caller thread via the serialized event executor. */
    fun setNightMode(night: Boolean): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute {
                if (!closed && activeSession === session) {
                    debugLog("Night mode $night sent=${session.setNightMode(night)}")
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Sends a CarPlay knob/touchpad movement or button state through the AirPlay HID channel. */
    fun sendKnob(state: AirPlayKnobState, momentary: Boolean = true): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        val token = session.mainScreenSessionToken() ?: return false
        if (closed || activeSession !== session) return false
        return try {
            touchExecutor.execute {
                if (!closed && activeSession === session && session.mainScreenSessionToken() === token) {
                    session.sendKnob(state, momentary)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Sends one CarPlay media-button press (an [com.shilapi.xcertplay.airplay.AirPlayHid] media index). */
    /** The host reports its physical cluster surface independently of the centre-map pause policy. */
    fun setDashboardMapOutputVisible(visible: Boolean) {
        val next = visible && !closed
        if (dashboardMapOutputVisible == next) return
        dashboardMapOutputVisible = next
        dashboardMapEpoch.incrementAndGet()
    }

    /** Immutable stream geometry retained when a new host adopts this background controller. */
    fun configuredClusterSize(): Pair<Int, Int>? = airPlayConfig.cluster?.let { it.widthPixels to it.heightPixels }

    /** A visible physical map and its session/stream generation; null for a paused/virtual/turn-card route. */
    fun dashboardMapRoute(): Any? {
        val session = activeSession ?: return null
        val content = session.clusterContentRoute() ?: return null
        val stream = content.first
        val route = session to stream
        val visibility = clusterUiVisibility
        val shown = visibility?.takeIf { it.first == route }?.second ?: true
        if (!DashboardMapEligibility.permits(content.second,
                dashboardMapOutputVisible, stream, shown, closed)) return null
        return Triple(session, stream, dashboardMapEpoch.get() to content.third)
    }

    /** Whether the wheel can currently control the visible dashboard map. */
    fun dashboardMapStreaming(): Boolean = dashboardMapRoute() != null

    /** One zoom step for the dashboard map, as the car's own zoom controls send it. */
    fun zoomDashboardMap(zoomIn: Boolean): Boolean {
        val route = dashboardMapRoute() ?: return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute {
                if (activeSession === session && dashboardMapRoute() == route) session.changeMapZoomLevel(zoomIn)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Opens Siri on the iPhone, as the car's voice button does in CarPlay. */
    fun requestSiri(): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute { session.invokeSiri() }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Answers the ringing call on the iPhone (telephony Hook Switch), as the wheel's call button does. */
    fun answerCall(): Boolean = sendTelephony(TELEPHONY_HOOK_SWITCH)

    /** Ends the current call or declines the ringing one (telephony Drop). */
    fun endCall(): Boolean = sendTelephony(TELEPHONY_DROP)

    private fun sendTelephony(index: Int): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute { session.sendTelephony(index) }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun sendMediaButton(index: Int): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute { session.sendMedia(index) }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        val videoGateToClose: VideoInCarGate?
        val receiversToClose: List<java.io.Closeable>
        val closingWirelessGeneration: Int
        val bringupCancelToSignal: (() -> Unit)?
        synchronized(lifecycleLock) {
            synchronized(wirelessRestartLock) {
                pendingAutomaticRestartGeneration = null
            }
            synchronized(wirelessResourceLock) {
                if (closed) return
                closed = true
                closingWirelessGeneration = wirelessGeneration.get()
                // Order cancellation with address-preference commits and generation replacement.
                wirelessGeneration.incrementAndGet()
                wiredGeneration.incrementAndGet()
                dashboardMapOutputVisible = false
                bringupCancelToSignal = activeWirelessBringupCancel?.second
                activeWirelessBringupCancel = null
            }
            videoGateToClose = videoGate
            videoGate = null
            receiversToClose = listOfNotNull(permissionCloseable, attachCloseable, ch341PermissionCloseable)
            permissionCloseable = null
            attachCloseable = null
            ch341PermissionCloseable = null
        }
        bringupCancelToSignal?.invoke()
        if (config.transport == CarPlayTransport.WIRELESS) {
            media.setFirstAudioPcmListener(null)
            directBluetooth?.setSlotsClearedListener(null)
            val teardownSnapshot = wirelessTimings.finishFailure(
                generation = closingWirelessGeneration,
                outcome = WirelessBringupTimings.Outcome.TEARDOWN,
                reason = "controller_closed",
            ) ?: if (closingWirelessGeneration == 0) {
                wirelessTimings.finishPreStartFailure(
                    outcome = WirelessBringupTimings.Outcome.TEARDOWN,
                    reason = "controller_closed",
                    failedStage = WirelessBringupTimings.Stage.SESSION_INIT,
                    requirePendingSeed = true,
                )
            } else {
                null
            }
            teardownSnapshot?.let(::emitWirelessTimingSummary)
        }
        activePermissionDeviceKey = null
        callState.clear()
        firstTcpWatchdog?.terminate()
        wiredStartWatchdog?.terminate()
        vendorIntegration {
            BydBluetoothSuspend.resume(appContext, this) { debugLog(it) }
        }
        startupTimer.shutdownNow()
        (hotspot as? ManualHotspotManager)?.close()
        val teardownStarted = System.nanoTime()
        connectionDiagnostic("teardown begin transport=${config.transport}")
        videoGateToClose?.close()
        vendorIntegration {
            BydNavigationOutputs.endNow()
            BydNavigationOutputs.clearClusterStreamControl(::applyClusterUi)
        }
        com.shilapi.xcertplay.glance.CarPlayGlance.setConnected(false)
        receiversToClose.forEach {
            try {
                it.close()
            } catch (_: Exception) {
                // Receiver is already unregistered.
            }
        }
        availabilityPollGeneration.incrementAndGet()
        permissionPollGeneration.incrementAndGet()
        touchExecutor.shutdownNow()
        synchronized(touchLock) {
            lastTouch = null
            pendingMove = null
        }
        audioClaimExecutor.shutdownNow()
        tunnelExecutor.shutdownNow()
        val service = synchronized(vpnLock) { vpnService }
        unbindVpn()
        Thread(
            {
                try {
                    if (config.transport == CarPlayTransport.WIRELESS) {
                        closeBestEffort("wireless stack") { closeWirelessStack(service) }
                        closeBestEffort("Wi-Fi scan pause") { wifiScanPause?.close() }
                        wifiScanPause = null
                    } else {
                        closeBestEffort("CSM") { csm?.close() }
                        csm = null
                    }
                    closeBestEffort("direct bluetooth") { directBluetooth?.close() }
                    closeBestEffort("USBMUX") { mux?.close() }
                    mux = null
                    if (config.transport == CarPlayTransport.WIRED) {
                        closeBestEffort("VPN/NCM") { service?.detach() }
                    }
                    closeBestEffort("MFi") { mfiSession?.close() }
                    mfiSession = null
                    wirelessRuntimeIdentification = null
                    wirelessAirPlayEndpoint = null
                    closeBestEffort("location provider") { locationProvider?.close() }
                } finally {
                    executor.shutdownNow()
                    var executorTerminated = false
                    try {
                        executorTerminated = executor.awaitTermination(EXECUTOR_CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    connectionDiagnostic(
                        "teardown end elapsedMs=${elapsedMillis(teardownStarted)} " +
                            "executorTerminated=$executorTerminated",
                    )
                    teardownComplete.countDown()
                }
            },
            "xcertplay-controller-teardown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Switches what the dashboard shows to another of the iPhone's cluster contents without reconnecting;
     * a paused map stays paused and comes back with the new content. Completion reports delivery
     * or a retained paused selection; the settings UI can reconnect when delivery fails.
     */
    fun showDashboardContent(url: String, onComplete: (Boolean) -> Unit) {
        val session = activeSession
        val stream = session?.clusterStream ?: 0
        if (closed || session == null || stream <= 0) {
            onComplete(false)
            return
        }
        try {
            touchExecutor.execute {
                val sent = synchronized(clusterUiLock) {
                    if (closed || activeSession !== session || session.clusterStream != stream) {
                        return@synchronized false
                    }
                    // A cluster stream DiPlay has not paused yet starts with the map drawn.
                    val shown = clusterUiShown || clusterUiStream != session to stream
                    val delivered = session.setClusterUrl(url, send = shown)
                    val sent = delivered && !closed && activeSession === session && session.clusterStream == stream
                    // The wheel zoom follows what the dashboard shows now, so zoom mode starts over.
                    if (sent) {
                        requestedDashboardUrl = url
                        dashboardMapEpoch.incrementAndGet()
                    }
                    debugLog("Dashboard content: $url sent=$sent")
                    sent
                }
                onComplete(sent)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            onComplete(false)
        }
    }

    /** A new phone inherits the last accepted selection; all command work stays off its listener. */
    private fun restoreDashboardContent(session: AirPlaySession) {
        try {
            touchExecutor.execute {
                synchronized(clusterUiLock) {
                    if (closed || activeSession !== session) return@synchronized
                    val url = requestedDashboardUrl ?: return@synchronized
                    val stream = session.clusterStream
                    val shown = clusterUiShown || clusterUiStream != session to stream
                    val restored = session.restoreClusterUrl(url, send = shown)
                    if (restored && !closed && activeSession === session && session.clusterStream == stream && stream > 0) {
                        dashboardMapEpoch.incrementAndGet()
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Closing the controller also discards the pending restore.
        }
    }

    // Each new cluster stream starts with the map drawn (its initialURL); send only real changes.
    private fun applyClusterUi(shown: Boolean) = synchronized(clusterUiLock) {
        val session = activeSession ?: return@synchronized
        val stream = session.clusterStream.takeIf { it > 0 } ?: return@synchronized
        if (clusterUiStream != session to stream) {
            clusterUiStream = session to stream
            clusterUiShown = true
            clusterUiVisibility = (session to stream) to true
        }
        if (shown == clusterUiShown && (!shown || session.clusterUrl() != null)) return@synchronized
        if (session.setClusterUiShown(shown)) {
            clusterUiShown = shown
            clusterUiVisibility = (session to stream) to shown
            dashboardMapEpoch.incrementAndGet()
            debugLog("Cluster map: ${if (shown) "showUI, the cluster shows the map" else "stopUI, the cluster hides the map"}")
        }
    }

    /** Waits for USB, iAP2, MFi and VPN teardown; intended for a non-main lifecycle thread. */
    fun awaitClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        return try {
            teardownComplete.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    // HUD (SOME/IP) and cluster (AMap broadcast) keep separate state so one failing cannot stall the other.
    private fun onRouteFrame(frame: com.shilapi.xcertplay.iap2.wire.Iap2Frame) {
        callState.accept(frame)
        routeGuidanceListener?.invoke(frame)
        vendorIntegration {
            BydNavigationOutputs.onFrame(frame)
        }
        com.shilapi.xcertplay.glance.CarPlayGlance.onFrame(frame)
        synchronized(playbackStatus) {
            val previousPlaying = playbackStatus.playing
            playbackStatus.acceptUpdate(frame)?.let { it to (it.playing != previousPlaying) }
        }?.let { (update, playingChanged) ->
            nowPlayingListener?.invoke(update)
            if (playingChanged) playbackListener?.invoke(update.playing)
        }
    }

    enum class InitialAlbumRefreshResult { SENT, FAILED, CLOSED, INACTIVE_SESSION, CANCELLED, CHANNEL_UNAVAILABLE }

    /** Existing metadata channel and worker; the caller owns the single-send budget. */
    fun refreshInitialNowPlaying(
        stillNeeded: () -> Boolean,
        beforeSend: () -> Boolean = { true },
        onFinished: (InitialAlbumRefreshResult) -> Unit = {},
    ) {
        var result = InitialAlbumRefreshResult.CANCELLED
        run {
            try {
                if (closed) { result = InitialAlbumRefreshResult.CLOSED; return@run }
                if (activeSession == null) { result = InitialAlbumRefreshResult.INACTIVE_SESSION; return@run }
                if (!stillNeeded()) return@run
                // The RFCOMM bootstrap is not the runtime metadata channel after wireless handoff.
                val channel = if (config.transport == CarPlayTransport.WIRELESS) wirelessTunnelChannel else csm
                if (channel == null) {
                    result = InitialAlbumRefreshResult.CHANNEL_UNAVAILABLE
                    debugLog("album recovery skipped channel=unavailable")
                    return@run
                }
                if (closed) { result = InitialAlbumRefreshResult.CLOSED; return@run }
                if (!stillNeeded() || !beforeSend()) return@run
                // Claim only at the send boundary; preflight skips leave the budget intact.
                result = InitialAlbumRefreshResult.FAILED
                channel.send(com.shilapi.xcertplay.iap2.message.Iap2ControlMessages.startNowPlayingUpdates(), 250)
                result = InitialAlbumRefreshResult.SENT
                debugLog("album recovery subscription sent")
            } catch (error: Exception) {
                debugLog("album recovery subscription failed type=${error.javaClass.simpleName}")
            } finally {
                onFinished(result)
            }
        }
    }

    private fun onArtworkTransfer(transfer: com.shilapi.xcertplay.transport.Iap2ArtworkTransfer) {
        if (closed) return
        synchronized(albumReplayLock) {
            initialArtworkReplay = transfer.takeIf { it.bytes.size <= 1024 * 1024 }
        }
        debugLog("iap2 artwork transfer id=0x${transfer.id.toString(16)} bytes=${transfer.bytes.size}")
        artworkListener?.invoke(transfer.id, transfer.bytes)
    }

    private fun startMfi() {
        if (!hasRequiredUsbService()) return
        availabilityPollGeneration.incrementAndGet()
        phase = Phase.MFI
        onStatus(CarPlayStatus.DiscoveringMfi)
        val offlineDirectory = LocalMfiAuthenticationClient.directory(appContext)
        when (config.mfiTarget) {
            MfiTarget.LOCAL -> openLocalMfi(offlineDirectory)
            MfiTarget.USB_CH341 -> {
                debugLog("mfi discovery backend=CH341 devices=${config.ch341Devices}")
                val host = ch341Host ?: Ch341UsbHost(
                    appContext,
                    requireUsbManager(),
                    Ch341DeviceMatcher(config.ch341Devices),
                ).also {
                    ch341Host = it
                    ch341PermissionCloseable = it.registerPermissionReceiver(::onCh341Permission)
                }
                checkCh341Mfi(host)
            }
            MfiTarget.I2C -> {
                debugLog("mfi discovery backend=Linux I2C path=${config.linuxI2cPath}")
                openLinuxMfi()
            }
            MfiTarget.REMOTE -> {
                debugLog("mfi discovery backend=Remote server=${config.remoteMfiServer.orEmpty()}")
                openRemoteMfi()
            }
        }
    }

    private fun openLocalMfi(directory: java.io.File) {
        debugLog("mfi discovery backend=LocalOffline remoteFallback=disabled")
        executor.execute {
            try {
                val signatures = AtomicInteger(0)
                val client = LocalMfiAuthenticationClient.load(directory) { size ->
                    debugLog("mfi local signature count=${signatures.incrementAndGet()} digestBytes=$size")
                }
                if (closed || phase != Phase.MFI) return@execute
                mfiSession = MfiSession(client, null)
                debugLog("mfi local offline ready protocolMajor=${client.protocolMajor()} certificateBytes=${client.readCertificate().size}")
                onStatus(CarPlayStatus.MfiReady)
                startPhone()
            } catch (error: Throwable) {
                // A broken local identity must fail closed rather than silently use the helper.
                fail(error)
            }
        }
    }

    private fun openRemoteMfi() {
        executor.execute {
            try {
                val client = RemoteMfiAuthenticationClient(
                    serverAddress = checkNotNull(config.remoteMfiServer),
                    token = config.remoteMfiToken,
                )
                client.reset()
                val protocolMajor = client.protocolMajor()
                if (closed || phase != Phase.MFI) return@execute
                mfiSession = MfiSession(client, null)
                debugLog(
                    "mfi remote service ready server=${config.remoteMfiServer} " +
                        "protocolMajor=$protocolMajor",
                )
                onStatus(CarPlayStatus.MfiReady)
                startPhone()
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    private fun checkCh341Mfi(host: Ch341UsbHost) {
        if (closed || phase != Phase.MFI) return
        val device = host.discover().firstOrNull()
        if (device == null) {
            reportCh341Missing(host)
            waitForMfi()
        } else {
            debugLog("mfi CH341 listed ${Ch341UsbHost.describe(device)}")
            availabilityPollGeneration.incrementAndGet()
            requestCh341Permission(device)
        }
    }

    // "MFi coprocessor not present" said only that no configured CH341 was listed. What Android does list shows
    // whether the adapter left the bus or came back under another identity after a session (#792). Each poll
    // reports only a change.
    private fun reportCh341Missing(host: Ch341UsbHost) {
        val listed = runCatching { host.listedDevices().joinToString(", ") }.getOrElse { "unavailable" }
        if (listed == lastCh341Listing) return
        lastCh341Listing = listed
        debugLog("mfi CH341 not listed by Android; USB devices=[$listed]")
    }

    private fun openLinuxMfi() {
        executor.execute {
            try {
                val transport = LinuxI2cTransport.open(config.linuxI2cPath!!)
                try {
                    val client = MfiRuntime.scan(transport) { address7Bit, outcome ->
                        debugLog(
                            "mfi probe path=${config.linuxI2cPath} " +
                                "addr=0x${address7Bit.toString(16)} result=$outcome",
                        )
                    }
                    if (closed || phase != Phase.MFI) {
                        transport.close()
                        return@execute
                    }
                    mfiSession = MfiSession(client, transport)
                    debugLog("mfi Linux I2C coprocessor ready path=${config.linuxI2cPath}")
                    onStatus(CarPlayStatus.MfiReady)
                    startPhone()
                } catch (error: Throwable) {
                    transport.close()
                    throw error
                }
            } catch (error: MfiCoprocessorNotFoundException) {
                debugLog("mfi Linux discovery failed: ${error.message}")
                waitForMfi()
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    private fun requestCh341Permission(device: UsbDevice) {
        try {
            when (val request = ch341Host!!.requestPermission(device)) {
                is Ch341UsbHost.PermissionRequest.AlreadyGranted -> {
                    permissionGrant.set(false)
                    onCh341Permission(Ch341UsbHost.PermissionResult.Granted(request.device))
                }
                is Ch341UsbHost.PermissionRequest.Requested -> {
                    permissionGrant.set(false)
                    onStatus(CarPlayStatus.RequestingMfiPermission)
                    pollCh341Permission(device)
                }
            }
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun onCh341Permission(result: Ch341UsbHost.PermissionResult) {
        if (closed || phase != Phase.MFI) return
        when (result) {
            is Ch341UsbHost.PermissionResult.Granted -> {
                // The system broadcast and CarUsbHandler's direct grant can both observe success.
                if (!permissionGrant.compareAndSet(false, true)) return
                permissionPollGeneration.incrementAndGet()
                openCh341(result.device)
            }
            is Ch341UsbHost.PermissionResult.Denied -> {
                permissionGrant.set(true)
                onStatus(CarPlayStatus.Failed("CH341 USB permission was denied"))
            }
        }
    }

    /** Some car systems grant USB access through CarUsbHandler without delivering a broadcast. */
    private fun pollCh341Permission(device: UsbDevice) {
        val generation = permissionPollGeneration.incrementAndGet()
        val deadlineNanos = System.nanoTime() + PERMISSION_POLL_TIMEOUT_MILLIS * 1_000_000L
        val check = object : Runnable {
            override fun run() {
                if (closed || phase != Phase.MFI || generation != permissionPollGeneration.get()) return
                if (requireUsbManager().hasPermission(device)) {
                    onCh341Permission(Ch341UsbHost.PermissionResult.Granted(device))
                    return
                }
                if (System.nanoTime() >= deadlineNanos) {
                    activePermissionDeviceKey = null
                    if (permissionGrant.compareAndSet(false, true)) {
                        onStatus(
                            CarPlayStatus.Failed(
                                "MFi USB permission was not granted; reconnect the CH341 to retry",
                            ),
                        )
                    }
                    return
                }
                mainHandler.postDelayed(this, PERMISSION_POLL_INTERVAL_MILLIS)
            }
        }
        mainHandler.postDelayed(check, PERMISSION_POLL_INTERVAL_MILLIS)
    }

    private fun openCh341(device: UsbDevice) {
        ch341Host!!.openAsync(device, executor) { result ->
            when (result) {
                is Ch341UsbHost.OpenResult.Connected -> {
                    val session: Ch341UsbSession = result.session
                    if (closed || phase != Phase.MFI) {
                        session.close()
                        return@openAsync
                    }
                    try {
                        val transport = Ch341I2cTransport(session)
                        config.ch341MfiResetGpio?.let { gpio ->
                            transport.pulseActiveLowReset(gpio)
                            if (!mfiResetLogged) {
                                mfiResetLogged = true
                                debugLog("mfi reset pulse gpio=D$gpio mode=low/high-z")
                            }
                        }
                        val client = MfiRuntime.scan(transport)
                        val probes = mfiCandidateAddresses
                            .associateWith { address -> probeMfiCandidate(transport, address) }
                        for ((address, probe) in probes) {
                            debugLog("mfi probe address=0x${address.toString(16)} ${probe.describe()}")
                        }
                        val selected = preferCertificateBearingAddress(client, transport, probes)
                        if (closed || phase != Phase.MFI) {
                            session.close()
                            return@openAsync
                        }
                        debugLog(
                            "mfi coprocessor address=0x${selected.address7Bit.toString(16)} " +
                                "protocolMajor=${selected.protocolMajor()}",
                        )
                        mfiSession = MfiSession(selected, session)
                        debugLog("mfi CH341 session ready")
                        onStatus(CarPlayStatus.MfiReady)
                        startPhone()
                    } catch (error: MfiCoprocessorNotFoundException) {
                        debugLog("mfi CH341 discovery failed: ${error.message}")
                        Log.w(IphoneCarPlayConfiguration.TAG, error.message ?: "MFi discovery failed")
                        session.close()
                        waitForMfi()
                    } catch (error: Throwable) {
                        session.close()
                        fail(error)
                    }
                }
                is Ch341UsbHost.OpenResult.Failed -> when (result.error) {
                    is I2cTransportException.DeviceUnavailable -> waitForMfi()
                    else -> fail(result.error)
                }
            }
        }
    }

    private val mfiCandidateAddresses = listOf(0x10, 0x11)
    private val maxMfiCertificateBytes = 1280

    private data class MfiCandidateProbe(
        val deviceVersion: Int?,
        val firmwareVersion: Int?,
        val protocolMajor: Int?,
        val accessoryCertificateLength: Int?,
        val appleCertificateLength: Int?,
        val failure: String?,
    ) {
        val hasAccessoryCertificate: Boolean
            get() = (accessoryCertificateLength ?: 0) in 1..1280

        fun describe(): String {
            if (failure != null) return failure
            return "deviceVersion=" + hex(deviceVersion) +
                " firmwareVersion=" + hex(firmwareVersion) +
                " protocolMajor=" + hex(protocolMajor) +
                " accessoryCertificateLength=" + accessoryCertificateLength +
                " appleCertificateLength=" + appleCertificateLength
        }

        private fun hex(value: Int?): String =
            if (value == null) "?" else "0x" + value.toString(16).padStart(2, '0')
    }

    private fun probeMfiCandidate(transport: I2cTransport, address7Bit: Int): MfiCandidateProbe = try {
        MfiCandidateProbe(
            deviceVersion = readMfiRegister(transport, address7Bit, 0x00, 1),
            firmwareVersion = readMfiRegister(transport, address7Bit, 0x01, 1),
            protocolMajor = readMfiRegister(transport, address7Bit, 0x02, 1),
            accessoryCertificateLength = readMfiRegister(transport, address7Bit, 0x30, 2),
            appleCertificateLength = readMfiRegister(transport, address7Bit, 0x50, 2),
            failure = null,
        )
    } catch (error: Throwable) {
        MfiCandidateProbe(
            deviceVersion = null,
            firmwareVersion = null,
            protocolMajor = null,
            accessoryCertificateLength = null,
            appleCertificateLength = null,
            failure = "failed: " + error.javaClass.simpleName + ": " + error.message,
        )
    }

    private fun readMfiRegister(
        transport: I2cTransport,
        address7Bit: Int,
        register: Int,
        length: Int,
    ): Int {
        transport.transaction(address7Bit, byteArrayOf(register.toByte()), 0)
        var value = 0
        for (byte in transport.transaction(address7Bit, ByteArray(0), length)) {
            value = (value shl 8) or (byte.toInt() and 0xff)
        }
        return value
    }

    private fun preferCertificateBearingAddress(
        client: MfiAuthenticationClient,
        transport: I2cTransport,
        probes: Map<Int, MfiCandidateProbe>,
    ): MfiAuthenticationClient {
        if (probes[client.address7Bit]?.hasAccessoryCertificate == true) return client
        val alternative = probes.entries.firstOrNull { (address, probe) ->
            address != client.address7Bit && probe.hasAccessoryCertificate
        } ?: return client
        debugLog(
            "mfi address override: 0x" + client.address7Bit.toString(16) +
                " has no accessory certificate; using 0x" + alternative.key.toString(16),
        )
        return MfiAuthenticationClient(transport, alternative.key)
    }

    private fun waitForMfi() {
        if (closed || phase != Phase.MFI) return
        onStatus(CarPlayStatus.WaitingForMfi)
        scheduleAvailabilityPoll(Phase.MFI) {
            when (config.mfiTarget) {
                MfiTarget.USB_CH341 -> ch341Host?.let(::checkCh341Mfi)
                MfiTarget.I2C -> openLinuxMfi()
                MfiTarget.REMOTE, MfiTarget.LOCAL -> Unit
            }
        }
    }

    private fun startPhone() {
        if (config.locationReportingEnabled) {
            val started = try {
                locationProvider?.start() == true
            } catch (error: Throwable) {
                Log.w(
                    IphoneCarPlayConfiguration.TAG,
                    "Could not prewarm the Android location provider",
                    error,
                )
                false
            }
            debugLog("location provider prewarmed=$started")
        }
        if (config.transport == CarPlayTransport.WIRELESS) {
            wirelessTimings.recordPendingSeedStageIfAbsent(WirelessBringupTimings.Stage.SESSION_INIT)
            startWireless()
        } else {
            startIphone()
        }
    }

    private fun startWireless(
        expectedGeneration: Int? = null,
        alreadyCleanedUp: Boolean = false,
        reuseHotspotInfo: WirelessHotspotInfo? = null,
    ) {
        val generation = synchronized(wirelessResourceLock) {
            if (closed || expectedGeneration != null && expectedGeneration != wirelessGeneration.get()) return
            wirelessFailureReported.set(false)
            diagnosticRun.incrementAndGet()
            availabilityPollGeneration.incrementAndGet()
            phase = Phase.WIRELESS
            wirelessHandoffRequested.set(false)
            wirelessTunnelReady.set(false)
            wirelessActiveReported.set(false)
            wirelessHandoffFellBack.set(false)
            // AirPlay starts before Bluetooth bootstrap completes. Do not accept type-130 through
            // the legacy sink during that window: only the runtime iAP2 handler can drive it.
            media.setIapTunnelHandlerRequired(true)
            val next = wirelessGeneration.incrementAndGet()
            wirelessTimings.beginGeneration(next)
            registerWirelessAudioFirstPcmListener(next)
            onStatus(CarPlayStatus.StartingHotspot, next)
            next
        }
        // A fresh driver start (startPhone passes no generation) buys a new restart budget;
        // an automatic restart passes its generation and does not. Keep wirelessRestartLock unnested
        // from wirelessResourceLock to prevent lock-order cycles.
        if (!closed && expectedGeneration == null) resetWirelessRestartBudget()
        executor.execute {
            runWireless(
                generation,
                alreadyCleanedUp = alreadyCleanedUp,
                reuseHotspotInfo = reuseHotspotInfo,
            )
        }
    }

    private fun restartWired() {
        val workerFinished: CountDownLatch
        val cleanupFinished: CountDownLatch
        synchronized(wirelessResourceLock) {
            if (closed || !wiredRestartInProgress.compareAndSet(false, true)) return
            wiredFailureReported.set(true)
            wiredGeneration.incrementAndGet()
            availabilityPollGeneration.incrementAndGet()
            permissionPollGeneration.incrementAndGet()
            workerFinished = wiredWorkerFinished
            cleanupFinished = wiredCleanupFinished
        }
        Thread(
            {
                closeWiredStack()
                val cleaned = awaitWiredLatch(cleanupFinished)
                val stopped = awaitWiredLatch(workerFinished)
                if (closed) return@Thread
                if (!cleaned || !stopped) {
                    wiredRestartInProgress.set(false)
                    onStatus(
                        CarPlayStatus.Failed(
                            "The previous wired CarPlay worker did not stop; " +
                                "close and reopen DiPlay before reconnecting",
                        ),
                    )
                    return@Thread
                }
                mainHandler.post {
                    if (!closed) startIphone()
                }
            },
            "xcertplay-wired-restart",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun restartWireless() = restartWireless(manual = false, preferReuseHotspot = false)

    private fun restartWireless(manual: Boolean, preferReuseHotspot: Boolean = false) {
        if (manual) {
            synchronized(wirelessRestartLock) {
                pendingAutomaticRestartGeneration = null
                wirelessRestartFailures.set(0)
            }
            val previousGeneration: Int
            val generation = synchronized(wirelessResourceLock) {
                firstTcpWatchdog?.terminate()
                previousGeneration = wirelessGeneration.get()
                wirelessGeneration.incrementAndGet()
            }
            if (previousGeneration > 0) {
                wirelessTimings.finishFailure(
                    generation = previousGeneration,
                    outcome = WirelessBringupTimings.Outcome.CANCELLED,
                    reason = "manual_reconnect",
                )?.let(::emitWirelessTimingSummary)
            }
            Thread(
                {
                    closeWirelessStack(generation = generation)
                    if (!closed) startWireless(generation, alreadyCleanedUp = true)
                },
                "xcertplay-wireless-restart",
            ).apply {
                isDaemon = true
                start()
            }
            return
        }

        var attempt = 0
        var delayMillis = 0L
        var capReachedAttempt: Int? = null
        synchronized(wirelessRestartLock) {
            if (closed || pendingAutomaticRestartGeneration != null) return
            attempt = wirelessRestartFailures.get()
            if (attempt >= config.maxAutomaticWirelessRestarts) {
                capReachedAttempt = attempt
            } else {
                delayMillis = wirelessRestartBackoffMillis[minOf(attempt, wirelessRestartBackoffMillis.lastIndex)]
                wirelessRestartFailures.set(attempt + 1)
                pendingAutomaticRestartGeneration = PENDING_AUTOMATIC_RESTART_PLACEHOLDER
            }
        }

        val capped = capReachedAttempt
        if (capped != null) {
            wirelessTimings.clearPendingSeed()
            debugLog("wireless restart stopped after $capped consecutive failures; press Start CarPlay to retry")
            val previousGeneration: Int
            val terminalGeneration = synchronized(wirelessResourceLock) {
                firstTcpWatchdog?.terminate()
                previousGeneration = wirelessGeneration.get()
                wirelessGeneration.incrementAndGet()
            }
            if (previousGeneration > 0) {
                wirelessTimings.finishFailure(
                    generation = previousGeneration,
                    outcome = WirelessBringupTimings.Outcome.FAILED,
                    reason = "restart_limit_reached",
                )?.let(::emitWirelessTimingSummary)
            }
            Thread(
                {
                    closeWirelessStack(generation = terminalGeneration)
                    if (!closed && terminalGeneration == wirelessGeneration.get() && !wirelessFailureReported.get()) {
                        onStatus(
                            CarPlayStatus.Failed("Wireless CarPlay automatic restart limit reached; press Start CarPlay to retry"),
                            terminalGeneration,
                        )
                    }
                },
                "xcertplay-wireless-restart-cap",
            ).apply {
                isDaemon = true
                start()
            }
            return
        }

        wirelessTimings.clearPendingSeed()
        val previousGeneration: Int
        val generation = synchronized(wirelessResourceLock) {
            firstTcpWatchdog?.terminate()
            previousGeneration = wirelessGeneration.get()
            wirelessGeneration.incrementAndGet()
        }
        if (previousGeneration > 0) {
            wirelessTimings.finishFailure(
                generation = previousGeneration,
                outcome = WirelessBringupTimings.Outcome.AUTO_RECONNECT,
                reason = "auto_reconnect",
            )?.let(::emitWirelessTimingSummary)
        }
        synchronized(wirelessRestartLock) {
            if (pendingAutomaticRestartGeneration == PENDING_AUTOMATIC_RESTART_PLACEHOLDER) {
                pendingAutomaticRestartGeneration = generation
            }
        }
        Thread(
            {
                try {
                    val preservedInfo = if (preferReuseHotspot) {
                        tryPreserveHealthyWifiP2pHotspot()
                    } else {
                        null
                    }
                    closeWirelessStack(generation = generation, preserveHotspot = preservedInfo != null)
                    // A failed bring-up tears the group down, which fires a network callback, which
                    // lands here again: without a breaker the unit reshuffles P2P groups forever
                    // (observed: attempt=3 run=130 on the bench). Back off, then stop for good.
                    debugLog(
                        "wireless restart backoff attempt=${attempt + 1}/${config.maxAutomaticWirelessRestarts} " +
                            "delayMs=$delayMillis preserveHotspot=${preservedInfo != null}",
                    )
                    onWirelessAutoReconnecting?.let { callback ->
                        mainHandler.post {
                            if (!closed && generation == wirelessGeneration.get()) {
                                callback(attempt + 1, config.maxAutomaticWirelessRestarts, delayMillis)
                            }
                        }
                    }
                    val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis)
                    while (System.nanoTime() < until) {
                        if (closed || generation != wirelessGeneration.get()) return@Thread
                        runCatching { Thread.sleep(50L) }
                    }
                    if (closed || generation != wirelessGeneration.get()) return@Thread
                    val reusableInfo = if (preservedInfo != null) {
                        val activeHotspot = synchronized(wirelessResourceLock) {
                            if (closed || generation != wirelessGeneration.get()) null else hotspot
                        }
                        val healthy = activeHotspot != null && runCatching { activeHotspot.validateReady() }.isSuccess
                        if (healthy) {
                            preservedInfo
                        } else {
                            debugLog("wireless preserved P2P group failed re-validation; falling back to full rebuild")
                            closeWirelessStack(generation = generation, preserveHotspot = false)
                            null
                        }
                    } else {
                        null
                    }
                    startWireless(generation, alreadyCleanedUp = true, reuseHotspotInfo = reusableInfo)
                } finally {
                    synchronized(wirelessRestartLock) {
                        if (
                            pendingAutomaticRestartGeneration == generation ||
                            pendingAutomaticRestartGeneration == PENDING_AUTOMATIC_RESTART_PLACEHOLDER
                        ) {
                            pendingAutomaticRestartGeneration = null
                        }
                    }
                }
            },
            "xcertplay-wireless-restart",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * A fresh driver action or a proven active session buys a new automatic-restart budget.
     * A bring-up stage never does, so automatic restarts stay capped (see restartWireless).
     */
    private fun resetWirelessRestartBudget() {
        synchronized(wirelessRestartLock) {
            wirelessRestartFailures.set(0)
            pendingAutomaticRestartGeneration = null
        }
    }

    private fun tryPreserveHealthyWifiP2pHotspot(): WirelessHotspotInfo? {
        val candidate = synchronized(wirelessResourceLock) {
            if (closed || config.wirelessHotspotMode != WirelessHotspotMode.WIFI_P2P) {
                return null
            }
            val activeHotspot = hotspot ?: return null
            val activeInfo = wirelessHotspotInfo ?: return null
            activeHotspot to activeInfo
        }
        return try {
            candidate.first.validateReady()
            candidate.second
        } catch (error: Exception) {
            debugLog(
                "wireless P2P group unhealthy during transient recovery: ${error.message}; " +
                    "falling back to full rebuild",
            )
            null
        }
    }

    private fun closeHotspotOnlyLocked() {
        val activeHotspot = hotspot
        hotspot = null
        wirelessHotspotInfo = null
        if (activeHotspot != null) closeBestEffort("wireless hotspot") { activeHotspot.close() }
    }

    private class WirelessNetworkBringup(
        val startedHotspot: WirelessHotspotManager?,
        val bootstrapIdentification: Iap2IdentificationConfig,
        val endpoint: Iap2WirelessCarPlayEndpoint,
        val bonjourGate: CarPlayBonjourStartGate,
        val diagnostics: WirelessStartupDiagnostics,
    )

    private class WirelessBluetoothBringup(
        val channel: Iap2Session,
    )

    private class TaggedBringupFailure(
        val error: Throwable,
        val stage: WirelessBringupTimings.Stage,
    )

    private class TaggedBringupFailureException(
        val primaryError: Throwable,
        val failedStage: WirelessBringupTimings.Stage,
    ) : RuntimeException(primaryError)

    private fun runWireless(
        generation: Int,
        alreadyCleanedUp: Boolean = false,
        reuseHotspotInfo: WirelessHotspotInfo? = null,
    ) {
        try {
            debugLog("wireless bring-up generation=$generation starting")
            if (!alreadyCleanedUp) {
                closeWirelessStack(generation = generation)
            }
            if (
                closed ||
                phase != Phase.WIRELESS ||
                generation != wirelessGeneration.get()
            ) {
                return
            }

            val listenerIdentity = AirPlayListenerIdentity(generation)
            val activeHotspotRef = AtomicReference<WirelessHotspotManager?>()
            val receiveDiagnosticsRef = AtomicReference<WirelessReceiveDiagnostics?>()
            val watchdog = FirstTcpWatchdog(
                listener = listenerIdentity,
                schedule = { delay, action ->
                    val future = startupTimer.schedule({ action() }, delay, TimeUnit.MILLISECONDS)
                    val cancel: () -> Unit = { future.cancel(false); Unit }
                    cancel
                },
                onTimeout = {
                    if (!closed && generation == wirelessGeneration.get()) {
                        flipWirelessAddressFamily(generation)
                        fail(WirelessStartupException(WirelessStartupFailure.FIRST_TCP_TIMEOUT,
                            "No AirPlay TCP after CarPlay StartSession"), generation)
                        Thread({ closeWirelessStack(generation = generation) }, "diplay-startup-cleanup")
                            .apply { isDaemon = true; start() }
                    }
                },
                log = { debugLog("wireless startup generation=$generation listener=${listenerIdentity.id} $it") },
                hasAssociatedClient = {
                    !closed && generation == wirelessGeneration.get() && (
                        activeHotspotRef.get()?.hasAssociatedClient() == true ||
                            receiveDiagnosticsRef.get()?.hasInterfaceRxTraffic() == true
                    )
                },
            )
            firstTcpWatchdog = watchdog
            val mfi = mfiSession?.client
                ?: throw IOException("MFi coprocessor client is unavailable")

            // Step 1 (F62 / ISS-BT-17 pre-gate): verify Bluetooth power and lock target deviceAddress
            // BEFORE mutating Wi-Fi Direct / hotspot / VPN state.
            wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.BT_GATE)
            val selectedBluetoothDevice: BluetoothDevice?
            val deviceAddress: String
            val hostBluetoothMac: String
            if (directBluetooth == null) {
                val initialAdapter = currentBluetoothAdapter()
                if (initialAdapter != null && initialAdapter.state == BluetoothAdapter.STATE_TURNING_ON) {
                    awaitBluetoothEnabled(initialAdapter, timeoutMillis = 3_000L)
                }
                val activeAdapter = currentBluetoothAdapter()
                BluetoothRadioCheck.blockerForState(
                    adapterPresent = activeAdapter != null,
                    state = activeAdapter?.state,
                    pausedByDiPlay = vendorIntegrationValue(false) { BydBluetoothSuspend.isSuspendedByUs(appContext) },
                )?.let { throw BluetoothRadioCheck.failure(it) }
                val adapter = activeAdapter
                    ?: throw BluetoothRadioCheck.failure(BluetoothRadioCheck.NO_ADAPTER)
                val bluetoothRecoveryComplete = vendorIntegrationValue(true) {
                    BydBluetoothSuspend.resumeAndWait(appContext, adapter)
                }
                if (adapter.state == BluetoothAdapter.STATE_TURNING_ON) {
                    awaitBluetoothEnabled(adapter, timeoutMillis = 3_000L)
                }
                if (!adapter.isEnabled) throw IOException(BluetoothRadioCheck.RADIO_OFF)
                if (!bluetoothRecoveryComplete) {
                    throw IOException("Bluetooth recovery did not complete before the handshake")
                }
                selectedBluetoothDevice = selectWirelessBluetoothDevice(adapter)
                deviceAddress = selectedBluetoothDevice.address
                hostBluetoothMac = accessoryBluetoothMac(adapter)
                if (isStaleWirelessRun(generation)) {
                    return
                }
                wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.BT_GATE)
                debugLog("wireless selected Bluetooth target address=$deviceAddress localBt=$hostBluetoothMac")
            } else {
                selectedBluetoothDevice = null
                deviceAddress = directBluetooth.selectRemoteAddress()
                hostBluetoothMac = directBluetooth.localAddress()
                if (isStaleWirelessRun(generation)) {
                    return
                }
                wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.BT_GATE)
                debugLog("wireless Bluetooth pre-gate passed target=$deviceAddress localBt=$hostBluetoothMac")
            }

            // Step 2: Once target Bluetooth device is locked, overlap independent bring-up branches:
            //   - Branch A: VPN service binding (joins right before attachWireless)
            //   - Branch B: Hotspot/P2P bring-up -> address recovery -> attachWireless -> Bonjour startAsync
            //   - Branch C: Bluetooth RFCOMM connect -> Iap2Session.openWireless
            val bringupLock = Object()
            val branchCancelled = AtomicBoolean(false)
            val primaryFailure = AtomicReference<TaggedBringupFailure?>(null)
            var vpnResult: CarPlayVpnService? = synchronized(vpnLock) { if (closed) null else vpnService }
            var vpnDone = vpnResult != null
            var networkResult: WirelessNetworkBringup? = null
            var bluetoothResult: WirelessBluetoothBringup? = null
            var vpnThread: Thread? = null
            var networkThread: Thread? = null
            var bluetoothThread: Thread? = null

            fun isCancelled(): Boolean = branchCancelled.get() || isStaleWirelessRun(generation)

            // Non-blocking cancellation signal safe to invoke from close()/restartWireless() on any thread.
            fun signalCancel() {
                branchCancelled.set(true)
                val current = Thread.currentThread()
                vpnThread?.takeIf { it !== current }?.interrupt()
                networkThread?.takeIf { it !== current }?.interrupt()
                bluetoothThread?.takeIf { it !== current }?.interrupt()
                synchronized(bringupLock) {
                    bringupLock.notifyAll()
                }
            }

            // Closes sibling transport/hotspot resources off the main thread so blocked I/O unwinds immediately.
            // Claims ownership of each resource under wirelessResourceLock so it is closed at most once and
            // never touches resources belonging to a newer wireless generation.
            val hotspotCancelDone = AtomicBoolean(false)
            val bluetoothCancelDone = AtomicBoolean(false)
            fun cancelSiblingResources(source: String) {
                if (source != "network" && hotspotCancelDone.compareAndSet(false, true)) {
                    val activeHotspot = synchronized(wirelessResourceLock) {
                        if (generation != wirelessGeneration.get()) null
                        else hotspot.also {
                            hotspot = null
                            wirelessHotspotInfo = null
                        }
                    }
                    if (activeHotspot != null) {
                        closeBestEffort("cancelled wireless hotspot") { activeHotspot.close() }
                    }
                }
                if (source != "bluetooth" && bluetoothCancelDone.compareAndSet(false, true)) {
                    val activeCsm: Iap2Session?
                    val activeStream: BlockingDuplexByteStream?
                    val activeSocket: BluetoothSocket?
                    val isCurrentGen: Boolean
                    synchronized(wirelessResourceLock) {
                        isCurrentGen = generation == wirelessGeneration.get()
                        if (isCurrentGen) {
                            activeCsm = csm.also { csm = null }
                            activeStream = bluetoothStream.also { bluetoothStream = null }
                            activeSocket = bluetoothSocket.also { bluetoothSocket = null }
                        } else {
                            activeCsm = null
                            activeStream = null
                            activeSocket = null
                        }
                    }
                    if (activeCsm != null) closeBestEffort("cancelled wireless CSM") { activeCsm.close() }
                    if (activeStream != null) closeBestEffort("cancelled wireless RFCOMM stream") { activeStream.close() }
                    if (activeSocket != null) closeBestEffort("cancelled wireless Bluetooth socket") { activeSocket.close() }
                    if (isCurrentGen) {
                        directBluetooth?.let { closeBestEffort("cancelled direct Bluetooth bootstrap") { it.cancelBootstrap() } }
                    }
                }
            }

            fun recordBranchFailure(error: Throwable, stage: WirelessBringupTimings.Stage, source: String) {
                primaryFailure.compareAndSet(null, TaggedBringupFailure(error, stage))
                signalCancel()
                cancelSiblingResources(source)
            }

            synchronized(wirelessResourceLock) {
                if (isStaleWirelessRun(generation)) return
                activeWirelessBringupCancel = generation to ::signalCancel
            }

            try {
                // Mark both primary parallel branches in-flight before spawning workers so early
                // cancellations report deterministic blockedAt ordering.
                wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.HOTSPOT_READY)
                wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.RFCOMM_READY)

                if (!vpnDone) {
                    vpnThread = Thread(
                        {
                            var bound: CarPlayVpnService? = null
                            try {
                                bound = if (isCancelled()) null else awaitVpnService()
                            } catch (error: Throwable) {
                                if (error is Error) throw error
                                debugLog("wireless VPN service bind failed", error)
                            } finally {
                                synchronized(bringupLock) {
                                    vpnResult = bound
                                    vpnDone = true
                                    bringupLock.notifyAll()
                                }
                            }
                        },
                        "xcertplay-wireless-vpn-$generation",
                    ).apply { isDaemon = true }
                }

                networkThread = Thread(
                    {
                        var hotspotStageDone = false
                        try {
                            if (isCancelled()) return@Thread
                            val hotspotInfo = if (reuseHotspotInfo != null) {
                                val activeHotspot = synchronized(wirelessResourceLock) {
                                    if (isCancelled()) return@Thread
                                    hotspot
                                }
                                val healthy = activeHotspot != null &&
                                    runCatching { activeHotspot.validateReady() }.isSuccess
                                if (healthy) {
                                    debugLog(
                                        "wireless reusing healthy Wi-Fi Direct group " +
                                            "iface=${reuseHotspotInfo.interfaceName ?: "unknown"}",
                                    )
                                    reuseHotspotInfo
                                } else {
                                    debugLog(
                                        "wireless preserved Wi-Fi Direct group became unhealthy; " +
                                            "falling back to full rebuild",
                                    )
                                    synchronized(wirelessResourceLock) {
                                        if (isCancelled()) return@Thread
                                        closeHotspotOnlyLocked()
                                    }
                                    startWirelessHotspot(generation, ::isCancelled).also { info ->
                                        synchronized(wirelessResourceLock) {
                                            if (!isCancelled()) wirelessHotspotInfo = info
                                        }
                                    }
                                }
                            } else {
                                startWirelessHotspot(generation, ::isCancelled).also { info ->
                                    synchronized(wirelessResourceLock) {
                                        if (!isCancelled()) wirelessHotspotInfo = info
                                    }
                                }
                            }
                            if (isCancelled()) return@Thread
                            pauseWifiScans(hotspotInfo.backend)
                            val startedHotspot = synchronized(wirelessResourceLock) {
                                if (isCancelled()) return@Thread
                                hotspot
                            }
                            activeHotspotRef.set(startedHotspot)
                            wirelessConnectionProof.begin(generation) {
                                if (!isStaleWirelessRun(generation)) startedHotspot?.onCarPlayConfirmed()
                            }
                            val preferredFamily = HotspotAddressPolicy.parseFamily(
                                appContext.getSharedPreferences(WIRELESS_PREFS, Context.MODE_PRIVATE)
                                    .getString(HOTSPOT_FAMILY_PREFERENCE_KEY, null),
                            )
                            val addressRecovery = HotspotAddressRecovery(
                                sample = { hotspotCandidates(hotspotInfo, fallbackToSnapshot = false) },
                                cancelled = ::isCancelled,
                                pause = Thread::sleep,
                                log = { if (!isCancelled()) debugLog(it) },
                            )
                            val candidates = addressRecovery.awaitCandidates(
                                hotspotCandidates(hotspotInfo),
                                preferredFamily,
                            )
                            if (isCancelled()) return@Thread
                            val hostAddress = HotspotAddressPolicy.select(candidates, preferredFamily)
                                ?: hotspotInfo.hostAddress
                                ?: throw IOException(
                                    "Wireless hotspot did not provide a usable host address",
                                )
                            synchronized(wirelessResourceLock) {
                                if (isCancelled()) return@Thread
                                wirelessPublishedAddress = hostAddress
                                wirelessAlternateAddress = HotspotAddressPolicy.alternateFamilyCandidate(
                                    candidates,
                                    hostAddress,
                                )
                                wirelessAddressRecovery = addressRecovery
                            }
                            if (
                                hostAddress is Inet6Address &&
                                (!hostAddress.isLinkLocalAddress || hostAddress.scopeId == 0)
                            ) {
                                throw IOException(
                                    "Wireless hotspot link-local IPv6 address is not scoped",
                                )
                            }
                            val hostAddressText = hostAddressText(hostAddress)
                            hotspotStageDone = true
                            wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.HOTSPOT_READY)
                            val deviceIdentifier = hotspotInfo.bssid
                                ?.takeUnless { it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true) }
                                ?: airPlayConfig.deviceId
                            debugLog(
                                "wireless hotspot backend=${hotspotInfo.backend.label} " +
                                    "iface=${hotspotInfo.interfaceName ?: "unknown"} " +
                                    "family=${if (hostAddress is Inet6Address) "IPv6" else "IPv4"} " +
                                    "preference=${preferredFamily ?: "default"} " +
                                    "alternate=${wirelessAlternateAddress != null} " +
                                    "identitySource=${if (deviceIdentifier == hotspotInfo.bssid) "interface" else "saved"} " +
                                    "host=$hostAddressText " +
                                    "band=${hotspotInfo.bandLabel} channel=${hotspotInfo.channel} " +
                                    "frequency=${hotspotInfo.frequencyMHz?.toString() ?: "unknown"}MHz",
                            )
                            var startedBonjour: CarPlayBonjour? = null
                            val receiveDiagnostics = WirelessReceiveDiagnostics(hotspotInfo.interfaceName)
                            receiveDiagnosticsRef.set(receiveDiagnostics)
                            val diagnostics = WirelessStartupDiagnostics(
                                sample = {
                                    "${WirelessInterfaceDiagnostics.snapshot(hotspotInfo.interfaceName)} " +
                                        "${startedHotspot?.connectionDiagnosticSnapshot() ?: "association=unknown"} " +
                                        (startedBonjour?.diagnosticSnapshot() ?: "bonjour=not_started") + "\n" +
                                        receiveDiagnostics.snapshot()
                                },
                                log = { message -> if (!isStaleWirelessRun(generation)) debugLog(message) },
                            )
                            synchronized(wirelessResourceLock) {
                                if (isCancelled()) return@Thread
                                wirelessDiagnostics = diagnostics
                            }
                            onStatus(
                                CarPlayStatus.HotspotReady(
                                    ssid = hotspotInfo.ssid,
                                    band = hotspotInfo.bandLabel,
                                    channel = hotspotInfo.channel,
                                    bssid = deviceIdentifier,
                                    address = hostAddressText,
                                    backend = hotspotInfo.backend.label,
                                ),
                                generation,
                            )

                            val wirelessAirPlayConfig = airPlayConfig.copy(
                                deviceId = deviceIdentifier,
                                btMac = hostBluetoothMac,
                            )
                            val wirelessIdentification = Iap2WirelessIdentification(hostBluetoothMac, hotspotInfo.ssid)
                            val bootstrapIdentification = config.identification.forWirelessLink(
                                Iap2WirelessLinkRole.BLUETOOTH_BOOTSTRAP,
                                wirelessIdentification,
                            )
                            val runtimeIdentification = config.identification.forWirelessLink(
                                Iap2WirelessLinkRole.RUNTIME_TUNNEL,
                                wirelessIdentification,
                            )
                            wirelessRuntimeIdentification = runtimeIdentification
                            media.setIapTunnelHandler(::startWirelessTunnelControl)

                            val additionalHostAddresses = HotspotAddressPolicy.additionalAddresses(
                                hotspotInfo.hostAddresses,
                                hostAddress,
                                preferredFamily,
                            )
                            wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.VPN_ATTACHED)
                            onStatus(CarPlayStatus.AttachingNetwork, generation)
                            val service = synchronized(bringupLock) {
                                while (!vpnDone && !isCancelled()) {
                                    try {
                                        bringupLock.wait(100L)
                                    } catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                        break
                                    }
                                }
                                if (isCancelled()) null else vpnResult
                            }
                            if (isCancelled()) return@Thread
                            if (service == null) {
                                throw IOException("Could not bind the CarPlay AirPlay service")
                            }
                            synchronized(wirelessResourceLock) {
                                if (isCancelled()) return@Thread
                                when (
                                    val result = service.attachWireless(
                                        bindAddress = hostAddress,
                                        config = wirelessAirPlayConfig,
                                        identity = identity,
                                        pairings = pairings,
                                        mfi = mfi,
                                        listener = wirelessSessionListener(generation, watchdog),
                                        listenerIdentity = watchdog.listener,
                                        media = media,
                                        additionalBindAddresses = additionalHostAddresses,
                                    )
                                ) {
                                    CarPlayVpnService.AttachResult.Started -> Unit
                                    CarPlayVpnService.AttachResult.AlreadyStarted ->
                                        throw IOException("Wireless AirPlay transport is already attached")
                                    is CarPlayVpnService.AttachResult.Failed -> {
                                        debugLog(
                                            "wireless AirPlay listener attach failed " +
                                                "detail=${service.lastAttachFailure}",
                                        )
                                        throw IOException(result.message)
                                    }
                                }
                            }
                            wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.VPN_ATTACHED)
                            val listenerPort = service.boundPort() ?: wirelessAirPlayConfig.port
                            val advertisedAirPlayConfig = wirelessAirPlayConfig.copy(port = listenerPort)
                            debugLog(
                                "wireless AirPlay listener attached bind=$hostAddressText " +
                                    "port=$listenerPort" +
                                    (if (listenerPort != airPlayConfig.port) " (preferred ${airPlayConfig.port} in use)" else ""),
                            )
                            if (isCancelled()) return@Thread

                            val endpointChannel = resolveEndpointChannel(hotspotInfo)
                            val endpoint = Iap2WirelessCarPlayEndpoint(
                                ssid = hotspotInfo.ssid,
                                passphrase = hotspotInfo.passphrase,
                                channel = endpointChannel,
                                security = hotspotInfo.security,
                                ipAddresses = listOf(hostAddressText),
                                airPlayPort = listenerPort,
                                deviceIdentifier = deviceIdentifier,
                                publicKey = identity.publicKeyHex,
                                sourceVersion = airPlayConfig.sourceVersion,
                                accessPointBssid = hotspotInfo.accessPointBssid,
                            )
                            wirelessAirPlayEndpoint = endpoint
                            debugLog(
                                "wireless endpoint addressCount=${endpoint.ipAddresses.size} " +
                                    "family=${if (hostAddress is Inet6Address) "IPv6" else "IPv4"} " +
                                    "port=${endpoint.airPlayPort} channel=${endpoint.channel} " +
                                    "verifiedChannel=${hotspotInfo.channel} security=${endpoint.security}",
                            )

                            val bonjourClient = CarPlayBonjour(
                                context = appContext,
                                config = advertisedAirPlayConfig,
                                identity = identity,
                                advertisedHost = hostAddress.hostAddress,
                                // Bind discovery and its connect probe to the same AP/address family as AirPlay.
                                // The car hotspot previously used system NSD, which could resolve another interface
                                // or IPv6 while the listener/probe was bound to the AP's IPv4 address.
                                useInterfaceMdns = true,
                                onEvent = { event -> debugLog("wireless bonjour: ${event.diagnosticSummary()}") },
                                additionalAddresses = additionalHostAddresses,
                            )
                            synchronized(wirelessResourceLock) {
                                if (isCancelled()) {
                                    closeBestEffort("cancelled Bonjour") { bonjourClient.close() }
                                    return@Thread
                                }
                                bonjour = bonjourClient
                                if (wirelessDiagnostics === diagnostics) {
                                    diagnostics.start()
                                }
                            }
                            startedBonjour = bonjourClient
                            // Bind mDNS responder sockets + _carplay-ctrl._tcp discovery concurrently with
                            // Bluetooth RFCOMM connect and iAP2 auth; release 0x4301 CarPlayStartSession as soon
                            // as Phase 1 listening is ready while repeat mDNS announcements finish asynchronously.
                            val bonjourIface = hotspotInfo.interfaceName ?: "unknown"
                            val bonjourGate = CarPlayBonjourStartGate(
                                bonjour = bonjourClient,
                                onListeningReady = { elapsedMs ->
                                    if (!isStaleWirelessRun(generation)) {
                                        wirelessTimings.recordStage(
                                            generation,
                                            WirelessBringupTimings.Stage.BONJOUR_READY,
                                        )
                                        debugLog(
                                            "wireless Bonjour listening ready mode=interface iface=$bonjourIface " +
                                                "elapsedMs=$elapsedMs",
                                        )
                                    }
                                },
                                onStarted = { elapsedMs ->
                                    if (!isStaleWirelessRun(generation)) {
                                        wirelessTimings.recordStage(
                                            generation,
                                            WirelessBringupTimings.Stage.BONJOUR_READY,
                                        )
                                        debugLog(
                                            "wireless Bonjour services started mode=interface iface=$bonjourIface " +
                                                "elapsedMs=$elapsedMs",
                                        )
                                    }
                                },
                                onPostReadyFailure = { error ->
                                    if (!isStaleWirelessRun(generation)) {
                                        debugLog(
                                            "wireless Bonjour post-ready failure iface=$bonjourIface " +
                                                "failureClass=${diagnosticFailureClass(error)}",
                                        )
                                    }
                                },
                            ).startAsync()
                            if (isCancelled()) return@Thread

                            val btStillPending = synchronized(bringupLock) {
                                networkResult = WirelessNetworkBringup(
                                    startedHotspot = startedHotspot,
                                    bootstrapIdentification = bootstrapIdentification,
                                    endpoint = endpoint,
                                    bonjourGate = bonjourGate,
                                    diagnostics = diagnostics,
                                )
                                bringupLock.notifyAll()
                                bluetoothResult == null && !isCancelled()
                            }
                            if (btStillPending) {
                                onStatus(CarPlayStatus.ConnectingBluetooth, generation)
                            }
                        } catch (error: Throwable) {
                            if (error is Error || !isCancelled()) {
                                val stage = if (hotspotStageDone) {
                                    WirelessBringupTimings.Stage.VPN_ATTACHED
                                } else {
                                    WirelessBringupTimings.Stage.HOTSPOT_READY
                                }
                                recordBranchFailure(error, stage, source = "network")
                            }
                        }
                    },
                    "xcertplay-wireless-net-$generation",
                ).apply { isDaemon = true }

                bluetoothThread = Thread(
                    {
                        try {
                            if (isCancelled()) return@Thread
                            debugLog(
                                "wireless RFCOMM connecting address=$deviceAddress " +
                                    "uuid=$IAP2_IPHONE_UUID",
                            )
                            val bluetoothStarted = System.nanoTime()
                            val bluetoothConnectMillis: Long
                            val stream = if (directBluetooth != null) {
                                directBluetooth.setSlotsClearedListener {
                                    if (!isCancelled()) {
                                        wirelessTimings.recordStage(
                                            generation,
                                            WirelessBringupTimings.Stage.ANW_SLOTS_CLEARED,
                                        )
                                    }
                                }
                                try {
                                    val connected = directBluetooth.connect(
                                        deviceAddress,
                                        UUID.fromString(IAP2_IPHONE_UUID),
                                    )
                                    bluetoothConnectMillis = elapsedMillis(bluetoothStarted)
                                    connectionDiagnostic(
                                        "ANW SPP connect completed elapsedMs=$bluetoothConnectMillis",
                                    )
                                    debugLog("wireless RFCOMM connected address=$deviceAddress")
                                    val cancelledAfterConnect = synchronized(wirelessResourceLock) {
                                        if (isCancelled()) {
                                            true
                                        } else {
                                            bluetoothStream = connected
                                            false
                                        }
                                    }
                                    if (cancelledAfterConnect) {
                                        closeBestEffort("stale direct Bluetooth stream") { connected.close() }
                                        return@Thread
                                    }
                                    connected
                                } catch (error: Throwable) {
                                    connectionDiagnostic(
                                        "ANW SPP connect failed elapsedMs=${elapsedMillis(bluetoothStarted)} " +
                                            "failureClass=${diagnosticFailureClass(error)}",
                                    )
                                    throw error
                                } finally {
                                    directBluetooth.setSlotsClearedListener(null)
                                }
                            } else {
                                val device = requireNotNull(selectedBluetoothDevice)
                                val socket = synchronized(wirelessResourceLock) {
                                    if (isCancelled()) return@Thread
                                    device
                                        .createRfcommSocketToServiceRecord(UUID.fromString(IAP2_IPHONE_UUID))
                                        .also { bluetoothSocket = it }
                                }
                                logBluetoothConnectionSnapshot(device, "before-connect")
                                try {
                                    connectBluetoothSocket(socket, device.address)
                                    bluetoothConnectMillis = elapsedMillis(bluetoothStarted)
                                    connectionDiagnostic(
                                        "Bluetooth connect completed elapsedMs=$bluetoothConnectMillis " +
                                            "socketReportedConnected=" +
                                            (runCatching { socket.isConnected }.getOrNull() ?: "unknown"),
                                    )
                                } catch (error: Throwable) {
                                    connectionDiagnostic(
                                        "Bluetooth connect failed elapsedMs=${elapsedMillis(bluetoothStarted)} " +
                                            "failureClass=${diagnosticFailureClass(error)}",
                                    )
                                    logBluetoothConnectionSnapshot(device, "after-failure")
                                    throw error
                                }
                                debugLog("wireless RFCOMM connected address=${device.address}")
                                logBluetoothConnectionSnapshot(device, "after-connect")
                                synchronized(wirelessResourceLock) {
                                    if (isCancelled()) {
                                        val ownedSocket = if (bluetoothSocket === socket) {
                                            bluetoothSocket = null
                                            true
                                        } else {
                                            false
                                        }
                                        if (ownedSocket) {
                                            closeBestEffort("stale Bluetooth socket") { socket.close() }
                                        }
                                        return@Thread
                                    }
                                    try {
                                        BluetoothRfcommDuplexStream(socket, ::connectionDiagnostic)
                                            .also { bluetoothStream = it }
                                    } finally {
                                        // The stream owns the connected socket and also closes it if stream
                                        // getters fail. Do not retain a second socket owner in bootstrap teardown.
                                        if (bluetoothSocket === socket) bluetoothSocket = null
                                    }
                                }
                            }
                            if (directBluetooth == null && BluetoothLinkCheck.looksUnreal(bluetoothConnectMillis, 0L)) {
                                InstantBluetoothLink(
                                    generation,
                                    requireNotNull(selectedBluetoothDevice),
                                    stream as BluetoothRfcommDuplexStream,
                                    bluetoothConnectMillis,
                                ).also {
                                    instantBluetoothLink = it
                                    watchForUnrealBluetooth(it)
                                }
                            }
                            if (isCancelled()) {
                                val ownedStream = synchronized(wirelessResourceLock) {
                                    if (bluetoothStream === stream) {
                                        bluetoothStream = null
                                        true
                                    } else {
                                        false
                                    }
                                }
                                if (ownedStream) {
                                    closeBestEffort("stale RFCOMM stream") { stream.close() }
                                }
                                return@Thread
                            }
                            val channel = Iap2Session.openWireless(
                                stream,
                                traceContext = "wireless-rfcomm",
                                onTrace = ::debugLog,
                                onArtwork = ::onArtworkTransfer,
                                traceVerboseFrames = { sessionListener.wantsTrace },
                            )
                            val cancelledAfterOpen = synchronized(wirelessResourceLock) {
                                if (isCancelled()) {
                                    true
                                } else {
                                    csm = channel
                                    false
                                }
                            }
                            if (cancelledAfterOpen) {
                                closeBestEffort("stale wireless CSM") { channel.close() }
                                return@Thread
                            }
                            debugLog("wireless iAP2 CSM channel opened over RFCOMM")
                            wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.RFCOMM_READY)
                            synchronized(bringupLock) {
                                bluetoothResult = WirelessBluetoothBringup(channel)
                                bringupLock.notifyAll()
                            }
                        } catch (error: Throwable) {
                            if (error is Error || !isCancelled()) {
                                recordBranchFailure(
                                    error,
                                    WirelessBringupTimings.Stage.RFCOMM_READY,
                                    source = "bluetooth",
                                )
                            }
                        }
                    },
                    "xcertplay-wireless-bt-$generation",
                ).apply { isDaemon = true }

                vpnThread?.start()
                networkThread.start()
                bluetoothThread.start()

                synchronized(bringupLock) {
                    while (
                        (networkResult == null || bluetoothResult == null) &&
                        primaryFailure.get() == null &&
                        !isCancelled()
                    ) {
                        try {
                            bringupLock.wait(100L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            signalCancel()
                            break
                        }
                    }
                }
            } finally {
                synchronized(wirelessResourceLock) {
                    if (activeWirelessBringupCancel?.first == generation) {
                        activeWirelessBringupCancel = null
                    }
                }
                val aborting = primaryFailure.get() != null || isCancelled()
                if (aborting) {
                    signalCancel()
                    cancelSiblingResources("coordinator")
                }
                val joinDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                    if (aborting) PARALLEL_CANCEL_JOIN_TIMEOUT_MILLIS else 500L,
                )
                val wasInterrupted = Thread.interrupted()
                try {
                    for (worker in listOfNotNull(networkThread, bluetoothThread, vpnThread)) {
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(
                            (joinDeadlineNanos - System.nanoTime()).coerceAtLeast(0L),
                        )
                        if (remainingMs <= 0L) break
                        try {
                            worker.join(remainingMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt()
                }
            }

            if (isStaleWirelessRun(generation)) {
                return
            }
            primaryFailure.get()?.let { failure ->
                throw TaggedBringupFailureException(failure.error, failure.stage)
            }
            val net = networkResult ?: return
            val bt = bluetoothResult ?: return

            // Step 3: External publication gates (F59) & iAP2 wireless control bootstrap.
            wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.IAP2_WIFI_SENT)
            onStatus(CarPlayStatus.RunningWireless, generation)
            debugLog(
                "wireless Bluetooth iAP2 bootstrap starting " +
                    "location=false vehicleStatus=false",
            )
            // F59 Gate #1: validate hotspot liveness & IP right before publishing 0x5703 credentials.
            net.startedHotspot?.validateReady()
            val result = Iap2WirelessControlClient(
                session = bt.channel,
                mfi = Iap2MfiAuthenticationClient(mfi),
            ).run(
                identification = net.bootstrapIdentification,
                endpoint = net.endpoint,
                timeoutMillis = controlLoopTimeoutMillis(),
                keepAliveAfterDeadline = { keepBluetoothControlAlive(generation) },
                onWifiConfigSent = {
                    wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.IAP2_WIFI_SENT)
                    wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.IAP2_START_SENT)
                },
                beforeStartSession = {
                    wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.BONJOUR_READY)
                    net.bonjourGate.awaitReady(10_000L)
                    wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.IAP2_START_SENT)
                    // F59 Gate #2: validate hotspot liveness & IP right before sending 0x4301 CarPlayStartSession.
                    net.startedHotspot?.validateReady()
                },
                onStartSessionSent = {
                    watchdog.startSessionSent(it.sentAtNanos)
                    wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.IAP2_START_SENT)
                    wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.AIRPLAY_ACTIVE)
                },
                onIncoming = ::onRouteFrame,
                onProgress = { message ->
                    net.diagnostics.controlProgress(message)
                    debugLog(message)
                },
            )
            if (isStaleWirelessRun(generation)) {
                return
            }
            when (result.terminal) {
                Iap2WirelessControlTerminal.CHANNEL_CLOSED -> {
                    debugLog(
                        "wireless RFCOMM EOF: iap2State=${result.stage} " +
                            "wirelessCarPlayAvailable=${result.wirelessCarPlayAvailableSeen} " +
                            "transportIdentifier=${result.transportNotificationSeen} " +
                            "carPlayStartSessions=${result.carPlayStartSessionsSent} " +
                            "postTransportConfigs=${result.postTransportWiFiConfigurationsSent} " +
                            "handoffRequested=${wirelessHandoffRequested.get()} " +
                            "tunnelReady=${wirelessTunnelReady.get()} " +
                            "wirelessActive=${wirelessActiveReported.get()}",
                    )
                    if (!wirelessActiveReported.get()) {
                        val handoffInProgress = isWirelessHandoffInProgress(
                            handoffRequested = wirelessHandoffRequested.get(),
                            tunnelActive = wirelessTunnelChannel != null,
                            sessionActive = activeSession != null,
                        )
                        if (!handoffInProgress) {
                            throw IOException(
                                "Wireless CarPlay control channel closed before tunnel iAP2 ready",
                            )
                        }
                        debugLog(
                            "wireless Bluetooth bootstrap closed during handoff; " +
                                "keeping the Wi-Fi AirPlay tunnel alive",
                        )
                    }
                }
                Iap2WirelessControlTerminal.TIMED_OUT ->
                    if (!wirelessActiveReported.get()) {
                        if (willRecoverWirelessAutomatically()) {
                            wirelessTimings.finishFailure(
                                generation = generation,
                                outcome = WirelessBringupTimings.Outcome.AUTO_RECONNECT,
                                reason = "iap2_control_timeout",
                            )?.let(::emitWirelessTimingSummary)
                            restartWireless(manual = false)
                        } else {
                            wirelessTimings.finishFailure(
                                generation = generation,
                                outcome = WirelessBringupTimings.Outcome.TIMED_OUT,
                                reason = "iap2_control_timeout",
                            )?.let(::emitWirelessTimingSummary)
                            onStatus(CarPlayStatus.ControlEnded, generation)
                            closeWirelessStack(generation = generation)
                        }
                    }
            }
        } catch (caught: Throwable) {
            val error = (caught as? TaggedBringupFailureException)?.primaryError ?: caught
            val failedStage = (caught as? TaggedBringupFailureException)?.failedStage
            if (isStaleWirelessRun(generation)) {
                return
            }
            if (wirelessActiveReported.get() && error !is Error) {
                debugLog("wireless RFCOMM control ended after tunnel handoff: ${error.message}")
            } else {
                debugLog("wireless bring-up failed", error)
                if (error is Error) throw error
                // A link that "connected" at once and failed without a byte may never have been
                // real: say so instead of retrying into the same failure.
                val unreal = instantBluetoothLink?.takeIf { it.generation == generation }
                    ?.let { unrealBluetoothFailure(it, "failure") }
                failWithStage(unreal ?: error, generation, failedStage)
                closeWirelessStack(generation = generation)
            }
        }
    }

    private fun startWirelessTunnelControl(stream: BlockingDuplexByteStream): Boolean {
        if (closed || config.transport != CarPlayTransport.WIRELESS) return false
        val identification = wirelessRuntimeIdentification ?: return false
        val endpoint = wirelessAirPlayEndpoint ?: return false
        val mfi = mfiSession?.client ?: return false
        debugLog("wireless type-130 tunnel data stream accepted")
        val channel = try {
            Iap2Session.openTunnel(
                stream,
                traceContext = "wireless-tunnel",
                onTrace = ::debugLog,
                onArtwork = ::onArtworkTransfer,
                traceVerboseFrames = { sessionListener.wantsTrace },
            )
        } catch (error: Throwable) {
            debugLog("Could not open the tunneled iAP2 link", error)
            return false
        }
        val previousTunnel: Iap2Session?
        val generation: Int
        val tunnelGen: Int
        val accepted = synchronized(wirelessResourceLock) {
            if (closed || config.transport != CarPlayTransport.WIRELESS) {
                previousTunnel = null
                generation = 0
                tunnelGen = 0
                false
            } else {
                previousTunnel = wirelessTunnelChannel
                wirelessTunnelChannel = channel
                tunnelGen = wirelessTunnelGeneration.incrementAndGet()
                generation = wirelessGeneration.get()
                true
            }
        }
        if (!accepted) {
            closeBestEffort("tunneled iAP2 link") { channel.close() }
            return false
        }
        if (previousTunnel != null && previousTunnel !== channel) {
            closeBestEffort("replaced tunneled iAP2 link") { previousTunnel.close() }
        }
        debugLog(
            "wireless iAP2 runtime tunnel control starting " +
                "location=${identification.locationInformationEnabled} " +
                "vehicleStatus=${identification.vehicleStatusEnabled}",
        )
        return try {
            tunnelExecutor.execute {
                try {
                    if (closed || generation != wirelessGeneration.get() || tunnelGen != wirelessTunnelGeneration.get()) {
                        return@execute
                    }
                    val result = Iap2WirelessControlClient(
                        session = channel,
                        mfi = Iap2MfiAuthenticationClient(mfi),
                    ).run(
                        identification = identification,
                        endpoint = endpoint,
                        timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                        locationProvider = locationProvider,
                        vehicleStatusProvider = vehicleStatusProvider,
                        onReady = {
                            if (!closed && generation == wirelessGeneration.get() && tunnelGen == wirelessTunnelGeneration.get()) {
                                onWirelessTunnelReady(generation)
                            }
                        },
                        onIncoming = ::onRouteFrame,
                        onProgress = { message -> debugLog("iAP tunnel $message") },
                        shouldStopLocationOnExit = {
                            !closed && generation == wirelessGeneration.get() && tunnelGen == wirelessTunnelGeneration.get()
                        },
                        requireStartSession = false,
                    )
                    if (closed || generation != wirelessGeneration.get() || tunnelGen != wirelessTunnelGeneration.get()) {
                        return@execute
                    }
                    when (result.terminal) {
                        Iap2WirelessControlTerminal.TIMED_OUT ->
                            onStatus(CarPlayStatus.ControlEnded, generation)
                        Iap2WirelessControlTerminal.CHANNEL_CLOSED -> {
                            fail(IOException("Wireless iAP2 tunnel closed"), generation)
                            scheduleWirelessTunnelCleanup(generation)
                        }
                    }
                } catch (error: Throwable) {
                    if (!closed && generation == wirelessGeneration.get() && tunnelGen == wirelessTunnelGeneration.get()) {
                        debugLog("tunneled iAP2 control failed", error)
                        fail(error, generation)
                        scheduleWirelessTunnelCleanup(generation)
                    }
                } finally {
                    synchronized(wirelessResourceLock) {
                        if (wirelessTunnelChannel === channel) wirelessTunnelChannel = null
                    }
                    closeBestEffort("tunneled iAP2 link") { channel.close() }
                }
            }
            true
        } catch (error: Throwable) {
            synchronized(wirelessResourceLock) {
                if (wirelessTunnelChannel === channel) wirelessTunnelChannel = null
            }
            closeBestEffort("tunneled iAP2 link") { channel.close() }
            debugLog("iAP2 tunnel executor rejected the link", error)
            false
        }
    }

    private fun scheduleWirelessTunnelCleanup(generation: Int) {
        Thread(
            {
                if (!closed && generation == wirelessGeneration.get()) {
                    closeWirelessStack(generation = generation)
                }
            },
            "xcertplay-wireless-tunnel-cleanup",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun wirelessSessionListener(generation: Int, watchdog: FirstTcpWatchdog): AirPlaySessionListener =
        object : AirPlaySessionListener by sessionListener {
            private var reportedFrameSession: AirPlaySession? = null

            override fun onTcpAccepted(event: AirPlayTcpAccepted) {
                if (isStaleWirelessRun(generation)) return
                if (watchdog.accepted(event)) wirelessDiagnostics?.connectionAccepted()
            }

            override fun onTransportError(message: String) {
                if (isStaleWirelessRun(generation)) return
                watchdog.terminate()
                if (willRecoverWirelessAutomatically()) {
                    wirelessTimings.finishFailure(
                        generation = generation,
                        outcome = WirelessBringupTimings.Outcome.AUTO_RECONNECT,
                        reason = "transport_error",
                    )?.let(::emitWirelessTimingSummary)
                    debugLog("wireless transport error triggering single automatic recovery: $message")
                    restartWireless(manual = false)
                    return
                }
                wirelessFailureReported.set(true)
                wirelessTimings.finishFailure(
                    generation = generation,
                    outcome = WirelessBringupTimings.Outcome.FAILED,
                    reason = "transport_error",
                )?.let(::emitWirelessTimingSummary)
                sessionListener.onTransportError(message)
                Thread(
                    { closeWirelessStack(generation = generation) },
                    "diplay-transport-error-cleanup",
                ).apply {
                    isDaemon = true
                    start()
                }
            }

            override fun onSessionActive(session: AirPlaySession) {
                if (isStaleWirelessRun(generation) || !watchdog.sessionEstablished()) return
                wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.AIRPLAY_ACTIVE)
                wirelessTimings.markInFlight(generation, WirelessBringupTimings.Stage.WIRELESS_ACTIVE)
                wirelessDiagnostics?.let {
                    it.sessionActive()
                    it.close()
                }
                wirelessConnectionProof.activate(generation, session)
                // Keep wirelessActiveReported false until maybeCompleteWirelessHandoff() closes
                // the Bluetooth bootstrap after the tunneled iAP2 channel is ready.
                sessionListener.onSessionActive(session)
            }

            override fun onSessionEnded(session: AirPlaySession) {
                if (isStaleWirelessRun(generation)) return
                val wasProvenActive = wirelessActiveReported.get()
                wirelessConnectionProof.end(generation, session)
                sessionListener.onSessionEnded(session)
                if (willRecoverWirelessAutomatically()) {
                    wirelessTimings.finishFailure(
                        generation = generation,
                        outcome = WirelessBringupTimings.Outcome.AUTO_RECONNECT,
                        reason = "session_ended",
                    )?.let(::emitWirelessTimingSummary)
                    restartWireless(
                        manual = false,
                        preferReuseHotspot = wasProvenActive && config.wirelessHotspotMode == WirelessHotspotMode.WIFI_P2P,
                    )
                }
            }

            override fun onVideoFrameRendered(session: AirPlaySession) {
                if (isStaleWirelessRun(generation) || activeSession !== session) return
                if (!watchdog.sessionEstablished()) return
                wirelessConnectionProof.rendered(generation, session)
                val firstFrame = synchronized(this) {
                    if (reportedFrameSession === session) false else {
                        reportedFrameSession = session
                        true
                    }
                }
                if (firstFrame) {
                    wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.VIDEO_FIRST_FRAME)
                        ?.let(::emitWirelessTimingSummary)
                    uiListener?.onVideoFrameRendered(session)
                }
            }

            override fun onDebugLog(message: String) {
                if (isStaleWirelessRun(generation)) return
                sessionListener.onDebugLog(message)
            }

            // Passed on explicitly: without these the car's video player never opened over Wi-Fi.
            override fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) =
                sessionListener.onRemoteControlMessage(session, streamId, message)

            override fun onVideoPlaybackUiRequested(session: AirPlaySession) =
                sessionListener.onVideoPlaybackUiRequested(session)

            override fun onVideoPlaybackNegotiated(session: AirPlaySession, negotiated: Boolean) {
                if (isStaleWirelessRun(generation)) return
                sessionListener.onVideoPlaybackNegotiated(session, negotiated)
            }
        }

    private fun onWirelessTunnelReady(generation: Int) {
        synchronized(wirelessResourceLock) {
            if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get() ||
                wirelessFailureReported.get()) return
            wirelessTunnelReady.set(true)
        }
        wirelessConnectionProof.authenticated(generation)
        debugLog("wireless iAP2 tunnel ready; handoffRequested=${wirelessHandoffRequested.get()}")
        maybeCompleteWirelessHandoff()
    }

    /** One owner releases Bluetooth, including when a rendered-video fallback gains a tunnel later. */
    private fun maybeCompleteWirelessHandoff() {
        val generation = synchronized(wirelessResourceLock) {
            if (closed || phase != Phase.WIRELESS || wirelessFailureReported.get() ||
                !wirelessHandoffRequested.get() || !wirelessTunnelReady.get()) return
            val firstHandoff = wirelessActiveReported.compareAndSet(false, true)
            val promotesFallback = wirelessHandoffFellBack.compareAndSet(true, false)
            if (!firstHandoff && !promotesFallback) return
            wirelessGeneration.get()
        }
        Thread(
            {
                val completedSummary: WirelessBringupTimings.Snapshot?
                val shouldNotifyActive: Boolean
                synchronized(wirelessResourceLock) {
                    // A queued completion must not close a replacement generation's bootstrap.
                    if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get() ||
                        wirelessFailureReported.get() || !wirelessTunnelReady.get()) {
                        return@Thread
                    }
                    debugLog("wireless handoff ready; closing Bluetooth bootstrap transport")
                    closeBluetoothBootstrapTransport()
                    // The session is proven: refund the budget before the status can trigger actions.
                    resetWirelessRestartBudget()
                    completedSummary = wirelessTimings.finishActive(generation, fallback = false)
                    shouldNotifyActive = true
                }
                completedSummary?.let(::emitWirelessTimingSummary)
                if (shouldNotifyActive) {
                    onStatus(CarPlayStatus.WirelessActive, generation)
                }
            },
            "xcertplay-wireless-handoff",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun keepBluetoothControlAlive(generation: Int): Boolean = synchronized(wirelessResourceLock) {
        !closed && phase == Phase.WIRELESS && generation == wirelessGeneration.get() &&
            !wirelessFailureReported.get() && activeSession != null &&
            wirelessConnectionProof.hasRenderedFrame(generation)
    }

    private fun armWirelessHandoffWatchdog(generation: Int) {
        mainHandler.postDelayed(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get() ||
                    !wirelessHandoffRequested.get() ||
                    wirelessActiveReported.get()
                ) {
                    return@postDelayed
                }
                debugLog("wireless handoff timed out waiting for tunnel iAP2 readiness")
                Thread(
                    { handleWirelessHandoffTimeout(generation) },
                    "xcertplay-wireless-handoff-timeout",
                ).apply {
                    isDaemon = true
                    start()
                }
            },
            WIRELESS_HANDOFF_TIMEOUT_MILLIS,
        )
    }

    private fun handleWirelessHandoffTimeout(generation: Int) {
        var fallbackSummary: WirelessBringupTimings.Snapshot? = null
        var notifyFallback = false
        var failTimeout = false
        synchronized(wirelessResourceLock) {
            if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get() || wirelessFailureReported.get() ||
                !wirelessHandoffRequested.get() || wirelessActiveReported.get() || wirelessTunnelReady.get()) {
                return
            }
            // Session establishment alone also occurs on black-screen failures. Only a rendered
            // frame proves that projection is usable when the optional tunneled control is absent.
            if (activeSession != null && wirelessConnectionProof.hasRenderedFrame(generation)) {
                if (!wirelessActiveReported.compareAndSet(false, true)) return
                wirelessHandoffFellBack.set(true)
                // The Bluetooth link is the only iAP2 channel here. Closing it would stop NowPlaying,
                // route guidance and call updates for the rest of the session, so keep it until the
                // tunnel really takes over (see maybeCompleteWirelessHandoff).
                debugLog("wireless handoff fallback after rendered video; tunnel iAP2 unavailable; " +
                    "preserving AirPlay and keeping the Bluetooth bootstrap for iAP2 control")
                resetWirelessRestartBudget()
                fallbackSummary = wirelessTimings.finishActive(generation, fallback = true, reason = "handoff_fallback")
                notifyFallback = true
            } else {
                closeWirelessStack(generation = generation)
                failTimeout = true
            }
        }
        fallbackSummary?.let(::emitWirelessTimingSummary)
        if (notifyFallback) {
            onStatus(CarPlayStatus.WirelessActiveFallback, generation)
        } else if (failTimeout) {
            fail(IOException("Wireless CarPlay handoff timed out waiting for tunnel iAP2"), generation)
        }
    }


    /** The user's grace period before Bluetooth is suspended: 5–30 s, 10 s by default. */
    private fun btSuspendDelayMs(prefs: android.content.SharedPreferences): Long =
        when (prefs.getInt("bt_suspend_delay_seconds", 10)) {
            5 -> 5_000L
            15 -> 15_000L
            30 -> 30_000L
            else -> 10_000L
        }

    private fun closeBluetoothBootstrapTransport() {
        val activeCsm = csm
        csm = null
        if (activeCsm != null) closeBestEffort("wireless CSM") { activeCsm.close() }

        val activeStream = bluetoothStream
        bluetoothStream = null
        if (activeStream != null) closeBestEffort("wireless RFCOMM stream") { activeStream.close() }

        val activeSocket = bluetoothSocket
        bluetoothSocket = null
        if (activeSocket != null) closeBestEffort("wireless Bluetooth socket") { activeSocket.close() }

        directBluetooth?.let { closeBestEffort("direct Bluetooth bootstrap") { it.releaseBootstrap() } }
    }

    private fun startIphone() {
        wiredRestartInProgress.set(false)
        wiredFailureReported.set(false)
        diagnosticRun.incrementAndGet()
        availabilityPollGeneration.incrementAndGet()
        permissionPollGeneration.incrementAndGet()
        usbAdbGrantAttempts.clear()
        pendingUsbAdbGrants.clear()
        activePermissionDeviceKey = null
        phase = Phase.IPHONE
        reenumerationAttempts = 0
        iphoneWaitStartedAt = null
        onStatus(CarPlayStatus.DiscoveringIphone)
        checkIphoneAvailability()
    }

    private fun checkIphoneAvailability() {
        if (closed || phase != Phase.IPHONE) return
        val device = iphoneHost.discover().firstOrNull()
        if (device == null) {
            reportIphoneMissing()
            val now = SystemClock.elapsedRealtime()
            val waitStarted = iphoneWaitStartedAt ?: now.also { iphoneWaitStartedAt = it }
            onStatus(
                if (now - waitStarted < IPHONE_NOT_LISTED_AFTER_MILLIS) CarPlayStatus.WaitingForIphone
                else CarPlayStatus.IphoneNotListed(iphoneHost.listsNonHubDevice()),
            )
            scheduleAvailabilityPoll(Phase.IPHONE, ::checkIphoneAvailability)
        } else {
            lastIphoneListing = null
            debugLog(
                "wired iPhone discovered vid=0x${device.vendorId.toString(16)} " +
                    "pid=0x${device.productId.toString(16)}",
            )
            availabilityPollGeneration.incrementAndGet()
            requestIphonePermission(device)
        }
    }

    // "iPhone USB device not present" said only that no Apple device was listed. What Android does list shows
    // whether it sees anything on the head unit's port, a USB stick for example, or nothing at all (#763).
    // Each poll reports only a change.
    private fun reportIphoneMissing() {
        val listed = runCatching { iphoneHost.listedDevices().joinToString(", ") }.getOrElse { "unavailable" }
        if (listed == lastIphoneListing) return
        lastIphoneListing = listed
        debugLog("wired iPhone not listed by Android; USB devices=[$listed]")
    }

    private fun requestIphonePermission(device: UsbDevice) {
        mainHandler.post { doRequestIphonePermission(device) }
    }

    private fun doRequestIphonePermission(device: UsbDevice, allowAdbFallback: Boolean = true) {
        if (closed || (phase != Phase.IPHONE && phase != Phase.REENUMERATION)) return
        val key = usbAdbGrantKey(device)
        if (key in pendingUsbAdbGrants || key == activePermissionDeviceKey) return
        activePermissionDeviceKey = key
        try {
            when (val request = iphoneHost.requestPermission(device, allowAdbFallback)) {
                is IphoneUsbHost.PermissionRequest.AlreadyGranted -> {
                    debugLog("wired iPhone USB permission already granted")
                    permissionGrant.set(false)
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(request.device))
                }
                is IphoneUsbHost.PermissionRequest.Requested -> {
                    debugLog(
                        "wired iPhone USB permission requested " +
                            "afterMissingUiAdbFailure=${request.afterMissingUiAdbFailure}",
                    )
                    permissionGrant.set(false)
                    onStatus(CarPlayStatus.RequestingIphonePermission)
                    pollIphonePermission(device, request.afterMissingUiAdbFailure)
                }
                is IphoneUsbHost.PermissionRequest.AdbRequired -> {
                    debugLog("wired iPhone USB permission route=ADB; system permission UI unavailable")
                    permissionGrant.set(false)
                    permissionPollGeneration.incrementAndGet()
                    onStatus(CarPlayStatus.RequestingIphonePermission)
                    attemptIphoneUsbAdbGrant(request.device)
                }
            }
        } catch (error: Throwable) {
            activePermissionDeviceKey = null
            fail(error)
        }
    }

    private fun usbAdbGrantKey(device: UsbDevice): String =
        "$phase:$reenumerationAttempts:${device.deviceName}:${device.deviceId}"

    private fun attemptIphoneUsbAdbGrant(device: UsbDevice) {
        val key = usbAdbGrantKey(device)
        if (!usbAdbGrantAttempts.add(key)) {
            if (activePermissionDeviceKey == key) activePermissionDeviceKey = null
            doRequestIphonePermission(device, allowAdbFallback = false)
            return
        }
        pendingUsbAdbGrants.add(key)
        val grantPhase = phase
        val grantGeneration = permissionPollGeneration.get()
        connectionDiagnostic(
            "USB permission ADB grant starting phase=$phase reenumerationAttempts=$reenumerationAttempts",
        )
        executor.execute {
            val result = runCatching { IphoneUsbAdbGrant.grant(appContext, device) }
                .getOrElse { IphoneUsbAdbGrant.Result(IphoneUsbAdbGrant.Code.ERROR) }
            connectionDiagnostic(
                "USB permission ADB grant result=${result.code} attached=${result.attached} " +
                    "granted=${result.granted}",
            )
            mainHandler.post {
                if (closed || phase != grantPhase || permissionPollGeneration.get() != grantGeneration) return@post
                // A stale grant must not clear the same key owned by a newer reconnect generation.
                pendingUsbAdbGrants.remove(key)
                if (requireUsbManager().hasPermission(device)) {
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(device))
                } else {
                    if (activePermissionDeviceKey == key) activePermissionDeviceKey = null
                    doRequestIphonePermission(device, allowAdbFallback = false)
                }
            }
        }
    }

    private fun onIphonePermission(result: IphoneUsbHost.PermissionResult) {
        activePermissionDeviceKey = null
        when (result) {
            is IphoneUsbHost.PermissionResult.Granted -> {
                // The system broadcast and the polling fallback can both observe the grant.
                if (!permissionGrant.compareAndSet(false, true)) return
                debugLog("wired iPhone USB permission granted")
                permissionPollGeneration.incrementAndGet()
                when (phase) {
                    Phase.REENUMERATION, Phase.IPHONE -> {
                        val configuration = iphoneHost.readCarPlayConfiguration(result.device)
                        val carPlayMode = configuration?.carPlayMode == true
                        val sessionAlreadyStarted = WiredSessionMemory.startedOn(result.device.deviceName)
                        val action = WiredConfigurationAction.choose(
                            found = configuration != null,
                            carPlayMode = carPlayMode,
                            transitionsTried = reenumerationAttempts,
                            maximumTransitions = MAXIMUM_REENUMERATION_ATTEMPTS,
                            sessionAlreadyStarted = sessionAlreadyStarted,
                        )
                        connectionDiagnostic(
                            "USB configuration ready=${configuration != null} " +
                                "configurationId=${configuration?.id ?: "none"} " +
                                "reenumerationAttempts=$reenumerationAttempts " +
                                (if (sessionAlreadyStarted && carPlayMode) "previousSessionOnThisEnumeration=true " else "") +
                                "action=${action.diagnostic}",
                        )
                        when (action) {
                            WiredConfigurationAction.USE,
                            WiredConfigurationAction.USE_WITHOUT_APPLE_ETHERNET -> openDataPaths(result.device)
                            WiredConfigurationAction.REQUEST_TRANSITION -> beginReenumeration(
                                result.device,
                                WiredConfigurationAction.fallbackAfterRejection(
                                    configuration != null, carPlayMode, sessionAlreadyStarted),
                            )
                            WiredConfigurationAction.REJECT -> fail(
                                IphoneUsbException.Protocol(
                                    "iPhone did not expose a complete CarPlay USB configuration",
                                ),
                            )
                        }
                    }
                    else -> Unit
                }
            }
            is IphoneUsbHost.PermissionResult.Denied -> {
                permissionGrant.set(true)
                onStatus(CarPlayStatus.Failed("iPhone USB permission was denied"))
            }
        }
    }

    /** Some Android builds grant the dialog without delivering the permission broadcast. */
    private fun pollIphonePermission(device: UsbDevice, afterMissingUiAdbFailure: Boolean = false) {
        val generation = permissionPollGeneration.incrementAndGet()
        // A custom OEM permission page may still be visible even when the standard AOSP component
        // is absent. Preserve the full user-response window after the ADB fallback fails.
        val deadlineNanos = System.nanoTime() + PERMISSION_POLL_TIMEOUT_MILLIS * 1_000_000L
        val check = object : Runnable {
            override fun run() {
                if (closed || generation != permissionPollGeneration.get()) return
                if (requireUsbManager().hasPermission(device)) {
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(device))
                    return
                }
                if (System.nanoTime() >= deadlineNanos) {
                    activePermissionDeviceKey = null
                    if (permissionGrant.compareAndSet(false, true)) {
                        onStatus(
                            CarPlayStatus.Failed(
                                if (afterMissingUiAdbFailure) {
                                    "The head unit's standard USB authorization page is unavailable, and neither " +
                                        "approved ADB nor its system permission request granted iPhone access"
                                } else {
                                    "iPhone USB permission was not granted; tap Reconnect iPhone to retry"
                                },
                            ),
                        )
                    }
                    return
                }
                mainHandler.postDelayed(this, PERMISSION_POLL_INTERVAL_MILLIS)
            }
        }
        mainHandler.postDelayed(check, PERMISSION_POLL_INTERVAL_MILLIS)
    }

    /** [fallbackAfterRejection]: the iPhone already offers USBMUX and NCM, so try that if it refuses. */
    private fun beginReenumeration(device: UsbDevice, fallbackAfterRejection: Boolean = false) {
        phase = Phase.REENUMERATION
        reenumerationAttempts += 1
        connectionDiagnostic("USB transition requested count=$reenumerationAttempts")
        onStatus(CarPlayStatus.SelectingConfiguration)
        iphoneHost.requestCarPlayReenumerationAsync(device, executor) { transition ->
            when (transition) {
                IphoneUsbHost.TransitionResult.ReenumerationRequested -> {
                    onStatus(CarPlayStatus.WaitingForReenumeration)
                    mainHandler.post { watchReenumeration(device) }
                }
                is IphoneUsbHost.TransitionResult.Failed -> if (fallbackAfterRejection) {
                    connectionDiagnostic(
                        "USB transition rejected; using the configuration the iPhone offers " +
                            "error=${transition.error.message}",
                    )
                    mainHandler.post {
                        if (!closed && phase == Phase.REENUMERATION) openDataPaths(device)
                    }
                } else {
                    fail(transition.error)
                }
            }
        }
    }

    /**
     * Only a USB attach ended the wait for the iPhone to come back in CarPlay mode, and an iPhone that ignores
     * the request never attaches again: after Save and reconnect an iPhone still in the mode of the ended
     * session left wired CarPlay waiting for minutes (#335). Without an attach the iPhone is looked at again,
     * which uses the mode it already offers, as before the request.
     */
    private fun watchReenumeration(device: UsbDevice) {
        val attempt = reenumerationAttempts
        val generation = availabilityPollGeneration.get()
        mainHandler.postDelayed({
            if (closed || phase != Phase.REENUMERATION || attempt != reenumerationAttempts ||
                generation != availabilityPollGeneration.get()) return@postDelayed
            // An iPhone that left the bus is still re-enumerating: its attach ends the wait.
            val listed = iphoneHost.discover().firstOrNull { it.deviceName == device.deviceName } ?: return@postDelayed
            connectionDiagnostic(
                "USB transition unanswered after ${REENUMERATION_WAIT_MILLIS}ms count=$attempt; checking the iPhone again",
            )
            requestIphonePermission(listed)
        }, REENUMERATION_WAIT_MILLIS)
    }

    private fun onIphoneAttached(device: UsbDevice) {
        when (phase) {
            Phase.REENUMERATION, Phase.IPHONE -> {
                availabilityPollGeneration.incrementAndGet()
                requestIphonePermission(device)
            }
            else -> Unit
        }
    }

    private fun scheduleAvailabilityPoll(phase: Phase, check: () -> Unit) {
        val generation = availabilityPollGeneration.get()
        mainHandler.postDelayed(
            {
                if (
                    !closed &&
                    this.phase == phase &&
                    generation == availabilityPollGeneration.get()
                ) {
                    check()
                }
            },
            DEVICE_AVAILABILITY_POLL_INTERVAL_MILLIS,
        )
    }

    private fun openDataPaths(device: UsbDevice) {
        phase = Phase.DATAPATHS
        wiredDeviceName = device.deviceName
        val openGen = wiredGeneration.get()
        debugLog("wired opening iPhone USB data paths")
        onStatus(CarPlayStatus.SelectingConfiguration)
        onStatus(CarPlayStatus.OpeningDataPaths)
        iphoneHost.openIap2UsbSessionAsync(device, executor) { result ->
            when (result) {
                is IphoneUsbHost.Iap2SessionResult.Connected -> {
                    if (closed || wiredRestartInProgress.get() || openGen != wiredGeneration.get()) {
                        result.session.close()
                        return@openIap2UsbSessionAsync
                    }
                    try {
                        val ncm = openNcm(device)
                        runStack(result.session, ncm)
                    } catch (error: Throwable) {
                        result.session.close()
                        fail(error)
                    }
                }
                is IphoneUsbHost.Iap2SessionResult.Failed -> {
                    if (!closed && !wiredRestartInProgress.get() && openGen == wiredGeneration.get()) fail(result.error)
                }
            }
        }
    }

    private fun openNcm(device: UsbDevice): NcmUsbBridge {
        if (Build.VERSION.SDK_INT < 21) return openNcmApi19(device)
        val configuration = IphoneCarPlayConfiguration.find(device)
            ?: throw IphoneUsbException.Protocol(
                "iPhone exposes no CarPlay configuration for NCM",
            )
        val function = NcmFunctionDiscovery.find(configuration)
            ?: throw IphoneUsbException.Protocol("iPhone configuration does not expose an NCM function")
        debugLog(
            "ncm config=${configuration.id} control=${function.control.id}/${IphoneCarPlayConfiguration.alternateSetting(function.control)}" +
                " data=${function.data.id}/${IphoneCarPlayConfiguration.alternateSetting(function.data)}" +
                " status=${function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"}" +
                " in=0x${function.bulkIn.address.toString(16)} out=0x${function.bulkOut.address.toString(16)}",
        )
        val connection = requireUsbManager().openDevice(device)
            ?: throw IphoneUsbException.DeviceUnavailable("Could not open the iPhone NCM connection")
        return NcmUsbBridge.open(connection, function, onDiagnostic = ::connectionDiagnostic)
    }

    /**
     * API 19: the raw descriptors come from the open connection, and the bridge selects the NCM
     * data alternate setting through the USBDEVFS_SETINTERFACE ioctl when the active setting
     * exposes no bulk endpoints.
     */
    private fun openNcmApi19(device: UsbDevice): NcmUsbBridge {
        val connection = requireUsbManager().openDevice(device)
            ?: throw IphoneUsbException.DeviceUnavailable("Could not open the iPhone NCM connection")
        val function = try {
            NcmFunctionDiscovery.findApi19(device) { connection.rawDescriptors }
        } catch (error: Throwable) {
            connection.close()
            throw error
        }
        if (function == null) {
            connection.close()
            throw IphoneUsbException.Protocol("iPhone configuration does not expose an NCM function")
        }
        debugLog(
            "ncm control=${function.control.id} data=${function.data.id}" +
                " alternateSwitch=${function.requiresDataAlternateSwitch}" +
                " status=${function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"}" +
                " in=0x${function.bulkIn.address.toString(16)} out=0x${function.bulkOut.address.toString(16)}",
        )
        return NcmUsbBridge.open(connection, function, onDiagnostic = ::connectionDiagnostic)
    }

    private fun runStack(usbSession: Iap2UsbSession, ncm: NcmUsbBridge) {
        val workerFinished = CountDownLatch(1)
        wiredWorkerFinished = workerFinished
        phase = Phase.CONTROL
        var ncmOwnedLocally = true
        var localMux: Iap2UsbMuxHost? = null
        var localCsm: Iap2Session? = null
        try {
            if (closed) return
            val mux = Iap2UsbMuxHost.open(usbSession, onDiagnostic = ::connectionDiagnostic)
            localMux = mux
            if (closed) {
                closeBestEffort("wired USBMUX host") { mux.close() }
                return
            }
            this.mux = mux
            debugLog("wired USBMUX host opened")
            onStatus(CarPlayStatus.Pairing)
            val pairingClient = LockdownPairingClient(mux)
            val savedPairRecord = loadPairRecord()
            var pairRecord = savedPairRecord ?: pairNewRecord(pairingClient)
            debugLog(
                if (savedPairRecord != null) {
                    "wired using saved Lockdown pair record"
                } else {
                    "wired created a new Lockdown pair record"
                },
            )
            onStatus(CarPlayStatus.ConnectingControl)
            val carKitClient = LockdownCarKitClient(mux)
            val carkit = try {
                carKitClient.open(pairRecord, config.label)
            } catch (error: Throwable) {
                val rejection = rejectedPairRecordError(error)
                if (savedPairRecord == null || rejection == null) throw error
                debugLog("saved Lockdown pair record rejected by Lockdown error=$rejection; clearing and pairing again")
                clearPairRecord()
                pairRecord = pairNewRecord(pairingClient)
                carKitClient.open(pairRecord, config.label)
            }
            debugLog("wired com.apple.carkit.service stream opened")
            val tracedCarkit = object : com.shilapi.xcertplay.transport.BlockingDuplexByteStream {
                private val io = ConnectionIoDiagnostics(::connectionDiagnostic)
                override fun send(data: ByteArray) {
                    val started = System.nanoTime()
                    var result = ConnectionIoDiagnostics.Result.FAILED
                    try {
                        carkit.send(data)
                        result = ConnectionIoDiagnostics.Result.COMPLETED
                    } finally {
                        io.record(ConnectionIoDiagnostics.Operation.WRITE, result, elapsedMillis(started))
                    }
                }
                override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                    val started = System.nanoTime()
                    var result = ConnectionIoDiagnostics.Result.FAILED
                    try {
                        return carkit.recv(maxBytes, timeoutMillis).also { bytes ->
                            result = when {
                                bytes == null -> ConnectionIoDiagnostics.Result.TIMED_OUT
                                bytes.isEmpty() -> ConnectionIoDiagnostics.Result.ENDED
                                else -> ConnectionIoDiagnostics.Result.COMPLETED
                            }
                        }
                    } finally {
                        io.record(ConnectionIoDiagnostics.Operation.READ, result, elapsedMillis(started))
                    }
                }
                override fun close() {
                    try { carkit.close() } finally { io.finish() }
                }
            }
            val csm = Iap2Session.open(
                tracedCarkit,
                traceContext = "wired",
                onTrace = ::debugLog,
                onArtwork = ::onArtworkTransfer,
                traceVerboseFrames = { sessionListener.wantsTrace },
            )
            localCsm = csm
            if (closed) {
                closeBestEffort("wired iAP2 CSM") { csm.close() }
                return
            }
            this.csm = csm
            debugLog("wired iAP2 CSM channel opened")

            val ncmHostMac = ncm.hostMac ?: config.hostMac
            debugLog("ncm using hostMac=${ncmHostMac.macString()}")
            wiredSessionActive = false
            wiredStartSentAtNanos = null
            fun startAgain(): Iap2WiredControlClient.StartAgain {
                val opened = ncm.linkOpenedAtNanos
                val port = vpnService?.boundPort() ?: airPlayConfig.port
                return WiredStartAgain.decide(
                    nowNanos = System.nanoTime(),
                    startSentAtNanos = wiredStartSentAtNanos ?: System.nanoTime(),
                    linkOpenedAtNanos = opened,
                    sessionActive = wiredSessionActive,
                    connectionAttemptSinceLinkOpened =
                        opened != null && ncm.connectionAttemptSince(port, opened),
                )
            }
            lateinit var startWatchdog: WiredStartWatchdog
            startWatchdog = WiredStartWatchdog(
                schedule = { delay, action ->
                    val future = runCatching {
                        startupTimer.schedule({ action() }, delay, TimeUnit.MILLISECONDS)
                    }.getOrNull()
                    val cancel: () -> Unit = { future?.cancel(false); Unit }
                    cancel
                },
                onTimeout = {
                    if (!closed && wiredStartWatchdog === startWatchdog) {
                        val port = vpnService?.boundPort() ?: airPlayConfig.port
                        val waitedSeconds = wiredStartSentAtNanos?.let {
                            TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - it)
                        }
                        debugLog(
                            "wired start: no AirPlay session $waitedSeconds s " +
                                "after carplay-start-session; NCM ${ncm.trafficSummary(port)}",
                        )
                        fail(IphoneUsbException.TimedOut("The iPhone did not open CarPlay over USB in time"))
                    }
                },
                secondRequestCanStillGoOut = { startAgain() != Iap2WiredControlClient.StartAgain.DONE },
                onHold = {
                    val port = vpnService?.boundPort() ?: airPlayConfig.port
                    debugLog(
                        "wired start: no AirPlay session ${WiredStartWatchdog.TIMEOUT_MILLIS / 1000} s " +
                            "after carplay-start-session; holding the limit until " +
                            "${WiredStartWatchdog.HELD_TIMEOUT_MILLIS / 1000} s for the second request; " +
                            "NCM ${ncm.trafficSummary(port)}",
                    )
                },
            )
            wiredStartWatchdog = startWatchdog
            if (!attachVpn(ncm, ncmHostMac)) {
                throw IphoneUsbException.DeviceUnavailable("Could not attach the NCM/VPN AirPlay transport")
            }
            ncmOwnedLocally = false
            debugLog("wired NCM/VPN AirPlay transport attached")
            if (closed) {
                vpnService?.detach()
                return
            }

            val mfi = mfiSession?.client
                ?: throw IphoneUsbException.DeviceUnavailable("MFi coprocessor client is unavailable")
            val endpoint = Iap2WiredCarPlayEndpoint(
                ipv6Addresses = listOf(config.linkLocal),
                airPlayPort = vpnService?.boundPort() ?: airPlayConfig.port,
                publicKey = identity.publicKeyHex,
                sourceVersion = airPlayConfig.sourceVersion,
                deviceIdentifier = ncmHostMac.macString(),
            )
            onStatus(CarPlayStatus.RunningControl)
            debugLog(
                "wired iAP2 runtime control starting " +
                    "location=${config.identification.locationInformationEnabled} " +
                    "vehicleStatus=${config.identification.vehicleStatusEnabled}",
            )
            val result = Iap2WiredControlClient(csm, Iap2MfiAuthenticationClient(mfi)).run(
                identification = config.identification,
                endpoint = endpoint,
                availableCurrentMilliAmps = config.availableCurrentMilliAmps,
                timeoutMillis = controlLoopTimeoutMillis(),
                locationProvider = locationProvider,
                vehicleStatusProvider = vehicleStatusProvider,
                onIncoming = ::onRouteFrame,
                onProgress = { message ->
                    if (message == Iap2WiredControlClient.START_SESSION_AGAIN_PROGRESS) {
                        startWatchdog.startSessionSentAgain()
                    } else if (message.startsWith(START_SESSION_PROGRESS)) {
                        if (wiredStartSentAtNanos == null) wiredStartSentAtNanos = System.nanoTime()
                        wiredDeviceName?.let(WiredSessionMemory::started)
                        startWatchdog.startSessionSent()
                    }
                    debugLog("wired $message")
                },
                startSessionAgain = ::startAgain,
            )
            if (!wiredFailureReported.get()) {
                when (result.terminal) {
                    Iap2WiredControlTerminal.TIMED_OUT -> onStatus(CarPlayStatus.ControlEnded)
                    Iap2WiredControlTerminal.CHANNEL_CLOSED ->
                        fail(IOException("CarPlay control channel closed"))
                }
            }
        } catch (error: Throwable) {
            debugLog("wired bring-up failed", error)
            if (!ncmOwnedLocally) vpnService?.detach()
            fail(error)
        } finally {
            wiredStartWatchdog?.terminate()
            if (closed || this.csm !== localCsm) {
                localCsm?.let { closeBestEffort("wired iAP2 CSM") { it.close() } }
            }
            if (closed || this.mux !== localMux) {
                localMux?.let { closeBestEffort("wired USBMUX host") { it.close() } }
            }
            closeBestEffort("wired USB session") { usbSession.close() }
            if (ncmOwnedLocally) ncm.close()
            workerFinished.countDown()
        }
    }

    private fun pairNewRecord(client: LockdownPairingClient): LockdownPairRecord =
        client.pair(
            label = config.label,
            hostId = hostId,
            systemBuid = systemBuid,
            totalTimeoutMillis = PAIR_TIMEOUT_MILLIS,
            isCancelled = { closed },
        ).pairRecord.also(savePairRecord)

    private fun rejectedPairRecordError(error: Throwable): String? {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message.orEmpty()
            if (message.contains("InvalidPairRecord", ignoreCase = true)) return "InvalidPairRecord"
            if (message.contains("InvalidHostID", ignoreCase = true)) return "InvalidHostID"
            cause = cause.cause
        }
        return null
    }

    private fun isBluetoothHandoffCommand(type: String): Boolean =
        type.equals("disableBluetooth", ignoreCase = true) ||
            type.equals("disable-bluetooth", ignoreCase = true)

    private fun startWirelessHotspot(generation: Int): WirelessHotspotInfo =
        startWirelessHotspot(generation) { isStaleWirelessRun(generation) }

    private fun startWirelessHotspot(
        generation: Int,
        isCancelled: () -> Boolean,
    ): WirelessHotspotInfo {
        val readyDeadline = System.nanoTime() + WirelessStartupPolicy.HOTSPOT_READY_MILLIS * 1_000_000
        val hotspotMode = config.wirelessHotspotMode
        if (com.shilapi.xcertplay.network.CarHotspotSettings.shouldEnable(
                appContext, config.transport == CarPlayTransport.WIRELESS, hotspotMode,
            )
        ) {
            val result = com.shilapi.xcertplay.network.CarHotspotTethering.enable(
                appContext,
                isCancelled = { isCancelled() ||
                    !com.shilapi.xcertplay.network.CarHotspotSettings.enabled(appContext) },
                timeoutMillis = ((readyDeadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1),
                log = { debugLog("generation=$generation atNs=${System.nanoTime()} $it; awaiting hotspot interface") },
            )
            val manualFallback = result == com.shilapi.xcertplay.network.CarHotspotTethering.Result.UNSUPPORTED &&
                com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(appContext) == null
            if (result != com.shilapi.xcertplay.network.CarHotspotTethering.Result.READY && !manualFallback) {
                throw WirelessStartupException(
                    if (result == com.shilapi.xcertplay.network.CarHotspotTethering.Result.TIMED_OUT ||
                        result == com.shilapi.xcertplay.network.CarHotspotTethering.Result.FAILED)
                        WirelessStartupFailure.HOTSPOT_NOT_READY else WirelessStartupFailure.HOTSPOT_CONFIGURATION,
                    "${result.diagnostic}. Open the car hotspot settings and connect again.",
                    when (result) {
                        com.shilapi.xcertplay.network.CarHotspotTethering.Result.TIMED_OUT ->
                            ConnectionFailureCause.CAR_HOTSPOT_START_TIMED_OUT
                        com.shilapi.xcertplay.network.CarHotspotTethering.Result.FAILED ->
                            ConnectionFailureCause.CAR_HOTSPOT_START_FAILED
                        else -> null
                    })
            }
        }
        var pastOffReport = false
        if (hotspotMode == WirelessHotspotMode.MANUAL) {
            val state = com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(appContext)
            if (com.shilapi.xcertplay.network.CarHotspotSettings.reportedOff(appContext, state)) {
                throw WirelessStartupException(WirelessStartupFailure.HOTSPOT_CONFIGURATION,
                    "The car hotspot is off. Turn it on in the car settings and connect again.",
                    ConnectionFailureCause.CAR_HOTSPOT_OFF)
            }
            if (state == false) debugLog("car hotspot: Android reports it off; connecting anyway, as the driver chose")
            pastOffReport = state == false
        }
        if (hotspotMode == WirelessHotspotMode.WIFI_P2P && prepareWifiP2p != null) {
            prepareWifiP2p.invoke(
                isCancelled,
                { debugLog("generation=$generation $it") },
            )
            if (isCancelled()) {
                throw java.io.InterruptedIOException("Hotspot startup cancelled")
            }
        }
        val manager: WirelessHotspotManager = hotspotManagerFactory?.invoke(hotspotMode, generation) ?: when (hotspotMode) {
            WirelessHotspotMode.WIFI_P2P -> WifiP2pGroupManager(appContext, ::debugLog,
                preferredChannel = config.wifiP2pPreferredChannel,
                require5GHz = airPlayConfig.require5GHzWifiP2p)
            WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                LocalOnlyHotspotManager(appContext, ::debugLog)
            } else {
                throw WirelessStartupException(WirelessStartupFailure.HOTSPOT_CONFIGURATION,
                    "Android ${Build.VERSION.RELEASE} has no local-only hotspot. Choose Car hotspot or Wi-Fi Direct.")
            }
            WirelessHotspotMode.EXISTING_WIFI -> ExistingWifiManager(
                appContext, config.existingWifiSsid, config.existingWifiPassphrase, ::debugLog,
                onNetworkChanged = { if (!isStaleWirelessRun(generation)) restartWireless() },
                preferredInterface = config.existingWifiInterface,
            )
            WirelessHotspotMode.MANUAL -> ManualHotspotManager(
                context = appContext,
                ssid = config.manualHotspotSsid
                    ?: throw WirelessStartupException(WirelessStartupFailure.HOTSPOT_CONFIGURATION, "Manual hotspot SSID is not configured"),
                passphrase = config.manualHotspotPassphrase.orEmpty(),
                band = config.manualHotspotBand,
                channel = config.manualHotspotChannel,
                security = config.manualHotspotSecurity,
                onDiagnostic = { debugLog("generation=$generation $it") },
                isCancelled = isCancelled,
                preferredInterface = config.manualHotspotInterface,
            )
        }
        synchronized(wirelessResourceLock) {
            if (isCancelled()) {
                manager.close()
                throw java.io.InterruptedIOException("Hotspot startup cancelled")
            }
            hotspot = manager
        }
        val timeoutMillis = if (hotspotMode == WirelessHotspotMode.WIFI_P2P) {
            WIFI_P2P_START_TIMEOUT_MILLIS
        } else if (hotspotMode == WirelessHotspotMode.MANUAL) {
            ((readyDeadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1)
        } else {
            HOTSPOT_START_TIMEOUT_MILLIS
        }
        return try {
            manager.start(timeoutMillis)
        } catch (failure: Exception) {
            val owned = synchronized(wirelessResourceLock) {
                if (hotspot === manager) {
                    hotspot = null
                    true
                } else {
                    false
                }
            }
            if (owned) closeBestEffort(hotspotMode.name) { manager.close() }
            if (isCancelled()) throw failure
            if (pastOffReport && (failure as? WirelessStartupException)?.reason == WirelessStartupFailure.HOTSPOT_NOT_READY &&
                com.shilapi.xcertplay.network.CarHotspotSettings.hotspotNeverCameUp(
                    appContext, com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(appContext))) {
                debugLog("car hotspot: Android still reports it off and no hotspot came up; the off warning is back")
            }
            throw IOException(
                "Could not establish ${hotspotMode.name} hotspot: " +
                    (failure.message ?: failure.javaClass.simpleName),
                failure,
            )
        }
    }

    private fun isStaleWirelessRun(generation: Int): Boolean =
        closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get() || wirelessFailureReported.get()

    // Kept across reconnects within this controller: resuming between attempts would start a scan.
    // close() sets [closed] under this lock, so a lease is either taken first and released by
    // close, or never taken.
    private fun pauseWifiScans(backend: WirelessHotspotBackend) = synchronized(wirelessResourceLock) {
        if (closed || !WifiScanPause.eligible(backend)) return@synchronized
        // Settings → Connection lets a driver keep the car's automatic joining, e.g. for the phone's hotspot (#755).
        if (!appContext.getSharedPreferences("xcertplay_airplay", android.content.Context.MODE_PRIVATE)
                .getBoolean("wifi_direct_scan_pause", true)) {
            if (wifiScanPause == null) debugLog("Wi-Fi scan pause off in Settings; the car keeps searching and joining networks")
            return@synchronized
        }
        (wifiScanPause ?: WifiScanPause(appContext, ::debugLog).also { wifiScanPause = it }).pause()
    }

    private fun selectWirelessBluetoothDevice(adapter: BluetoothAdapter): BluetoothDevice {
        val bonded = adapter.bondedDevices.orEmpty()
        config.wirelessBluetoothDeviceAddress?.let { selected ->
            return bonded.firstOrNull { it.address.equals(selected, ignoreCase = true) }
                ?: throw ConnectionFailureException(ConnectionFailureCause.CHOSEN_IPHONE_NOT_PAIRED,
                    "The selected iPhone is no longer paired. Choose it again in DiPlay.")
        }
        val iPhones = bonded.filter { device ->
            device.name?.contains("iPhone", ignoreCase = true) == true
        }
        val directlyConnectedIPhones = iPhones.filter(::isBluetoothDeviceConnected)
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "wireless Bluetooth bondedIPhones=${iPhones.size} " +
                "directlyConnected=${directlyConnectedIPhones.size}",
        )
        val connectedIPhones = if (directlyConnectedIPhones.isNotEmpty()) {
            directlyConnectedIPhones
        } else {
            val connectedAddresses = connectedBluetoothDevices(adapter).mapTo(mutableSetOf()) {
                it.address
            }
            iPhones.filter { it.address in connectedAddresses }
        }
        if (connectedIPhones.size == 1) return connectedIPhones.single()
        if (connectedIPhones.size > 1) {
            throw ConnectionFailureException(ConnectionFailureCause.IPHONE_NOT_CHOSEN,
                "Multiple connected iPhones found: " +
                    connectedIPhones.joinToString { "${it.name ?: "iPhone"} (${it.address})" },
            )
        }
        if (iPhones.size == 1) return iPhones.single()
        if (iPhones.size > 1) {
            throw ConnectionFailureException(ConnectionFailureCause.IPHONE_NOT_CHOSEN,
                "Multiple bonded iPhones found and none is currently connected; " +
                    "connect one iPhone and retry",
            )
        }
        if (bonded.size == 1) return bonded.single()
        throw ConnectionFailureException(
            if (bonded.isEmpty()) ConnectionFailureCause.NO_PAIRED_IPHONE else ConnectionFailureCause.IPHONE_NOT_CHOSEN,
            "No unambiguous bonded iPhone found; pair one iPhone and retry",
        )
    }

    /** An RFCOMM link that came up too fast to have reached a phone, kept for [unrealBluetoothFailure]. */
    private class InstantBluetoothLink(
        val generation: Int,
        val device: BluetoothDevice,
        val stream: BluetoothRfcommDuplexStream,
        val connectMillis: Long,
    )

    /**
     * Some head units answer every RFCOMM connect with success at once and then carry no byte:
     * calls and music run on the maker's own Bluetooth module, and Android's adapter fronts
     * nothing a phone can hear. Some of them leave the link open and silent, others drop it after
     * a few seconds, so the link is put to the test both when it has stayed silent for a while and
     * when the attempt fails without a byte received (see the bring-up failure handler).
     */
    private fun watchForUnrealBluetooth(link: InstantBluetoothLink) {
        Thread({
            try {
                Thread.sleep(BluetoothLinkCheck.SILENCE_MILLIS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (isStaleWirelessRun(link.generation)) return@Thread
            val failure = unrealBluetoothFailure(link, "silence") ?: return@Thread
            if (isStaleWirelessRun(link.generation)) return@Thread
            fail(failure, link.generation)
            closeWirelessStack(generation = link.generation)
        }, "diplay-bluetooth-link-check").apply { isDaemon = true; start() }
    }

    /**
     * The failure to report when [link] was never real, or null when it was or cannot be told.
     * The claim is put to a service no phone offers, which a real stack cannot connect to; only
     * when that "succeeds" at once as well is the link called unreal. A link that has delivered
     * a single byte is not tested at all.
     */
    private fun unrealBluetoothFailure(link: InstantBluetoothLink, trigger: String): WirelessStartupException? {
        val received = link.stream.bytesReceived
        if (!BluetoothLinkCheck.looksUnreal(link.connectMillis, received)) return null
        val started = System.nanoTime()
        val control = runCatching {
            link.device.createRfcommSocketToServiceRecord(UUID.randomUUID())
                .use { connectBluetoothSocket(it, link.device.address) }
        }
        val controlMillis = elapsedMillis(started)
        val unreal = BluetoothLinkCheck.controlProvesUnreal(control.isSuccess, controlMillis)
        connectionDiagnostic(
            "Bluetooth link check trigger=$trigger connectMs=${link.connectMillis} receivedBytes=$received " +
                "controlConnect=${if (control.isSuccess) "succeeded" else "failed"} " +
                "controlMs=$controlMillis unreal=$unreal",
        )
        if (!unreal) return null
        return WirelessStartupException(
            WirelessStartupFailure.BLUETOOTH_UNUSABLE,
            "Android Bluetooth on this head unit reports ${BluetoothLinkCheck.UNREAL_MARK}: " +
                "a connection to a service no phone offers also succeeded in ${controlMillis}ms",
        )
    }

    private fun connectBluetoothSocket(socket: BluetoothSocket, address: String) {
        val result = AtomicReference<Throwable?>()
        val connected = CountDownLatch(1)
        Thread(
            {
                try {
                    socket.connect()
                } catch (error: Throwable) {
                    result.set(error)
                } finally {
                    connected.countDown()
                }
            },
            "wireless-rfcomm-connect",
        ).apply {
            isDaemon = true
            start()
        }
        val completed = try {
            connected.await(RFCOMM_CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { socket.close() }
            throw IOException("Interrupted while connecting RFCOMM to $address", error)
        }
        if (!completed) {
            debugLog(
                "wireless RFCOMM connect timed out after " +
                    "${RFCOMM_CONNECT_TIMEOUT_MILLIS}ms address=$address",
            )
            runCatching { socket.close() }
            throw IOException(
                "Timed out after ${RFCOMM_CONNECT_TIMEOUT_MILLIS}ms connecting RFCOMM to $address",
            )
        }
        val failure = result.get() ?: return
        if (BluetoothLinkCheck.socketServiceMissing(failure)) {
            connectionDiagnostic("Bluetooth socket manager missing failureClass=${failure.javaClass.simpleName}")
        }
        throw BluetoothLinkCheck.connectFailure(failure, address)
    }

    /** Reads cached service metadata only; it does not start/cancel discovery or require SCAN. */
    private fun logBluetoothConnectionSnapshot(device: BluetoothDevice, point: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                connectionDiagnostic("Bluetooth snapshot point=$point unavailable reason=connect-permission")
                return
            }
            val bondState = device.bondState
            val bondName = when (bondState) {
                BluetoothDevice.BOND_NONE -> "NONE"
                BluetoothDevice.BOND_BONDING -> "BONDING"
                BluetoothDevice.BOND_BONDED -> "BONDED"
                else -> "UNKNOWN"
            }
            val cachedServices = runCatching { device.uuids }
            val uuids = cachedServices.getOrNull()
            val service = UUID.fromString(IAP2_IPHONE_UUID)
            val activeAdapter = currentBluetoothAdapter()
            connectionDiagnostic(
                "Bluetooth snapshot point=$point enabled=${activeAdapter?.isEnabled} " +
                    "bondState=$bondState bondName=$bondName cachedServicesReadable=${cachedServices.isSuccess} " +
                    "cachedServiceCount=${uuids?.size ?: "unknown"} " +
                    "cachedIap2Service=${uuids?.any { it.uuid == service } ?: "unknown"}",
            )
        } catch (error: RuntimeException) {
            connectionDiagnostic("Bluetooth snapshot point=$point unavailable failureClass=${diagnosticFailureClass(error)}")
        }
    }

    private fun closeWiredStack(service: CarPlayVpnService? = vpnService) =
        synchronized(wirelessResourceLock) {
            wiredStartWatchdog?.terminate()
            wiredStartWatchdog = null
            wiredSessionActive = false
            wiredStartSentAtNanos = null

            val activeCsm = csm
            csm = null
            if (activeCsm != null) closeBestEffort("CSM") { activeCsm.close() }

            val activeMux = mux
            mux = null
            if (activeMux != null) closeBestEffort("USBMUX") { activeMux.close() }
            if (service != null) closeBestEffort("VPN/NCM") { service.detach() }
        }

    private fun scheduleWiredCleanup() {
        val cleanupFinished = CountDownLatch(1)
        val workerFinished = wiredWorkerFinished
        wiredCleanupFinished = cleanupFinished
        Thread(
            {
                try {
                    closeWiredStack()
                    if (!awaitWiredLatch(workerFinished)) {
                        onStatus(
                            CarPlayStatus.Failed(
                                "The wired CarPlay worker did not stop after cleanup; " +
                                    "close and reopen DiPlay before reconnecting",
                            ),
                        )
                    }
                } finally {
                    cleanupFinished.countDown()
                }
            },
            "xcertplay-wired-cleanup",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun awaitWiredLatch(latch: CountDownLatch): Boolean = try {
        latch.await(EXECUTOR_CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun closeWirelessStack(service: CarPlayVpnService? = vpnService, generation: Int? = null) =
        closeWirelessStack(service = service, generation = generation, preserveHotspot = false)

    private fun closeWirelessStack(
        service: CarPlayVpnService? = vpnService,
        generation: Int? = null,
        preserveHotspot: Boolean,
    ) {
        val cancelSignal = synchronized(wirelessResourceLock) {
            if (generation != null && generation != wirelessGeneration.get()) return
            activeWirelessBringupCancel?.second.also { activeWirelessBringupCancel = null }
        }
        cancelSignal?.invoke()
        synchronized(wirelessResourceLock) {
            if (generation != null && generation != wirelessGeneration.get()) return@synchronized
            val owner = firstTcpWatchdog?.listener
            firstTcpWatchdog?.terminate()
            val diagnostics = wirelessDiagnostics
            wirelessDiagnostics = null
            diagnostics?.close()
            wirelessConnectionProof.clear()
            // The handler is cleared only when the whole wireless stack goes away, not on every
            // AirPlay session loss: the phone reconnects after a TEARDOWN, and a cleared handler
            // would leave the new tunnel with nobody to drive it.
            val activeTunnel = wirelessTunnelChannel
            wirelessTunnelChannel = null
            wirelessTunnelGeneration.incrementAndGet()
            if (activeTunnel != null) closeBestEffort("tunneled iAP2 link") { activeTunnel.close() }

            closeBluetoothBootstrapTransport()

            val activeBonjour = bonjour
            bonjour = null
            if (activeBonjour != null) closeBestEffort("Bonjour") { activeBonjour.close() }

            if (!preserveHotspot) {
                closeHotspotOnlyLocked()
                media.setIapTunnelHandler(null)
                media.setFirstAudioPcmListener(null)
                directBluetooth?.setSlotsClearedListener(null)
                wirelessRuntimeIdentification = null
                wirelessAirPlayEndpoint = null
                wirelessPublishedAddress = null
                wirelessAlternateAddress = null
                wirelessAddressRecovery = null
            }
            wirelessHandoffRequested.set(false)
            wirelessTunnelReady.set(false)
            wirelessActiveReported.set(false)
            wirelessHandoffFellBack.set(false)

            if (service != null && owner != null) closeBestEffort("AirPlay service") { service.detachWireless(owner) }
        }
    }

    private fun isBluetoothDeviceConnected(device: BluetoothDevice): Boolean = try {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean == true
    } catch (error: ReflectiveOperationException) {
        false
    } catch (error: RuntimeException) {
        Log.w(IphoneCarPlayConfiguration.TAG, "Could not read Bluetooth connection state", error)
        false
    }

    private fun connectedBluetoothDevices(adapter: BluetoothAdapter): Set<BluetoothDevice> =
        buildSet {
            addAll(connectedBluetoothDevices(adapter, BluetoothProfile.HEADSET, BluetoothHeadset::class.java))
            addAll(connectedBluetoothDevices(adapter, BluetoothProfile.A2DP, BluetoothA2dp::class.java))
            // A head unit is the sink side of a phone's audio and calls, so the iPhone shows up under
            // these hidden profiles. Asked only when connected: an absent profile service never
            // answers the proxy request and would cost its full timeout.
            for (profile in intArrayOf(PROFILE_A2DP_SINK, PROFILE_HEADSET_CLIENT)) {
                val connected = try {
                    adapter.getProfileConnectionState(profile) == BluetoothProfile.STATE_CONNECTED
                } catch (error: SecurityException) {
                    Log.w(IphoneCarPlayConfiguration.TAG, "Could not read Bluetooth profile $profile state", error)
                    false
                }
                if (connected) addAll(connectedBluetoothDevices(adapter, profile, BluetoothProfile::class.java))
            }
        }

    private fun <T : BluetoothProfile> connectedBluetoothDevices(
        adapter: BluetoothAdapter,
        profile: Int,
        profileClass: Class<T>,
    ): Set<BluetoothDevice> {
        val latch = CountDownLatch(1)
        val devices = java.util.Collections.synchronizedSet(mutableSetOf<BluetoothDevice>())
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                try {
                    if (profileClass.isInstance(proxy)) {
                        devices.addAll(proxy.connectedDevices.orEmpty())
                    }
                } catch (error: SecurityException) {
                    Log.w(IphoneCarPlayConfiguration.TAG, "Could not read connected Bluetooth devices", error)
                } finally {
                    adapter.closeProfileProxy(profileId, proxy)
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(profileId: Int) {
                latch.countDown()
            }
        }
        if (!adapter.getProfileProxy(appContext, listener, profile)) return emptySet()
        if (!latch.await(3, TimeUnit.SECONDS)) {
            Log.w(IphoneCarPlayConfiguration.TAG, "Timed out reading Bluetooth profile $profile")
        }
        return synchronized(devices) { devices.toSet() }
    }

    @Suppress("DEPRECATION")
    private fun accessoryBluetoothMac(adapter: BluetoothAdapter): String {
        val address = try {
            adapter.address
        } catch (_: SecurityException) {
            null
        }
        val settingsAddress = try {
            Settings.Secure.getString(appContext.contentResolver, "bluetooth_address")
        } catch (_: SecurityException) {
            null
        }
        return listOfNotNull(address, settingsAddress)
            .firstOrNull {
                BLUETOOTH_ADDRESS.matches(it) &&
                    !it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true)
            }
            ?: airPlayConfig.btMac
    }

    private fun flipWirelessAddressFamily(generation: Int) = synchronized(wirelessResourceLock) {
        if (!HotspotAddressPolicy.ipv6LinkLocalSupported() || isStaleWirelessRun(generation)) return@synchronized
        val published = wirelessPublishedAddress
        val next = published?.let { wirelessAddressRecovery?.nextFamily(it) }
        val from = published?.let {
            if (it is Inet6Address) HotspotAddressPolicy.FAMILY_IPV6 else HotspotAddressPolicy.FAMILY_IPV4
        }
        if (isStaleWirelessRun(generation)) return@synchronized
        if (next == null || from == null) {
            debugLog(
                "wireless address family flip skipped published=${from ?: "none"} " +
                    "alternate=${next != null}",
            )
            return@synchronized
        }
        appContext.getSharedPreferences(WIRELESS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(HOTSPOT_FAMILY_PREFERENCE_KEY, next)
            .apply()
        debugLog("wireless address family flip published=$from next=$next")
    }

    private fun hotspotCandidates(info: WirelessHotspotInfo, fallbackToSnapshot: Boolean = true): List<InetAddress> {
        val name = info.interfaceName ?: return info.hostAddresses
        val scanned = try {
            NetworkInterface.getByName(name)?.inetAddresses?.toList().orEmpty()
        } catch (error: Exception) {
            debugLog("wireless interface scan failed iface=$name error=${error.javaClass.simpleName}")
            emptyList()
        }
        return if (scanned.isEmpty() && fallbackToSnapshot) info.hostAddresses else scanned
    }

    private fun hostAddressText(address: InetAddress): String {
        val text = address.hostAddress?.substringBefore('%')
        if (text.isNullOrBlank()) {
            throw IOException("LocalOnlyHotspot host address is unavailable")
        }
        return text
    }

    private fun closeBestEffort(name: String, close: () -> Unit) {
        val started = System.nanoTime()
        var completed = false
        try {
            close()
            completed = true
        } catch (error: Throwable) {
            debugLog("$name teardown failed", error)
        } finally {
            connectionDiagnostic("teardown resource=$name completed=$completed elapsedMs=${elapsedMillis(started)}")
        }
    }

    private fun controlLoopTimeoutMillis(): Long = when {
        config.transport == CarPlayTransport.WIRED -> Iap2WiredControlClient.NO_TIMEOUT_MILLIS
        config.locationReportingEnabled -> LOCATION_CONTROL_LOOP_TIMEOUT_MILLIS
        // Identification/authentication remain bounded. The bootstrap loop can extend this
        // deadline only once this generation has actually rendered a CarPlay frame.
        else -> CONTROL_LOOP_TIMEOUT_MILLIS
    }

    private fun attachVpn(ncm: NcmUsbBridge, hostMac: ByteArray): Boolean {
        onStatus(CarPlayStatus.AttachingNetwork)
        val service = awaitVpnService() ?: run {
            debugLog("wired VPN service bind failed")
            ncm.close()
            return false
        }
        debugLog("wired VPN service bound; attaching NCM transport")
        val result = try {
            service.attach(
                ncm = ncm,
                linkLocal = config.linkLocal,
                hostMac = hostMac,
                config = airPlayConfig,
                identity = identity,
                pairings = pairings,
                mfi = mfiSession?.client,
                listener = sessionListener,
                media = media,
            )
        } catch (error: Throwable) {
            ncm.close()
            onStatus(CarPlayStatus.Failed(error.message ?: error.javaClass.simpleName))
            return false
        }
        return when (result) {
            CarPlayVpnService.AttachResult.Started -> {
                debugLog("wired VPN/NCM transport attach result=started")
                true
            }
            CarPlayVpnService.AttachResult.AlreadyStarted -> {
                debugLog("wired VPN/NCM transport attach result=already-started")
                ncm.close()
                false
            }
            is CarPlayVpnService.AttachResult.Failed -> {
                debugLog("wired VPN/NCM transport attach result=failed ${result.message} detail=${service.lastAttachFailure}")
                ncm.close()
                onStatus(CarPlayStatus.Failed(result.message))
                false
            }
        }
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun awaitVpnService(): CarPlayVpnService? {
        val latch = synchronized(vpnLock) {
            vpnService?.let { return it }
            if (closed) return null
            bindVpnLocked()
        } ?: return null
        return try {
            if (latch.await(VPN_CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                synchronized(vpnLock) { if (closed) null else vpnService }
            } else {
                null
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun bindVpn() {
        synchronized(vpnLock) {
            bindVpnLocked()
        }
    }

    private fun bindVpnLocked(): CountDownLatch? {
        if (closed) return null
        if (vpnBound) return vpnLatch
        val latch = CountDownLatch(1)
        vpnLatch = latch
        vpnBound = true
        try {
            val intent = Intent(appContext, CarPlayVpnService::class.java)
            if (!appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)) {
                vpnBound = false
                latch.countDown()
            }
        } catch (_: Throwable) {
            vpnBound = false
            latch.countDown()
        }
        return latch
    }

    private fun unbindVpn() {
        val latchToWake: CountDownLatch?
        val shouldUnbind: Boolean
        synchronized(vpnLock) {
            shouldUnbind = vpnBound
            vpnBound = false
            vpnService = null
            latchToWake = vpnLatch
        }
        latchToWake?.countDown()
        if (!shouldUnbind) return
        try {
            appContext.unbindService(serviceConnection)
        } catch (_: Exception) {
            // The service may have already been unbound.
        }
    }

    private fun closeReceivers() {
        listOfNotNull(permissionCloseable, attachCloseable, ch341PermissionCloseable).forEach {
            try {
                it.close()
            } catch (_: Exception) {
                // Receiver is already unregistered.
            }
        }
        permissionCloseable = null
        attachCloseable = null
        ch341PermissionCloseable = null
    }

    private fun closeMfiSession() {
        val session = mfiSession
        mfiSession = null
        if (session != null) {
            executor.execute {
                try {
                    session.close()
                } catch (_: Exception) {
                    // Best effort.
                }
            }
        }
    }

    private fun requireUsbManager(): UsbManager =
        usbManager ?: throw IOException("USB service is unavailable on this device")

    private fun hasRequiredUsbService(): Boolean {
        if (usbManager != null ||
            config.transport != CarPlayTransport.WIRED && config.mfiTarget != MfiTarget.USB_CH341) return true
        fail(IOException("USB service is unavailable on this device"))
        return false
    }

    private fun fail(error: Throwable, generation: Int? = null) =
        failWithStage(error, generation, failedStage = null)

    private fun failWithStage(
        error: Throwable,
        generation: Int? = null,
        failedStage: WirelessBringupTimings.Stage? = null,
    ) {
        var shouldAutoRestart = false
        var timingSummaryToEmit: WirelessBringupTimings.Snapshot? = null
        var failedStatusToReport: CarPlayStatus.Failed? = null
        var failedStatusGeneration: Int? = null
        var shouldScheduleWiredCleanup = false
        synchronized(wirelessResourceLock) {
            if (closed || generation != null && generation != wirelessGeneration.get()) return
            val wireless = config.transport == CarPlayTransport.WIRELESS
            val causes = generateSequence(error) { it.cause }.toList()
            val failedStatus = CarPlayStatus.Failed(
                error.message ?: error.javaClass.simpleName,
                causes.any { it is com.shilapi.xcertplay.network.P2pResetRequiredException },
                causes.filterIsInstance<WirelessStartupException>().firstOrNull()?.reason,
                causes.firstNotNullOfOrNull {
                    (it as? ConnectionFailureException)?.reason ?: (it as? WirelessStartupException)?.knownCause
                },
            )
            if (wireless &&
                config.automaticWirelessRecoveryEnabled &&
                isRecoverableWirelessFailure(error, failedStatus) &&
                wirelessRestartFailures.get() < config.maxAutomaticWirelessRestarts
            ) {
                val targetGeneration = generation ?: wirelessGeneration.get()
                val cause = wirelessFailureCause(error, failedStatus)
                timingSummaryToEmit = wirelessTimings.finishFailure(
                    generation = targetGeneration,
                    outcome = WirelessBringupTimings.Outcome.AUTO_RECONNECT,
                    reason = cause,
                    failedStage = failedStage,
                )
                firstTcpWatchdog?.terminate()
                shouldAutoRestart = true
            } else {
                if (wireless) {
                    if (!wirelessFailureReported.compareAndSet(false, true)) return
                    firstTcpWatchdog?.terminate()
                    val targetGeneration = generation ?: wirelessGeneration.get()
                    val cause = wirelessFailureCause(error, failedStatus)
                    val outcome = wirelessFailureOutcome(error, failedStatus, causes)
                    timingSummaryToEmit = if (targetGeneration == 0) {
                        wirelessTimings.finishPreStartFailure(
                            outcome = outcome,
                            reason = cause,
                            failedStage = failedStage ?: WirelessBringupTimings.Stage.SESSION_INIT,
                        )
                    } else {
                        wirelessTimings.finishFailure(
                            generation = targetGeneration,
                            outcome = outcome,
                            reason = cause,
                            failedStage = failedStage,
                        )
                    }
                    failedStatusGeneration = wirelessGeneration.get()
                } else if (!wiredFailureReported.compareAndSet(false, true)) {
                    return
                } else {
                    shouldScheduleWiredCleanup = true
                }
                failedStatusToReport = failedStatus
            }
        }
        timingSummaryToEmit?.let(::emitWirelessTimingSummary)
        failedStatusToReport?.let { onStatus(it, failedStatusGeneration) }
        if (shouldScheduleWiredCleanup) scheduleWiredCleanup()
        if (shouldAutoRestart) {
            restartWireless(manual = false)
        }
    }

    private fun registerWirelessAudioFirstPcmListener(generation: Int) {
        media.setFirstAudioPcmListener {
            wirelessTimings.recordStage(generation, WirelessBringupTimings.Stage.AUDIO_FIRST_PCM)
                ?.let(::emitWirelessTimingSummary)
        }
    }

    private fun emitWirelessTimingSummary(snapshot: WirelessBringupTimings.Snapshot) {
        debugLog(snapshot.formatSummaryLine())
    }

    private fun wirelessFailureCause(error: Throwable, status: CarPlayStatus.Failed): String =
        status.startupFailure?.name
            ?: status.knownCause?.name
            ?: diagnosticFailureClass(error)

    private fun wirelessFailureOutcome(
        error: Throwable,
        status: CarPlayStatus.Failed,
        causes: List<Throwable>,
    ): WirelessBringupTimings.Outcome {
        val isTimeout = status.startupFailure == WirelessStartupFailure.FIRST_TCP_TIMEOUT ||
            status.knownCause == ConnectionFailureCause.CAR_HOTSPOT_START_TIMED_OUT ||
            causes.any { it is IphoneUsbException.TimedOut || it is java.net.SocketTimeoutException } ||
            error.message?.contains("timed out", ignoreCase = true) == true
        return if (isTimeout) WirelessBringupTimings.Outcome.TIMED_OUT else WirelessBringupTimings.Outcome.FAILED
    }

    private fun debugLog(message: String) {
        Log.i(IphoneCarPlayConfiguration.TAG, message)
        try {
            uiListener?.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", error)
        }
    }

    private fun connectionDiagnostic(message: String) {
        try {
            // The redactor reserves "PHONE " for private phone-side log captures.
            val diagnosticPhase = if (phase == Phase.IPHONE) "USB_DISCOVERY" else phase.name
            debugLog("$CONNECTION_DIAGNOSTIC_PREFIX attempt=$diagnosticAttempt run=${diagnosticRun.get()} phase=$diagnosticPhase $message")
        } catch (_: Exception) {
            // Optional diagnostics must not change transport or shutdown behavior.
        }
    }

    private fun diagnosticFailureClass(error: Throwable): String =
        error.javaClass.simpleName.take(80).replace(Regex("[^A-Za-z0-9_$]"), "?")

    private fun elapsedMillis(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0)

    private fun debugLog(message: String, error: Throwable) {
        Log.w(IphoneCarPlayConfiguration.TAG, message, error)
        try {
            uiListener?.onDebugLog("$message: ${describeThrowable(error)}")
        } catch (callbackError: Exception) {
            Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", callbackError)
        }
    }

    /**
     * Renders a throwable and its cause chain with the top stack frame of each, so failures that
     * are wrapped (e.g. "USBMUX read failed" hiding the real cause) are diagnosable from the session
     * log alone, without logcat. Bounded in depth; the redactor still runs on the result.
     */
    private fun describeThrowable(error: Throwable): String {
        val builder = StringBuilder()
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 5) {
            if (depth > 0) builder.append(" <- ")
            builder.append(current.javaClass.simpleName)
            current.message?.let { builder.append(": ").append(it) }
            current.stackTrace.firstOrNull()?.let { frame ->
                builder.append(" @ ").append(frame.className.substringAfterLast('.'))
                    .append('.').append(frame.methodName)
                    .append('(').append(frame.fileName).append(':').append(frame.lineNumber).append(')')
            }
            current = current.cause
            depth++
        }
        return builder.toString()
    }

    private fun onStatus(status: CarPlayStatus, generation: Int? = null) {
        if (closed) return
        mainHandler.post {
            if (!closed && (generation == null || generation == wirelessGeneration.get()) && status != lastReportedStatus) {
                lastReportedStatus = status
                connectionDiagnostic("stage=${status.javaClass.simpleName}")
                uiListener?.onDebugLog(status.debugLogMessage())
                uiStatusReporter?.invoke(status)
            }
        }
    }

    private fun CarPlayStatus.debugLogMessage(): String = when (this) {
        CarPlayStatus.DiscoveringMfi ->
            "STEP mfi/start: preparing the configured MFi authentication provider"
        CarPlayStatus.WaitingForMfi ->
            "STEP mfi/wait: MFi coprocessor not present; polling"
        CarPlayStatus.RequestingMfiPermission ->
            "STEP mfi/permission: requesting CH341 USB access"
        CarPlayStatus.MfiReady ->
            "STEP mfi/ready: MFi authentication provider is ready"
        CarPlayStatus.StartingHotspot ->
            "STEP wifi/ap: starting the wireless CarPlay access point"
        is CarPlayStatus.HotspotReady ->
            "STEP wifi/ap-ready: backend=$backend ssid=$ssid band=$band " +
                "channel=$channel bssid=$bssid address=$address"
        CarPlayStatus.WaitingForPairedIphone ->
            "STEP bt/select: waiting for a paired or connected iPhone"
        CarPlayStatus.ConnectingBluetooth ->
            "STEP bt/rfcomm: connecting to the iPhone iAP2 RFCOMM service"
        CarPlayStatus.RunningWireless ->
            "STEP iap2/wireless: Bluetooth control loop running"
        CarPlayStatus.WirelessActive ->
            "STEP handoff/complete: tunnel iAP2 ready; Bluetooth bootstrap released"
        CarPlayStatus.WirelessActiveFallback ->
            "STEP handoff/fallback: rendered video preserved; tunnel iAP2 unavailable; Bluetooth bootstrap preserved"
        CarPlayStatus.DiscoveringIphone ->
            "STEP usb/discover: searching for an iPhone USB device"
        CarPlayStatus.WaitingForIphone ->
            "STEP usb/wait: iPhone USB device not present; polling"
        is CarPlayStatus.IphoneNotListed ->
            "STEP usb/wait: wired iPhone not listed after ${IPHONE_NOT_LISTED_AFTER_MILLIS / 1_000} s; " +
                "other USB devices=$nonHubDeviceListed"
        CarPlayStatus.RequestingIphonePermission ->
            "STEP usb/permission: requesting USB access to the iPhone"
        CarPlayStatus.WaitingForReenumeration ->
            "STEP usb/reenum: waiting for the CarPlay USB configuration"
        CarPlayStatus.SelectingConfiguration ->
            "STEP usb/config: selecting the iPhone CarPlay configuration"
        CarPlayStatus.OpeningDataPaths ->
            "STEP usb/data: opening iAP2 and NCM USB data paths"
        CarPlayStatus.Pairing ->
            "STEP lockdown/pair: loading or creating the pairing record"
        CarPlayStatus.ConnectingControl ->
            "STEP lockdown/carkit: opening com.apple.carkit.service"
        CarPlayStatus.AttachingNetwork ->
            "STEP network/attach: attaching the AirPlay network transport"
        CarPlayStatus.RunningControl ->
            "STEP iap2/wired: wired iAP2 control loop running"
        CarPlayStatus.ControlEnded ->
            "STEP control/end: the control window ended"
        is CarPlayStatus.Failed ->
            "ERROR $message"
    }

    companion object {
        // Automatic wireless restarts stay bounded (default CarPlayRuntimeConfig.DEFAULT_MAX_AUTOMATIC_WIRELESS_RESTARTS = 1):
        // tearing the hotspot down too often drops the phone off the network it was about to connect from.
        private val WIRELESS_RESTART_BACKOFF_MILLIS =
            longArrayOf(5_000L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L, 60_000L, 60_000L)

        const val CONNECTION_DIAGNOSTIC_PREFIX = "CONNECTION_DIAGNOSTIC"

        internal fun resolveEndpointChannel(hotspotInfo: WirelessHotspotInfo): Int =
            hotspotInfo.channel.takeIf { it > 0 } ?: hotspotInfo.iap2ChannelHint

        private const val TRACE_LOG_TAG = "DiPlayTrace"
        // Indices in the telephony HID report (AirPlayHid.telephonyDescriptor).
        private const val TELEPHONY_HOOK_SWITCH = 1
        private const val TELEPHONY_DROP = 3
        private val diagnosticAttempts = AtomicInteger()
        private const val IAP2_IPHONE_UUID = "00000000-deca-fade-deca-deafdecacafe"
        // BluetoothProfile.A2DP_SINK and HEADSET_CLIENT, hidden from the public SDK.
        private const val PROFILE_A2DP_SINK = 11
        private const val PROFILE_HEADSET_CLIENT = 16
        private const val HOTSPOT_START_TIMEOUT_MILLIS = 60_000L
        private const val WIFI_P2P_START_TIMEOUT_MILLIS = 20_000L
        private const val PAIR_TIMEOUT_MILLIS = 5 * 60_000L
        private const val VPN_CONNECT_TIMEOUT_MILLIS = 10_000L
        private const val WIRELESS_PREFS = "diplay_wireless"
        private const val HOTSPOT_FAMILY_PREFERENCE_KEY = "hotspot_address_family"
        private const val CONTROL_LOOP_TIMEOUT_MILLIS = 5 * 60_000L
        private const val LOCATION_CONTROL_LOOP_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val PERMISSION_POLL_INTERVAL_MILLIS = 500L
        private const val PERMISSION_POLL_TIMEOUT_MILLIS = 120_000L
        private const val DEVICE_AVAILABILITY_POLL_INTERVAL_MILLIS = 2_000L
        private const val WIRELESS_HANDOFF_TIMEOUT_MILLIS = 45_000L
        private const val RFCOMM_CONNECT_TIMEOUT_MILLIS = 15_000L
        private const val MAXIMUM_REENUMERATION_ATTEMPTS = 2
        /** An iPhone answers the mode request within about a second; one took six (#335). */
        const val REENUMERATION_WAIT_MILLIS = 10_000L
        private const val IPHONE_NOT_LISTED_AFTER_MILLIS = 20_000L
        private const val START_SESSION_PROGRESS = "iap2 tx=0x4301"
        private const val MAIN_AUDIO_CLAIM_FALLBACK_DELAY_MILLIS = 600L
        private const val MAX_MODES_CHANGED_AUDIO_CLAIMS = 3
        private const val EXECUTOR_CLOSE_TIMEOUT_MILLIS = 2_000L
        private const val PARALLEL_CANCEL_JOIN_TIMEOUT_MILLIS = 2_000L
        private const val ADAPTER_ADDRESS_PLACEHOLDER = "02:00:00:00:00:00"
        private const val PENDING_AUTOMATIC_RESTART_PLACEHOLDER = -1
        private val BLUETOOTH_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    }
}
