package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The vehicle page shows what the vendor reported, and an em dash when it reported nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3VehiclePageUiTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun theMainReadingsShowTheReportedValuesAndTheirUnits() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(activity, VehicleSignals(speedKmh = 87, engineRpm = 1750.5f, gear = 4))

            assertTrue(anyTextViewContains(content(activity), "87"))
            assertTrue(anyTextViewContains(content(activity), "1750.5"))
            assertTrue(anyTextViewContains(content(activity), "D"))
            assertTrue(anyTextViewContains(content(activity),
                activity.getString(R.string.settings_vehicle_speed_unit)))
            // The vendor rpm range is not calibrated, so the page must not print a unit for it.
            assertFalse(anyTextViewContains(content(activity), "rpm"))
            activity.finish()
        }
    }

    @Test
    fun unknownMainReadingsAreEmDashesNeverZero() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(activity, VehicleSignals())

            val dashes = textViews(content(activity)).count { it.text.toString() == VehicleSignalsText.UNKNOWN }
            assertTrue("every main reading must show an em dash, saw $dashes", dashes >= 3)
            assertFalse(textViews(content(activity)).any { it.text.toString() == "0" })
            activity.finish()
        }
    }

    @Test
    fun secondaryVendorFieldsStayReadOnlyAndRaw() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(activity, VehicleSignals(parkState = 7, batteryPercent = 80))

            assertTrue(hasTile(content(activity),
                activity.getString(R.string.niplay_vehicle_park_state),
                activity.getString(R.string.niplay_vehicle_brake_engaged)))
            activity.finish()
        }
    }

    @Test
    fun gatedEventRowsHideWithNoticeUntilAcceptedAndDirectDiagnoseRowsRender() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(
                activity,
                VehicleSignals(
                    handbrakeState = 1,
                    safetyLockEnabled = true,
                    reverseState = 0,
                    vehicleType = 9,
                    mcuType = 4,
                    accOn = true,
                    ignitionOn = false,
                    eventCallbacksAccepted = false,
                ),
            )

            val root = content(activity)
            val vehiclePage = field<ViewGroup>(activity, "vehiclePage")
            val notice = textViews(root).first {
                it.text.toString() == activity.getString(R.string.niplay_vehicle_events_gated)
            }
            assertTrue(notice.visibility == View.VISIBLE)
            assertTrue(anyTextViewContains(vehiclePage, activity.getString(R.string.niplay_vehicle_poll_pill)))
            assertTrue(anyTextViewContains(vehiclePage, activity.getString(R.string.niplay_vehicle_events_gated_pill)))
            val mileageRow = textViews(root).first {
                it.text.toString().startsWith(activity.getString(R.string.niplay_vehicle_total_mileage))
            }
            assertTrue(mileageRow.visibility == View.GONE)
            // Unlicensed Hero 2/3 swap to live parking brake and vehicle power state.
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_hero_brake)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_hero_power)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_power_acc_on)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_handbrake),
                activity.getString(R.string.niplay_vehicle_brake_engaged)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_reverse),
                activity.getString(R.string.niplay_vehicle_not_reversing)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_type), "9"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_mcu_type), "B12L (4)"))

            renderSignals(activity, VehicleSignals(eventCallbacksAccepted = true, engineRpm = 1500f, gear = 1))
            assertTrue(notice.visibility == View.GONE)
            assertTrue(mileageRow.visibility == View.VISIBLE)
            assertTrue(anyTextViewContains(vehiclePage, activity.getString(R.string.niplay_vehicle_events_active_pill)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_engine)))
            assertTrue(anyTextViewContains(root, "1500.0"))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_gear)))
            assertTrue(anyTextViewContains(root, "P"))
            activity.finish()
        }
    }

    @Test
    fun dashboardCardsRenderDoorsTpmsSeatbeltsLightsReverseAndPowerSignalsIndividually() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(
                activity,
                VehicleSignals(
                    speedKmh = 64,
                    doors = listOf(true, false, false, true, false),
                    tpms = listOf(230, 235, 228, 229),
                    seatbelts = listOf(1, 0),
                    turnLight = 2,
                    handbrakeState = 0,
                    diagnoseLights = 5,
                    parkState = 1,
                    reverseState = 1,
                    reverseBinderState = true,
                    accOn = true,
                    ignitionOn = true,
                    keyLeftCar = false,
                    safetyLockEnabled = true,
                    vehicleType = 0,
                    eqPin = "1000",
                    cameraType = "AVM",
                ),
            )

            val root = content(activity)
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_cabin)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_tpms)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_driving)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_power)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_doors_open_count, 2)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_belt_main),
                activity.getString(R.string.niplay_vehicle_belt_unfastened)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_belt_sub),
                activity.getString(R.string.niplay_vehicle_belt_ok_or_empty)))
            assertTrue(anyTextViewContains(root, "230"))
            assertTrue(anyTextViewContains(root, "235"))
            assertTrue(anyTextViewContains(root, "228"))
            assertTrue(anyTextViewContains(root, "229"))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_open)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_closed)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_reverse),
                activity.getString(R.string.niplay_vehicle_reversing)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_handbrake),
                activity.getString(R.string.niplay_vehicle_brake_released)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_park_state),
                activity.getString(R.string.niplay_vehicle_brake_engaged)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_turn_light),
                activity.getString(R.string.niplay_vehicle_turn_right)))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_diagnose_lights),
                activity.getString(R.string.niplay_vehicle_on)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_type), "D531 (0)"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_camera_type), "AVM"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_eq_pin), "1000"))
            assertTrue(hasTile(root,
                activity.getString(R.string.niplay_vehicle_safety_lock),
                activity.getString(R.string.niplay_vehicle_on)))

            renderSignals(activity, VehicleSignals(doors = listOf(false, false, false, false, false)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_doors_all_closed)))
            activity.finish()
        }
    }

    @Test
    fun climateVcanAndHardwareCardsDecodeUnGatedChannelsWithoutFakeZeros() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(
                activity,
                VehicleSignals(
                    diagnoseLights = 1,
                    mcuType = 4,
                    bspType = 4,
                    eqPin = "3",
                    cameraType = "0",
                    dayNightMode = 1,
                    airConditioner = AirConditionerState(
                        connected = true,
                        panelType = 2,
                        acOn = true,
                        autoMode = true,
                        dualZone = false,
                        leftTempRaw = 45,
                        rightTempRaw = 0,
                        windSpeed = 3,
                        windMode = 2,
                        internalRecycle = true,
                        outerCirculation = false,
                        frontDefrost = false,
                        rearDefrost = true,
                    ),
                    vcanNodes = VcanNodesState(
                        ecm = 1, absVdc = 1, meter = 1, bcm = 1, atcvt = 1,
                        eps = 1, usm = 0, strg = 1, tpms = 2, vcm = 2, avm = 1,
                        busActive = true,
                    ),
                    hardwareConfig = VehicleHardwareConfig(
                        hasBose = true,
                        speakerCount = 8,
                        hasAvm = true,
                        hasRvm = false,
                        usbPortCount = 2,
                        hasMcan = true,
                    ),
                    moduleVersions = VehicleModuleVersions(
                        mcu = "MCU-P350-01",
                        can = "CAN-V2",
                    ),
                ),
            )

            val root = content(activity)
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_diagnose_lights), activity.getString(R.string.niplay_vehicle_on)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_mcu_type), "B12L (4)"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_eq_pin), "0011"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_camera_type), "AVM"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_left_temp), "22.5℃"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_right_temp), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_wind),
                activity.getString(R.string.niplay_vehicle_air_wind_level_format, 3)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_mode),
                activity.getString(R.string.niplay_vehicle_air_mode_face_foot)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_vcan_fault_format, 1, 8, 11)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_audio),
                activity.getString(R.string.niplay_vehicle_hw_bose_speakers_format, 8)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_vision_bus), "AVM · M-CAN"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_usb_ports), "2"))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_day_night),
                activity.getString(R.string.niplay_vehicle_hw_night)))
            assertTrue(anyTextViewContains(root, "MCU-P350-01"))
            assertTrue(anyTextViewContains(root, "CAN-V2"))

            // Inactive V-CAN & disconnected air conditioner show explicit non-fault labels & dashes.
            renderSignals(
                activity,
                VehicleSignals(
                    airConditioner = AirConditionerState(connected = false, panelType = 1),
                    vcanNodes = VcanNodesState(0, 0, 0, 0, 2, 0, 0, 0, 2, 2, 2, busActive = false),
                ),
            )
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_air_disconnected)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_vcan_inactive)))
            assertFalse(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_vcan_node_fault)))
            activity.finish()
        }
    }

    @Test
    fun tpmsCardRendersNormalAbnormalAndEmDashWithoutFakeZeros() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(activity, VehicleSignals(tpmsAlerts = listOf(0, 4, 0, 0)))
            val root = content(activity)
            val normal = activity.getString(R.string.niplay_vehicle_tpms_normal)
            val abnormal = activity.getString(R.string.niplay_vehicle_tpms_abnormal)
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fl), normal))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fr), abnormal))
            val frValue = textViews(root).first { it.text.toString() == abnormal }
            assertTrue(frValue.currentTextColor == Ntda3UiTokens.WARN)

            renderSignals(
                activity,
                VehicleSignals(tpms = listOf(0, 180, 0, 0), tpmsAlerts = listOf(0, 4, 0, 0)),
            )
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fl), normal))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fr), "180 · $abnormal"))

            renderSignals(activity, VehicleSignals())
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fl), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_rr), VehicleSignalsText.UNKNOWN))
            assertFalse(textViews(root).any { it.text.toString() == "0" })
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1280dp-h720dp")
    fun tpmsCardUsesWheelLabelsNeverDoorLabelsInChinese() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            renderSignals(activity, VehicleSignals(tpms = listOf(230, 235, 228, 229)))

            val tpmsTitle = activity.getString(R.string.settings_vehicle_card_tpms)
            val tpmsCard = findCardByTitle(content(activity) as ViewGroup, tpmsTitle)!!
            val labels = textViews(tpmsCard).map { it.text.toString() }

            assertTrue(labels.containsAll(listOf("左前轮", "右前轮", "左后轮", "右后轮")))
            assertFalse(labels.any { it.endsWith("门") })
            activity.finish()
        }
    }

    @Test
    fun headUnitAudioSourceCameraConflictAndExtendedVersionsRenderProperly() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(
                activity,
                VehicleSignals(
                    cameraType = "0",
                    hardwareConfig = VehicleHardwareConfig(
                        hasBose = false, speakerCount = 4, hasAvm = false, hasRvm = true, usbPortCount = 2, hasMcan = true,
                    ),
                    headUnitTelemetry = HeadUnitTelemetry(
                        cpuTempC = 48.5f,
                        cpuFreqMhz = 996,
                        cpuGovernor = "interactive",
                        memUsedMb = 512,
                        memTotalMb = 1024,
                        storageUsedMb = 1200,
                        storageTotalMb = 4096,
                        uptimeSeconds = 3725L,
                        loadAvg1m = 0.75f,
                        backlightLevel = 180,
                        backlightMax = 255,
                        rtcEpochSeconds = 1_700_000_020L,
                        rtcDriftSeconds = 20L,
                    ),
                    tcuTelemetry = TcuTelemetry(
                        serviceAvailable = true,
                        deviceReady = true,
                        deviceRegistered = true,
                        wlanEnabled = false,
                        signalQuality = 5,
                        networkModeCode = 4,
                        networkModeLabel = "4G (LTE)",
                    ),
                    audioSourceState = VehicleAudioSourceState(
                        currentSource = 2,
                        prevSource = 1,
                        audioCard = 265,
                        audioFocus = 2,
                        radioBand = 3,
                        radioOpen = true,
                        usbDeviceType = 1,
                        udiskMounted = false,
                        contrast = 50,
                        mediaVolume = 20,
                        ringtoneVolume = 8,
                        naviVolume = 6,
                        btPhoneVolume = 9,
                        settingsSafetyLock = true,
                    ),
                    moduleVersions = VehicleModuleVersions(
                        mcu = "MCU-P350",
                        cpld = "CPLD-1",
                        vrResource = "IFLY-V2",
                        btSdk = "ANW-SDK-1",
                        deviceId = "DAID-001",
                        osBuild = "NTDA3-4.4.2",
                    ),
                ),
            )

            val root = content(activity)
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_headunit)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_gnss_tcu)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_audio_source)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_camera_type),
                activity.getString(R.string.niplay_vehicle_camera_rvm_default_avm)))
            assertTrue(anyTextViewContains(root, "48.5"))
            assertTrue(anyTextViewContains(root, "996 MHz"))
            assertTrue(anyTextViewContains(root, "512 / 1024 MB"))
            assertTrue(anyTextViewContains(root, "180 / 255"))
            assertTrue(anyTextViewContains(root, "4G (LTE)"))
            assertTrue(anyTextViewContains(root, "USB_MUSIC"))
            assertTrue(anyTextViewContains(root, "FM1"))
            assertTrue(anyTextViewContains(root, "20 / 6"))
            assertTrue(anyTextViewContains(root, "CPLD-1"))
            assertTrue(anyTextViewContains(root, "IFLY-V2"))
            assertTrue(anyTextViewContains(root, "DAID-001"))
            assertTrue(anyTextViewContains(root, "NTDA3-4.4.2"))
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1280dp-h720dp")
    fun cameraConflictDisplaysChineseRvmDefaultAvmLabel() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            renderSignals(
                activity,
                VehicleSignals(
                    cameraType = "0",
                    hardwareConfig = VehicleHardwareConfig(
                        hasBose = false, speakerCount = 4, hasAvm = false, hasRvm = true, usbPortCount = 2, hasMcan = true,
                    ),
                ),
            )
            assertTrue(hasTile(content(activity), "摄像头", "RVM · 默认 AVM"))
            activity.finish()
        }
    }

    @Test
    fun preferencesStayBelowTelemetryCardsAndRemainVisibleWhenUnavailable() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(activity, VehicleSignals(speedKmh = 42))
            val contentGroup = content(activity) as ViewGroup
            val lastRow = contentGroup.getChildAt(contentGroup.childCount - 1)
            assertTrue(anyTextViewContains(lastRow, activity.getString(R.string.settings_vehicle_preferences_card)))
            assertFalse(anyTextViewContains(contentGroup.getChildAt(0),
                activity.getString(R.string.settings_vehicle_preferences_card)))

            NiPlayActivity::class.java.getDeclaredMethod("renderVehicleUnavailable")
                .apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(anyTextViewContains(contentGroup, activity.getString(R.string.niplay_vehicle_unavailable)))
            assertTrue(anyTextViewContains(contentGroup, activity.getString(R.string.settings_vehicle_preferences_card)))
            activity.finish()
        }
    }

    @Test
    fun airStandbyClearsClimateValuesAndUnreportedTpmsZeroFallsBackToDash() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(
                activity,
                VehicleSignals(
                    tpms = listOf(0, 0, 0, 0),
                    tpmsAlerts = listOf(-1, 4, 0, -1),
                    airConditioner = AirConditionerState(
                        connected = true,
                        panelType = 2,
                        amplifierOn = false,
                        acOn = true,
                        autoMode = true,
                        leftTempRaw = 45,
                        rightTempRaw = 46,
                        windSpeed = 4,
                        windMode = 2,
                        internalRecycle = true,
                        frontDefrost = true,
                    ),
                ),
            )

            val root = content(activity)
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_air_standby)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_left_temp), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_wind), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_mode), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_ac), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fl), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fr),
                activity.getString(R.string.niplay_vehicle_tpms_abnormal)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_rl),
                activity.getString(R.string.niplay_vehicle_tpms_normal)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_rr), VehicleSignalsText.UNKNOWN))
            assertFalse(textViews(root).any { it.text.toString() == "0" })
            activity.finish()
        }
    }

    @Test
    fun dayNightAutoReverseContradictionAndNegativeSentinelsFormatConsistently() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            renderSignals(
                activity,
                VehicleSignals(
                    handbrakeState = -1,
                    parkState = -1,
                    diagnoseLights = -1,
                    reverseBinderState = null,
                    reverseState = -1,
                    dayNightMode = 2,
                    powerOn = true,
                    keyLeftCar = null,
                    safetyLockEnabled = true,
                ),
            )

            val root = content(activity)
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_day_night),
                activity.getString(R.string.niplay_vehicle_hw_auto)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_handbrake), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_park_state), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_diagnose_lights), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_reverse), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_power_state),
                activity.getString(R.string.niplay_vehicle_on)))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.settings_vehicle_card_power)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_safety_lock),
                activity.getString(R.string.niplay_vehicle_on)))
            assertFalse(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_key_left_alert)))

            // Negative raw reverse with true binder trusts binder -> Reversing; keyLeftCar == true surfaces warning badge.
            renderSignals(
                activity,
                VehicleSignals(reverseBinderState = true, reverseState = -1, dayNightMode = -1, powerOn = null, keyLeftCar = true),
            )
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_reverse),
                activity.getString(R.string.niplay_vehicle_reversing)))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_day_night), VehicleSignalsText.UNKNOWN))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_power_state), VehicleSignalsText.UNKNOWN))
            assertTrue(anyTextViewContains(root, activity.getString(R.string.niplay_vehicle_key_left_alert)))

            // True contradiction (binder == true, raw == 0) keeps explicit diagnostic pairing; positive raw > 0 normalizes to Reversing.
            renderSignals(
                activity,
                VehicleSignals(reverseBinderState = true, reverseState = 0),
            )
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_reverse),
                "${activity.getString(R.string.niplay_vehicle_on)} / 0"))

            renderSignals(
                activity,
                VehicleSignals(reverseBinderState = null, reverseState = 3),
            )
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_reverse),
                activity.getString(R.string.niplay_vehicle_reversing)))
            activity.finish()
        }
    }

    @Test
    fun nonVcanVehicleCollapsesEmptyCardsClearsStaleTilesAndExpandsWhenDataArrives() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            // First render with populated V-CAN, Cabin, TPMS, and Climate data.
            renderSignals(
                activity,
                VehicleSignals(
                    doors = listOf(true, false, false, false, false),
                    seatbelts = listOf(0, 0),
                    tpms = listOf(230, 235, 228, 229),
                    airConditioner = AirConditionerState(connected = true, panelType = 2, amplifierOn = true, leftTempRaw = 45),
                    vcanNodes = VcanNodesState(1, 1, 1, 1, 2, 1, 1, 1, 2, 2, 2, busActive = true),
                ),
            )
            val holder = NiPlayActivity::class.java.getDeclaredField("vehiclePageHolder")
                .apply { isAccessible = true }.get(activity)!!
            fun holderView(name: String): View = holder.javaClass.getDeclaredField(name)
                .apply { isAccessible = true }.get(holder) as View

            assertTrue(holderView("cabinGridContainer").visibility == View.VISIBLE)
            assertTrue(holderView("tpmsGridContainer").visibility == View.VISIBLE)
            assertTrue(holderView("climateGridContainer").visibility == View.VISIBLE)
            assertTrue(holderView("vcanNodesGridContainer").visibility == View.VISIBLE)

            // Re-render with real-car P32S non-V-CAN snapshot (no doors/TPMS/air/V-CAN, ACC only, backlight + 6 versions).
            renderSignals(
                activity,
                VehicleSignals(
                    speedKmh = 35,
                    accOn = true,
                    ignitionOn = null,
                    powerOn = true,
                    backlightBrightness = 14,
                    moduleVersions = VehicleModuleVersions(
                        mcu = "MCU-1",
                        cpuSw = "CPU-SW-2",
                        cpuHw = "CPU-HW-3",
                        uboot = "UBOOT-4",
                        bt = "BT-5",
                        hmiSw = "HMI-6",
                    ),
                ),
            )

            val root = content(activity)
            val gearHint = holderView("gearHint") as TextView
            assertTrue(gearHint.text.toString() == activity.getString(R.string.niplay_vehicle_hero_power_acc_format, activity.getString(R.string.niplay_vehicle_on)))
            assertTrue(holderView("hwBacklightTile").visibility == View.VISIBLE)
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_hw_backlight), "14"))
            assertTrue(anyTextViewContains(root, "MCU-1"))
            assertTrue(anyTextViewContains(root, "CPU-SW-2"))
            assertTrue(anyTextViewContains(root, "CPU-HW-3"))
            assertTrue(anyTextViewContains(root, "UBOOT-4"))
            assertTrue(anyTextViewContains(root, "BT-5"))
            assertTrue(anyTextViewContains(root, "HMI-6"))

            // All 4 empty cards collapse and clear old tiles to "—" while showing clear non-reported badges/hints.
            assertTrue(holderView("cabinGridContainer").visibility == View.GONE)
            assertTrue(holderView("cabinEmptyHint").visibility == View.VISIBLE)
            assertTrue((holderView("doorAlertBadge") as TextView).text.toString() == activity.getString(R.string.niplay_vehicle_not_reported))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_door_fl), VehicleSignalsText.UNKNOWN))

            assertTrue(holderView("tpmsGridContainer").visibility == View.GONE)
            assertTrue(holderView("tpmsEmptyHint").visibility == View.VISIBLE)
            assertTrue((holderView("tpmsBadge") as TextView).visibility == View.VISIBLE)
            assertTrue(holderView("tpmsSubHint").visibility == View.GONE)
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_tire_fl), VehicleSignalsText.UNKNOWN))

            assertTrue(holderView("climateGridContainer").visibility == View.GONE)
            assertTrue(holderView("climateEmptyHint").visibility == View.VISIBLE)
            assertTrue((holderView("climateBadge") as TextView).text.toString() == activity.getString(R.string.niplay_vehicle_not_reported))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_air_left_temp), VehicleSignalsText.UNKNOWN))

            assertTrue(holderView("vcanNodesGridContainer").visibility == View.GONE)
            assertTrue(holderView("vcanEmptyHint").visibility == View.VISIBLE)
            assertTrue((holderView("vcanBadge") as TextView).text.toString() == activity.getString(R.string.niplay_vehicle_vcan_inactive))

            // Partial cabin (seatbelts only, doors still null) expands grid without claiming "All closed".
            renderSignals(activity, VehicleSignals(seatbelts = listOf(1, 0)))
            assertTrue(holderView("cabinGridContainer").visibility == View.VISIBLE)
            assertTrue(holderView("cabinEmptyHint").visibility == View.GONE)
            assertTrue((holderView("doorAlertBadge") as TextView).text.toString() == activity.getString(R.string.niplay_vehicle_not_reported))
            assertTrue(hasTile(root, activity.getString(R.string.niplay_vehicle_belt_main), activity.getString(R.string.niplay_vehicle_belt_unfastened)))
            activity.finish()
        }
    }

    @Test
    fun showVehicleRendersCachedSnapshotImmediatelyAndClearsReferenceOnStartFailure() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val showVehicle = NiPlayActivity::class.java.getDeclaredMethod("showVehicle").apply { isAccessible = true }

            // First open fails because autosdk binder is absent -> vehicleSignals must be reset to null for future retry.
            showVehicle.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            val signalsField = NiPlayActivity::class.java.getDeclaredField("vehicleSignals").apply { isAccessible = true }
            assertTrue(signalsField.get(activity) == null)

            // Inject an active stubbed HsaeVehicleSignals with cached snapshot and verify showVehicle renders immediately.
            val stubSeam = object : HsaeVehicleSignals(
                ClassLoader.getSystemClassLoader(),
                activity,
                {},
                {},
            ) {
                override fun start(): Boolean = true
            }
            val latestField = HsaeVehicleSignals::class.java.getDeclaredField("latest").apply { isAccessible = true }
            latestField.set(stubSeam, VehicleSignals(speedKmh = 91))
            signalsField.set(activity, stubSeam)

            showVehicle.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(anyTextViewContains(content(activity), "91"))
            stubSeam.close()
            activity.finish()
        }
    }

    private fun renderSignals(activity: NiPlayActivity, signals: VehicleSignals) {
        if (field<Any>(activity, "currentPage").toString() != "VEHICLE") {
            NiPlayActivity::class.java.getDeclaredMethod("showVehicle").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
        }
        // Cancel the host-side startVehicleSignals() worker so its async failure callback cannot
        // overwrite the injected snapshot with renderVehicleUnavailable() mid-assertion.
        NiPlayActivity::class.java.getDeclaredMethod("stopVehicleSignals").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        // The vendor seam cannot start on the host, so a test feeds the snapshot the seam would report.
        NiPlayActivity::class.java.getDeclaredField("vehicleSignalsAvailable")
            .apply { isAccessible = true }.setBoolean(activity, true)
        NiPlayActivity::class.java.getDeclaredMethod("renderVehicle", VehicleSignals::class.java)
            .apply { isAccessible = true }.invoke(activity, signals)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun content(activity: NiPlayActivity): View =
        NiPlayActivity::class.java.getDeclaredField("vehicleContent")
            .apply { isAccessible = true }.get(activity) as View

    private fun textViews(root: View): List<TextView> {
        val result = mutableListOf<TextView>()
        if (root is TextView) result += root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) result += textViews(root.getChildAt(index))
        }
        return result
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NiPlayActivity, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun hasTile(root: View, label: String, value: String): Boolean {
        if (root is ViewGroup && root.childCount == 2) {
            val first = root.getChildAt(0) as? TextView
            val second = root.getChildAt(1) as? TextView
            if (first?.text?.toString() == label && second?.text?.toString() == value) return true
        }
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (hasTile(root.getChildAt(index), label, value)) return true
            }
        }
        return false
    }

    private fun anyTextViewContains(root: View, text: String): Boolean =
        textViews(root).any { it.text.toString().contains(text) }

    private fun findCardByTitle(root: ViewGroup, title: String): View? {
        for (index in 0 until root.childCount) {
            val row = root.getChildAt(index) as? ViewGroup ?: continue
            for (childIndex in 0 until row.childCount) {
                val card = row.getChildAt(childIndex)
                if (anyTextViewContains(card, title)) return card
            }
        }
        return null
    }
}
