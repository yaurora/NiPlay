package com.shilapi.niplay.ntda3

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.diagnostic.PerformanceDiagnostics
import com.shilapi.xcertplay.airplay.ClusterTurnCardOverlay
import com.shilapi.xcertplay.hud.ClusterTurnCardView
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.media.MediaAudioBuffer
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import com.shilapi.xcertplay.orchestration.WirelessBringupTimings
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2UsbSession
import com.shilapi.xcertplay.transport.IphoneUsbHost
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import java.io.Closeable
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

class NiPlayActivity : Activity() {
    private enum class Page { HOME, CONNECTION, DISPLAY, AUDIO, VEHICLE, DIAGNOSTICS, PREVIEW, ABOUT }
    private enum class OtaStage { IDLE, CHECKING, AVAILABLE, DOWNLOADING, VERIFYING, READY, FAILED }

    private class ConnectionModeCard(
        val card: LinearLayout,
        val iconBadge: Ntda3ModeIconBadge,
        val checkBadge: Ntda3CheckBadgeView,
        val titleButton: Button,
    )

    private val pages = LinkedHashMap<Page, LinearLayout>()

    private val executor = Executors.newSingleThreadExecutor()
    private val otaExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "niplay-ota").apply { isDaemon = true }
    }
    private val btAutoConnectExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "niplay-bt-autoconnect").apply { isDaemon = true }
    }
    private val uiHandler = Handler(Looper.getMainLooper())
    private val otaClient = Ntda3OtaClient()
    private var otaConfig = Ntda3OtaConfig.fromBuildConfig()
    private lateinit var otaStore: Ntda3OtaStore
    private var otaStage = OtaStage.IDLE
    private var otaAvailableRelease: Ntda3OtaRelease? = null
    private var otaDownloadedApk: File? = null
    private var otaProgressPercent = 0
    private var otaMessage: String? = null
    private var otaGeneration = 0L
    private lateinit var usbHost: IphoneUsbHost
    private lateinit var carPlaySession: Ntda3CarPlaySession
    private lateinit var bluetoothAutoConnector: Ntda3BluetoothAutoConnector
    private lateinit var settings: Ntda3SettingsStore
    private lateinit var clusterPane: FrameLayout
    private lateinit var turnCard: ClusterTurnCardView
    private lateinit var mapPane: FrameLayout
    private lateinit var externalMapClient: ExternalMapClient
    private lateinit var rootContainer: FrameLayout
    private lateinit var mainFrame: AspectRatioFrameLayout
    private lateinit var controls: ScrollView
    private lateinit var homePage: LinearLayout
    private lateinit var connectionPage: LinearLayout
    private lateinit var displayPage: LinearLayout
    private lateinit var audioPage: LinearLayout
    private lateinit var vehiclePage: LinearLayout
    private lateinit var diagnosticsPage: LinearLayout
    private lateinit var previewPage: LinearLayout
    private lateinit var aboutPage: LinearLayout

    private lateinit var vehicleContent: LinearLayout
    private lateinit var vehiclePreferencesPanel: LinearLayout
    private var videoInCarStatusView: TextView? = null
    private val videoInCarStatusListener: (Ntda3VideoInCarStatus) -> Unit = { refreshVideoInCarStatus() }
    private var vehicleEventsPill: LinearLayout? = null
    private var vehicleEventsPillDot: View? = null
    private var vehicleEventsPillText: TextView? = null
    private val vehicleSignalsLock = Any()
    private var vehicleSignals: HsaeVehicleSignals? = null
    private var vehicleSignalsAvailable = false
    private var vehicleSignalsGeneration = 0L
    @Volatile private var vehicleSignalsStarting = false
    @Volatile private var latestVehicleSignals: VehicleSignals? = null
    private var gnssTelemetry: Ntda3GnssTelemetry? = null
    @Volatile private var latestGnssTelemetry: GnssTelemetry? = null
    private var lastVehicleAutoNightMode: Boolean? = null
    @Volatile private var activityStarted = false
    @Volatile private var activityDestroyed = false
    private var homeTilesDirty = false

    private val transportSegmentButtons = LinkedHashMap<CarPlayTransport, Button>()
    private val connectionCards = LinkedHashMap<WirelessHotspotMode, ConnectionModeCard>()
    private var pendingTransport: CarPlayTransport = CarPlayTransport.WIRED
    private var pendingWirelessMode: WirelessHotspotMode? = null
    private var connectionSelectionTouched = false
    private lateinit var sameLanCredentialsPanel: LinearLayout
    private lateinit var sameLanSsidInput: EditText
    private lateinit var sameLanPassphraseInput: EditText
    private lateinit var connectionImpactIcon: Ntda3WarningBadgeView
    private lateinit var connectionImpactTitle: TextView
    private lateinit var connectionImpactHint: TextView
    private lateinit var preferredPhoneButton: Button
    private lateinit var wiredOptionsPanel: LinearLayout
    private lateinit var wiredWirelessPairingSwitch: Ntda3SwitchCheckBox
    private lateinit var clearLockdownRecordButton: Button
    private lateinit var connectionStartButton: Button
    @Volatile private var latestBluetoothSnapshot: AnwBluetoothSnapshot? = null

    private var clusterContentButton: Button? = null
    private lateinit var diagnosticStatusLine: TextView
    private lateinit var heroActivityContainer: LinearLayout
    private lateinit var subpageStatusBanner: TextView
    private lateinit var lastFailureView: TextView
    private lateinit var firstFrameView: TextView
    private val stageStateViews = mutableListOf<TextView>()
    private lateinit var previewRow: LinearLayout
    private var previewCluster: View? = null
    private var previewClusterState: TextView? = null
    private var metricBlocks: LinearLayout? = null
    private val clusterSwitches = mutableListOf<CheckBox>()
    private var reachedStage = -1
    private var lastFirstFrameText: String? = null

    private lateinit var overviewColumns: LinearLayout
    private lateinit var heroModePill: TextView
    private lateinit var overviewStatusTitle: TextView
    private lateinit var overviewStatusDetail: TextView
    private lateinit var overviewGlanceLine1: TextView
    private lateinit var overviewGlanceLine2: TextView
    private lateinit var statusDot: View
    private var lastCarPlayStatus: CarPlayStatus? = null
    @Volatile private var awaitingBluetoothForWirelessStart = false
    private var awaitingBluetoothDeviceName: String? = null
    private var awaitingBluetoothNoKnownDevices = false
    private var pendingWirelessReconnectForce = false
    private var pendingWirelessReconnectSsid: String? = null
    private var pendingWirelessReconnectPassphrase: String? = null
    private var activePhonePickerDialog: Ntda3PhonePickerDialog? = null
    private var phonePickerRefreshToken = 0L
    private var phonePickerSnapshotLoading = false
    @Volatile private var tearingDownForStartGeneration = 0L
    private lateinit var statusView: TextView
    private lateinit var probeButton: Button
    private lateinit var primaryButton: Button
    private lateinit var overviewPhoneCard: LinearLayout
    private lateinit var overviewPhoneBadge: Ntda3PhoneIconBadge
    private lateinit var overviewPhoneTitle: TextView
    private lateinit var overviewPhoneStatusDot: View
    private lateinit var overviewPhoneSubtitle: TextView
    private lateinit var overviewPhoneReconnectButton: Button
    lateinit var startWithCarSwitch: CheckBox

    private lateinit var connectionTileSub: TextView
    private lateinit var connectionTilePill: TextView
    private lateinit var displayTileSub: TextView
    private lateinit var displayTilePill: TextView
    private lateinit var audioTileSub: TextView
    private lateinit var audioTilePill: TextView
    private lateinit var diagnosticsTileSub: TextView
    private lateinit var diagnosticsTilePill: TextView
    private lateinit var aboutTilePill: TextView
    private lateinit var otaStatusText: TextView
    private lateinit var otaActionButton: Button
    private lateinit var otaAutoCheckSwitch: Ntda3SwitchCheckBox
    private lateinit var otaLanUrlText: TextView
    private lateinit var lanOtaServer: Ntda3LanOtaServer

    private val reconnectBanners = mutableListOf<LinearLayout>()
    private var reconnectNeeded = false
    private var activeSessionBaseline: Ntda3Settings? = null
    private var activeSessionPreferredBluetoothAddress: String = ""
    private var activeSessionSameLanCredentials: Pair<String, String> = "" to ""
    private var liveDockNeedsReconnect = false
    private var nightScheduleRow: View? = null
    private var diagExportStatusView: TextView? = null

    @Volatile private var currentPage = Page.HOME
    private var subpageBannerOwnerPage: Page? = null
    private var lastOverlayNarrowWindow = false
    private var lastConfigurationOrientation = Configuration.ORIENTATION_UNDEFINED
    private var currentClusterContent = CarPlayClusterDisplay.Content.MAP
    private var latestTurnGuidance: ClusterTurnGuidance? = null
    private var clusterSelectionGeneration = 0L
    @Volatile private var startGeneration = 0L
    @Volatile private var pendingWiredGeneration = 0L
    @Volatile private var pendingWiredForce = false
    @Volatile private var wiredLaunchInFlightGeneration = 0L
    private var settingsGestureDownY = 0f
    private var settingsGestureActive = false
    private var settingsGestureHandled = false
    private var backDownConsumed = false
    private var permissionRegistration: Closeable? = null
    @Volatile private var activeSession: Iap2UsbSession? = null
    @Volatile private var probing = false
    @Volatile private var probeGeneration = 0L
    @Volatile private var probeDeviceId: Int? = null
    private val probeDiagnostics = mutableListOf<String>()
    @Volatile private var latestStage0WirelessTimingSummary: String? = null
    @Volatile private var lastIphoneAttachAt: Long? = null
    private var lastScheduledNightMode: Boolean? = null
    @Volatile private var wirelessLaunchInFlightGeneration = 0L
    private val lanOtaHintRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val nightScheduleTicker = object : Runnable {
        override fun run() {
            if (settings.nightMode == Ntda3NightMode.SCHEDULE) {
                val next = nightModeActive()
                if (next != lastScheduledNightMode) {
                    lastScheduledNightMode = next
                    carPlaySession.setNightMode(next)
                }
                uiHandler.postDelayed(this, NIGHT_SCHEDULE_TICK_MILLIS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PerformanceDiagnostics.install(this)
        settings = Ntda3SettingsStore(this)
        otaStore = Ntda3OtaStore(this)
        otaAvailableRelease = otaStore.loadAvailableRelease()
        if (otaAvailableRelease != null) {
            otaStage = OtaStage.AVAILABLE
        }
        currentClusterContent = settings.clusterContent
        activeSessionBaseline = settings.snapshot()
        Ntda3Locale.apply(this, settings.appLanguage)
        carPlaySession = Ntda3CarPlaySession(
            context = this,
            onStatus = ::showSessionStatus,
            onFirstFrame = ::showFirstFrame,
            onTransportDiagnostic = ::appendTechnicalDiagnostic,
            onTurnGuidance = { guidance ->
                latestTurnGuidance = guidance
                updateTurnCard()
            },
            settingsProvider = { settings.snapshot() },
            vehicleSignalsProvider = { vehicleSignals?.currentSnapshot() ?: latestVehicleSignals },
            onHostUiRequested = ::handleCarPlayHostUiRequest,
        )
        usbHost = IphoneUsbHost(
            this,
            getSystemService(USB_SERVICE) as UsbManager,
            IphoneUsbMatcher.appleVendor(),
            onDiagnostic = ::showSessionStatus,
        )
        bluetoothAutoConnector = Ntda3BluetoothAutoConnector(
            preferredAddress = { settings.preferredBluetoothAddress },
            isCarPlayActive = { carPlaySession.isCarPlayActive },
            isSessionConnecting = {
                carPlaySession.isSessionActiveOrConnecting ||
                    wirelessLaunchInFlightGeneration != 0L ||
                    wiredLaunchInFlightGeneration != 0L ||
                    pendingWiredGeneration != 0L
            },
            connectAttempt = { preferred, candidateIndex, onDiag ->
                AnwSocketClient.proactivelyConnectKnownDevice(
                    context = this,
                    preferredAddress = preferred,
                    candidateIndex = candidateIndex,
                    onDiagnostic = onDiag,
                )
            },
            pollSnapshot = { AnwSocketClient.readBluetoothSnapshot(this) },
            onSnapshotUpdated = { snapshot ->
                uiHandler.post {
                    if (isFinishing) return@post
                    latestBluetoothSnapshot = snapshot
                    refreshHomeTiles()
                    if (currentPage == Page.CONNECTION) renderConnectionOptions()
                }
            },
            onDialing = { deviceName ->
                uiHandler.post {
                    if (isFinishing || carPlaySession.isSessionActiveOrConnecting) return@post
                    if (awaitingBluetoothForWirelessStart) {
                        awaitingBluetoothDeviceName = deviceName
                        awaitingBluetoothNoKnownDevices = false
                        refreshOverviewStatus()
                    }
                    val msg = if (deviceName.isNullOrBlank()) {
                        getString(R.string.niplay_bt_auto_connecting_known)
                    } else {
                        getString(R.string.niplay_bt_auto_connecting_format, deviceName)
                    }
                    showSessionStatus(msg)
                }
            },
            onConnected = {
                uiHandler.post {
                    if (!isFinishing &&
                        !probing &&
                        settings.transport == CarPlayTransport.WIRELESS &&
                        !carPlaySession.isCarPlayActive &&
                        !carPlaySession.isSessionActiveOrConnecting &&
                        wirelessLaunchInFlightGeneration == 0L
                    ) {
                        if (awaitingBluetoothForWirelessStart) {
                            launchWirelessCarPlay(
                                mode = settings.wirelessMode,
                                force = pendingWirelessReconnectForce,
                                ssid = pendingWirelessReconnectSsid,
                                passphrase = pendingWirelessReconnectPassphrase,
                                allowDisconnectOther = false,
                            )
                        } else if (lastCarPlayStatus == null) {
                            startSavedCarPlay(allowDisconnectOther = false)
                        }
                    }
                }
            },
            onDiagnostic = ::appendTechnicalDiagnostic,
            schedule = { delayMillis, action ->
                uiHandler.postDelayed({
                    if (!isFinishing && !btAutoConnectExecutor.isShutdown) {
                        runCatching { btAutoConnectExecutor.execute(action) }
                    }
                }, delayMillis)
            },
            onWaitEnded = { reason ->
                uiHandler.post {
                    if (!isFinishing &&
                        awaitingBluetoothForWirelessStart &&
                        !carPlaySession.isCarPlayActive &&
                        !carPlaySession.isSessionActiveOrConnecting
                    ) {
                        clearAwaitingBluetoothState()
                        val message = when (reason) {
                            BluetoothWaitStopReason.BLUETOOTH_OFF -> "Bluetooth is off (status=0)"
                            BluetoothWaitStopReason.OTHER_DEVICE_CONNECTED,
                            BluetoothWaitStopReason.SERVICE_UNAVAILABLE,
                            BluetoothWaitStopReason.EXHAUSTED -> "ANW Bluetooth remote device is unavailable"
                        }
                        renderOverviewStatus(CarPlayStatus.Failed(message))
                    }
                }
            },
        )
        lanOtaServer = Ntda3LanOtaServer(
            context = applicationContext,
            onApkReady = { pkg ->
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    otaGeneration++
                    otaDownloadedApk = pkg.file
                    otaAvailableRelease = Ntda3OtaRelease(
                        versionCode = pkg.versionCode,
                        versionName = pkg.versionName,
                        gitStamp = "lan",
                        sha = "",
                        builtAtUtc = "",
                        commitSubject = "",
                        apkFilename = pkg.file.name,
                        apkPath = "/ntda3/releases/${pkg.file.name}",
                        apkSize = pkg.file.length(),
                        sha256 = pkg.sha256,
                    )
                    otaStage = OtaStage.READY
                    otaMessage = null
                    refreshOtaUi()
                    refreshHomeTiles()
                }
            },
            onInstallRequested = { pkg ->
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    otaDownloadedApk = pkg.file
                    otaStage = OtaStage.READY
                    refreshOtaUi()
                    installDownloadedOta()
                }
            },
            canInstallProvider = {
                val signals = vehicleSignals?.currentSnapshot() ?: latestVehicleSignals
                resolveParkedState(signals) != false && (signals?.speedKmh ?: 0) <= 0
            },
        )

        val displays = buildDisplays()
        controls = buildSettingsOverlay()
        lastOverlayNarrowWindow = narrowWindow()
        lastConfigurationOrientation = resources.configuration.orientation
        // Registered once the pages exist: a status can arrive before the card is built.
        carPlaySession.observeStatus(::renderOverviewStatus)
        rootContainer = FrameLayout(this).apply {
            addView(displays)
            addView(controls)
        }
        setContentView(rootContainer)
        applyNightModeNow()
        showHome()
        handleLaunchIntent(intent)
        scheduleStartupOtaCheck()
        preloadBluetoothSnapshotOnStart()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyNightModeNow()
        val narrowChanged = narrowWindow() != lastOverlayNarrowWindow
        val orientationChanged = newConfig.orientation != lastConfigurationOrientation
        if (narrowChanged || orientationChanged) {
            lastOverlayNarrowWindow = narrowWindow()
            lastConfigurationOrientation = newConfig.orientation
            if (::controls.isInitialized) {
                val wasControlsVisible = controls.visibility == View.VISIBLE
                rebuildSettingsOverlayInPlace(currentPage, showOverlay = wasControlsVisible)
            }
            if (::mainFrame.isInitialized && !carPlaySession.isCarPlayActive) {
                mainFrame.aspectRatio = mainDisplayWidthPixels().toFloat() /
                    resources.displayMetrics.heightPixels.coerceAtLeast(1)
            }
        }
    }

    private fun buildSettingsOverlay(): ScrollView {
        val compact = narrowWindow()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(
                dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.SCREEN_PADDING_H),
                dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.SCREEN_PADDING_V),
                dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.SCREEN_PADDING_H),
                dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.PANEL_PADDING),
            )
        }
        subpageStatusBanner = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.TEXT)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            background = rounded(
                Ntda3UiTokens.PANEL_ALT,
                Ntda3UiTokens.INNER_RADIUS,
                Ntda3UiTokens.PANEL_BORDER,
            )
            setPaddingRelative(
                dp(Ntda3UiTokens.GAP_M),
                dp(Ntda3UiTokens.GAP_S),
                dp(Ntda3UiTokens.GAP_M),
                dp(Ntda3UiTokens.GAP_S),
            )
            visibility = View.GONE
        }
        content.addView(subpageStatusBanner, matchWidth().apply {
            bottomMargin = dp(Ntda3UiTokens.GAP_S)
        })

        fun addPage(target: Page, params: LinearLayout.LayoutParams = matchWidth()): LinearLayout =
            page().also { content.addView(it, params); pages[target] = it }

        homePage = addPage(
            Page.HOME,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ),
        )
        connectionPage = addPage(Page.CONNECTION)
        displayPage = addPage(Page.DISPLAY)
        audioPage = addPage(Page.AUDIO)
        vehiclePage = addPage(Page.VEHICLE)
        diagnosticsPage = addPage(Page.DIAGNOSTICS)
        previewPage = addPage(Page.PREVIEW)
        aboutPage = addPage(Page.ABOUT)

        buildHomePage()
        buildConnectionPage()
        buildDisplayPage()
        buildAudioPage()
        buildVehiclePage()
        buildDiagnosticsPage()
        buildPreviewPage()
        buildAboutPage()

        return ScrollView(this).apply {
            setBackgroundColor(Ntda3UiTokens.BACKGROUND)
            isFillViewport = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            addView(
                content,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun buildHomePage() {
        val compact = narrowWindow()
        overviewColumns = LinearLayout(this).apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        homePage.addView(
            overviewColumns,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ),
        )
        val heroCard = overviewStatusCard(compact)
        val bentoColumn = overviewShortcutsCard(compact)
        if (overviewColumns.orientation == LinearLayout.HORIZONTAL) {
            overviewColumns.addView(
                heroCard,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 5f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_L) },
            )
            overviewColumns.addView(
                bentoColumn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 6.2f),
            )
        } else {
            overviewColumns.addView(heroCard, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_M) })
            overviewColumns.addView(bentoColumn, matchWidth())
        }
        refreshHomeTiles()
    }

    /** Real state only: the card cannot show a connected or failed state the session did not report. */
    private fun overviewStatusCard(compact: Boolean): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.SCREEN_PADDING_H)
            setPaddingRelative(pad, pad, pad, pad)
            background = rounded(
                Ntda3UiTokens.PANEL,
                if (compact) Ntda3UiTokens.PANEL_RADIUS else Ntda3UiTokens.HERO_RADIUS,
                Ntda3UiTokens.PANEL_BORDER,
            )
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eyebrowPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.PANEL_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_XS), dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS))
        }
        statusDot = View(this).apply { background = dot(Ntda3UiTokens.STATUS_IDLE) }
        eyebrowPill.addView(
            statusDot,
            LinearLayout.LayoutParams(dp(Ntda3UiTokens.PILL_DOT_SIZE), dp(Ntda3UiTokens.PILL_DOT_SIZE))
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_XS) },
        )
        eyebrowPill.addView(TextView(this).apply {
            text = getString(R.string.settings_hero_eyebrow)
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        topRow.addView(eyebrowPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        topRow.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
        heroModePill = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            gravity = Gravity.CENTER
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.PANEL_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS), dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS))
            isClickable = true
            isFocusable = true
            setOnClickListener { showConnection() }
        }
        topRow.addView(heroModePill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        card.addView(topRow, matchWidth())

        overviewStatusTitle = TextView(this).apply {
            textSize = if (compact) Ntda3UiTokens.TEXT_TITLE else Ntda3UiTokens.TEXT_HERO_STATUS
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPaddingRelative(0, dp(if (compact) Ntda3UiTokens.GAP_S else Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_XS))
        }
        card.addView(overviewStatusTitle, matchWidth())

        overviewStatusDetail = TextView(this).apply {
            textSize = if (compact) Ntda3UiTokens.TEXT_HINT else Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.MUTED)
        }
        card.addView(overviewStatusDetail, matchWidth())

        // Live & saved session glance box: fills the hero card meaningfully without fabricated state.
        val glanceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val gPad = dp(if (compact) Ntda3UiTokens.GAP_S else Ntda3UiTokens.GAP_M)
            setPaddingRelative(gPad, gPad, gPad, gPad)
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.PANEL_BORDER)
        }
        overviewGlanceLine1 = TextView(this).apply {
            textSize = if (compact) Ntda3UiTokens.TEXT_HINT else Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        glanceCard.addView(overviewGlanceLine1, matchWidth())
        glanceCard.addView(View(this).apply {
            setBackgroundColor(Ntda3UiTokens.DIVIDER)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(Ntda3UiTokens.DIVIDER_HEIGHT))).apply {
            topMargin = dp(Ntda3UiTokens.GAP_S)
            bottomMargin = dp(Ntda3UiTokens.GAP_S)
        })
        overviewGlanceLine2 = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
        }
        glanceCard.addView(overviewGlanceLine2, matchWidth())
        heroActivityContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(View(this@NiPlayActivity).apply {
                setBackgroundColor(Ntda3UiTokens.DIVIDER)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(Ntda3UiTokens.DIVIDER_HEIGHT))).apply {
                topMargin = dp(Ntda3UiTokens.GAP_S)
                bottomMargin = dp(Ntda3UiTokens.GAP_S)
            })
        }
        diagnosticStatusLine = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.TEXT)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        heroActivityContainer.addView(diagnosticStatusLine, matchWidth())
        glanceCard.addView(heroActivityContainer, matchWidth())
        card.addView(glanceCard, matchWidth().apply {
            topMargin = dp(if (compact) Ntda3UiTokens.GAP_S else Ntda3UiTokens.GAP_M)
        })

        overviewPhoneBadge = Ntda3PhoneIconBadge(this)
        overviewPhoneTitle = TextView(this).apply {
            textSize = if (compact) Ntda3UiTokens.TEXT_BODY else Ntda3UiTokens.TEXT_CARD_TITLE
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        overviewPhoneStatusDot = View(this)
        overviewPhoneSubtitle = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val phoneTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(overviewPhoneTitle, matchWidth())
            val subRow = LinearLayout(this@NiPlayActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    overviewPhoneStatusDot,
                    LinearLayout.LayoutParams(dp(Ntda3UiTokens.PILL_DOT_SIZE), dp(Ntda3UiTokens.PILL_DOT_SIZE))
                        .apply { marginEnd = dp(Ntda3UiTokens.GAP_XS) },
                )
                addView(
                    overviewPhoneSubtitle,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            addView(subRow, matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_XS) })
        }
        overviewPhoneReconnectButton = Button(this).apply {
            text = getString(R.string.settings_overview_phone_switch_action)
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isAllCaps = false
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            maxLines = 1
            background = rounded(
                Ntda3UiTokens.PANEL_ELEVATED,
                Ntda3UiTokens.controlRadius(Ntda3UiTokens.ICON_BADGE_SIZE),
                Ntda3UiTokens.TILE_BORDER,
            )
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_S), 0)
            compoundDrawablePadding = dp(Ntda3UiTokens.GAP_XS)
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                null,
                null,
                Ntda3DirectionDrawable(
                    resources.displayMetrics.density,
                    Ntda3DirectionDrawable.Kind.CHEVRON,
                    isRtlLayout(),
                    Ntda3UiTokens.ACCENT_LIGHT,
                ),
                null,
            )
            setOnClickListener { openPreferredPhonePicker(reconnectOnSelect = true) }
        }
        overviewPhoneCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (compact) Ntda3UiTokens.CONTROL_HEIGHT else Ntda3UiTokens.HERO_PRIMARY_HEIGHT)
            val padH = dp(Ntda3UiTokens.GAP_M)
            val padV = dp(if (compact) Ntda3UiTokens.GAP_XS else Ntda3UiTokens.GAP_S)
            setPaddingRelative(padH, padV, padH, padV)
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.PANEL_BORDER)
            isClickable = true
            isFocusable = true
            setOnClickListener { openPreferredPhonePicker(reconnectOnSelect = true) }
            val badgeSize = dp(Ntda3UiTokens.ICON_BADGE_SIZE)
            addView(
                overviewPhoneBadge,
                LinearLayout.LayoutParams(badgeSize, badgeSize).apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
            )
            addView(
                phoneTextCol,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) },
            )
            addView(
                overviewPhoneReconnectButton,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(Ntda3UiTokens.ICON_BADGE_SIZE)),
            )
        }
        card.addView(
            overviewPhoneCard,
            matchWidth().apply {
                topMargin = dp(if (compact) Ntda3UiTokens.GAP_S else Ntda3UiTokens.GAP_M)
            },
        )

        if (!compact) {
            card.addView(Space(this), LinearLayout.LayoutParams(1, 0, 1f))
        }

        primaryButton = primaryButton(getString(R.string.niplay_start_carplay)) {
            // The generic entry follows the saved choice; only the explicit USB path is wired.
            if (carPlaySession.isCarPlayActive) hideSettings()
            else if (!carPlaySession.isSessionActiveOrConnecting) startSavedCarPlay(allowDisconnectOther = true)
        }
        val primaryHeight = dp(if (compact) Ntda3UiTokens.CONTROL_HEIGHT else Ntda3UiTokens.HERO_PRIMARY_HEIGHT)
        card.addView(
            primaryButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, primaryHeight).apply {
                topMargin = dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.GAP_L)
            },
        )

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                secondaryButton(getString(R.string.niplay_siri)) {
                    val queued = carPlaySession.requestSiri()
                    showDiagnostic(
                        getString(if (queued) R.string.niplay_siri_requested else R.string.niplay_siri_no_session),
                    )
                },
                LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.CONTROL_HEIGHT), 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_XS) },
            )
            addView(
                secondaryButton(getString(R.string.settings_preview_title)) { showPreview() },
                LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.CONTROL_HEIGHT), 1f)
                    .apply { marginStart = dp(Ntda3UiTokens.GAP_XS) },
            )
        }
        card.addView(secondaryRow, matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_S) })
        return card
    }

    /** Symmetrical 2x3 Bento grid flush-aligned top and bottom with the left hero card. */
    private fun overviewShortcutsCard(compact: Boolean): LinearLayout {
        val stack = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val gridGap = dp(if (compact) Ntda3UiTokens.GAP_S else Ntda3UiTokens.GAP_M)

        val conn = bentoGridCard(
            kind = Ntda3NavIconKind.CONNECTION,
            title = getString(R.string.niplay_connection_settings),
            compact = compact,
        ) { showConnection() }
        connectionTileSub = conn.second
        connectionTilePill = conn.third

        val disp = bentoGridCard(
            kind = Ntda3NavIconKind.DISPLAY,
            title = getString(R.string.niplay_display_settings),
            compact = compact,
        ) { showDisplay() }
        displayTileSub = disp.second
        displayTilePill = disp.third

        val aud = bentoGridCard(
            kind = Ntda3NavIconKind.AUDIO,
            title = getString(R.string.settings_audio_title),
            compact = compact,
        ) { showAudio() }
        audioTileSub = aud.second
        audioTilePill = aud.third

        val veh = bentoGridCard(
            kind = Ntda3NavIconKind.VEHICLE,
            title = getString(R.string.niplay_vehicle_data),
            initialSub = getString(R.string.settings_vehicle_sub),
            initialPill = getString(R.string.niplay_vehicle_source_poll),
            compact = compact,
        ) { showVehicle() }

        val diag = bentoGridCard(
            kind = Ntda3NavIconKind.DIAGNOSTICS,
            title = getString(R.string.niplay_diagnostics),
            compact = compact,
        ) { showDiagnostics() }
        diagnosticsTileSub = diag.second
        diagnosticsTilePill = diag.third

        val about = bentoGridCard(
            kind = Ntda3NavIconKind.ABOUT,
            title = getString(R.string.settings_about_title),
            initialSub = getString(R.string.settings_about_sub),
            initialPill = "v${BuildConfig.VERSION_NAME}",
            compact = compact,
        ) { showAbout() }
        aboutTilePill = about.third

        val rows = listOf(conn.first to disp.first, aud.first to veh.first, diag.first to about.first)
        rows.forEachIndexed { idx, (leftTile, rightTile) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(
                    leftTile,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        .apply { marginEnd = gridGap / 2 },
                )
                addView(
                    rightTile,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        .apply { marginStart = gridGap / 2 },
                )
            }
            val rowParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                if (compact) 0f else 1f,
            ).apply {
                if (idx < rows.lastIndex) bottomMargin = gridGap
            }
            stack.addView(row, rowParams)
        }
        return stack
    }

    private fun bentoGridCard(
        kind: Ntda3NavIconKind,
        title: String,
        initialSub: String = "",
        initialPill: String = "",
        compact: Boolean = false,
        action: () -> Unit,
    ): Triple<LinearLayout, TextView, TextView> {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(if (compact) Ntda3UiTokens.GAP_M else Ntda3UiTokens.PANEL_PADDING)
            setPaddingRelative(pad, pad, pad, pad)
            background = rounded(Ntda3UiTokens.PANEL, Ntda3UiTokens.PANEL_RADIUS, Ntda3UiTokens.PANEL_BORDER)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badgeSize = dp(if (compact) 36 else Ntda3UiTokens.ICON_BADGE_SIZE)
        topRow.addView(
            Ntda3NavIconBadge(this, kind),
            LinearLayout.LayoutParams(badgeSize, badgeSize),
        )
        topRow.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
        val pill = TextView(this).apply {
            text = initialPill
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.PANEL_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_XS), dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_XS))
        }
        topRow.addView(pill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        tile.addView(topRow, matchWidth())

        if (compact) {
            tile.addView(Space(this), LinearLayout.LayoutParams(1, dp(Ntda3UiTokens.GAP_S)))
        } else {
            tile.addView(Space(this), LinearLayout.LayoutParams(1, 0, 1f).apply {
                // Keep a minimum breathing gap when measured at UNSPECIFIED in unit screenshot tests.
            })
            tile.addView(Space(this), LinearLayout.LayoutParams(1, dp(Ntda3UiTokens.GAP_M)))
        }

        // Borderless title Button preserves Button-based discovery & accessibility while letting the whole tile be clickable.
        val titleBtn = Button(this).apply {
            text = title
            textSize = Ntda3UiTokens.TEXT_CARD_TITLE
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = null
            setPaddingRelative(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { action() }
        }
        val sub = TextView(this).apply {
            text = initialSub
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
        }
        val textBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleBtn, matchWidth())
            addView(sub, matchWidth())
        }
        tile.addView(textBlock, matchWidth())
        return Triple(tile, sub, pill)
    }

    @Suppress("USELESS_ELVIS")
    private fun safeReportedTransport(): CarPlayTransport =
        carPlaySession.reportedTransport ?: settings.transport

    @Suppress("USELESS_ELVIS")
    private fun safeReportedHotspotMode(): WirelessHotspotMode =
        carPlaySession.reportedHotspotMode ?: settings.wirelessMode

    private fun refreshHomeTiles() {
        if (!::heroModePill.isInitialized) return
        if (::controls.isInitialized && controls.visibility != View.VISIBLE) {
            homeTilesDirty = true
            return
        }
        homeTilesDirty = false
        val reported = if (carPlaySession.isCarPlayActive || lastCarPlayStatus != null) {
            if (safeReportedTransport() == CarPlayTransport.WIRED) {
                getString(R.string.settings_transport_wired)
            } else {
                wirelessModeLabel(safeReportedHotspotMode())
            }
        } else {
            if (settings.transport == CarPlayTransport.WIRED) {
                getString(R.string.settings_transport_wired)
            } else {
                wirelessModeLabel(settings.wirelessMode)
            }
        }
        heroModePill.text = getString(R.string.settings_mode_pill_format, reported)
        val autoStart = getString(
            if (::startWithCarSwitch.isInitialized && startWithCarSwitch.isChecked) R.string.niplay_vehicle_on
            else R.string.niplay_vehicle_off,
        )
        val savedConnectionMode = if (settings.transport == CarPlayTransport.WIRED) {
            getString(R.string.settings_transport_wired)
        } else {
            wirelessModeLabel(settings.wirelessMode)
        }
        val connectionSub = getString(
            R.string.settings_connection_sub_format,
            savedConnectionMode,
            autoStart,
        )
        val displaySub = getString(
            R.string.settings_display_sub_format,
            settings.displayFps,
            nightModeLabel(settings.nightMode),
            settings.displayScalePercent,
        )
        val audioSub = getString(
            R.string.settings_audio_sub_format,
            activeBufferMs(),
            settings.navigationAttenuationDb,
        )
        connectionTileSub.text = connectionSub
        connectionTilePill.text = savedConnectionMode
        displayTileSub.text = displaySub
        displayTilePill.text = getString(R.string.settings_frame_rate_format, settings.displayFps)
        audioTileSub.text = audioSub
        audioTilePill.text = getString(R.string.settings_audio_ms_format, activeBufferMs())
        val hasActivity = probeDiagnostics.isNotEmpty() || lastCarPlayStatus is CarPlayStatus.Failed
        diagnosticsTileSub.text = getString(
            if (hasActivity) R.string.settings_diagnostics_sub_ready else R.string.settings_diagnostics_sub_idle,
        )
        diagnosticsTilePill.text = lastFirstFrameText?.let {
            getString(R.string.settings_stage_done)
        } ?: getString(if (hasActivity) R.string.settings_stage_running else R.string.settings_diagnostics_none)
        if (::aboutTilePill.isInitialized) {
            val hasUpdate = otaAvailableRelease != null || otaStage == OtaStage.READY
            if (hasUpdate) {
                aboutTilePill.text = getString(R.string.settings_update_badge)
                aboutTilePill.setTextColor(Ntda3UiTokens.WARN)
                aboutTilePill.background = rounded(
                    Ntda3UiTokens.WARN_BG,
                    Ntda3UiTokens.INNER_RADIUS,
                    Ntda3UiTokens.WARN_BORDER,
                )
            } else {
                aboutTilePill.text = "v${BuildConfig.VERSION_NAME}"
                aboutTilePill.setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
                aboutTilePill.background = rounded(
                    Ntda3UiTokens.PANEL_ALT,
                    Ntda3UiTokens.INNER_RADIUS,
                    Ntda3UiTokens.PANEL_BORDER,
                )
            }
        }

        if (::overviewGlanceLine1.isInitialized) {
            val guidance = latestTurnGuidance
            overviewGlanceLine1.text = if (guidance != null && guidance.road.isNotBlank()) {
                "${guidance.road} · ${guidance.distanceMeters} m"
            } else {
                connectionSub
            }
            overviewGlanceLine2.text = "$displaySub  |  $audioSub"
        }
        refreshHeroPhoneCard()
    }

    private fun refreshHeroPhoneCard() {
        if (!::overviewPhoneCard.isInitialized) return
        val summary = Ntda3PhoneChoices.summarizeForHero(
            autoTitle = getString(R.string.settings_overview_phone_auto_title),
            btConnectedPinnedSubtitle = getString(R.string.settings_overview_phone_sub_bt_connected_pinned),
            btConnectedAutoSubtitle = getString(R.string.settings_overview_phone_sub_bt_connected_auto),
            pinnedWaitingSubtitle = getString(R.string.settings_overview_phone_sub_pinned_waiting),
            pairedSwitchSubtitleFormat = getString(R.string.settings_overview_phone_sub_paired_switch_format),
            emptyReadySubtitle = getString(R.string.settings_overview_phone_sub_empty_ready),
            btOffSubtitle = getString(R.string.settings_overview_phone_sub_bt_off),
            loadingSubtitle = getString(R.string.settings_overview_phone_sub_loading),
            preferredAddress = settings.preferredBluetoothAddress,
            snapshot = latestBluetoothSnapshot,
            loading = phonePickerSnapshotLoading,
        )
        overviewPhoneBadge.tone = summary.badgeTone
        overviewPhoneTitle.text = summary.title
        overviewPhoneSubtitle.text = summary.subtitle
        overviewPhoneStatusDot.background = dot(summary.dotColor)
        val (borderColor, subtitleColor) = when {
            summary.connected -> Ntda3UiTokens.ACTIVE_BORDER to Ntda3UiTokens.STATUS_ACTIVE
            summary.badgeTone == Ntda3PhoneBadgeTone.WARN -> Ntda3UiTokens.WARN_BORDER to Ntda3UiTokens.WARN
            else -> Ntda3UiTokens.PANEL_BORDER to Ntda3UiTokens.MUTED
        }
        overviewPhoneSubtitle.setTextColor(subtitleColor)
        overviewPhoneCard.background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, borderColor)
        overviewPhoneCard.contentDescription = "${summary.title}, ${summary.subtitle}"
        overviewPhoneReconnectButton.isEnabled = true
    }

    private fun activeBufferMs(): Int =
        if (settings.transport == CarPlayTransport.WIRED) settings.wiredMediaBufferMs else settings.wirelessMediaBufferMs

    private fun wirelessModeLabel(mode: WirelessHotspotMode): String = when (mode) {
        WirelessHotspotMode.WIFI_P2P -> getString(R.string.niplay_wifi_direct)
        WirelessHotspotMode.MANUAL, WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> getString(R.string.niplay_car_hotspot)
        WirelessHotspotMode.EXISTING_WIFI -> getString(R.string.niplay_same_lan)
    }

    private fun nightModeLabel(mode: Ntda3NightMode): String = when (mode) {
        Ntda3NightMode.SYSTEM -> getString(R.string.settings_night_mode_system)
        Ntda3NightMode.DAY -> getString(R.string.settings_night_mode_day)
        Ntda3NightMode.NIGHT -> getString(R.string.settings_night_mode_night)
        Ntda3NightMode.SCHEDULE -> getString(R.string.settings_night_mode_schedule)
    }

    private fun renderOverviewStatus(status: CarPlayStatus) = runOnUiThread {
        if (tearingDownForStartGeneration != 0L && tearingDownForStartGeneration == startGeneration) {
            return@runOnUiThread
        }
        clearAwaitingBluetoothState()
        lastCarPlayStatus = status
        if (status == CarPlayStatus.ControlEnded) lastFirstFrameText = null
        reachedStage = Ntda3Diagnostics.advanceReachedStage(reachedStage, status)
        refreshOverviewStatus()
        if (currentPage == Page.DIAGNOSTICS) renderDiagnostics()
        if (currentPage == Page.CONNECTION) renderConnectionOptions()
        if (currentPage == Page.VEHICLE) refreshVideoInCarStatus()
        if (!activityStarted && !carPlaySession.isSessionActiveOrConnecting) {
            stopVehicleSignals()
        }
    }

    private fun refreshOverviewStatus() {
        val status = lastCarPlayStatus
        applyOverview(
            when {
                awaitingBluetoothForWirelessStart -> Ntda3OverviewStatus.waitingForBluetooth(
                    this,
                    awaitingBluetoothDeviceName,
                    awaitingBluetoothNoKnownDevices,
                )
                status == null -> Ntda3OverviewStatus.idle(this)
                else -> Ntda3OverviewStatus.from(
                    this,
                    status,
                    carPlaySession.isCarPlayActive,
                    safeReportedTransport(),
                    safeReportedHotspotMode(),
                )
            },
        )
        refreshHomeTiles()
    }

    private fun applyOverview(overview: OverviewStatus) {
        overviewStatusTitle.text = overview.title
        overviewStatusDetail.text = overview.detail
        statusDot.background = dot(overview.phase.color)
        val active = overview.phase == OverviewPhase.ACTIVE
        primaryButton.text = getString(if (active) R.string.niplay_return_carplay else R.string.niplay_start_carplay)
        primaryButton.isEnabled = overview.phase != OverviewPhase.CONNECTING
        syncDiagnosticBannerViews()
    }

    private fun narrowWindow(): Boolean =
        resources.displayMetrics.widthPixels < dp(Ntda3UiTokens.NARROW_MAX_WIDTH)

    private fun buildConnectionPage() {
        connectionPage.addView(
            pageHeader(
                title = getString(R.string.settings_connection_choose_title),
                breadcrumb = getString(R.string.settings_connection_breadcrumb),
                trailingButton = shortcutButton(getString(R.string.settings_diagnostics_open)) {
                    showDiagnostics()
                },
            ),
            sectionMargins(),
        )

        transportSegmentButtons.clear()
        val transportTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = dp(4)
            setPaddingRelative(pad, pad, pad, pad)
            background = rounded(
                Ntda3UiTokens.PANEL_ALT,
                Ntda3UiTokens.controlRadius() + 4,
                Ntda3UiTokens.PANEL_BORDER,
            )
        }
        listOf(CarPlayTransport.WIRED, CarPlayTransport.WIRELESS).forEachIndexed { index, transport ->
            val segment = optionButton(transportLabel(transport)) {
                selectTransport(transport)
            }.apply { gravity = Gravity.CENTER }
            val params = LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.CONTROL_HEIGHT), 1f)
            if (index > 0) params.marginStart = dp(Ntda3UiTokens.GAP_XS)
            transportTrack.addView(segment, params)
            transportSegmentButtons[transport] = segment
        }
        connectionPage.addView(
            settingBlock(getString(R.string.settings_conn_transport_title), transportTrack),
            sectionMargins(),
        )

        val cardsContainer = LinearLayout(this).apply {
            orientation = if (narrowWindow()) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        connectionCards.clear()
        val modes = listOf(
            Triple(WirelessHotspotMode.WIFI_P2P, R.string.niplay_wifi_direct,
                R.string.settings_conn_wifi_direct_desc to R.string.settings_conn_wifi_direct_note),
            Triple(WirelessHotspotMode.MANUAL, R.string.niplay_car_hotspot,
                R.string.settings_conn_hotspot_desc to R.string.settings_conn_hotspot_note),
            Triple(WirelessHotspotMode.EXISTING_WIFI, R.string.niplay_same_lan,
                R.string.settings_conn_same_lan_desc to R.string.settings_conn_same_lan_note),
        )
        modes.forEachIndexed { index, (mode, titleRes, detailPair) ->
            val cardModel = buildConnectionModeCard(mode, titleRes, detailPair.first, detailPair.second)
            connectionCards[mode] = cardModel
            if (cardsContainer.orientation == LinearLayout.HORIZONTAL) {
                cardsContainer.addView(
                    cardModel.card,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) marginStart = dp(Ntda3UiTokens.GAP_M)
                    },
                )
            } else {
                cardsContainer.addView(
                    cardModel.card,
                    matchWidth().apply { if (index > 0) topMargin = dp(Ntda3UiTokens.GAP_M) },
                )
            }
        }
        connectionPage.addView(cardsContainer, sectionMargins())

        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        sameLanSsidInput = EditText(this).apply {
            hint = getString(R.string.niplay_router_ssid)
            setText(preferences.getString("same_lan_ssid", ""))
            setHintTextColor(Ntda3UiTokens.MUTED)
            setTextColor(Color.WHITE)
            setSingleLine()
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.controlRadius(Ntda3UiTokens.FIELD_HEIGHT), Ntda3UiTokens.PANEL_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_M), 0)
        }
        sameLanPassphraseInput = EditText(this).apply {
            hint = getString(R.string.niplay_router_password_optional)
            setText(preferences.getString("same_lan_passphrase", ""))
            setHintTextColor(Ntda3UiTokens.MUTED)
            setTextColor(Color.WHITE)
            setSingleLine()
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.controlRadius(Ntda3UiTokens.FIELD_HEIGHT), Ntda3UiTokens.PANEL_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_M), 0)
        }
        sameLanCredentialsPanel = panel().apply {
            visibility = View.GONE
            addView(sectionLabel(getString(R.string.settings_conn_credentials_title)))
            if (narrowWindow()) {
                addView(sameLanSsidInput, fieldMargins())
                addView(sameLanPassphraseInput, fieldMargins())
            } else {
                addView(LinearLayout(this@NiPlayActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(sameLanSsidInput, LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.FIELD_HEIGHT), 1f)
                        .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) })
                    addView(sameLanPassphraseInput, LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.FIELD_HEIGHT), 1f))
                }, matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_S) })
            }
        }
        connectionPage.addView(sameLanCredentialsPanel, sectionMargins())

        startWithCarSwitch = Ntda3SwitchCheckBox(this).apply {
            contentDescription = getString(R.string.niplay_start_with_car)
            isChecked = settings.startWithCar
            setOnCheckedChangeListener { _, checked ->
                settings.startWithCar = checked
                refreshHomeTiles()
            }
        }
        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(Ntda3UiTokens.PANEL_PADDING), dp(Ntda3UiTokens.PANEL_PADDING),
                dp(Ntda3UiTokens.PANEL_PADDING), dp(Ntda3UiTokens.PANEL_PADDING))
            background = rounded(Ntda3UiTokens.PANEL_ACTION_BAR, Ntda3UiTokens.PANEL_RADIUS, Ntda3UiTokens.PANEL_BORDER)
        }
        val impactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        connectionImpactIcon = Ntda3WarningBadgeView(this)
        impactRow.addView(
            connectionImpactIcon,
            LinearLayout.LayoutParams(dp(Ntda3UiTokens.WARN_BADGE_SIZE), dp(Ntda3UiTokens.WARN_BADGE_SIZE))
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
        )
        val impactTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        connectionImpactTitle = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        connectionImpactHint = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
        }
        impactTextCol.addView(connectionImpactTitle, matchWidth())
        impactTextCol.addView(connectionImpactHint, matchWidth())
        impactRow.addView(impactTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actionBar.addView(impactRow, matchWidth())

        preferredPhoneButton = valueButton(preferredPhoneButtonText()) {
            openPreferredPhonePicker()
        }
        actionBar.addView(preferredPhoneButton, controlParams(Ntda3UiTokens.GAP_M))

        wiredWirelessPairingSwitch = Ntda3SwitchCheckBox(this).apply {
            contentDescription = getString(R.string.settings_conn_wired_wireless_pairing)
            isChecked = settings.wiredWirelessPairingEnabled
            setOnCheckedChangeListener { _, checked ->
                if (settings.wiredWirelessPairingEnabled != checked) {
                    settings.wiredWirelessPairingEnabled = checked
                    markReconnectNeeded()
                }
            }
        }
        clearLockdownRecordButton = secondaryButton(getString(R.string.settings_conn_wired_clear_trust)) {
            clearLockdownRecordButton.isEnabled = false
            val appContext = applicationContext ?: this
            executor.execute {
                Ntda3AirPlayPersistence.clearLockdownRecord(appContext)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    renderConnectionOptions()
                    showDiagnostic(getString(R.string.settings_conn_wired_trust_cleared))
                }
            }
        }
        wiredOptionsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(
                settingRow(
                    getString(R.string.settings_conn_wired_wireless_pairing),
                    wiredWirelessPairingSwitch,
                    getString(R.string.settings_conn_wired_wireless_pairing_hint),
                ),
                matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_M) },
            )
            addView(clearLockdownRecordButton, controlParams(Ntda3UiTokens.GAP_M))
        }
        actionBar.addView(wiredOptionsPanel, matchWidth())

        actionBar.addView(
            settingRow(
                getString(R.string.niplay_start_with_car),
                startWithCarSwitch,
                getString(R.string.settings_start_with_car_hint),
            ),
            matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_M) },
        )

        connectionStartButton = primaryButton(getString(R.string.niplay_start_carplay)) {
            commitSelectedConnectionMode()
        }
        actionBar.addView(connectionStartButton, controlParams(Ntda3UiTokens.GAP_M))
        connectionPage.addView(actionBar, sectionMargins())

        renderConnectionOptions()
    }

    private fun buildConnectionModeCard(
        mode: WirelessHotspotMode,
        titleRes: Int,
        descRes: Int,
        noteRes: Int,
    ): ConnectionModeCard {
        val iconBadge = Ntda3ModeIconBadge(this, mode)
        val checkBadge = Ntda3CheckBadgeView(this)
        val titleBtn = Button(this).apply {
            text = getString(titleRes)
            textSize = Ntda3UiTokens.TEXT_OPTION_TITLE
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = null
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_XS))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { selectConnectionMode(mode) }
        }
        val descView = TextView(this).apply {
            text = getString(descRes)
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            setPaddingRelative(0, 0, 0, dp(Ntda3UiTokens.GAP_M))
        }
        val divider = View(this).apply {
            setBackgroundColor(Ntda3UiTokens.DIVIDER)
        }
        val noteView = TextView(this).apply {
            text = getString(noteRes)
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.TEXT_SUBTLE)
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_S), 0, 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(Ntda3UiTokens.PANEL_PADDING), dp(Ntda3UiTokens.PANEL_PADDING),
                dp(Ntda3UiTokens.PANEL_PADDING), dp(Ntda3UiTokens.PANEL_PADDING))
            background = peerCardBackground(false)
            isClickable = true
            isFocusable = true
            setOnClickListener { selectConnectionMode(mode) }

            addView(LinearLayout(this@NiPlayActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(iconBadge, LinearLayout.LayoutParams(
                    dp(Ntda3UiTokens.ICON_BADGE_SIZE), dp(Ntda3UiTokens.ICON_BADGE_SIZE)))
                addView(Space(this@NiPlayActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(checkBadge, LinearLayout.LayoutParams(
                    dp(Ntda3UiTokens.CHECK_BADGE_SIZE), dp(Ntda3UiTokens.CHECK_BADGE_SIZE)))
            }, matchWidth())
            addView(titleBtn, matchWidth())
            addView(descView, matchWidth())
            addView(divider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))))
            addView(noteView, matchWidth())
        }
        return ConnectionModeCard(card, iconBadge, checkBadge, titleBtn)
    }

    private fun peerCardBackground(selected: Boolean) = if (selected) {
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Ntda3UiTokens.PANEL_SELECTED)
            cornerRadius = dp(Ntda3UiTokens.PANEL_RADIUS).toFloat()
            setStroke(maxOf(1, dp(Ntda3UiTokens.BORDER_SELECTED_STROKE)), Ntda3UiTokens.BORDER_SELECTED)
        }
    } else {
        rounded(Ntda3UiTokens.PANEL, Ntda3UiTokens.PANEL_RADIUS, Ntda3UiTokens.PANEL_BORDER)
    }

    private fun transportLabel(transport: CarPlayTransport): String = when (transport) {
        CarPlayTransport.WIRED -> getString(R.string.settings_transport_wired)
        CarPlayTransport.WIRELESS -> getString(R.string.settings_transport_wireless)
    }

    private fun selectTransport(transport: CarPlayTransport) {
        connectionSelectionTouched = true
        pendingTransport = transport
        if (transport == CarPlayTransport.WIRELESS && pendingWirelessMode == null) {
            pendingWirelessMode = settings.wirelessMode
        }
        renderConnectionOptions()
    }

    /** Variant D rule: selecting a peer card only updates pending choice, credentials visibility, and impact text. */
    private fun selectConnectionMode(mode: WirelessHotspotMode) {
        connectionSelectionTouched = true
        pendingTransport = CarPlayTransport.WIRELESS
        pendingWirelessMode = mode
        renderConnectionOptions()
    }

    /** The reported mode is the truth until the driver picks a new card; tapping never switches networks early. */
    private fun renderConnectionOptions() {
        val reportedTransport = safeReportedTransport()
        val hasSessionReport = carPlaySession.isCarPlayActive ||
            lastCarPlayStatus != null ||
            reportedTransport == CarPlayTransport.WIRELESS
        val selectedTransport = if (connectionSelectionTouched) {
            pendingTransport
        } else if (hasSessionReport) {
            reportedTransport
        } else {
            settings.transport
        }
        val selected = if (selectedTransport == CarPlayTransport.WIRELESS) {
            if (connectionSelectionTouched) pendingWirelessMode ?: settings.wirelessMode
            else if (hasSessionReport) safeReportedHotspotMode()
            else settings.wirelessMode
        } else {
            null
        }
        transportSegmentButtons.forEach { (transport, button) ->
            renderTrackSegment(button, transport == selectedTransport)
        }
        connectionCards.forEach { (mode, cardModel) ->
            val isSelected = mode == selected
            cardModel.card.background = peerCardBackground(isSelected)
            cardModel.iconBadge.selectedBadge = isSelected
            cardModel.checkBadge.checked = isSelected
            cardModel.titleButton.isSelected = isSelected
        }

        sameLanCredentialsPanel.visibility =
            if (selectedTransport == CarPlayTransport.WIRELESS && selected == WirelessHotspotMode.EXISTING_WIFI) {
                View.VISIBLE
            } else {
                View.GONE
            }
        connectionImpactIcon.visibility =
            if (selectedTransport == CarPlayTransport.WIRELESS && selected == WirelessHotspotMode.WIFI_P2P) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (selectedTransport == CarPlayTransport.WIRED) {
            connectionImpactTitle.text = getString(R.string.settings_conn_wired_impact)
            connectionImpactHint.text = getString(R.string.settings_conn_wired_hint)
        } else {
            when (selected ?: settings.wirelessMode) {
                WirelessHotspotMode.WIFI_P2P -> {
                    connectionImpactTitle.text = getString(R.string.settings_conn_wifi_direct_impact)
                    connectionImpactHint.text = getString(R.string.settings_conn_wifi_direct_hint)
                }
                WirelessHotspotMode.MANUAL, WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> {
                    connectionImpactTitle.text = getString(R.string.settings_conn_hotspot_impact)
                    connectionImpactHint.text = getString(R.string.settings_conn_hotspot_hint)
                }
                WirelessHotspotMode.EXISTING_WIFI -> {
                    connectionImpactTitle.text = getString(R.string.settings_conn_same_lan_impact)
                    connectionImpactHint.text = getString(R.string.settings_conn_same_lan_hint)
                }
            }
        }
        preferredPhoneButton.visibility =
            if (selectedTransport == CarPlayTransport.WIRELESS) View.VISIBLE else View.GONE
        preferredPhoneButton.text = preferredPhoneButtonText()
        if (::wiredOptionsPanel.isInitialized) {
            wiredOptionsPanel.visibility =
                if (selectedTransport == CarPlayTransport.WIRED) View.VISIBLE else View.GONE
            wiredWirelessPairingSwitch.isChecked = settings.wiredWirelessPairingEnabled
            val hasLockdown = Ntda3AirPlayPersistence.hasLockdownRecord(this)
            clearLockdownRecordButton.isEnabled = hasLockdown
            clearLockdownRecordButton.alpha = if (hasLockdown) 1f else 0.55f
        }
        val sessionRunning = carPlaySession.isSessionActiveOrConnecting
        val credentialsMatch = selected != WirelessHotspotMode.EXISTING_WIFI ||
            (sameLanSsidInput.text.toString() == activeSessionSameLanCredentials.first &&
                sameLanPassphraseInput.text.toString() == activeSessionSameLanCredentials.second)
        val targetPhoneMatches = selectedTransport != CarPlayTransport.WIRELESS ||
            settings.preferredBluetoothAddress.equals(activeSessionPreferredBluetoothAddress, ignoreCase = true)
        val activeSessionMatches = sessionRunning &&
            reportedTransport == selectedTransport &&
            (selectedTransport == CarPlayTransport.WIRED ||
                (safeReportedHotspotMode() == selected && targetPhoneMatches && credentialsMatch))
        connectionStartButton.text = getString(
            when {
                carPlaySession.isCarPlayActive && activeSessionMatches -> R.string.niplay_return_carplay
                sessionRunning && activeSessionMatches -> R.string.niplay_connecting
                sessionRunning -> R.string.settings_apply_and_reconnect
                else -> R.string.niplay_start_carplay
            },
        )
        connectionStartButton.isEnabled = !(sessionRunning && !carPlaySession.isCarPlayActive && activeSessionMatches)
    }

    private fun preferredPhoneButtonText(): String = Ntda3PhoneChoices.formatButtonLabel(
        title = getString(R.string.settings_conn_target_phone_title),
        autoLabel = getString(R.string.settings_conn_target_phone_auto),
        connectedSuffix = getString(R.string.settings_conn_target_phone_connected),
        preferredAddress = settings.preferredBluetoothAddress,
        snapshot = latestBluetoothSnapshot,
    )

    private fun preferredTargetDeviceName(): String? {
        val preferred = settings.preferredBluetoothAddress.trim()
        val snapshot = latestBluetoothSnapshot ?: return preferred.takeIf { it.isNotEmpty() }
        if (preferred.isEmpty()) {
            return snapshot.connectedName?.takeIf { it.isNotBlank() }
                ?: snapshot.connectedAddress?.takeIf { it.isNotBlank() }
        }
        return snapshot.pairedDevices.firstOrNull {
            it.address.equals(preferred, ignoreCase = true)
        }?.name?.takeIf { it.isNotBlank() }
            ?: if (snapshot.connectedAddress?.equals(preferred, ignoreCase = true) == true) {
                snapshot.connectedName?.takeIf { it.isNotBlank() } ?: preferred
            } else {
                preferred
            }
    }

    private fun preloadBluetoothSnapshotOnStart() {
        if (latestBluetoothSnapshot != null || executor.isShutdown) return
        runCatching {
            executor.execute {
                val freshSnapshot = runCatching { AnwSocketClient.readBluetoothSnapshot(this) }.getOrNull()
                    ?: return@execute
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    latestBluetoothSnapshot = freshSnapshot
                    refreshHomeTiles()
                    if (currentPage == Page.CONNECTION) renderConnectionOptions()
                    activePhonePickerDialog?.takeIf { it.isShowing }?.update(
                        freshSnapshot,
                        loading = phonePickerSnapshotLoading,
                    )
                }
            }
        }
    }

    private fun openPreferredPhonePicker(reconnectOnSelect: Boolean = false) {
        val previous = activePhonePickerDialog
        activePhonePickerDialog = null
        previous?.dismiss()
        val token = ++phonePickerRefreshToken
        phonePickerSnapshotLoading = true
        refreshHeroPhoneCard()
        val dialog = presentPhonePickerDialog(
            snapshot = latestBluetoothSnapshot,
            reconnectOnSelect = reconnectOnSelect,
            loading = true,
        )
        refreshPhonePickerSnapshot(token, dialog)
    }

    private fun showPreferredPhoneDialog(
        snapshot: AnwBluetoothSnapshot?,
        reconnectOnSelect: Boolean = false,
    ): Ntda3PhonePickerDialog {
        val previous = activePhonePickerDialog
        activePhonePickerDialog = null
        previous?.dismiss()
        ++phonePickerRefreshToken
        phonePickerSnapshotLoading = false
        refreshHeroPhoneCard()
        return presentPhonePickerDialog(
            snapshot = snapshot,
            reconnectOnSelect = reconnectOnSelect,
            loading = false,
        )
    }

    private fun presentPhonePickerDialog(
        snapshot: AnwBluetoothSnapshot?,
        reconnectOnSelect: Boolean,
        loading: Boolean,
    ): Ntda3PhonePickerDialog {
        val previous = activePhonePickerDialog
        activePhonePickerDialog = null
        previous?.dismiss()
        val dialogTitle = getString(
            if (reconnectOnSelect) R.string.settings_overview_switch_phone_dialog_title
            else R.string.settings_conn_target_phone_title,
        )
        val dialogSubtitle = if (reconnectOnSelect) {
            getString(
                R.string.settings_phone_picker_subtitle_reconnect_format,
                wirelessModeLabel(settings.wirelessMode),
            )
        } else {
            getString(R.string.settings_phone_picker_subtitle_save)
        }
        lateinit var created: Ntda3PhonePickerDialog
        created = Ntda3PhonePickerDialog(
            context = this,
            titleText = dialogTitle,
            subtitleText = dialogSubtitle,
            preferredAddress = settings.preferredBluetoothAddress,
            onSelect = { item -> applySelectedPhone(item.address, reconnectOnSelect) },
            onRefresh = {
                val refreshToken = ++phonePickerRefreshToken
                phonePickerSnapshotLoading = true
                refreshHeroPhoneCard()
                created.update(latestBluetoothSnapshot, loading = true)
                refreshPhonePickerSnapshot(refreshToken, created)
            },
            onDismissed = {
                if (activePhonePickerDialog === created) {
                    activePhonePickerDialog = null
                    phonePickerSnapshotLoading = false
                    refreshHeroPhoneCard()
                }
            },
        )
        activePhonePickerDialog = created
        created.show(snapshot, loading)
        return created
    }

    private fun refreshPhonePickerSnapshot(token: Long, dialog: Ntda3PhonePickerDialog) {
        runCatching {
            executor.execute {
                val freshSnapshot = runCatching { AnwSocketClient.readBluetoothSnapshot(this) }.getOrNull()
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (token != phonePickerRefreshToken) return@runOnUiThread
                    phonePickerSnapshotLoading = false
                    if (freshSnapshot != null) {
                        latestBluetoothSnapshot = freshSnapshot
                    }
                    refreshHomeTiles()
                    if (currentPage == Page.CONNECTION) renderConnectionOptions()
                    if (activePhonePickerDialog === dialog && dialog.isShowing) {
                        dialog.update(freshSnapshot ?: latestBluetoothSnapshot, loading = false)
                    }
                }
            }
        }.onFailure {
            if (token == phonePickerRefreshToken) {
                phonePickerSnapshotLoading = false
                refreshHeroPhoneCard()
                if (activePhonePickerDialog === dialog && dialog.isShowing) {
                    dialog.update(latestBluetoothSnapshot, loading = false)
                }
            }
        }
    }

    private fun applySelectedPhone(address: String, reconnectOnSelect: Boolean) {
        settings.preferredBluetoothAddress = address
        recomputeReconnectNeeded()
        refreshHomeTiles()
        if (currentPage == Page.CONNECTION) renderConnectionOptions()
        if (reconnectOnSelect) {
            reconnectFromOverviewPhoneChoice()
        } else if (awaitingBluetoothForWirelessStart) {
            forceWirelessReconnect(pendingWirelessMode ?: settings.wirelessMode, allowDisconnectOther = true)
        } else {
            bluetoothAutoConnector.nudge()
        }
    }

    private fun reconnectFromOverviewPhoneChoice() {
        val mode = settings.wirelessMode
        if (mode == WirelessHotspotMode.EXISTING_WIFI) {
            val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            val ssid = if (::sameLanSsidInput.isInitialized) {
                sameLanSsidInput.text.toString()
            } else {
                preferences.getString("same_lan_ssid", "") ?: ""
            }
            val passphrase = if (::sameLanPassphraseInput.isInitialized) {
                sameLanPassphraseInput.text.toString()
            } else {
                preferences.getString("same_lan_passphrase", "") ?: ""
            }
            val validationError = ManualHotspotValidation.error(ssid, passphrase)
            if (validationError != null) {
                showConnection()
                showDiagnostic(
                    getString(
                        R.string.niplay_same_lan_error_format,
                        Ntda3ValidationText.forError(this, validationError),
                    ),
                )
                return
            }
            forceWirelessReconnect(mode, ssid, passphrase, allowDisconnectOther = true)
            return
        }
        forceWirelessReconnect(mode, allowDisconnectOther = true)
    }

    private fun commitSelectedConnectionMode() {
        val selectedTransport = if (connectionSelectionTouched) {
            pendingTransport
        } else if (carPlaySession.isCarPlayActive || lastCarPlayStatus != null ||
            safeReportedTransport() == CarPlayTransport.WIRELESS
        ) {
            safeReportedTransport()
        } else {
            settings.transport
        }
        val sessionRunning = carPlaySession.isSessionActiveOrConnecting
        if (selectedTransport == CarPlayTransport.WIRED) {
            if (carPlaySession.isCarPlayActive && safeReportedTransport() == CarPlayTransport.WIRED) {
                hideSettings()
            } else if (sessionRunning && safeReportedTransport() == CarPlayTransport.WIRED) {
                showHome()
            } else if (sessionRunning) {
                forceWiredReconnect()
            } else {
                startWiredCarPlay()
            }
            return
        }
        val mode = pendingWirelessMode ?: settings.wirelessMode
        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val targetPhoneMatches = settings.preferredBluetoothAddress.equals(
            activeSessionPreferredBluetoothAddress,
            ignoreCase = true,
        )
        val credentialsMatch = mode != WirelessHotspotMode.EXISTING_WIFI ||
            (sameLanSsidInput.text.toString() == activeSessionSameLanCredentials.first &&
                sameLanPassphraseInput.text.toString() == activeSessionSameLanCredentials.second)
        val activeWirelessWaitingOrRunning =
            (sessionRunning && safeReportedTransport() == CarPlayTransport.WIRELESS && safeReportedHotspotMode() == mode) ||
                (awaitingBluetoothForWirelessStart &&
                    settings.transport == CarPlayTransport.WIRELESS &&
                    settings.wirelessMode == mode)
        if (activeWirelessWaitingOrRunning &&
            targetPhoneMatches &&
            credentialsMatch
        ) {
            if (carPlaySession.isCarPlayActive) hideSettings() else showHome()
            return
        }
        if (mode == WirelessHotspotMode.EXISTING_WIFI) {
            val ssid = sameLanSsidInput.text.toString()
            val passphrase = sameLanPassphraseInput.text.toString()
            val validationError = ManualHotspotValidation.error(ssid, passphrase)
            if (validationError != null) {
                showDiagnostic(
                    getString(
                        R.string.niplay_same_lan_error_format,
                        Ntda3ValidationText.forError(this, validationError),
                    ),
                )
                return
            }
            preferences.edit()
                .putString("same_lan_ssid", ssid)
                .putString("same_lan_passphrase", passphrase)
                .apply()
            if (sessionRunning) {
                forceWirelessReconnect(mode, ssid, passphrase, allowDisconnectOther = true)
            } else {
                startWirelessCarPlay(mode, ssid, passphrase, allowDisconnectOther = true)
            }
        } else {
            if (sessionRunning) {
                forceWirelessReconnect(mode, allowDisconnectOther = true)
            } else {
                startWirelessCarPlay(mode, allowDisconnectOther = true)
            }
        }
    }

    private fun buildDisplayPage() {
        displayPage.addView(pageHeader(getString(R.string.niplay_display_settings)), sectionMargins())
        val banner = createReconnectBanner()
        reconnectBanners += banner
        displayPage.addView(banner, sectionMargins())

        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val positions = mutableListOf(20 to 25, 50 to 25, 80 to 25, 30 to 60, 70 to 60)
        val sizes = listOf(30, 55, 80)
        val opacities = listOf(20, 50, 85, 100)
        var position = preferences.getInt("turn_card_x", ClusterTurnCardOverlay.DEFAULT_X_PERCENT) to
            preferences.getInt("turn_card_y", ClusterTurnCardOverlay.DEFAULT_Y_PERCENT)
        // The saved position joins the rotation, so a value outside the list cannot silently reset it.
        if (position !in positions) positions.add(0, position)
        var size = preferences.getInt("turn_card_size", ClusterTurnCardOverlay.DEFAULT_SIZE_PERCENT)
        var opacity = preferences.getInt("turn_card_opacity", ClusterTurnCardOverlay.DEFAULT_OPACITY_PERCENT)
        fun updateCard() {
            turnCard.setLayout(position.first, position.second, size)
            turnCard.setOpacity(opacity)
            preferences.edit().putInt("turn_card_x", position.first).putInt("turn_card_y", position.second)
                .putInt("turn_card_size", size).putInt("turn_card_opacity", opacity).apply()
        }

        val appearancePanel = panel()
        appearancePanel.addView(sectionLabel(getString(R.string.settings_display_appearance_card), topGap = false))
        appearancePanel.addView(
            settingBlock(
                getString(R.string.settings_night_mode_title),
                segmentedControl(Ntda3NightMode.entries, settings.nightMode, ::nightModeLabel) { picked ->
                    settings.nightMode = picked
                    nightScheduleRow?.visibility = if (picked == Ntda3NightMode.SCHEDULE) View.VISIBLE else View.GONE
                    applyNightModeNow()
                    refreshHomeTiles()
                },
            ),
            matchWidth(),
        )
        appearancePanel.addView(hintText(getString(R.string.settings_night_mode_desc)), matchWidth())

        val initialPreset = (settings.nightScheduleStartMinute to settings.nightScheduleEndMinute).takeIf {
            it in Ntda3Settings.NIGHT_SCHEDULE_PRESETS
        } ?: Ntda3Settings.NIGHT_SCHEDULE_PRESETS.first()
        val scheduleControl = settingBlock(
            getString(R.string.settings_night_schedule_window),
            segmentedControl(
                Ntda3Settings.NIGHT_SCHEDULE_PRESETS,
                initialPreset,
                { (startMin, endMin) -> getString(R.string.settings_night_schedule_format, startMin / 60, endMin / 60) },
            ) { (startMin, endMin) ->
                settings.nightScheduleStartMinute = startMin
                settings.nightScheduleEndMinute = endMin
                applyNightModeNow()
            },
        ).apply {
            visibility = if (settings.nightMode == Ntda3NightMode.SCHEDULE) View.VISIBLE else View.GONE
        }
        nightScheduleRow = scheduleControl
        appearancePanel.addView(scheduleControl, matchWidth())

        appearancePanel.addView(
            settingBlock(
                getString(R.string.settings_display_scale_title),
                segmentedControl(
                    Ntda3Settings.DISPLAY_SCALE_OPTIONS,
                    settings.displayScalePercent,
                    { getString(R.string.settings_percent, it) },
                ) { picked ->
                    if (settings.displayScalePercent != picked) {
                        settings.displayScalePercent = picked
                        markReconnectNeeded()
                        refreshHomeTiles()
                    }
                },
            ),
            matchWidth(),
        )
        appearancePanel.addView(hintText(getString(R.string.settings_display_scale_desc)), matchWidth())

        appearancePanel.addView(
            settingBlock(
                getString(R.string.settings_carplay_size_title),
                segmentedControl(Ntda3CarPlaySize.entries, settings.carPlaySize, ::carPlaySizeLabel) { picked ->
                    if (settings.carPlaySize != picked) {
                        settings.carPlaySize = picked
                        markReconnectNeeded()
                    }
                },
            ),
            matchWidth(),
        )
        appearancePanel.addView(hintText(getString(R.string.settings_carplay_size_desc)), matchWidth())

        appearancePanel.addView(
            settingBlock(
                getString(R.string.settings_frame_rate),
                segmentedControl(listOf(60, 30), settings.displayFps, {
                    getString(R.string.settings_frame_rate_format, it)
                }, ::setDisplayFps),
            ),
            matchWidth(),
        )
        appearancePanel.addView(hintText(getString(R.string.settings_frame_rate_note)), matchWidth())

        appearancePanel.addView(
            settingBlock(
                getString(R.string.settings_dock_title),
                segmentedControl(Ntda3Dock.entries, settings.dock, ::dockLabel) { picked ->
                    if (settings.dock != picked) {
                        settings.dock = picked
                        if (carPlaySession.isCarPlayActive) {
                            if (carPlaySession.applyLiveDock(picked)) {
                                liveDockNeedsReconnect = false
                                activeSessionBaseline = activeSessionBaseline?.copy(dock = picked)
                            } else {
                                liveDockNeedsReconnect = picked != activeSessionBaseline?.dock
                            }
                        }
                        markReconnectNeeded()
                    }
                },
            ),
            matchWidth(),
        )
        appearancePanel.addView(hintText(getString(R.string.settings_dock_desc)), matchWidth())

        val clusterPanel = panel()
        clusterPanel.addView(sectionLabel(getString(R.string.settings_display_cluster_card), topGap = false))
        clusterPanel.addView(settingRow(getString(R.string.settings_cluster_pane), clusterSwitch()), matchWidth())
        clusterContentButton = valueButton(clusterContentText(currentClusterContent)) {
            cycleClusterContent()
        }
        clusterPanel.addView(clusterContentButton, controlParams(Ntda3UiTokens.GAP_S))
        clusterPanel.addView(
            settingBlock(
                getString(R.string.niplay_card_opacity),
                segmentedControl(opacities, opacity, { getString(R.string.settings_percent, it) }) {
                    opacity = it
                    updateCard()
                },
            ),
            matchWidth(),
        )
        clusterPanel.addView(
            settingBlock(
                getString(R.string.niplay_card_size),
                segmentedControl(sizes, size, { getString(R.string.settings_percent, it) }) {
                    size = it
                    updateCard()
                },
            ),
            matchWidth(),
        )
        clusterPanel.addView(
            valueButton(cardPositionText(position)) {
                position = positions[(positions.indexOf(position) + 1) % positions.size]
                (it as Button).text = cardPositionText(position)
                updateCard()
            },
            controlParams(Ntda3UiTokens.GAP_M),
        )

        displayPage.addView(twoColumnBento(appearancePanel, clusterPanel), matchWidth())
        updateCard()
    }

    private fun carPlaySizeLabel(size: Ntda3CarPlaySize): String = when (size) {
        Ntda3CarPlaySize.AUTOMATIC -> getString(R.string.settings_carplay_size_auto)
        Ntda3CarPlaySize.LARGE -> getString(R.string.settings_carplay_size_large)
        Ntda3CarPlaySize.MEDIUM -> getString(R.string.settings_carplay_size_medium)
        Ntda3CarPlaySize.SMALL -> getString(R.string.settings_carplay_size_small)
    }

    private fun dockLabel(dock: Ntda3Dock): String = when (dock) {
        Ntda3Dock.AUTOMATIC -> getString(R.string.settings_dock_auto)
        Ntda3Dock.DRIVER_SIDE -> getString(R.string.settings_dock_driver)
        Ntda3Dock.BOTTOM -> getString(R.string.settings_dock_bottom)
    }

    private fun buildAudioPage() {
        audioPage.addView(pageHeader(getString(R.string.settings_audio_title)), sectionMargins())
        val banner = createReconnectBanner()
        reconnectBanners += banner
        audioPage.addView(banner, sectionMargins())

        val bufferCard = panel().apply {
            addView(sectionLabel(getString(R.string.settings_audio_buffer_card), topGap = false))
            addView(hintText(getString(R.string.settings_audio_ntda3_note)), matchWidth())
            addView(
                settingBlock(
                    getString(R.string.settings_audio_wireless_buffer),
                    segmentedControl(
                        MediaAudioBuffer.wirelessPresets,
                        settings.wirelessMediaBufferMs,
                        { getString(R.string.settings_audio_ms_format, it) },
                    ) { picked ->
                        if (settings.wirelessMediaBufferMs != picked) {
                            settings.wirelessMediaBufferMs = picked
                            markReconnectNeeded()
                            refreshHomeTiles()
                        }
                    },
                ),
                matchWidth(),
            )
            addView(
                settingBlock(
                    getString(R.string.settings_audio_wired_buffer),
                    segmentedControl(
                        Ntda3Settings.WIRED_BUFFER_OPTIONS,
                        settings.wiredMediaBufferMs,
                        { getString(R.string.settings_audio_ms_format, it) },
                    ) { picked ->
                        if (settings.wiredMediaBufferMs != picked) {
                            settings.wiredMediaBufferMs = picked
                            markReconnectNeeded()
                            refreshHomeTiles()
                        }
                    },
                ),
                matchWidth(),
            )
            addView(
                settingBlock(
                    getString(R.string.settings_audio_nav_attenuation),
                    segmentedControl(
                        Ntda3Settings.NAV_ATTENUATION_OPTIONS,
                        settings.navigationAttenuationDb,
                        { getString(R.string.settings_audio_db_format, it) },
                    ) { picked ->
                        settings.navigationAttenuationDb = picked
                        carPlaySession.setNavigationAttenuationDb(picked)
                        refreshHomeTiles()
                    },
                ),
                matchWidth(),
            )
        }

        val focusCard = panel().apply {
            addView(sectionLabel(getString(R.string.settings_audio_focus_card), topGap = false))
            fun toggleRow(
                titleRes: Int,
                hintRes: Int,
                initial: Boolean,
                onChange: (Boolean) -> Unit,
            ): View {
                val box = Ntda3SwitchCheckBox(this@NiPlayActivity).apply {
                    contentDescription = getString(titleRes)
                    isChecked = initial
                    setOnCheckedChangeListener { _, checked ->
                        onChange(checked)
                        markReconnectNeeded()
                    }
                }
                return settingRow(getString(titleRes), box, getString(hintRes))
            }
            val audioToggles = listOf(
                Triple(R.string.settings_audio_focus, R.string.settings_audio_focus_hint,
                    settings.audioFocusEnabled) to { v: Boolean -> settings.audioFocusEnabled = v },
                Triple(R.string.settings_audio_focus_yield, R.string.settings_audio_focus_yield_hint,
                    settings.audioFocusAutoYield) to { v: Boolean -> settings.audioFocusAutoYield = v },
                Triple(R.string.settings_audio_nav_prompt_focus, R.string.settings_audio_nav_prompt_focus_hint,
                    settings.navigationPromptFocus) to { v: Boolean -> settings.navigationPromptFocus = v },
                Triple(R.string.settings_audio_buffered_main, R.string.settings_audio_buffered_main_hint,
                    settings.mainBufferedAudio) to { v: Boolean -> settings.mainBufferedAudio = v },
                Triple(R.string.settings_audio_wideband_speech, R.string.settings_audio_wideband_speech_hint,
                    settings.speechWithout8And16Khz) to { v: Boolean -> settings.speechWithout8And16Khz = v },
                Triple(R.string.settings_audio_call_native_rate, R.string.settings_audio_call_native_rate_hint,
                    settings.callAtCallRate) to { v: Boolean -> settings.callAtCallRate = v },
                Triple(R.string.settings_audio_call_aec, R.string.settings_audio_call_aec_hint,
                    settings.callEchoCancellation) to { v: Boolean -> settings.callEchoCancellation = v },
                Triple(R.string.settings_audio_call_voice_filter, R.string.settings_audio_call_voice_filter_hint,
                    settings.callVoiceFilter) to { v: Boolean -> settings.callVoiceFilter = v },
            )
            audioToggles.forEachIndexed { index, (spec, setter) ->
                if (index > 0) {
                    addView(
                        vehicleDivider(),
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            maxOf(1, dp(Ntda3UiTokens.DIVIDER_HEIGHT)),
                        ).apply {
                            topMargin = dp(Ntda3UiTokens.GAP_S)
                            bottomMargin = dp(Ntda3UiTokens.GAP_S)
                        },
                    )
                }
                addView(
                    toggleRow(spec.first, spec.second, spec.third, setter),
                    matchWidth().apply { if (index == 0) topMargin = dp(Ntda3UiTokens.GAP_XS) },
                )
            }
        }

        audioPage.addView(twoColumnBento(bufferCard, focusCard), matchWidth())
    }

    /** Off-session switches persist pre-selection; live switches change labels/persistence only once delivered. */
    private fun cycleClusterContent() {
        val contents = listOf(
            CarPlayClusterDisplay.Content.MAP,
            CarPlayClusterDisplay.Content.TURN_CARD,
            CarPlayClusterDisplay.Content.INSTRUMENTS,
        )
        val next = contents[(contents.indexOf(currentClusterContent) + 1) % contents.size]
        if (!carPlaySession.isCarPlayActive) {
            ++clusterSelectionGeneration
            currentClusterContent = next
            settings.clusterContent = next
            clusterContentButton?.text = clusterContentText(next)
            updateTurnCard()
            showDiagnostic(getString(R.string.niplay_cluster_content_format, clusterContentLabel(next)))
            return
        }
        val selection = ++clusterSelectionGeneration
        carPlaySession.showClusterContent(next) { delivered ->
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (delivered && selection == clusterSelectionGeneration) {
                    currentClusterContent = next
                    settings.clusterContent = next
                    clusterContentButton?.text = clusterContentText(next)
                    updateTurnCard()
                }
                showDiagnostic(
                    if (delivered) getString(R.string.niplay_cluster_content_format, clusterContentLabel(next))
                    else getString(R.string.niplay_cluster_content_not_ready),
                )
            }
        }
    }

    private fun clusterContentLabel(content: CarPlayClusterDisplay.Content): String =
        getString(
            when (content) {
                CarPlayClusterDisplay.Content.MAP -> R.string.settings_cluster_content_map
                CarPlayClusterDisplay.Content.INSTRUMENTS -> R.string.settings_cluster_content_instruments
                else -> R.string.settings_cluster_content_turn_card
            },
        )

    private fun clusterContentText(content: CarPlayClusterDisplay.Content): String =
        getString(
            R.string.settings_value_format,
            getString(R.string.niplay_cluster_content),
            clusterContentLabel(content),
        )

    private fun cardPositionText(position: Pair<Int, Int>): String =
        getString(
            R.string.settings_value_format,
            getString(R.string.niplay_card_position),
            getString(R.string.settings_card_position_format, position.first, position.second),
        )

    private fun setDisplayFps(value: Int) {
        if (settings.displayFps == value) return
        settings.displayFps = value
        markReconnectNeeded()
        refreshHomeTiles()
        // Deliberately no reconnect here: the new rate is offered on the next connection.
        appendDiagnostic(getString(R.string.settings_frame_rate_note))
    }

    private fun markReconnectNeeded() {
        recomputeReconnectNeeded()
    }

    private fun captureSessionBaseline() {
        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        activeSessionBaseline = settings.snapshot()
        activeSessionPreferredBluetoothAddress = settings.preferredBluetoothAddress
        activeSessionSameLanCredentials = (preferences.getString("same_lan_ssid", "") ?: "") to
            (preferences.getString("same_lan_passphrase", "") ?: "")
        liveDockNeedsReconnect = false
        reconnectNeeded = false
        updateReconnectBanners()
    }

    private fun recomputeReconnectNeeded() {
        if (!carPlaySession.isCarPlayActive && !carPlaySession.isSessionActiveOrConnecting) {
            reconnectNeeded = false
            updateReconnectBanners()
            return
        }
        val baseline = activeSessionBaseline ?: settings.snapshot().also { activeSessionBaseline = it }
        val current = settings.snapshot()
        reconnectNeeded = liveDockNeedsReconnect || hasPendingRestartChanges(baseline, current)
        updateReconnectBanners()
    }

    private fun hasPendingRestartChanges(baseline: Ntda3Settings, current: Ntda3Settings): Boolean =
        baseline.clusterVisible != current.clusterVisible ||
            baseline.displayFps != current.displayFps ||
            baseline.displayScalePercent != current.displayScalePercent ||
            baseline.carPlaySize != current.carPlaySize ||
            baseline.rightHandDrive != current.rightHandDrive ||
            baseline.wirelessMediaBufferMs != current.wirelessMediaBufferMs ||
            baseline.wiredMediaBufferMs != current.wiredMediaBufferMs ||
            baseline.audioFocusEnabled != current.audioFocusEnabled ||
            baseline.audioFocusAutoYield != current.audioFocusAutoYield ||
            baseline.navigationPromptFocus != current.navigationPromptFocus ||
            baseline.mainBufferedAudio != current.mainBufferedAudio ||
            baseline.speechWithout8And16Khz != current.speechWithout8And16Khz ||
            baseline.callAtCallRate != current.callAtCallRate ||
            baseline.callEchoCancellation != current.callEchoCancellation ||
            baseline.callVoiceFilter != current.callVoiceFilter ||
            baseline.preferredBluetoothAddress != current.preferredBluetoothAddress ||
            baseline.shareLocationToIphone != current.shareLocationToIphone ||
            baseline.wiredWirelessPairingEnabled != current.wiredWirelessPairingEnabled ||
            baseline.videoInCarEnabled != current.videoInCarEnabled

    private fun updateReconnectBanners() {
        val visible = if (reconnectNeeded && carPlaySession.isCarPlayActive) View.VISIBLE else View.GONE
        reconnectBanners.forEach { it.visibility = visible }
    }

    private fun createReconnectBanner(): LinearLayout = LinearLayout(this).apply {
        orientation = if (narrowWindow()) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPaddingRelative(dp(Ntda3UiTokens.PANEL_PADDING), dp(Ntda3UiTokens.GAP_M),
            dp(Ntda3UiTokens.PANEL_PADDING), dp(Ntda3UiTokens.GAP_M))
        background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.PANEL_RADIUS, Ntda3UiTokens.WARN_BORDER)
        val label = TextView(this@NiPlayActivity).apply {
            text = getString(R.string.settings_reconnect_banner)
            textSize = Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.WARN)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val action = primaryButton(getString(R.string.settings_reconnect_now)) {
            reconnectActiveSessionFromBanner()
        }
        if (orientation == LinearLayout.HORIZONTAL) {
            addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) })
            addView(action, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(Ntda3UiTokens.CONTROL_HEIGHT)))
        } else {
            addView(label, matchWidth())
            addView(action, controlParams(Ntda3UiTokens.GAP_S))
        }
    }

    private fun reconnectActiveSessionFromBanner() {
        reconnectNeeded = false
        updateReconnectBanners()
        val activeTransport = if (carPlaySession.isCarPlayActive) safeReportedTransport() else settings.transport
        val activeMode = if (carPlaySession.isCarPlayActive) safeReportedHotspotMode() else settings.wirelessMode
        if (activeTransport == CarPlayTransport.WIRED) {
            forceWiredReconnect()
        } else {
            forceWirelessReconnect(activeMode, allowDisconnectOther = true)
        }
    }

    private fun buildVehiclePage() {
        vehiclePage.addView(
            pageHeader(
                getString(R.string.niplay_vehicle_page_title),
                trailingButton = buildVehicleStatusPills(),
            ),
            sectionMargins(),
        )
        val banner = createReconnectBanner()
        reconnectBanners += banner
        vehiclePage.addView(banner, sectionMargins())

        vehiclePreferencesPanel = panel().apply {
            addView(sectionLabel(getString(R.string.settings_vehicle_preferences_card)))
            addView(
                settingBlock(
                    getString(R.string.settings_driving_side_title),
                    segmentedControl(
                        listOf(false, true),
                        settings.rightHandDrive,
                        { rhd ->
                            getString(if (rhd) R.string.settings_driving_side_right else R.string.settings_driving_side_left)
                        },
                    ) { picked ->
                        if (settings.rightHandDrive != picked) {
                            settings.rightHandDrive = picked
                            markReconnectNeeded()
                        }
                    },
                ),
                matchWidth(),
            )
            addView(hintText(getString(R.string.settings_driving_side_desc)), matchWidth())

            val shareLocationSwitch = Ntda3SwitchCheckBox(this@NiPlayActivity).apply {
                contentDescription = getString(R.string.settings_location_share_title)
                isChecked = settings.shareLocationToIphone
                setOnCheckedChangeListener { _, checked ->
                    if (settings.shareLocationToIphone != checked) {
                        settings.shareLocationToIphone = checked
                        markReconnectNeeded()
                    }
                }
            }
            addView(
                settingRow(
                    getString(R.string.settings_location_share_title),
                    shareLocationSwitch,
                    getString(R.string.settings_location_share_hint),
                ),
                matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_M) },
            )

            addView(
                settingBlock(
                    getString(R.string.settings_oem_button_title),
                    segmentedControl(
                        Ntda3OemButtonAction.entries,
                        settings.oemButtonAction,
                        { action ->
                            getString(
                                if (action == Ntda3OemButtonAction.CAR_HOME) {
                                    R.string.settings_oem_button_car_home
                                } else {
                                    R.string.settings_oem_button_niplay
                                },
                            )
                        },
                    ) { picked ->
                        settings.oemButtonAction = picked
                    },
                ),
                matchWidth(),
            )
            addView(hintText(getString(R.string.settings_oem_button_desc)), matchWidth())

            val videoInCarSwitch = Ntda3SwitchCheckBox(this@NiPlayActivity).apply {
                contentDescription = getString(R.string.settings_video_in_car_title)
                isChecked = settings.videoInCarEnabled
                setOnCheckedChangeListener { _, checked ->
                    if (settings.videoInCarEnabled != checked) {
                        settings.videoInCarEnabled = checked
                        markReconnectNeeded()
                        refreshVideoInCarStatus()
                    }
                }
            }
            addView(
                settingRow(
                    getString(R.string.settings_video_in_car_title),
                    videoInCarSwitch,
                    getString(R.string.settings_video_in_car_hint),
                ),
                matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_M) },
            )
            videoInCarStatusView = TextView(this@NiPlayActivity).apply {
                textSize = Ntda3UiTokens.TEXT_HINT
                setPaddingRelative(
                    dp(Ntda3UiTokens.GAP_M),
                    dp(Ntda3UiTokens.GAP_S),
                    dp(Ntda3UiTokens.GAP_M),
                    dp(Ntda3UiTokens.GAP_S),
                )
            }
            addView(
                videoInCarStatusView,
                matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_XS) },
            )
            refreshVideoInCarStatus()
        }
        vehicleContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        attachVehiclePreferencesPanel(vehicleContent, sectionMargins())
        vehiclePage.addView(vehicleContent, matchWidth())
    }

    private fun buildVehicleStatusPills(): LinearLayout {
        val compact = narrowWindow()
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = getString(R.string.niplay_vehicle_events_note)
        }
        if (!compact) {
            strip.addView(
                vehicleStatusBadge(
                    getString(R.string.niplay_vehicle_poll_pill),
                    Ntda3UiTokens.ACTIVE_BG,
                    Ntda3UiTokens.ACTIVE_BORDER,
                    Ntda3UiTokens.STATUS_ACTIVE,
                    Ntda3UiTokens.STATUS_ACTIVE,
                ).first,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(Ntda3UiTokens.GAP_S) },
            )
        }
        val (eventsPill, dotView, textView) = vehicleStatusBadge(
            getString(if (compact) R.string.niplay_vehicle_events_compact_status else R.string.niplay_vehicle_events_gated_pill),
            Ntda3UiTokens.WARN_BG,
            Ntda3UiTokens.WARN_BORDER,
            Ntda3UiTokens.WARN,
            if (compact) Ntda3UiTokens.STATUS_ACTIVE else Ntda3UiTokens.WARN,
        )
        vehicleEventsPill = eventsPill
        vehicleEventsPillDot = dotView
        vehicleEventsPillText = textView
        strip.addView(eventsPill)
        return strip
    }

    private fun attachVehiclePreferencesPanel(parent: ViewGroup, params: ViewGroup.LayoutParams) {
        (vehiclePreferencesPanel.parent as? ViewGroup)?.removeView(vehiclePreferencesPanel)
        parent.addView(vehiclePreferencesPanel, params)
    }

    private fun refreshVideoInCarStatus() {
        val update = {
            if (!isFinishing && !isDestroyed) {
                val view = videoInCarStatusView
                if (view != null) {
                    val status = Ntda3VideoInCar.currentStatus()
                    val liveDecision = evaluateParkedState(vehicleSignals?.currentSnapshot() ?: latestVehicleSignals)
                    val reason = status.parkedReason ?: liveDecision.reason
                    val (baseText, bgColor, borderColor, textColor) = when {
                        !settings.videoInCarEnabled -> Quadruple(
                            getString(R.string.niplay_video_status_off),
                            Ntda3UiTokens.PANEL_ALT,
                            Ntda3UiTokens.TILE_BORDER,
                            Ntda3UiTokens.MUTED,
                        )
                        carPlaySession.isCarPlayActive && !status.attached -> Quadruple(
                            getString(R.string.niplay_video_status_pending_reconnect),
                            Ntda3UiTokens.WARN_BG,
                            Ntda3UiTokens.WARN_BORDER,
                            Ntda3UiTokens.WARN,
                        )
                        status.negotiated == false -> Quadruple(
                            getString(R.string.niplay_video_status_not_negotiated),
                            Ntda3UiTokens.WARN_BG,
                            Ntda3UiTokens.WARN_BORDER,
                            Ntda3UiTokens.WARN,
                        )
                        status.attached && status.negotiated == true && status.allowed -> Quadruple(
                            getString(R.string.niplay_video_status_ready),
                            Ntda3UiTokens.ACTIVE_BG,
                            Ntda3UiTokens.ACTIVE_BORDER,
                            Ntda3UiTokens.STATUS_ACTIVE,
                        )
                        status.attached && status.negotiated == true && !status.allowed -> Quadruple(
                            getString(R.string.niplay_video_status_blocked_format, parkedReasonLabel(reason)),
                            Ntda3UiTokens.WARN_BG,
                            Ntda3UiTokens.WARN_BORDER,
                            Ntda3UiTokens.WARN,
                        )
                        else -> Quadruple(
                            getString(R.string.niplay_video_status_waiting_session, parkedReasonLabel(reason)),
                            Ntda3UiTokens.PANEL_ALT,
                            Ntda3UiTokens.TILE_BORDER,
                            Ntda3UiTokens.MUTED,
                        )
                    }
                    val fullText = when (status.lastFailureReason) {
                        Ntda3VideoFailureReason.FAIRPLAY_DRM -> getString(
                            R.string.niplay_video_status_last_error_format,
                            baseText,
                            getString(R.string.niplay_video_fairplay_unsupported),
                        )
                        Ntda3VideoFailureReason.NO_NETWORK -> getString(
                            R.string.niplay_video_status_last_error_format,
                            baseText,
                            getString(R.string.niplay_video_no_internet),
                        )
                        null -> baseText
                        else -> getString(
                            R.string.niplay_video_status_last_error_format,
                            baseText,
                            getString(R.string.niplay_video_cannot_play),
                        )
                    }
                    view.text = fullText
                    view.setTextColor(textColor)
                    view.background = rounded(bgColor, Ntda3UiTokens.INNER_RADIUS, borderColor)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            update()
        } else {
            uiHandler.post(update)
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun parkedReasonLabel(reason: Ntda3ParkedReason): String = when (reason) {
        Ntda3ParkedReason.PARKED -> getString(R.string.niplay_video_status_reason_parked)
        Ntda3ParkedReason.MOVING -> getString(R.string.niplay_video_status_reason_moving)
        Ntda3ParkedReason.REVERSING -> getString(R.string.niplay_video_status_reason_reversing)
        Ntda3ParkedReason.BRAKE_RELEASED -> getString(R.string.niplay_video_status_reason_brake_released)
        Ntda3ParkedReason.BRAKE_UNKNOWN -> getString(R.string.niplay_video_status_reason_brake_unknown)
        Ntda3ParkedReason.NO_SIGNAL -> getString(R.string.niplay_video_status_reason_no_signal)
        Ntda3ParkedReason.STALE_SIGNAL -> getString(R.string.niplay_video_status_reason_stale)
    }

    private fun buildDiagnosticsPage() {
        diagnosticsPage.addView(pageHeader(getString(R.string.niplay_diagnostics)), sectionMargins())

        val leftCard = panel()
        leftCard.addView(sectionLabel(getString(R.string.settings_diagnostics_stages)))
        stageStateViews.clear()
        Ntda3Diagnostics.STAGE_LABELS.forEach { label ->
            val state = TextView(this).apply {
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
            }
            stageStateViews += state
            leftCard.addView(settingRow(getString(label), state), matchWidth())
        }
        leftCard.addView(sectionLabel(getString(R.string.settings_diag_export_card)))
        leftCard.addView(hintText(getString(R.string.settings_diag_export_desc)), matchWidth())
        val fileBtn = secondaryButton(getString(R.string.settings_diag_export_file)) {
            exportDiagnosticReportFile()
        }
        leftCard.addView(fileBtn, controlParams(Ntda3UiTokens.GAP_XS))
        diagExportStatusView = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            visibility = View.GONE
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_S), 0, 0)
        }
        leftCard.addView(diagExportStatusView, matchWidth())

        val rightCard = panel()
        rightCard.addView(sectionLabel(getString(R.string.settings_diagnostics_failure)))
        lastFailureView = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.TEXT)
        }
        rightCard.addView(lastFailureView, matchWidth())
        rightCard.addView(sectionLabel(getString(R.string.settings_diagnostics_first_frame)))
        firstFrameView = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
        }
        rightCard.addView(firstFrameView, matchWidth())
        rightCard.addView(sectionLabel(getString(R.string.settings_diagnostics_log)))
        probeButton = secondaryButton(getString(R.string.niplay_probe_wired_usb)) { startProbe() }
        rightCard.addView(probeButton, controlParams(Ntda3UiTokens.GAP_XS))
        statusView = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_S), 0, 0)
        }
        rightCard.addView(statusView, matchWidth())

        diagnosticsPage.addView(twoColumnBento(leftCard, rightCard), matchWidth())
    }

    private fun exportDiagnosticReportFile() {
        val content = buildRedactedReportText()
        executor.execute {
            val saved = runCatching { Ntda3DiagnosticExport.saveReport(this, content) }
            runOnUiThread {
                val label = diagExportStatusView ?: return@runOnUiThread
                label.visibility = View.VISIBLE
                label.text = saved.fold(
                    onSuccess = { file -> getString(R.string.settings_diag_saved_format, file.absolutePath) },
                    onFailure = { getString(R.string.settings_diag_export_failed) },
                )
            }
        }
    }

    private fun buildRedactedReportText(): String {
        val raw = synchronized(probeDiagnostics) { probeDiagnostics.toList() }
        return Ntda3DiagnosticExport.formatReport(
            context = this,
            status = lastCarPlayStatus,
            sessionActive = carPlaySession.isCarPlayActive,
            reachedStage = reachedStage,
            firstFrame = lastFirstFrameText,
            transport = safeReportedTransport(),
            wirelessMode = safeReportedHotspotMode(),
            rawLines = raw,
            otaSummary = otaStore.diagnosticSummary(System.currentTimeMillis()),
            wirelessTimingSummary = latestStage0WirelessTimingSummary
                ?: carPlaySession.latestWirelessTimingSummary(),
        )
    }

    /** Renders what the engine reported: stages reached, the last failure and the first-frame timing. */
    private fun renderDiagnostics() {
        val report = Ntda3Diagnostics.report(
            this,
            lastCarPlayStatus,
            carPlaySession.isCarPlayActive,
            reachedStage,
            lastFirstFrameText,
            safeReportedTransport(),
            safeReportedHotspotMode(),
        )
        report.stages.forEachIndexed { index, stage ->
            stageStateViews.getOrNull(index)?.let { state ->
                state.text = getString(stage.state.labelRes)
                state.setTextColor(stage.state.color)
            }
        }
        lastFailureView.text = report.failure ?: getString(R.string.settings_diagnostics_none)
        firstFrameView.text = report.firstFrame ?: getString(R.string.settings_diagnostics_none)
    }

    /** Placeholders only: the preview never owns a SurfaceView and never claims a live stream. */
    private fun buildPreviewPage() {
        previewPage.addView(pageHeader(getString(R.string.settings_preview_title)), sectionMargins())
        previewPage.addView(hintText(getString(R.string.settings_preview_demo)))
        val previewPanel = panel()
        val narrow = narrowWindow()
        val height = dp(Ntda3UiTokens.PREVIEW_HEIGHT)
        val gap = dp(Ntda3UiTokens.GAP_M)
        previewRow = LinearLayout(this).apply {
            orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            addView(
                placeholder(getString(R.string.settings_preview_main)),
                if (narrow) matchWidth().apply { this.height = height }
                else LinearLayout.LayoutParams(0, height, 2f),
            )
            previewCluster = placeholder(getString(R.string.settings_cluster_pane), turnCardPlaceholder())
                .also { it.visibility = if (settings.clusterVisible) View.VISIBLE else View.GONE }
            addView(
                previewCluster,
                if (narrow) matchWidth().apply {
                    this.height = height
                    topMargin = gap
                } else LinearLayout.LayoutParams(0, height, 1f).apply { marginStart = gap },
            )
        }
        previewPanel.addView(previewRow, matchWidth())
        // One setting, one control: the preview only reports the state the Display page owns.
        previewClusterState = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.TEXT)
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_M), 0, 0)
        }
        previewPanel.addView(previewClusterState, matchWidth())
        previewPanel.addView(hintText(getString(R.string.settings_preview_change_in_display)), matchWidth())
        previewPage.addView(previewPanel, sectionMargins())
        applyClusterVisibility()
        previewPage.addView(hintText(getString(R.string.settings_preview_note)))
    }

    private fun buildAboutPage() {
        aboutPage.addView(pageHeader(getString(R.string.settings_about_title)), sectionMargins())

        val leftCard = panel().apply {
            addView(sectionLabel(getString(R.string.settings_language_card), topGap = false))
            addView(
                segmentedControl(Ntda3Language.entries, settings.appLanguage, ::languageLabel) { picked ->
                    if (settings.appLanguage != picked) {
                        settings.appLanguage = picked
                        Ntda3Locale.apply(this@NiPlayActivity, picked)
                        rebuildSettingsOverlayInPlace(Page.ABOUT)
                    }
                },
                matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_S) },
            )
        }

        val rightCard = panel().apply {
            addView(sectionLabel(getString(R.string.settings_about_info_card), topGap = false))
            addView(TextView(this@NiPlayActivity).apply {
                text = "${getString(R.string.settings_about_version_format, BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT)} · ${BuildConfig.GIT_BUILD_STAMP}"
                textSize = Ntda3UiTokens.TEXT_BODY
                setTextColor(Ntda3UiTokens.TEXT)
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_S), 0, dp(Ntda3UiTokens.GAP_S))
            }, matchWidth())
        }

        aboutPage.addView(twoColumnBento(leftCard, rightCard), sectionMargins())

        val otaCard = panel().apply {
            addView(sectionLabel(getString(R.string.settings_update_card), topGap = false))
            otaStatusText = TextView(this@NiPlayActivity).apply {
                textSize = Ntda3UiTokens.TEXT_BODY
                setTextColor(Ntda3UiTokens.TEXT)
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_S), 0, dp(Ntda3UiTokens.GAP_S))
            }
            addView(otaStatusText, matchWidth())
            otaActionButton = primaryButton(getString(R.string.settings_update_check)) {
                onOtaActionClicked()
            }
            addView(otaActionButton, controlParams(Ntda3UiTokens.GAP_XS))
            otaAutoCheckSwitch = Ntda3SwitchCheckBox(this@NiPlayActivity).apply {
                contentDescription = getString(R.string.settings_update_auto_check)
                isChecked = otaStore.autoCheckEnabled
                setOnCheckedChangeListener { _, checked ->
                    otaStore.autoCheckEnabled = checked
                }
            }
            addView(
                settingRow(
                    getString(R.string.settings_update_auto_check),
                    otaAutoCheckSwitch,
                    getString(R.string.settings_update_auto_check_hint),
                ),
                matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_M) },
            )
            otaLanUrlText = TextView(this@NiPlayActivity).apply {
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_M), 0, 0)
                text = getString(R.string.settings_update_lan_default_hint)
            }
            addView(otaLanUrlText, matchWidth())
        }
        aboutPage.addView(otaCard, matchWidth())
        refreshOtaUi()
    }

    private fun scheduleStartupOtaCheck() {
        val now = System.currentTimeMillis()
        if (!otaClient.isConfigured(otaConfig) || !otaStore.shouldAutoCheck(now)) return
        uiHandler.postDelayed({
            if (!isFinishing && !isDestroyed && !carPlaySession.isSessionActiveOrConnecting && otaStage == OtaStage.IDLE) {
                startOtaCheck(userInitiated = false)
            }
        }, OTA_STARTUP_DELAY_MILLIS)
    }

    private fun onOtaActionClicked() {
        if (otaStage == OtaStage.READY) {
            installDownloadedOta()
            return
        }
        if (!otaClient.isConfigured(otaConfig)) return
        when (otaStage) {
            OtaStage.IDLE -> startOtaCheck(userInitiated = true)
            OtaStage.FAILED -> {
                if (otaAvailableRelease != null) {
                    startOtaDownload()
                } else {
                    startOtaCheck(userInitiated = true)
                }
            }
            OtaStage.AVAILABLE -> startOtaDownload()
            OtaStage.READY -> installDownloadedOta()
            OtaStage.CHECKING, OtaStage.DOWNLOADING, OtaStage.VERIFYING -> Unit
        }
    }

    private fun startOtaCheck(userInitiated: Boolean) {
        if (!otaClient.isConfigured(otaConfig)) {
            refreshOtaUi()
            return
        }
        if (otaStage == OtaStage.CHECKING || otaStage == OtaStage.DOWNLOADING || otaStage == OtaStage.VERIFYING) {
            return
        }
        val generation = ++otaGeneration
        otaStage = OtaStage.CHECKING
        otaMessage = null
        refreshOtaUi()

        val configSnapshot = otaConfig
        val clientSnapshot = otaClient
        val appContext = applicationContext
        otaExecutor.execute {
            val outcome = runCatching {
                clientSnapshot.checkLatest(
                    context = appContext,
                    config = configSnapshot,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    currentGitStamp = BuildConfig.GIT_BUILD_STAMP,
                )
            }
            uiHandler.post {
                if (generation != otaGeneration || isFinishing || isDestroyed) return@post
                val now = System.currentTimeMillis()
                outcome.fold(
                    onSuccess = { release ->
                        otaAvailableRelease = release
                        otaDownloadedApk = null
                        if (release == null) {
                            otaStore.clearAvailableRelease()
                            otaStore.recordCheckOutcome(now, "up-to-date")
                            otaStage = OtaStage.IDLE
                            otaMessage = if (userInitiated) getString(R.string.settings_update_up_to_date) else null
                        } else {
                            otaStore.saveAvailableRelease(release)
                            otaStore.recordCheckOutcome(now, "found:${release.gitStamp}")
                            otaStage = OtaStage.AVAILABLE
                            otaMessage = null
                        }
                        refreshOtaUi()
                        refreshHomeTiles()
                    },
                    onFailure = { failure ->
                        val detail = failure.message?.take(120) ?: failure.javaClass.simpleName
                        otaStore.recordCheckOutcome(now, "error:${failure.javaClass.simpleName}")
                        if (userInitiated) {
                            otaStage = OtaStage.FAILED
                            otaMessage = getString(R.string.settings_update_failed_format, detail)
                        } else {
                            otaStage = if (otaAvailableRelease != null) OtaStage.AVAILABLE else OtaStage.IDLE
                        }
                        refreshOtaUi()
                        refreshHomeTiles()
                    },
                )
            }
        }
    }

    private fun startOtaDownload() {
        val targetRelease = otaAvailableRelease ?: return
        if (!otaClient.isConfigured(otaConfig)) return
        val generation = ++otaGeneration
        otaStage = OtaStage.DOWNLOADING
        otaProgressPercent = 0
        otaMessage = null
        otaDownloadedApk = null
        refreshOtaUi()

        val configSnapshot = otaConfig
        val clientSnapshot = otaClient
        val appContext = applicationContext
        otaExecutor.execute {
            val outcome = runCatching {
                clientSnapshot.downloadAndVerify(
                    context = appContext,
                    config = configSnapshot,
                    release = targetRelease,
                    onProgress = { written, total ->
                        val percent = total?.takeIf { it > 0L }?.let { ((written * 100L) / it).toInt().coerceIn(0, 100) }
                        if (percent != null && percent != otaProgressPercent) {
                            uiHandler.post {
                                if (generation != otaGeneration || isFinishing || isDestroyed) return@post
                                otaProgressPercent = percent
                                if (percent >= 100) {
                                    otaStage = OtaStage.VERIFYING
                                }
                                refreshOtaUi(refreshLanHint = false)
                            }
                        }
                    },
                )
            }
            uiHandler.post {
                if (generation != otaGeneration || isFinishing || isDestroyed) return@post
                outcome.fold(
                    onSuccess = { apkFile ->
                        otaDownloadedApk = apkFile
                        otaStage = OtaStage.READY
                        otaMessage = null
                        refreshOtaUi()
                        refreshHomeTiles()
                    },
                    onFailure = { failure ->
                        val detail = failure.message?.take(120) ?: failure.javaClass.simpleName
                        otaStage = OtaStage.FAILED
                        otaMessage = getString(R.string.settings_update_failed_format, detail)
                        refreshOtaUi()
                        refreshHomeTiles()
                    },
                )
            }
        }
    }

    private fun installDownloadedOta() {
        val apkFile = otaDownloadedApk ?: return
        try {
            Ntda3OtaClient.launchInstaller(this, apkFile)
        } catch (failure: Exception) {
            val detail = failure.message?.take(120) ?: failure.javaClass.simpleName
            otaStage = OtaStage.FAILED
            otaMessage = getString(R.string.settings_update_failed_format, detail)
            refreshOtaUi()
        }
    }

    private fun refreshOtaUi() = refreshOtaUi(refreshLanHint = true)

    private fun refreshOtaUi(refreshLanHint: Boolean) {
        if (!::otaStatusText.isInitialized || !::otaActionButton.isInitialized) return
        if (refreshLanHint) refreshLanOtaHint()
        val release = otaAvailableRelease
        if (otaStage == OtaStage.READY) {
            val label = release?.gitStamp?.takeUnless { it == "lan" }
                ?: release?.let { "#${it.versionCode}" }
                ?: otaDownloadedApk?.name.orEmpty()
            otaStatusText.text = "${getString(R.string.settings_update_ready_format, label)}\n${getString(R.string.settings_update_saved_hint)}"
            otaActionButton.text = getString(R.string.settings_update_install)
            otaActionButton.isEnabled = true
            return
        }
        if (!otaClient.isConfigured(otaConfig)) {
            otaStatusText.text = getString(R.string.settings_update_not_configured)
            otaActionButton.text = getString(R.string.settings_update_check)
            otaActionButton.isEnabled = false
            return
        }
        when (otaStage) {
            OtaStage.IDLE -> {
                otaStatusText.text = otaMessage ?: getString(
                    R.string.settings_about_version_format,
                    BuildConfig.VERSION_NAME,
                    Build.VERSION.SDK_INT,
                )
                otaActionButton.text = getString(R.string.settings_update_check)
                otaActionButton.isEnabled = true
            }
            OtaStage.CHECKING -> {
                otaStatusText.text = getString(R.string.settings_update_checking)
                otaActionButton.text = getString(R.string.settings_update_checking)
                otaActionButton.isEnabled = false
            }
            OtaStage.AVAILABLE -> {
                otaStatusText.text = if (release != null) {
                    getString(
                        R.string.settings_update_available_format,
                        release.versionName,
                        release.gitStamp,
                        release.versionCode,
                    )
                } else {
                    getString(R.string.settings_update_up_to_date)
                }
                otaActionButton.text = getString(R.string.settings_update_download)
                otaActionButton.isEnabled = release != null
            }
            OtaStage.DOWNLOADING -> {
                otaStatusText.text = getString(R.string.settings_update_downloading_format, otaProgressPercent)
                otaActionButton.text = getString(R.string.settings_update_downloading_format, otaProgressPercent)
                otaActionButton.isEnabled = false
            }
            OtaStage.VERIFYING -> {
                otaStatusText.text = getString(R.string.settings_update_verifying)
                otaActionButton.text = getString(R.string.settings_update_verifying)
                otaActionButton.isEnabled = false
            }
            OtaStage.READY -> Unit
            OtaStage.FAILED -> {
                otaStatusText.text = otaMessage ?: getString(R.string.settings_update_failed_format, "unknown")
                otaActionButton.text = if (otaAvailableRelease != null) {
                    getString(R.string.settings_update_download)
                } else {
                    getString(R.string.settings_update_check)
                }
                otaActionButton.isEnabled = true
            }
        }
    }

    private fun rebuildSettingsOverlayInPlace(targetPage: Page) =
        rebuildSettingsOverlayInPlace(targetPage, showOverlay = true)

    private fun rebuildSettingsOverlayInPlace(targetPage: Page, showOverlay: Boolean) {
        val previousDiagnosticText = if (::diagnosticStatusLine.isInitialized) {
            diagnosticStatusLine.text?.toString().orEmpty()
        } else {
            ""
        }
        val previousDiagnosticVisible = ::diagnosticStatusLine.isInitialized &&
            diagnosticStatusLine.visibility == View.VISIBLE
        val previousOwnerPage = subpageBannerOwnerPage
        val previousDialog = activePhonePickerDialog
        activePhonePickerDialog = null
        previousDialog?.dismiss()
        rootContainer.removeView(controls)
        pages.clear()
        connectionCards.clear()
        transportSegmentButtons.clear()
        clusterSwitches.clear()
        reconnectBanners.clear()
        vehiclePageHolder = null
        vehicleEventsPill = null
        vehicleEventsPillDot = null
        vehicleEventsPillText = null
        controls = buildSettingsOverlay()
        rootContainer.addView(controls)
        if (::statusView.isInitialized) {
            statusView.text = synchronized(probeDiagnostics) { probeDiagnostics.joinToString("\n") }
        }
        if (previousDiagnosticVisible && previousDiagnosticText.isNotEmpty()) {
            diagnosticStatusLine.text = previousDiagnosticText
            diagnosticStatusLine.visibility = View.VISIBLE
            subpageBannerOwnerPage = if (targetPage == previousOwnerPage) targetPage else null
        } else {
            subpageBannerOwnerPage = null
        }
        syncClusterSwitches()
        refreshOverviewStatus()
        renderDiagnostics()
        recomputeReconnectNeeded()
        openPage(targetPage, showOverlay = showOverlay)
        if (targetPage == Page.VEHICLE) {
            val snapshot = vehicleSignals?.currentSnapshot() ?: latestVehicleSignals
            if (snapshot != null) {
                renderVehicle(snapshot)
            } else if (!vehicleSignalsAvailable) {
                renderVehicleUnavailable()
            }
        }
    }

    private fun languageLabel(language: Ntda3Language): String = when (language) {
        Ntda3Language.SYSTEM -> getString(R.string.settings_language_system)
        Ntda3Language.EN -> getString(R.string.settings_language_en)
        Ntda3Language.ZH_CN -> getString(R.string.settings_language_zh)
    }

    private fun placeholder(label: String, vararg extra: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_M),
            dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_M))
        background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.PANEL_RADIUS, Ntda3UiTokens.PANEL_BORDER)
        addView(TextView(this@NiPlayActivity).apply {
            text = label
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            gravity = Gravity.CENTER
        }, matchWidth())
        extra.forEach {
            addView(
                it,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(Ntda3UiTokens.CONTROL_HEIGHT),
                ).apply { topMargin = dp(Ntda3UiTokens.GAP_S) },
            )
        }
    }

    private fun turnCardPlaceholder() = FrameLayout(this).apply {
        background = rounded(Ntda3UiTokens.PANEL, Ntda3UiTokens.controlRadius(), Ntda3UiTokens.PANEL_BORDER)
        addView(
            TextView(this@NiPlayActivity).apply {
                text = getString(R.string.settings_preview_turn_card)
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.TEXT)
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    /** One setting, two switches (Display and preview): they must never disagree. */
    private fun clusterSwitch() = Ntda3SwitchCheckBox(this).apply {
        contentDescription = getString(R.string.settings_cluster_pane)
        setOnCheckedChangeListener { _, checked -> setClusterVisible(checked) }
        clusterSwitches += this
        isChecked = settings.clusterVisible
    }

    private fun setClusterVisible(visible: Boolean) {
        if (settings.clusterVisible == visible) return
        settings.clusterVisible = visible
        applyClusterVisibility()
        updateTurnCard()
        clusterSwitches.forEach { switch -> if (switch.isChecked != visible) switch.isChecked = visible }
        markReconnectNeeded()
    }

    private fun syncClusterSwitches() {
        applyClusterVisibility()
        clusterSwitches.forEach { it.isChecked = settings.clusterVisible }
    }

    private fun applyClusterVisibility() {
        val shown = settings.clusterVisible
        val visibility = if (shown) View.VISIBLE else View.GONE
        clusterPane.visibility = visibility
        if (::mainFrame.isInitialized) {
            mainFrame.aspectRatio = mainDisplayWidthPixels().toFloat() /
                resources.displayMetrics.heightPixels.coerceAtLeast(1)
        }
        previewCluster?.visibility = visibility
        previewClusterState?.text = getString(
            R.string.settings_value_format,
            getString(R.string.settings_cluster_pane),
            getString(if (shown) R.string.settings_cluster_shown else R.string.settings_cluster_hidden),
        )
    }

    private fun nightModeActive(): Boolean = when (settings.nightMode) {
        Ntda3NightMode.DAY -> false
        Ntda3NightMode.NIGHT -> true
        Ntda3NightMode.SCHEDULE -> Ntda3NightMode.isScheduledNight(
            currentMinuteOfDay(),
            settings.nightScheduleStartMinute,
            settings.nightScheduleEndMinute,
        )
        Ntda3NightMode.SYSTEM -> {
            val systemUiNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            resolveAutoNightMode(latestVehicleSignals, systemUiNight)
        }
    }

    private fun currentMinuteOfDay(): Int {
        val now = Calendar.getInstance()
        return now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
    }

    private fun applyNightModeNow() {
        uiHandler.removeCallbacks(nightScheduleTicker)
        val night = nightModeActive()
        lastVehicleAutoNightMode = if (settings.nightMode == Ntda3NightMode.SYSTEM) night else null
        lastScheduledNightMode = if (settings.nightMode == Ntda3NightMode.SCHEDULE) night else null
        carPlaySession.setNightMode(night)
        if (settings.nightMode == Ntda3NightMode.SCHEDULE) {
            uiHandler.postDelayed(nightScheduleTicker, NIGHT_SCHEDULE_TICK_MILLIS)
        }
    }

    private fun onVehicleSignalsUpdated(signals: VehicleSignals) {
        latestVehicleSignals = signals
        val applyUpdate = {
            if (!isFinishing && !isDestroyed) {
                if (settings.nightMode == Ntda3NightMode.SYSTEM) {
                    val resolved = nightModeActive()
                    if (resolved != lastVehicleAutoNightMode) {
                        lastVehicleAutoNightMode = resolved
                        carPlaySession.setNightMode(resolved)
                    }
                }
                if (currentPage == Page.VEHICLE) {
                    renderVehicle(signals)
                    refreshVideoInCarStatus()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyUpdate()
        } else {
            uiHandler.post(applyUpdate)
        }
    }

    private fun isVehicleDetailPageVisible(): Boolean =
        controls.visibility == View.VISIBLE && currentPage == Page.VEHICLE

    private fun startVehicleSignals() {
        val gen: Long
        synchronized(vehicleSignalsLock) {
            if (activityDestroyed || isFinishing || isDestroyed) return
            val existing = vehicleSignals
            if (existing != null) {
                vehicleSignalsAvailable = true
                latestVehicleSignals = existing.currentSnapshot()
                existing.detailPollingEnabled = isVehicleDetailPageVisible()
                return
            }
            if (vehicleSignalsStarting) return
            gen = ++vehicleSignalsGeneration
            vehicleSignalsStarting = true
        }
        val appContext = applicationContext
        executor.execute {
            val cancelledBeforeStart = synchronized(vehicleSignalsLock) {
                if (gen != vehicleSignalsGeneration || activityDestroyed || isFinishing || isDestroyed) {
                    if (gen == vehicleSignalsGeneration) vehicleSignalsStarting = false
                    true
                } else {
                    false
                }
            }
            if (cancelledBeforeStart) return@execute
            val seam = HsaeVehicleSignals(
                HsaeAutosdk.autosdkClassLoader(appContext),
                appContext,
                onDiagnostic = { msg ->
                    if (currentPage == Page.VEHICLE || carPlaySession.isSessionActiveOrConnecting) {
                        appendTechnicalDiagnostic(msg)
                    } else {
                        Log.i("NiPlay", msg)
                    }
                },
                onUpdate = ::onVehicleSignalsUpdated,
            )
            seam.detailPollingEnabled = isVehicleDetailPageVisible()
            val started = seam.start()
            val shouldCloseSeam = synchronized(vehicleSignalsLock) {
                if (gen == vehicleSignalsGeneration) {
                    vehicleSignalsStarting = false
                }
                if (!started || gen != vehicleSignalsGeneration || vehicleSignals != null ||
                    activityDestroyed || isFinishing || isDestroyed
                ) {
                    true
                } else {
                    vehicleSignals = seam
                    vehicleSignalsAvailable = true
                    latestVehicleSignals = seam.currentSnapshot()
                    seam.detailPollingEnabled = isVehicleDetailPageVisible()
                    false
                }
            }
            if (shouldCloseSeam) {
                seam.close()
                if (!started) {
                    uiHandler.post {
                        val shouldRenderUnavailable = synchronized(vehicleSignalsLock) {
                            gen == vehicleSignalsGeneration && vehicleSignals == null && !activityDestroyed
                        }
                        if (!shouldRenderUnavailable || isFinishing || isDestroyed) return@post
                        vehicleSignalsAvailable = false
                        if (currentPage == Page.VEHICLE) renderVehicleUnavailable()
                    }
                }
            }
        }
    }

    private fun stopVehicleSignals() {
        val active: HsaeVehicleSignals?
        synchronized(vehicleSignalsLock) {
            vehicleSignalsGeneration++
            vehicleSignalsStarting = false
            active = vehicleSignals
            vehicleSignals = null
            vehicleSignalsAvailable = false
            latestVehicleSignals = null
        }
        active?.close()
    }

    private fun syncGnssTelemetryLifecycle() {
        val shouldRun = isVehicleDetailPageVisible() &&
            activityStarted && !activityDestroyed && !isFinishing && !isDestroyed
        if (shouldRun) {
            val active = gnssTelemetry ?: Ntda3GnssTelemetry(
                context = applicationContext,
                onUpdate = { snap ->
                    latestGnssTelemetry = snap
                    if (!isFinishing && !isDestroyed && currentPage == Page.VEHICLE) {
                        val runUpdate = {
                            vehiclePageHolder?.let { renderGnssSection(it, snap) }
                            Unit
                        }
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            runUpdate()
                        } else {
                            uiHandler.post(runUpdate)
                        }
                    }
                },
            ).also { gnssTelemetry = it }
            active.start()
        } else {
            gnssTelemetry?.stop()
        }
    }

    private fun stopGnssTelemetry() {
        val active = gnssTelemetry
        gnssTelemetry = null
        latestGnssTelemetry = null
        active?.close()
    }

    private class VehiclePageHolder(
        val narrow: Boolean,
        val speedValue: TextView,
        val speedFillWeightView: View,
        val speedEmptyWeightView: View,
        val engineLabel: TextView,
        val engineTag: TextView,
        val engineValue: TextView,
        val engineHint: TextView,
        val gearLabel: TextView,
        val gearTag: TextView,
        val gearValue: TextView,
        val gearHint: TextView,
        val doorAlertBadge: TextView,
        val cabinGridContainer: ViewGroup,
        val cabinEmptyHint: TextView,
        val doorTiles: List<Pair<LinearLayout, TextView>>,
        val beltTiles: List<Pair<LinearLayout, TextView>>,
        val tpmsSubHint: TextView,
        val tpmsBadge: TextView,
        val tpmsGridContainer: ViewGroup,
        val tpmsEmptyHint: TextView,
        val tpmsTiles: List<Pair<LinearLayout, TextView>>,
        val reverseTile: LinearLayout,
        val reverseValue: TextView,
        val drivingValues: List<TextView>,
        val powerAlertBadge: TextView,
        val powerValues: List<Pair<TextView, Boolean>>,
        val hwExtraRow: View,
        val cameraTypeValue: TextView,
        val eqPinValue: TextView,
        val headUnitGridContainer: ViewGroup,
        val headUnitEmptyHint: TextView,
        val huTempValue: TextView,
        val huCpuValue: TextView,
        val huMemValue: TextView,
        val huStorageValue: TextView,
        val huUptimeValue: TextView,
        val huBacklightValue: TextView,
        val huRtcValue: TextView,
        val gnssFixValue: TextView,
        val gnssSatsValue: TextView,
        val gnssSnrValue: TextView,
        val gnssAccValue: TextView,
        val gnssSpeedValue: TextView,
        val gnssChipValue: TextView,
        val tcuStateValue: TextView,
        val tcuSignalValue: TextView,
        val tcuFlagsValue: TextView,
        val tcuWlanValue: TextView,
        val audioSourceGridContainer: ViewGroup,
        val audioSourceEmptyHint: TextView,
        val srcCurrentValue: TextView,
        val srcPrevValue: TextView,
        val srcCardValue: TextView,
        val srcRadioValue: TextView,
        val srcUsbValue: TextView,
        val srcVolMediaNaviValue: TextView,
        val srcVolRingBtValue: TextView,
        val srcContrastValue: TextView,
        val srcSafetyLockValue: TextView,
        val climateBadge: TextView,
        val climateGridContainer: ViewGroup,
        val climateEmptyHint: TextView,
        val climateLeftTempValue: TextView,
        val climateRightTempValue: TextView,
        val climateWindValue: TextView,
        val climateModeValue: TextView,
        val climateAcValue: TextView,
        val climateAutoValue: TextView,
        val climateCircValue: TextView,
        val climateDefrostValue: TextView,
        val vcanBadge: TextView,
        val vcanNodesGridContainer: ViewGroup,
        val vcanEmptyHint: TextView,
        val vcanNodeTiles: List<Pair<LinearLayout, TextView>>,
        val hwAudioValue: TextView,
        val hwVisionBusValue: TextView,
        val hwUsbPortsValue: TextView,
        val hwDayNightValue: TextView,
        val hwBacklightTile: View,
        val hwBacklightValue: TextView,
        val versionRows: List<Pair<Int, TextView>>,
        val eventsBadge: TextView,
        val noticeBox: View,
        val noticeView: TextView,
        val eventRows: List<Pair<Int, TextView>>,
    )

    private val metricBoldTypeface: Typeface by lazy { Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val rtcUtcFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }
    private var vehiclePageHolder: VehiclePageHolder? = null

    private fun renderVehicleUnavailable() {
        if (currentPage != Page.VEHICLE) return
        vehiclePageHolder = null
        vehicleContent.removeAllViews()
        val unavailablePanel = panel().apply {
            addView(TextView(this@NiPlayActivity).apply {
                text = getString(R.string.niplay_vehicle_unavailable)
                textSize = Ntda3UiTokens.TEXT_BODY
                setTextColor(Ntda3UiTokens.MUTED)
            }, matchWidth())
        }
        vehicleContent.addView(unavailablePanel, sectionMargins())
        attachVehiclePreferencesPanel(vehicleContent, sectionMargins())
    }

    private fun renderVehicle(signals: VehicleSignals) = runOnUiThread {
        if (currentPage != Page.VEHICLE) return@runOnUiThread
        if (!vehicleSignalsAvailable) return@runOnUiThread
        val narrow = narrowWindow()
        val holder = vehiclePageHolder?.takeIf { it.narrow == narrow } ?: buildVehiclePageHolder(narrow).also {
            vehiclePageHolder = it
        }
        updateVehicleEventsPill(signals.eventCallbacksAccepted, narrow)
        val t = VehicleSignalsText
        holder.speedValue.text = t.raw(signals.speedKmh)
        val speedRatio = ((signals.speedKmh ?: 0) / 160f).coerceIn(0f, 1f)
        (holder.speedFillWeightView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.weight = speedRatio
            holder.speedFillWeightView.layoutParams = lp
        }
        (holder.speedEmptyWeightView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.weight = 1f - speedRatio
            holder.speedEmptyWeightView.layoutParams = lp
        }
        val showEngineEvent = signals.eventCallbacksAccepted || signals.engineRpm != null
        if (showEngineEvent) {
            holder.engineLabel.text = getString(R.string.settings_vehicle_engine)
            holder.engineTag.text = getString(R.string.niplay_vehicle_source_event)
            styleHeroTag(holder.engineTag, polled = false)
            holder.engineValue.text = t.rawFloat(signals.engineRpm)
            holder.engineValue.setTextColor(if (signals.engineRpm != null) Color.WHITE else Ntda3UiTokens.MUTED)
            holder.engineHint.text = getString(if (signals.eventCallbacksAccepted)
                R.string.niplay_vehicle_hint_raw else R.string.niplay_vehicle_hint_license_raw)
            holder.engineHint.visibility = View.VISIBLE
        } else {
            holder.engineLabel.text = getString(R.string.niplay_vehicle_hero_brake)
            holder.engineTag.text = getString(R.string.niplay_vehicle_source_poll)
            styleHeroTag(holder.engineTag, polled = true)
            val brake = signals.handbrakeState ?: signals.parkState
            holder.engineValue.text = when {
                brake == null || brake < 0 -> VehicleSignalsText.UNKNOWN
                brake > 0 -> getString(R.string.niplay_vehicle_brake_engaged)
                else -> getString(R.string.niplay_vehicle_brake_released)
            }
            holder.engineValue.setTextColor(when {
                brake == null || brake < 0 -> Ntda3UiTokens.MUTED
                brake > 0 -> Ntda3UiTokens.STATUS_ACTIVE
                else -> Ntda3UiTokens.TEXT
            })
            holder.engineHint.text = getString(R.string.niplay_vehicle_hero_brake_hint)
            holder.engineHint.visibility = View.VISIBLE
        }

        val showGearEvent = signals.eventCallbacksAccepted || signals.gear != null
        if (showGearEvent) {
            holder.gearLabel.text = getString(R.string.settings_vehicle_gear)
            holder.gearTag.text = getString(R.string.niplay_vehicle_source_event)
            styleHeroTag(holder.gearTag, polled = false)
            holder.gearValue.text = t.gearLabel(signals.gear)
            holder.gearValue.setTextColor(if (signals.gear != null) Color.WHITE else Ntda3UiTokens.MUTED)
            holder.gearHint.text = getString(R.string.niplay_vehicle_hint_license)
            holder.gearHint.visibility = if (signals.eventCallbacksAccepted) View.GONE else View.VISIBLE
        } else {
            holder.gearLabel.text = getString(R.string.niplay_vehicle_hero_power)
            holder.gearTag.text = getString(R.string.niplay_vehicle_source_poll)
            styleHeroTag(holder.gearTag, polled = true)
            val (powerText, powerColor) = when {
                signals.ignitionOn == true -> getString(R.string.niplay_vehicle_power_ign_on) to Ntda3UiTokens.STATUS_ACTIVE
                signals.accOn == true -> getString(R.string.niplay_vehicle_power_acc_on) to Ntda3UiTokens.STATUS_ACTIVE
                signals.accOn == false && signals.ignitionOn == false ->
                    getString(R.string.niplay_vehicle_power_off) to Ntda3UiTokens.TEXT
                else -> VehicleSignalsText.UNKNOWN to Ntda3UiTokens.MUTED
            }
            holder.gearValue.text = powerText
            holder.gearValue.setTextColor(powerColor)
            holder.gearHint.text = when {
                signals.ignitionOn != null -> getString(
                    R.string.niplay_vehicle_hero_power_detail_format,
                    yesNo(signals.accOn),
                    yesNo(signals.ignitionOn),
                )
                signals.accOn != null -> getString(
                    R.string.niplay_vehicle_hero_power_acc_format,
                    yesNo(signals.accOn),
                )
                else -> getString(R.string.niplay_vehicle_hero_power_hint)
            }
            holder.gearHint.visibility = View.VISIBLE
        }

        // Card 1: Driving, Lights, Brake & Reverse (Diagnose + IBINDER_REVERSE + IVehicle)
        val reverseText = formatReverseValue(signals)
        val reverseActive = signals.reverseBinderState == true || (signals.reverseState ?: 0) > 0
        holder.reverseValue.text = reverseText
        applyHighlightContainer(holder.reverseTile, holder.reverseValue, reverseActive)
        val drivingValues = listOf(
            formatBrakeTileValue(signals.handbrakeState),
            formatBrakeTileValue(signals.parkState),
            formatTurnLightValue(signals.turnLight),
            formatLightsValue(signals.diagnoseLights),
        )
        holder.drivingValues.forEachIndexed { index, view -> view.text = drivingValues[index] }

        // Card 2: Power, Safety Lock & Unit IDs
        if (signals.keyLeftCar == true) {
            holder.powerAlertBadge.visibility = View.VISIBLE
            holder.powerAlertBadge.text = getString(R.string.niplay_vehicle_key_left_alert)
            holder.powerAlertBadge.setTextColor(Ntda3UiTokens.WARN)
            holder.powerAlertBadge.background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
        } else {
            holder.powerAlertBadge.visibility = View.GONE
            holder.powerAlertBadge.text = ""
        }
        val powerStates = listOf(signals.accOn, signals.ignitionOn, signals.powerOn, signals.safetyLockEnabled)
        val powerIds = listOf(
            formatVehicleType(signals.vehicleType),
            decodeProductType(signals.mcuType) ?: VehicleSignalsText.UNKNOWN,
            decodeProductType(signals.bspType) ?: VehicleSignalsText.UNKNOWN,
        )
        val powerTexts = powerStates.map { yesNo(it) } + powerIds
        holder.powerValues.forEachIndexed { index, (view, colorBool) ->
            view.text = powerTexts[index]
            if (colorBool) {
                val active = powerStates[index] == true
                view.setTextColor(if (active) Ntda3UiTokens.STATUS_ACTIVE else Ntda3UiTokens.MUTED)
            }
        }
        val (resolvedCamera, cameraConflict) = resolveDisplayCameraType(signals.cameraType, signals.hardwareConfig)
        val decodedCamera = if (cameraConflict) {
            getString(R.string.niplay_vehicle_camera_rvm_default_avm)
        } else {
            resolvedCamera
        }
        val decodedEqPin = decodeEqPin(signals.eqPin)
        val hasHwExtras = decodedCamera != null || decodedEqPin != null
        holder.hwExtraRow.visibility = if (hasHwExtras) View.VISIBLE else View.GONE
        holder.cameraTypeValue.text = decodedCamera ?: VehicleSignalsText.UNKNOWN
        holder.eqPinValue.text = decodedEqPin ?: VehicleSignalsText.UNKNOWN

        // Row 2: Head-unit hardware & thermal + GNSS & 4G T-Box
        renderHeadUnitCard(holder, signals.headUnitTelemetry)
        renderGnssSection(holder, latestGnssTelemetry)
        renderTcuSection(holder, signals.tcuTelemetry)

        // Row 3: Audio source / volume / unit state + Factory hardware config, versions & V-CAN nodes
        renderAudioSourceCard(holder, signals.audioSourceState)
        renderVcanAndHardwareCard(holder, signals)

        // Card 4 (Row 2 Right): Climate control (IBINDER_AIR)
        renderClimateCard(holder, signals.airConditioner)

        // Card 5 (Row 3 Left): 5 Doors (FL, FR, RL, RR, Tailgate) + 2 Seatbelts (Driver, Co-driver)
        val doors = signals.doors
        val seatbelts = signals.seatbelts
        holder.doorTiles.forEachIndexed { index, (tile, valueView) ->
            val open = doors?.getOrNull(index)
            valueView.text = when (open) {
                true -> getString(R.string.niplay_vehicle_open)
                false -> getString(R.string.niplay_vehicle_closed)
                null -> VehicleSignalsText.UNKNOWN
            }
            applyHighlightTile(tile, valueView, highlighted = open == true, warnStyle = true)
        }
        holder.beltTiles.forEachIndexed { index, (tile, valueView) ->
            val raw = seatbelts?.getOrNull(index)
            valueView.text = when (raw) {
                0 -> getString(if (index == 0) R.string.niplay_vehicle_belt_fastened else R.string.niplay_vehicle_belt_ok_or_empty)
                1 -> getString(R.string.niplay_vehicle_belt_unfastened)
                else -> t.raw(raw)
            }
            applyHighlightTile(tile, valueView, highlighted = raw == 1, warnStyle = true)
        }
        if (doors == null && seatbelts == null) {
            applyMutedBadge(holder.doorAlertBadge, R.string.niplay_vehicle_not_reported)
            holder.cabinGridContainer.visibility = View.GONE
            holder.cabinEmptyHint.visibility = View.VISIBLE
        } else {
            holder.cabinGridContainer.visibility = View.VISIBLE
            holder.cabinEmptyHint.visibility = View.GONE
            if (doors == null) {
                applyMutedBadge(holder.doorAlertBadge, R.string.niplay_vehicle_not_reported)
            } else {
                val openCount = doors.count { it }
                holder.doorAlertBadge.visibility = View.VISIBLE
                if (openCount > 0) {
                    holder.doorAlertBadge.text = getString(R.string.niplay_vehicle_doors_open_count, openCount)
                    holder.doorAlertBadge.setTextColor(Ntda3UiTokens.WARN)
                    holder.doorAlertBadge.background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
                } else {
                    holder.doorAlertBadge.text = getString(R.string.niplay_vehicle_doors_all_closed)
                    holder.doorAlertBadge.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
                    holder.doorAlertBadge.background = rounded(Ntda3UiTokens.ACTIVE_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.ACTIVE_BORDER)
                }
            }
        }

        // Card 6 (Row 3 Right): 4-wheel TPMS alerts and/or raw readings (FL, FR, RL, RR)
        holder.tpmsTiles.forEachIndexed { index, (tile, valueView) ->
            val rawVal = signals.tpms?.getOrNull(index)
            val alert = signals.tpmsAlerts?.getOrNull(index)
            val abnormal = alert != null && alert > 0
            valueView.text = when {
                rawVal != null && rawVal > 0 && abnormal -> "$rawVal · ${getString(R.string.niplay_vehicle_tpms_abnormal)}"
                rawVal != null && rawVal > 0 -> rawVal.toString()
                abnormal -> getString(R.string.niplay_vehicle_tpms_abnormal)
                alert == 0 -> getString(R.string.niplay_vehicle_tpms_normal)
                else -> VehicleSignalsText.UNKNOWN
            }
            applyHighlightTile(tile, valueView, highlighted = abnormal, warnStyle = true)
            if (!abnormal && alert == 0 && rawVal == null) {
                valueView.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
            }
        }
        val hasTpmsData = signals.tpms != null || signals.tpmsAlerts != null
        if (!hasTpmsData) {
            applyMutedBadge(holder.tpmsBadge, R.string.niplay_vehicle_not_reported)
            holder.tpmsSubHint.visibility = View.GONE
            holder.tpmsGridContainer.visibility = View.GONE
            holder.tpmsEmptyHint.visibility = View.VISIBLE
        } else {
            holder.tpmsBadge.visibility = View.GONE
            holder.tpmsSubHint.visibility = View.VISIBLE
            holder.tpmsGridContainer.visibility = View.VISIBLE
            holder.tpmsEmptyHint.visibility = View.GONE
        }

        // Card 7: License-gated event-only readings (hidden while unaccepted & null)
        if (signals.eventCallbacksAccepted) {
            holder.eventsBadge.text = getString(R.string.niplay_vehicle_auth_pill)
            holder.eventsBadge.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
            holder.eventsBadge.background = rounded(Ntda3UiTokens.ACTIVE_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.ACTIVE_BORDER)
        } else {
            holder.eventsBadge.text = getString(R.string.niplay_vehicle_unauth_pill)
            holder.eventsBadge.setTextColor(Ntda3UiTokens.WARN)
            holder.eventsBadge.background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
        }
        val noticeVis = if (signals.eventCallbacksAccepted) View.GONE else View.VISIBLE
        holder.noticeBox.visibility = noticeVis
        holder.noticeView.visibility = noticeVis
        val eventValues = listOf(
            t.rawLong(signals.totalMileageKm),
            t.rawFloat(signals.remainingRangeKm),
            t.rawFloat(signals.averageFuel),
            t.rawList(signals.remainingOil),
            t.raw(signals.batteryPercent),
            t.booleans(signals.lights, getString(R.string.niplay_vehicle_on), getString(R.string.niplay_vehicle_off)),
            t.raw(signals.wiperState),
            t.raw(signals.steeringAngle),
            t.raw(signals.steeringSpeed),
            t.raw(signals.throttleEffort),
            t.raw(signals.brakeForce),
            t.raw(signals.speedPulse),
            t.raw(signals.absState),
            t.raw(signals.epsState),
            t.raw(signals.vdcState),
            t.raw(signals.laneWarningState),
            t.raw(signals.hydraulicOilState),
            t.raw(signals.detectedEngineState),
        )
        holder.eventRows.forEachIndexed { index, (labelRes, view) ->
            val value = eventValues[index]
            val visible = signals.eventCallbacksAccepted || value != VehicleSignalsText.UNKNOWN
            view.visibility = if (visible) View.VISIBLE else View.GONE
            view.text = getString(R.string.niplay_vehicle_row_format, getString(labelRes), value)
        }
    }

    private fun updateVehicleEventsPill(accepted: Boolean, compact: Boolean) {
        val pill = vehicleEventsPill ?: return
        val dotView = vehicleEventsPillDot ?: return
        val textView = vehicleEventsPillText ?: return
        if (accepted) {
            pill.background = rounded(Ntda3UiTokens.ACTIVE_BG, Ntda3UiTokens.PILL_HEIGHT / 2, Ntda3UiTokens.ACTIVE_BORDER)
            dotView.background = dot(Ntda3UiTokens.STATUS_ACTIVE)
            textView.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
            textView.text = getString(if (compact) R.string.niplay_vehicle_events_compact_live else R.string.niplay_vehicle_events_active_pill)
        } else {
            pill.background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.PILL_HEIGHT / 2, Ntda3UiTokens.WARN_BORDER)
            dotView.background = dot(if (compact) Ntda3UiTokens.STATUS_ACTIVE else Ntda3UiTokens.WARN)
            textView.setTextColor(Ntda3UiTokens.WARN)
            textView.text = getString(if (compact) R.string.niplay_vehicle_events_compact_status else R.string.niplay_vehicle_events_gated_pill)
        }
    }

    private fun buildVehiclePageHolder(narrow: Boolean): VehiclePageHolder {
        vehicleContent.removeAllViews()
        val (speedBlock, speedValue, speedFillWeight, speedEmptyWeight) = buildHeroSpeedBlock(narrow)
        val engineHero = buildHeroSecondaryBlock(
            narrow = narrow,
            label = getString(R.string.settings_vehicle_engine),
            sourceLabel = getString(R.string.niplay_vehicle_source_event),
            hint = getString(R.string.niplay_vehicle_hint_license_raw),
            inPill = false,
        )
        val gearHero = buildHeroSecondaryBlock(
            narrow = narrow,
            label = getString(R.string.settings_vehicle_gear),
            sourceLabel = getString(R.string.niplay_vehicle_source_event),
            hint = getString(R.string.niplay_vehicle_hint_license),
            inPill = false,
        )
        val gap = dp(Ntda3UiTokens.GAP_M)
        val compactGap = dp(Ntda3UiTokens.GAP_S)
        val blocks = listOf(speedBlock, engineHero.card, gearHero.card)
        metricBlocks = LinearLayout(this).apply {
            orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            blocks.forEachIndexed { index, block ->
                if (narrow) {
                    // A narrow page gets one reading per row: a 34sp value must never be squeezed.
                    addView(block, matchWidth().apply { if (index > 0) topMargin = compactGap })
                } else {
                    addView(
                        block,
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                            .apply { if (index > 0) marginStart = gap },
                    )
                }
            }
        }
        vehicleContent.addView(requireNotNull(metricBlocks), sectionMargins())

        // Row 1: Driving (Lights, Brake & Reverse) + Power, Safety & Unit IDs
        val drivingCard = vehicleDashboardCard(R.string.settings_vehicle_card_driving)
        val (reverseTile, reverseValue) = vehicleKvTile(getString(R.string.niplay_vehicle_reverse), valueSp = Ntda3UiTokens.TEXT_BODY)
        drivingCard.addView(reverseTile, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        val drivingR1 = listOf(R.string.niplay_vehicle_handbrake, R.string.niplay_vehicle_park_state)
            .map { vehicleKvTile(getString(it), valueSp = Ntda3UiTokens.TEXT_BODY) }
        drivingCard.addView(equalRow(drivingR1.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        val drivingR2 = listOf(R.string.niplay_vehicle_turn_light, R.string.niplay_vehicle_diagnose_lights)
            .map { vehicleKvTile(getString(it), valueSp = Ntda3UiTokens.TEXT_BODY) }
        drivingCard.addView(equalRow(drivingR2.map { it.first }), matchWidth())
        val drivingValues = (drivingR1 + drivingR2).map { it.second }

        val powerAlertBadge = badgeTextView()
        val powerCard = vehicleDashboardCard(R.string.settings_vehicle_card_power, powerAlertBadge)
        val powerR1 = listOf(R.string.niplay_vehicle_acc, R.string.niplay_vehicle_ignition)
            .map { vehicleKvTile(getString(it), valueSp = Ntda3UiTokens.TEXT_BODY) }
        powerCard.addView(equalRow(powerR1.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        val powerR2 = listOf(R.string.niplay_vehicle_power_state, R.string.niplay_vehicle_safety_lock)
            .map { vehicleKvTile(getString(it), valueSp = Ntda3UiTokens.TEXT_BODY) }
        powerCard.addView(equalRow(powerR2.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        powerCard.addView(vehicleDivider(), dividerMargins())
        val hwCells = listOf(R.string.niplay_vehicle_type, R.string.niplay_vehicle_mcu_type, R.string.niplay_vehicle_bsp_type)
            .map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_BODY) }
        powerCard.addView(equalRow(hwCells.map { it.first }), matchWidth())
        val (cameraTile, cameraTypeValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_camera_type), Ntda3UiTokens.TEXT_BODY)
        val (eqPinTile, eqPinValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_eq_pin), Ntda3UiTokens.TEXT_BODY)
        val hwExtraRow = equalRow(listOf(cameraTile, eqPinTile)).apply { visibility = View.GONE }
        powerCard.addView(hwExtraRow, matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_S) })
        val powerValues = (powerR1 + powerR2).map { it.second to true } + hwCells.map { it.second to false }

        vehicleContent.addView(twoColumnBento(drivingCard, powerCard), sectionMargins())

        // Row 2: Head unit & thermal (Left) + GNSS & 4G T-Box (Right)
        val headUnitCard = vehicleDashboardCard(R.string.settings_vehicle_card_headunit)
        val (huTempTile, huTempValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_hu_temp), Ntda3UiTokens.TEXT_BODY)
        val (huCpuTile, huCpuValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_hu_cpu), Ntda3UiTokens.TEXT_BODY)
        val (huMemTile, huMemValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_hu_mem), Ntda3UiTokens.TEXT_BODY)
        val (huStorageTile, huStorageValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_hu_storage), Ntda3UiTokens.TEXT_BODY)
        val (huUptimeTile, huUptimeValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_hu_uptime), Ntda3UiTokens.TEXT_BODY)
        val (huBacklightTile, huBacklightValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_hu_backlight), Ntda3UiTokens.TEXT_BODY)
        val (huRtcTile, huRtcValue) = vehicleKvTile(getString(R.string.niplay_vehicle_hu_rtc), valueSp = Ntda3UiTokens.TEXT_BODY)
        val headUnitGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(equalRow(listOf(huTempTile, huCpuTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(huMemTile, huStorageTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(huUptimeTile, huBacklightTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(huRtcTile, matchWidth())
        }
        headUnitCard.addView(headUnitGridContainer, matchWidth())
        val headUnitEmptyHint = emptyHintTextView(R.string.niplay_vehicle_hu_empty)
        headUnitCard.addView(headUnitEmptyHint, matchWidth())

        val gnssTcuCard = vehicleDashboardCard(R.string.settings_vehicle_card_gnss_tcu)
        val (gnssFixTile, gnssFixValue) = vehicleKvTile(getString(R.string.niplay_vehicle_gnss_fix), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (gnssSatsTile, gnssSatsValue) = vehicleKvTile(getString(R.string.niplay_vehicle_gnss_sats), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (gnssSnrTile, gnssSnrValue) = vehicleKvTile(getString(R.string.niplay_vehicle_gnss_snr), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (gnssAccTile, gnssAccValue) = vehicleKvTile(getString(R.string.niplay_vehicle_gnss_acc), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (gnssSpeedTile, gnssSpeedValue) = vehicleKvTile(getString(R.string.niplay_vehicle_gnss_speed), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (gnssChipTile, gnssChipValue) = vehicleKvTile(getString(R.string.niplay_vehicle_gnss_chip), valueSp = Ntda3UiTokens.TEXT_BODY)
        gnssTcuCard.addView(equalRow(listOf(gnssFixTile, gnssSatsTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        gnssTcuCard.addView(equalRow(listOf(gnssSnrTile, gnssAccTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        gnssTcuCard.addView(equalRow(listOf(gnssSpeedTile, gnssChipTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        gnssTcuCard.addView(vehicleDivider(), dividerMargins())
        val (tcuStateTile, tcuStateValue) = vehicleKvTile(getString(R.string.niplay_vehicle_tcu_state), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (tcuSignalTile, tcuSignalValue) = vehicleKvTile(getString(R.string.niplay_vehicle_tcu_signal), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (tcuFlagsTile, tcuFlagsValue) = vehicleKvTile(getString(R.string.niplay_vehicle_tcu_flags), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (tcuWlanTile, tcuWlanValue) = vehicleKvTile(getString(R.string.niplay_vehicle_tcu_wlan), valueSp = Ntda3UiTokens.TEXT_BODY)
        gnssTcuCard.addView(equalRow(listOf(tcuStateTile, tcuSignalTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        gnssTcuCard.addView(equalRow(listOf(tcuFlagsTile, tcuWlanTile)), matchWidth())

        vehicleContent.addView(twoColumnBento(headUnitCard, gnssTcuCard), sectionMargins())

        // Row 3: Audio source / volume / unit state (Left) + V-CAN ECU nodes & Factory hardware config (Right)
        val audioSourceCard = vehicleDashboardCard(R.string.settings_vehicle_card_audio_source)
        val (srcCurrentTile, srcCurrentValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_src_current), Ntda3UiTokens.TEXT_BODY)
        val (srcPrevTile, srcPrevValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_src_prev), Ntda3UiTokens.TEXT_BODY)
        val (srcCardTile, srcCardValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_src_card), Ntda3UiTokens.TEXT_BODY)
        val (srcRadioTile, srcRadioValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_src_radio), Ntda3UiTokens.TEXT_BODY)
        val (srcUsbTile, srcUsbValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_src_usb), Ntda3UiTokens.TEXT_BODY)
        val (srcVolMediaTile, srcVolMediaNaviValue) = vehicleKvTile(getString(R.string.niplay_vehicle_src_vol_media_navi), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (srcVolRingTile, srcVolRingBtValue) = vehicleKvTile(getString(R.string.niplay_vehicle_src_vol_ring_bt), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (srcContrastTile, srcContrastValue) = vehicleMetricCell(getString(R.string.niplay_vehicle_src_contrast), Ntda3UiTokens.TEXT_BODY)
        val (srcSafetyTile, srcSafetyLockValue) = vehicleKvTile(getString(R.string.niplay_vehicle_src_safety_lock), valueSp = Ntda3UiTokens.TEXT_BODY)
        val audioSourceGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(equalRow(listOf(srcCurrentTile, srcPrevTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(srcCardTile, srcRadioTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(srcUsbTile, srcContrastTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(srcVolMediaTile, srcVolRingTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(srcSafetyTile, matchWidth())
        }
        audioSourceCard.addView(audioSourceGridContainer, matchWidth())
        val audioSourceEmptyHint = emptyHintTextView(R.string.niplay_vehicle_src_empty)
        audioSourceCard.addView(audioSourceEmptyHint, matchWidth())

        val vcanBadge = badgeTextView()
        val vcanHwCard = vehicleDashboardCard(R.string.settings_vehicle_card_bus_hw, vcanBadge)
        val (hwAudioTile, hwAudioValue) = vehicleKvTile(getString(R.string.niplay_vehicle_hw_audio), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (hwVisionTile, hwVisionBusValue) = vehicleKvTile(getString(R.string.niplay_vehicle_hw_vision_bus), valueSp = Ntda3UiTokens.TEXT_BODY)
        vcanHwCard.addView(equalRow(listOf(hwAudioTile, hwVisionTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        val (hwUsbTile, hwUsbPortsValue) = vehicleKvTile(getString(R.string.niplay_vehicle_hw_usb_ports), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (hwDnTile, hwDayNightValue) = vehicleKvTile(getString(R.string.niplay_vehicle_hw_day_night), valueSp = Ntda3UiTokens.TEXT_BODY)
        vcanHwCard.addView(equalRow(listOf(hwUsbTile, hwDnTile)), matchWidth())
        val (hwBacklightTile, hwBacklightValue) = vehicleKvTile(getString(R.string.niplay_vehicle_hw_backlight), valueSp = Ntda3UiTokens.TEXT_BODY)
        hwBacklightTile.visibility = View.GONE
        vcanHwCard.addView(hwBacklightTile, matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_S) })
        val versionRows = listOf(
            R.string.niplay_vehicle_ver_mcu,
            R.string.niplay_vehicle_ver_cpu_sw,
            R.string.niplay_vehicle_ver_cpu_hw,
            R.string.niplay_vehicle_ver_uboot,
            R.string.niplay_vehicle_ver_bt,
            R.string.niplay_vehicle_ver_hmi,
            R.string.niplay_vehicle_ver_can,
            R.string.niplay_vehicle_ver_bcm,
            R.string.niplay_vehicle_ver_avm,
            R.string.niplay_vehicle_ver_meter,
            R.string.niplay_vehicle_ver_amp,
            R.string.niplay_vehicle_ver_cpld,
            R.string.niplay_vehicle_ver_product_seq,
            R.string.niplay_vehicle_ver_vr,
            R.string.niplay_vehicle_ver_hmi_hw,
            R.string.niplay_vehicle_ver_flash,
            R.string.niplay_vehicle_ver_amp_hw,
            R.string.niplay_vehicle_ver_bcm_hw,
            R.string.niplay_vehicle_ver_mcu_log,
            R.string.niplay_vehicle_ver_avm_hw,
            R.string.niplay_vehicle_ver_avm_vin,
            R.string.niplay_vehicle_ver_meter_hw,
            R.string.niplay_vehicle_ver_vr_res,
            R.string.niplay_vehicle_ver_bt_sdk,
            R.string.niplay_vehicle_ver_device_id,
            R.string.niplay_vehicle_ver_os_build,
        ).map { labelRes ->
            val tv = TextView(this).apply {
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
                visibility = View.GONE
            }
            vcanHwCard.addView(tv, matchWidth())
            labelRes to tv
        }
        vcanHwCard.addView(
            vehicleDivider(),
            dividerMargins().apply { topMargin = dp(Ntda3UiTokens.GAP_S) },
        )
        val ecuLabels = listOf("ECM", "ABS/VDC", "METER", "BCM", "AT/CVT", "EPS", "USM", "STRG", "TPMS", "VCM", "AVM")
        val vcanNodeTiles = ecuLabels.map { ecu -> vehicleMetricCell(ecu, Ntda3UiTokens.TEXT_LABEL) }
        val vcanNodesGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            listOf(
                vcanNodeTiles.subList(0, 3),
                vcanNodeTiles.subList(3, 6),
                vcanNodeTiles.subList(6, 9),
                vcanNodeTiles.subList(9, 11),
            ).forEachIndexed { rowIdx, rowTiles ->
                val lp = matchWidth().apply {
                    if (rowIdx < 3) bottomMargin = dp(Ntda3UiTokens.GAP_XS)
                }
                addView(equalRow(rowTiles.map { it.first }), lp)
            }
        }
        vcanHwCard.addView(vcanNodesGridContainer, matchWidth())
        val vcanEmptyHint = emptyHintTextView(R.string.niplay_vehicle_vcan_empty)
        vcanHwCard.addView(vcanEmptyHint, matchWidth())

        vehicleContent.addView(twoColumnBento(audioSourceCard, vcanHwCard), sectionMargins())

        // Row 4: Cabin (5 doors + 2 seatbelts) + 4-wheel TPMS (collapsed with hint on non-V-CAN vehicles)
        val doorAlertBadge = badgeTextView()
        val cabinCard = vehicleDashboardCard(R.string.settings_vehicle_card_cabin, doorAlertBadge)
        val frontDoors = listOf(R.string.niplay_vehicle_door_fl, R.string.niplay_vehicle_door_fr)
            .map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_BODY) }
        val rearDoors = listOf(R.string.niplay_vehicle_door_rl, R.string.niplay_vehicle_door_rr, R.string.niplay_vehicle_door_back)
            .map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_BODY) }
        val belts = listOf(R.string.niplay_vehicle_belt_main, R.string.niplay_vehicle_belt_sub)
            .map { vehicleKvTile(getString(it), valueSp = Ntda3UiTokens.TEXT_CARD_TITLE) }
        val cabinGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(equalRow(frontDoors.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(rearDoors.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(vehicleDivider(), dividerMargins())
            addView(equalRow(belts.map { it.first }), matchWidth())
        }
        cabinCard.addView(cabinGridContainer, matchWidth())
        val cabinEmptyHint = emptyHintTextView(R.string.niplay_vehicle_cabin_empty)
        cabinCard.addView(cabinEmptyHint, matchWidth())
        val doorTiles = frontDoors + rearDoors
        val beltTiles = belts

        val tpmsSubHint = TextView(this).apply {
            text = getString(R.string.niplay_vehicle_tpms_sub)
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.TEXT_SUBTLE)
        }
        val tpmsBadge = badgeTextView()
        val tpmsTrailing = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tpmsSubHint)
            addView(tpmsBadge)
        }
        val tpmsCard = vehicleDashboardCard(R.string.settings_vehicle_card_tpms, tpmsTrailing)
        val tpmsTiles: List<Pair<LinearLayout, TextView>>
        val tpmsGridContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (narrow && resources.configuration.screenWidthDp >= 600) {
            val tpmsAll = listOf(
                R.string.niplay_vehicle_tire_fl,
                R.string.niplay_vehicle_tire_fr,
                R.string.niplay_vehicle_tire_rl,
                R.string.niplay_vehicle_tire_rr,
            ).map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_TITLE) }
            tpmsGridContainer.addView(equalRow(tpmsAll.map { it.first }), matchWidth())
            tpmsCard.addView(tpmsGridContainer, matchWidth())
            tpmsTiles = tpmsAll
        } else {
            val tpmsFront = listOf(R.string.niplay_vehicle_tire_fl, R.string.niplay_vehicle_tire_fr)
                .map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_TITLE, fillHeight = !narrow) }
            val tpmsRear = listOf(R.string.niplay_vehicle_tire_rl, R.string.niplay_vehicle_tire_rr)
                .map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_TITLE, fillHeight = !narrow) }
            if (!narrow) {
                tpmsGridContainer.addView(
                    equalRow(tpmsFront.map { it.first }, equalHeight = true),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                        .apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) },
                )
                tpmsGridContainer.addView(
                    equalRow(tpmsRear.map { it.first }, equalHeight = true),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
                )
                tpmsCard.addView(tpmsGridContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            } else {
                tpmsGridContainer.addView(equalRow(tpmsFront.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
                tpmsGridContainer.addView(equalRow(tpmsRear.map { it.first }), matchWidth())
                tpmsCard.addView(tpmsGridContainer, matchWidth())
            }
            tpmsTiles = tpmsFront + tpmsRear
        }
        val tpmsEmptyHint = emptyHintTextView(R.string.niplay_vehicle_tpms_empty)
        tpmsCard.addView(tpmsEmptyHint, matchWidth())

        vehicleContent.addView(twoColumnBento(cabinCard, tpmsCard), sectionMargins())

        // Row 5: Climate control (Left) + Gated event-only readings (Right)
        val climateBadge = badgeTextView()
        val climateCard = vehicleDashboardCard(R.string.settings_vehicle_card_climate, climateBadge)
        val climateTempRow = listOf(R.string.niplay_vehicle_air_left_temp, R.string.niplay_vehicle_air_right_temp)
            .map { vehicleMetricCell(getString(it), Ntda3UiTokens.TEXT_CARD_TITLE) }
        val (windTile, climateWindValue) = vehicleKvTile(getString(R.string.niplay_vehicle_air_wind), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (modeTile, climateModeValue) = vehicleKvTile(getString(R.string.niplay_vehicle_air_mode), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (acTile, climateAcValue) = vehicleKvTile(getString(R.string.niplay_vehicle_air_ac), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (autoTile, climateAutoValue) = vehicleKvTile(getString(R.string.niplay_vehicle_air_auto), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (circTile, climateCircValue) = vehicleKvTile(getString(R.string.niplay_vehicle_air_circulation), valueSp = Ntda3UiTokens.TEXT_BODY)
        val (defrostTile, climateDefrostValue) = vehicleKvTile(getString(R.string.niplay_vehicle_air_defrost), valueSp = Ntda3UiTokens.TEXT_BODY)
        val climateGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(equalRow(climateTempRow.map { it.first }), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(windTile, modeTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(acTile, autoTile)), matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
            addView(equalRow(listOf(circTile, defrostTile)), matchWidth())
        }
        climateCard.addView(climateGridContainer, matchWidth())
        val climateEmptyHint = emptyHintTextView(R.string.niplay_vehicle_air_empty)
        climateCard.addView(climateEmptyHint, matchWidth())

        val eventsBadge = badgeTextView().apply {
            text = getString(R.string.niplay_vehicle_unauth_pill)
            setTextColor(Ntda3UiTokens.WARN)
            background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
        }
        val eventsCard = vehicleDashboardCard(R.string.settings_vehicle_readings, eventsBadge)
        val noticeView = TextView(this).apply {
            text = getString(R.string.niplay_vehicle_events_gated)
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
        }
        val noticeBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_S),
                dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_S))
            addView(noticeView, matchWidth())
        }
        eventsCard.addView(noticeBox, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
        val eventRows = listOf(
            R.string.niplay_vehicle_total_mileage,
            R.string.niplay_vehicle_remaining_range,
            R.string.niplay_vehicle_avg_fuel,
            R.string.niplay_vehicle_remaining_oil,
            R.string.niplay_vehicle_battery,
            R.string.niplay_vehicle_lights,
            R.string.niplay_vehicle_wiper,
            R.string.niplay_vehicle_steering_angle,
            R.string.niplay_vehicle_steering_speed,
            R.string.niplay_vehicle_throttle,
            R.string.niplay_vehicle_brake_force,
            R.string.niplay_vehicle_speed_pulse,
            R.string.niplay_vehicle_abs,
            R.string.niplay_vehicle_eps,
            R.string.niplay_vehicle_vdc,
            R.string.niplay_vehicle_lane_warning,
            R.string.niplay_vehicle_hydraulic,
            R.string.niplay_vehicle_detected_engine,
        ).map { labelRes ->
            val tv = TextView(this).apply {
                textSize = Ntda3UiTokens.TEXT_BODY
                setTextColor(Ntda3UiTokens.TEXT)
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
            }
            eventsCard.addView(tv, matchWidth())
            labelRes to tv
        }
        vehicleContent.addView(twoColumnBento(climateCard, eventsCard), sectionMargins())

        // Row 6: Low-frequency vehicle preferences (always last row)
        attachVehiclePreferencesPanel(vehicleContent, sectionMargins())

        return VehiclePageHolder(
            narrow = narrow,
            speedValue = speedValue,
            speedFillWeightView = speedFillWeight,
            speedEmptyWeightView = speedEmptyWeight,
            engineLabel = engineHero.labelView,
            engineTag = engineHero.tagView,
            engineValue = engineHero.valueView,
            engineHint = engineHero.hintView,
            gearLabel = gearHero.labelView,
            gearTag = gearHero.tagView,
            gearValue = gearHero.valueView,
            gearHint = gearHero.hintView,
            doorAlertBadge = doorAlertBadge,
            cabinGridContainer = cabinGridContainer,
            cabinEmptyHint = cabinEmptyHint,
            doorTiles = doorTiles,
            beltTiles = beltTiles,
            tpmsSubHint = tpmsSubHint,
            tpmsBadge = tpmsBadge,
            tpmsGridContainer = tpmsGridContainer,
            tpmsEmptyHint = tpmsEmptyHint,
            tpmsTiles = tpmsTiles,
            reverseTile = reverseTile,
            reverseValue = reverseValue,
            drivingValues = drivingValues,
            powerAlertBadge = powerAlertBadge,
            powerValues = powerValues,
            hwExtraRow = hwExtraRow,
            cameraTypeValue = cameraTypeValue,
            eqPinValue = eqPinValue,
            headUnitGridContainer = headUnitGridContainer,
            headUnitEmptyHint = headUnitEmptyHint,
            huTempValue = huTempValue,
            huCpuValue = huCpuValue,
            huMemValue = huMemValue,
            huStorageValue = huStorageValue,
            huUptimeValue = huUptimeValue,
            huBacklightValue = huBacklightValue,
            huRtcValue = huRtcValue,
            gnssFixValue = gnssFixValue,
            gnssSatsValue = gnssSatsValue,
            gnssSnrValue = gnssSnrValue,
            gnssAccValue = gnssAccValue,
            gnssSpeedValue = gnssSpeedValue,
            gnssChipValue = gnssChipValue,
            tcuStateValue = tcuStateValue,
            tcuSignalValue = tcuSignalValue,
            tcuFlagsValue = tcuFlagsValue,
            tcuWlanValue = tcuWlanValue,
            audioSourceGridContainer = audioSourceGridContainer,
            audioSourceEmptyHint = audioSourceEmptyHint,
            srcCurrentValue = srcCurrentValue,
            srcPrevValue = srcPrevValue,
            srcCardValue = srcCardValue,
            srcRadioValue = srcRadioValue,
            srcUsbValue = srcUsbValue,
            srcVolMediaNaviValue = srcVolMediaNaviValue,
            srcVolRingBtValue = srcVolRingBtValue,
            srcContrastValue = srcContrastValue,
            srcSafetyLockValue = srcSafetyLockValue,
            climateBadge = climateBadge,
            climateGridContainer = climateGridContainer,
            climateEmptyHint = climateEmptyHint,
            climateLeftTempValue = climateTempRow[0].second,
            climateRightTempValue = climateTempRow[1].second,
            climateWindValue = climateWindValue,
            climateModeValue = climateModeValue,
            climateAcValue = climateAcValue,
            climateAutoValue = climateAutoValue,
            climateCircValue = climateCircValue,
            climateDefrostValue = climateDefrostValue,
            vcanBadge = vcanBadge,
            vcanNodesGridContainer = vcanNodesGridContainer,
            vcanEmptyHint = vcanEmptyHint,
            vcanNodeTiles = vcanNodeTiles,
            hwAudioValue = hwAudioValue,
            hwVisionBusValue = hwVisionBusValue,
            hwUsbPortsValue = hwUsbPortsValue,
            hwDayNightValue = hwDayNightValue,
            hwBacklightTile = hwBacklightTile,
            hwBacklightValue = hwBacklightValue,
            versionRows = versionRows,
            eventsBadge = eventsBadge,
            noticeBox = noticeBox,
            noticeView = noticeView,
            eventRows = eventRows,
        )
    }

    private data class HeroSpeedViews(
        val card: LinearLayout,
        val valueView: TextView,
        val fillView: View,
        val emptyView: View,
    )

    private fun buildHeroSpeedBlock(narrow: Boolean): HeroSpeedViews {
        val valueView = TextView(this).apply {
            text = VehicleSignalsText.UNKNOWN
            textSize = Ntda3UiTokens.TEXT_METRIC
            setTextColor(Color.WHITE)
            typeface = metricBoldTypeface
        }
        val unitView = TextView(this).apply {
            text = getString(R.string.settings_vehicle_speed_unit)
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.MUTED)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_XS), 0, 0, dp(Ntda3UiTokens.GAP_XS))
        }
        val valRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(valueView)
            addView(unitView)
        }
        val fillView = View(this).apply { background = rounded(Ntda3UiTokens.ACCENT, Ntda3UiTokens.HERO_BAR_HEIGHT / 2) }
        val emptyView = View(this)
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1f
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.HERO_BAR_HEIGHT / 2, Ntda3UiTokens.TILE_BORDER)
            addView(fillView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0f))
            addView(emptyView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        val (header, _, _) = heroLabelTagRow(
            getString(R.string.settings_vehicle_speed),
            getString(R.string.niplay_vehicle_source_poll),
            Ntda3UiTokens.ACCENT_SOFT,
            Ntda3UiTokens.ACCENT_LIGHT,
        )
        val card = panel().apply {
            if (narrow) {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val left = LinearLayout(this@NiPlayActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(header, matchWidth())
                    addView(track, matchWidth().apply {
                        height = dp(Ntda3UiTokens.HERO_BAR_HEIGHT)
                        topMargin = dp(Ntda3UiTokens.GAP_S)
                    })
                }
                addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) })
                addView(valRow, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            } else {
                addView(header, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_XS) })
                addView(valRow, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
                addView(track, matchWidth().apply { height = dp(Ntda3UiTokens.HERO_BAR_HEIGHT) })
            }
        }
        return HeroSpeedViews(card, valueView, fillView, emptyView)
    }

    private data class HeroSecondaryViews(
        val card: LinearLayout,
        val labelView: TextView,
        val tagView: TextView,
        val valueView: TextView,
        val hintView: TextView,
    )

    private fun buildHeroSecondaryBlock(
        narrow: Boolean,
        label: String,
        sourceLabel: String,
        hint: String,
        inPill: Boolean,
    ): HeroSecondaryViews {
        val valueView = TextView(this).apply {
            text = VehicleSignalsText.UNKNOWN
            textSize = Ntda3UiTokens.TEXT_METRIC
            setTextColor(Ntda3UiTokens.MUTED)
            typeface = metricBoldTypeface
        }
        val readingView: View = if (inPill) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.TILE_BORDER)
                setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS),
                    dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS))
                addView(valueView)
            }
        } else {
            valueView
        }
        val (header, labelView, tagView) = heroLabelTagRow(
            label,
            sourceLabel,
            Ntda3UiTokens.PANEL_ALT,
            Ntda3UiTokens.TEXT_SUBTLE,
        )
        val hintView = TextView(this).apply {
            text = hint
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.TEXT_SUBTLE)
        }
        val card = panel().apply {
            if (narrow) {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val left = LinearLayout(this@NiPlayActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(header, matchWidth())
                    addView(hintView, matchWidth().apply { topMargin = dp(Ntda3UiTokens.GAP_XS) })
                }
                addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) })
                addView(readingView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            } else {
                addView(header, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_XS) })
                addView(readingView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(Ntda3UiTokens.GAP_XS) })
                addView(hintView, matchWidth())
            }
        }
        return HeroSecondaryViews(card, labelView, tagView, valueView, hintView)
    }

    private fun heroLabelTagRow(label: String, tag: String, tagBg: Int, tagColor: Int): Triple<LinearLayout, TextView, TextView> {
        val labelView = TextView(this).apply {
            text = label
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            typeface = metricBoldTypeface
        }
        val tagView = TextView(this).apply {
            text = tag
            textSize = Ntda3UiTokens.TEXT_LABEL
            setTextColor(tagColor)
            background = rounded(tagBg, Ntda3UiTokens.INNER_RADIUS)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_S), dp(2), dp(Ntda3UiTokens.GAP_S), dp(2))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(labelView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) })
            addView(tagView)
        }
        return Triple(row, labelView, tagView)
    }

    private fun styleHeroTag(tagView: TextView, polled: Boolean) {
        if (polled) {
            tagView.background = rounded(Ntda3UiTokens.ACCENT_SOFT, Ntda3UiTokens.INNER_RADIUS)
            tagView.setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
        } else {
            tagView.background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS)
            tagView.setTextColor(Ntda3UiTokens.TEXT_SUBTLE)
        }
    }

    private fun vehicleStatusBadge(
        text: String,
        bgColor: Int,
        borderColor: Int,
        textColor: Int,
        dotColor: Int,
    ): Triple<LinearLayout, View, TextView> {
        val dotView = View(this).apply {
            background = dot(dotColor)
        }
        val textView = TextView(this).apply {
            this.text = text
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(textColor)
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(Ntda3UiTokens.PILL_HEIGHT)
            background = rounded(bgColor, Ntda3UiTokens.PILL_HEIGHT / 2, borderColor)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS),
                dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_XS))
            addView(dotView, LinearLayout.LayoutParams(dp(Ntda3UiTokens.PILL_DOT_SIZE), dp(Ntda3UiTokens.PILL_DOT_SIZE))
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_XS) })
            addView(textView)
        }
        return Triple(pill, dotView, textView)
    }

    private fun badgeTextView() = TextView(this).apply {
        textSize = Ntda3UiTokens.TEXT_LABEL
        typeface = metricBoldTypeface
        setPaddingRelative(dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_XS),
            dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_XS))
        visibility = View.GONE
    }

    private fun applyMutedBadge(badge: TextView, textRes: Int) {
        badge.visibility = View.VISIBLE
        badge.text = getString(textRes)
        badge.setTextColor(Ntda3UiTokens.MUTED)
        badge.background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.TILE_BORDER)
    }

    private fun emptyHintTextView(textRes: Int) = TextView(this).apply {
        text = getString(textRes)
        textSize = Ntda3UiTokens.TEXT_HINT
        setTextColor(Ntda3UiTokens.MUTED)
        visibility = View.GONE
    }

    private fun vehicleDashboardCard(titleRes: Int, trailingView: View? = null): LinearLayout = panel().apply {
        val hdr = LinearLayout(this@NiPlayActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@NiPlayActivity).apply {
                text = getString(titleRes)
                textSize = Ntda3UiTokens.TEXT_LABEL
                setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
                typeface = metricBoldTypeface
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) })
            if (trailingView != null) addView(trailingView)
        }
        addView(hdr, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) })
    }

    private fun vehicleDivider() = View(this).apply { setBackgroundColor(Ntda3UiTokens.DIVIDER) }

    private fun dividerMargins() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        maxOf(1, dp(Ntda3UiTokens.DIVIDER_HEIGHT)),
    ).apply { bottomMargin = dp(Ntda3UiTokens.GAP_S) }

    private fun vehicleMetricCell(label: String, valueSp: Float, fillHeight: Boolean = false): Pair<LinearLayout, TextView> {
        lateinit var valueView: TextView
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (fillHeight) gravity = Gravity.CENTER
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.TILE_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_S))
            addView(TextView(this@NiPlayActivity).apply {
                text = label
                textSize = Ntda3UiTokens.TEXT_LABEL
                setTextColor(Ntda3UiTokens.MUTED)
                if (fillHeight) gravity = Gravity.CENTER_HORIZONTAL
            }, matchWidth())
            valueView = TextView(this@NiPlayActivity).apply {
                text = VehicleSignalsText.UNKNOWN
                textSize = valueSp
                setTextColor(Ntda3UiTokens.TEXT)
                typeface = metricBoldTypeface
                if (fillHeight) gravity = Gravity.CENTER_HORIZONTAL
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
            }
            addView(valueView, matchWidth())
        }
        return cell to valueView
    }

    private fun vehicleKvTile(label: String, valueSp: Float): Pair<LinearLayout, TextView> {
        lateinit var valueView: TextView
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.TILE_BORDER)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_S),
                dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_S))
            addView(TextView(this@NiPlayActivity).apply {
                text = label
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) })
            valueView = TextView(this@NiPlayActivity).apply {
                text = VehicleSignalsText.UNKNOWN
                textSize = valueSp
                setTextColor(Ntda3UiTokens.TEXT)
                typeface = metricBoldTypeface
            }
            addView(valueView)
        }
        return tile to valueView
    }

    private fun equalRow(children: List<View>, equalHeight: Boolean = true): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val heightParam = if (equalHeight) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT
        children.forEachIndexed { index, child ->
            addView(
                child,
                LinearLayout.LayoutParams(0, heightParam, 1f).apply {
                    if (index > 0) marginStart = dp(Ntda3UiTokens.GAP_XS)
                },
            )
        }
    }

    private fun applyHighlightTile(tile: LinearLayout, valueView: TextView, highlighted: Boolean, warnStyle: Boolean) {
        if (highlighted && warnStyle) {
            tile.background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
            valueView.setTextColor(Ntda3UiTokens.WARN)
        } else {
            tile.background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.TILE_BORDER)
            valueView.setTextColor(Ntda3UiTokens.TEXT)
        }
    }

    private fun applyHighlightContainer(tile: LinearLayout, valueView: TextView, highlighted: Boolean) {
        if (highlighted) {
            tile.background = rounded(Ntda3UiTokens.PANEL_SELECTED, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.BORDER_SELECTED)
            valueView.setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
        } else {
            tile.background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.TILE_BORDER)
            valueView.setTextColor(Ntda3UiTokens.TEXT)
        }
    }

    private fun renderClimateCard(holder: VehiclePageHolder, air: AirConditionerState?) {
        val valueViews = listOf(
            holder.climateLeftTempValue,
            holder.climateRightTempValue,
            holder.climateWindValue,
            holder.climateModeValue,
            holder.climateAcValue,
            holder.climateAutoValue,
            holder.climateCircValue,
            holder.climateDefrostValue,
        )
        if (air == null || !air.connected || air.amplifierOn == false) {
            valueViews.forEach { it.text = VehicleSignalsText.UNKNOWN }
            holder.climateGridContainer.visibility = View.GONE
            holder.climateEmptyHint.visibility = View.VISIBLE
            val badgeRes = when {
                air == null -> R.string.niplay_vehicle_not_reported
                !air.connected -> R.string.niplay_vehicle_air_disconnected
                else -> R.string.niplay_vehicle_air_standby
            }
            applyMutedBadge(holder.climateBadge, badgeRes)
            return
        }
        holder.climateGridContainer.visibility = View.VISIBLE
        holder.climateEmptyHint.visibility = View.GONE
        holder.climateBadge.visibility = View.VISIBLE
        holder.climateBadge.text = when (air.panelType) {
            1 -> getString(R.string.niplay_vehicle_air_electric_panel)
            2 -> getString(R.string.niplay_vehicle_air_auto_panel)
            else -> getString(R.string.niplay_vehicle_air_connected)
        }
        holder.climateBadge.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
        holder.climateBadge.background = rounded(Ntda3UiTokens.ACTIVE_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.ACTIVE_BORDER)

        holder.climateLeftTempValue.text = formatAirTemperature(air.leftTempRaw, air.panelType)
        holder.climateRightTempValue.text = formatAirTemperature(air.rightTempRaw, air.panelType)
        holder.climateWindValue.text = when (val wind = air.windSpeed) {
            null -> VehicleSignalsText.UNKNOWN
            0 -> getString(R.string.niplay_vehicle_off)
            else -> getString(R.string.niplay_vehicle_air_wind_level_format, wind)
        }
        holder.climateModeValue.text = when (air.windMode) {
            0 -> getString(R.string.niplay_vehicle_off)
            1 -> getString(R.string.niplay_vehicle_air_mode_face)
            2 -> getString(R.string.niplay_vehicle_air_mode_face_foot)
            3 -> getString(R.string.niplay_vehicle_air_mode_foot)
            4 -> getString(R.string.niplay_vehicle_air_mode_foot_defrost)
            5 -> getString(R.string.niplay_vehicle_air_mode_defrost)
            null -> VehicleSignalsText.UNKNOWN
            else -> air.windMode.toString()
        }
        holder.climateAcValue.text = if (air.maxAc == true) {
            "${yesNo(air.acOn)} · MAX"
        } else {
            yesNo(air.acOn)
        }
        holder.climateAutoValue.text = if (air.autoMode != null || air.dualZone != null) {
            "${yesNo(air.autoMode)} / ${yesNo(air.dualZone)}"
        } else {
            VehicleSignalsText.UNKNOWN
        }
        holder.climateCircValue.text = when {
            air.internalRecycle == true -> getString(R.string.niplay_vehicle_air_recycle_inner)
            air.outerCirculation == true -> getString(R.string.niplay_vehicle_air_recycle_outer)
            air.internalRecycle == false && air.outerCirculation == false -> getString(R.string.niplay_vehicle_off)
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.climateDefrostValue.text = if (air.frontDefrost != null || air.rearDefrost != null) {
            "${yesNo(air.frontDefrost)} / ${yesNo(air.rearDefrost)}"
        } else {
            VehicleSignalsText.UNKNOWN
        }
    }

    private fun formatAirTemperature(raw: Int?, panelType: Int?): String {
        if (raw == null || raw <= 0) return VehicleSignalsText.UNKNOWN
        if (panelType == 1) return getString(R.string.niplay_vehicle_air_temp_level_format, raw)
        return decodeAirTemperature(raw, panelType) ?: VehicleSignalsText.UNKNOWN
    }

    private fun renderHeadUnitCard(holder: VehiclePageHolder, hu: HeadUnitTelemetry?) {
        if (hu == null || hu.isEmpty()) {
            holder.headUnitGridContainer.visibility = View.GONE
            holder.headUnitEmptyHint.visibility = View.VISIBLE
            holder.huTempValue.text = VehicleSignalsText.UNKNOWN
            holder.huCpuValue.text = VehicleSignalsText.UNKNOWN
            holder.huMemValue.text = VehicleSignalsText.UNKNOWN
            holder.huStorageValue.text = VehicleSignalsText.UNKNOWN
            holder.huUptimeValue.text = VehicleSignalsText.UNKNOWN
            holder.huBacklightValue.text = VehicleSignalsText.UNKNOWN
            holder.huRtcValue.text = VehicleSignalsText.UNKNOWN
            return
        }
        holder.headUnitGridContainer.visibility = View.VISIBLE
        holder.headUnitEmptyHint.visibility = View.GONE
        holder.huTempValue.text = hu.cpuTempC?.let {
            getString(R.string.niplay_vehicle_hu_temp_format, it)
        } ?: VehicleSignalsText.UNKNOWN
        holder.huCpuValue.text = when {
            hu.cpuFreqMhz != null && hu.cpuGovernor != null ->
                "${getString(R.string.niplay_vehicle_hu_cpu_freq_format, hu.cpuFreqMhz)} · ${hu.cpuGovernor}"
            hu.cpuFreqMhz != null -> getString(R.string.niplay_vehicle_hu_cpu_freq_format, hu.cpuFreqMhz)
            hu.cpuGovernor != null -> hu.cpuGovernor
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.huMemValue.text = if (hu.memUsedMb != null && hu.memTotalMb != null) {
            getString(R.string.niplay_vehicle_hu_mb_pair_format, hu.memUsedMb, hu.memTotalMb)
        } else {
            VehicleSignalsText.UNKNOWN
        }
        holder.huStorageValue.text = if (hu.storageUsedMb != null && hu.storageTotalMb != null) {
            getString(R.string.niplay_vehicle_hu_mb_pair_format, hu.storageUsedMb, hu.storageTotalMb)
        } else {
            VehicleSignalsText.UNKNOWN
        }
        val uptimeText = Ntda3HeadUnitTelemetryReader.formatUptime(hu.uptimeSeconds)
        holder.huUptimeValue.text = when {
            uptimeText != null && hu.loadAvg1m != null -> "$uptimeText · ${String.format(java.util.Locale.US, "%.2f", hu.loadAvg1m)}"
            uptimeText != null -> uptimeText
            hu.loadAvg1m != null -> String.format(java.util.Locale.US, "%.2f", hu.loadAvg1m)
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.huBacklightValue.text = when {
            hu.backlightLevel != null && hu.backlightMax != null ->
                getString(R.string.niplay_vehicle_hu_backlight_pair_format, hu.backlightLevel, hu.backlightMax)
            hu.backlightLevel != null -> hu.backlightLevel.toString()
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.huRtcValue.text = hu.rtcEpochSeconds?.let { epoch ->
            val ts = rtcUtcFormat.format(java.util.Date(epoch * 1000L))
            val drift = hu.rtcDriftSeconds
            if (drift != null) getString(R.string.niplay_vehicle_hu_rtc_drift_format, ts, drift) else ts
        } ?: VehicleSignalsText.UNKNOWN
    }

    private fun renderGnssSection(holder: VehiclePageHolder, gnss: GnssTelemetry?) {
        holder.gnssFixValue.text = when {
            gnss == null -> VehicleSignalsText.UNKNOWN
            gnss.hasFix -> getString(R.string.niplay_vehicle_gnss_fixed)
            gnss.providerEnabled == false -> getString(R.string.niplay_vehicle_gnss_disabled)
            gnss.providerEnabled == true -> getString(R.string.niplay_vehicle_gnss_searching)
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.gnssSatsValue.text = if (gnss != null && (gnss.satellitesUsed != null || gnss.satellitesInView != null)) {
            getString(
                R.string.niplay_vehicle_gnss_sats_format,
                gnss.satellitesUsed ?: 0,
                gnss.satellitesInView ?: 0,
            )
        } else {
            VehicleSignalsText.UNKNOWN
        }
        holder.gnssSnrValue.text = if (gnss?.avgSnrDbHz != null && gnss.maxSnrDbHz != null) {
            getString(R.string.niplay_vehicle_gnss_snr_format, gnss.avgSnrDbHz, gnss.maxSnrDbHz)
        } else {
            VehicleSignalsText.UNKNOWN
        }
        val accText = gnss?.accuracyMeters?.let { getString(R.string.niplay_vehicle_gnss_acc_format, it) }
        val altText = gnss?.altitudeMeters?.let { getString(R.string.niplay_vehicle_gnss_alt_format, it) }
        holder.gnssAccValue.text = when {
            accText != null && altText != null -> "$accText / $altText"
            accText != null -> accText
            altText != null -> altText
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.gnssSpeedValue.text = gnss?.gpsSpeedKmh?.let {
            getString(R.string.niplay_vehicle_gnss_speed_format, it)
        } ?: VehicleSignalsText.UNKNOWN
        holder.gnssChipValue.text = gnss?.gpsChipLabel ?: VehicleSignalsText.UNKNOWN
    }

    private fun renderTcuSection(holder: VehiclePageHolder, tcu: TcuTelemetry?) {
        holder.tcuStateValue.text = when (tcu?.serviceAvailable) {
            true -> getString(R.string.niplay_vehicle_tcu_online)
            false -> getString(R.string.niplay_vehicle_tcu_unavailable)
            null -> if (tcu != null) getString(R.string.niplay_vehicle_tcu_binding) else VehicleSignalsText.UNKNOWN
        }
        val sigText = tcu?.signalQuality?.let { getString(R.string.niplay_vehicle_tcu_signal_format, it) }
        val modeText = tcu?.networkModeLabel
        holder.tcuSignalValue.text = when {
            sigText != null && modeText != null -> "$sigText · $modeText"
            sigText != null -> sigText
            modeText != null -> modeText
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.tcuFlagsValue.text = if (tcu != null && (tcu.deviceReady != null || tcu.deviceRegistered != null)) {
            "${yesNo(tcu.deviceReady)} / ${yesNo(tcu.deviceRegistered)}"
        } else {
            VehicleSignalsText.UNKNOWN
        }
        holder.tcuWlanValue.text = yesNo(tcu?.wlanEnabled)
    }

    private fun renderAudioSourceCard(holder: VehiclePageHolder, src: VehicleAudioSourceState?) {
        if (src == null || src.isEmpty()) {
            holder.audioSourceGridContainer.visibility = View.GONE
            holder.audioSourceEmptyHint.visibility = View.VISIBLE
            holder.srcCurrentValue.text = VehicleSignalsText.UNKNOWN
            holder.srcPrevValue.text = VehicleSignalsText.UNKNOWN
            holder.srcCardValue.text = VehicleSignalsText.UNKNOWN
            holder.srcRadioValue.text = VehicleSignalsText.UNKNOWN
            holder.srcUsbValue.text = VehicleSignalsText.UNKNOWN
            holder.srcVolMediaNaviValue.text = VehicleSignalsText.UNKNOWN
            holder.srcVolRingBtValue.text = VehicleSignalsText.UNKNOWN
            holder.srcContrastValue.text = VehicleSignalsText.UNKNOWN
            holder.srcSafetyLockValue.text = VehicleSignalsText.UNKNOWN
            return
        }
        holder.audioSourceGridContainer.visibility = View.VISIBLE
        holder.audioSourceEmptyHint.visibility = View.GONE
        holder.srcCurrentValue.text = decodeSourceApp(src.currentSource) ?: VehicleSignalsText.UNKNOWN
        holder.srcPrevValue.text = decodeSourceApp(src.prevSource) ?: VehicleSignalsText.UNKNOWN
        holder.srcCardValue.text = if (src.audioCard != null || src.audioFocus != null) {
            "${VehicleSignalsText.raw(src.audioCard)} / ${decodeSourceApp(src.audioFocus) ?: VehicleSignalsText.UNKNOWN}"
        } else {
            VehicleSignalsText.UNKNOWN
        }
        val bandText = decodeRadioBand(src.radioBand)
        holder.srcRadioValue.text = when {
            bandText != null && src.radioOpen != null -> "$bandText · ${yesNo(src.radioOpen)}"
            bandText != null -> bandText
            src.radioOpen != null -> yesNo(src.radioOpen)
            else -> VehicleSignalsText.UNKNOWN
        }
        val usbText = decodeUsbDeviceType(src.usbDeviceType)
        holder.srcUsbValue.text = when {
            usbText != null && src.udiskMounted != null -> "$usbText / ${yesNo(src.udiskMounted)}"
            usbText != null -> usbText
            src.udiskMounted != null -> yesNo(src.udiskMounted)
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.srcVolMediaNaviValue.text = if (src.mediaVolume != null || src.naviVolume != null) {
            "${VehicleSignalsText.raw(src.mediaVolume)} / ${VehicleSignalsText.raw(src.naviVolume)}"
        } else {
            VehicleSignalsText.UNKNOWN
        }
        holder.srcVolRingBtValue.text = if (src.ringtoneVolume != null || src.btPhoneVolume != null) {
            "${VehicleSignalsText.raw(src.ringtoneVolume)} / ${VehicleSignalsText.raw(src.btPhoneVolume)}"
        } else {
            VehicleSignalsText.UNKNOWN
        }
        holder.srcContrastValue.text = VehicleSignalsText.raw(src.contrast)
        holder.srcSafetyLockValue.text = yesNo(src.settingsSafetyLock)
    }

    private fun renderVcanAndHardwareCard(holder: VehiclePageHolder, signals: VehicleSignals) {
        val nodes = signals.vcanNodes
        if (nodes == null || !nodes.busActive) {
            holder.vcanNodeTiles.forEach { (tile, valueView) ->
                valueView.text = VehicleSignalsText.UNKNOWN
                applyHighlightTile(tile, valueView, highlighted = false, warnStyle = false)
                valueView.setTextColor(Ntda3UiTokens.MUTED)
            }
            holder.vcanNodesGridContainer.visibility = View.GONE
            holder.vcanEmptyHint.visibility = View.VISIBLE
            applyMutedBadge(holder.vcanBadge, R.string.niplay_vehicle_vcan_inactive)
        } else {
            holder.vcanNodesGridContainer.visibility = View.VISIBLE
            holder.vcanEmptyHint.visibility = View.GONE
            holder.vcanBadge.visibility = View.VISIBLE
            val total = nodes.entries().size
            val online = nodes.onlineCount()
            val faults = nodes.faultCount()
            when {
                faults > 0 -> {
                    holder.vcanBadge.text = getString(R.string.niplay_vehicle_vcan_fault_format, faults, online, total)
                    holder.vcanBadge.setTextColor(Ntda3UiTokens.WARN)
                    holder.vcanBadge.background = rounded(Ntda3UiTokens.WARN_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.WARN_BORDER)
                }
                else -> {
                    holder.vcanBadge.text = getString(R.string.niplay_vehicle_vcan_online_format, online, total)
                    holder.vcanBadge.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
                    holder.vcanBadge.background = rounded(Ntda3UiTokens.ACTIVE_BG, Ntda3UiTokens.INNER_RADIUS, Ntda3UiTokens.ACTIVE_BORDER)
                }
            }
            val entries = nodes.entries()
            holder.vcanNodeTiles.forEachIndexed { index, (tile, valueView) ->
                when (entries.getOrNull(index)?.second) {
                    1 -> {
                        valueView.text = getString(R.string.niplay_vehicle_vcan_node_ok)
                        applyHighlightTile(tile, valueView, highlighted = false, warnStyle = false)
                        valueView.setTextColor(Ntda3UiTokens.STATUS_ACTIVE)
                    }
                    0 -> {
                        valueView.text = getString(R.string.niplay_vehicle_vcan_node_fault)
                        applyHighlightTile(tile, valueView, highlighted = true, warnStyle = true)
                    }
                    else -> {
                        valueView.text = getString(R.string.niplay_vehicle_vcan_node_na)
                        applyHighlightTile(tile, valueView, highlighted = false, warnStyle = false)
                        valueView.setTextColor(Ntda3UiTokens.MUTED)
                    }
                }
            }
        }

        val hw = signals.hardwareConfig
        holder.hwAudioValue.text = when {
            hw == null -> VehicleSignalsText.UNKNOWN
            hw.hasBose && hw.speakerCount > 0 -> getString(R.string.niplay_vehicle_hw_bose_speakers_format, hw.speakerCount)
            hw.hasBose -> getString(R.string.niplay_vehicle_hw_bose_only)
            hw.speakerCount > 0 -> getString(R.string.niplay_vehicle_hw_speakers_format, hw.speakerCount)
            else -> VehicleSignalsText.UNKNOWN
        }
        holder.hwVisionBusValue.text = if (hw == null) {
            VehicleSignalsText.UNKNOWN
        } else {
            val parts = mutableListOf<String>()
            if (hw.hasAvm) parts += "AVM"
            if (hw.hasRvm) parts += "RVM"
            if (hw.hasMcan) parts += "M-CAN"
            if (parts.isEmpty()) VehicleSignalsText.UNKNOWN else parts.joinToString(" · ")
        }
        holder.hwUsbPortsValue.text = hw?.usbPortCount?.takeIf { it > 0 }?.toString() ?: VehicleSignalsText.UNKNOWN
        holder.hwDayNightValue.text = when (val mode = signals.dayNightMode) {
            0 -> getString(R.string.niplay_vehicle_hw_day)
            1 -> getString(R.string.niplay_vehicle_hw_night)
            2 -> getString(R.string.niplay_vehicle_hw_auto)
            null -> VehicleSignalsText.UNKNOWN
            else -> if (mode < 0) VehicleSignalsText.UNKNOWN else mode.toString()
        }
        if (signals.backlightBrightness == null) {
            holder.hwBacklightTile.visibility = View.GONE
            holder.hwBacklightValue.text = VehicleSignalsText.UNKNOWN
        } else {
            holder.hwBacklightTile.visibility = View.VISIBLE
            holder.hwBacklightValue.text = signals.backlightBrightness.toString()
        }

        val versions = signals.moduleVersions
        val verStrings = listOf(
            versions?.mcu,
            versions?.cpuSw,
            versions?.cpuHw,
            versions?.uboot,
            versions?.bt,
            versions?.hmiSw,
            versions?.can,
            versions?.bcmSw,
            versions?.avmSw,
            versions?.instrumentSw,
            versions?.ampSw,
            versions?.cpld,
            versions?.productSequence,
            versions?.vr,
            versions?.hmiHw,
            versions?.flash,
            versions?.ampHw,
            versions?.bcmHw,
            versions?.mcuLog,
            versions?.avmHw,
            versions?.avmVin,
            versions?.instrumentHw,
            versions?.vrResource,
            versions?.btSdk,
            versions?.deviceId,
            versions?.osBuild,
        )
        holder.versionRows.forEachIndexed { index, (labelRes, view) ->
            val value = verStrings[index]
            if (value == null) {
                view.visibility = View.GONE
            } else {
                view.visibility = View.VISIBLE
                view.text = getString(R.string.niplay_vehicle_row_format, getString(labelRes), value)
            }
        }
    }

    private fun formatReverseValue(signals: VehicleSignals): String {
        val binder = signals.reverseBinderState
        val validRaw = signals.reverseState?.takeIf { it >= 0 }
        val rawReversing = validRaw?.let { it > 0 }
        if (binder == null && rawReversing == null) return VehicleSignalsText.UNKNOWN
        if (binder == true && (rawReversing == null || rawReversing)) return getString(R.string.niplay_vehicle_reversing)
        if (binder == false && (rawReversing == null || !rawReversing)) return getString(R.string.niplay_vehicle_not_reversing)
        if (binder == null) {
            return if (rawReversing == true) getString(R.string.niplay_vehicle_reversing)
            else getString(R.string.niplay_vehicle_not_reversing)
        }
        return "${yesNo(binder)} / ${VehicleSignalsText.raw(validRaw)}"
    }

    private fun formatBrakeTileValue(raw: Int?): String = when {
        raw == null || raw < 0 -> VehicleSignalsText.UNKNOWN
        raw == 0 -> getString(R.string.niplay_vehicle_brake_released)
        else -> getString(R.string.niplay_vehicle_brake_engaged)
    }

    private fun formatTurnLightValue(raw: Int?): String = when (raw) {
        0 -> getString(R.string.niplay_vehicle_off)
        1 -> getString(R.string.niplay_vehicle_turn_left)
        2 -> getString(R.string.niplay_vehicle_turn_right)
        3 -> getString(R.string.niplay_vehicle_turn_hazard)
        else -> VehicleSignalsText.raw(raw)
    }

    private fun formatLightsValue(raw: Int?): String = when {
        raw == null || raw < 0 -> VehicleSignalsText.UNKNOWN
        raw == 0 -> getString(R.string.niplay_vehicle_off)
        else -> getString(R.string.niplay_vehicle_on)
    }

    private fun formatVehicleType(raw: Int?): String =
        decodeVehicleType(raw) ?: VehicleSignalsText.UNKNOWN

    private fun metric(label: String, value: String, unit: String? = null): Pair<LinearLayout, TextView> {
        lateinit var valueView: TextView
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@NiPlayActivity).apply {
                text = label
                textSize = Ntda3UiTokens.TEXT_LABEL
                setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
            }, matchWidth())
            valueView = TextView(this@NiPlayActivity).apply {
                text = value
                textSize = Ntda3UiTokens.TEXT_METRIC
                setTextColor(Color.WHITE)
                typeface = metricBoldTypeface
            }
            addView(valueView, matchWidth())
            if (unit != null) addView(TextView(this@NiPlayActivity).apply {
                text = unit
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
            }, matchWidth())
        }
        return container to valueView
    }

    private fun yesNo(value: Boolean?): String = when (value) {
        true -> getString(R.string.niplay_vehicle_on)
        false -> getString(R.string.niplay_vehicle_off)
        null -> VehicleSignalsText.UNKNOWN
    }

    private fun mainDisplayWidthPixels(): Int {
        val totalWidth = resources.displayMetrics.widthPixels.coerceAtLeast(2)
        val raw = if (settings.clusterVisible) (totalWidth * 2) / 3 else totalWidth
        return (raw / 2 * 2).coerceAtLeast(2)
    }

    private fun clusterDisplayWidthPixels(): Int =
        (resources.displayMetrics.widthPixels / 3).coerceAtLeast(1)

    private fun buildDisplays(): View {
        val surfaceView = SurfaceView(this)
        surfaceView.setOnTouchListener { _, event ->
            if (!handleSettingsGesture(event)) {
                carPlaySession.sendTouch(CarPlayTouchMapper.contacts(event, surfaceView.width, surfaceView.height))
            }
            true
        }
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = carPlaySession.attachSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = carPlaySession.clearSurface(holder.surface)
        })
        clusterPane = FrameLayout(this).apply {
            visibility = if (settings.clusterVisible) View.VISIBLE else View.GONE
        }
        val clusterSurface = SurfaceView(this)
        clusterSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = carPlaySession.attachClusterSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = carPlaySession.clearClusterSurface(holder.surface)
        })
        turnCard = ClusterTurnCardView(this).apply { visibility = View.GONE }
        val clusterVideoFrame = AspectRatioFrameLayout(this).apply {
            aspectRatio = (resources.displayMetrics.widthPixels / 3f) /
                resources.displayMetrics.heightPixels.coerceAtLeast(1)
            setBackgroundColor(Color.BLACK)
            addView(clusterSurface, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        }
        clusterPane.addView(clusterVideoFrame, FrameLayout.LayoutParams(-1, -1))

        mapPane = FrameLayout(this).apply { visibility = View.GONE }
        val mapTexture = TextureView(this)
        mapPane.addView(mapTexture, FrameLayout.LayoutParams(-1, -1))
        externalMapClient = ExternalMapClient(
            this,
            onVisibility = { visible ->
                runOnUiThread { mapPane.visibility = if (visible) View.VISIBLE else View.GONE }
            },
            onFirstFrame = { texture, latencyMillis ->
                runOnUiThread {
                    if (mapTexture.surfaceTexture !== texture) mapTexture.setSurfaceTexture(texture)
                    showDiagnostic(getString(R.string.niplay_map_first_frame_format, latencyMillis))
                }
            },
        )
        mainFrame = AspectRatioFrameLayout(this).apply {
            aspectRatio = mainDisplayWidthPixels().toFloat() /
                resources.displayMetrics.heightPixels.coerceAtLeast(1)
            setBackgroundColor(Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        }
        val displayColumns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(mainFrame, LinearLayout.LayoutParams(0, -1, 2f))
            addView(clusterPane, LinearLayout.LayoutParams(0, -1, 1f))
            addView(mapPane, LinearLayout.LayoutParams(0, -1, 1f))
        }
        return FrameLayout(this).apply {
            addView(displayColumns, FrameLayout.LayoutParams(-1, -1))
            addView(turnCard, FrameLayout.LayoutParams(-1, -1))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent) {
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            } ?: return
            if (device.vendorId == IphoneUsbMatcher.APPLE_VENDOR_ID) {
                // Every attach re-arms plug-in timing: a failed session must not keep the old one.
                lastIphoneAttachAt = SystemClock.elapsedRealtime()
                if (!carPlaySession.isWiredSessionActiveOrConnecting &&
                    pendingWiredGeneration == 0L &&
                    wiredLaunchInFlightGeneration == 0L
                ) {
                    startWiredCarPlay()
                }
            }
            return
        }
        if (intent.getBooleanExtra(Ntda3BootReceiver.START_WITH_CAR, false)) {
            if (carPlaySession.isCarPlayActive) hideSettings()
            else if (!carPlaySession.isSessionActiveOrConnecting &&
                !awaitingBluetoothForWirelessStart &&
                wirelessLaunchInFlightGeneration == 0L &&
                pendingWiredGeneration == 0L &&
                wiredLaunchInFlightGeneration == 0L
            ) {
                startSavedCarPlay()
            } else {
                showHome()
            }
        } else if (intent.hasCategory(Intent.CATEGORY_LAUNCHER) || intent.action == Intent.ACTION_MAIN) {
            // Launcher or ACTION_MAIN start request: a live session comes to the front, a start already
            // in progress is left alone, anything else (including post-failure reopen) retries at once.
            if (carPlaySession.isCarPlayActive) hideSettings()
            else if (carPlaySession.isSessionActiveOrConnecting ||
                awaitingBluetoothForWirelessStart ||
                wirelessLaunchInFlightGeneration != 0L ||
                pendingWiredGeneration != 0L ||
                wiredLaunchInFlightGeneration != 0L
            ) {
                showHome()
            } else {
                startSavedCarPlay()
            }
        }
    }

    private fun showSettings() = showHome()

    internal fun handleCarPlayHostUiRequest() = runOnUiThread {
        if (isFinishing || isDestroyed) return@runOnUiThread
        if (settings.oemButtonAction == Ntda3OemButtonAction.CAR_HOME) {
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { error ->
                appendTechnicalDiagnostic(
                    "Launcher home start failed: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        } else {
            showSettings()
        }
    }

    private fun openPage(page: Page) = openPage(page, showOverlay = true)

    private fun openPage(page: Page, showOverlay: Boolean) {
        currentPage = page
        if (subpageBannerOwnerPage != page) {
            subpageBannerOwnerPage = null
        }
        controls.visibility = if (showOverlay) View.VISIBLE else View.GONE
        pages.forEach { (key, view) -> view.visibility = if (key == page) View.VISIBLE else View.GONE }
        if (showOverlay && homeTilesDirty) {
            homeTilesDirty = false
            refreshHomeTiles()
        }
        vehicleSignals?.detailPollingEnabled = isVehicleDetailPageVisible()
        syncGnssTelemetryLifecycle()
        syncDiagnosticBannerViews()
        syncLanOtaServerLifecycle()
        if (showOverlay) {
            controls.scrollTo(0, 0)
        }
    }

    private fun showHome() {
        openPage(Page.HOME)
        refreshOverviewStatus()
    }

    private fun showConnection() {
        connectionSelectionTouched = false
        val reportedTransport = safeReportedTransport()
        val hasSessionReport = carPlaySession.isCarPlayActive ||
            lastCarPlayStatus != null ||
            reportedTransport == CarPlayTransport.WIRELESS
        pendingTransport = if (hasSessionReport) reportedTransport else settings.transport
        pendingWirelessMode = if (pendingTransport == CarPlayTransport.WIRELESS) {
            if (hasSessionReport) safeReportedHotspotMode() else settings.wirelessMode
        } else {
            null
        }
        openPage(Page.CONNECTION)
        renderConnectionOptions()
        executor.execute {
            val snapshot = AnwSocketClient.readBluetoothSnapshot(this) ?: return@execute
            runOnUiThread {
                latestBluetoothSnapshot = snapshot
                if (!isFinishing) {
                    refreshHomeTiles()
                    if (currentPage == Page.CONNECTION) renderConnectionOptions()
                }
            }
        }
    }

    private fun showDisplay() {
        openPage(Page.DISPLAY)
        syncClusterSwitches()
        updateReconnectBanners()
    }

    private fun showAudio() {
        openPage(Page.AUDIO)
        updateReconnectBanners()
    }

    private fun showVehicle() {
        openPage(Page.VEHICLE)
        updateReconnectBanners()
        refreshVideoInCarStatus()
        startVehicleSignals()
        if (vehicleSignalsAvailable) {
            vehicleSignals?.currentSnapshot()?.let(::renderVehicle)
        } else if (vehiclePageHolder == null) {
            renderVehicleUnavailable()
        }
    }

    private fun showDiagnostics() {
        openPage(Page.DIAGNOSTICS)
        renderDiagnostics()
    }

    private fun showPreview() {
        openPage(Page.PREVIEW)
        syncClusterSwitches()
    }

    private fun syncLanOtaServerLifecycle() {
        val shouldRun = ::lanOtaServer.isInitialized &&
            activityStarted &&
            !isFinishing &&
            !isDestroyed &&
            controls.visibility == View.VISIBLE &&
            currentPage == Page.ABOUT
        if (shouldRun) {
            if (!lanOtaServer.isRunning) {
                lanOtaServer.start()
            }
            refreshLanOtaHint()
        } else if (::lanOtaServer.isInitialized && lanOtaServer.isRunning) {
            lanOtaServer.stop()
        }
    }

    private fun refreshLanOtaHint() {
        if (!::otaLanUrlText.isInitialized || !::lanOtaServer.isInitialized) return
        if (otaExecutor.isShutdown) return
        if (!lanOtaHintRefreshInFlight.compareAndSet(false, true)) return
        val listenPort = lanOtaServer.listeningPort
        val initialPin = lanOtaServer.sessionPin
        val submitted = runCatching {
            otaExecutor.execute {
                try {
                    val urls = Ntda3LanOtaServer.listReachableLanUrls(listenPort)
                    uiHandler.post {
                        if (isFinishing || isDestroyed || !::otaLanUrlText.isInitialized) return@post
                        val pin = lanOtaServer.sessionPin.ifEmpty { initialPin }
                        otaLanUrlText.text = when {
                            urls.isNotEmpty() && pin.isNotEmpty() -> getString(
                                R.string.settings_update_lan_url_pin_format,
                                urls.joinToString(" / "),
                                pin,
                            )
                            urls.isNotEmpty() -> getString(
                                R.string.settings_update_lan_url_format,
                                urls.joinToString(" / "),
                            )
                            pin.isNotEmpty() -> getString(
                                R.string.settings_update_lan_default_pin_format,
                                pin,
                            )
                            else -> getString(R.string.settings_update_lan_default_hint)
                        }
                    }
                } finally {
                    lanOtaHintRefreshInFlight.set(false)
                }
            }
        }
        if (submitted.isFailure) {
            lanOtaHintRefreshInFlight.set(false)
        }
    }

    private fun showAbout() {
        openPage(Page.ABOUT)
        refreshOtaUi()
    }

    private fun hideSettings() {
        controls.visibility = View.GONE
        vehicleSignals?.detailPollingEnabled = false
        gnssTelemetry?.stop()
        syncLanOtaServerLifecycle()
    }

    private fun handleSettingsGesture(event: MotionEvent): Boolean {
        if (settingsGestureHandled) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                settingsGestureHandled = false
            }
            return true
        }
        if (controls.visibility == View.VISIBLE) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_DOWN -> {
                settingsGestureActive = event.pointerCount == SETTINGS_GESTURE_FINGERS
                settingsGestureDownY = averageY(event)
            }
            MotionEvent.ACTION_MOVE -> if (settingsGestureActive &&
                averageY(event) - settingsGestureDownY > settingsGestureDistancePx()
            ) {
                settingsGestureActive = false
                settingsGestureHandled = true
                carPlaySession.sendTouch(emptyList())
                showSettings()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_UP ->
                if (settingsGestureActive && event.pointerCount == SETTINGS_GESTURE_FINGERS) settingsGestureActive = false
        }
        return false
    }

    private fun averageY(event: MotionEvent): Float =
        (0 until event.pointerCount).map(event::getY).average().toFloat()

    private fun settingsGestureDistancePx(): Float = 96f * resources.displayMetrics.density

    private fun updateTurnCard() {
        uiHandler.post {
            val visibleContent = settings.clusterVisible && (
                currentClusterContent == CarPlayClusterDisplay.Content.MAP ||
                    currentClusterContent == CarPlayClusterDisplay.Content.MAP_WITH_CUSTOM_CARD
                )
            turnCard.setGuidance(if (visibleContent) latestTurnGuidance else null)
            refreshHomeTiles()
        }
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        Ntda3VideoInCar.setStatusListener(videoInCarStatusListener)
        externalMapClient.start()
        startVehicleSignals()
        applyNightModeNow()
        bluetoothAutoConnector.start()
        syncGnssTelemetryLifecycle()
        syncLanOtaServerLifecycle()
        executor.execute { carPlaySession.reassertAudioRoutingIfActive() }
    }

    override fun onStop() {
        activityStarted = false
        Ntda3VideoInCar.clearStatusListener(videoInCarStatusListener)
        lanOtaServer.stop()
        bluetoothAutoConnector.stop()
        externalMapClient.stop()
        gnssTelemetry?.stop()
        if (!carPlaySession.isSessionActiveOrConnecting) {
            stopVehicleSignals()
        }
        uiHandler.removeCallbacks(nightScheduleTicker)
        super.onStop()
    }

    private fun startSavedCarPlay(allowDisconnectOther: Boolean = false) {
        if (settings.transport == CarPlayTransport.WIRED) startWiredCarPlay()
        else startWirelessCarPlay(settings.wirelessMode, allowDisconnectOther = allowDisconnectOther)
    }

    private fun clearAwaitingBluetoothState() {
        awaitingBluetoothForWirelessStart = false
        awaitingBluetoothDeviceName = null
        awaitingBluetoothNoKnownDevices = false
        pendingWirelessReconnectForce = false
        pendingWirelessReconnectSsid = null
        pendingWirelessReconnectPassphrase = null
    }

    private fun startWirelessCarPlay(
        mode: WirelessHotspotMode,
        ssid: String? = null,
        passphrase: String? = null,
        allowDisconnectOther: Boolean = false,
    ) = launchWirelessCarPlay(
        mode = mode,
        force = false,
        ssid = ssid,
        passphrase = passphrase,
        allowDisconnectOther = allowDisconnectOther,
    )

    private fun forceWirelessReconnect(
        mode: WirelessHotspotMode,
        ssid: String? = null,
        passphrase: String? = null,
        allowDisconnectOther: Boolean = false,
    ) = launchWirelessCarPlay(
        mode = mode,
        force = true,
        ssid = ssid,
        passphrase = passphrase,
        allowDisconnectOther = allowDisconnectOther,
    )

    private fun launchWirelessCarPlay(
        mode: WirelessHotspotMode,
        force: Boolean,
        ssid: String? = null,
        passphrase: String? = null,
        allowDisconnectOther: Boolean = false,
    ) {
        stopProbe()
        bluetoothAutoConnector.cancelPending()
        clearAwaitingBluetoothState()
        lastCarPlayStatus = null
        reachedStage = -1
        lastFirstFrameText = null
        latestStage0WirelessTimingSummary = null
        settings.transport = CarPlayTransport.WIRELESS
        settings.wirelessMode = mode
        captureSessionBaseline()
        awaitingBluetoothForWirelessStart = true
        awaitingBluetoothDeviceName = preferredTargetDeviceName()
        awaitingBluetoothNoKnownDevices = false
        pendingWirelessReconnectForce = force
        pendingWirelessReconnectSsid = ssid
        pendingWirelessReconnectPassphrase = passphrase
        // After the saved choice: the overview renders the current mode while this page is shown.
        showHome()
        clearDiagnostics()
        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val savedSsid = ssid ?: preferences.getString("same_lan_ssid", "") ?: ""
        val savedPassphrase = passphrase ?: preferences.getString("same_lan_passphrase", "") ?: ""
        pendingWiredGeneration = 0
        pendingWiredForce = false
        wiredLaunchInFlightGeneration = 0L
        val mainWidth = mainDisplayWidthPixels()
        val screenHeight = resources.displayMetrics.heightPixels
        val clusterWidth = clusterDisplayWidthPixels()
        val generation = ++startGeneration
        val needsTeardown = force || carPlaySession.isControllerRunning
        tearingDownForStartGeneration = if (needsTeardown) generation else 0L
        wirelessLaunchInFlightGeneration = generation
        executor.execute {
            var handedOffToWaitUi = false
            try {
                if (generation != startGeneration) {
                if (tearingDownForStartGeneration == generation) {
                    runOnUiThread {
                        if (tearingDownForStartGeneration == generation) {
                            tearingDownForStartGeneration = 0L
                        }
                    }
                }
                return@execute
            }
            if (needsTeardown) {
                try {
                    carPlaySession.stopForReconnect(restoreBluetoothHfp = false)
                } finally {
                    runOnUiThread {
                        if (tearingDownForStartGeneration == generation) {
                            tearingDownForStartGeneration = 0L
                        }
                    }
                }
            }
            if (generation != startGeneration) return@execute
            // Stage 0 -> Stage 1 Bluetooth Pre-Gate: do not spin up Wi-Fi Direct / hotspot or burn
            // restart budgets when no iPhone is reachable on Classic Bluetooth yet.
            val btGateOriginNanos = System.nanoTime()
            val btResult = AnwSocketClient.proactivelyConnectKnownDevice(
                context = this,
                preferredAddress = settings.preferredBluetoothAddress,
                candidateIndex = 0,
                allowDisconnectOther = allowDisconnectOther,
                onDiagnostic = ::appendTechnicalDiagnostic,
            )
            val btGateDoneNanos = System.nanoTime()
            btResult.snapshotOrNull()?.let { snap ->
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    latestBluetoothSnapshot = snap
                    refreshHomeTiles()
                    if (currentPage == Page.CONNECTION) renderConnectionOptions()
                }
            }
            if (generation != startGeneration) return@execute
            when (val decision = decideWirelessBluetoothGate(btResult)) {
                WirelessBluetoothGateDecision.ProceedToCarPlay -> {
                    awaitingBluetoothForWirelessStart = false
                    latestStage0WirelessTimingSummary = null
                    runOnUiThread {
                        if (generation != startGeneration || isFinishing) return@runOnUiThread
                        clearAwaitingBluetoothState()
                        if (lastCarPlayStatus == null && !carPlaySession.isCarPlayActive) {
                            lastCarPlayStatus = CarPlayStatus.StartingHotspot
                        }
                        refreshOverviewStatus()
                    }
                    val verifiedTargetAddress = (btResult as? AnwProactiveBluetoothResult.Connected)
                        ?.address
                        ?.takeIf { it.isNotBlank() }
                    val timingSeed = WirelessBringupTimings.PreStartSeed(
                        originNanos = btGateOriginNanos,
                        stages = mapOf(WirelessBringupTimings.Stage.BT_GATE to btGateDoneNanos),
                    )
                    if (force) {
                        carPlaySession.forceReconnect(
                            mainWidth,
                            screenHeight,
                            CarPlayTransport.WIRELESS,
                            mode,
                            savedSsid,
                            savedPassphrase,
                            settings.displayFps,
                            clusterWidthPixels = clusterWidth,
                            targetBluetoothAddress = verifiedTargetAddress,
                            wirelessTimingSeed = timingSeed,
                        )
                    } else {
                        carPlaySession.reconnect(
                            mainWidth,
                            screenHeight,
                            CarPlayTransport.WIRELESS,
                            mode,
                            savedSsid,
                            savedPassphrase,
                            settings.displayFps,
                            clusterWidthPixels = clusterWidth,
                            targetBluetoothAddress = verifiedTargetAddress,
                            wirelessTimingSeed = timingSeed,
                        )
                    }
                }
                is WirelessBluetoothGateDecision.WaitForBluetooth -> {
                    val summary = WirelessBringupTimings.formatOneShotFailure(
                        originNanos = btGateOriginNanos,
                        endNanos = btGateDoneNanos,
                        outcome = WirelessBringupTimings.Outcome.CANCELLED,
                        blockedAt = WirelessBringupTimings.Stage.BT_GATE,
                        reason = "awaiting_bluetooth",
                    )
                    latestStage0WirelessTimingSummary = summary
                    appendTechnicalDiagnostic(summary)
                    val posted = uiHandler.post {
                        try {
                            if (generation != startGeneration || isFinishing) return@post
                            awaitingBluetoothForWirelessStart = true
                            awaitingBluetoothDeviceName = decision.deviceName
                            awaitingBluetoothNoKnownDevices = decision.noKnownDevices
                            refreshOverviewStatus()
                            if (wirelessLaunchInFlightGeneration == generation) {
                                wirelessLaunchInFlightGeneration = 0L
                            }
                            bluetoothAutoConnector.watchAfterGateResult(btResult)
                        } finally {
                            if (wirelessLaunchInFlightGeneration == generation) {
                                wirelessLaunchInFlightGeneration = 0L
                            }
                        }
                    }
                    if (posted) {
                        handedOffToWaitUi = true
                    } else if (wirelessLaunchInFlightGeneration == generation) {
                        wirelessLaunchInFlightGeneration = 0L
                    }
                }
                is WirelessBluetoothGateDecision.FailBluetoothOff -> {
                    val summary = WirelessBringupTimings.formatOneShotFailure(
                        originNanos = btGateOriginNanos,
                        endNanos = btGateDoneNanos,
                        outcome = WirelessBringupTimings.Outcome.FAILED,
                        blockedAt = WirelessBringupTimings.Stage.BT_GATE,
                        reason = "bluetooth_off",
                    )
                    latestStage0WirelessTimingSummary = summary
                    appendTechnicalDiagnostic(summary)
                    runOnUiThread {
                        if (generation != startGeneration || isFinishing) return@runOnUiThread
                        renderOverviewStatus(
                            CarPlayStatus.Failed("Bluetooth is off (status=${decision.powerStatus})"),
                        )
                    }
                }
                is WirelessBluetoothGateDecision.FailOtherDeviceConnected -> {
                    val summary = WirelessBringupTimings.formatOneShotFailure(
                        originNanos = btGateOriginNanos,
                        endNanos = btGateDoneNanos,
                        outcome = WirelessBringupTimings.Outcome.FAILED,
                        blockedAt = WirelessBringupTimings.Stage.BT_GATE,
                        reason = "other_device_connected",
                    )
                    latestStage0WirelessTimingSummary = summary
                    appendTechnicalDiagnostic(summary)
                    runOnUiThread {
                        if (generation != startGeneration || isFinishing) return@runOnUiThread
                        val otherLabel = decision.connectedAddress.ifBlank { "unknown" }
                        renderOverviewStatus(
                            CarPlayStatus.Failed(
                                "Another Bluetooth phone ($otherLabel) is connected " +
                                    "instead of ${decision.preferredAddress}",
                            ),
                        )
                    }
                }
            }
            } finally {
                if (!handedOffToWaitUi && wirelessLaunchInFlightGeneration == generation) {
                    wirelessLaunchInFlightGeneration = 0L
                }
            }
        }
    }

    private fun prepareWiredStartUi() {
        stopProbe()
        bluetoothAutoConnector.cancelPending()
        clearAwaitingBluetoothState()
        reconnectNeeded = false
        updateReconnectBanners()
        lastCarPlayStatus = null
        reachedStage = -1
        lastFirstFrameText = null
        clearDiagnostics()
        showHome()
    }

    private fun startWiredCarPlay() {
        val generation = ++startGeneration
        pendingWiredGeneration = generation
        pendingWiredForce = false
        wiredLaunchInFlightGeneration = generation
        val consent = VpnService.prepare(this)
        // Wired is only persisted once consent is granted; a denial must not be restored at boot
        // and must not wipe an active or connecting session's overview state.
        if (consent != null) {
            if (!carPlaySession.isSessionActiveOrConnecting) {
                prepareWiredStartUi()
            }
            startActivityForResult(consent, VPN_CONSENT_REQUEST)
        } else {
            pendingWiredGeneration = 0L
            prepareWiredStartUi()
            settings.transport = CarPlayTransport.WIRED
            captureSessionBaseline()
            refreshHomeTiles()
            startCarPlay(generation)
        }
    }

    private fun forceWiredReconnect() {
        val generation = ++startGeneration
        pendingWiredGeneration = generation
        pendingWiredForce = true
        wiredLaunchInFlightGeneration = generation
        val consent = VpnService.prepare(this)
        if (consent != null) {
            if (!carPlaySession.isSessionActiveOrConnecting) {
                prepareWiredStartUi()
            }
            startActivityForResult(consent, VPN_CONSENT_REQUEST)
        } else {
            pendingWiredGeneration = 0L
            pendingWiredForce = false
            prepareWiredStartUi()
            settings.transport = CarPlayTransport.WIRED
            captureSessionBaseline()
            refreshHomeTiles()
            startCarPlay(generation, force = true)
        }
    }

    private fun startCarPlay(generation: Long, force: Boolean = false) {
        if (generation == 0L) return
        synchronized(probeDiagnostics) { probeDiagnostics.clear() }
        val mainWidth = mainDisplayWidthPixels()
        val screenHeight = resources.displayMetrics.heightPixels
        val clusterWidth = clusterDisplayWidthPixels()
        executor.execute {
            try {
                if (generation != startGeneration) return@execute
                if (force) {
                    carPlaySession.forceReconnect(
                        mainWidth,
                        screenHeight,
                        CarPlayTransport.WIRED,
                        displayFps = settings.displayFps,
                        clusterWidthPixels = clusterWidth,
                    )
                } else {
                    carPlaySession.reconnect(
                        mainWidth,
                        screenHeight,
                        CarPlayTransport.WIRED,
                        displayFps = settings.displayFps,
                        clusterWidthPixels = clusterWidth,
                    )
                }
            } finally {
                if (wiredLaunchInFlightGeneration == generation) {
                    wiredLaunchInFlightGeneration = 0L
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == VPN_CONSENT_REQUEST) {
            val generation = pendingWiredGeneration
            val force = pendingWiredForce
            pendingWiredGeneration = 0
            pendingWiredForce = false
            if (generation == 0L || generation != startGeneration) {
                if (wiredLaunchInFlightGeneration == generation) {
                    wiredLaunchInFlightGeneration = 0L
                }
                return
            }
            if (resultCode == RESULT_OK) {
                prepareWiredStartUi()
                settings.transport = CarPlayTransport.WIRED
                captureSessionBaseline()
                refreshHomeTiles()
                startCarPlay(generation, force = force)
            } else {
                if (wiredLaunchInFlightGeneration == generation) {
                    wiredLaunchInFlightGeneration = 0L
                }
                refreshOverviewStatus()
                showDiagnostic(getString(R.string.niplay_vpn_permission_denied))
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        backDownConsumed = controls.visibility == View.VISIBLE && keyCode == KeyEvent.KEYCODE_BACK &&
            (carPlaySession.isCarPlayActive || currentPage != Page.HOME)
        if (backDownConsumed) return true
        if (!carPlaySession.isCarPlayActive) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_BACK || carPlaySession.handlesMediaKey(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // Consume UP whenever DOWN was consumed: a session dying mid-press must not exit the app.
        if (backDownConsumed) {
            backDownConsumed = false
            when {
                currentPage != Page.HOME -> showHome()
                carPlaySession.isCarPlayActive -> hideSettings()
                else -> showHome()
            }
            return true
        }
        if (!carPlaySession.isCarPlayActive) return super.onKeyUp(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            carPlaySession.sendBack()
            return true
        }
        if (carPlaySession.handlesMediaKey(keyCode)) {
            carPlaySession.sendMediaKey(keyCode)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun finish() {
        if (::lanOtaServer.isInitialized) {
            lanOtaServer.stop()
        }
        super.finish()
    }

    override fun onDestroy() {
        activityDestroyed = true
        activityStarted = false
        startGeneration++
        otaGeneration++
        phonePickerRefreshToken++
        val previousDialog = activePhonePickerDialog
        activePhonePickerDialog = null
        previousDialog?.dismiss()
        pendingWiredGeneration = 0
        pendingWiredForce = false
        wiredLaunchInFlightGeneration = 0L
        wiredLaunchInFlightGeneration = 0L
        bluetoothAutoConnector.stop()
        lanOtaServer.stop()
        Ntda3VideoInCar.clearStatusListener(videoInCarStatusListener)
        uiHandler.removeCallbacksAndMessages(null)
        stopProbe()
        stopGnssTelemetry()
        stopVehicleSignals()
        btAutoConnectExecutor.shutdownNow()
        otaExecutor.shutdownNow()
        executor.execute {
            carPlaySession.close()
            executor.shutdownNow()
        }
        super.onDestroy()
    }

    private fun startProbe() {
        if (probing) return
        if (carPlaySession.isWiredControllerRunning || carPlaySession.isCarPlayActive) {
            showDiagnostic(getString(R.string.niplay_probe_needs_session_stopped))
            return
        }
        // The probe writes into the log on this page, so it must not navigate away from it.
        probing = true
        val generation = ++probeGeneration
        probeDeviceId = null
        synchronized(probeDiagnostics) { probeDiagnostics.clear() }
        probeButton.isEnabled = false
        permissionRegistration = usbHost.registerPermissionReceiver { result ->
            when (result) {
                is IphoneUsbHost.PermissionResult.Granted -> openSession(result.device, generation)
                is IphoneUsbHost.PermissionResult.Denied -> if (isProbeCurrent(generation, result.device.deviceId)) {
                    finishProbe(getString(R.string.niplay_usb_permission_denied), generation)
                }
            }
        }
        statusView.text = getString(R.string.niplay_scanning_usb)
        showStatusLine(getString(R.string.niplay_scanning_usb))
        executor.execute {
            if (!isProbeCurrent(generation)) return@execute
            val device = usbHost.discover().firstOrNull()
            if (device == null) {
                finishProbe(getString(R.string.niplay_no_iphone_found_format, usbHost.listedDevices()), generation)
                return@execute
            }
            probeDeviceId = device.deviceId
            try {
                when (val request = usbHost.requestPermission(device)) {
                    is IphoneUsbHost.PermissionRequest.AlreadyGranted -> openSession(request.device, generation)
                    is IphoneUsbHost.PermissionRequest.Requested -> if (isProbeCurrent(generation, device.deviceId)) {
                        showDiagnostic(getString(R.string.niplay_grant_usb_permission))
                    }
                    is IphoneUsbHost.PermissionRequest.AdbRequired ->
                        finishProbe(getString(R.string.niplay_usb_permission_adb_required), generation)
                }
            } catch (error: Exception) {
                finishProbe(error.message ?: getString(R.string.niplay_usb_permission_request_failed), generation)
            }
        }
    }

    private fun openSession(device: UsbDevice, generation: Long = probeGeneration) {
        if (!isProbeCurrent(generation, device.deviceId)) return
        executor.execute {
            if (!isProbeCurrent(generation, device.deviceId)) return@execute
            val before = usbHost.readActiveConfiguration(device)
            val target = usbHost.readCarPlayConfiguration(device)?.id
            usbHost.openIap2UsbSessionAsync(device, executor) { result ->
                if (!isProbeCurrent(generation, device.deviceId)) {
                    (result as? IphoneUsbHost.Iap2SessionResult.Connected)?.session?.close()
                    return@openIap2UsbSessionAsync
                }
                when (result) {
                    is IphoneUsbHost.Iap2SessionResult.Connected -> {
                        val session = result.session
                        activeSession = session
                        try {
                            val after = usbHost.readActiveConfiguration(device)
                            val firstBytes = session.read(FIRST_BYTE_TIMEOUT_MILLIS)
                            finishProbe(
                                getString(
                                    R.string.niplay_usb_configuration_result_format,
                                    before ?: getString(R.string.niplay_value_unknown),
                                    after ?: getString(R.string.niplay_value_unknown),
                                    target ?: getString(R.string.niplay_value_unknown),
                                    firstBytes.hexOrTimeout(),
                                ),
                                generation,
                            )
                        } catch (error: Exception) {
                            finishProbe(error.message ?: getString(R.string.niplay_iap2_read_failed), generation)
                        } finally {
                            session.close()
                            activeSession = null
                        }
                    }
                    is IphoneUsbHost.Iap2SessionResult.Failed ->
                        finishProbe(result.error.message ?: getString(R.string.niplay_iap2_connection_failed), generation)
                }
            }
        }
    }

    private fun ByteArray?.hexOrTimeout(): String =
        this?.joinToString(" ") { "%02x".format(it.toInt() and 0xff) } ?: getString(R.string.niplay_bytes_none_within_5s)

    private fun stopProbe() {
        probeGeneration++
        probeDeviceId = null
        permissionRegistration?.close()
        permissionRegistration = null
        activeSession?.close()
        activeSession = null
        probing = false
        probeButton.isEnabled = true
    }

    /**
     * Session activity updates appear inside the Overview Hero card (when distinct from clean
     * guidance and without raw technical details) and go to the Diagnostics log, never flooding
     * unrelated subpages.
     */
    private fun showSessionStatus(message: String) = runOnUiThread {
        diagnosticStatusLine.text = message
        diagnosticStatusLine.visibility = View.VISIBLE
        syncDiagnosticBannerViews()
        recordDiagnostic(message)
    }

    /** User-triggered page feedback shows on the originating subpage only until the user leaves it. */
    private fun appendDiagnostic(message: String) = runOnUiThread {
        diagnosticStatusLine.text = message
        diagnosticStatusLine.visibility = View.VISIBLE
        subpageBannerOwnerPage = if (currentPage == Page.HOME) null else currentPage
        syncDiagnosticBannerViews()
        recordDiagnostic(message)
    }

    private fun appendTechnicalDiagnostic(message: String) = runOnUiThread { recordDiagnostic(message) }

    private fun recordDiagnostic(message: String) {
        val rebuilt: String?
        synchronized(probeDiagnostics) {
            val evicted = probeDiagnostics.size >= MAX_DIAGNOSTIC_LINES
            if (evicted) probeDiagnostics.removeAt(0)
            probeDiagnostics += message
            rebuilt = if (evicted) probeDiagnostics.joinToString("\n") else null
        }
        if (rebuilt != null) {
            statusView.text = rebuilt
        } else {
            statusView.append(if (statusView.text.isEmpty()) message else "\n$message")
        }
    }

    private fun showDiagnostic(message: String) = appendDiagnostic(message)

    private fun showStatusLine(message: String) {
        diagnosticStatusLine.text = message
        diagnosticStatusLine.visibility = View.VISIBLE
        subpageBannerOwnerPage = if (currentPage == Page.HOME) null else currentPage
        syncDiagnosticBannerViews()
    }

    /** A new attempt starts with no visible history from the previous one. */
    private fun clearDiagnostics() {
        synchronized(probeDiagnostics) { probeDiagnostics.clear() }
        diagnosticStatusLine.text = ""
        diagnosticStatusLine.visibility = View.GONE
        subpageBannerOwnerPage = null
        syncDiagnosticBannerViews()
        statusView.text = ""
    }

    private fun syncDiagnosticBannerViews() {
        val rawText = if (::diagnosticStatusLine.isInitialized) diagnosticStatusLine.text else ""
        val msg = rawText?.toString()?.trim().orEmpty()
        val visible = ::diagnosticStatusLine.isInitialized &&
            diagnosticStatusLine.visibility == View.VISIBLE &&
            msg.isNotEmpty()
        val detail = if (::overviewStatusDetail.isInitialized) {
            overviewStatusDetail.text?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val hasTechnicalDetail = msg.contains("技术详情") || msg.contains("Technical detail")
        val redundantOrTechnical = msg == detail ||
            (detail.isNotEmpty() && msg.startsWith(detail)) ||
            hasTechnicalDetail
        if (::heroActivityContainer.isInitialized) {
            heroActivityContainer.visibility = if (visible && !redundantOrTechnical) View.VISIBLE else View.GONE
        }
        if (::subpageStatusBanner.isInitialized) {
            val showSubpageBanner = visible && !hasTechnicalDetail && currentPage != Page.HOME && subpageBannerOwnerPage == currentPage
            subpageStatusBanner.text = if (showSubpageBanner) rawText else ""
            subpageStatusBanner.visibility = if (showSubpageBanner) View.VISIBLE else View.GONE
        }
    }

    private fun showFirstFrame(elapsedMillis: Long) = runOnUiThread {
        hideSettings()
        val attachAt = lastIphoneAttachAt
        val message = if (attachAt == null) {
            getString(R.string.niplay_first_frame_session_format, elapsedMillis)
        } else {
            getString(
                R.string.niplay_first_frame_plug_in_format,
                elapsedMillis,
                SystemClock.elapsedRealtime() - attachAt,
            )
        }
        lastFirstFrameText = message
        appendTechnicalDiagnostic(message)
        lastIphoneAttachAt = null
    }

    private fun isProbeCurrent(generation: Long, deviceId: Int? = probeDeviceId): Boolean =
        probing && generation == probeGeneration && deviceId == probeDeviceId

    private fun finishProbe(message: String, generation: Long? = null) = runOnUiThread {
        if (generation != null && generation != probeGeneration) return@runOnUiThread
        val snapshot = synchronized(probeDiagnostics) { probeDiagnostics.toList() }
        statusView.text = (listOf(message) + snapshot).joinToString("\n")
        showStatusLine(message)
        probing = false
        probeButton.isEnabled = true
        permissionRegistration?.close()
        permissionRegistration = null
    }

    private fun isRtlLayout(): Boolean =
        resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

    private fun pageHeader(
        title: String,
        breadcrumb: String? = null,
        backAction: () -> Unit = { showHome() },
        trailingButton: View? = null,
    ): LinearLayout {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = secondaryButton("") { backAction() }.apply {
            background = LayerDrawable(
                arrayOf(
                    rounded(Ntda3UiTokens.PANEL, Ntda3UiTokens.controlRadius()),
                    Ntda3DirectionDrawable(
                        resources.displayMetrics.density,
                        Ntda3DirectionDrawable.Kind.BACK_ARROW,
                        isRtlLayout(),
                        Ntda3UiTokens.TEXT,
                    ),
                ),
            )
            contentDescription = getString(R.string.niplay_home)
        }
        header.addView(
            backBtn,
            LinearLayout.LayoutParams(dp(Ntda3UiTokens.CONTROL_HEIGHT), dp(Ntda3UiTokens.CONTROL_HEIGHT))
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
        )
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (breadcrumb != null) {
            titleCol.addView(TextView(this).apply {
                text = breadcrumb
                textSize = Ntda3UiTokens.TEXT_LABEL
                setTextColor(Ntda3UiTokens.TEXT_SUBTLE)
            }, matchWidth())
        }
        titleCol.addView(TextView(this).apply {
            text = title
            textSize = Ntda3UiTokens.TEXT_TITLE
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }, matchWidth())
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (trailingButton != null) {
            header.addView(
                trailingButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    if (trailingButton is Button) dp(Ntda3UiTokens.CONTROL_HEIGHT) else LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(Ntda3UiTokens.GAP_M) },
            )
        }
        return header
    }

    private fun twoColumnBento(left: View, right: View): LinearLayout = LinearLayout(this).apply {
        orientation = if (narrowWindow()) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (orientation == LinearLayout.HORIZONTAL) {
            addView(
                left,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
            )
            addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        } else {
            addView(left, matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_M) })
            addView(right, matchWidth())
        }
    }

    private fun page() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun pageTitle(value: String) = TextView(this).apply {
        text = value
        textSize = Ntda3UiTokens.TEXT_TITLE
        setTextColor(Color.WHITE)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setPaddingRelative(0, 0, 0, dp(Ntda3UiTokens.GAP_M))
    }
    private fun sectionLabel(value: String, topGap: Boolean = true) = TextView(this).apply {
        text = value
        textSize = Ntda3UiTokens.TEXT_LABEL
        setTextColor(Ntda3UiTokens.ACCENT_LIGHT)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setPaddingRelative(0, if (topGap) dp(Ntda3UiTokens.GAP_M) else 0, 0, dp(Ntda3UiTokens.GAP_XS))
    }
    private fun hintText(value: String) = TextView(this).apply {
        text = value
        textSize = Ntda3UiTokens.TEXT_HINT
        setTextColor(Ntda3UiTokens.MUTED)
        setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, dp(Ntda3UiTokens.GAP_S))
    }
    /** A card: one surface, one border, one radius from the shared tokens. */
    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(
            dp(Ntda3UiTokens.PANEL_PADDING),
            dp(Ntda3UiTokens.PANEL_PADDING),
            dp(Ntda3UiTokens.PANEL_PADDING),
            dp(Ntda3UiTokens.PANEL_PADDING),
        )
        background = rounded(Ntda3UiTokens.PANEL, Ntda3UiTokens.PANEL_RADIUS, Ntda3UiTokens.PANEL_BORDER)
    }
    private fun primaryButton(value: String, action: (View) -> Unit) =
        button(value, Ntda3UiTokens.ACCENT, action).apply {
            setTextColor(Ntda3UiTokens.ON_ACCENT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    private fun secondaryButton(value: String, action: (View) -> Unit) =
        button(value, Ntda3UiTokens.PANEL_ALT, action).apply {
            setTextColor(Ntda3UiTokens.TEXT)
            background = rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.controlRadius(), Ntda3UiTokens.PANEL_BORDER)
        }
    /** A "Title · Value" chooser button keeping [Button.text] searchable while drawing an RTL-aware chevron. */
    private fun valueButton(value: String, action: (View) -> Unit) = secondaryButton(value, action).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(Ntda3UiTokens.GAP_L), 0, dp(Ntda3UiTokens.GAP_L), 0)
        compoundDrawablePadding = dp(Ntda3UiTokens.GAP_S)
        setCompoundDrawablesRelativeWithIntrinsicBounds(
            null,
            null,
            Ntda3DirectionDrawable(
                resources.displayMetrics.density,
                Ntda3DirectionDrawable.Kind.CHEVRON,
                isRtlLayout(),
                Ntda3UiTokens.TEXT_SUBTLE,
            ),
            null,
        )
    }
    /** A page entry on the overview reads as a row: label at the start edge, which also mirrors for RTL. */
    private fun shortcutButton(value: String, action: (View) -> Unit) = secondaryButton(value, action).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(Ntda3UiTokens.GAP_L), 0, dp(Ntda3UiTokens.GAP_L), 0)
    }
    /** A selectable option: the selected one carries the accent border, the same shape as any control. */
    private fun optionButton(value: String, action: (View) -> Unit) =
        button(value, Ntda3UiTokens.PANEL_ALT, action).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_M), 0)
            background = optionBackground(false)
        }
    private fun optionBackground(selected: Boolean) = if (selected) {
        rounded(Ntda3UiTokens.PANEL_SELECTED, Ntda3UiTokens.controlRadius(), Ntda3UiTokens.ACCENT_LIGHT)
    } else {
        rounded(Ntda3UiTokens.PANEL_ALT, Ntda3UiTokens.controlRadius(), Ntda3UiTokens.PANEL_BORDER)
    }
    private fun renderSelected(button: Button, selected: Boolean) {
        button.isSelected = selected
        button.background = optionBackground(selected)
    }
    private fun renderTrackSegment(button: Button, selected: Boolean) {
        button.isSelected = selected
        button.background = if (selected) {
            rounded(Ntda3UiTokens.PANEL_SELECTED, Ntda3UiTokens.controlRadius(), Ntda3UiTokens.BORDER_SELECTED)
        } else {
            rounded(Color.TRANSPARENT, Ntda3UiTokens.controlRadius())
        }
        button.setTextColor(if (selected) Color.WHITE else Ntda3UiTokens.MUTED)
    }
    /** A switch row: label at the start edge, control at the end edge, whole row tappable. */
    private fun settingRow(title: String, control: View, hint: String? = null): View {
        val label = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@NiPlayActivity).apply {
                text = title
                textSize = Ntda3UiTokens.TEXT_BODY
                setTextColor(Ntda3UiTokens.TEXT)
            }, matchWidth())
            if (hint != null) addView(TextView(this@NiPlayActivity).apply {
                text = hint
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
            }, matchWidth())
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
            )
            addView(
                control,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(Ntda3UiTokens.CONTROL_HEIGHT),
                ),
            )
            // The row is the touch target for a switch: a driver should not have to hit the box.
            if (control is CompoundButton) setOnClickListener { control.performClick() }
        }
    }
    /** A row that needs the full width for its segments: label above, control below. */
    private fun settingBlock(title: String, control: View): View {
        val label = TextView(this).apply {
            text = title
            textSize = Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.TEXT)
            setPaddingRelative(0, dp(Ntda3UiTokens.GAP_M), 0, dp(Ntda3UiTokens.GAP_S))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label, matchWidth())
            addView(control, matchWidth())
        }
    }
    /** Equal-height segments; wraps cleanly at 4 per row when dense so labels never clip. */
    private fun <T> segmentedControl(
        values: List<T>,
        selected: T,
        label: (T) -> String,
        onPick: (T) -> Unit,
    ): View {
        val buttons = mutableListOf<Pair<T, Button>>()
        var current = selected
        fun render() = buttons.forEach { (value, button) -> renderSelected(button, value == current) }
        val rows = if (values.size <= 4 || (values.size == 5 && !narrowWindow())) {
            listOf(values)
        } else {
            values.chunked((values.size + 1) / 2)
        }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rows.forEachIndexed { rowIndex, rowValues ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowValues.forEachIndexed { index, value ->
                val segment = optionButton(label(value)) {
                    onPick(value)
                    current = value
                    render()
                }.apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPaddingRelative(dp(Ntda3UiTokens.GAP_XS), 0, dp(Ntda3UiTokens.GAP_XS), 0)
                }
                val params = LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.CONTROL_HEIGHT), 1f)
                if (index > 0) params.marginStart = dp(Ntda3UiTokens.GAP_XS)
                row.addView(segment, params)
                buttons += value to segment
            }
            val rowParams = matchWidth().apply { if (rowIndex > 0) topMargin = dp(Ntda3UiTokens.GAP_XS) }
            container.addView(row, rowParams)
        }
        render()
        return if (rows.size == 1) container.getChildAt(0).also { container.removeAllViews() } else container
    }
    private fun sectionMargins() = matchWidth().apply { bottomMargin = dp(Ntda3UiTokens.GAP_M) }
    private fun button(value: String, color: Int, action: (View) -> Unit) = Button(this).apply {
        text = value
        textSize = Ntda3UiTokens.TEXT_BODY
        setTextColor(Color.WHITE)
        isAllCaps = false
        gravity = Gravity.CENTER
        minHeight = 0
        minimumHeight = 0
        background = rounded(color, Ntda3UiTokens.controlRadius())
        setOnClickListener(action)
    }
    private fun controlParams(topDp: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        dp(Ntda3UiTokens.CONTROL_HEIGHT),
    ).apply { topMargin = dp(topDp) }
    private fun buttonMargins() = controlParams(Ntda3UiTokens.GAP_XS).apply {
        bottomMargin = dp(Ntda3UiTokens.GAP_XS)
    }
    private fun fieldMargins() = margins(0, Ntda3UiTokens.GAP_S, 0, 0).apply {
        height = dp(Ntda3UiTokens.FIELD_HEIGHT)
    }
    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )
    private fun margins(left: Int, top: Int, right: Int, bottom: Int) = matchWidth().apply {
        setMargins(dp(left), dp(top), dp(right), dp(bottom))
    }
    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        // A sub-1dp stroke disappears on a low-density head unit.
        if (strokeColor != null) setStroke(maxOf(1, dp(Ntda3UiTokens.PANEL_STROKE)), strokeColor)
    }
    private fun dot(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val PREFERENCES = "niplay_carplay"
        const val SETTINGS_GESTURE_FINGERS = 3
        const val FIRST_BYTE_TIMEOUT_MILLIS = 5_000L
        const val MAX_DIAGNOSTIC_LINES = 200
        const val NIGHT_SCHEDULE_TICK_MILLIS = 60_000L
        const val OTA_STARTUP_DELAY_MILLIS = 5_000L
        const val VPN_CONSENT_REQUEST = 41
    }
}
