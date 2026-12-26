package com.shilapi.niplay.ntda3

import com.hsae.autosdk.testproxy.PackagePrivateAidlProxyFactory
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
class HsaeVehicleSignalsTest {

    @Test
    fun gearLabelMapsFirmwareEnumIdsAndUnknown() {
        // Gear id == ordinal for all 8 values (VehicleConst$VehicleData$Gear <clinit>).
        assertEquals("P", VehicleSignalsText.gearLabel(1))
        assertEquals("R", VehicleSignalsText.gearLabel(2))
        assertEquals("N", VehicleSignalsText.gearLabel(3))
        assertEquals("D", VehicleSignalsText.gearLabel(4))
        assertEquals("S", VehicleSignalsText.gearLabel(5))
        assertEquals("L", VehicleSignalsText.gearLabel(6))
        assertEquals("B", VehicleSignalsText.gearLabel(7))
        assertEquals("OFF", VehicleSignalsText.gearLabel(0))
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.gearLabel(null))
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.gearLabel(99))
    }

    @Test
    fun unknownValuesRenderAsDashNeverZero() {
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.raw(null))
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.rawFloat(null))
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.rawLong(null))
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.rawList(null))
        assertEquals(VehicleSignalsText.UNKNOWN, VehicleSignalsText.booleans(null, "开", "关"))
        assertEquals("42", VehicleSignalsText.raw(42))
        assertEquals("1/0/1", VehicleSignalsText.rawList(listOf(1, 0, 1)))
        assertEquals("开/关/开", VehicleSignalsText.booleans(listOf(true, false, true), "开", "关"))
    }

    @Test
    fun seamFailsLoudlyWhenAutosdkIsUnavailable() {
        val diagnostics = mutableListOf<String>()
        // The system class loader has no autosdk classes: the seam must refuse loudly.
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(), RuntimeEnvironment.getApplication(),
            diagnostics::add, {})

        val started = seam.start()

        assertFalse(started)
        assertTrue(diagnostics.any { it.startsWith("Vehicle data unavailable: ") })
        seam.close()
    }

    @Test
    fun eventMappingFillsSnapshotFieldsFromVendorCallbacks() {
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(), RuntimeEnvironment.getApplication(), {}, {})

        seam.applyEvent("onVehicleSpeedInfoResponse", arrayOf(63))
        seam.applyEvent("onEngineRotatingSpeedResponse", arrayOf(1750.5f))
        seam.applyEvent("onVehicleGearInfoResponse", arrayOf(4))
        seam.applyEvent("onTotalMileageResponse", arrayOf(12_345L))
        seam.applyEvent("onRemainingOil", arrayOf(30, 55, 0, 1))
        seam.applyEvent("onDoorResponse", arrayOf(true, false, true, false, false))
        seam.applyEvent("onSafetyBeltResponse", arrayOf(1, 0))
        seam.applyEvent("onIllStateResponse", arrayOf(true, false, false, true))
        seam.applyEvent("onABSFaultResponse", arrayOf(2))
        seam.applyEvent("onVehicleMileageInfoResponse", arrayOf(412.5f))
        seam.applyEvent("onSteeringWheelAngleResponse", arrayOf(-45))
        seam.applyEvent("onStreeringWheelReationSpeed", arrayOf(120, 0))
        seam.applyEvent("onThrottleEffortsResponse", arrayOf(34))
        seam.applyEvent("onBrakeForceResponse", arrayOf(18))
        seam.applyEvent("onVehicleSpeedPulseInfoResponse", arrayOf(990))

        val snap = seam.snapshotForTest()
        assertEquals(63, snap.speedKmh)
        assertEquals(1750.5f, snap.engineRpm)
        assertEquals(4, snap.gear)
        assertEquals(12_345L, snap.totalMileageKm)
        assertEquals(412.5f, snap.remainingRangeKm)
        assertEquals(listOf(30, 55, 0, 1), snap.remainingOil)
        assertEquals(listOf(true, false, true, false, false), snap.doors)
        assertEquals(listOf(1, 0), snap.seatbelts)
        assertEquals(listOf(true, false, false, true), snap.lights)
        assertEquals(2, snap.absState)
        assertEquals(-45, snap.steeringAngle)
        assertEquals(120, snap.steeringSpeed)
        assertEquals(34, snap.throttleEffort)
        assertEquals(18, snap.brakeForce)
        assertEquals(990, snap.speedPulse)
        seam.close()
    }

    @Test
    fun unknownCallbacksLogOnceForDiagnosis() {
        val diagnostics = mutableListOf<String>()
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(), RuntimeEnvironment.getApplication(), diagnostics::add, {})

        seam.applyEvent("onBrandNewMcuCallback", arrayOf(1))
        seam.applyEvent("onBrandNewMcuCallback", arrayOf(2))

        assertEquals(1, diagnostics.count { it.contains("onBrandNewMcuCallback") })
        seam.close()
    }

    @Test
    fun parseTpmsStatusDecodes8ElementFlattenedArrayAndFiltersAllZeroDefaults() {
        assertEquals(null to null, parseTpmsStatus(null))
        assertEquals(null to null, parseTpmsStatus(intArrayOf()))
        assertEquals(null to null, parseTpmsStatus(IntArray(8)))
        assertEquals(null to null, parseTpmsStatus(intArrayOf(1, 2)))

        assertEquals(
            listOf(220, 180, 225, 230) to listOf(0, 4, 0, 0),
            parseTpmsStatus(intArrayOf(220, 0, 180, 4, 225, 0, 230, 0)),
        )
        assertEquals(
            null to listOf(0, 4, 0, 0),
            parseTpmsStatus(intArrayOf(0, 0, 0, 4, 0, 0, 0, 0)),
        )
        assertEquals(
            listOf(230, 235, 228, 229) to null,
            parseTpmsStatus(intArrayOf(230, 235, 228, 229)),
        )
    }

    @Test
    fun tpmsEventUpdatesSingleWheelSlotWithoutOverwritingOtherWheels() {
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(), RuntimeEnvironment.getApplication(), {}, {})

        seam.applyEvent("onTpmsInfoResponse", arrayOf(0, 1, 4))
        assertEquals(null, seam.snapshotForTest().tpms)
        assertEquals(listOf(-1, 4, -1, -1), seam.snapshotForTest().tpmsAlerts)

        seam.applyEvent("onTpmsInfoResponse", arrayOf(225, 0, 0))
        seam.applyEvent("onTpmsInfoResponse", arrayOf(210, 2, 4))
        val snap = seam.snapshotForTest()
        assertEquals(listOf(225, 0, 210, 0), snap.tpms)
        assertEquals(listOf(0, 4, 4, -1), snap.tpmsAlerts)
        seam.close()
    }

    @Test
    fun vehiclePageShowsMainReadingsWithDashesWhenEventsAreAbsent() {
        val controller: ActivityController<NiPlayActivity> =
            Robolectric.buildActivity(NiPlayActivity::class.java).setup()
        val activity = controller.get()

        // Enter the vehicle page: with no vendor binder under Robolectric the seam fails
        // loudly and the page shows the unavailable text instead of zeros.
        findButtonByText(activity, activity.getString(R.string.niplay_vehicle_data)).performClick()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val unavailable = anyTextViewContaining(
            activity.findViewById(android.R.id.content), activity.getString(R.string.niplay_vehicle_unavailable))
        assertTrue("vehicle page must show unavailability without the vendor binder", unavailable)

        activity.finish()
    }

    @Test
    fun diagnoseSignalsFilterSentinelsAndFillMissingVehicleFields() {
        class FakeDiag(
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
            private val cameraType: String = "  ",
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

        val allSentinels = mergeDiagnoseVehicleSignals(VehicleSignals(), FakeDiag())
        assertEquals(VehicleSignals(), allSentinels)

        val merged = mergeDiagnoseVehicleSignals(
            VehicleSignals(speedKmh = 45, mcuType = 12),
            FakeDiag(
                speed = 99,
                lights = 3,
                reverse = 1,
                pkb = 1,
                mcu = 77,
                bsp = 5,
                flDoor = 1,
                frDoor = 0,
                rlDoor = 0,
                rrDoor = 0,
                backDoor = 1,
                flTpms = 0,
                frTpms = 4,
                rlTpms = 0,
                rrTpms = 0,
                turnLight = 2,
                mainBelt = 1,
                subBelt = 0,
                acc = 1,
                eqPin = "1000",
                cameraType = "AVM",
            ),
        )
        // Primary IVehicle values take precedence where present; Diagnose fills gaps & extra fields.
        assertEquals(45, merged.speedKmh)
        assertEquals(12, merged.mcuType)
        assertEquals(3, merged.diagnoseLights)
        assertEquals(1, merged.reverseState)
        assertEquals(1, merged.handbrakeState)
        assertEquals(1, merged.parkState)
        assertEquals(5, merged.bspType)
        // P350 Diagnose door polarity: 0 = open (true), 1 = closed (false).
        assertEquals(listOf(false, true, true, true, false), merged.doors)
        assertEquals(null, merged.tpms)
        assertEquals(listOf(0, 4, 0, 0), merged.tpmsAlerts)
        assertEquals(2, merged.turnLight)
        assertEquals(listOf(1, 0), merged.seatbelts)
        assertEquals(true, merged.accOn)
        assertEquals("1000", merged.eqPin)
        assertEquals("AVM", merged.cameraType)

        class FakeReverseProxy(
            private val rev: Boolean,
            private val vType: Int,
        ) {
            @Suppress("unused")
            fun getReverseState(): Boolean = rev
            @Suppress("unused")
            fun getVehicleType(): Int = vType
        }

        val withReverse = mergeReverseVehicleSignals(
            VehicleSignals(vehicleType = 14),
            FakeReverseProxy(rev = true, vType = 99),
        )
        assertEquals(true, withReverse.reverseBinderState)
        assertEquals(14, withReverse.vehicleType)

        val fallbackType = mergeReverseVehicleSignals(
            VehicleSignals(),
            FakeReverseProxy(rev = false, vType = 7),
        )
        assertEquals(false, fallbackType.reverseBinderState)
        assertEquals(7, fallbackType.vehicleType)
    }

    @Test
    fun multiRoundPollClearsReleasedBrakeAndRecoveredTpmsAndIgnoresUnwiredKeyLeave() {
        @Suppress("unused")
        class MutableVehicle {
            @JvmField var parkState: Int = 1
            @JvmField var tpmsStatus: IntArray = intArrayOf(0, 0, 0, 4, 0, 0, 0, 0)
            @JvmField var keyLeave: Boolean = false
            @JvmField var ignState: Boolean = true

            fun getSpeed() = 0
            fun getDoorState() = booleanArrayOf(false, false, false, false, false)
            fun getSaftBelt() = intArrayOf(0, 0)
            fun getTpmsStatus() = tpmsStatus
            fun getTurnLight() = 0
            fun getParkState() = parkState
            fun getIgnState() = ignState
            fun isAccOn() = true
            fun getKeyLeaveCarState() = keyLeave
            fun isSafetyLockEnabled() = false
            fun getVehicleType() = 0
            fun getProductTypeMcu() = -2
        }

        @Suppress("unused")
        class MutableDiagSignals {
            @JvmField var pkb: Int = 1
            @JvmField var frTpms: Int = -1
            @JvmField var flDoor: Int = 0
            @JvmField var frDoor: Int = 1
            @JvmField var rlDoor: Int = 1
            @JvmField var rrDoor: Int = 1
            @JvmField var backDoor: Int = 1
            @JvmField var turnLight: Int = 1

            fun getSpeed() = 0
            fun getLights() = 1
            fun getReverse() = 0
            fun getPkb() = pkb
            fun getProductTypeMcu() = -2
            fun getProductTypeBsp() = -1
            fun getFlDoor() = flDoor
            fun getFrDoor() = frDoor
            fun getRlDoor() = rlDoor
            fun getRrDoor() = rrDoor
            fun getBackDoor() = backDoor
            fun getFlTpms() = -1
            fun getFrTpms() = frTpms
            fun getRlTpms() = -1
            fun getRrTpms() = -1
            fun getTurnLight() = turnLight
            fun getMainSeatbelt() = -1
            fun getSubSeatbelt() = -1
            fun getAcc() = 1
            fun getEQpin() = ""
            fun getCameraType() = ""
        }

        @Suppress("unused")
        class FakeNotes(
            @JvmField var ecm: Int = 0,
            @JvmField var absVdc: Int = 0,
            @JvmField var meter: Int = 0,
            @JvmField var bcm: Int = 0,
            @JvmField var atcvt: Int = 2,
            @JvmField var eps: Int = 0,
            @JvmField var usm: Int = 0,
            @JvmField var strg: Int = 0,
            @JvmField var tpms: Int = 2,
            @JvmField var vcm: Int = 2,
            @JvmField var avm: Int = 2,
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

        @Suppress("unused")
        class MutableDiagnoseProxy(
            val signals: MutableDiagSignals = MutableDiagSignals(),
            var notes: FakeNotes? = FakeNotes(),
        ) {
            fun getVehicleSignals() = signals
            fun getVehicleNotes() = notes
        }

        val vehicle = MutableVehicle()
        val diag = MutableDiagnoseProxy()
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(), RuntimeEnvironment.getApplication(), {}, {})
        seam.detailPollingEnabled = true
        seam.configureBindersForTest(vehicle = vehicle, diagnose = diag)

        // Round 1: brake engaged, FR TPMS abnormal via IVehicle while Diagnose TPMS is -1, keyLeftCar false (unwired), inert VehicleNotes despite live V-CAN signals.
        val r1 = seam.pollOnceForTest()
        assertEquals(1, r1.handbrakeState)
        assertEquals(1, r1.parkState)
        assertEquals(listOf(0, 4, 0, 0), r1.tpmsAlerts)
        assertNull(r1.keyLeftCar)
        assertEquals(listOf(true, false, false, false, false), r1.doors)
        assertEquals(1, r1.turnLight)
        assertFalse(r1.vcanNodes!!.busActive)
        assertEquals(0, r1.vcanNodes!!.faultCount())

        // Round 2: brake released (1 -> 0), IVehicle TPMS cleared to all-zero int[8] -> clears stale alert to null.
        vehicle.parkState = 0
        vehicle.tpmsStatus = IntArray(8)
        diag.signals.pkb = 0
        diag.notes = FakeNotes(ecm = 1, absVdc = 1, bcm = 1)
        val r2 = seam.pollOnceForTest()
        assertEquals(0, r2.handbrakeState)
        assertEquals(0, r2.parkState)
        assertNull(r2.tpmsAlerts)
        assertTrue(r2.vcanNodes!!.busActive)
        assertEquals(3, r2.vcanNodes!!.onlineCount())

        // Round 3: Diagnose reports single-wheel FR=4 then clears FR=0 -> unreceived wheels stay -1, FR clears immediately.
        diag.signals.frTpms = 4
        val r3Tpms = seam.pollOnceForTest()
        assertEquals(listOf(-1, 4, -1, -1), r3Tpms.tpmsAlerts)

        diag.signals.frTpms = 0
        val r4Tpms = seam.pollOnceForTest()
        assertEquals(listOf(-1, 0, -1, -1), r4Tpms.tpmsAlerts)

        // Round 4: IGN turns off while diagNotes becomes null -> V-CAN nodes reset to all -1/inactive and cached doors/turn/tpms gate to null.
        vehicle.ignState = false
        diag.notes = null
        val r5 = seam.pollOnceForTest()
        assertEquals(false, r5.ignitionOn)
        assertNull(r5.doors)
        assertNull(r5.turnLight)
        assertNull(r5.tpmsAlerts)
        assertFalse(r5.vcanNodes!!.busActive)
        assertTrue(r5.vcanNodes!!.entries().all { it.second == -1 })
        assertEquals(0, r5.parkState)
        assertEquals(0, r5.handbrakeState)
        assertEquals(1, r5.diagnoseLights)

        // Round 5: getKeyLeaveCarState() toggles true -> false must clear keyLeftCar back to null instead of latching true.
        vehicle.keyLeave = true
        assertEquals(true, seam.pollOnceForTest().keyLeftCar)
        vehicle.keyLeave = false
        assertNull(seam.pollOnceForTest().keyLeftCar)
        seam.close()
    }

    @Test
    fun multiRoundPollDoesNotFallbackMcuTypeAndRefreshesHardwareConfigAndModuleVersions() {
        @Suppress("unused")
        class MutableVehicle {
            var mcuType: Int = -2
            fun getSpeed() = 0
            fun getDoorState() = booleanArrayOf(false, false, false, false, false)
            fun getSaftBelt() = intArrayOf(0, 0)
            fun getTpmsStatus() = IntArray(8)
            fun getTurnLight() = 0
            fun getParkState() = 0
            fun getIgnState() = false
            fun isAccOn() = true
            fun getKeyLeaveCarState() = false
            fun isSafetyLockEnabled() = false
            fun getVehicleType() = 0
            fun getProductTypeMcu() = mcuType
        }

        @Suppress("unused")
        class FakeHwConfig(
            val hasBose: Boolean,
            val speakers: Int,
            val hasAvm: Boolean,
            val hasRvm: Boolean,
            val usbPorts: Int,
            val hasMcan: Boolean,
        ) {
            fun isHasBose() = hasBose
            fun getSpeakerNumbers() = speakers
            fun isHasAVM() = hasAvm
            fun isHasRVM() = hasRvm
            fun getUsbPortNumbers() = usbPorts
            fun isHasMCAN() = hasMcan
        }

        @Suppress("unused")
        class MutableAutoSettings {
            var eqPinReady = false
            var allocCalls = 0
            var ubootCalls = 0
            var ubootValue: String? = "UB-2026"
            fun getVehicleAllocationEx(productType: Int): FakeHwConfig {
                allocCalls++
                return if (eqPinReady && productType == 4) {
                    FakeHwConfig(hasBose = true, speakers = 8, hasAvm = true, hasRvm = false, usbPorts = 2, hasMcan = true)
                } else {
                    FakeHwConfig(hasBose = false, speakers = -1, hasAvm = false, hasRvm = false, usbPorts = -1, hasMcan = false)
                }
            }

            fun getDayNightModeIndex() = 2
            fun getPowerState() = true
            fun getBackLightBrightness() = 18
            fun getUbootVersion(): String? {
                ubootCalls++
                return ubootValue
            }
        }

        @Suppress("unused")
        class MutableSoc {
            val versions = mutableMapOf<Int, String>()
            var queryCount = 0
            fun getVersion(ordinal: Int): String? {
                queryCount++
                return versions[ordinal]
            }
        }

        val vehicle = MutableVehicle()
        val settings = MutableAutoSettings()
        val soc = MutableSoc().apply {
            versions[VERSION_ORDINAL_MCU] = "MCU-1.0"
        }
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(), RuntimeEnvironment.getApplication(), {}, {})
        seam.systemPropertyReaderForTest = { key ->
            when (key) {
                "persist.hsae.product.type" -> "4"
                else -> null
            }
        }
        seam.configureBindersForTest(vehicle = vehicle, autoSettings = settings, soc = soc)

        // Round 1: mcuType must stay null (never fall back to persist.hsae.product.type=4);
        // hardwareConfig gets default -1 before EqPin arrives; moduleVersions has partial MCU + uboot fallback.
        val r1 = seam.pollOnceForTest()
        assertNull(r1.mcuType)
        assertEquals(4, r1.bspType)
        assertEquals(-1, r1.hardwareConfig?.speakerCount)
        assertEquals("MCU-1.0", r1.moduleVersions?.mcu)
        assertEquals("UB-2026", r1.moduleVersions?.uboot)
        assertNull(r1.moduleVersions?.can)
        assertEquals(2, r1.dayNightMode)
        assertEquals(true, r1.powerOn)
        assertEquals(18, r1.backlightBrightness)
        assertEquals(1, settings.ubootCalls)

        // Round 2: EqPin settles, late ECU versions arrive across all 11 ordinals, MCU product type arrives.
        settings.eqPinReady = true
        vehicle.mcuType = 7
        soc.versions[VERSION_ORDINAL_CPU_HW] = "CPU-HW-1"
        soc.versions[VERSION_ORDINAL_CPU_SW] = "CPU-SW-1"
        soc.versions[VERSION_ORDINAL_CAN] = "CAN-2.0"
        soc.versions[VERSION_ORDINAL_BT] = "BT-1"
        soc.versions[VERSION_ORDINAL_HMI_SW] = "HMI-1"
        soc.versions[VERSION_ORDINAL_BCM_SW] = "BCM-3.0"
        soc.versions[VERSION_ORDINAL_AVM_SW] = "AVM-4.0"
        soc.versions[VERSION_ORDINAL_INSTRUMENT_SW] = "INST-5.0"
        soc.versions[VERSION_ORDINAL_AMP_SW] = "AMP-6.0"

        val r2 = seam.pollOnceForTest()
        assertEquals(7, r2.mcuType)
        assertEquals(4, r2.bspType)
        assertTrue(r2.hardwareConfig!!.hasBose)
        assertEquals(8, r2.hardwareConfig!!.speakerCount)
        assertTrue(r2.moduleVersions!!.isComplete())
        assertEquals("AMP-6.0", r2.moduleVersions!!.ampSw)
        assertEquals("CPU-SW-1", r2.moduleVersions!!.cpuSw)
        assertEquals("HMI-1", r2.moduleVersions!!.hmiSw)
        // uboot already populated in round 1: getUbootVersion() must not be re-queried.
        assertEquals(1, settings.ubootCalls)

        // Round 3: Once moduleVersions.isComplete(), SOC is not queried again.
        val queriesAfterR2 = soc.queryCount
        seam.pollOnceForTest()
        assertEquals(queriesAfterR2, soc.queryCount)
        seam.close()
    }

    @Test
    fun crossPackagePrivateAidlProxiesPollEndToEndAndDeduplicateCallFailures() {
        val diagnostics = mutableListOf<String>()
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(),
            RuntimeEnvironment.getApplication(),
            diagnostics::add,
            {},
        )
        seam.configureBindersForTest(
            vehicle = PackagePrivateAidlProxyFactory.newVehicle(48, 1, true, 2),
            diagnose = PackagePrivateAidlProxyFactory.newDiagnose(48, 1, 1, 1, "3", ""),
            reverse = PackagePrivateAidlProxyFactory.newReverse(true, 0, 1),
            air = PackagePrivateAidlProxyFactory.newAir(true, true, 2),
            autoSettings = PackagePrivateAidlProxyFactory.newAutoSettings(true, 12, "UB-99"),
            soc = PackagePrivateAidlProxyFactory.newSoc("MCU-9", "CPU-SW-9", "BT-9", "HMI-9"),
        )

        val snap = seam.pollOnceForTest()
        assertEquals(48, snap.speedKmh)
        assertEquals(1, snap.diagnoseLights)
        assertEquals(1, snap.handbrakeState)
        assertEquals(true, snap.accOn)
        assertEquals("0011", snap.eqPin)
        assertEquals("RVM", snap.cameraType)
        assertEquals(true, snap.powerOn)
        assertEquals(12, snap.backlightBrightness)
        assertEquals(6, snap.hardwareConfig?.speakerCount)
        assertEquals("MCU-9", snap.moduleVersions?.mcu)
        assertEquals("CPU-SW-9", snap.moduleVersions?.cpuSw)
        assertEquals("BT-9", snap.moduleVersions?.bt)
        assertEquals("HMI-9", snap.moduleVersions?.hmiSw)
        assertEquals("UB-99", snap.moduleVersions?.uboot)
        assertEquals(1, diagnostics.count { it.startsWith("Vehicle poll summary:") })
        assertTrue(diagnostics.none { it.startsWith("Vehicle binder call failed") })

        // Diagnose.getCameraType overrides Reverse.getCameraType when Diagnose reports it.
        seam.configureBindersForTest(
            diagnose = PackagePrivateAidlProxyFactory.newDiagnose(48, 1, 1, 1, "3", "0"),
            reverse = PackagePrivateAidlProxyFactory.newReverse(true, 0, 1),
        )
        assertEquals("AVM", seam.pollOnceForTest().cameraType)

        // Throwing binder method logs once (deduplicated) with unwrapped cause.
        seam.configureBindersForTest(diagnose = PackagePrivateAidlProxyFactory.newThrowingDiagnose())
        seam.pollOnceForTest()
        seam.pollOnceForTest()
        assertEquals(
            1,
            diagnostics.count { it.contains("Vehicle binder call failed (Diagnose.getSpeed): IllegalStateException") },
        )
        seam.close()
    }

    @Test
    fun detailPollingSplitCapsStaticQueriesSkipsAirVcanAndClearsFailedLiveGetters() {
        @Suppress("unused")
        class SplitVehicle {
            var speedVal = 12
            var parkVal = 1
            var shouldThrow = false
            fun getSpeed(): Int {
                if (shouldThrow) throw IllegalStateException("dead")
                return speedVal
            }

            fun getParkState(): Int {
                if (shouldThrow) throw IllegalStateException("dead")
                return parkVal
            }

            fun getIgnState() = true
            fun isAccOn() = true
        }

        @Suppress("unused")
        class SplitNotes {
            var calls = 0
            fun getEcm(): Int {
                calls++
                return 1
            }

            fun getAbsVdc() = 1
            fun getMeter() = 1
            fun getBcm() = 1
            fun getAtcvt() = 2
            fun getEps() = 1
            fun getUsm() = 1
            fun getStrg() = 1
            fun getTpms() = 2
            fun getVcm() = 2
            fun getAvm() = 2
        }

        @Suppress("unused")
        class SplitDiag(val notes: SplitNotes) {
            fun getVehicleSignals(): Any? = null
            fun getVehicleNotes(): Any = notes
        }

        @Suppress("unused")
        class SplitAir {
            var calls = 0
            fun isConnected(): Boolean {
                calls++
                return true
            }

            fun getAirAmplifier() = true
            fun getAirPanelType() = 2
        }

        @Suppress("unused")
        class SplitSettings {
            var allocCalls = 0
            fun getVehicleAllocationEx(productType: Int): Any? {
                allocCalls++
                return null
            }

            fun getDayNightModeIndex() = 1
        }

        @Suppress("unused")
        class SplitSoc {
            val map = mutableMapOf(VERSION_ORDINAL_MCU to "MCU-1")
            var calls = 0
            fun getVersion(ordinal: Int): String? {
                calls++
                return map[ordinal]
            }
        }

        val vehicle = SplitVehicle()
        val notes = SplitNotes()
        val air = SplitAir()
        val settings = SplitSettings()
        val soc = SplitSoc()
        var nowMs = 10_000L
        var updateCallbacks = 0

        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(),
            RuntimeEnvironment.getApplication(),
            {},
            { updateCallbacks++ },
        )
        seam.elapsedRealtimeMillis = { nowMs }
        seam.systemPropertyReaderForTest = { key -> if (key == "persist.hsae.product.type") "4" else null }
        seam.configureBindersForTest(
            vehicle = vehicle,
            diagnose = SplitDiag(notes),
            air = air,
            autoSettings = settings,
            soc = soc,
        )

        // While detailPollingEnabled == false (e.g. CarPlay active), air & V-CAN are skipped,
        // updatedAtElapsedMs advances each poll without redundant onUpdate UI callbacks, and
        // static metadata stops after STATIC_METADATA_MAX_ATTEMPTS (3).
        repeat(4) { round ->
            nowMs += 2_000L
            val snap = seam.pollOnceForTest()
            assertEquals(nowMs, snap.updatedAtElapsedMs)
            assertNull(snap.airConditioner)
            assertNull(snap.vcanNodes)
            if (round == 2) {
                assertEquals(3, settings.allocCalls)
            }
        }
        assertEquals(1, updateCallbacks)
        assertEquals(0, air.calls)
        assertEquals(0, notes.calls)
        assertEquals(3, settings.allocCalls)
        val socCallsAtCap = soc.calls

        // Turning detailPollingEnabled = true grants 1 static retry for incomplete versions and enables air + V-CAN.
        soc.map[VERSION_ORDINAL_CAN] = "CAN-2"
        seam.detailPollingEnabled = true
        nowMs += 2_000L
        val detailSnap = seam.pollOnceForTest()
        assertEquals(1, air.calls)
        assertEquals(1, notes.calls)
        assertTrue(detailSnap.airConditioner!!.connected)
        assertTrue(detailSnap.vcanNodes!!.busActive)
        assertEquals("CAN-2", detailSnap.moduleVersions?.can)
        assertEquals(4, settings.allocCalls)
        assertTrue(soc.calls > socCallsAtCap)

        // Subsequent detail poll does not repeat static queries.
        val allocAfterRetry = settings.allocCalls
        val socAfterRetry = soc.calls
        nowMs += 2_000L
        seam.pollOnceForTest()
        assertEquals(allocAfterRetry, settings.allocCalls)
        assertEquals(socAfterRetry, soc.calls)

        // Failed live IVehicle getters clear previously polled speed/parkState when diag signals are absent.
        vehicle.shouldThrow = true
        nowMs += 2_000L
        val clearedSnap = seam.pollOnceForTest()
        assertNull(clearedSnap.speedKmh)
        assertNull(clearedSnap.parkState)
        seam.close()
    }

    @Test
    fun detailPollingSplitPollsAudioHeadUnitAndTcuAndDeduplicatesTcuTimestamp() {
        @Suppress("unused")
        class FakeSource {
            var calls = 0
            fun getCurrentSource(): Int {
                calls++
                return 2
            }

            fun getPrevSource() = 1
            fun getCurrentAudioCard() = 265
            fun getSoundCardType() = 0
            fun getCurrrentAudioFocus() = 2
        }

        @Suppress("unused")
        class FakeRadio {
            var calls = 0
            fun getCurrentBand(): Int {
                calls++
                return 3
            }

            fun getRadioOpenStatus() = 1
        }

        @Suppress("unused")
        class FakeSettings {
            fun getContrast() = 55
            fun getSystemVolume(type: Int) = when (type) {
                AUDIO_PARAM_MEDIA_TYPE -> 20
                AUDIO_PARAM_ANDROID_RINGTONE_TYPE -> 8
                AUDIO_PARAM_NAVI_TYPE -> 6
                else -> -1
            }

            fun getBtPhoneVolume() = 9
            fun getSafeyLockValue() = false
            fun getVRResourceVersion() = "IFLY-1"
            fun getDeviceIdTolaunch() = "DAID-9"
        }

        val source = FakeSource()
        val radio = FakeRadio()
        val settings = FakeSettings()
        var nowMs = 1_000L
        var tcuCalls = 0
        var huCalls = 0
        var updateCallbacks = 0

        val huReader = Ntda3HeadUnitTelemetryReader(
            fileReader = { path ->
                if (path == Ntda3HeadUnitTelemetryReader.PATH_THERMAL_TEMP) {
                    huCalls++
                    "46500"
                } else {
                    null
                }
            },
            storageProvider = { null },
        )
        val seam = HsaeVehicleSignals(
            ClassLoader.getSystemClassLoader(),
            RuntimeEnvironment.getApplication(),
            {},
            { updateCallbacks++ },
        )
        seam.elapsedRealtimeMillis = { nowMs }
        seam.configureBindersForTest(
            autoSettings = settings,
            source = source,
            radio = radio,
            headUnitReader = huReader,
            tcuPoller = {
                tcuCalls++
                TcuTelemetry(
                    serviceAvailable = true,
                    deviceReady = true,
                    deviceRegistered = true,
                    wlanEnabled = false,
                    signalQuality = 5,
                    networkModeCode = 4,
                    networkModeLabel = "4G (LTE)",
                    updatedAtElapsedMs = nowMs,
                )
            },
        )

        // When detailPollingEnabled == false, audio/headunit/tcu are skipped completely.
        seam.detailPollingEnabled = false
        val hiddenSnap = seam.pollOnceForTest()
        assertNull(hiddenSnap.audioSourceState)
        assertNull(hiddenSnap.headUnitTelemetry)
        assertNull(hiddenSnap.tcuTelemetry)
        assertEquals(0, source.calls)
        assertEquals(0, radio.calls)
        assertEquals(0, huCalls)
        assertEquals(0, tcuCalls)
        assertEquals(1, updateCallbacks)

        // When detailPollingEnabled == true, all three populate on the first detail poll.
        seam.detailPollingEnabled = true
        nowMs = 3_000L
        val d1 = seam.pollOnceForTest()
        assertEquals(2, d1.audioSourceState?.currentSource)
        assertEquals(3, d1.audioSourceState?.radioBand)
        assertEquals(20, d1.audioSourceState?.mediaVolume)
        assertEquals(6, d1.audioSourceState?.naviVolume)
        assertEquals(46.5f, d1.headUnitTelemetry?.cpuTempC)
        assertEquals("4G (LTE)", d1.tcuTelemetry?.networkModeLabel)
        assertEquals("IFLY-1", d1.moduleVersions?.vrResource)
        assertEquals("DAID-9", d1.moduleVersions?.deviceId)
        assertEquals(2, updateCallbacks)

        // Advancing only tcuTelemetry.updatedAtElapsedMs must NOT trigger redundant onUpdate callbacks.
        nowMs = 5_000L
        seam.pollOnceForTest()
        assertEquals(2, tcuCalls)
        assertEquals(2, updateCallbacks)
        seam.close()
    }

    private fun findButtonByText(activity: NiPlayActivity, text: String): Button {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        return requireNotNull(findButtonRecursive(root, text)) { "Button not found: $text" }
    }

    private fun findButtonRecursive(view: View, text: String): Button? {
        if (view is Button && view.text.toString() == text) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findButtonRecursive(view.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }

    private fun anyTextViewContaining(root: View, text: String): Boolean {
        if (root is TextView && root.text.toString().contains(text)) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyTextViewContaining(root.getChildAt(index), text)) return true
            }
        }
        return false
    }
}
