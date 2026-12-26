package com.shilapi.niplay.ntda3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import java.io.File
import java.io.FileOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.GraphicsMode

/**
 * Renders full (1280x720), compact (800x480), and Arabic RTL settings pages at 1.5x font scale
 * using Robolectric native graphics so visual layout regressions can be reviewed offline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Ntda3UiScreenshotsTest {

    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @After
    fun resetFontScale() {
        RuntimeEnvironment.setFontScale(1.0f)
    }

    @Test
    @Config(sdk = [29], qualifiers = "en-rUS-w1280dp-h720dp")
    fun fullLayoutAtLargeFont() {
        RuntimeEnvironment.setFontScale(1.5f)
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            try {
                val snapshot = sampleBluetoothSnapshot()
                injectSnapshot(activity, snapshot)
                renderControls(activity, "overview-full-large-font.png")

                val picker = showPhonePicker(activity, snapshot)
                renderPhonePicker(activity, picker, "phone-picker-full-large-font.png")
                picker.dismiss()

                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                findButton(root, activity.getString(R.string.niplay_connection_settings)).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                renderControls(activity, "connection-full-large-font.png")

                findButton(root, activity.getString(R.string.settings_audio_title)).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                renderControls(activity, "audio-full-large-font.png")

                renderVehiclePage(activity, "vehicle-full-large-font.png")
            } finally {
                activity.finish()
            }
        }
    }

    @Test
    @Config(sdk = [29], qualifiers = "en-rUS-w800dp-h480dp")
    fun compactLayoutAtLargeFont() {
        RuntimeEnvironment.setFontScale(1.5f)
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            try {
                val snapshot = sampleBluetoothSnapshot()
                injectSnapshot(activity, snapshot)
                renderControls(activity, "overview-compact-large-font.png")

                val picker = showPhonePicker(activity, snapshot)
                renderPhonePicker(activity, picker, "phone-picker-compact-large-font.png")
                picker.dismiss()

                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                findButton(root, activity.getString(R.string.niplay_connection_settings)).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                renderControls(activity, "connection-compact-large-font.png")

                renderVehiclePage(activity, "vehicle-compact-large-font.png")
            } finally {
                activity.finish()
            }
        }
    }

    @Test
    @Config(sdk = [29], qualifiers = "ar-rSA-w1280dp-h720dp")
    fun arabicRtlDisplayLayoutAtLargeFont() {
        RuntimeEnvironment.setFontScale(1.5f)
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            try {
                val snapshot = sampleBluetoothSnapshot()
                injectSnapshot(activity, snapshot)
                val homePage = field<ViewGroup>(activity, "homePage")
                assertEquals(View.LAYOUT_DIRECTION_RTL, homePage.layoutDirection)
                renderControls(activity, "overview-rtl-ar-large-font.png")

                val picker = showPhonePicker(activity, snapshot)
                assertEquals(View.LAYOUT_DIRECTION_RTL, picker.rootView.layoutDirection)
                renderPhonePicker(activity, picker, "phone-picker-rtl-ar-large-font.png")
                picker.dismiss()

                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                findButton(root, activity.getString(R.string.niplay_display_settings)).performClick()
                shadowOf(Looper.getMainLooper()).idle()

                val displayPage = field<ViewGroup>(activity, "displayPage")
                assertEquals(View.LAYOUT_DIRECTION_RTL, displayPage.layoutDirection)
                renderControls(activity, "display-rtl-ar-large-font.png")

                val vehiclePage = field<ViewGroup>(activity, "vehiclePage")
                assertEquals(View.LAYOUT_DIRECTION_RTL, vehiclePage.layoutDirection)
                renderVehiclePage(activity, "vehicle-rtl-ar-large-font.png")
            } finally {
                activity.finish()
            }
        }
    }

    private fun sampleBluetoothSnapshot() = AnwBluetoothSnapshot(
        powered = true,
        connectedAddress = "90:B7:90:ED:99:8A",
        connectedName = "iPhone 16 Pro",
        pairedDevices = listOf(
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone 16 Pro", 0),
            AnwPairedDevice("74:29:59:A5:23:48", "iPhone 13", 0),
        ),
    )

    private fun injectSnapshot(activity: NiPlayActivity, snapshot: AnwBluetoothSnapshot) {
        NiPlayActivity::class.java.getDeclaredField("latestBluetoothSnapshot")
            .apply { isAccessible = true }.set(activity, snapshot)
        NiPlayActivity::class.java.getDeclaredMethod("refreshHomeTiles")
            .apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun showPhonePicker(activity: NiPlayActivity, snapshot: AnwBluetoothSnapshot): Ntda3PhonePickerDialog {
        NiPlayActivity::class.java.getDeclaredMethod(
            "showPreferredPhoneDialog",
            AnwBluetoothSnapshot::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(activity, snapshot, true)
        shadowOf(Looper.getMainLooper()).idle()
        return field<Ntda3PhonePickerDialog?>(activity, "activePhonePickerDialog")!!
    }

    private fun renderPhonePicker(activity: NiPlayActivity, picker: Ntda3PhonePickerDialog, filename: String) {
        val dm = activity.resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        val controls = field<ScrollView>(activity, "controls")
        val content = controls.getChildAt(0)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        content.layout(0, 0, width, maxOf(height, content.measuredHeight))

        val dialogWidth = minOf(
            width - ((Ntda3UiTokens.SCREEN_PADDING_H * dm.density).toInt() * 2),
            (Ntda3UiTokens.PHONE_PICKER_MAX_WIDTH * dm.density).toInt(),
        ).coerceAtLeast(1)
        val root = picker.rootView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(dialogWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST),
        )
        val dialogHeight = root.measuredHeight
        assertTrue("Dialog height $dialogHeight exceeds viewport $height", dialogHeight <= height)
        root.layout(0, 0, dialogWidth, dialogHeight)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Ntda3UiTokens.BACKGROUND)
            content.draw(canvas)
            canvas.drawColor(Color.argb((255 * 0.68f).toInt(), 0, 0, 0))
            canvas.save()
            canvas.translate((width - dialogWidth) / 2f, (height - dialogHeight) / 2f)
            root.draw(canvas)
            canvas.restore()
            val directory = File("build/reports/niplay-ui").apply { mkdirs() }
            val outFile = File(directory, filename)
            FileOutputStream(outFile).use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            assertTrue("Expected non-empty render at ${outFile.path}", outFile.isFile && outFile.length() > 0L)
        } finally {
            bitmap.recycle()
        }
    }

    private fun renderVehiclePage(activity: NiPlayActivity, filename: String) {
        NiPlayActivity::class.java.getDeclaredMethod("showVehicle").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        NiPlayActivity::class.java.getDeclaredMethod("stopVehicleSignals").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        NiPlayActivity::class.java.getDeclaredField("vehicleSignalsAvailable")
            .apply { isAccessible = true }.setBoolean(activity, true)
        NiPlayActivity::class.java.getDeclaredMethod("renderVehicle", VehicleSignals::class.java)
            .apply { isAccessible = true }.invoke(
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
                    vehicleType = 9,
                    mcuType = 4,
                    bspType = 2,
                    cameraType = "0",
                    eqPin = "3",
                    hardwareConfig = VehicleHardwareConfig(
                        hasBose = false, speakerCount = 4, hasAvm = false, hasRvm = true, usbPortCount = 2, hasMcan = true,
                    ),
                    headUnitTelemetry = HeadUnitTelemetry(
                        cpuTempC = 47.5f,
                        cpuFreqMhz = 996,
                        cpuGovernor = "interactive",
                        memUsedMb = 512,
                        memTotalMb = 1024,
                        storageUsedMb = 1480,
                        storageTotalMb = 4096,
                        uptimeSeconds = 3725L,
                        loadAvg1m = 0.72f,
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
                        cpuSw = "CPU-SW-1",
                        bt = "BT-1",
                        hmiSw = "HMI-1",
                        cpld = "CPLD-1",
                        vrResource = "IFLY-V2",
                        osBuild = "NTDA3-4.4.2",
                    ),
                ),
            )
        shadowOf(Looper.getMainLooper()).idle()
        renderControls(activity, filename)
    }

    private fun renderControls(activity: NiPlayActivity, filename: String) {
        val controls = field<ScrollView>(activity, "controls")
        val content = controls.getChildAt(0)
        val width = activity.resources.displayMetrics.widthPixels
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val height = maxOf(activity.resources.displayMetrics.heightPixels, content.measuredHeight)
        content.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Ntda3UiTokens.BACKGROUND)
            content.draw(canvas)
            val directory = File("build/reports/niplay-ui").apply { mkdirs() }
            val outFile = File(directory, filename)
            FileOutputStream(outFile).use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            assertTrue("Expected non-empty render at ${outFile.path}", outFile.isFile && outFile.length() > 0L)
        } finally {
            bitmap.recycle()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NiPlayActivity, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }
}
