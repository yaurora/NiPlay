package com.shilapi.niplay.ntda3

import com.hsae.autosdk.testproxy.PackagePrivateAidlProxyFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HsaeVehicleProtocolTest {

    @Suppress("unused")
    private class FakeDiagSignals(
        private val speed: Int = -1,
        private val lights: Int = -1,
        private val reverse: Int = -1,
        private val pkb: Int = -1,
        private val mcu: Int = -2,
        private val bsp: Int = -1,
        private val flDoor: Int = -1,
        private val frDoor: Int = -1,
        private val rlDoor: Int = -1,
        private val rrDoor: Int = -1,
        private val backDoor: Int = -1,
        private val flTpms: Int = -1,
        private val frTpms: Int = -1,
        private val rlTpms: Int = -1,
        private val rrTpms: Int = -1,
        private val turnLight: Int = -1,
        private val mainBelt: Int = -1,
        private val subBelt: Int = -1,
        private val acc: Int = -1,
        private val eqPin: String = "",
        private val cameraType: String = "",
    ) {
        fun getSpeed() = speed
        fun getLights() = lights
        fun getReverse() = reverse
        fun getPkb() = pkb
        fun getProductTypeMcu() = mcu
        fun getProductTypeBsp() = bsp
        fun getFlDoor() = flDoor
        fun getFrDoor() = frDoor
        fun getRlDoor() = rlDoor
        fun getRrDoor() = rrDoor
        fun getBackDoor() = backDoor
        fun getFlTpms() = flTpms
        fun getFrTpms() = frTpms
        fun getRlTpms() = rlTpms
        fun getRrTpms() = rrTpms
        fun getTurnLight() = turnLight
        fun getMainSeatbelt() = mainBelt
        fun getSubSeatbelt() = subBelt
        fun getAcc() = acc
        fun getEQpin() = eqPin
        fun getCameraType() = cameraType
    }

    @Test
    fun reconcileReplaysRealCarLogWithoutFakeZeroesOrFalseDefaults() {
        // Exact field-log state from wireless-20261108-201445/logcat.txt:
        // VehicleManager.<init> initializes Java falses/zeroes while Diagnose retains -1 sentinels.
        val ivVehicleDefaults = VehicleSignals(
            speedKmh = 0,
            doors = listOf(false, false, false, false, false),
            seatbelts = listOf(0, 0),
            turnLight = 0,
            parkState = 1,
            ignitionOn = false,
            accOn = true,
            keyLeftCar = false,
            safetyLockEnabled = false,
            vehicleType = 0,
        )
        val diagFromCar = FakeDiagSignals(
            speed = 0,
            lights = 1,
            reverse = 0,
            pkb = 1,
            eqPin = "3",
            cameraType = "0",
            acc = 1,
        )

        val reconciled = reconcileDiagnoseWithVehicle(ivVehicleDefaults, diagFromCar)

        assertEquals(0, reconciled.speedKmh)
        assertEquals(1, reconciled.diagnoseLights)
        assertEquals(0, reconciled.reverseState)
        assertEquals(1, reconciled.handbrakeState)
        assertEquals(1, reconciled.parkState)
        assertEquals(true, reconciled.accOn)
        assertNull(reconciled.keyLeftCar)
        assertEquals("0011", reconciled.eqPin)
        assertEquals("AVM", reconciled.cameraType)
        // Must clear Java default values when Diagnose reports -1 on non-V-CAN car.
        assertNull(reconciled.doors)
        assertNull(reconciled.seatbelts)
        assertNull(reconciled.turnLight)
        assertNull(reconciled.tpms)
        assertNull(reconciled.tpmsAlerts)
        assertNull(reconciled.ignitionOn)
    }

    @Test
    fun reconcileDecodesDiagnoseDoorPolarityAndClearsUnpopulatedSpeedAndPkbDefaults() {
        // Pre-first-frame: IVehicle reports speed=0, parkState=0 while Diagnose reports -1.
        val preFrame = reconcileDiagnoseWithVehicle(
            VehicleSignals(speedKmh = 0, parkState = 0, accOn = false),
            FakeDiagSignals(speed = -1, pkb = -1, acc = -1),
        )
        assertNull(preFrame.speedKmh)
        assertNull(preFrame.handbrakeState)
        assertNull(preFrame.parkState)
        assertNull(preFrame.accOn)

        // Diagnose door polarity: 0 = open (true), 1 = closed (false).
        val diagDoors = reconcileDiagnoseWithVehicle(
            VehicleSignals(doors = listOf(false, false, false, false, false)),
            FakeDiagSignals(flDoor = 0, frDoor = 1, rlDoor = 1, rrDoor = 0, backDoor = 1),
        )
        assertEquals(listOf(true, false, false, true, false), diagDoors.doors)

        // When live IVehicle callbacks were received, their explicit false/0 values stay intact.
        val live = reconcileDiagnoseWithVehicle(
            VehicleSignals(
                speedKmh = 0,
                doors = listOf(false, false, false, false, false),
                ignitionOn = false,
            ),
            FakeDiagSignals(),
            liveEvents = setOf("onVehicleSpeedInfoResponse", "onDoorResponse", "onIgnResponse"),
        )
        assertEquals(0, live.speedKmh)
        assertEquals(listOf(false, false, false, false, false), live.doors)
        assertEquals(false, live.ignitionOn)
    }

    @Test
    fun scalarProtocolDecodersCoverAllVerifiedFirmwareTables() {
        assertEquals("P02F (1)", decodeProductType(1))
        assertEquals("B12L (4)", decodeProductType(4))
        assertEquals("P42MA (13)", decodeProductType(13))
        assertEquals("99", decodeProductType(99))
        assertNull(decodeProductType(-1))
        assertNull(decodeProductType(-2))

        assertEquals("D531 (0)", decodeVehicleType(0))
        assertEquals("D322 (8)", decodeVehicleType(8))
        assertEquals("9", decodeVehicleType(9))
        assertNull(decodeVehicleType(-1))

        assertEquals("0011", decodeEqPin("3"))
        assertEquals("0000", decodeEqPin("0"))
        assertEquals("1111", decodeEqPin("15"))
        assertEquals("1000", decodeEqPin("1000"))
        assertNull(decodeEqPin("-1"))
        assertNull(decodeEqPin(" "))

        assertEquals("AVM", decodeCameraType("0"))
        assertEquals("RVM", decodeCameraType("1"))
        assertEquals("AVM", decodeCameraType("AVM"))
        assertNull(decodeCameraType("-1"))
        assertNull(decodeCameraType(""))

        assertEquals("22.5℃", decodeAirTemperature(45, panelType = 2))
        assertEquals("8", decodeAirTemperature(8, panelType = 1))
        assertNull(decodeAirTemperature(0, panelType = 2))
        assertNull(decodeAirTemperature(-1, panelType = 2))
    }

    @Test
    fun parsesUnGatedAirVcanHardwareConfigAndModuleVersions() {
        @Suppress("unused")
        class FakeAir(
            private val conn: Boolean,
            private val panel: Int,
            private val amp: Boolean = true,
        ) {
            fun isConnected() = conn
            fun getAirPanelType() = panel
            fun getAcStatus() = true
            fun getAutoMode() = true
            fun getDual() = false
            fun getLeftTemperature() = 45
            fun getRightTemperature() = 46
            fun getWindSpeed() = 4
            fun getMode() = 2
            fun getInternalRecycleStatus() = true
            fun getOuterCirculation() = false
            fun getFrontDefrost() = false
            fun getRearDefrost() = true
            fun getMaxAc() = false
            fun getAirAmplifier() = amp
        }

        val connectedAir = parseAirConditionerState(FakeAir(conn = true, panel = 2, amp = true))
        assertEquals(true, connectedAir?.connected)
        assertEquals(2, connectedAir?.panelType)
        assertEquals(true, connectedAir?.amplifierOn)
        assertEquals(true, connectedAir?.autoMode)
        assertEquals(45, connectedAir?.leftTempRaw)
        assertEquals(46, connectedAir?.rightTempRaw)
        assertEquals(4, connectedAir?.windSpeed)
        assertEquals(2, connectedAir?.windMode)
        assertEquals(true, connectedAir?.rearDefrost)

        val standbyAir = parseAirConditionerState(FakeAir(conn = true, panel = 2, amp = false))
        assertEquals(true, standbyAir?.connected)
        assertEquals(2, standbyAir?.panelType)
        assertEquals(false, standbyAir?.amplifierOn)
        assertNull(standbyAir?.leftTempRaw)
        assertNull(standbyAir?.windSpeed)
        assertNull(standbyAir?.acOn)
        assertNull(standbyAir?.autoMode)

        val electricAir = parseAirConditionerState(FakeAir(conn = true, panel = 1, amp = true))
        assertEquals(1, electricAir?.panelType)
        assertNull(electricAir?.autoMode)
        assertEquals(45, electricAir?.leftTempRaw)

        val disconnectedAir = parseAirConditionerState(FakeAir(conn = false, panel = 1, amp = false))
        assertEquals(false, disconnectedAir?.connected)
        assertNull(disconnectedAir?.leftTempRaw)

        @Suppress("unused")
        class FakeNotes(
            private val ecm: Int = 0,
            private val absVdc: Int = 0,
            private val meter: Int = 0,
            private val bcm: Int = 0,
            private val atcvt: Int = 2,
            private val eps: Int = 0,
            private val usm: Int = 0,
            private val strg: Int = 0,
            private val tpms: Int = 2,
            private val vcm: Int = 2,
            private val avm: Int = 2,
        ) {
            fun getEcm() = ecm
            fun getAbsVdc() = absVdc
            fun getMeter() = meter
            fun getBcm() = bcm
            fun getAtcvt() = atcvt
            fun getEps() = eps
            fun getUsm() = usm
            fun getStrg() = strg
            fun getTpms() = tpms
            fun getVcm() = vcm
            fun getAvm() = avm
        }

        val inertNotes = parseVcanNodes(FakeNotes(), ignitionOn = true)
        assertFalse(inertNotes!!.busActive)
        assertEquals(0, inertNotes.onlineCount())
        assertEquals(0, inertNotes.faultCount())

        val liveNotes = parseVcanNodes(FakeNotes(ecm = 1, absVdc = 1, meter = 0, bcm = 1), ignitionOn = true)
        assertTrue(liveNotes!!.busActive)
        assertEquals(3, liveNotes.onlineCount())
        assertEquals(4, liveNotes.faultCount())

        val ignOffNotes = parseVcanNodes(FakeNotes(ecm = 1, absVdc = 1, meter = 0, bcm = 1), ignitionOn = false)
        assertFalse(ignOffNotes!!.busActive)
        assertEquals(0, ignOffNotes.onlineCount())
        assertEquals(0, ignOffNotes.faultCount())
        assertTrue(ignOffNotes.entries().all { it.second == -1 })

        @Suppress("unused")
        class FakeConfig {
            fun isHasBose() = true
            fun getSpeakerNumbers() = 8
            fun isHasAVM() = true
            fun isHasRVM() = false
            fun getUsbPortNumbers() = 2
            fun isHasMCAN() = true
        }

        val hw = parseVehicleHardwareConfig(FakeConfig())!!
        assertTrue(hw.hasBose)
        assertEquals(8, hw.speakerCount)
        assertTrue(hw.hasAvm)
        assertFalse(hw.hasRvm)
        assertEquals(2, hw.usbPortCount)
        assertTrue(hw.hasMcan)

        @Suppress("unused")
        class FakeSoc {
            fun getVersion(index: Int): String? = when (index) {
                VERSION_ORDINAL_MCU -> "MCU-1.2.3"
                VERSION_ORDINAL_CAN -> "CAN-4.5"
                VERSION_ORDINAL_BCM_SW -> "unknown"
                VERSION_ORDINAL_AVM_SW -> "null"
                VERSION_ORDINAL_INSTRUMENT_SW -> "DEFAULT"
                VERSION_ORDINAL_AMP_SW -> "  "
                else -> null
            }
        }

        val versions = parseVehicleModuleVersions(FakeSoc())!!
        assertEquals("MCU-1.2.3", versions.mcu)
        assertEquals("CAN-4.5", versions.can)
        assertNull(versions.bcmSw)
        assertNull(versions.avmSw)
        assertNull(versions.instrumentSw)
        assertNull(versions.ampSw)
    }

    @Test
    fun handbrakeAndParkStaySynchronizedAcrossEngageAndReleasePolls() {
        val engaged = reconcileDiagnoseWithVehicle(
            VehicleSignals(parkState = 1),
            FakeDiagSignals(pkb = 1),
        )
        assertEquals(1, engaged.handbrakeState)
        assertEquals(1, engaged.parkState)

        // Release in next poll: IVehicle parkState=0 and Diagnose pkb=0 must immediately clear handbrakeState=1.
        val released = reconcileDiagnoseWithVehicle(
            engaged.copy(parkState = 0),
            FakeDiagSignals(pkb = 0),
        )
        assertEquals(0, released.handbrakeState)
        assertEquals(0, released.parkState)

        // When live event callback is active, both stay synced to the live event.
        val live = reconcileDiagnoseWithVehicle(
            VehicleSignals(handbrakeState = 0, parkState = 0),
            FakeDiagSignals(pkb = 1),
            liveEvents = setOf("onParkingResponse"),
        )
        assertEquals(0, live.handbrakeState)
        assertEquals(0, live.parkState)
    }

    @Test
    fun ignOffGatesCachedVcanFieldsWithoutGatingNonVcanChannels() {
        val diagWithCachedVcan = FakeDiagSignals(
            speed = 42,
            lights = 1,
            reverse = 1,
            pkb = 1,
            flDoor = 0,
            frDoor = 1,
            rlDoor = 1,
            rrDoor = 1,
            backDoor = 1,
            frTpms = 4,
            turnLight = 2,
            mainBelt = 1,
            subBelt = 0,
            acc = 1,
            eqPin = "3",
            cameraType = "0",
        )
        val gated = reconcileDiagnoseWithVehicle(
            VehicleSignals(
                speedKmh = 42,
                ignitionOn = false,
                accOn = true,
                doors = listOf(true, false, false, false, false),
                turnLight = 2,
                tpms = listOf(220, 180, 220, 220),
                tpmsAlerts = listOf(0, 4, 0, 0),
            ),
            diagWithCachedVcan,
        )
        assertEquals(false, gated.ignitionOn)
        assertNull(gated.doors)
        assertNull(gated.turnLight)
        assertNull(gated.tpms)
        assertNull(gated.tpmsAlerts)
        // Non-V-CAN channels must remain populated when IGN is false.
        assertEquals(42, gated.speedKmh)
        assertEquals(1, gated.diagnoseLights)
        assertEquals(1, gated.reverseState)
        assertEquals(1, gated.parkState)
        assertEquals(1, gated.handbrakeState)
        assertEquals(listOf(1, 0), gated.seatbelts)
        assertEquals(true, gated.accOn)
        assertEquals("0011", gated.eqPin)
        assertEquals("AVM", gated.cameraType)
    }

    @Test
    fun tpmsReconcilesPartialWheelUpdatesAndClearsRecoveredAlarm() {
        val partialAlert = reconcileDiagnoseWithVehicle(
            VehicleSignals(ignitionOn = true),
            FakeDiagSignals(frTpms = 4),
        )
        assertEquals(listOf(-1, 4, -1, -1), partialAlert.tpmsAlerts)

        val cleared = reconcileDiagnoseWithVehicle(
            partialAlert,
            FakeDiagSignals(frTpms = 0),
        )
        assertEquals(listOf(-1, 0, -1, -1), cleared.tpmsAlerts)

        // Preserves active >0 alert on another wheel if Diagnose did not report that wheel yet.
        val mergedWithActive = reconcileDiagnoseWithVehicle(
            VehicleSignals(ignitionOn = true, tpmsAlerts = listOf(0, 4, 0, 0)),
            FakeDiagSignals(flTpms = 0),
        )
        assertEquals(listOf(0, 4, -1, -1), mergedWithActive.tpmsAlerts)
    }

    @Test
    fun vcanOnlineCountRespectsBusActiveAndModuleVersionsMergeIncrementally() {
        val inactiveWithOne = VcanNodesState(
            ecm = 1, absVdc = 0, meter = 0, bcm = 0, atcvt = 2,
            eps = 0, usm = 0, strg = 0, tpms = 2, vcm = 2, avm = 2,
            busActive = false,
        )
        assertEquals(0, inactiveWithOne.onlineCount())
        assertEquals(0, inactiveWithOne.faultCount())

        val partial1 = VehicleModuleVersions(mcu = "MCU-1")
        assertFalse(partial1.isComplete())
        val partial2 = VehicleModuleVersions(can = "CAN-2", bcmSw = "BCM-3")
        val merged = mergeModuleVersions(partial1, partial2)!!
        assertEquals("MCU-1", merged.mcu)
        assertEquals("CAN-2", merged.can)
        assertEquals("BCM-3", merged.bcmSw)
        assertFalse(merged.isComplete())

        val sixFieldsOnly = mergeModuleVersions(
            merged,
            VehicleModuleVersions(avmSw = "AVM-4", instrumentSw = "INST-5", ampSw = "AMP-6"),
        )!!
        assertFalse(sixFieldsOnly.isComplete())

        val full = mergeModuleVersions(
            sixFieldsOnly,
            VehicleModuleVersions(
                cpuSw = "CPU-SW-7",
                cpuHw = "CPU-HW-8",
                uboot = "UBOOT-9",
                bt = "BT-10",
                hmiSw = "HMI-11",
            ),
        )!!
        assertTrue(full.isComplete())
        assertNull(mergeModuleVersions(null, VehicleModuleVersions()))

        // U-Boot fallback works even when socBinder is null, while filtering sentinels.
        val ubootOnly = parseVehicleModuleVersions(socBinder = null, ubootFallback = "  UB-2026  ")!!
        assertEquals("UB-2026", ubootOnly.uboot)
        assertNull(parseVehicleModuleVersions(socBinder = null, ubootFallback = "unknown"))
        assertNull(parseVehicleModuleVersions(socBinder = null, ubootFallback = "DEFAULT"))
    }

    @Test
    fun resolveAccessibleMethodReadsCrossPackagePrivateProxiesAndReportsFailures() {
        val diag = PackagePrivateAidlProxyFactory.newDiagnose(55, 1, 1, 1, "3", "0")
        val air = PackagePrivateAidlProxyFactory.newAir(true, true, 2)
        val settings = PackagePrivateAidlProxyFactory.newAutoSettings(true, 15, "UB-1.0")
        val soc = PackagePrivateAidlProxyFactory.newSoc("MCU-1", "CPU-SW-2", "BT-3", "HMI-4")
        val reverse = PackagePrivateAidlProxyFactory.newReverse(true, 0, 1)

        val diagSignals = resolveAccessibleMethod(diag, "getVehicleSignals")!!.invoke(diag)
        val reconciled = reconcileDiagnoseWithVehicle(VehicleSignals(), diagSignals)
        assertEquals(55, reconciled.speedKmh)
        assertEquals("0011", reconciled.eqPin)
        assertEquals("AVM", reconciled.cameraType)

        val airState = parseAirConditionerState(air)!!
        assertTrue(airState.connected)
        assertEquals(44, airState.leftTempRaw)

        val allocMethod = resolveAccessibleMethod(settings, "getVehicleAllocationEx", Int::class.javaPrimitiveType!!)!!
        val hw = parseVehicleHardwareConfig(allocMethod.invoke(settings, 2))!!
        assertEquals(6, hw.speakerCount)
        assertTrue(hw.hasAvm)

        val ubootMethod = resolveAccessibleMethod(settings, "getUbootVersion")!!
        val versions = parseVehicleModuleVersions(soc, ubootFallback = ubootMethod.invoke(settings) as? String)!!
        assertEquals("MCU-1", versions.mcu)
        assertEquals("CPU-SW-2", versions.cpuSw)
        assertEquals("BT-3", versions.bt)
        assertEquals("HMI-4", versions.hmiSw)
        assertEquals("UB-1.0", versions.uboot)

        val revCamera = resolveAccessibleMethod(reverse, "getCameraType")!!.invoke(reverse) as Int
        assertEquals(1, revCamera)

        val throwingDiag = PackagePrivateAidlProxyFactory.newThrowingDiagnose()
        val throwingSignals = resolveAccessibleMethod(throwingDiag, "getVehicleSignals")!!.invoke(throwingDiag)
        val failures = mutableListOf<Pair<String, Throwable>>()
        reconcileDiagnoseWithVehicle(VehicleSignals(), throwingSignals) { method, err ->
            failures += method to err
        }
        assertEquals(1, failures.size)
        assertEquals("getSpeed", failures[0].first)
        assertTrue(failures[0].second is IllegalStateException)
    }

    @Test
    fun keyLeftCarIgnoresUnwiredFalseUnlessLiveEventArrived() {
        val polledFalse = reconcileDiagnoseWithVehicle(
            VehicleSignals(keyLeftCar = false),
            FakeDiagSignals(),
        )
        assertNull(polledFalse.keyLeftCar)

        val liveFalse = reconcileDiagnoseWithVehicle(
            VehicleSignals(keyLeftCar = false),
            FakeDiagSignals(),
            liveEvents = setOf("keyLeaveCarRemind"),
        )
        assertEquals(false, liveFalse.keyLeftCar)

        val polledTrue = reconcileDiagnoseWithVehicle(
            VehicleSignals(keyLeftCar = true),
            FakeDiagSignals(),
        )
        assertEquals(true, polledTrue.keyLeftCar)
    }

    @Test
    fun sourceRadioUsbDecodersCameraConflictAndExtendedVersionsWork() {
        assertEquals("EMPTY", decodeSourceApp(0))
        assertEquals("RADIO", decodeSourceApp(1))
        assertEquals("USB_MUSIC", decodeSourceApp(2))
        assertEquals("CARPLAY_MUSIC", decodeSourceApp(9))
        assertEquals("AUTO_CORE", decodeSourceApp(28))
        assertEquals("42", decodeSourceApp(42))
        assertNull(decodeSourceApp(-1))

        assertEquals("AM1", decodeRadioBand(1))
        assertEquals("AM2", decodeRadioBand(2))
        assertEquals("FM1", decodeRadioBand(3))
        assertEquals("FM2", decodeRadioBand(4))
        assertEquals("FM3", decodeRadioBand(5))
        assertNull(decodeRadioBand(0))

        assertEquals("UDISK", decodeUsbDeviceType(0))
        assertEquals("CARPLAY", decodeUsbDeviceType(1))
        assertEquals("IPOD", decodeUsbDeviceType(2))
        assertEquals("CARLIFE", decodeUsbDeviceType(3))
        assertEquals("UNKNOWN", decodeUsbDeviceType(4))
        assertNull(decodeUsbDeviceType(9))

        // P32S conflict: hasRvm=true && hasAvm=false with default ReverseManager "0" (AVM).
        val p32sHw = VehicleHardwareConfig(
            hasBose = false, speakerCount = 4, hasAvm = false, hasRvm = true, usbPortCount = 2, hasMcan = true,
        )
        assertEquals("AVM", decodeCameraType("0"))
        assertEquals("RVM" to true, resolveDisplayCameraType("0", p32sHw))
        assertEquals("RVM" to false, resolveDisplayCameraType("1", p32sHw))
        assertEquals(null to false, resolveDisplayCameraType("-1", p32sHw))

        val avmHw = p32sHw.copy(hasAvm = true, hasRvm = false)
        assertEquals("AVM" to false, resolveDisplayCameraType("0", avmHw))

        @Suppress("unused")
        class FakeSource {
            fun getCurrentSource() = 2
            fun getPrevSource() = 1
            fun getCurrentAudioCard() = 265
            fun getSoundCardType() = 0
            fun getCurrrentAudioFocus() = 2 // exact stock triple-'r' typo
        }

        @Suppress("unused")
        class FakeRadio {
            fun getCurrentBand() = 3
            fun getRadioOpenStatus() = 1
        }

        @Suppress("unused")
        class FakeSoc {
            fun getCurrentDevice() = 1
            fun getUdiskMounted() = true
            fun getVersion(ordinal: Int): String? = when (ordinal) {
                VERSION_ORDINAL_CPLD -> "CPLD-1"
                VERSION_ORDINAL_VR -> "VR-2"
                else -> null
            }
        }

        val audioState = parseVehicleAudioSourceState(
            sourceBinder = FakeSource(),
            radioBinder = FakeRadio(),
            socBinder = FakeSoc(),
            contrast = 50,
            mediaVolume = 18,
            ringtoneVolume = 10,
            naviVolume = 6,
            btPhoneVolume = 9,
            settingsSafetyLock = true,
        )!!
        assertEquals(2, audioState.currentSource)
        assertEquals(1, audioState.prevSource)
        assertEquals(265, audioState.audioCard)
        assertEquals(0, audioState.soundCardType)
        assertEquals(2, audioState.audioFocus)
        assertEquals(3, audioState.radioBand)
        assertEquals(true, audioState.radioOpen)
        assertEquals(1, audioState.usbDeviceType)
        assertEquals(true, audioState.udiskMounted)
        assertEquals(50, audioState.contrast)
        assertEquals(18, audioState.mediaVolume)
        assertEquals(10, audioState.ringtoneVolume)
        assertEquals(6, audioState.naviVolume)
        assertEquals(9, audioState.btPhoneVolume)
        assertEquals(true, audioState.settingsSafetyLock)

        val extVersions = parseVehicleModuleVersions(
            socBinder = FakeSoc(),
            vrResource = "IFLY-V3",
            btSdk = "ANW-4",
            deviceId = "DAID-1234",
            osBuild = "NTDA3_P350_TEST",
        )!!
        assertFalse(extVersions.isEmpty())
        assertFalse(extVersions.isComplete())
        assertEquals("CPLD-1", extVersions.cpld)
        assertEquals("VR-2", extVersions.vr)
        assertEquals("IFLY-V3", extVersions.vrResource)
        assertEquals("ANW-4", extVersions.btSdk)
        assertEquals("DAID-1234", extVersions.deviceId)
        assertEquals("NTDA3_P350_TEST", extVersions.osBuild)

        val merged = mergeModuleVersions(
            VehicleModuleVersions(
                mcu = "MCU", can = "CAN", bcmSw = "BCM", avmSw = "AVM", instrumentSw = "INST",
                ampSw = "AMP", cpuSw = "CPU-S", cpuHw = "CPU-H", uboot = "UB", bt = "BT", hmiSw = "HMI",
            ),
            extVersions,
        )!!
        assertTrue(merged.isComplete())
        assertEquals("IFLY-V3", merged.vrResource)
        assertEquals("DAID-1234", merged.deviceId)
    }
}
