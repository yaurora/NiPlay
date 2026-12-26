package com.shilapi.niplay.ntda3

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * Resolves [name] with [parameterTypes] from the nearest `public` interface implemented by
 * [target] first (so ART/JVM strict access checks never reject calls on package-private AIDL
 * `$Stub$Proxy` classes), falling back to [target]'s own class with `isAccessible = true` for
 * package-private test fakes.
 */
internal fun resolveAccessibleMethod(
    target: Any,
    name: String,
    vararg parameterTypes: Class<*>,
): Method? {
    fun findOnInterfaces(type: Class<*>?): Method? {
        if (type == null) return null
        for (iface in type.interfaces) {
            if (Modifier.isPublic(iface.modifiers)) {
                val method = runCatching { iface.getMethod(name, *parameterTypes) }.getOrNull()
                if (method != null) return method
            }
            findOnInterfaces(iface)?.let { return it }
        }
        return findOnInterfaces(type.superclass)
    }

    findOnInterfaces(target.javaClass)?.let { return it }

    val fallback = runCatching { target.javaClass.getMethod(name, *parameterTypes) }.getOrNull()
        ?: return null
    if (!Modifier.isPublic(fallback.declaringClass.modifiers) || !Modifier.isPublic(fallback.modifiers)) {
        runCatching { fallback.isAccessible = true }
    }
    return fallback
}

internal inline fun <reified T> invokeAccessible(
    target: Any,
    method: Method?,
    methodLabel: String,
    noinline onFailure: ((String, Throwable) -> Unit)? = null,
    vararg args: Any?,
): T? {
    if (method == null) return null
    return try {
        method.invoke(target, *args) as? T
    } catch (error: Throwable) {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        onFailure?.invoke(methodLabel, cause)
        null
    }
}

/**
 * Un-gated HSAE `IBINDER_AIR` (`IAir`) climate snapshot.
 *
 * `panelType`: `1` = Electric (manual discrete levels), `2` = AUTO (half-degree Celsius units).
 * Temperature raw values: `0` when inactive; for `AUTO`, `raw / 2.0` °C.
 */
data class AirConditionerState(
    val connected: Boolean,
    val panelType: Int? = null,
    val acOn: Boolean? = null,
    val autoMode: Boolean? = null,
    val dualZone: Boolean? = null,
    val leftTempRaw: Int? = null,
    val rightTempRaw: Int? = null,
    val windSpeed: Int? = null,
    val windMode: Int? = null,
    val internalRecycle: Boolean? = null,
    val outerCirculation: Boolean? = null,
    val frontDefrost: Boolean? = null,
    val rearDefrost: Boolean? = null,
    val maxAc: Boolean? = null,
    val amplifierOn: Boolean? = null,
)

/**
 * Un-gated HSAE `IDiagnose.getVehicleNotes()` 11-node V-CAN ECU status snapshot.
 *
 * Node states (`VcanDiagnoseContainer`): `1` = online/normal, `0` = fault/unpopulated,
 * `2` or `-1` = not configured / N/A. `VehicleNotes.<init>` sets `atcvt/tpms/vcm/avm = 2`
 * and the remaining 7 nodes to `0`; [busActive] separates live V-CAN traffic from inert defaults.
 */
data class VcanNodesState(
    val ecm: Int,
    val absVdc: Int,
    val meter: Int,
    val bcm: Int,
    val atcvt: Int,
    val eps: Int,
    val usm: Int,
    val strg: Int,
    val tpms: Int,
    val vcm: Int,
    val avm: Int,
    val busActive: Boolean = false,
) {
    fun entries(): List<Pair<String, Int>> = listOf(
        "ECM" to ecm,
        "ABS/VDC" to absVdc,
        "Meter" to meter,
        "BCM" to bcm,
        "AT/CVT" to atcvt,
        "EPS" to eps,
        "USM" to usm,
        "STRG" to strg,
        "TPMS" to tpms,
        "VCM" to vcm,
        "AVM" to avm,
    )

    fun onlineCount(): Int = if (busActive) entries().count { it.second == 1 } else 0

    fun faultCount(): Int = if (busActive) entries().count { it.second == 0 } else 0

    companion object {
        internal fun inactiveAllUnknown(): VcanNodesState = VcanNodesState(
            ecm = -1,
            absVdc = -1,
            meter = -1,
            bcm = -1,
            atcvt = -1,
            eps = -1,
            usm = -1,
            strg = -1,
            tpms = -1,
            vcm = -1,
            avm = -1,
            busActive = false,
        )
    }
}

/**
 * Un-gated HSAE `IAutoSettings.getVehicleAllocationEx(productType)` (`VehicleConfiguration`).
 */
data class VehicleHardwareConfig(
    val hasBose: Boolean,
    val speakerCount: Int,
    val hasAvm: Boolean,
    val hasRvm: Boolean,
    val usbPortCount: Int,
    val hasMcan: Boolean,
)

/**
 * Un-gated HSAE `IBINDER_SOURCE` (`ISource`), `IBINDER_RADIO` (`IRadio`), `ISoc` USB state, and
 * `IAutoSettings` display/volume/safety snapshot.
 */
data class VehicleAudioSourceState(
    val currentSource: Int? = null,
    val prevSource: Int? = null,
    val audioCard: Int? = null,
    val soundCardType: Int? = null,
    val audioFocus: Int? = null,
    val radioBand: Int? = null,
    val radioOpen: Boolean? = null,
    val usbDeviceType: Int? = null,
    val udiskMounted: Boolean? = null,
    val contrast: Int? = null,
    val mediaVolume: Int? = null,
    val ringtoneVolume: Int? = null,
    val naviVolume: Int? = null,
    val btPhoneVolume: Int? = null,
    val settingsSafetyLock: Boolean? = null,
) {
    fun isEmpty(): Boolean =
        currentSource == null && prevSource == null && audioCard == null &&
            soundCardType == null && audioFocus == null && radioBand == null &&
            radioOpen == null && usbDeviceType == null && udiskMounted == null &&
            contrast == null && mediaVolume == null && ringtoneVolume == null &&
            naviVolume == null && btPhoneVolume == null && settingsSafetyLock == null
}

/**
 * Un-gated `ISoc.getVersion(ordinal)` firmware version snapshot (`SocConst$VersionName` ordinals)
 * plus optional static unit identity strings (`IAutoSettings`, `IAnwPhoneLink`, OS build).
 */
data class VehicleModuleVersions(
    val mcu: String? = null,
    val can: String? = null,
    val bcmSw: String? = null,
    val avmSw: String? = null,
    val instrumentSw: String? = null,
    val ampSw: String? = null,
    val cpuSw: String? = null,
    val cpuHw: String? = null,
    val uboot: String? = null,
    val bt: String? = null,
    val hmiSw: String? = null,
    val cpld: String? = null,
    val productSequence: String? = null,
    val vr: String? = null,
    val hmiHw: String? = null,
    val flash: String? = null,
    val ampHw: String? = null,
    val bcmHw: String? = null,
    val mcuLog: String? = null,
    val avmHw: String? = null,
    val avmVin: String? = null,
    val instrumentHw: String? = null,
    val vrResource: String? = null,
    val btSdk: String? = null,
    val deviceId: String? = null,
    val osBuild: String? = null,
) {
    fun isEmpty(): Boolean =
        mcu == null && can == null && bcmSw == null &&
            avmSw == null && instrumentSw == null && ampSw == null &&
            cpuSw == null && cpuHw == null && uboot == null &&
            bt == null && hmiSw == null && cpld == null &&
            productSequence == null && vr == null && hmiHw == null &&
            flash == null && ampHw == null && bcmHw == null &&
            mcuLog == null && avmHw == null && avmVin == null &&
            instrumentHw == null && vrResource == null && btSdk == null &&
            deviceId == null && osBuild == null

    /** True once the 11 core `ISoc` module versions are all populated. */
    fun isComplete(): Boolean =
        mcu != null && can != null && bcmSw != null &&
            avmSw != null && instrumentSw != null && ampSw != null &&
            cpuSw != null && cpuHw != null && uboot != null &&
            bt != null && hmiSw != null
}

internal fun mergeModuleVersions(
    previous: VehicleModuleVersions?,
    fresh: VehicleModuleVersions?,
): VehicleModuleVersions? {
    if (previous == null) return fresh?.takeUnless { it.isEmpty() }
    if (fresh == null) return previous.takeUnless { it.isEmpty() }
    return VehicleModuleVersions(
        mcu = fresh.mcu ?: previous.mcu,
        can = fresh.can ?: previous.can,
        bcmSw = fresh.bcmSw ?: previous.bcmSw,
        avmSw = fresh.avmSw ?: previous.avmSw,
        instrumentSw = fresh.instrumentSw ?: previous.instrumentSw,
        ampSw = fresh.ampSw ?: previous.ampSw,
        cpuSw = fresh.cpuSw ?: previous.cpuSw,
        cpuHw = fresh.cpuHw ?: previous.cpuHw,
        uboot = fresh.uboot ?: previous.uboot,
        bt = fresh.bt ?: previous.bt,
        hmiSw = fresh.hmiSw ?: previous.hmiSw,
        cpld = fresh.cpld ?: previous.cpld,
        productSequence = fresh.productSequence ?: previous.productSequence,
        vr = fresh.vr ?: previous.vr,
        hmiHw = fresh.hmiHw ?: previous.hmiHw,
        flash = fresh.flash ?: previous.flash,
        ampHw = fresh.ampHw ?: previous.ampHw,
        bcmHw = fresh.bcmHw ?: previous.bcmHw,
        mcuLog = fresh.mcuLog ?: previous.mcuLog,
        avmHw = fresh.avmHw ?: previous.avmHw,
        avmVin = fresh.avmVin ?: previous.avmVin,
        instrumentHw = fresh.instrumentHw ?: previous.instrumentHw,
        vrResource = fresh.vrResource ?: previous.vrResource,
        btSdk = fresh.btSdk ?: previous.btSdk,
        deviceId = fresh.deviceId ?: previous.deviceId,
        osBuild = fresh.osBuild ?: previous.osBuild,
    ).takeUnless { it.isEmpty() }
}

private val PRODUCT_TYPE_NAMES = mapOf(
    1 to "P02F",
    2 to "P32S",
    3 to "L12F",
    4 to "B12L",
    5 to "L42P",
    6 to "L12M",
    7 to "P42M",
    8 to "L11K",
    9 to "P32RA",
    10 to "P32RB",
    11 to "L12FA",
    12 to "B12LA",
    13 to "P42MA",
)

/** Decodes `AutoSettingsConst$ProductType` (`1..13`), filtering negative sentinels to null. */
internal fun decodeProductType(code: Int?): String? {
    if (code == null || code < 0) return null
    val name = PRODUCT_TYPE_NAMES[code] ?: return code.toString()
    return "$name ($code)"
}

/** Decodes `VehicleConst$VehicleType` (`0 = D531_MC17`, `8 = D322`), filtering negative sentinels. */
internal fun decodeVehicleType(code: Int?): String? {
    if (code == null || code < 0) return null
    return when (code) {
        0 -> "D531 (0)"
        8 -> "D322 (8)"
        else -> code.toString()
    }
}

/**
 * Decodes `EQpin` per `DaDiagnose` `VegicleDiagnosePresenter` (`0c32b0..0c32e4`):
 * decimal string (e.g. `"3"`) converts to 4-bit zero-padded binary (`"0011"`).
 * Already 4-bit binary strings (e.g. `"1000"`) are preserved verbatim.
 */
internal fun decodeEqPin(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed == "-1") return null
    if (trimmed.length == 4 && trimmed.all { it == '0' || it == '1' }) return trimmed
    val num = trimmed.toIntOrNull()
    if (num != null) {
        if (num < 0) return null
        if (num in 0..15) return num.toString(2).padStart(4, '0')
    }
    return trimmed
}

/**
 * Decodes `ReverseManager.setReverseType` (`ReverseConst$ReverserType`):
 * `"0"` = `AVM`, `"1"` = `RVM`, `"-1"` = invalid/unknown (`null`).
 */
internal fun decodeCameraType(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (trimmed) {
        "-1" -> null
        "0" -> "AVM"
        "1" -> "RVM"
        else -> trimmed
    }
}

/**
 * Resolves `P32S` (`AutoSettingsManager.getVehicleAllocation(2)`) `hasRVM=true && hasAVM=false`
 * conflict against `ReverseManager.getReverseType()` default `"0"` (`AVM`) without altering
 * [decodeCameraType].
 */
internal fun resolveDisplayCameraType(
    rawCameraType: String?,
    hardwareConfig: VehicleHardwareConfig?,
): Pair<String?, Boolean> {
    val decoded = decodeCameraType(rawCameraType)
    val rvmOnlyDefaultAvmConflict = decoded == "AVM" &&
        hardwareConfig != null &&
        hardwareConfig.hasRvm &&
        !hardwareConfig.hasAvm
    return if (rvmOnlyDefaultAvmConflict) {
        "RVM" to true
    } else {
        decoded to false
    }
}

private val SOURCE_APP_NAMES = arrayOf(
    "EMPTY",
    "RADIO",
    "USB_MUSIC",
    "USB_VIDEO",
    "BT_MUSIC",
    "BT_PHONE",
    "IPOD_MUSIC",
    "SETTING",
    "CARLIFE_MUSIC",
    "CARPLAY_MUSIC",
    "AIR",
    "VOICE",
    "USER_BEHAVIOR",
    "REVERSE",
    "VOICE_REMINDER",
    "KUWO_MUSIC",
    "KAOLA_FM",
    "ONLINE_MUSIC",
    "V_CAN",
    "CARLIFE_VR",
    "CARLIFE_PHONE",
    "CARPLAY_SIRI",
    "CARPLAY_PHONE",
    "RADIO_DIAGNOSE",
    "AUDIO_DIAGNOSE",
    "ANDROID_BT",
    "NAVI",
    "LAUNCHER",
    "AUTO_CORE",
)

/** Decodes `SourceConst$App` ordinal (`0..28`) from P350 `autosdk.jar`. */
internal fun decodeSourceApp(code: Int?): String? {
    if (code == null || code < 0) return null
    return SOURCE_APP_NAMES.getOrNull(code) ?: code.toString()
}

/** Decodes `RadioConst$RadioBandType` (`1=AM1, 2=AM2, 3=FM1, 4=FM2, 5=FM3`). */
internal fun decodeRadioBand(code: Int?): String? = when (code) {
    1 -> "AM1"
    2 -> "AM2"
    3 -> "FM1"
    4 -> "FM2"
    5 -> "FM3"
    else -> null
}

/** Decodes `ISoc.getCurrentDevice()` (`0=UDISK, 1=CARPLAY, 2=IPOD, 3=CARLIFE, 4=UNKNOWN`). */
internal fun decodeUsbDeviceType(code: Int?): String? = when (code) {
    0 -> "UDISK"
    1 -> "CARPLAY"
    2 -> "IPOD"
    3 -> "CARLIFE"
    4 -> "UNKNOWN"
    else -> null
}

/**
 * Decodes `IAir` temperature: `AUTO` (`panelType != 1`) formats `raw / 2.0` °C;
 * `ELECTRIC` (`panelType == 1`) returns the integer level string; `<= 0` returns null.
 */
internal fun decodeAirTemperature(raw: Int?, panelType: Int?): String? {
    if (raw == null || raw <= 0) return null
    if (panelType == 1) return raw.toString()
    return String.format(Locale.US, "%.1f\u2103", raw / 2.0)
}

/**
 * Reconciles `IVehicle` polled getters against `IDiagnose.getVehicleSignals()`.
 *
 * P350 `VehicleManager.<init>` initializes Java array/primitive defaults (`mSpeed=0`,
 * `mDoorState=[false*5]`, `mSafetyBelt=[0,0]`, `mTurnLight=0`, `mParkState=0`, `acc=false`,
 * `mIgnState=false`), whereas `Diagnose.VehicleSignals` uses `-1` (`mProductTypeMcu=-2`) until
 * an actual MCU/CAN frame arrives. Also `VehicleManager.onDoorResponse` (`03f548..03f582`)
 * inverts booleans when writing `Diagnose`, so Diagnose `0` = open and `1` = closed.
 */
internal fun reconcileDiagnoseWithVehicle(
    current: VehicleSignals,
    rawDiag: Any?,
    liveEvents: Set<String> = emptySet(),
    onFailure: ((String, Throwable) -> Unit)? = null,
): VehicleSignals {
    if (rawDiag == null) return current

    fun diagInt(name: String): Int? = invokeAccessible<Int>(
        rawDiag,
        resolveAccessibleMethod(rawDiag, name),
        name,
        onFailure,
    )?.takeIf { it >= 0 }

    fun diagString(name: String): String? = invokeAccessible<String>(
        rawDiag,
        resolveAccessibleMethod(rawDiag, name),
        name,
        onFailure,
    )?.trim()?.takeIf { it.isNotEmpty() }

    val diagSpeed = diagInt("getSpeed")
    val diagDoorInts = listOf(
        diagInt("getFlDoor"),
        diagInt("getFrDoor"),
        diagInt("getRlDoor"),
        diagInt("getRrDoor"),
        diagInt("getBackDoor"),
    )
    val allDiagDoorsPresent = diagDoorInts.all { it != null }
    val allDiagDoorsMissing = diagDoorInts.all { it == null }
    val diagDecodedDoors = if (allDiagDoorsPresent) diagDoorInts.map { requireNotNull(it) == 0 } else null

    val diagMainBelt = diagInt("getMainSeatbelt")
    val diagSubBelt = diagInt("getSubSeatbelt")
    val diagBelts = if (diagMainBelt != null && diagSubBelt != null) listOf(diagMainBelt, diagSubBelt) else null

    val diagTpmsList = listOf(
        diagInt("getFlTpms"),
        diagInt("getFrTpms"),
        diagInt("getRlTpms"),
        diagInt("getRrTpms"),
    )
    val anyDiagTpmsPresent = diagTpmsList.any { it != null }

    val diagTurn = diagInt("getTurnLight")
    val diagPkb = diagInt("getPkb")
    val diagAcc = diagInt("getAcc")

    // On non-V-CAN vehicles (where Diagnose doors/belts/turn/tpms are all -1),
    // AutoCore never receives V-CAN IGN frames, so mIgnState remains Java-default false
    // even while driving at highway speeds; expose null instead of a false "Ign off".
    val nonVcanCar = allDiagDoorsMissing && diagBelts == null && diagTurn == null && !anyDiagTpmsPresent
    val resolvedIgn: Boolean? = when {
        "onIgnResponse" in liveEvents -> current.ignitionOn
        current.ignitionOn == true -> true
        current.ignitionOn == false && nonVcanCar -> null
        else -> current.ignitionOn
    }

    // DaDiagnose VegicleDiagnosePresenter (0c31fc) gates V-CAN cached doors, turn light,
    // and per-wheel TPMS on IGN when live callbacks are absent.
    val resolvedDoors: List<Boolean>? = when {
        "onDoorResponse" in liveEvents -> current.doors
        resolvedIgn == false -> null
        current.doors != null -> when {
            current.doors.any { it } -> current.doors
            allDiagDoorsMissing -> null
            diagDecodedDoors != null -> diagDecodedDoors
            else -> null
        }
        else -> diagDecodedDoors
    }

    val resolvedSeatbelts: List<Int>? = when {
        "onSafetyBeltResponse" in liveEvents -> current.seatbelts
        current.seatbelts == listOf(0, 0) -> diagBelts
        else -> current.seatbelts ?: diagBelts
    }

    val resolvedTpms: List<Int>?
    val resolvedTpmsAlerts: List<Int>?
    when {
        "onTpmsInfoResponse" in liveEvents -> {
            resolvedTpms = current.tpms
            resolvedTpmsAlerts = current.tpmsAlerts
        }
        resolvedIgn == false -> {
            resolvedTpms = null
            resolvedTpmsAlerts = null
        }
        else -> {
            resolvedTpms = current.tpms
            resolvedTpmsAlerts = if (anyDiagTpmsPresent) {
                List(4) { i ->
                    diagTpmsList[i] ?: current.tpmsAlerts?.getOrNull(i)?.takeIf { it > 0 } ?: -1
                }
            } else {
                current.tpmsAlerts
            }
        }
    }

    val resolvedTurnLight: Int? = when {
        "onTurnSignalsInfoResponse" in liveEvents -> current.turnLight
        resolvedIgn == false -> null
        current.turnLight == 0 -> diagTurn
        else -> current.turnLight ?: diagTurn
    }

    val diagSpeedResolved: Int? = when {
        "onVehicleSpeedInfoResponse" in liveEvents -> current.speedKmh
        current.speedKmh == 0 && diagSpeed == null -> null
        else -> current.speedKmh ?: diagSpeed
    }

    val resolvedHandbrake: Int?
    val resolvedPark: Int?
    if ("onParkingResponse" in liveEvents) {
        val liveBrake = current.handbrakeState ?: current.parkState ?: diagPkb
        resolvedHandbrake = liveBrake
        resolvedPark = liveBrake
    } else {
        val polledBrake: Int? = when {
            diagPkb != null -> diagPkb
            current.parkState != null && current.parkState != 0 -> current.parkState
            else -> null
        }
        resolvedPark = polledBrake
        resolvedHandbrake = polledBrake
    }

    val resolvedAcc: Boolean? = when {
        "onAccStateResponse" in liveEvents -> current.accOn
        current.accOn == false -> diagAcc?.let { it != 0 }
        else -> current.accOn ?: diagAcc?.let { it != 0 }
    }

    val resolvedKeyLeftCar: Boolean? = when {
        "keyLeaveCarRemind" in liveEvents -> current.keyLeftCar
        current.keyLeftCar == true -> true
        else -> null
    }

    return current.copy(
        speedKmh = diagSpeedResolved,
        doors = resolvedDoors,
        seatbelts = resolvedSeatbelts,
        tpms = resolvedTpms,
        tpmsAlerts = resolvedTpmsAlerts,
        turnLight = resolvedTurnLight,
        parkState = resolvedPark,
        handbrakeState = resolvedHandbrake,
        accOn = resolvedAcc,
        keyLeftCar = resolvedKeyLeftCar,
        ignitionOn = resolvedIgn,
        mcuType = current.mcuType ?: diagInt("getProductTypeMcu"),
        bspType = diagInt("getProductTypeBsp") ?: current.bspType,
        reverseState = diagInt("getReverse") ?: current.reverseState,
        diagnoseLights = diagInt("getLights") ?: current.diagnoseLights,
        eqPin = decodeEqPin(diagString("getEQpin")) ?: decodeEqPin(current.eqPin),
        cameraType = decodeCameraType(diagString("getCameraType")) ?: decodeCameraType(current.cameraType),
    )
}

/** Reflectively reads un-gated `IAir` (`IBINDER_AIR`) climate state. */
internal fun parseAirConditionerState(
    airBinder: Any?,
    onFailure: ((String, Throwable) -> Unit)? = null,
): AirConditionerState? {
    if (airBinder == null) return null
    fun bool(name: String): Boolean? = invokeAccessible<Boolean>(
        airBinder,
        resolveAccessibleMethod(airBinder, name),
        name,
        onFailure,
    )

    fun intVal(name: String): Int? = invokeAccessible<Int>(
        airBinder,
        resolveAccessibleMethod(airBinder, name),
        name,
        onFailure,
    )

    val connected = bool("isConnected") ?: return null
    val panelType = intVal("getAirPanelType")?.takeIf { it > 0 }
    val amplifierOn = bool("getAirAmplifier")
    if (!connected) {
        return AirConditionerState(connected = false, panelType = panelType, amplifierOn = amplifierOn)
    }
    if (amplifierOn == false) {
        return AirConditionerState(connected = true, panelType = panelType, amplifierOn = false)
    }
    return AirConditionerState(
        connected = true,
        panelType = panelType,
        acOn = bool("getAcStatus"),
        autoMode = if (panelType == 1) null else bool("getAutoMode"),
        dualZone = bool("getDual"),
        leftTempRaw = intVal("getLeftTemperature")?.takeIf { it >= 0 },
        rightTempRaw = intVal("getRightTemperature")?.takeIf { it >= 0 },
        windSpeed = intVal("getWindSpeed")?.takeIf { it >= 0 },
        windMode = intVal("getMode")?.takeIf { it >= 0 },
        internalRecycle = bool("getInternalRecycleStatus"),
        outerCirculation = bool("getOuterCirculation"),
        frontDefrost = bool("getFrontDefrost"),
        rearDefrost = bool("getRearDefrost"),
        maxAc = bool("getMaxAc"),
        amplifierOn = amplifierOn,
    )
}

/** Reflectively reads un-gated `IDiagnose.getVehicleNotes()` (`VehicleNotes`). */
internal fun parseVcanNodes(
    rawNotes: Any?,
    ignitionOn: Boolean? = null,
    onFailure: ((String, Throwable) -> Unit)? = null,
): VcanNodesState? {
    if (rawNotes == null) return null
    fun node(name: String): Int? = invokeAccessible<Int>(
        rawNotes,
        resolveAccessibleMethod(rawNotes, name),
        name,
        onFailure,
    )

    val ecm = node("getEcm") ?: return null
    val absVdc = node("getAbsVdc") ?: return null
    val meter = node("getMeter") ?: return null
    val bcm = node("getBcm") ?: return null
    val atcvt = node("getAtcvt") ?: return null
    val eps = node("getEps") ?: return null
    val usm = node("getUsm") ?: return null
    val strg = node("getStrg") ?: return null
    val tpms = node("getTpms") ?: return null
    val vcm = node("getVcm") ?: return null
    val avm = node("getAvm") ?: return null

    if (ignitionOn == false) {
        return VcanNodesState.inactiveAllUnknown()
    }

    // VehicleNotes.<init> defaults atcvt/tpms/vcm/avm=2 and the remaining 7 nodes=0.
    val matchesInertDefaults = ecm == 0 && absVdc == 0 && meter == 0 && bcm == 0 &&
        eps == 0 && usm == 0 && strg == 0 &&
        atcvt == 2 && tpms == 2 && vcm == 2 && avm == 2
    val anyOnline = listOf(ecm, absVdc, meter, bcm, atcvt, eps, usm, strg, tpms, vcm, avm).any { it == 1 }
    val busActive = anyOnline || !matchesInertDefaults

    return VcanNodesState(
        ecm = ecm,
        absVdc = absVdc,
        meter = meter,
        bcm = bcm,
        atcvt = atcvt,
        eps = eps,
        usm = usm,
        strg = strg,
        tpms = tpms,
        vcm = vcm,
        avm = avm,
        busActive = busActive,
    )
}

/** Reflectively reads `VehicleConfiguration` returned by `IAutoSettings.getVehicleAllocationEx`. */
internal fun parseVehicleHardwareConfig(
    rawConfig: Any?,
    onFailure: ((String, Throwable) -> Unit)? = null,
): VehicleHardwareConfig? {
    if (rawConfig == null) return null
    fun bool(name: String): Boolean? = invokeAccessible<Boolean>(
        rawConfig,
        resolveAccessibleMethod(rawConfig, name),
        name,
        onFailure,
    )

    fun intVal(name: String): Int? = invokeAccessible<Int>(
        rawConfig,
        resolveAccessibleMethod(rawConfig, name),
        name,
        onFailure,
    )

    val hasBose = bool("isHasBose") ?: return null
    val speakers = intVal("getSpeakerNumbers") ?: return null
    val hasAvm = bool("isHasAVM") ?: return null
    val hasRvm = bool("isHasRVM") ?: return null
    val usbPorts = intVal("getUsbPortNumbers") ?: return null
    val hasMcan = bool("isHasMCAN") ?: return null
    return VehicleHardwareConfig(
        hasBose = hasBose,
        speakerCount = speakers,
        hasAvm = hasAvm,
        hasRvm = hasRvm,
        usbPortCount = usbPorts,
        hasMcan = hasMcan,
    )
}

private fun cleanModuleVersion(raw: String?): String? = raw
    ?.trim()
    ?.takeIf {
        it.isNotEmpty() &&
            !it.equals("null", ignoreCase = true) &&
            !it.equals("unknown", ignoreCase = true) &&
            !it.equals("DEFAULT", ignoreCase = true)
    }

/**
 * Reflectively reads `ISoc.getVersion(ordinal)` for core and extended firmware modules.
 * Per `SocManager.initVersionList` (`02a88c..02a8e6`), indices are `SocConst$VersionName.ordinal()`.
 */
internal fun parseVehicleModuleVersions(
    socBinder: Any?,
    ubootFallback: String? = null,
    vrResource: String? = null,
    btSdk: String? = null,
    deviceId: String? = null,
    osBuild: String? = null,
    onFailure: ((String, Throwable) -> Unit)? = null,
): VehicleModuleVersions? {
    val method = socBinder?.let { resolveAccessibleMethod(it, "getVersion", Int::class.javaPrimitiveType!!) }

    fun ver(ordinal: Int): String? {
        val target = socBinder ?: return null
        val m = method ?: return null
        val raw = invokeAccessible<String>(target, m, "getVersion($ordinal)", onFailure, ordinal)
        return cleanModuleVersion(raw)
    }

    val socUboot = ver(VERSION_ORDINAL_UBOOT)
    val result = VehicleModuleVersions(
        mcu = ver(VERSION_ORDINAL_MCU),
        can = ver(VERSION_ORDINAL_CAN),
        ampSw = ver(VERSION_ORDINAL_AMP_SW),
        bcmSw = ver(VERSION_ORDINAL_BCM_SW),
        avmSw = ver(VERSION_ORDINAL_AVM_SW),
        instrumentSw = ver(VERSION_ORDINAL_INSTRUMENT_SW),
        cpuSw = ver(VERSION_ORDINAL_CPU_SW),
        cpuHw = ver(VERSION_ORDINAL_CPU_HW),
        uboot = socUboot ?: cleanModuleVersion(ubootFallback),
        bt = ver(VERSION_ORDINAL_BT),
        hmiSw = ver(VERSION_ORDINAL_HMI_SW),
        cpld = ver(VERSION_ORDINAL_CPLD),
        productSequence = ver(VERSION_ORDINAL_PRODUCT_SEQUENCE),
        vr = ver(VERSION_ORDINAL_VR),
        hmiHw = ver(VERSION_ORDINAL_HMI_HW),
        flash = ver(VERSION_ORDINAL_FLASH),
        ampHw = ver(VERSION_ORDINAL_AMP_HW),
        bcmHw = ver(VERSION_ORDINAL_BCM_HW),
        mcuLog = ver(VERSION_ORDINAL_MCU_LOG),
        avmHw = ver(VERSION_ORDINAL_AVM_HW),
        avmVin = ver(VERSION_ORDINAL_AVM_VIN),
        instrumentHw = ver(VERSION_ORDINAL_INSTRUMENT_HW),
        vrResource = cleanModuleVersion(vrResource),
        btSdk = cleanModuleVersion(btSdk),
        deviceId = cleanModuleVersion(deviceId),
        osBuild = cleanModuleVersion(osBuild),
    )
    return result.takeUnless { it.isEmpty() }
}

/**
 * Reads un-gated `ISource`, `IRadio`, `ISoc` USB state, and `IAutoSettings` display/volume getters.
 * Preserves the exact stock typo `getCurrrentAudioFocus` (three `r`s) and `getSafeyLockValue`.
 */
internal fun parseVehicleAudioSourceState(
    sourceBinder: Any?,
    radioBinder: Any?,
    socBinder: Any?,
    contrast: Int?,
    mediaVolume: Int?,
    ringtoneVolume: Int?,
    naviVolume: Int?,
    btPhoneVolume: Int?,
    settingsSafetyLock: Boolean?,
    onFailure: ((String, String, Throwable) -> Unit)? = null,
): VehicleAudioSourceState? {
    fun srcInt(name: String): Int? = sourceBinder?.let { target ->
        invokeAccessible<Int>(
            target,
            resolveAccessibleMethod(target, name),
            name,
            onFailure?.let { cb -> { m, e -> cb("Source", m, e) } },
        )
    }

    fun radioInt(name: String): Int? = radioBinder?.let { target ->
        invokeAccessible<Int>(
            target,
            resolveAccessibleMethod(target, name),
            name,
            onFailure?.let { cb -> { m, e -> cb("Radio", m, e) } },
        )
    }

    val currentSource = srcInt("getCurrentSource")?.takeIf { it >= 0 }
    val prevSource = srcInt("getPrevSource")?.takeIf { it >= 0 }
    val audioCard = srcInt("getCurrentAudioCard")?.takeIf { it >= 0 }
    val soundCardType = srcInt("getSoundCardType")?.takeIf { it >= 0 }
    val audioFocus = srcInt("getCurrrentAudioFocus")?.takeIf { it >= 0 }
    val radioBand = radioInt("getCurrentBand")?.takeIf { it > 0 }
    val radioOpen = radioInt("getRadioOpenStatus")?.takeIf { it >= 0 }?.let { it > 0 }
    val usbDeviceType = socBinder?.let { target ->
        invokeAccessible<Int>(
            target,
            resolveAccessibleMethod(target, "getCurrentDevice"),
            "getCurrentDevice",
            onFailure?.let { cb -> { m, e -> cb("Soc", m, e) } },
        )?.takeIf { it >= 0 }
    }
    val udiskMounted = socBinder?.let { target ->
        invokeAccessible<Boolean>(
            target,
            resolveAccessibleMethod(target, "getUdiskMounted"),
            "getUdiskMounted",
            onFailure?.let { cb -> { m, e -> cb("Soc", m, e) } },
        )
    }
    return VehicleAudioSourceState(
        currentSource = currentSource,
        prevSource = prevSource,
        audioCard = audioCard,
        soundCardType = soundCardType,
        audioFocus = audioFocus,
        radioBand = radioBand,
        radioOpen = radioOpen,
        usbDeviceType = usbDeviceType,
        udiskMounted = udiskMounted,
        contrast = contrast?.takeIf { it >= 0 },
        mediaVolume = mediaVolume?.takeIf { it >= 0 },
        ringtoneVolume = ringtoneVolume?.takeIf { it >= 0 },
        naviVolume = naviVolume?.takeIf { it >= 0 },
        btPhoneVolume = btPhoneVolume?.takeIf { it >= 0 },
        settingsSafetyLock = settingsSafetyLock,
    ).takeUnless { it.isEmpty() }
}

internal const val AUDIO_PARAM_MEDIA_TYPE = 1
internal const val AUDIO_PARAM_ANDROID_RINGTONE_TYPE = 2
internal const val AUDIO_PARAM_NAVI_TYPE = 10

internal const val VERSION_ORDINAL_MCU = 1
internal const val VERSION_ORDINAL_CPU_HW = 2
internal const val VERSION_ORDINAL_CPU_SW = 3
internal const val VERSION_ORDINAL_CAN = 4
internal const val VERSION_ORDINAL_CPLD = 5
internal const val VERSION_ORDINAL_PRODUCT_SEQUENCE = 6
internal const val VERSION_ORDINAL_VR = 7
internal const val VERSION_ORDINAL_BT = 8
internal const val VERSION_ORDINAL_HMI_HW = 10
internal const val VERSION_ORDINAL_HMI_SW = 11
internal const val VERSION_ORDINAL_FLASH = 12
internal const val VERSION_ORDINAL_AMP_HW = 14
internal const val VERSION_ORDINAL_AMP_SW = 15
internal const val VERSION_ORDINAL_BCM_HW = 18
internal const val VERSION_ORDINAL_BCM_SW = 19
internal const val VERSION_ORDINAL_MCU_LOG = 24
internal const val VERSION_ORDINAL_AVM_HW = 25
internal const val VERSION_ORDINAL_AVM_SW = 26
internal const val VERSION_ORDINAL_AVM_VIN = 27
internal const val VERSION_ORDINAL_INSTRUMENT_SW = 28
internal const val VERSION_ORDINAL_INSTRUMENT_HW = 29
internal const val VERSION_ORDINAL_UBOOT = 30
