package com.shilapi.xcertplay

import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.BydAdbAccess
import com.shilapi.xcertplay.hud.BydFieldProbeResult
import com.shilapi.xcertplay.hud.BydFieldSource
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.hud.BydReadAddress
import com.shilapi.xcertplay.hud.BydVehicleCapabilities
import com.shilapi.xcertplay.hud.BydVehicleField
import com.shilapi.xcertplay.hud.BydVehicleFieldStore
import com.shilapi.xcertplay.hud.BydVehicleProbeOutcome
import com.shilapi.xcertplay.transport.VehicleGear
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** Compact/full and Arabic RTL screenshots of Advanced vehicle data at 1.5x font scale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BydVehicleDataScreenshotsTest {

    @Before
    fun clearPrefs() {
        val app = RuntimeEnvironment.getApplication()
        for (name in listOf("diplay_byd_outputs", "diplay_byd_vehicle_fields", "diplay_car_hotspot", "xcertplay_airplay", "diplay")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BydVehicleFieldStore.clearMemoryForTests()
    }

    @After
    fun tearDown() {
        BydVehicleFieldStore.clearMemoryForTests()
    }

    @Test
    fun advancedVehicleDataRendersCleanlyAcrossCompactFullAndRtlLayouts() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        activity.applicationInfo.flags = activity.applicationInfo.flags or ApplicationInfo.FLAG_SUPPORTS_RTL
        try {
            for ((filename, widthDp, spec) in listOf(
                Triple("compact-en-360dp", 360, "en-US" to false),
                Triple("compact-zh-800dp", 800, "zh-CN" to true),
                Triple("full-zh-1280dp", 1280, "zh-CN" to false),
                Triple("compact-ar-rtl-360dp", 360, "ar-SA" to false),
                Triple("full-ar-rtl-1280dp", 1280, "ar-SA" to false),
            )) {
                val (language, legacyWarning) = spec
                val locale = Locale.forLanguageTag(language)
                val config = Configuration(activity.resources.configuration).apply {
                    fontScale = 1.5f
                    screenWidthDp = widthDp
                    screenHeightDp = 720
                    setLocale(locale)
                    setLayoutDirection(locale)
                }
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(config, activity.resources.displayMetrics)

                configureState(activity, legacyWarning)
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutDirection = config.layoutDirection
                }
                DiPlayActivity::class.java.getDeclaredMethod("advancedVehicleDataSettings", LinearLayout::class.java)
                    .apply { isAccessible = true }.invoke(activity, container)

                if (language.startsWith("ar")) {
                    assertEquals(View.LAYOUT_DIRECTION_RTL, container.layoutDirection)
                }
                assertTrue(allViews(container).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.hide_advanced_vehicle_data)
                })

                val width = (widthDp * activity.resources.displayMetrics.density).toInt()
                container.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                container.layout(0, 0, width, container.measuredHeight)
                val bitmap = Bitmap.createBitmap(width, container.measuredHeight, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(DiPlayPalette.DARK.background)
                    container.draw(canvas)
                    val directory = File("build/reports/vehicle-data-ui").apply { mkdirs() }
                    val out = File(directory, "$filename.png")
                    FileOutputStream(out).use { output ->
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    }
                    assertTrue(out.isFile && out.length() > 0L)
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            activity.finish()
        }
    }

    private fun configureState(activity: DiPlayActivity, legacyWarning: Boolean) {
        ReflectionHelpers.setField(activity, "bydVehicleAdvancedExpanded", true)
        ReflectionHelpers.setField(activity, "adbAccessState", BydAdbAccess.State.READY)
        BydOutputSettings.setBatteryToIphone(activity, true)
        BydOutputSettings.setWheelSpeedToIphone(activity, true)
        AirPlayPersistence.saveBtSuspendDuringCarplay(activity, true)
        if (!legacyWarning) {
            BydOutputSettings.setLegacyVehicleProbe(activity, false)
            ReflectionHelpers.setField(activity, "pendingVehicleLostFields", emptySet<BydVehicleField>())
            ReflectionHelpers.setField(activity, "vehicleProbeOutcome", null)
            ReflectionHelpers.setField(
                activity,
                "defaultVehicleStatus",
                BydAdbAccess.Status(
                    state = BydAdbAccess.State.READY,
                    batteryPercent = 82.0,
                    rangeKm = 340,
                    speedKmh = 0.0,
                    gear = VehicleGear.PARK,
                ),
            )
            return
        }
        val caps = BydVehicleCapabilities(
            fields = mapOf(
                BydVehicleField.SPEED to BydFieldProbeResult(
                    BydVehicleField.SPEED, true, BydReadAddress(1013, 1, 7, BydFieldSource.FIRMWARE), 0.0),
                BydVehicleField.GEAR to BydFieldProbeResult(
                    BydVehicleField.GEAR, true, BydReadAddress(1011, 2, 5, BydFieldSource.FIRMWARE), 1.0),
                BydVehicleField.SOC to BydFieldProbeResult(
                    BydVehicleField.SOC, true, BydReadAddress(1014, 3, 7, BydFieldSource.FIRMWARE), 82.0),
                BydVehicleField.RANGE to BydFieldProbeResult(
                    BydVehicleField.RANGE, true, BydReadAddress(1014, 4, 5, BydFieldSource.FIRMWARE), 340.0),
                BydVehicleField.REMAINING_KWH to BydFieldProbeResult(
                    BydVehicleField.REMAINING_KWH, true, BydReadAddress(1005, 5, 7, BydFieldSource.FIRMWARE), 48.6),
                BydVehicleField.BMS_STATE to BydFieldProbeResult(
                    BydVehicleField.BMS_STATE, false, null, null, "unreadable"),
            ),
            catalogAvailable = true,
            firmwareKey = BydVehicleFieldStore.firmwareKey(),
        )
        BydVehicleFieldStore.save(activity, caps)
        BydOutputSettings.setLegacyVehicleProbe(activity, true)
        ReflectionHelpers.setField(activity, "pendingVehicleLostFields", setOf(BydVehicleField.BMS_STATE))
        ReflectionHelpers.setField(activity, "vehicleProbeOutcome", BydVehicleProbeOutcome(BydAdbAccess.State.READY, caps))
    }

    private fun allViews(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(allViews(view.getChildAt(i)))
    }
}
