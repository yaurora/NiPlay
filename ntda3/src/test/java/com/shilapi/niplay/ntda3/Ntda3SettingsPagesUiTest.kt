package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Connection and Display pages: what a driver selects, sees, and gets persisted. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3SettingsPagesUiTest {
    private val preferences get() = RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0)

    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @Test
    fun theReportedWirelessModeIsTheSelectedOption() {
        // The saved preference says Wi-Fi Direct; the session reports the car hotspot it really uses.
        preferences.edit().putString("transport", "WIRELESS").putString("wireless_mode", "WIFI_P2P").commit()
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            reportingSession(construction.constructed().last()).apply {
                `when`(reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
                `when`(reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)
            }
            openConnection(activity)

            assertTrue(option(activity, R.string.niplay_car_hotspot).isSelected)
            assertFalse(option(activity, R.string.niplay_wifi_direct).isSelected)
            assertFalse(option(activity, R.string.niplay_same_lan).isSelected)
            activity.finish()
        }
    }

    @Test
    fun aWiredSessionSelectsNoWirelessOption() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            reportingSession(construction.constructed().last()).apply {
                `when`(reportedTransport).thenReturn(CarPlayTransport.WIRED)
                `when`(reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
            }
            openConnection(activity)

            listOf(R.string.niplay_wifi_direct, R.string.niplay_car_hotspot, R.string.niplay_same_lan)
                .forEach { assertFalse(option(activity, it).isSelected) }
            activity.finish()
        }
    }

    @Test
    fun pickingAModeStartsItAndThePageRendersTheReportedMode() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().last())
            openConnection(activity)

            option(activity, R.string.niplay_car_hotspot).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(mockingDetails(session).invocations.none { it.method.name == "reconnect" })

            val connectionPage = NiPlayActivity::class.java.getDeclaredField("connectionPage")
                .apply { isAccessible = true }.get(activity) as ViewGroup
            findButton(connectionPage, activity.getString(R.string.niplay_start_carplay)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WirelessHotspotMode.MANUAL, reconnectArguments(construction)[3])

            // Once the engine runs in that mode, the page renders the session's report.
            `when`(session.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            `when`(session.reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)
            openConnection(activity)
            assertTrue(option(activity, R.string.niplay_car_hotspot).isSelected)
            assertFalse(option(activity, R.string.niplay_wifi_direct).isSelected)
            activity.finish()
        }
    }

    @Test
    fun theStartWithCarRowIsTappableAnywhereAndKeepsItsPersistence() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val switch = activity.startWithCarSwitch
            val row = switch.parent as ViewGroup

            assertEquals(activity.getString(R.string.niplay_start_with_car), switch.contentDescription)
            assertTrue(hasLabel(row, activity.getString(R.string.niplay_start_with_car)))
            assertTrue(hasLabel(row, activity.getString(R.string.settings_start_with_car_hint)))

            // Off by default: one tap opts in, the next opts back out, both persist.
            assertFalse(switch.isChecked)
            row.performClick()

            assertTrue(switch.isChecked)
            assertTrue(preferences.getBoolean("start_with_car", false))

            row.performClick()

            assertFalse(switch.isChecked)
            assertFalse(preferences.getBoolean("start_with_car", true))
            activity.finish()
        }
    }

    @Test
    fun theDiagnosticsEntryIsItsOwnSectionOnTheConnectionPage() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            openConnection(activity)
            val entry = findButton(activity.findViewById(android.R.id.content),
                activity.getString(R.string.settings_diagnostics_open))

            val header = entry.parent as ViewGroup
            assertTrue(hasLabel(header, activity.getString(R.string.settings_connection_choose_title)))
            assertFalse(hasLabel(header, activity.getString(R.string.niplay_car_hotspot)))
            assertFalse(hasLabel(header, activity.getString(R.string.settings_cluster_pane)))
            entry.performClick()
            val diagnosticsPage = NiPlayActivity::class.java.getDeclaredField("diagnosticsPage")
                .apply { isAccessible = true }.get(activity) as android.view.View
            assertEquals(android.view.View.VISIBLE, diagnosticsPage.visibility)
            activity.finish()
        }
    }

    @Test
    fun frameRateIsASegmentedChoiceThatNeverReconnects() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            openDisplay(activity)
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            assertTrue(findButton(root, activity.getString(R.string.settings_frame_rate_format, 30)).isSelected)
            assertFalse(findButton(root, activity.getString(R.string.settings_frame_rate_format, 60)).isSelected)

            findButton(root, activity.getString(R.string.settings_frame_rate_format, 60)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(60, Ntda3SettingsStore(activity).displayFps)
            assertTrue(findButton(root, activity.getString(R.string.settings_frame_rate_format, 60)).isSelected)
            assertFalse(findButton(root, activity.getString(R.string.settings_frame_rate_format, 30)).isSelected)
            assertTrue(anyTextViewContains(activity.findViewById(android.R.id.content),
                activity.getString(R.string.settings_frame_rate_note)))
            assertTrue(mockingDetails(construction.constructed().last()).invocations.none {
                it.method.name == "reconnect"
            })
            activity.finish()
        }
    }

    @Test
    fun segmentedSegmentsShareOneControlHeight() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val page = NiPlayActivity::class.java.getDeclaredField("displayPage")
                .apply { isAccessible = true }.get(activity) as View
            val width = activity.resources.displayMetrics.widthPixels
            page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            page.layout(0, 0, width, page.measuredHeight)

            val segments = listOf(R.string.settings_percent to 30, R.string.settings_percent to 55)
                .map { (format, value) ->
                    findButton(activity.findViewById(android.R.id.content), activity.getString(format, value))
                }
            val expected = (Ntda3UiTokens.CONTROL_HEIGHT * activity.resources.displayMetrics.density).toInt()
            assertEquals(expected, segments[0].measuredHeight)
            assertEquals(segments[0].measuredHeight, segments[1].measuredHeight)
            activity.finish()
        }
    }

    @Test
    fun cardChoicesShowTheirValueAndPersist() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            openDisplay(activity)
            val root = activity.findViewById<ViewGroup>(android.R.id.content)

            findButton(root, activity.getString(R.string.settings_percent, 50)).performClick()
            findButton(root, activity.getString(R.string.settings_percent, 80)).performClick()

            assertEquals(50, preferences.getInt("turn_card_opacity", 0))
            assertEquals(80, preferences.getInt("turn_card_size", 0))
            activity.finish()
        }
    }

    /** The real session always reports both; a mock needs them stubbed before the page renders. */
    private fun reportingSession(session: Ntda3CarPlaySession) = session.apply {
        `when`(reportedTransport).thenReturn(CarPlayTransport.WIRED)
        `when`(reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
    }

    private fun option(activity: NiPlayActivity, title: Int): Button =
        findButton(activity.findViewById(android.R.id.content), activity.getString(title))

    private fun openConnection(activity: NiPlayActivity) {
        findButton(activity.findViewById(android.R.id.content),
            activity.getString(R.string.niplay_connection_settings)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openDisplay(activity: NiPlayActivity) {
        findButton(activity.findViewById(android.R.id.content),
            activity.getString(R.string.niplay_display_settings)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun reconnectArguments(construction: org.mockito.MockedConstruction<*>): Array<Any?> {
        val session = construction.constructed().last()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (mockingDetails(session).invocations.none { it.method.name == "reconnect" } &&
            System.nanoTime() < deadline) Thread.sleep(10)
        return mockingDetails(session).invocations.last { it.method.name == "reconnect" }.arguments
    }

    private fun hasLabel(root: ViewGroup, text: String): Boolean {
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child is TextView && child !is CheckBox && child.text.toString() == text) return true
            if (child is ViewGroup && hasLabel(child, text)) return true
        }
        return false
    }

    private fun anyTextViewContains(root: View, text: String): Boolean {
        if (root is TextView && root.text.toString().contains(text)) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyTextViewContains(root.getChildAt(index), text)) return true
            }
        }
        return false
    }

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
