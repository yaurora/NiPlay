package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.hud.ClusterTurnCardView
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.withSettings
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3ClusterPaneVisibilityTest {
    private val preferences get() = RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0)

    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @Test
    fun theClusterPaneRowTogglesVisibilityAndPersistence() {
        val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
        val pane = view(activity, "clusterPane")
        val switch = clusterPaneSwitch(activity)
        val row = switch.parent as ViewGroup
        assertTrue(switch.isChecked)

        // The whole row is the touch target, not only the box.
        row.performClick()

        assertEquals(View.GONE, pane.visibility)
        assertFalse(switch.isChecked)
        assertFalse(Ntda3SettingsStore(activity).clusterVisible)

        switch.performClick()

        assertEquals(View.VISIBLE, pane.visibility)
        assertTrue(Ntda3SettingsStore(activity).clusterVisible)
        activity.finish()
    }

    @Test
    fun hiddenClusterChoiceIsRestoredOnNextActivity() {
        val first = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
        clusterPaneSwitch(first).performClick()
        first.finish()

        val recreated = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

        assertEquals(View.GONE, view(recreated, "clusterPane").visibility)
        assertFalse(clusterPaneSwitch(recreated).isChecked)
        recreated.finish()
    }

    @Test
    fun cardPositionCyclesAndPersistsBothCoordinates() {
        val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

        // The saved position joins the rotation, so the cycle walks every real candidate and returns.
        listOf(76 to 30, 20 to 25, 50 to 25, 80 to 25, 30 to 60, 70 to 60).forEach { (x, y) ->
            findButton(activity.findViewById(android.R.id.content), cardPositionText(activity, x, y)).performClick()
        }

        assertEquals(76, preferences.getInt("turn_card_x", 0))
        assertEquals(30, preferences.getInt("turn_card_y", 0))
        activity.finish()
    }

    @Test
    fun failedOfficialContentSwitchKeepsCurrentGuidance() {
        val mockAnswer = withSettings().defaultAnswer { invocation ->
            when (invocation.method.name) {
                "isCarPlayActive" -> true
                "showClusterContent" -> {
                    (invocation.arguments[1] as (Boolean) -> Unit).invoke(false)
                    null
                }
                else -> null
            }
        }
        mockConstruction(Ntda3CarPlaySession::class.java, mockAnswer).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val card = view(activity, "turnCard") as ClusterTurnCardView
            card.setGuidance(ClusterTurnGuidance(3, 0, 100, "Road"))
            assertEquals(View.VISIBLE, card.visibility)

            // Live switch refused by an active session keeps the label, guidance, and saved store unchanged.
            val contentButton = findButton(activity.findViewById(android.R.id.content), clusterContentText(activity,
                CarPlayClusterDisplay.Content.MAP))
            contentButton.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.VISIBLE, card.visibility)
            assertEquals(clusterContentText(activity, CarPlayClusterDisplay.Content.MAP),
                contentButton.text.toString())
            assertEquals(CarPlayClusterDisplay.Content.MAP, Ntda3SettingsStore(activity).clusterContent)
            activity.finish()
        }
    }

    @Test
    fun successfulOfficialContentSwitchHidesCustomCard() {
        val settings = withSettings().defaultAnswer { invocation ->
            when (invocation.method.name) {
                "isCarPlayActive" -> true
                "showClusterContent" -> {
                    (invocation.arguments[1] as (Boolean) -> Unit).invoke(true)
                    null
                }
                else -> null
            }
        }
        mockConstruction(Ntda3CarPlaySession::class.java, settings).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val guidance = ClusterTurnGuidance(3, 0, 100, "Road")
            NiPlayActivity::class.java.getDeclaredField("latestTurnGuidance").apply { isAccessible = true }
                .set(activity, guidance)
            val card = view(activity, "turnCard") as ClusterTurnCardView
            card.setGuidance(guidance)

            findButton(activity.findViewById(android.R.id.content), clusterContentText(activity,
                CarPlayClusterDisplay.Content.MAP)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.GONE, card.visibility)
            assertEquals(CarPlayClusterDisplay.Content.TURN_CARD, Ntda3SettingsStore(activity).clusterContent)
            activity.finish()
        }
    }

    @Test
    fun offlineClusterContentPreselectionPersistsForNextSessionStart() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val contentButton = findButton(activity.findViewById(android.R.id.content),
                clusterContentText(activity, CarPlayClusterDisplay.Content.MAP))

            contentButton.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(clusterContentText(activity, CarPlayClusterDisplay.Content.TURN_CARD),
                contentButton.text.toString())
            assertEquals(CarPlayClusterDisplay.Content.TURN_CARD, Ntda3SettingsStore(activity).clusterContent)
            activity.finish()
        }
    }

    @Test
    fun hidingClusterPaneKeepsDetachedTurnCardVisible() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val card = view(activity, "turnCard") as ClusterTurnCardView
            card.setGuidance(ClusterTurnGuidance(3, 0, 100, "Road"))
            assertEquals(View.VISIBLE, card.visibility)

            clusterPaneSwitch(activity).performClick()

            assertEquals(View.GONE, view(activity, "clusterPane").visibility)
            assertEquals(View.VISIBLE, card.visibility)
            activity.finish()
        }
    }

    @Test
    fun updateTurnCardGatesOnClusterVisibleSkipsHiddenTileUpdatesAndRestoresLogsOnRebuild() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val guidance = ClusterTurnGuidance(3, 0, 100, "Main St")
            NiPlayActivity::class.java.getDeclaredField("latestTurnGuidance").apply { isAccessible = true }
                .set(activity, guidance)
            NiPlayActivity::class.java.getDeclaredField("currentClusterContent").apply { isAccessible = true }
                .set(activity, CarPlayClusterDisplay.Content.MAP_WITH_CUSTOM_CARD)
            val card = view(activity, "turnCard") as ClusterTurnCardView

            // Turning cluster off triggers updateTurnCard() so detached turnCard hides once posted work runs.
            val setCluster = NiPlayActivity::class.java
                .getDeclaredMethod("setClusterVisible", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            setCluster.invoke(activity, false)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, card.visibility)

            // Re-enabling cluster restores turnCard guidance cleanly.
            setCluster.invoke(activity, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, card.visibility)

            // Hidden overlay defers refreshHomeTiles() via homeTilesDirty and flushes upon openPage().
            val hideSettings = NiPlayActivity::class.java.getDeclaredMethod("hideSettings").apply { isAccessible = true }
            hideSettings.invoke(activity)
            val refreshHome = NiPlayActivity::class.java.getDeclaredMethod("refreshHomeTiles").apply { isAccessible = true }
            refreshHome.invoke(activity)
            val dirtyField = NiPlayActivity::class.java.getDeclaredField("homeTilesDirty").apply { isAccessible = true }
            assertTrue(dirtyField.getBoolean(activity))

            val showHome = NiPlayActivity::class.java.getDeclaredMethod("showHome").apply { isAccessible = true }
            showHome.invoke(activity)
            assertFalse(dirtyField.getBoolean(activity))

            // rebuildSettingsOverlayInPlace preserves statusView diagnostic log text.
            @Suppress("UNCHECKED_CAST")
            val diagList = NiPlayActivity::class.java.getDeclaredField("probeDiagnostics")
                .apply { isAccessible = true }.get(activity) as MutableList<String>
            diagList += "probe line preserved"
            val rebuild = NiPlayActivity::class.java
                .getDeclaredMethod("rebuildSettingsOverlayInPlace", NiPlayActivity::class.java.getDeclaredClasses().first { it.simpleName == "Page" })
                .apply { isAccessible = true }
            val pageDiagnostics = NiPlayActivity::class.java.getDeclaredClasses()
                .first { it.simpleName == "Page" }.enumConstants!!
                .first { it.toString() == "DIAGNOSTICS" }
            rebuild.invoke(activity, pageDiagnostics)
            val rebuiltStatus = view(activity, "statusView") as TextView
            assertTrue(rebuiltStatus.text.toString().contains("probe line preserved"))

            activity.finish()
        }
    }

    private fun clusterPaneSwitch(activity: NiPlayActivity): CheckBox {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        return findCheckBox(root, activity.getString(R.string.settings_cluster_pane))
            ?: throw AssertionError("Cluster pane switch not found")
    }

    private fun clusterContentText(activity: NiPlayActivity, content: CarPlayClusterDisplay.Content) =
        activity.getString(R.string.settings_value_format,
            activity.getString(R.string.niplay_cluster_content),
            activity.getString(when (content) {
                CarPlayClusterDisplay.Content.MAP -> R.string.settings_cluster_content_map
                CarPlayClusterDisplay.Content.TURN_CARD -> R.string.settings_cluster_content_turn_card
                else -> R.string.settings_cluster_content_instruments
            }))

    private fun cardPositionText(activity: NiPlayActivity, x: Int, y: Int) =
        activity.getString(R.string.settings_value_format,
            activity.getString(R.string.niplay_card_position),
            activity.getString(R.string.settings_card_position_format, x, y))

    private fun view(activity: NiPlayActivity, field: String): View =
        NiPlayActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.get(activity) as View

    private fun findCheckBox(root: View, description: String): CheckBox? {
        if (root is CheckBox && root.contentDescription?.toString() == description) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findCheckBox(root.getChildAt(index), description)?.let { return it }
            }
        }
        return null
    }

    private fun findButton(root: View, text: String): Button =
        findButtonOrNull(root, text) ?: throw AssertionError("Button not found: $text")

    private fun findButtonOrNull(root: View, text: String): Button? {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findButtonOrNull(root.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }
}
