package com.shilapi.niplay.ntda3

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.airplay.AirPlayPhysicalSizeBasis
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AirPlayViewArea
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.airplay.CarPlayDisplayScale
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.MediaAudioBuffer
import com.shilapi.xcertplay.media.OpusEncoderSupport
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import com.shilapi.xcertplay.hud.RouteGuidanceState
import com.shilapi.xcertplay.location.AndroidCarPlayLocationProvider
import com.shilapi.xcertplay.mfi.LocalMfiAssetInstaller
import com.shilapi.xcertplay.mfi.LocalMfiAssetsMissingException
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.P2pResetRequiredException
import com.shilapi.xcertplay.network.WifiP2pChannels
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessBringupTimings
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.LinuxI2cTransport
import com.shilapi.xcertplay.transport.VehicleSpeedLocationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.io.InterruptedIOException
import java.lang.ClassLoader

private val UNSET_SINK_FACTORY: (Int, Int) -> AndroidMediaSink = { _, _ ->
    error("Default sink factory is resolved inside Ntda3CarPlaySession")
}

private val UNSET_CONTROLLER_FACTORY: (
    CarPlayRuntimeConfig,
    AirPlayConfig,
    AirPlayIdentity,
    PairingStore,
    AirPlaySessionListener,
    CarPlayMediaEngine,
    (CarPlayStatus) -> Unit,
) -> CarPlayController = { _, _, _, _, _, _, _ ->
    error("Default controller factory is resolved inside Ntda3CarPlaySession")
}

internal data class Ntda3VendorSeams(
    val hsaeLoader: (Context) -> ClassLoader = HsaeAutosdk::autosdkClassLoader,
    val createHmiKeys: (ClassLoader, (String) -> Unit, (Int) -> Unit) -> HsaeHmiKeys = ::HsaeHmiKeys,
    val createVoiceProbe: (ClassLoader, (String) -> Unit) -> HsaeVoiceProbe = ::HsaeVoiceProbe,
    val createVoiceKeyHandoff: (ClassLoader, (String) -> Unit, () -> Boolean, () -> Unit) -> HsaeVoiceKeyHandoff =
        ::HsaeVoiceKeyHandoff,
    val createReverseStatus: (ClassLoader, (String) -> Unit) -> HsaeReverseStatus = ::HsaeReverseStatus,
    val enableVoiceProbe: Boolean = false,
    val enableVoiceKeyHandoff: Boolean = true,
    val createAudioSource: (ClassLoader, (String) -> Unit) -> HsaeAudioSource = HsaeAudioSource::create,
    val createBluetoothAudio: (Context, (String) -> Unit) -> HsaeBluetoothAudio = HsaeBluetoothAudio::create,
    val createMicrophoneGate: (ClassLoader, (String) -> Unit) -> HsaeMicrophoneGate = ::HsaeMicrophoneGate,
    val createClusterMediaInfo: (Context, (String) -> Unit) -> HsaeClusterMediaInfo? = { ctx, diag ->
        HsaeClusterMediaInfo.create(HsaeAutosdk.autoCoreClassLoader(ctx), ctx, diag)
    },
    val createWheelKeyLogReader: (
        Context,
        (String) -> Unit,
        () -> Boolean,
        (HsaeWheelKeyLogReader.WheelKeyAction) -> Unit,
    ) -> HsaeWheelKeyLogReader = ::HsaeWheelKeyLogReader,
    val enableWheelKeyLogReader: Boolean = true,
    val wheelKeyNowMillis: () -> Long = SystemClock::elapsedRealtime,
)

/** Starts one CarPlay session and owns its decoder and controller. */
class Ntda3CarPlaySession internal constructor(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onFirstFrame: (Long) -> Unit,
    private val onTurnGuidance: (ClusterTurnGuidance?) -> Unit = {},
    private val installIdentity: () -> File = { LocalMfiAssetInstaller.installFromAssets(context) },
    private val sinkFactory: (widthPixels: Int, heightPixels: Int) -> AndroidMediaSink = UNSET_SINK_FACTORY,
    private val onTransportDiagnostic: (String) -> Unit = onStatus,
    private val controllerFactory: (
        CarPlayRuntimeConfig,
        AirPlayConfig,
        AirPlayIdentity,
        PairingStore,
        AirPlaySessionListener,
        CarPlayMediaEngine,
        (CarPlayStatus) -> Unit,
    ) -> CarPlayController = UNSET_CONTROLLER_FACTORY,
    private val scheduleRecovery: (delayMillis: Long, action: () -> Unit) -> Unit = { delay, action ->
        Handler(Looper.getMainLooper()).postDelayed(action, delay)
    },
    private val routeNanoTime: () -> Long = System::nanoTime,
    private val scheduleTurnRefresh: (delayMillis: Long, action: () -> Unit) -> Unit = { delay, action ->
        Handler(Looper.getMainLooper()).postDelayed(action, delay)
    },
    private val hotspotBackends: List<HotspotBackend>? = null,
    private val vendorSeams: Ntda3VendorSeams = Ntda3VendorSeams(),
    private val settingsProvider: () -> Ntda3Settings = { Ntda3SettingsStore.load(context) },
    private val p2pStateReader: () -> Int? = { readStickyWifiP2pState(context) },
    private val p2pRecoveryConfig: WifiP2pRecoveryConfig = WifiP2pRecoveryConfig(),
    private val vehicleSignalsProvider: () -> VehicleSignals? = { null },
    private val onHostUiRequested: () -> Unit = {},
    private val localBluetoothMacReader: () -> String? = { AnwSocketClient.readLocalBluetoothMac(context) },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduleAudioRouteReassert: ((delayMillis: Long, action: () -> Unit) -> Unit)? = null,
) {
    private val resolvedHotspotBackends: List<HotspotBackend> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        hotspotBackends ?: buildDefaultHotspotBackends(context.applicationContext ?: context)
    }
    @Volatile private var sessionBluetoothTargetAddress: String? = null
    private val pendingLaunchHint = java.util.concurrent.atomic.AtomicReference<AnwBluetoothLaunchHint?>(null)
    @Volatile private var controller: CarPlayController? = null
    @Volatile private var statusObserver: (CarPlayStatus) -> Unit = {}
    private val routeGuidance = RouteGuidanceState(nanoTime = routeNanoTime)
    private val routeLock = Any()
    private var routeGeneration = 0L
    private var turnRefreshScheduledGeneration = -1L
    private var publishedTurnGuidance: ClusterTurnGuidance? = null
    @Volatile private var sink: AndroidMediaSink? = null
    @Volatile private var currentSurface: Surface? = null
    @Volatile private var currentClusterSurface: Surface? = null
    @Volatile private var startedAt = 0L
    @Volatile private var isFirstFrameReported = false
    @Volatile private var isClusterFirstFrameReported = false
    @Volatile private var activeAirPlaySession: AirPlaySession? = null
    @Volatile private var latestStatus: CarPlayStatus? = null
    @Volatile private var latestWirelessTimingSummary: String? = null
    private val sessionCallbackLock = Any()
    private var recoveryGeneration = 0
    private var recoveryAttempts = 0
    private var p2pResetAttemptedInCycle = false
    private val recoveryLock = Any()
    private var currentTransport = CarPlayTransport.WIRED
    private var currentHotspotMode = WirelessHotspotMode.MANUAL
    private var currentClusterContent = CarPlayClusterDisplay.Content.MAP
    private var liveClusterContentOverride: CarPlayClusterDisplay.Content? = null
    private var currentExistingSsid = ""
    private var currentExistingPassphrase = ""
    private var currentDisplayFps = DEFAULT_DISPLAY_FPS
    private var activeSettings = Ntda3Settings()
    @Volatile private var activeSessionHasFixedDockAreas = false
    @Volatile private var wirelessHandoffFallbackActive = false
    @Volatile private var desiredNightMode: Boolean? = null
    private sealed class PendingBluetoothAudioAction {
        data class Suppress(val reason: String) : PendingBluetoothAudioAction()
        data class Restore(val restoreHfp: Boolean) : PendingBluetoothAudioAction()
    }

    private val vendorSeamsLock = Any()
    private var vendorSeamsGeneration = 0L
    private var vendorSeamsReadyLatch = CountDownLatch(0)
    private val closedRestoreHfpByGen = LinkedHashMap<Long, Boolean>()
    private var pendingAudioSourceSwitch = false
    private val pendingBluetoothAudioActions = ArrayDeque<PendingBluetoothAudioAction>()
    private var pendingClusterNowPlaying: Triple<String?, String?, String?>? = null
    private var hmiKeys: HsaeHmiKeys? = null
    private var voiceProbe: HsaeVoiceProbe? = null
    private var voiceKeyHandoff: HsaeVoiceKeyHandoff? = null
    private val wheelKeyLogLock = Any()
    private val audioRouteReassertLock = Any()
    @Volatile private var audioRouteReassertExecutor: ScheduledExecutorService? = null
    @Volatile private var closingSession = false
    @Volatile private var wheelKeyLogReader: HsaeWheelKeyLogReader? = null
    @Volatile private var voiceKeyHandoffStarted = false
    @Volatile private var lastWheelCallOrVoiceDispatchAtMillis = Long.MIN_VALUE
    private val wheelMediaDedup by lazy { MediaKeyDedup(vendorSeams.wheelKeyNowMillis) }
    private var reverseStatus: HsaeReverseStatus? = null
    @Volatile private var audioSource: HsaeAudioSource? = null
    @Volatile private var bluetoothAudio: HsaeBluetoothAudio? = null
    @Volatile private var microphoneGate: HsaeMicrophoneGate? = null
    @Volatile private var clusterMediaInfo: HsaeClusterMediaInfo? = null
    private var frameCounter: FrameRateCounter? = null
    private var fpsReporter: Handler? = null

    val isCarPlayActive: Boolean get() = activeAirPlaySession != null
    val isControllerRunning: Boolean get() = controller != null
    @Volatile private var starting = false
    val isSessionActiveOrConnecting: Boolean
        get() = isCarPlayActive || (
            (starting || controller != null) &&
                latestStatus !is CarPlayStatus.Failed &&
                latestStatus != CarPlayStatus.ControlEnded
        )
    val isWiredControllerRunning: Boolean get() =
        controller != null && currentTransport == CarPlayTransport.WIRED
    val isWiredSessionActiveOrConnecting: Boolean get() =
        currentTransport == CarPlayTransport.WIRED && isSessionActiveOrConnecting

    /** The transport and hotspot mode this session actually reports; the overview reads these, not the saved settings. */
    val reportedTransport: CarPlayTransport get() = currentTransport
    val reportedHotspotMode: WirelessHotspotMode get() = currentHotspotMode

    /** Returns the latest finalized or live in-progress wireless bring-up timing summary line, if any. */
    fun latestWirelessTimingSummary(): String? =
        controller?.currentWirelessTimingSummary() ?: latestWirelessTimingSummary

    private fun recordWirelessTimingSummary(summary: String) {
        latestWirelessTimingSummary = summary
        onTransportDiagnostic(summary)
    }

    fun start(
        widthPixels: Int,
        heightPixels: Int,
        transport: CarPlayTransport = CarPlayTransport.WIRED,
        hotspotMode: WirelessHotspotMode = WirelessHotspotMode.MANUAL,
        existingWifiSsid: String = currentExistingSsid,
        existingWifiPassphrase: String = currentExistingPassphrase,
        displayFps: Int = DEFAULT_DISPLAY_FPS,
        clusterWidthPixels: Int = (widthPixels / 3).coerceAtLeast(1),
        targetBluetoothAddress: String? = null,
        wirelessTimingSeed: WirelessBringupTimings.PreStartSeed? = null,
    ) {
        if (controller != null) {
            onStatus(context.getString(R.string.niplay_session_already_running))
            return
        }
        recordBluetoothLaunchTarget(targetBluetoothAddress)
        synchronized(wheelKeyLogLock) {
            closingSession = false
        }
        starting = true
        latestStatus = null
        if (transport == CarPlayTransport.WIRELESS) {
            latestWirelessTimingSummary = null
        }
        wirelessHandoffFallbackActive = false
        synchronized(recoveryLock) {
            recoveryAttempts = 0
            p2pResetAttemptedInCycle = false
        }
        try {
            startSessionInternal(
                widthPixels = widthPixels,
                heightPixels = heightPixels,
                transport = transport,
                hotspotMode = hotspotMode,
                existingWifiSsid = existingWifiSsid,
                existingWifiPassphrase = existingWifiPassphrase,
                displayFps = displayFps,
                clusterWidthPixels = clusterWidthPixels,
                wirelessTimingSeed = wirelessTimingSeed,
            )
        } finally {
            starting = false
        }
    }

    private fun startSessionInternal(
        widthPixels: Int,
        heightPixels: Int,
        transport: CarPlayTransport,
        hotspotMode: WirelessHotspotMode,
        existingWifiSsid: String,
        existingWifiPassphrase: String,
        displayFps: Int,
        clusterWidthPixels: Int,
        wirelessTimingSeed: WirelessBringupTimings.PreStartSeed? = null,
    ) {
        val isWireless = transport == CarPlayTransport.WIRELESS
        val timingOriginNanos = wirelessTimingSeed?.originNanos ?: routeNanoTime()
        val preStartStages = LinkedHashMap<WirelessBringupTimings.Stage, Long>().apply {
            wirelessTimingSeed?.stages?.let(::putAll)
        }
        val mfiChipPath = mfiChipI2cPath(File(MFI_CHIP_MARKER))
        val useMfiChip = mfiChipPath != null
        val identityDirectory = if (useMfiChip) null else try {
            installIdentity()
        } catch (error: Exception) {
            val message = if (error is LocalMfiAssetsMissingException) {
                R.string.niplay_mfi_identity_missing_format
            } else {
                R.string.niplay_mfi_identity_invalid_format
            }
            val formatted = context.getString(message,
                LocalMfiAuthenticationClient.directory(context).absolutePath)
            if (isWireless) {
                recordWirelessTimingSummary(
                    WirelessBringupTimings.formatOneShotFailure(
                        originNanos = timingOriginNanos,
                        endNanos = routeNanoTime(),
                        stages = preStartStages,
                        blockedAt = WirelessBringupTimings.Stage.SESSION_INIT,
                        reason = if (error is LocalMfiAssetsMissingException) {
                            "mfi_identity_missing"
                        } else {
                            "mfi_identity_invalid"
                        },
                    ),
                )
            }
            failStart(driverMessage = formatted, detail = error.message ?: formatted)
            return
        }

        // Persisted before construction: close/start, a mode change and a new process must not
        // present the car as a new accessory or forget an already paired iPhone. Unreadable saved
        // state is reported as-is: clearing or regenerating it here would silently unpair the iPhone.
        // Loaded before the hotspot and the sink so a failure leaves nothing of this start behind.
        val airPlayIdentity: AirPlayIdentity
        val airPlayPairings: PairingStore
        try {
            airPlayIdentity = Ntda3AirPlayPersistence.loadIdentity(context)
            airPlayPairings = Ntda3AirPlayPersistence.loadPairings(context)
        } catch (error: RuntimeException) {
            // The cause is diagnostic only: driver-facing text stays localised and free of internals.
            Log.w("NiPlay", "Saved AirPlay identity or pairings are unreadable", error)
            val formatted = context.getString(R.string.niplay_airplay_state_unreadable)
            if (isWireless) {
                recordWirelessTimingSummary(
                    WirelessBringupTimings.formatOneShotFailure(
                        originNanos = timingOriginNanos,
                        endNanos = routeNanoTime(),
                        stages = preStartStages,
                        blockedAt = WirelessBringupTimings.Stage.SESSION_INIT,
                        reason = "airplay_state_unreadable",
                    ),
                )
            }
            failStart(driverMessage = formatted, detail = error.message ?: formatted)
            return
        }

        if (isWireless) {
            preStartStages[WirelessBringupTimings.Stage.SESSION_INIT] = routeNanoTime()
        }
        resetFirstFrameTiming()
        // One driver action gets one automatic reconnect (see scheduleReconnect); wired keeps its ladder.
        if (transport == CarPlayTransport.WIRELESS) {
            synchronized(recoveryLock) {
                recoveryAttempts = 0
                p2pResetAttemptedInCycle = false
            }
        }
        currentTransport = transport
        currentHotspotMode = hotspotMode
        currentExistingSsid = existingWifiSsid
        currentExistingPassphrase = existingWifiPassphrase
        if (transport == CarPlayTransport.WIRELESS && hotspotMode == WirelessHotspotMode.EXISTING_WIFI) {
            var lastPrepDetail: String? = null
            if (!HotspotBackendSelector.prepareWifiDirect(resolvedHotspotBackends) { detail ->
                    lastPrepDetail = detail
                    onStatus(context.getString(R.string.niplay_failure_with_guidance,
                        context.getString(R.string.niplay_guidance_existing_wifi), detail))
                }
            ) {
                val guidance = context.getString(R.string.niplay_guidance_existing_wifi)
                recordWirelessTimingSummary(
                    WirelessBringupTimings.formatOneShotFailure(
                        originNanos = timingOriginNanos,
                        endNanos = routeNanoTime(),
                        stages = preStartStages,
                        blockedAt = WirelessBringupTimings.Stage.HOTSPOT_READY,
                        reason = "existing_wifi_prep_failed",
                    ),
                )
                failStart(driverMessage = guidance, detail = lastPrepDetail ?: guidance)
                return
            }
        }
        val hotspot = if (transport == CarPlayTransport.WIRELESS && hotspotMode == WirelessHotspotMode.MANUAL) {
            var lastDetail: String? = null
            try {
                HotspotBackendSelector.start(resolvedHotspotBackends) { detail ->
                    lastDetail = detail
                    onTransportDiagnostic("hotspot fallback: $detail")
                }
            } catch (error: HotspotStartException) {
                val driverMsg = context.getString(R.string.niplay_failure_with_guidance,
                    context.getString(R.string.niplay_guidance_hotspot), lastDetail ?: error.message.orEmpty())
                recordWirelessTimingSummary(
                    WirelessBringupTimings.formatOneShotFailure(
                        originNanos = timingOriginNanos,
                        endNanos = routeNanoTime(),
                        stages = preStartStages,
                        blockedAt = WirelessBringupTimings.Stage.HOTSPOT_READY,
                        reason = "hotspot_start_failed",
                    ),
                )
                failStart(
                    driverMessage = driverMsg,
                    detail = lastDetail ?: error.message ?: driverMsg,
                )
                return
            }
        } else {
            null
        }
        val sessionSettings = settingsProvider()
        activeSettings = sessionSettings
        currentClusterContent = liveClusterContentOverride ?: sessionSettings.clusterContent
        currentDisplayFps = displayFps
        val alignedWidth = alignEvenDisplayPixels(widthPixels)
        val alignedHeight = alignEvenDisplayPixels(heightPixels)
        val baseMain = AirPlayDisplayConfig(alignedWidth, alignedHeight, fps = displayFps)
        val scaledMain = if (sessionSettings.displayScalePercent != Ntda3Settings.DEFAULT_DISPLAY_SCALE_PERCENT &&
            alignedWidth > 0 && alignedHeight > 0
        ) {
            CarPlayDisplayScale.applyPercent(baseMain, sessionSettings.displayScalePercent)
        } else {
            baseMain
        }
        val physicalSize = sessionSettings.carPlaySize.widthMillimeters?.takeIf {
            scaledMain.widthPixels > 0 && scaledMain.heightPixels > 0
        }?.let { targetWidthMm ->
            AirPlayDisplaySettings.resolvePhysicalSizeMm(
                currentWidthPixels = scaledMain.widthPixels,
                currentHeightPixels = scaledMain.heightPixels,
                maximumWidthPixels = scaledMain.widthPixels,
                maximumHeightPixels = scaledMain.heightPixels,
                referenceMillimeters = targetWidthMm,
                basis = AirPlayPhysicalSizeBasis.WIDTH,
            )
        }
        val fixedDockAreas = sessionSettings.dock.edge?.let {
            listOf(
                AirPlayViewArea(
                    scaledMain.widthPixels,
                    scaledMain.heightPixels,
                    dockEdge = AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE,
                ),
                AirPlayViewArea(
                    scaledMain.widthPixels,
                    scaledMain.heightPixels,
                    dockEdge = AirPlayInfoPlist.DOCK_EDGE_BOTTOM,
                ),
            )
        }
        activeSessionHasFixedDockAreas = fixedDockAreas != null
        val configuredMain = scaledMain.copy(
            widthPhysicalMm = physicalSize?.widthMm,
            heightPhysicalMm = physicalSize?.heightMm,
            viewAreas = fixedDockAreas,
            initialViewArea = if (sessionSettings.dock == Ntda3Dock.BOTTOM) 1 else 0,
        )
        val unitMac = deriveUnitMacAddress(unitSerial())
        val airPlayConfig = AirPlayConfig(
            deviceName = "NiPlay",
            deviceId = unitMac,
            btMac = unitMac,
            // Match the modern host and working reference, not the NiPlay release.
            sourceVersion = "950.7.1",
            main = configuredMain,
            cluster = if (sessionSettings.clusterVisible) {
                CarPlayClusterDisplay.config(
                    widthPixels = clusterWidthPixels.coerceAtLeast(1),
                    heightPixels = heightPixels,
                    content = currentClusterContent,
                )
            } else {
                null
            },
            rightHandDrive = sessionSettings.rightHandDrive,
            entertainmentSampleRate = Ntda3AudioProfile.ENTERTAINMENT_SAMPLE_RATE,
            audioLatencies = Ntda3AudioProfile.AUDIO_LATENCIES,
            disableAudioOutput = false,
            microphone = true,
            microphoneOpus = OpusEncoderSupport.isAvailable(),
            manufacturer = "NiPlay",
            model = "Ntda3",
            oemLabel = "NiPlay",
            icons = listOfNotNull(Ntda3AirPlayIcon.load(context, onTransportDiagnostic)),
            videoInCar = sessionSettings.videoInCarEnabled,
            mainBufferedAudio = sessionSettings.mainBufferedAudio,
            speechWithout8And16Khz = sessionSettings.speechWithout8And16Khz,
            callAtCallRate = sessionSettings.callAtCallRate,
        )
        val locationEnabled = sessionSettings.shareLocationToIphone
        val wiredPairingBtMac = if (transport == CarPlayTransport.WIRED && sessionSettings.wiredWirelessPairingEnabled) {
            localBluetoothMacReader()?.also { mac ->
                onTransportDiagnostic("Wired identification advertising local Bluetooth MAC=$mac for wireless pairing")
            } ?: run {
                onTransportDiagnostic("Wired-to-wireless pairing enabled, but local ANW Bluetooth MAC is unavailable")
                null
            }
        } else {
            null
        }
        val runtimeConfig = CarPlayRuntimeConfig(
            mfiTarget = if (useMfiChip) MfiTarget.I2C else MfiTarget.LOCAL,
            linuxI2cPath = mfiChipPath,
            label = "niplay-ntda3",
            hostName = "niplay-ntda3",
            transport = transport,
            wirelessHotspotMode = hotspotMode,
            existingWifiSsid = existingWifiSsid,
            existingWifiPassphrase = existingWifiPassphrase,
            manualHotspotSsid = hotspot?.credentials?.ssid,
            manualHotspotPassphrase = hotspot?.credentials?.passphrase,
            manualHotspotSecurity = hotspot?.credentials?.security ?: ManualHotspotSecurity.WPA2,
            wirelessBluetoothDeviceAddress = (sessionBluetoothTargetAddress ?: sessionSettings.preferredBluetoothAddress).ifBlank { null },
            locationReportingEnabled = locationEnabled,
            // Default to 5 GHz for Wi-Fi Direct (avoids 2.4 GHz coexistence lag with Bluetooth);
            // a radio that cannot do it fails loudly instead of silently dropping to 2.4 GHz.
            wifiP2pPreferredChannel = WifiP2pChannels.AUTO_5_GHZ,
            launchSystemHomeOnHostUiRequest = false,
            identification = Iap2IdentificationConfig(
                name = "NiPlay",
                modelIdentifier = "Ntda3",
                manufacturer = "NiPlay",
                serialNumber = unitSerial(),
                firmwareVersion = BuildConfig.VERSION_NAME,
                hardwareVersion = "1.0",
                carPlayUsbInterfaceNumber = 3,
                wireless = null,
                locationInformationEnabled = locationEnabled,
                vehicleSpeedEnabled = locationEnabled,
                wiredWirelessPairingBluetoothMac = wiredPairingBtMac,
            ),
            maxAutomaticWirelessRestarts = if (hotspotMode == WirelessHotspotMode.WIFI_P2P) {
                WIFI_DIRECT_RECONNECT_BUDGET
            } else {
                AUTOMATIC_RECONNECT_BUDGET
            },
            automaticWirelessRecoveryEnabled = transport == CarPlayTransport.WIRELESS,
        )
        var controllerStartEntered = false
        try {
            val previousMicGate = synchronized(vendorSeamsLock) {
                microphoneGate.also { microphoneGate = null }
            }
            runCatching { previousMicGate?.close() }
            val sink = if (sinkFactory === UNSET_SINK_FACTORY) {
                buildDefaultMediaSink(configuredMain.widthPixels, configuredMain.heightPixels)
            } else {
                sinkFactory(configuredMain.widthPixels, configuredMain.heightPixels)
            }
            this.sink = sink
            frameCounter = FrameRateCounter()
            fpsReporter = Handler(Looper.getMainLooper())
            val mediaEngine = CarPlayMediaEngine(
                FrameCountingMediaSink(sink, frameCounter!!, MAIN_SCREEN_STREAM),
                microphoneEnabled = true,
                onVideoDiagnostic = ::onVideoDiagnostic,
                zeroAudioFormatAsPcm = true,
                onAudioDiagnostic = ::onAudioDiagnostic,
            )
            val controller = if (controllerFactory === UNSET_CONTROLLER_FACTORY) {
                buildDefaultController(
                    runtimeConfig,
                    airPlayConfig,
                    airPlayIdentity,
                    airPlayPairings,
                    sessionListener,
                    mediaEngine,
                    ::reportStatus,
                )
            } else {
                controllerFactory(
                    runtimeConfig,
                    airPlayConfig,
                    airPlayIdentity,
                    airPlayPairings,
                    sessionListener,
                    mediaEngine,
                    ::reportStatus,
                )
            }
            this.controller = controller
            controller.nowPlayingListener = { nowPlaying ->
                requestClusterNowPlaying(nowPlaying.title, nowPlaying.artist, nowPlaying.album)
            }
            val generation = beginRouteSession()
            controller.routeGuidanceListener = { acceptRouteGuidanceFrame(it.messageId, it.payload, generation) }
            currentSurface?.let { sink.setSurface(MAIN_SCREEN_STREAM, it) }
            currentClusterSurface?.let { sink.setSurface(CLUSTER_SCREEN_STREAM, it) }
            controller.attachUi(sessionListener, ::reportStatus)
            if (sessionSettings.videoInCarEnabled) {
                Ntda3VideoInCar.attach(
                    context = context,
                    next = controller,
                    onDiagnostic = onTransportDiagnostic,
                    evaluateParkedProvider = { evaluateParkedState(vehicleSignalsProvider()) },
                )
            }
            val (seamsGeneration, seamsReadyLatch) = beginVendorSeamsGeneration()
            if (isWireless) {
                controller.seedNextWirelessAttempt(
                    WirelessBringupTimings.PreStartSeed(
                        originNanos = timingOriginNanos,
                        stages = preStartStages,
                    ),
                )
                Thread(
                    {
                        initializeVendorKeySeams(
                            seamsGeneration = seamsGeneration,
                            targetController = controller,
                            isWireless = true,
                            readyLatch = seamsReadyLatch,
                        )
                    },
                    "niplay-vendor-seams-$seamsGeneration",
                ).apply {
                    isDaemon = true
                    start()
                }
            } else {
                initializeVendorKeySeams(
                    seamsGeneration = seamsGeneration,
                    targetController = controller,
                    isWireless = false,
                    readyLatch = seamsReadyLatch,
                )
            }
            controllerStartEntered = true
            controller.start()
            scheduleFpsReport()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            val blockedStage = if (controllerStartEntered) {
                WirelessBringupTimings.Stage.BT_GATE
            } else {
                WirelessBringupTimings.Stage.SESSION_INIT
            }
            val failedSummary = if (isWireless) {
                WirelessBringupTimings.formatOneShotFailure(
                    originNanos = timingOriginNanos,
                    endNanos = routeNanoTime(),
                    stages = preStartStages,
                    blockedAt = blockedStage,
                    reason = error.javaClass.simpleName,
                )
            } else {
                null
            }
            try {
                close()
            } catch (cleanupError: Exception) {
                if (cleanupError is InterruptedException) Thread.currentThread().interrupt()
                Log.w("NiPlay", "Failed to clean up after CarPlay startup", cleanupError)
            }
            if (failedSummary != null && latestWirelessTimingSummary == null) {
                recordWirelessTimingSummary(failedSummary)
            }
            val failure = CarPlayStatus.Failed(error.message ?: error.javaClass.simpleName)
            latestStatus = failure
            onStatus(Ntda3StatusText.forStatus(context, failure, currentTransport, currentHotspotMode))
            statusObserver(failure)
        }
    }

    private fun beginVendorSeamsGeneration(): Pair<Long, CountDownLatch> = synchronized(vendorSeamsLock) {
        val next = ++vendorSeamsGeneration
        val latch = CountDownLatch(1)
        vendorSeamsReadyLatch = latch
        pendingAudioSourceSwitch = false
        pendingBluetoothAudioActions.clear()
        pendingClusterNowPlaying = null
        next to latch
    }

    private fun isVendorSeamsGenerationActive(generation: Long): Boolean = synchronized(vendorSeamsLock) {
        !closingSession && generation == vendorSeamsGeneration
    }

    private fun closeRestoreHfpForStaleGenerationLocked(generation: Long): Boolean =
        closedRestoreHfpByGen[generation] ?: true

    private fun awaitVendorSeamsReady(timeoutMillis: Long): Boolean {
        val latch = synchronized(vendorSeamsLock) { vendorSeamsReadyLatch }
        return try {
            latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    internal fun awaitVendorSeamsForTest(timeoutMillis: Long = 3_000L): Boolean =
        awaitVendorSeamsReady(timeoutMillis)

    private fun requestAudioSourceSwitch() {
        val source = synchronized(vendorSeamsLock) {
            if (closingSession) return
            val existing = audioSource
            if (existing == null) {
                pendingAudioSourceSwitch = true
            }
            existing
        }
        source?.switchToAndroidAudio()
    }

    private fun requestAudioSourceRelease() {
        val source = synchronized(vendorSeamsLock) {
            pendingAudioSourceSwitch = false
            audioSource
        }
        source?.releaseAndroidAudio()
    }

    private fun enqueuePendingBluetoothAudioActionLocked(action: PendingBluetoothAudioAction) {
        while (pendingBluetoothAudioActions.size >= MAX_PENDING_BLUETOOTH_AUDIO_ACTIONS) {
            pendingBluetoothAudioActions.removeFirst()
        }
        pendingBluetoothAudioActions.addLast(action)
    }

    private fun requestBluetoothAudioSuppress(reason: String) {
        val btAudio = synchronized(vendorSeamsLock) {
            if (closingSession) return
            val existing = bluetoothAudio
            if (existing == null) {
                enqueuePendingBluetoothAudioActionLocked(PendingBluetoothAudioAction.Suppress(reason))
            }
            existing
        }
        btAudio?.suppressForCarPlay(reason)
    }

    private fun requestBluetoothAudioRestore(restoreHfp: Boolean) {
        val btAudio = synchronized(vendorSeamsLock) {
            if (closingSession) return
            val existing = bluetoothAudio
            if (existing == null) {
                enqueuePendingBluetoothAudioActionLocked(PendingBluetoothAudioAction.Restore(restoreHfp))
            }
            existing
        }
        btAudio?.restoreAfterCarPlay(restoreHfp = restoreHfp)
    }

    private fun requestClusterNowPlaying(title: String?, artist: String?, album: String?) {
        val cluster = synchronized(vendorSeamsLock) {
            if (closingSession) return
            val existing = clusterMediaInfo
            if (existing == null) {
                pendingClusterNowPlaying = Triple(title, artist, album)
            }
            existing
        }
        cluster?.publish(title, artist, album)
    }

    private fun acquireMicrophoneGate(streamKey: String): Boolean {
        val ready = awaitVendorSeamsReady(MICROPHONE_GATE_WAIT_MILLIS)
        val gate = synchronized(vendorSeamsLock) {
            if (closingSession) return false
            microphoneGate
        }
        if (gate != null) return gate.acquire(streamKey)
        if (!ready) {
            onTransportDiagnostic(
                "Microphone gate still initializing after ${MICROPHONE_GATE_WAIT_MILLIS}ms; blocking $streamKey (F60)",
            )
            return false
        }
        return true
    }

    /**
     * Vendor HMI seek keys, VR handoff, reverse sensing, audio/BT seams, microphone gate, and
     * cluster media info live strictly within [seamsGeneration]. On wireless starts this runs off
     * the pre-`controller.start()` critical path; any seam finishing after `close()` or a newer
     * session generation is discarded and closed immediately.
     */
    private fun initializeVendorKeySeams(
        seamsGeneration: Long,
        targetController: CarPlayController,
        isWireless: Boolean,
        readyLatch: CountDownLatch,
    ) {
        try {
            if (!isVendorSeamsGenerationActive(seamsGeneration)) return
            val loader = runCatching { vendorSeams.hsaeLoader(context) }.getOrElse { error ->
                if (!isVendorSeamsGenerationActive(seamsGeneration)) return
                val reason = error.message ?: error.javaClass.simpleName
                onTransportDiagnostic("Microphone gate unavailable: $reason")
                onTransportDiagnostic("HMI key callbacks unavailable: $reason")
                if (vendorSeams.enableVoiceProbe) onTransportDiagnostic("Vendor VR probe unavailable: $reason")
                if (vendorSeams.enableVoiceKeyHandoff) {
                    onTransportDiagnostic("Steering-wheel voice key handoff unavailable: $reason")
                }
                onTransportDiagnostic("Reverse state unavailable: $reason")
                if (isWireless && isVendorSeamsGenerationActive(seamsGeneration)) {
                    targetController.recordWirelessVendorSeamsReady(routeNanoTime())
                }
                return
            }
            if (!isVendorSeamsGenerationActive(seamsGeneration)) return

            val createdGate = runCatching {
                vendorSeams.createMicrophoneGate(loader, onTransportDiagnostic)
            }.getOrElse { error ->
                val reason = error.message ?: error.javaClass.simpleName
                onTransportDiagnostic("Microphone gate unavailable: $reason")
                null
            }
            if (createdGate != null) {
                val accepted = synchronized(vendorSeamsLock) {
                    if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                        microphoneGate = createdGate
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    runCatching { createdGate.close() }
                    return
                }
            }
            if (!isVendorSeamsGenerationActive(seamsGeneration)) return

            val createdHmiKeys = runCatching {
                vendorSeams.createHmiKeys(loader, onTransportDiagnostic, ::dispatchWheelMediaKey).also { it.start() }
            }.getOrElse { error ->
                onTransportDiagnostic("HMI key callbacks unavailable: ${error.message ?: error.javaClass.simpleName}")
                null
            }
            if (createdHmiKeys != null) {
                val hmiAccepted = synchronized(vendorSeamsLock) {
                    if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                        hmiKeys = createdHmiKeys
                        true
                    } else {
                        false
                    }
                }
                if (!hmiAccepted) {
                    runCatching { createdHmiKeys.close() }
                    return
                }
            }

            if (vendorSeams.enableVoiceProbe) {
                val createdProbe = runCatching {
                    vendorSeams.createVoiceProbe(loader, onTransportDiagnostic).also { it.start() }
                }.getOrElse { error ->
                    onTransportDiagnostic("Vendor VR probe unavailable: ${error.message ?: error.javaClass.simpleName}")
                    null
                }
                if (createdProbe != null) {
                    val probeAccepted = synchronized(vendorSeamsLock) {
                        if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                            voiceProbe = createdProbe
                            true
                        } else {
                            false
                        }
                    }
                    if (!probeAccepted) {
                        runCatching { createdProbe.close() }
                        return
                    }
                }
            }

            if (vendorSeams.enableVoiceKeyHandoff) {
                val createdHandoff = runCatching {
                    vendorSeams.createVoiceKeyHandoff(
                        loader,
                        onTransportDiagnostic,
                        { isCarPlayActive },
                        ::onVendorVrDismissed,
                    )
                }.getOrElse { error ->
                    onTransportDiagnostic(
                        "Steering-wheel voice key handoff unavailable: ${error.message ?: error.javaClass.simpleName}",
                    )
                    null
                }
                if (createdHandoff != null) {
                    val started = runCatching { createdHandoff.start() }.getOrElse { error ->
                        onTransportDiagnostic(
                            "Steering-wheel voice key handoff unavailable: ${error.message ?: error.javaClass.simpleName}",
                        )
                        runCatching { createdHandoff.close() }
                        null
                    }
                    if (started != null) {
                        val handoffAccepted = synchronized(vendorSeamsLock) {
                            if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                                voiceKeyHandoff = createdHandoff
                                voiceKeyHandoffStarted = started
                                true
                            } else {
                                false
                            }
                        }
                        if (!handoffAccepted) {
                            runCatching { createdHandoff.close() }
                            return
                        }
                    }
                }
            }

            val createdReverse = runCatching {
                vendorSeams.createReverseStatus(loader, onTransportDiagnostic).also { it.start(::onReverseStateChanged) }
            }.getOrElse { error ->
                onTransportDiagnostic("Reverse state unavailable: ${error.message ?: error.javaClass.simpleName}")
                null
            }
            if (createdReverse != null) {
                val reverseAccepted = synchronized(vendorSeamsLock) {
                    if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                        reverseStatus = createdReverse
                        true
                    } else {
                        false
                    }
                }
                if (!reverseAccepted) {
                    runCatching { createdReverse.close() }
                    return
                }
            }

            val audioStatus: (String) -> Unit = { message ->
                Log.i("NiPlay", message)
                onTransportDiagnostic(message)
            }
            val createdAudioSource = runCatching { vendorSeams.createAudioSource(loader, audioStatus) }.getOrElse { error ->
                audioStatus("Android audio source control unavailable: ${error.message ?: error.javaClass.simpleName}")
                null
            }
            if (createdAudioSource != null) {
                val (accepted, shouldSwitchNow) = synchronized(vendorSeamsLock) {
                    if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                        audioSource = createdAudioSource
                        val pending = pendingAudioSourceSwitch
                        pendingAudioSourceSwitch = false
                        true to pending
                    } else {
                        false to false
                    }
                }
                if (!accepted) {
                    runCatching { createdAudioSource.releaseAndroidAudio() }
                    return
                }
                if (shouldSwitchNow) {
                    createdAudioSource.switchToAndroidAudio()
                }
            }
            if (!isVendorSeamsGenerationActive(seamsGeneration)) return

            val createdBluetoothAudio = runCatching { vendorSeams.createBluetoothAudio(context, audioStatus) }.getOrElse { error ->
                audioStatus("HSAE BT A2DP control unavailable: ${error.message ?: error.javaClass.simpleName}")
                null
            }
            if (createdBluetoothAudio != null) {
                var staleRestoreHfp = true
                val pendingActions: List<PendingBluetoothAudioAction>
                val accepted = synchronized(vendorSeamsLock) {
                    if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                        bluetoothAudio = createdBluetoothAudio
                        pendingActions = pendingBluetoothAudioActions.toList()
                        pendingBluetoothAudioActions.clear()
                        true
                    } else {
                        staleRestoreHfp = closeRestoreHfpForStaleGenerationLocked(seamsGeneration)
                        pendingActions = emptyList()
                        false
                    }
                }
                if (!accepted) {
                    runCatching { createdBluetoothAudio.close(restoreHfp = staleRestoreHfp) }
                    return
                }
                for (action in pendingActions) {
                    if (!isVendorSeamsGenerationActive(seamsGeneration)) break
                    when (action) {
                        is PendingBluetoothAudioAction.Suppress ->
                            createdBluetoothAudio.suppressForCarPlay(action.reason)
                        is PendingBluetoothAudioAction.Restore ->
                            createdBluetoothAudio.restoreAfterCarPlay(restoreHfp = action.restoreHfp)
                    }
                }
            }
            if (!isVendorSeamsGenerationActive(seamsGeneration)) return

            val createdCluster = runCatching {
                vendorSeams.createClusterMediaInfo(context, onTransportDiagnostic)
            }.getOrElse { error ->
                onTransportDiagnostic("Cluster media info unavailable: ${error.message ?: error.javaClass.simpleName}")
                null
            }
            if (createdCluster != null) {
                val (accepted, pendingMedia) = synchronized(vendorSeamsLock) {
                    if (!closingSession && seamsGeneration == vendorSeamsGeneration) {
                        clusterMediaInfo = createdCluster
                        val pending = pendingClusterNowPlaying
                        pendingClusterNowPlaying = null
                        true to pending
                    } else {
                        false to null
                    }
                }
                if (!accepted) return
                if (pendingMedia != null) {
                    createdCluster.publish(pendingMedia.first, pendingMedia.second, pendingMedia.third)
                }
            }

            if (isWireless && isVendorSeamsGenerationActive(seamsGeneration)) {
                targetController.recordWirelessVendorSeamsReady(routeNanoTime())
            }
        } finally {
            readyLatch.countDown()
        }
    }

    /** Reuses the exact key path the touch UI uses: same mapping, same session guards. */
    private fun dispatchWheelMediaKey(keyCode: Int) {
        if (handlesMediaKey(keyCode)) sendMediaKey(keyCode)
    }

    /** Routes a decoded logcat steering-wheel key event into CarPlay while active. */
    internal fun dispatchWheelLogKeyAction(action: HsaeWheelKeyLogReader.WheelKeyAction) {
        if (!isCarPlayActive) return
        when (action) {
            HsaeWheelKeyLogReader.WheelKeyAction.PREVIOUS_TRACK -> {
                if (!wheelMediaDedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_PREVIOUS)) return
                val sent = sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                onTransportDiagnostic("Steering wheel |<< -> CarPlay PREVIOUS sent=$sent")
            }
            HsaeWheelKeyLogReader.WheelKeyAction.NEXT_TRACK -> {
                if (!wheelMediaDedup.shouldDispatch(KeyEvent.KEYCODE_MEDIA_NEXT)) return
                val sent = sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                onTransportDiagnostic("Steering wheel >>| -> CarPlay NEXT sent=$sent")
            }
            HsaeWheelKeyLogReader.WheelKeyAction.SIRI -> {
                val sent = requestSiri()
                onTransportDiagnostic("Steering wheel long-press 📞+🗣️ -> CarPlay requestSiri sent=$sent")
            }
            HsaeWheelKeyLogReader.WheelKeyAction.END_CALL -> {
                val sent = endCall()
                onTransportDiagnostic("Steering wheel 📞(down) -> CarPlay endCall sent=$sent")
            }
            HsaeWheelKeyLogReader.WheelKeyAction.CALL_OR_VOICE_SHORT_PRESS -> {
                if (isInCall()) {
                    lastWheelCallOrVoiceDispatchAtMillis = vendorSeams.wheelKeyNowMillis()
                    val sent = answerCall()
                    onTransportDiagnostic("Steering wheel short-press 📞+🗣️ -> CarPlay answerCall sent=$sent")
                } else if (!voiceKeyHandoffStarted) {
                    val sent = requestSiri()
                    onTransportDiagnostic(
                        "Steering wheel short-press 📞+🗣️ (VR handoff inactive) -> CarPlay requestSiri sent=$sent",
                    )
                } else {
                    voiceKeyHandoff?.onWheelShortPressObserved()
                    onTransportDiagnostic(
                        "Steering wheel short-press 📞+🗣️ deferred to VR handoff with fallback (long-press for instant Siri)",
                    )
                }
            }
        }
    }

    /**
     * Always restores the Android PCM audio route (`audioCard=265`) after vendor iFlytek VR
     * dismisses (since `PlatformAdapterClient` overrides `mainAudioApp = VOICE` / `card=260` on
     * `startVR`), then dispatches CarPlay `answerCall()` / `requestSiri()` unless the logcat
     * reader already handled the same short press.
     */
    internal fun onVendorVrDismissed() {
        val activeSession = synchronized(sessionCallbackLock) {
            if (closingSession) return
            activeAirPlaySession ?: return
        }
        requestAudioSourceSwitch()
        dispatchAudioRouteReassert(VENDOR_VR_AUDIO_REASSERT_DELAY_MILLIS) {
            val stillActive = synchronized(sessionCallbackLock) {
                !closingSession && activeAirPlaySession === activeSession
            }
            if (stillActive) {
                requestAudioSourceSwitch()
            }
        }
        val now = vendorSeams.wheelKeyNowMillis()
        val prior = lastWheelCallOrVoiceDispatchAtMillis
        if (prior != Long.MIN_VALUE && now - prior < WHEEL_VOICE_DEDUP_MILLIS) {
            onTransportDiagnostic("Vendor VR dismissed: audio route restored; call key already dispatched")
            return
        }
        dispatchWheelVoiceOrCallKey()
    }

    private fun dispatchAudioRouteReassert(delayMillis: Long, action: () -> Unit) {
        val custom = scheduleAudioRouteReassert
        if (custom != null) {
            custom(delayMillis, action)
            return
        }
        val executor = synchronized(audioRouteReassertLock) {
            if (closingSession) return
            audioRouteReassertExecutor ?: Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "niplay-vr-audio-reassert").apply { isDaemon = true }
            }.also { audioRouteReassertExecutor = it }
        }
        runCatching { executor.schedule(action, delayMillis, TimeUnit.MILLISECONDS) }
    }

    /** Routes the steering-wheel `📞+🗣️` handoff into CarPlay `answerCall()` or `requestSiri()`. */
    internal fun dispatchWheelVoiceOrCallKey() {
        if (!isCarPlayActive) return
        if (isInCall()) {
            val sent = answerCall()
            onTransportDiagnostic("Steering wheel voice/call key -> CarPlay answerCall sent=$sent")
        } else {
            val sent = requestSiri()
            onTransportDiagnostic("Steering wheel voice/call key -> CarPlay requestSiri sent=$sent")
        }
    }

    /**
     * Leaving reverse needs at most a fresh keyframe: the reverse picture never destroys
     * our Surface (F13), so no reconnect and no Surface change — only the same command the
     * platform's own video-recovery path sends. Entering reverse is diagnostics-only; the
     * vendor owns that screen.
     */
    private fun onReverseStateChanged(state: HsaeReverseStatus.State) {
        if (state != HsaeReverseStatus.State.NOT_IN_REVERSE) return
        val session = activeAirPlaySession ?: return
        val sent = session.sendCommand(mapOf("type" to "forceKeyFrame"))
        onTransportDiagnostic("Reverse exit: keyframe request sent=$sent")
    }

    /**
     * Starts CarPlay only when no matching non-failed session is already active or connecting.
     * Repeated launcher taps, START_WITH_CAR broadcasts, or start actions keep BT/Wi-Di/CarPlay intact.
     */
    fun ensureStarted(
        widthPixels: Int,
        heightPixels: Int,
        transport: CarPlayTransport = currentTransport,
        hotspotMode: WirelessHotspotMode = currentHotspotMode,
        existingWifiSsid: String = currentExistingSsid,
        existingWifiPassphrase: String = currentExistingPassphrase,
        displayFps: Int = DEFAULT_DISPLAY_FPS,
        clusterWidthPixels: Int = (widthPixels / 3).coerceAtLeast(1),
        targetBluetoothAddress: String? = null,
        wirelessTimingSeed: WirelessBringupTimings.PreStartSeed? = null,
    ): Boolean {
        val credentialsChanged = hotspotMode == WirelessHotspotMode.EXISTING_WIFI &&
            (existingWifiSsid != currentExistingSsid || existingWifiPassphrase != currentExistingPassphrase)
        val sameConfig = controller != null &&
            transport == currentTransport &&
            (transport != CarPlayTransport.WIRELESS || (hotspotMode == currentHotspotMode && !credentialsChanged))
        if (sameConfig && (isCarPlayActive || (latestStatus !is CarPlayStatus.Failed && latestStatus != CarPlayStatus.ControlEnded))) {
            return false
        }
        reconnect(
            widthPixels = widthPixels,
            heightPixels = heightPixels,
            transport = transport,
            hotspotMode = hotspotMode,
            existingWifiSsid = existingWifiSsid,
            existingWifiPassphrase = existingWifiPassphrase,
            displayFps = displayFps,
            clusterWidthPixels = clusterWidthPixels,
            targetBluetoothAddress = targetBluetoothAddress,
            wirelessTimingSeed = wirelessTimingSeed,
        )
        return true
    }

    fun reconnect(
        widthPixels: Int,
        heightPixels: Int,
        transport: CarPlayTransport = currentTransport,
        hotspotMode: WirelessHotspotMode = currentHotspotMode,
        existingWifiSsid: String = currentExistingSsid,
        existingWifiPassphrase: String = currentExistingPassphrase,
        displayFps: Int = DEFAULT_DISPLAY_FPS,
        clusterWidthPixels: Int = (widthPixels / 3).coerceAtLeast(1),
        targetBluetoothAddress: String? = null,
        wirelessTimingSeed: WirelessBringupTimings.PreStartSeed? = null,
    ) {
        val credentialsChanged = hotspotMode == WirelessHotspotMode.EXISTING_WIFI &&
            (existingWifiSsid != currentExistingSsid || existingWifiPassphrase != currentExistingPassphrase)
        if (transport != currentTransport || hotspotMode != currentHotspotMode || credentialsChanged) {
            close(awaitControllerTeardown = true, restoreBluetoothHfp = false)
        }
        currentTransport = transport
        currentHotspotMode = hotspotMode
        currentExistingSsid = existingWifiSsid
        currentExistingPassphrase = existingWifiPassphrase
        val current = controller
        if (current == null) {
            start(
                widthPixels,
                heightPixels,
                transport,
                hotspotMode,
                existingWifiSsid,
                existingWifiPassphrase,
                displayFps,
                clusterWidthPixels,
                targetBluetoothAddress = targetBluetoothAddress,
                wirelessTimingSeed = wirelessTimingSeed,
            )
        } else {
            recordBluetoothLaunchTarget(targetBluetoothAddress)
            wirelessHandoffFallbackActive = false
            // A manual retry always runs; restore the automatic attempt budget.
            synchronized(recoveryLock) {
                recoveryGeneration++
                recoveryAttempts = 0
                p2pResetAttemptedInCycle = false
            }
            if (latestStatus is CarPlayStatus.Failed || latestStatus == CarPlayStatus.ControlEnded) {
                latestStatus = null
            }
            resetFirstFrameTiming()
            if (transport == CarPlayTransport.WIRELESS && wirelessTimingSeed != null) {
                current.seedNextWirelessAttempt(wirelessTimingSeed)
            }
            onStatus(context.getString(R.string.niplay_reconnecting_iphone))
            current.reconnectIphone()
        }
    }

    /** Explicitly restarts the session from scratch so next-connection AirPlay/audio settings take effect. */
    fun forceReconnect(
        widthPixels: Int,
        heightPixels: Int,
        transport: CarPlayTransport = currentTransport,
        hotspotMode: WirelessHotspotMode = currentHotspotMode,
        existingWifiSsid: String = currentExistingSsid,
        existingWifiPassphrase: String = currentExistingPassphrase,
        displayFps: Int = currentDisplayFps,
        clusterWidthPixels: Int = (widthPixels / 3).coerceAtLeast(1),
        targetBluetoothAddress: String? = null,
        wirelessTimingSeed: WirelessBringupTimings.PreStartSeed? = null,
    ) {
        close(awaitControllerTeardown = true, restoreBluetoothHfp = false)
        start(
            widthPixels,
            heightPixels,
            transport,
            hotspotMode,
            existingWifiSsid,
            existingWifiPassphrase,
            displayFps,
            clusterWidthPixels,
            targetBluetoothAddress = targetBluetoothAddress,
            wirelessTimingSeed = wirelessTimingSeed,
        )
    }

    internal fun recordBluetoothLaunchTarget(targetBluetoothAddress: String?) {
        val trimmed = targetBluetoothAddress?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            sessionBluetoothTargetAddress = trimmed
            pendingLaunchHint.set(AnwBluetoothLaunchHint(trimmed, clockMillis()))
        } else {
            pendingLaunchHint.set(null)
        }
    }

    internal fun consumeBluetoothLaunchHint(): AnwBluetoothLaunchHint? = pendingLaunchHint.getAndSet(null)

    internal fun currentSessionBluetoothTargetAddress(): String? = sessionBluetoothTargetAddress

    /** Sets [p2pResetAttemptedInCycle] to allow at most one Wi-Fi reset per connect/recovery cycle. */
    private fun tryConsumeP2pResetBudget(): Boolean = synchronized(recoveryLock) {
        if (p2pResetAttemptedInCycle) return false
        p2pResetAttemptedInCycle = true
        return true
    }

    private fun failStart(
        driverMessage: String,
        detail: String = driverMessage,
        wifiResetRequired: Boolean = false,
    ) {
        val failure = CarPlayStatus.Failed(detail, wifiResetRequired = wifiResetRequired)
        latestStatus = failure
        onStatus(driverMessage)
        statusObserver(failure)
    }

    internal fun prepareWifiP2pForController(
        isCancelled: () -> Boolean,
        diagnostic: (String) -> Unit,
    ) {
        var lastDetail: String? = null
        val report: (String) -> Unit = { detail ->
            lastDetail = detail
            Log.i("NiPlay", detail)
            diagnostic(detail)
            onTransportDiagnostic(detail)
        }
        if (!HotspotBackendSelector.prepareWifiDirect(resolvedHotspotBackends, report)) {
            throw IOException(lastDetail ?: context.getString(R.string.niplay_guidance_wifi_direct))
        }
        if (isCancelled()) throw InterruptedIOException("Hotspot startup cancelled")
        val ready = HotspotBackendSelector.ensureWifiP2pReady(
            backends = resolvedHotspotBackends,
            p2pStateReader = p2pStateReader,
            onDiagnostic = report,
            allowReset = ::tryConsumeP2pResetBudget,
            settleTimeoutMillis = p2pRecoveryConfig.settleTimeoutMillis,
            recoveryTimeoutMillis = p2pRecoveryConfig.recoveryTimeoutMillis,
            pollMillis = p2pRecoveryConfig.pollMillis,
            isCancelled = isCancelled,
        )
        if (isCancelled()) throw InterruptedIOException("Hotspot startup cancelled")
        if (!ready) {
            throw IOException(
                lastDetail ?: "Wi-Fi P2P remained disabled after a single Wi-Fi reset",
                P2pResetRequiredException(),
            )
        }
    }

    private fun buildDefaultController(
        runtime: CarPlayRuntimeConfig,
        airPlay: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        listener: AirPlaySessionListener,
        media: CarPlayMediaEngine,
        report: (CarPlayStatus) -> Unit,
    ): CarPlayController {
        // ANW role comes from ANW_BT_MODE_OVERRIDE_PATH when set, else the default role ladder.
        // Bound lazily on first wireless use so cold-boot AMS congestion never blocks or crashes
        // controller construction and can flow through bounded wireless recovery.
        // On non-NTDA3 Android 5.0+ devices (e.g. phone test rigs) that lack AnwSdkService and
        // expose a standard BluetoothAdapter, fall back to CarPlayController's standard stack.
        val useStandardBluetooth = shouldUseStandardAndroidBluetooth(context)
        val directBluetooth = if (useStandardBluetooth) {
            onTransportDiagnostic("ANW service absent on API ${Build.VERSION.SDK_INT}; using standard Android Bluetooth")
            null
        } else {
            AnwSocketClient(
                context = context,
                mode = selectAnwBluetoothMode(),
                onStatus = onTransportDiagnostic,
                clockMillis = clockMillis,
                preferredAddress = { settingsProvider().preferredBluetoothAddress },
                sessionTargetAddress = { sessionBluetoothTargetAddress },
                consumeLaunchHint = ::consumeBluetoothLaunchHint,
            )
        }
        val locationProvider = if (runtime.locationReportingEnabled) {
            VehicleSpeedLocationProvider(
                AndroidCarPlayLocationProvider(context),
                Ntda3VehicleSpeedSource(vehicleSignalsProvider),
                log = onTransportDiagnostic,
            )
        } else {
            null
        }
        try {
            return CarPlayController(
                context = context,
                config = runtime,
                airPlayConfig = airPlay,
                identity = identity,
                pairings = pairings,
                listener = listener,
                media = media,
                reportStatus = report,
                loadPairRecord = { Ntda3AirPlayPersistence.loadLockdownRecord(context) },
                savePairRecord = { Ntda3AirPlayPersistence.saveLockdownRecord(context, it) },
                clearPairRecord = { Ntda3AirPlayPersistence.clearLockdownRecord(context) },
                locationProvider = locationProvider,
                directBluetooth = directBluetooth,
                prepareWifiP2p = if (runtime.transport == CarPlayTransport.WIRELESS &&
                    runtime.wirelessHotspotMode == WirelessHotspotMode.WIFI_P2P
                ) {
                    ::prepareWifiP2pForController
                } else {
                    null
                },
                onWirelessAutoReconnecting = { _, _, _ ->
                    resetFirstFrameTiming()
                    onStatus(context.getString(R.string.niplay_reconnecting_iphone))
                },
                wirelessTimings = WirelessBringupTimings(nanoTime = routeNanoTime),
            )
        } catch (error: Throwable) {
            runCatching { directBluetooth?.close() }
            throw error
        }
    }

    internal fun shouldUseStandardAndroidBluetooth(
        hasAnwService: Boolean,
        hasStandardBluetoothAdapter: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = !hasAnwService && hasStandardBluetoothAdapter && sdkInt >= Build.VERSION_CODES.LOLLIPOP

    internal fun shouldUseStandardAndroidBluetooth(context: Context): Boolean {
        val hasAnw = runCatching {
            context.packageManager.resolveService(
                Intent(AnwSocketClient.ACTION).setPackage("com.anwsdk.service"),
                0,
            ) != null
        }.getOrDefault(false)
        val hasStandardAdapter = runCatching {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter() != null
        }.getOrDefault(false)
        return shouldUseStandardAndroidBluetooth(
            hasAnwService = hasAnw,
            hasStandardBluetoothAdapter = hasStandardAdapter,
            sdkInt = Build.VERSION.SDK_INT,
        )
    }

    private fun buildDefaultMediaSink(width: Int, height: Int): AndroidMediaSink {
        val settings = activeSettings
        val bufferMs = if (currentTransport == CarPlayTransport.WIRED) {
            Ntda3SettingsStore.sanitizeWiredBufferMs(settings.wiredMediaBufferMs)
        } else {
            MediaAudioBuffer.sanitizeWireless(settings.wirelessMediaBufferMs)
        }
        return AndroidMediaSink(
            surface = null,
            videoWidth = width,
            videoHeight = height,
            context = context,
            audioFocusEnabled = settings.audioFocusEnabled,
            audioFocusAutoYield = settings.audioFocusAutoYield,
            navigationPromptAudioFocus = settings.navigationPromptFocus,
            navigationAttenuationDb = settings.navigationAttenuationDb,
            mediaBufferMillis = bufferMs,
            callEchoCancellation = settings.callEchoCancellation,
            callVoiceFilter = settings.callVoiceFilter,
            mainVideoFrameRate = currentDisplayFps,
            onAudioDiagnostic = onTransportDiagnostic,
            navigationStreamType = android.media.AudioManager.STREAM_MUSIC,
            dedicatedOutputThread = true,
            speakerphoneCallsOnMedia = true,
            onTelephonyAudioStarted = ::onTelephonyAudioStarted,
            beforeMicrophoneStart = { id, _ ->
                acquireMicrophoneGate("${id.type}:${id.audioType}")
            },
            onMicrophoneReleased = { id ->
                synchronized(vendorSeamsLock) { microphoneGate }?.release("${id.type}:${id.audioType}")
            },
        )
    }

    fun setNightMode(night: Boolean): Boolean {
        desiredNightMode = night
        if (!isCarPlayActive) return false
        return controller?.setNightMode(night) ?: false
    }

    fun setNavigationAttenuationDb(db: Int) {
        sink?.setNavigationAttenuationDb(db)
    }

    internal fun applyLiveDock(dock: Ntda3Dock): Boolean {
        if (!isCarPlayActive || !activeSessionHasFixedDockAreas || dock.edge == null) return false
        val index = if (dock == Ntda3Dock.BOTTOM) 1 else 0
        return controller?.showViewArea(index) ?: false
    }

    fun sendTouch(contacts: List<AirPlayContact>): Boolean =
        controller?.sendTouch(contacts) ?: false

    fun handlesMediaKey(keyCode: Int): Boolean =
        CarPlayMediaButton.forCarPlayWindow(keyCode, isCarPlayActive, isInCall()) != null

    fun sendMediaKey(keyCode: Int): Boolean {
        val index = CarPlayMediaButton.forCarPlayWindow(keyCode, isCarPlayActive, isInCall()) ?: return false
        if (Ntda3VideoInCar.isPlayerVisible() && Ntda3VideoInCar.onMediaKey(index)) {
            return true
        }
        return controller?.sendMediaButton(index) ?: false
    }

    private fun isInCall(): Boolean = controller?.isInCall() ?: false

    fun sendBack(): Boolean = controller?.sendKnob(AirPlayKnobState(back = true)) ?: false

    internal fun acceptRouteGuidanceFrame(messageId: Int, payload: ByteArray) {
        val generation = synchronized(routeLock) { routeGeneration }
        acceptRouteGuidanceFrame(messageId, payload, generation)
    }

    private fun acceptRouteGuidanceFrame(messageId: Int, payload: ByteArray, generation: Long) {
        synchronized(routeLock) {
            if (generation != routeGeneration) return
            routeGuidance.accept(messageId, payload)
            publishTurnGuidanceLocked()
        }
    }

    private fun beginRouteSession(): Long = synchronized(routeLock) {
        routeGeneration++
        turnRefreshScheduledGeneration = -1L
        routeGuidance.clear()
        publishedTurnGuidance = null
        onTurnGuidance(null)
        routeGeneration
    }

    private fun scheduleTurnGuidanceRefresh(generation: Long) {
        scheduleTurnRefresh(1_000L) {
            val active = synchronized(routeLock) {
                if (generation != routeGeneration || controller == null) {
                    if (turnRefreshScheduledGeneration == generation) {
                        turnRefreshScheduledGeneration = -1L
                    }
                    false
                } else {
                    publishTurnGuidanceLocked()
                    val keepRefreshing = publishedTurnGuidance != null
                    if (!keepRefreshing && turnRefreshScheduledGeneration == generation) {
                        turnRefreshScheduledGeneration = -1L
                    }
                    keepRefreshing
                }
            }
            if (active) scheduleTurnGuidanceRefresh(generation)
        }
    }

    private fun publishTurnGuidanceLocked() {
        val next = routeGuidance.currentApple()?.let(ClusterTurnGuidance::from)
        if (next != null && controller != null && turnRefreshScheduledGeneration != routeGeneration) {
            turnRefreshScheduledGeneration = routeGeneration
            scheduleTurnGuidanceRefresh(routeGeneration)
        }
        if (next == publishedTurnGuidance) return
        publishedTurnGuidance = next
        // Nonblocking UI handoff: keeping this inside the lock orders it before a later close(null).
        onTurnGuidance(next)
    }

    fun showClusterContent(content: CarPlayClusterDisplay.Content, onComplete: (Boolean) -> Unit = {}) {
        val current = controller
        if (current == null) {
            onComplete(false)
            return
        }
        current.showDashboardContent(content.url) { delivered ->
            if (delivered) {
                liveClusterContentOverride = content
                currentClusterContent = content
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onComplete(delivered)
            } else {
                Handler(Looper.getMainLooper()).post { onComplete(delivered) }
            }
        }
    }

    fun attachClusterSurface(surface: Surface) {
        currentClusterSurface = surface
        sink?.setSurface(CLUSTER_SCREEN_STREAM, surface)
    }

    fun clearClusterSurface(surface: Surface) {
        if (currentClusterSurface === surface) currentClusterSurface = null
        val detach = sink?.beginSurfaceDetach(surface, false) ?: return
        if (!detach.await()) onStatus(context.getString(R.string.niplay_cluster_detach_failed))
    }

    fun attachSurface(surface: Surface) {
        currentSurface = surface
        sink?.setSurface(MAIN_SCREEN_STREAM, surface)
    }

    fun clearSurface(surface: Surface) {
        if (currentSurface === surface) currentSurface = null
        val detach = sink?.beginSurfaceDetach(surface, false) ?: return
        if (!detach.await()) onStatus(context.getString(R.string.niplay_surface_detach_failed))
    }

    fun stopForReconnect(restoreBluetoothHfp: Boolean = false) =
        close(
            awaitControllerTeardown = Looper.myLooper() != Looper.getMainLooper(),
            restoreBluetoothHfp = restoreBluetoothHfp,
        )

    fun close() = close(awaitControllerTeardown = Looper.myLooper() != Looper.getMainLooper())

    private fun close(awaitControllerTeardown: Boolean, restoreBluetoothHfp: Boolean = true) {
        synchronized(wheelKeyLogLock) {
            closingSession = true
        }
        synchronized(recoveryLock) {
            recoveryGeneration++
        }
        synchronized(routeLock) {
            routeGeneration++
            turnRefreshScheduledGeneration = -1L
            routeGuidance.clear()
            publishedTurnGuidance = null
            onTurnGuidance(null)
        }
        val hmiKeysToClose: HsaeHmiKeys?
        val voiceProbeToClose: HsaeVoiceProbe?
        val voiceKeyHandoffToClose: HsaeVoiceKeyHandoff?
        val reverseStatusToClose: HsaeReverseStatus?
        val audioSourceToClose: HsaeAudioSource?
        val bluetoothAudioToClose: HsaeBluetoothAudio?
        synchronized(vendorSeamsLock) {
            val closingGen = vendorSeamsGeneration
            closedRestoreHfpByGen[closingGen] = restoreBluetoothHfp
            while (closedRestoreHfpByGen.size > 8) {
                val oldestKey = closedRestoreHfpByGen.keys.firstOrNull() ?: break
                closedRestoreHfpByGen.remove(oldestKey)
            }
            vendorSeamsGeneration++
            vendorSeamsReadyLatch.countDown()
            pendingAudioSourceSwitch = false
            pendingBluetoothAudioActions.clear()
            pendingClusterNowPlaying = null
            hmiKeysToClose = hmiKeys.also { hmiKeys = null }
            voiceProbeToClose = voiceProbe.also { voiceProbe = null }
            voiceKeyHandoffToClose = voiceKeyHandoff.also { voiceKeyHandoff = null }
            voiceKeyHandoffStarted = false
            reverseStatusToClose = reverseStatus.also { reverseStatus = null }
            audioSourceToClose = audioSource.also { audioSource = null }
            bluetoothAudioToClose = bluetoothAudio.also { bluetoothAudio = null }
            clusterMediaInfo = null
        }
        runCatching { hmiKeysToClose?.close() }
        runCatching { voiceProbeToClose?.close() }
        runCatching { voiceKeyHandoffToClose?.close() }
        lastWheelCallOrVoiceDispatchAtMillis = Long.MIN_VALUE
        runCatching { reverseStatusToClose?.close() }
        runCatching { audioSourceToClose?.releaseAndroidAudio() }
        runCatching { bluetoothAudioToClose?.close(restoreHfp = restoreBluetoothHfp) }
        fpsReporter?.removeCallbacksAndMessages(null)
        fpsReporter = null
        frameCounter?.reset()
        frameCounter = null
        var controllerFailure: Throwable? = null
        try {
            val closingController = controller
            if (closingController != null) {
                Ntda3VideoInCar.detach(closingController)
            }
            closingController?.routeGuidanceListener = null
            closingController?.nowPlayingListener = null
            closingController?.close()
            closingController?.latestWirelessTimingSummary()?.let { latestWirelessTimingSummary = it }
            if (closingController != null && awaitControllerTeardown &&
                !closingController.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS)
            ) {
                Log.w("NiPlay", "Timed out waiting for previous CarPlay controller teardown")
            }
        } catch (error: Throwable) {
            controllerFailure = error
            throw error
        } finally {
            try {
                sink?.close()
            } catch (error: Throwable) {
                val prior = controllerFailure
                if (prior == null) throw error
                if (error !== prior) prior.addSuppressed(error)
            } finally {
                // Close wheel-key logcat reader strictly after controller teardown so a concurrent
                // onSessionActive() cannot spawn a leaked logcat process during close().
                val readerToClose = synchronized(wheelKeyLogLock) {
                    wheelKeyLogReader.also { wheelKeyLogReader = null }
                }
                runCatching { readerToClose?.close() }
                // Restore vendor wake record strictly after every AudioRecord inside sink has closed.
                val micGateToClose = synchronized(vendorSeamsLock) {
                    microphoneGate.also { microphoneGate = null }
                }
                runCatching { micGateToClose?.close() }
                val reassertExecutorToClose = synchronized(audioRouteReassertLock) {
                    audioRouteReassertExecutor.also { audioRouteReassertExecutor = null }
                }
                runCatching { reassertExecutorToClose?.shutdownNow() }
                starting = false
                sessionBluetoothTargetAddress = null
                pendingLaunchHint.set(null)
                controller = null
                sink = null
                activeAirPlaySession = null
                latestStatus = null
                activeSessionHasFixedDockAreas = false
                wirelessHandoffFallbackActive = false
                synchronized(recoveryLock) { recoveryGeneration++ }
            }
        }
    }

    internal fun onVideoDiagnostic(type: Int, message: String) {
        if (type == CLUSTER_SCREEN_STREAM && message == "first frame rendered" && !isClusterFirstFrameReported) {
            isClusterFirstFrameReported = true
            onStatus(context.getString(R.string.niplay_cluster_first_frame_format,
                SystemClock.elapsedRealtime() - startedAt))
            return
        }
        val formatted = context.getString(
            R.string.niplay_video_diagnostic_format,
            context.getString(
                if (type == CLUSTER_SCREEN_STREAM) R.string.niplay_stream_cluster
                else R.string.niplay_stream_main,
            ),
            message,
        )
        if (message.startsWith("video stats ")) {
            onTransportDiagnostic(formatted)
            return
        }
        // Everything else (decoder failures, black-screen causes, re-render after a
        // reconfiguration) used to be dropped here, leaving only a blank screen.
        onStatus(formatted)
    }

    internal fun onAudioDiagnostic(type: Int, message: String) {
        val formatted = "Audio (stream $type): $message"
        Log.i("NiPlay", formatted)
        onStatus(formatted)
    }

    /** Re-asserts Android audio source and BT A2DP/HFP suppression when returning to foreground mid-session. */
    fun reassertAudioRoutingIfActive() {
        if (activeAirPlaySession == null) return
        Log.i("NiPlay", "Foreground reasserting CarPlay audio routing")
        requestAudioSourceSwitch()
        requestBluetoothAudioSuppress("foreground")
    }

    internal fun onTelephonyAudioStarted() {
        Log.i("NiPlay", "CarPlay telephony stream started; verifying Android PCM route and BT suppression")
        requestAudioSourceSwitch()
        if (!wirelessHandoffFallbackActive) {
            requestBluetoothAudioSuppress("telephony-start")
        }
    }

    /** True only when the request was queued on the active session; the iPhone may still ignore it. */
    fun requestSiri(): Boolean = controller?.requestSiri() ?: false

    /** Answers the ringing call on the iPhone (telephony Hook Switch). */
    fun answerCall(): Boolean = controller?.answerCall() ?: false

    /** Ends the active call or declines the ringing one (telephony Drop). */
    fun endCall(): Boolean = controller?.endCall() ?: false

    private fun scheduleFpsReport() {
        val reporter = fpsReporter ?: return
        reporter.postDelayed({
            frameCounter?.reportLine("Main video arrivals")?.let(onTransportDiagnostic)
            if (controller != null) scheduleFpsReport()
        }, FPS_REPORT_MILLIS)
    }

    /**
     * Observes the structured connection status for the overview card. Reporting only: the
     * observer can never change what the session does.
     */
    fun observeStatus(observer: (CarPlayStatus) -> Unit) {
        statusObserver = observer
    }

    private fun reportStatus(status: CarPlayStatus) {
        if (currentTransport == CarPlayTransport.WIRELESS) {
            when (status) {
                CarPlayStatus.WirelessActive -> {
                    wirelessHandoffFallbackActive = false
                    synchronized(recoveryLock) {
                        recoveryGeneration++
                        recoveryAttempts = 0
                        p2pResetAttemptedInCycle = false
                    }
                    requestBluetoothAudioSuppress("wireless-handoff-complete")
                }
                CarPlayStatus.WirelessActiveFallback -> {
                    wirelessHandoffFallbackActive = true
                    synchronized(recoveryLock) {
                        recoveryGeneration++
                        recoveryAttempts = 0
                        p2pResetAttemptedInCycle = false
                    }
                    onTransportDiagnostic(
                        "Wireless fallback active; skipping HFP disconnect to preserve Bluetooth iAP2 control",
                    )
                }
                else -> Unit
            }
        }
        latestStatus = status
        onStatus(Ntda3StatusText.forStatus(context, status, currentTransport, currentHotspotMode))
        if (currentTransport == CarPlayTransport.WIRELESS) {
            if (!closingSession && (status is CarPlayStatus.Failed || status == CarPlayStatus.ControlEnded)) {
                requestBluetoothAudioRestore(restoreHfp = true)
            }
        } else if (Ntda3RecoveryPolicy.shouldRecover(status)) {
            scheduleReconnect()
        }
        // Last: a broken UI observer must never swallow the status text or the recovery attempt.
        statusObserver(status)
    }

    /**
     * Automatic recovery stays bounded for wireless: one attempt per manual start or per real
     * session, except Wi-Fi Direct whose first iPhone negotiation often times out once — it gets
     * two. Wired keeps its ladder.
     */
    private fun resetFirstFrameTiming() {
        startedAt = SystemClock.elapsedRealtime()
        isFirstFrameReported = false
        isClusterFirstFrameReported = false
    }

    private fun scheduleReconnect(): Boolean {
        val generation: Int
        val delay: Long
        synchronized(recoveryLock) {
            if (closingSession || currentTransport == CarPlayTransport.WIRELESS) return false
            if (recoveryAttempts >= WIRED_AUTOMATIC_RECONNECT_BUDGET) return false
            delay = when (++recoveryAttempts) {
                1 -> 2_000L
                2 -> 5_000L
                else -> 10_000L
            }
            generation = ++recoveryGeneration
        }
        scheduleRecovery(delay) {
            synchronized(recoveryLock) {
                // A superseded attempt is a pure no-op: it may not touch the newer attempt's budget.
                val currentController = controller
                if (!closingSession &&
                    generation == recoveryGeneration &&
                    currentController != null &&
                    activeAirPlaySession == null &&
                    !currentController.isAutomaticWirelessRestartExhausted()
                ) {
                    resetFirstFrameTiming()
                    onStatus(context.getString(R.string.niplay_reconnecting_iphone))
                    currentController.recoverIphoneAutomatically()
                }
            }
        }
        return true
    }

    private val sessionListener = object : AirPlaySessionListener {
        override val wantsTrace: Boolean get() = false

        override fun onSessionActive(session: AirPlaySession) {
            val statusToEmit = synchronized(sessionCallbackLock) {
                if (closingSession) return@synchronized Pair(false, null as CarPlayStatus?)
                activeAirPlaySession = session
                desiredNightMode?.let { session.setNightMode(it) }
                // Enable IMX6 Android PCM audio route (USB_MUSIC -> MCU mode 3 + sound card ioctls).
                requestAudioSourceSwitch()
                if (currentTransport != CarPlayTransport.WIRELESS) {
                    // Wired CarPlay owns audio immediately; wireless defers HFP disconnect and
                    // recovery-budget refund until Type-130 tunnel handoff completes (or disableBluetooth).
                    requestBluetoothAudioSuppress("session-active")
                    synchronized(recoveryLock) {
                        recoveryGeneration++
                        recoveryAttempts = 0
                        p2pResetAttemptedInCycle = false
                    }
                }
                val generation = beginRouteSession()
                controller?.routeGuidanceListener = { acceptRouteGuidanceFrame(it.messageId, it.payload, generation) }
                val oldReader = synchronized(wheelKeyLogLock) {
                    wheelKeyLogReader.also { wheelKeyLogReader = null }
                }
                runCatching { oldReader?.close() }
                if (vendorSeams.enableWheelKeyLogReader) {
                    val reader = vendorSeams.createWheelKeyLogReader(
                        context,
                        onTransportDiagnostic,
                        { isCarPlayActive },
                        ::dispatchWheelLogKeyAction,
                    )
                    val shouldStart = synchronized(wheelKeyLogLock) {
                        if (closingSession || activeAirPlaySession !== session) {
                            false
                        } else {
                            wheelKeyLogReader = reader
                            true
                        }
                    }
                    if (shouldStart) {
                        reader.start()
                    } else {
                        runCatching { reader.close() }
                    }
                }
                if (currentTransport == CarPlayTransport.WIRELESS) {
                    if (latestStatus == null || latestStatus is CarPlayStatus.Failed || latestStatus == CarPlayStatus.ControlEnded) {
                        latestStatus = CarPlayStatus.RunningWireless
                    }
                    Pair(true, null)
                } else {
                    latestStatus = CarPlayStatus.RunningControl
                    Pair(true, CarPlayStatus.RunningControl)
                }
            }
            if (!statusToEmit.first) return
            onStatus(context.getString(R.string.niplay_carplay_session_active))
            statusToEmit.second?.let(statusObserver)
        }

        override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
            if (isBluetoothHandoffCommand(type)) {
                onStatus("CarPlay requested Bluetooth handoff: $type")
                requestBluetoothAudioSuppress("command:$type")
            } else {
                onTransportDiagnostic("CarPlay command: $type keys=${params.keys.sorted().joinToString(",")}")
            }
        }

        override fun onSessionEnded(session: AirPlaySession) {
            val shouldNotify = synchronized(sessionCallbackLock) {
                if (activeAirPlaySession !== session) return@synchronized false
                activeAirPlaySession = null
                wirelessHandoffFallbackActive = false
                isFirstFrameReported = false
                isClusterFirstFrameReported = false
                val readerToClose = synchronized(wheelKeyLogLock) {
                    wheelKeyLogReader.also { wheelKeyLogReader = null }
                }
                runCatching { readerToClose?.close() }
                requestAudioSourceRelease()
                val willAutoRecover = if (currentTransport == CarPlayTransport.WIRELESS) {
                    !closingSession && (controller?.willRecoverWirelessAutomatically() == true)
                } else {
                    !closingSession && scheduleReconnect()
                }
                requestBluetoothAudioRestore(restoreHfp = !willAutoRecover)
                synchronized(routeLock) {
                    routeGeneration++
                    turnRefreshScheduledGeneration = -1L
                    routeGuidance.clear()
                    publishedTurnGuidance = null
                    onTurnGuidance(null)
                }
                latestStatus = CarPlayStatus.ControlEnded
                true
            }
            if (shouldNotify) {
                onStatus(context.getString(R.string.niplay_carplay_session_ended))
                statusObserver(CarPlayStatus.ControlEnded)
            }
        }

        override fun onVideoFrameRendered(session: AirPlaySession) {
            if (isFirstFrameReported) return
            isFirstFrameReported = true
            onFirstFrame(SystemClock.elapsedRealtime() - startedAt)
        }

        override fun onTransportError(message: String) {
            val failure = CarPlayStatus.Failed(message)
            latestStatus = failure
            onStatus(Ntda3StatusText.forStatus(context, failure, currentTransport, currentHotspotMode))
            if (currentTransport == CarPlayTransport.WIRELESS) {
                val willAutoRecover = !closingSession && (controller?.willRecoverWirelessAutomatically() == true)
                if (!closingSession && !willAutoRecover) {
                    requestBluetoothAudioRestore(restoreHfp = true)
                }
            } else if (!closingSession) {
                scheduleReconnect()
            }
            statusObserver(failure)
        }

        override fun onDebugLog(message: String) {
            if (message.startsWith("Existing Wi-Fi attached")) {
                Log.i("NiPlay", message)
                onStatus(context.getString(R.string.niplay_existing_wifi_attached,
                    message.substringAfter("iface=", "").substringBefore(' ')))
            } else if (message.startsWith(WirelessBringupTimings.DIAGNOSTIC_PREFIX + " ")) {
                recordWirelessTimingSummary(message)
            } else if (
                message.startsWith("video in car ") ||
                message.startsWith("airplay /info videoInCar=") ||
                message.startsWith("airplay video ")
            ) {
                onTransportDiagnostic(message)
            }
        }

        override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
            onStatus(context.getString(R.string.niplay_iphone_device_format, info.name, info.model))
        }

        override fun onHostUiRequested(session: AirPlaySession) {
            onHostUiRequested()
        }

        private fun isBluetoothHandoffCommand(type: String): Boolean =
            type.equals("disableBluetooth", ignoreCase = true) ||
                type.equals("disable-bluetooth", ignoreCase = true)
    }

    companion object {
        const val MAIN_SCREEN_STREAM = 110
        const val CLUSTER_SCREEN_STREAM = 111
        const val DEFAULT_DISPLAY_FPS = 30
        const val FPS_REPORT_MILLIS = 5_000L
        /** Same conservative budget as CarPlayRuntimeConfig.DEFAULT_MAX_AUTOMATIC_WIRELESS_RESTARTS. */
        const val AUTOMATIC_RECONNECT_BUDGET = 1
        const val WIFI_DIRECT_RECONNECT_BUDGET = 2
        const val WIRED_AUTOMATIC_RECONNECT_BUDGET = 3
        const val AUTOMATIC_RECONNECT_DELAY_MILLIS = 2_000L
        const val CONTROLLER_CLOSE_TIMEOUT_MILLIS = 4_000L
        const val MICROPHONE_GATE_WAIT_MILLIS = 5_000L
        private const val MAX_PENDING_BLUETOOTH_AUDIO_ACTIONS = 16
        const val WHEEL_VOICE_DEDUP_MILLIS = 1_500L
        const val VENDOR_VR_AUDIO_REASSERT_DELAY_MILLIS = 700L
        /** Probe seam: the hardware MFi coprocessor replaces the packaged identity (runbook G0). */
        const val MFI_CHIP_MARKER = "/data/local/tmp/niplay-mfi-chip"
        const val MFI_CHIP_PATH = "/dev/i2c-0"

        private fun buildDefaultHotspotBackends(appContext: Context): List<HotspotBackend> = buildList {
            runCatching { add(HsaWifiBackend.create(appContext)) }
            runCatching { add(FrameworkHotspotBackend(appContext)) }
        }

        /**
         * The marker file selects the coprocessor bus: its content names a `/dev/i2c-N` node,
         * anything unreadable or malformed falls back to the stock bus `/dev/i2c-0`.
         */
        fun mfiChipI2cPath(marker: File): String? {
            if (!marker.exists()) return null
            val configured = runCatching { marker.readText().trim() }.getOrNull().orEmpty()
            return if (LinuxI2cTransport.isValidDevicePath(configured)) configured else MFI_CHIP_PATH
        }

        /** H.264 / CarPlay video decoders require even dimensions; odd positive sizes drop 1 px. */
        internal fun alignEvenDisplayPixels(pixels: Int): Int =
            if (pixels > 0) (pixels / 2 * 2).coerceAtLeast(2) else pixels
    }

    /** Stable per-unit serial (stock used a MAC-derived one); iPhones key pairings on it. */
    private fun unitSerial(): String =
        runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID)
        }.getOrNull()?.takeIf { it.isNotBlank() }?.uppercase() ?: "NTDA3"
}

/** Derives a stable locally-administered unicast MAC address from the per-unit seed. */
internal fun deriveUnitMacAddress(seed: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(seed.toByteArray(Charsets.UTF_8))
    val firstOctet = (digest[0].toInt() and 0xfe) or 0x02
    return String.format(
        java.util.Locale.US,
        "%02X:%02X:%02X:%02X:%02X:%02X",
        firstOctet,
        digest[1].toInt() and 0xff,
        digest[2].toInt() and 0xff,
        digest[3].toInt() and 0xff,
        digest[4].toInt() and 0xff,
        digest[5].toInt() and 0xff,
    )
}
