package com.shilapi.niplay.ntda3

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import java.io.Closeable
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * Immutable vehicle snapshot; null means unknown — the UI must show "—", never 0.
 * Polled fields refresh every [POLL_MILLIS]; event-only fields stay null unless the
 * licensed vendor callback registration ever succeeds (see [HsaeVehicleSignals]).
 */
data class VehicleSignals(
    // Polled (IVehicle getters, no license).
    val speedKmh: Int? = null,
    val doors: List<Boolean>? = null,          // frontLeft frontRight rearLeft rearRight back (true = open)
    val seatbelts: List<Int>? = null,          // main sub (0 = ok/empty, 1 = unfastened)
    val tpms: List<Int>? = null,               // raw pressure values (FL/FR/RL/RR) when non-zero
    val tpmsAlerts: List<Int>? = null,         // 4-wheel alert flags (-1 = unreported, 0 = normal, >0 = abnormal)
    val turnLight: Int? = null,                // 0 = off, 1 = left, 2 = right, 3 = hazard
    val parkState: Int? = null,                // 0 = released, 1 = engaged
    val ignitionOn: Boolean? = null,
    val accOn: Boolean? = null,
    val keyLeftCar: Boolean? = null,
    val safetyLockEnabled: Boolean? = null,
    val vehicleType: Int? = null,
    val mcuType: Int? = null,
    // Polled via un-gated IBINDER_DIAGNOSE VehicleSignals (sentinel negative/blank values mapped to null).
    val bspType: Int? = null,
    val reverseState: Int? = null,
    val reverseBinderState: Boolean? = null,
    val diagnoseLights: Int? = null,
    val eqPin: String? = null,
    val cameraType: String? = null,
    val eventCallbacksAccepted: Boolean = false,
    // Polled via un-gated stock binders (IAir, IDiagnose.getVehicleNotes, IAutoSettings, ISoc).
    val airConditioner: AirConditionerState? = null,
    val vcanNodes: VcanNodesState? = null,
    val hardwareConfig: VehicleHardwareConfig? = null,
    val moduleVersions: VehicleModuleVersions? = null,
    val dayNightMode: Int? = null,
    val productModel: String? = null,
    val powerOn: Boolean? = null,
    val backlightBrightness: Int? = null,
    val audioSourceState: VehicleAudioSourceState? = null,
    val headUnitTelemetry: HeadUnitTelemetry? = null,
    val tcuTelemetry: TcuTelemetry? = null,
    // Event-only (IVehicleCallback; requires a vendor license key).
    val engineRpm: Float? = null,
    val gear: Int? = null,                     // VehicleConst$VehicleData$Gear id: 0..7
    val totalMileageKm: Long? = null,
    val remainingRangeKm: Float? = null,       // onVehicleMileageInfoResponse
    val averageFuel: Float? = null,
    val remainingOil: List<Int>? = null,       // oil avgFuel warning warning2 (raw)
    val batteryPercent: Int? = null,
    val handbrakeState: Int? = null,           // onParkingResponse / Diagnose getPkb
    val lights: List<Boolean>? = null,         // beamLight(low), highBeam, rearLight, frontFogLamps
    val wiperState: Int? = null,
    val steeringAngle: Int? = null,            // onSteeringWheelAngleResponse
    val steeringSpeed: Int? = null,            // onStreeringWheelReationSpeed (stock typo)
    val throttleEffort: Int? = null,           // onThrottleEffortsResponse
    val brakeForce: Int? = null,               // onBrakeForceResponse
    val speedPulse: Int? = null,               // onVehicleSpeedPulseInfoResponse
    val absState: Int? = null,
    val epsState: Int? = null,
    val vdcState: Int? = null,
    val laneWarningState: Int? = null,
    val hydraulicOilState: Int? = null,
    val detectedEngineState: Int? = null,
    val updatedAtElapsedMs: Long = 0L,
)

/** Pure display helpers; unit-free values are shown as raw and must stay that way. */
object VehicleSignalsText {
    const val UNKNOWN = "—"

    /** Gear ids verified from the firmware enum <clinit>: id == ordinal for all 8. */
    fun gearLabel(gear: Int?): String = when (gear) {
        1 -> "P"; 2 -> "R"; 3 -> "N"; 4 -> "D"; 5 -> "S"; 6 -> "L"; 7 -> "B"
        0 -> "OFF"
        else -> UNKNOWN
    }

    fun raw(value: Int?): String = value?.toString() ?: UNKNOWN

    fun rawFloat(value: Float?): String = value?.toString() ?: UNKNOWN

    fun rawLong(value: Long?): String = value?.toString() ?: UNKNOWN

    /** Raw ints joined with "/", unknown when the whole list is missing. */
    fun rawList(values: List<Int>?): String =
        values?.joinToString("/") { it.toString() } ?: UNKNOWN

    fun booleans(values: List<Boolean>?, open: String, closed: String): String =
        values?.joinToString("/") { if (it) open else closed } ?: UNKNOWN
}

/**
 * Reads vehicle data from the HSAE vehicle, diagnose, reverse, climate, settings, and SoC binders.
 *
 * Mechanism (firmware-verified, 2026-11..12):
 * - Polled getters across `IBINDER_VEHICLE`, `IBINDER_DIAGNOSE` (`getVehicleSignals` /
 *   `getVehicleNotes`), `IBINDER_REVERSE`, `IBINDER_AIR`, `IBINDER_SETTINGS`, and `IBINDER_SOC`
 *   have no caller license gate and refresh every [POLL_MILLIS].
 * - `registerListener` (`IVehicleCallback`) IS gated by `VehicleManager.parseKey`; registration is
 *   attempted once without fabricating a key and rejected cleanly when unauthorized.
 * - Because `VehicleManager.<init>` initializes Java zeroes/falses while `Diagnose.VehicleSignals`
 *   retains `-1` sentinels until MCU frames arrive, polled values are reconciled through
 *   [reconcileDiagnoseWithVehicle] so unpopulated defaults are never surfaced as fake readings.
 */
open class HsaeVehicleSignals(
    private val classLoader: ClassLoader,
    private val context: Context,
    private val onDiagnostic: (String) -> Unit,
    private val onUpdate: (VehicleSignals) -> Unit,
) : Closeable {

    private val updateLock = Any()
    private val getterCache = ConcurrentHashMap<String, Method>(POLLED_GETTERS.size)
    private val receivedEvents = HashSet<String>()
    private val loggedUnknownEvents = HashSet<String>()
    private var pollThread: HandlerThread? = null
    private var pollHandler: Handler? = null
    @Volatile private var vehicle: Any? = null
    @Volatile private var diagnose: Any? = null
    @Volatile private var diagnoseGetSignals: Method? = null
    @Volatile private var diagnoseGetNotes: Method? = null
    @Volatile private var reverse: Any? = null
    @Volatile private var reverseGetState: Method? = null
    @Volatile private var reverseGetVehicleType: Method? = null
    @Volatile private var reverseGetCameraType: Method? = null
    @Volatile private var air: Any? = null
    @Volatile private var autoSettings: Any? = null
    @Volatile private var autoSettingsAllocMethod: Method? = null
    @Volatile private var autoSettingsDayNightMethod: Method? = null
    @Volatile private var autoSettingsPowerStateMethod: Method? = null
    @Volatile private var autoSettingsBacklightMethod: Method? = null
    @Volatile private var autoSettingsUbootMethod: Method? = null
    @Volatile private var autoSettingsContrastMethod: Method? = null
    @Volatile private var autoSettingsSystemVolumeMethod: Method? = null
    @Volatile private var autoSettingsBtPhoneVolumeMethod: Method? = null
    @Volatile private var autoSettingsSafetyLockMethod: Method? = null
    @Volatile private var autoSettingsVrResourceMethod: Method? = null
    @Volatile private var autoSettingsDeviceIdLaunchMethod: Method? = null
    @Volatile private var autoSettingsDeviceIdExMethod: Method? = null
    @Volatile private var source: Any? = null
    @Volatile private var radio: Any? = null
    @Volatile private var soc: Any? = null
    @Volatile private var headUnitReader: Ntda3HeadUnitTelemetryReader = Ntda3HeadUnitTelemetryReader()
    @Volatile private var tcuClient: HsaeTcuClient? = null
    @Volatile private var tcuPollerForTest: (() -> TcuTelemetry?)? = null
    internal var systemPropertyReaderForTest: ((String) -> String?)? = null
    internal var elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime
    @Volatile var detailPollingEnabled: Boolean = false
    @Volatile private var testBindersConfigured = false
    private val loggedCallFailures = HashSet<String>()
    private var lastBinderSummary: String? = null
    private var loggedFirstPollSummary = false
    private var staticMetadataAttempts = 0
    private var retriedStaticOnDetail = false
    private var everPolledSpeed = false
    private var everPolledPark = false
    private var everPolledDoors = false
    private var everPolledTurnLight = false
    private var listener: Any? = null
    @Volatile private var eventCallbacksAccepted = false
    @Volatile private var eventGeneration = 0L
    @Volatile private var latest = VehicleSignals()
    private var hasPublishedInitial = false
    private var lastEmittedSnapshot: VehicleSignals? = null
    @Volatile private var closed = false

    fun currentSnapshot(): VehicleSignals = latest

    open fun start(): Boolean {
        val vehiclePublished = HsaeAutosdk.binderPublished(VEHICLE_BINDER)
        val diagnosePublished = HsaeAutosdk.binderPublished(DIAGNOSE_BINDER)
        val reversePublished = HsaeAutosdk.binderPublished(REVERSE_BINDER)
        if (!vehiclePublished && !diagnosePublished && !reversePublished) {
            return unavailable("service $VEHICLE_BINDER is not published")
        }
        return try {
            ensureBindersBound()
            if (vehicle == null && diagnose == null && reverse == null) {
                return unavailable("no vehicle, diagnose, or reverse binder proxy available")
            }
            val thread = HandlerThread(
                "niplay-vehicle-poll",
                com.shilapi.xcertplay.compat.ThreadPriorityPolicy.ThreadRole.BACKGROUND_IO.androidPriority,
            ).apply { start() }
            val handler = Handler(thread.looper)
            pollThread = thread
            pollHandler = handler
            handler.post(poller) // immediate off-UI initial read
            true
        } catch (error: Throwable) {
            unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    private fun ensureBindersBound() {
        if (vehicle == null && HsaeAutosdk.binderPublished(VEHICLE_BINDER)) {
            runCatching {
                val vehicleClass = classLoader.loadClass(VEHICLE_CLASS)
                val facade = vehicleClass.getMethod("getInstance").invoke(null)
                if (facade != null) {
                    vehicle = facade
                    cacheGetters(facade)
                    attemptEventRegistration(vehicleClass)
                }
            }.onFailure {
                onDiagnostic("Vehicle data unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (diagnose == null && HsaeAutosdk.binderPublished(DIAGNOSE_BINDER)) {
            runCatching {
                val proxy = asInterface(DIAGNOSE_BINDER, DIAGNOSE_STUB_CLASS)
                diagnose = proxy
                diagnoseGetSignals = proxy?.let { resolveAccessibleMethod(it, "getVehicleSignals") }
                diagnoseGetNotes = proxy?.let { resolveAccessibleMethod(it, "getVehicleNotes") }
            }.onFailure {
                onDiagnostic("Diagnose vehicle signals unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (reverse == null && HsaeAutosdk.binderPublished(REVERSE_BINDER)) {
            runCatching {
                val reverseClass = classLoader.loadClass(REVERSE_CLASS)
                val reverseInstance = reverseClass.getMethod("getInstance").invoke(null)
                reverse = reverseInstance
                if (reverseInstance != null) {
                    reverseGetState = resolveAccessibleMethod(reverseInstance, "getReverseState")
                    reverseGetVehicleType = resolveAccessibleMethod(reverseInstance, "getVehicleType")
                    reverseGetCameraType = resolveAccessibleMethod(reverseInstance, "getCameraType")
                }
            }.onFailure {
                onDiagnostic("Reverse binder state unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (air == null && HsaeAutosdk.binderPublished(AIR_BINDER)) {
            runCatching {
                air = asInterface(AIR_BINDER, AIR_STUB_CLASS)
            }.onFailure {
                onDiagnostic("Air conditioner binder unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (autoSettings == null && HsaeAutosdk.binderPublished(SETTINGS_BINDER)) {
            runCatching {
                bindAutoSettingsMethods(asInterface(SETTINGS_BINDER, SETTINGS_STUB_CLASS))
            }.onFailure {
                onDiagnostic("AutoSettings binder unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (soc == null && HsaeAutosdk.binderPublished(SOC_BINDER)) {
            runCatching {
                soc = asInterface(SOC_BINDER, SOC_STUB_CLASS)
            }.onFailure {
                onDiagnostic("SOC version binder unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (source == null && HsaeAutosdk.binderPublished(SOURCE_BINDER)) {
            runCatching {
                source = asInterface(SOURCE_BINDER, SOURCE_STUB_CLASS)
            }.onFailure {
                onDiagnostic("Source binder unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (radio == null && HsaeAutosdk.binderPublished(RADIO_BINDER)) {
            runCatching {
                radio = asInterface(RADIO_BINDER, RADIO_STUB_CLASS)
            }.onFailure {
                onDiagnostic("Radio binder unavailable: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        val summary = "Vehicle binders: vehicle=${vehicle != null} diagnose=${diagnose != null} " +
            "reverse=${reverse != null} air=${air != null} settings=${autoSettings != null} " +
            "soc=${soc != null} source=${source != null} radio=${radio != null}"
        if (summary != lastBinderSummary) {
            lastBinderSummary = summary
            onDiagnostic(summary)
        }
    }

    private fun asInterface(binderName: String, stubClassName: String): Any? {
        val binder = HsaeAutosdk.service(binderName) ?: return null
        val stubClass = classLoader.loadClass(stubClassName)
        return stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }

    override fun close() {
        closed = true
        val thread = pollThread
        pollHandler?.removeCallbacksAndMessages(null)
        pollHandler = null
        thread?.quitSafely()
        pollThread = null
        val localTcuClient: HsaeTcuClient?
        synchronized(updateLock) {
            getterCache.clear()
            receivedEvents.clear()
            loggedUnknownEvents.clear()
            loggedCallFailures.clear()
            lastBinderSummary = null
            loggedFirstPollSummary = false
            staticMetadataAttempts = 0
            retriedStaticOnDetail = false
            everPolledSpeed = false
            everPolledPark = false
            everPolledDoors = false
            everPolledTurnLight = false
            testBindersConfigured = false
            diagnose = null
            diagnoseGetSignals = null
            diagnoseGetNotes = null
            reverse = null
            reverseGetState = null
            reverseGetVehicleType = null
            reverseGetCameraType = null
            air = null
            autoSettings = null
            autoSettingsAllocMethod = null
            autoSettingsDayNightMethod = null
            autoSettingsPowerStateMethod = null
            autoSettingsBacklightMethod = null
            autoSettingsUbootMethod = null
            autoSettingsContrastMethod = null
            autoSettingsSystemVolumeMethod = null
            autoSettingsBtPhoneVolumeMethod = null
            autoSettingsSafetyLockMethod = null
            autoSettingsVrResourceMethod = null
            autoSettingsDeviceIdLaunchMethod = null
            autoSettingsDeviceIdExMethod = null
            source = null
            radio = null
            soc = null
            tcuPollerForTest = null
            localTcuClient = tcuClient
            tcuClient = null
        }
        localTcuClient?.close()
        val localVehicle = vehicle ?: return
        val localListener = listener
        if (localListener != null) {
            // unregisterListener exists on the facade; a failure here is harmless and ignored.
            runCatching {
                classLoader.loadClass(VEHICLE_CLASS)
                    .getMethod(
                        "unRegisterListener",
                        classLoader.loadClass("$VEHICLE_PACKAGE\$VehicleListener"),
                    )
                    .invoke(localVehicle, localListener)
            }
        }
        listener = null
        vehicle = null
    }

    private fun cacheGetters(facade: Any) {
        getterCache.clear()
        for (name in POLLED_GETTERS) {
            resolveAccessibleMethod(facade, name)?.let { method ->
                getterCache[name] = method
            }
        }
    }

    private fun reportCallFailure(binder: String, method: String, error: Throwable) {
        val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
        val key = "$binder.$method"
        val shouldLog = synchronized(updateLock) { loggedCallFailures.add(key) }
        if (shouldLog) {
            onDiagnostic("Vehicle binder call failed ($key): ${cause.javaClass.simpleName}: ${cause.message ?: "unknown"}")
        }
    }

    private fun invokeBinderGetter(binder: String, methodName: String, target: Any?, method: Method?): Any? {
        if (target == null || method == null) return null
        return try {
            method.invoke(target)
        } catch (error: Throwable) {
            reportCallFailure(binder, methodName, error)
            null
        }
    }

    private fun attemptEventRegistration(vehicleClass: Class<*>) {
        runCatching {
            val listenerClass = classLoader.loadClass("$VEHICLE_PACKAGE\$VehicleListener")
            listener = Proxy.newProxyInstance(classLoader, arrayOf(listenerClass)) { proxy, method, args ->
                if (method.declaringClass == Any::class.java) {
                    return@newProxyInstance HsaeAutosdk.handleProxyObjectMethod(
                        proxy,
                        method,
                        args,
                        "HsaeVehicleSignalsListener",
                    )
                }
                applyEvent(method.name, args)
                null
            }
            // The three-arg registerListener(listener, context, key) is the only live
            // overload; the one-arg overload is an empty stub in this build.
            val accepted = vehicleClass
                .getMethod("registerListener", listenerClass, Context::class.java, String::class.java)
                .invoke(vehicle, listener, context, "") as? Boolean ?: false
            eventCallbacksAccepted = accepted
            if (!accepted) {
                onDiagnostic("Vehicle events unavailable: vendor license key rejected (parseKey)")
            }
        }.onFailure { error ->
            val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
            onDiagnostic("Vehicle events unavailable: ${cause.message ?: cause.javaClass.simpleName}")
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            if (closed) return
            poll()
            pollHandler?.postDelayed(this, POLL_MILLIS)
        }
    }

    private fun poll() {
        if (closed) return
        if (!testBindersConfigured) {
            ensureBindersBound()
        }
        val facade = vehicle
        val diagProxy = diagnose
        val revObj = reverse
        val airObj = air
        val settingsObj = autoSettings
        val socObj = soc
        val sourceObj = source
        val radioObj = radio
        if (facade == null && diagProxy == null && revObj == null && airObj == null &&
            settingsObj == null && socObj == null && sourceObj == null && radioObj == null &&
            !detailPollingEnabled
        ) {
            return
        }

        val snapshotBefore: VehicleSignals
        val pollStartEventGen: Long
        val eventsBefore: Set<String>
        val detailEnabled = detailPollingEnabled
        val pollStaticMetadata: Boolean
        synchronized(updateLock) {
            if (closed) return
            snapshotBefore = latest
            pollStartEventGen = eventGeneration
            eventsBefore = receivedEvents.toSet()
            if (detailEnabled &&
                snapshotBefore.moduleVersions?.isComplete() != true &&
                !retriedStaticOnDetail
            ) {
                retriedStaticOnDetail = true
                if (staticMetadataAttempts >= STATIC_METADATA_MAX_ATTEMPTS) {
                    staticMetadataAttempts = STATIC_METADATA_MAX_ATTEMPTS - 1
                }
            }
            pollStaticMetadata = staticMetadataAttempts < STATIC_METADATA_MAX_ATTEMPTS
            if (pollStaticMetadata) {
                staticMetadataAttempts++
            }
        }

        val diagObj = invokeBinderGetter("Diagnose", "getVehicleSignals", diagProxy, diagnoseGetSignals)
        val diagNotesObj = if (detailEnabled) {
            invokeBinderGetter("Diagnose", "getVehicleNotes", diagProxy, diagnoseGetNotes)
        } else {
            null
        }
        if (facade == null && diagObj == null && revObj == null && airObj == null &&
            settingsObj == null && socObj == null && sourceObj == null && radioObj == null &&
            !detailEnabled
        ) {
            return
        }

        fun call(name: String): Any? {
            val target = facade ?: return null
            val method = getterCache[name] ?: resolveAccessibleMethod(target, name)
                ?.also { getterCache[name] = it } ?: return null
            return invokeBinderGetter("Vehicle", name, target, method)
        }
        val speed = call("getSpeed") as? Int
        val doors = (call("getDoorState") as? BooleanArray)?.toList()
        val seatbelts = (call("getSaftBelt") as? IntArray)?.toList()
        val rawTpmsArray = call("getTpmsStatus") as? IntArray
        val (tpms, tpmsAlerts) = parseTpmsStatus(rawTpmsArray)
        val turnLight = call("getTurnLight") as? Int
        val parkState = call("getParkState") as? Int
        val ignitionOn = call("getIgnState") as? Boolean
        val accOn = call("isAccOn") as? Boolean
        val rawKeyLeftCar = call("getKeyLeaveCarState") as? Boolean
        val safetyLockEnabled = call("isSafetyLockEnabled") as? Boolean
        val vehicleType = (call("getVehicleType") as? Int)?.takeIf { it >= 0 }
        val mcuType = (call("getProductTypeMcu") as? Int)?.takeIf { it >= 0 }
        val revState = invokeBinderGetter("Reverse", "getReverseState", revObj, reverseGetState) as? Boolean
        val revVehicleType = (invokeBinderGetter("Reverse", "getVehicleType", revObj, reverseGetVehicleType) as? Int)
            ?.takeIf { it >= 0 }
        val revCameraType = (invokeBinderGetter("Reverse", "getCameraType", revObj, reverseGetCameraType) as? Int)
            ?.takeIf { it >= 0 }
        val airState = if (detailEnabled) {
            parseAirConditionerState(airObj) { method, cause ->
                reportCallFailure("Air", method, cause)
            }
        } else {
            null
        }
        val dayNightMode = (invokeBinderGetter("AutoSettings", "getDayNightModeIndex", settingsObj, autoSettingsDayNightMethod) as? Int)
            ?.takeIf { it >= 0 }
        val powerOn = invokeBinderGetter("AutoSettings", "getPowerState", settingsObj, autoSettingsPowerStateMethod) as? Boolean
        val backlightBrightness = (invokeBinderGetter("AutoSettings", "getBackLightBrightness", settingsObj, autoSettingsBacklightMethod) as? Int)
            ?.takeIf { it >= 0 }
        val ubootFallback = if (pollStaticMetadata && snapshotBefore.moduleVersions?.uboot == null) {
            invokeBinderGetter("AutoSettings", "getUbootVersion", settingsObj, autoSettingsUbootMethod) as? String
        } else {
            null
        }
        val vrResource = if (pollStaticMetadata && snapshotBefore.moduleVersions?.vrResource == null) {
            invokeBinderGetter("AutoSettings", "getVRResourceVersion", settingsObj, autoSettingsVrResourceMethod) as? String
        } else {
            null
        }
        val deviceId = if (pollStaticMetadata && snapshotBefore.moduleVersions?.deviceId == null) {
            (invokeBinderGetter("AutoSettings", "getDeviceIdTolaunch", settingsObj, autoSettingsDeviceIdLaunchMethod) as? String)
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: settingsObj?.let { target ->
                    invokeAccessible<String>(
                        target,
                        autoSettingsDeviceIdExMethod,
                        "getDeviceIdEx(0)",
                        { m, cause -> reportCallFailure("AutoSettings", m, cause) },
                        0,
                    )
                }
        } else {
            null
        }
        val osBuild = if (pollStaticMetadata && snapshotBefore.moduleVersions?.osBuild == null) {
            readSystemProperty("ro.build.display.id")
                ?: if (!testBindersConfigured) android.os.Build.DISPLAY?.takeIf { it.isNotBlank() } else null
        } else {
            null
        }
        val audioSourceState = if (detailEnabled) {
            val contrast = invokeBinderGetter("AutoSettings", "getContrast", settingsObj, autoSettingsContrastMethod) as? Int
            val mediaVol = settingsObj?.let { target ->
                invokeAccessible<Int>(
                    target,
                    autoSettingsSystemVolumeMethod,
                    "getSystemVolume($AUDIO_PARAM_MEDIA_TYPE)",
                    { m, cause -> reportCallFailure("AutoSettings", m, cause) },
                    AUDIO_PARAM_MEDIA_TYPE,
                )
            }
            val ringVol = settingsObj?.let { target ->
                invokeAccessible<Int>(
                    target,
                    autoSettingsSystemVolumeMethod,
                    "getSystemVolume($AUDIO_PARAM_ANDROID_RINGTONE_TYPE)",
                    { m, cause -> reportCallFailure("AutoSettings", m, cause) },
                    AUDIO_PARAM_ANDROID_RINGTONE_TYPE,
                )
            }
            val naviVol = settingsObj?.let { target ->
                invokeAccessible<Int>(
                    target,
                    autoSettingsSystemVolumeMethod,
                    "getSystemVolume($AUDIO_PARAM_NAVI_TYPE)",
                    { m, cause -> reportCallFailure("AutoSettings", m, cause) },
                    AUDIO_PARAM_NAVI_TYPE,
                )
            }
            val btVol = invokeBinderGetter("AutoSettings", "getBtPhoneVolume", settingsObj, autoSettingsBtPhoneVolumeMethod) as? Int
            val settingsSafetyLock = invokeBinderGetter("AutoSettings", "getSafeyLockValue", settingsObj, autoSettingsSafetyLockMethod) as? Boolean
            parseVehicleAudioSourceState(
                sourceBinder = sourceObj,
                radioBinder = radioObj,
                socBinder = socObj,
                contrast = contrast,
                mediaVolume = mediaVol,
                ringtoneVolume = ringVol,
                naviVolume = naviVol,
                btPhoneVolume = btVol,
                settingsSafetyLock = settingsSafetyLock,
                onFailure = { binder, method, cause -> reportCallFailure(binder, method, cause) },
            )
        } else {
            null
        }
        val headUnitTelemetry = if (detailEnabled) {
            headUnitReader.read().takeUnless { it.isEmpty() }
        } else {
            null
        }
        val tcuTelemetry = if (detailEnabled) {
            tcuPollerForTest?.invoke() ?: if (!testBindersConfigured) {
                val client = synchronized(updateLock) {
                    if (closed) null
                    else tcuClient ?: HsaeTcuClient(
                        context = context,
                        elapsedRealtimeMillis = elapsedRealtimeMillis,
                        onDiagnostic = onDiagnostic,
                    ).also { tcuClient = it }
                }
                client?.read()
            } else {
                null
            }
        } else {
            null
        }
        val propEqPin = decodeEqPin(readSystemProperty("persist.hsae.eq.pin"))
        val propProductType = readSystemProperty("persist.hsae.product.type")?.toIntOrNull()?.takeIf { it >= 0 }
        val propProductModel = readSystemProperty("persist.hsae.product.model")

        fun buildReconciled(
            base: VehicleSignals,
            eventAdvanced: Boolean,
            eventsSnapshot: Set<String>,
        ): VehicleSignals {
            val hasLiveTpmsEvent = "onTpmsInfoResponse" in eventsSnapshot || eventAdvanced
            val polledTpms: List<Int>?
            val polledTpmsAlerts: List<Int>?
            when {
                hasLiveTpmsEvent -> {
                    polledTpms = base.tpms
                    polledTpmsAlerts = base.tpmsAlerts
                }
                rawTpmsArray != null -> {
                    polledTpms = tpms
                    polledTpmsAlerts = tpmsAlerts
                }
                diagObj != null -> {
                    polledTpms = null
                    polledTpmsAlerts = null
                }
                else -> {
                    polledTpms = base.tpms
                    polledTpmsAlerts = base.tpmsAlerts
                }
            }
            val polledKeyLeftCar = when {
                "keyLeaveCarRemind" in eventsSnapshot || eventAdvanced -> base.keyLeftCar
                rawKeyLeftCar != null -> rawKeyLeftCar.takeIf { it }
                else -> base.keyLeftCar
            }
            val polledSpeed = when {
                eventAdvanced || "onVehicleSpeedInfoResponse" in eventsSnapshot -> base.speedKmh
                speed != null -> speed
                facade != null && everPolledSpeed && diagObj == null -> null
                else -> base.speedKmh
            }
            val polledPark = when {
                eventAdvanced || "onParkingResponse" in eventsSnapshot -> base.parkState
                parkState != null -> parkState
                facade != null && everPolledPark && diagObj == null -> null
                else -> base.parkState
            }
            val polledDoors = when {
                eventAdvanced || "onDoorResponse" in eventsSnapshot -> base.doors
                doors != null -> doors
                facade != null && everPolledDoors && diagObj == null -> null
                else -> base.doors
            }
            val polledTurnLight = when {
                eventAdvanced || "onTurnSignalsInfoResponse" in eventsSnapshot -> base.turnLight
                turnLight != null -> turnLight
                facade != null && everPolledTurnLight && diagObj == null -> null
                else -> base.turnLight
            }
            val withVehicle = base.copy(
                speedKmh = polledSpeed,
                doors = polledDoors,
                seatbelts = seatbelts ?: base.seatbelts,
                tpms = polledTpms,
                tpmsAlerts = polledTpmsAlerts,
                turnLight = polledTurnLight,
                parkState = polledPark,
                ignitionOn = ignitionOn ?: base.ignitionOn,
                accOn = accOn ?: base.accOn,
                keyLeftCar = polledKeyLeftCar,
                safetyLockEnabled = safetyLockEnabled ?: base.safetyLockEnabled,
                vehicleType = vehicleType ?: base.vehicleType,
                mcuType = mcuType ?: base.mcuType,
                eventCallbacksAccepted = eventCallbacksAccepted || base.eventCallbacksAccepted,
            )
            val withReverse = mergeReverseValues(withVehicle, revState, revVehicleType, revCameraType)
            return if (diagObj != null) {
                reconcileDiagnoseWithVehicle(withReverse, diagObj, eventsSnapshot) { method, cause ->
                    reportCallFailure("Diagnose", method, cause)
                }
            } else {
                withReverse
            }
        }

        // Run Binder IPC for hardware config, ECU versions, and V-CAN parsing outside updateLock.
        val preReconciled = buildReconciled(snapshotBefore, eventAdvanced = false, eventsSnapshot = eventsBefore)
        val preEffectiveMcuType = preReconciled.mcuType
        val preEffectiveBspType = preReconciled.bspType ?: propProductType
        val allocProductType = preEffectiveBspType ?: preEffectiveMcuType
        val hwConfig = if (pollStaticMetadata && settingsObj != null && allocProductType != null) {
            resolveHardwareConfig(settingsObj, allocProductType) ?: snapshotBefore.hardwareConfig
        } else {
            snapshotBefore.hardwareConfig
        }
        val moduleVersions = if (!pollStaticMetadata || snapshotBefore.moduleVersions?.isComplete() == true) {
            snapshotBefore.moduleVersions
        } else {
            val freshVersions = parseVehicleModuleVersions(
                socBinder = socObj,
                ubootFallback = ubootFallback,
                vrResource = vrResource,
                deviceId = deviceId,
                osBuild = osBuild,
                onFailure = { method, cause -> reportCallFailure("Soc", method, cause) },
            )
            mergeModuleVersions(snapshotBefore.moduleVersions, freshVersions)
        }
        val parsedVcanNodes = if (detailEnabled) {
            parseVcanNodes(
                rawNotes = diagNotesObj,
                ignitionOn = preReconciled.ignitionOn,
                onFailure = { method, cause -> reportCallFailure("VehicleNotes", method, cause) },
            )
        } else {
            null
        }
        val polledAtMs = elapsedRealtimeMillis()

        synchronized(updateLock) {
            if (closed) return
            if (speed != null) everPolledSpeed = true
            if (parkState != null) everPolledPark = true
            if (doors != null) everPolledDoors = true
            if (turnLight != null) everPolledTurnLight = true

            val eventAdvanced = eventGeneration != pollStartEventGen
            val eventsSnapshot = receivedEvents.toSet()
            val reconciled = if (eventAdvanced) {
                buildReconciled(latest, eventAdvanced = true, eventsSnapshot = eventsSnapshot)
            } else {
                preReconciled
            }
            val effectiveMcuType = reconciled.mcuType
            val effectiveBspType = reconciled.bspType ?: propProductType
            val vcanNodes = when {
                !detailEnabled && reconciled.ignitionOn == false && reconciled.vcanNodes != null ->
                    VcanNodesState.inactiveAllUnknown()
                !detailEnabled -> reconciled.vcanNodes
                parsedVcanNodes != null -> parsedVcanNodes
                reconciled.ignitionOn == false && reconciled.vcanNodes != null -> VcanNodesState.inactiveAllUnknown()
                else -> reconciled.vcanNodes
            }

            val next = reconciled.copy(
                mcuType = effectiveMcuType,
                bspType = effectiveBspType,
                eqPin = reconciled.eqPin ?: propEqPin,
                productModel = propProductModel ?: reconciled.productModel,
                airConditioner = airState ?: reconciled.airConditioner,
                vcanNodes = vcanNodes,
                hardwareConfig = hwConfig ?: reconciled.hardwareConfig,
                moduleVersions = moduleVersions ?: reconciled.moduleVersions,
                dayNightMode = dayNightMode ?: reconciled.dayNightMode,
                powerOn = powerOn ?: reconciled.powerOn,
                backlightBrightness = backlightBrightness ?: reconciled.backlightBrightness,
                audioSourceState = if (detailEnabled) audioSourceState else reconciled.audioSourceState,
                headUnitTelemetry = if (detailEnabled) headUnitTelemetry else reconciled.headUnitTelemetry,
                tcuTelemetry = if (detailEnabled) tcuTelemetry else reconciled.tcuTelemetry,
                updatedAtElapsedMs = polledAtMs,
            )
            if (!loggedFirstPollSummary) {
                loggedFirstPollSummary = true
                onDiagnostic(
                    "Vehicle poll summary: speed=${next.speedKmh} mcu=${next.mcuType} bsp=${next.bspType} " +
                        "acc=${next.accOn} ign=${next.ignitionOn} power=${next.powerOn} " +
                        "pkb=${next.handbrakeState} cam=${next.cameraType} eq=${next.eqPin} " +
                        "backlight=${next.backlightBrightness} air=${next.airConditioner?.connected} " +
                        "vcan=${next.vcanNodes?.busActive} versions=${next.moduleVersions != null}",
                )
            }
            publishIfChangedLocked(next)
        }
    }

    private fun bindAutoSettingsMethods(proxy: Any?) {
        autoSettings = proxy
        autoSettingsAllocMethod = proxy?.let { p ->
            resolveAccessibleMethod(p, "getVehicleAllocationEx", Int::class.javaPrimitiveType!!)
                ?: resolveAccessibleMethod(p, "getVehicleAllocation", Int::class.javaPrimitiveType!!)
        }
        autoSettingsDayNightMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getDayNightModeIndex") }
        autoSettingsPowerStateMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getPowerState") }
        autoSettingsBacklightMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getBackLightBrightness") }
        autoSettingsUbootMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getUbootVersion") }
        autoSettingsContrastMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getContrast") }
        autoSettingsSystemVolumeMethod = proxy?.let { p ->
            resolveAccessibleMethod(p, "getSystemVolume", Int::class.javaPrimitiveType!!)
        }
        autoSettingsBtPhoneVolumeMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getBtPhoneVolume") }
        autoSettingsSafetyLockMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getSafeyLockValue") }
        autoSettingsVrResourceMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getVRResourceVersion") }
        autoSettingsDeviceIdLaunchMethod = proxy?.let { p -> resolveAccessibleMethod(p, "getDeviceIdTolaunch") }
        autoSettingsDeviceIdExMethod = proxy?.let { p ->
            resolveAccessibleMethod(p, "getDeviceIdEx", Int::class.javaPrimitiveType!!)
        }
    }

    private fun resolveHardwareConfig(settingsObj: Any?, productType: Int?): VehicleHardwareConfig? {
        if (productType == null || productType < 0) return null
        val method = autoSettingsAllocMethod ?: return null
        val target = settingsObj ?: return null
        val raw = try {
            method.invoke(target, productType)
        } catch (error: Throwable) {
            reportCallFailure("AutoSettings", method.name, error)
            return null
        } ?: return null
        return parseVehicleHardwareConfig(raw) { m, cause ->
            reportCallFailure("HardwareConfig", m, cause)
        }
    }

    /** Maps vendor event callbacks onto the snapshot; unknown callbacks are logged once for diagnosis. */
    internal fun applyEvent(name: String, args: Array<Any?>?) {
        if (closed) return
        val a = args ?: return
        fun i(index: Int) = a.getOrNull(index) as? Int
        fun f(index: Int) = a.getOrNull(index) as? Float
        fun l(index: Int) = a.getOrNull(index) as? Long
        fun z(index: Int) = a.getOrNull(index) as? Boolean
        synchronized(updateLock) {
            eventGeneration++
            var handled = true
            val next = when (name) {
                "onVehicleSpeedInfoResponse" -> latest.copy(speedKmh = i(0) ?: latest.speedKmh)
                "onEngineRotatingSpeedResponse" -> latest.copy(engineRpm = f(0) ?: latest.engineRpm)
                "onVehicleGearInfoResponse" -> latest.copy(gear = i(0) ?: latest.gear)
                "onTotalMileageResponse" -> latest.copy(totalMileageKm = l(0) ?: latest.totalMileageKm)
                "onVehicleMileageInfoResponse" -> latest.copy(remainingRangeKm = f(0) ?: latest.remainingRangeKm)
                "onAverageFuelConsumptionResponse" -> latest.copy(averageFuel = f(0) ?: latest.averageFuel)
                "onRemainingOil" -> latest.copy(
                    remainingOil = a.mapNotNull { it as? Int }.takeIf { it.size == 4 }
                        ?: latest.remainingOil,
                )
                "onBatteryPowerResponse" -> latest.copy(batteryPercent = i(0) ?: latest.batteryPercent)
                "onParkingResponse" -> {
                    val value = i(0)
                    if (value != null) latest.copy(handbrakeState = value, parkState = value) else latest
                }
                "onIllStateResponse" -> latest.copy(
                    lights = a.mapNotNull { it as? Boolean }.takeIf { it.size == 4 }
                        ?: latest.lights,
                )
                "onTpmsInfoResponse" -> {
                    val rawVal = i(0)
                    val wheel = i(1)
                    val alarm = i(2)
                    if (rawVal != null && wheel != null && wheel in 0..3 && alarm != null) {
                        val nextVals = if (rawVal > 0 || latest.tpms != null) {
                            MutableList(4) { latest.tpms?.getOrNull(it) ?: 0 }.apply { this[wheel] = rawVal }
                        } else {
                            latest.tpms
                        }
                        val nextAlerts = MutableList(4) { latest.tpmsAlerts?.getOrNull(it) ?: -1 }.apply { this[wheel] = alarm }
                        latest.copy(tpms = nextVals, tpmsAlerts = nextAlerts)
                    } else {
                        latest
                    }
                }
                "onSafetyBeltResponse" -> latest.copy(
                    seatbelts = a.mapNotNull { it as? Int }.takeIf { it.size == 2 }
                        ?: latest.seatbelts,
                )
                "onTurnSignalsInfoResponse" -> latest.copy(turnLight = i(0) ?: latest.turnLight)
                "onWiperStateResponse" -> latest.copy(wiperState = i(0) ?: latest.wiperState)
                "onSteeringWheelAngleResponse" -> latest.copy(steeringAngle = i(0) ?: latest.steeringAngle)
                "onStreeringWheelReationSpeed" -> latest.copy(steeringSpeed = i(0) ?: latest.steeringSpeed)
                "onThrottleEffortsResponse" -> latest.copy(throttleEffort = i(0) ?: latest.throttleEffort)
                "onBrakeForceResponse" -> latest.copy(brakeForce = i(0) ?: latest.brakeForce)
                "onVehicleSpeedPulseInfoResponse" -> latest.copy(speedPulse = i(0) ?: latest.speedPulse)
                "onDoorResponse" -> latest.copy(
                    doors = a.mapNotNull { it as? Boolean }.takeIf { it.size == 5 }
                        ?: latest.doors,
                )
                "onIgnResponse" -> latest.copy(ignitionOn = z(0) ?: latest.ignitionOn)
                "onAccStateResponse" -> latest.copy(accOn = z(0) ?: latest.accOn)
                "keyLeaveCarRemind" -> latest.copy(keyLeftCar = z(0) ?: latest.keyLeftCar)
                "onABSFaultResponse" -> latest.copy(absState = i(0) ?: latest.absState)
                "onEPSDetectionResponse" -> latest.copy(epsState = i(0) ?: latest.epsState)
                "onVDCDetectionResponse" -> latest.copy(vdcState = i(0) ?: latest.vdcState)
                "onLaneWarningSensorInfoResponse" -> latest.copy(laneWarningState = i(0) ?: latest.laneWarningState)
                "onHydraulicOilDetectedResponse" -> latest.copy(hydraulicOilState = i(0) ?: latest.hydraulicOilState)
                "onDetectedEngineResponse" -> latest.copy(detectedEngineState = i(0) ?: latest.detectedEngineState)
                else -> {
                    handled = false
                    if (loggedUnknownEvents.add(name)) {
                        onDiagnostic("Vehicle unknown callback ignored: $name")
                    }
                    latest
                }
            }
            if (handled) {
                receivedEvents.add(name)
            }
            publishIfChangedLocked(next.copy(updatedAtElapsedMs = elapsedRealtimeMillis()))
        }
    }

    private fun publishIfChangedLocked(next: VehicleSignals) {
        latest = next
        val prevSemantic = lastEmittedSnapshot?.copy(
            tcuTelemetry = lastEmittedSnapshot?.tcuTelemetry?.copy(updatedAtElapsedMs = 0L),
            updatedAtElapsedMs = 0L,
        )
        val nextSemantic = next.copy(
            tcuTelemetry = next.tcuTelemetry?.copy(updatedAtElapsedMs = 0L),
            updatedAtElapsedMs = 0L,
        )
        if (!hasPublishedInitial || nextSemantic != prevSemantic) {
            hasPublishedInitial = true
            lastEmittedSnapshot = next
            onUpdate(next)
        }
    }

    internal fun snapshotForTest(): VehicleSignals = latest

    internal fun configureBindersForTest(
        vehicle: Any? = null,
        diagnose: Any? = null,
        reverse: Any? = null,
        air: Any? = null,
        autoSettings: Any? = null,
        soc: Any? = null,
        source: Any? = null,
        radio: Any? = null,
        headUnitReader: Ntda3HeadUnitTelemetryReader? = null,
        tcuPoller: (() -> TcuTelemetry?)? = null,
    ) {
        synchronized(updateLock) {
            testBindersConfigured = true
            staticMetadataAttempts = 0
            retriedStaticOnDetail = false
            everPolledSpeed = false
            everPolledPark = false
            everPolledDoors = false
            everPolledTurnLight = false
            this.vehicle = vehicle
            getterCache.clear()
            if (vehicle != null) {
                cacheGetters(vehicle)
            }
            this.diagnose = diagnose
            this.diagnoseGetSignals = diagnose?.let { resolveAccessibleMethod(it, "getVehicleSignals") }
            this.diagnoseGetNotes = diagnose?.let { resolveAccessibleMethod(it, "getVehicleNotes") }
            this.reverse = reverse
            this.reverseGetState = reverse?.let { resolveAccessibleMethod(it, "getReverseState") }
            this.reverseGetVehicleType = reverse?.let { resolveAccessibleMethod(it, "getVehicleType") }
            this.reverseGetCameraType = reverse?.let { resolveAccessibleMethod(it, "getCameraType") }
            this.air = air
            bindAutoSettingsMethods(autoSettings)
            this.soc = soc
            this.source = source
            this.radio = radio
            if (headUnitReader != null) {
                this.headUnitReader = headUnitReader
            }
            this.tcuPollerForTest = tcuPoller
        }
    }

    internal fun pollOnceForTest(): VehicleSignals {
        poll()
        return latest
    }

    private fun unavailable(reason: String): Boolean {
        onDiagnostic("Vehicle data unavailable: $reason")
        return false
    }

    private fun readSystemProperty(key: String): String? {
        systemPropertyReaderForTest?.let { reader ->
            return reader(key)?.trim()?.takeIf { it.isNotEmpty() }
        }
        return runCatching {
            val spClass = Class.forName("android.os.SystemProperties")
            (spClass.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String)
                ?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private companion object {
        const val VEHICLE_BINDER = "com.hsae.auto.IBINDER_VEHICLE"
        const val VEHICLE_PACKAGE = "com.hsae.autosdk.vehicle.Vehicle"
        const val VEHICLE_CLASS = "com.hsae.autosdk.vehicle.Vehicle"
        const val DIAGNOSE_BINDER = "com.hsae.auto.IBINDER_DIAGNOSE"
        const val DIAGNOSE_STUB_CLASS = "com.hsae.autosdk.diagnose.IDiagnose\$Stub"
        const val REVERSE_BINDER = "com.hsae.auto.IBINDER_REVERSE"
        const val REVERSE_CLASS = "com.hsae.autosdk.reverse.Reverse"
        const val AIR_BINDER = "com.hsae.auto.IBINDER_AIR"
        const val AIR_STUB_CLASS = "com.hsae.autosdk.air.IAir\$Stub"
        const val SETTINGS_BINDER = "com.hsae.auto.IBINDER_SETTINGS"
        const val SETTINGS_STUB_CLASS = "com.hsae.autosdk.settings.IAutoSettings\$Stub"
        const val SOC_BINDER = "com.hsae.auto.IBINDER_SOC"
        const val SOC_STUB_CLASS = "com.hsae.autosdk.os.ISoc\$Stub"
        const val SOURCE_BINDER = "com.hsae.auto.IBINDER_SOURCE"
        const val SOURCE_STUB_CLASS = "com.hsae.autosdk.source.ISource\$Stub"
        const val RADIO_BINDER = "com.hsae.auto.IBINDER_RADIO"
        const val RADIO_STUB_CLASS = "com.hsae.autosdk.radio.IRadio\$Stub"
        const val POLL_MILLIS = 2_000L
        const val STATIC_METADATA_MAX_ATTEMPTS = 3
        val POLLED_GETTERS = listOf(
            "getSpeed",
            "getDoorState",
            "getSaftBelt",
            "getTpmsStatus",
            "getTurnLight",
            "getParkState",
            "getIgnState",
            "isAccOn",
            "getKeyLeaveCarState",
            "isSafetyLockEnabled",
            "getVehicleType",
            "getProductTypeMcu",
        )
    }
}

/**
 * Parses [com.hsae.core.vehicle.VehicleManager.getTpmsStatus]: P350 allocates an initialized
 * `int[4][2]` flattened to `int[8]` (`[value, alarm]` per wheel FL/FR/RL/RR). An all-zero `int[8]`
 * indicates unpopulated Java array defaults rather than live TPMS telemetry, so both outputs stay
 * `null` (letting [mergeDiagnoseVehicleSignals] supply sentinel-gated `0` alarms when MCU reports).
 */
internal fun parseTpmsStatus(raw: IntArray?): Pair<List<Int>?, List<Int>?> {
    if (raw == null || raw.isEmpty()) return null to null
    if (raw.size == 8) {
        val values = List(4) { raw[it * 2] }
        val alarms = List(4) { raw[it * 2 + 1] }
        if (values.all { it == 0 } && alarms.all { it == 0 }) return null to null
        return values.takeIf { it.any { v -> v != 0 } } to alarms
    }
    if (raw.size == 4) return raw.toList() to null
    return null to null
}

/**
 * Merges un-gated [com.hsae.autosdk.diagnose.VehicleSignals] into [base].
 * Delegates to [reconcileDiagnoseWithVehicle] so door polarity (`0 = open, 1 = closed`) and
 * sentinel handling stay in one place.
 */
internal fun mergeDiagnoseVehicleSignals(base: VehicleSignals, diag: Any): VehicleSignals =
    reconcileDiagnoseWithVehicle(base, diag)

internal fun mergeReverseValues(
    base: VehicleSignals,
    reverseState: Boolean?,
    vehicleType: Int?,
    cameraType: Int? = null,
): VehicleSignals = base.copy(
    reverseBinderState = reverseState ?: base.reverseBinderState,
    vehicleType = base.vehicleType ?: vehicleType?.takeIf { it >= 0 },
    cameraType = base.cameraType ?: cameraType?.takeIf { it >= 0 }?.let { decodeCameraType(it.toString()) },
)

/** Merges un-gated [com.hsae.autosdk.reverse.Reverse] (`IBINDER_REVERSE`) state into [base]. */
internal fun mergeReverseVehicleSignals(base: VehicleSignals, reverseProxy: Any): VehicleSignals {
    val active = invokeAccessible<Boolean>(
        reverseProxy,
        resolveAccessibleMethod(reverseProxy, "getReverseState"),
        "getReverseState",
    )
    val vType = invokeAccessible<Int>(
        reverseProxy,
        resolveAccessibleMethod(reverseProxy, "getVehicleType"),
        "getVehicleType",
    )
    val camType = invokeAccessible<Int>(
        reverseProxy,
        resolveAccessibleMethod(reverseProxy, "getCameraType"),
        "getCameraType",
    )
    return mergeReverseValues(base, active, vType, camType)
}
