package com.shilapi.niplay.ntda3

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The 800x480 class of display must stack wide blocks instead of squeezing them; the 1280x720
 * baseline keeps its columns. Measured at the view boundary, not assumed from the code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3ResponsiveLayoutTest {

    @Test
    @Config(qualifiers = "w800dp-h480dp")
    fun theVehicleReadingsStackOnTheCompactTarget() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val row = layoutMetricRow(activity, VehicleSignals(speedKmh = 87, engineRpm = 1750.5f, gear = 4))
            val blocks = row.children()

            assertEquals(3, blocks.size)
            blocks.forEach { assertEquals("a stacked reading takes the full width", row.width, it.width) }
            assertTrue(blocks[1].top >= blocks[0].bottom)
            assertTrue(blocks[2].top >= blocks[1].bottom)
            assertNoReadingsAreClipped(blocks)
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "w480dp-h800dp")
    fun anEvenSmallerWindowAlsoStacksTheVehicleReadings() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val row = layoutMetricRow(activity, VehicleSignals(speedKmh = 87))
            val blocks = row.children()

            blocks.forEach { assertEquals(row.width, it.width) }
            assertTrue(blocks[1].top >= blocks[0].bottom)
            activity.finish()
        }
    }

    @Test
    fun theVehicleReadingsStayInThreeColumnsOnTheBaseline() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val row = layoutMetricRow(activity, VehicleSignals(speedKmh = 87, engineRpm = 1750.5f, gear = 4))
            val blocks = row.children()

            assertTrue(blocks[0].right <= blocks[1].left)
            assertTrue(blocks[1].right <= blocks[2].left)
            assertEquals(0, blocks[0].top)
            assertNoReadingsAreClipped(blocks)
            activity.finish()
        }
    }

    @Test
    fun pairedBentoVehicleCardsShareEqualHeightOnTheBaseline() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            layoutMetricRow(activity, VehicleSignals(
                speedKmh = 64,
                doors = listOf(true, false, false, true, false),
                tpms = listOf(230, 235, 228, 229),
                seatbelts = listOf(1, 0),
                reverseState = 0,
                handbrakeState = 0,
                parkState = 1,
                turnLight = 2,
                diagnoseLights = 5,
                accOn = true,
                ignitionOn = true,
                keyLeftCar = false,
                safetyLockEnabled = true,
            ))

            val content = field(activity, "vehicleContent") as ViewGroup
            val width = activity.resources.displayMetrics.widthPixels
            content.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            content.layout(0, 0, width, content.measuredHeight)

            for (rowIndex in 1..5) {
                val row = content.getChildAt(rowIndex) as ViewGroup
                assertEquals(
                    "paired Bento row $rowIndex cards must share equal height",
                    row.getChildAt(0).height,
                    row.getChildAt(1).height,
                )
            }
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h480dp")
    fun thePreviewStacksMainAndClusterOnTheCompactTarget() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val (row, main, cluster) = layoutPreview(activity)

            assertEquals(row.width, main.width)
            assertEquals(row.width, cluster.width)
            assertTrue(cluster.top >= main.bottom)
            activity.finish()
        }
    }

    @Test
    fun thePreviewKeepsTheTwoToOneSplitOnTheBaseline() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val (row, main, cluster) = layoutPreview(activity)

            assertTrue(main.right <= cluster.left)
            assertTrue("the main pane keeps the larger share", main.width > cluster.width)
            assertEquals(0, main.top)
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h480dp")
    fun theStatusLineKeepsRoomToWrapLongMessages() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val line = NiPlayActivity::class.java.getDeclaredField("diagnosticStatusLine")
                .apply { isAccessible = true }.get(activity) as TextView
            val long = "CarPlay could not start. Check the connection and try again. " +
                "Technical detail: iAP2 control channel ended before the AirPlay session came up"

            NiPlayActivity::class.java.getDeclaredMethod("showDiagnostic", String::class.java)
                .apply { isAccessible = true }.invoke(activity, long)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(long, line.text.toString())
            assertEquals(3, line.maxLines)
            assertFalse("the line must be allowed to wrap", line.maxLines == 1)
            activity.finish()
        }
    }

    private fun layoutMetricRow(activity: NiPlayActivity, signals: VehicleSignals): ViewGroup {
        NiPlayActivity::class.java.getDeclaredMethod("showVehicle").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        NiPlayActivity::class.java.getDeclaredField("vehicleSignalsAvailable")
            .apply { isAccessible = true }.setBoolean(activity, true)
        NiPlayActivity::class.java.getDeclaredMethod("renderVehicle", VehicleSignals::class.java)
            .apply { isAccessible = true }.invoke(activity, signals)
        shadowOf(Looper.getMainLooper()).idle()

        val row = field(activity, "metricBlocks") as ViewGroup
        val width = activity.resources.displayMetrics.widthPixels
        row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, width, row.measuredHeight)
        return row
    }

    private fun layoutPreview(activity: NiPlayActivity): Triple<ViewGroup, View, View> {
        val row = field(activity, "previewRow") as ViewGroup
        val width = activity.resources.displayMetrics.widthPixels
        row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, width, row.measuredHeight)
        return Triple(row, row.getChildAt(0), row.getChildAt(1))
    }

    /** A 34sp reading must fit the column it lives in: measured at its natural width, no ellipsis. */
    private fun assertNoReadingsAreClipped(blocks: List<View>) {
        blocks.forEach { block ->
            val value = (block as ViewGroup).getChildAt(1)
            value.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertTrue("reading does not fit its column", value.measuredWidth <= block.width)
        }
    }

    private fun ViewGroup.children(): List<View> = (0 until childCount).map { getChildAt(it) }

    private fun field(activity: NiPlayActivity, name: String): View =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as View

    @Test
    fun manifestDeclaresConfigChangesSoRotationAndUiModeKeepCarPlaySessionAlive() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            @Suppress("DEPRECATION")
            val info = activity.packageManager.getActivityInfo(activity.componentName, 0)
            val flags = info.configChanges
            val requiredFlags = ActivityInfo.CONFIG_ORIENTATION or
                ActivityInfo.CONFIG_SCREEN_SIZE or
                ActivityInfo.CONFIG_SCREEN_LAYOUT or
                ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
                ActivityInfo.CONFIG_UI_MODE or
                ActivityInfo.CONFIG_KEYBOARD or
                ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
                ActivityInfo.CONFIG_NAVIGATION
            assertEquals(requiredFlags, flags and requiredFlags)
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, info.screenOrientation)
            activity.finish()
        }
    }

    @Test
    fun configurationChangeRebuildsOverlayInPlaceWithoutDisconnectingActiveCarPlay() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            `when`(session.isCarPlayActive).thenReturn(true)
            `when`(session.setNightMode(false)).thenReturn(true)
            `when`(session.setNightMode(true)).thenReturn(true)

            val controls = field(activity, "controls")
            controls.visibility = View.GONE

            activity.resources.displayMetrics.widthPixels = 720
            activity.resources.displayMetrics.heightPixels = 1280
            val rotatedConfig = Configuration(activity.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_PORTRAIT
            }
            activity.onConfigurationChanged(rotatedConfig)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.GONE, field(activity, "controls").visibility)
            val lifecycleCalls = mockingDetails(session).invocations
                .map { it.method.name }
                .filter { it in setOf("close", "reconnect", "forceReconnect") }
            assertTrue("unexpected teardown/reconnect calls on rotation: $lifecycleCalls", lifecycleCalls.isEmpty())
            activity.finish()
        }
    }
}
