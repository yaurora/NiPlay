package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.SurfaceView
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import org.junit.Assert.assertEquals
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

/** The preview is labelled as a placeholder: it must never look like a live CarPlay session. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3PreviewUiTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun thePreviewSaysItIsADemoWithNoLiveSessionAndOwnsNoSurface() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            openPreview(activity)
            val page = view(activity, "previewPage")

            assertEquals(View.VISIBLE, page.visibility)
            assertTrue(anyTextViewContains(page, activity.getString(R.string.settings_preview_demo)))
            assertTrue(anyTextViewContains(page, activity.getString(R.string.settings_preview_note)))
            assertTrue(anyTextViewContains(page, activity.getString(R.string.settings_preview_main)))
            assertTrue(anyTextViewContains(page, activity.getString(R.string.settings_preview_turn_card)))
            assertFalse("a preview must not own a video surface", anySurface(page))
            activity.finish()
        }
    }

    @Test
    fun thePreviewClusterStateIsReadOnlyAndCarriesNoSecondControl() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            openPreview(activity)
            val page = view(activity, "previewPage")

            assertTrue("the cluster setting must not be duplicated on the preview",
                findCheckBoxOrNull(page, activity.getString(R.string.settings_cluster_pane)) == null)
            assertTrue(anyTextViewContains(page, clusterStateText(activity, visible = true)))
            assertTrue(anyTextViewContains(page,
                activity.getString(R.string.settings_preview_change_in_display)))
            activity.finish()
        }
    }

    @Test
    fun thePreviewFollowsTheDisplaySettingAfterItChanges() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            openDisplay(activity)
            findCheckBox(view(activity, "displayPage"), activity.getString(R.string.settings_cluster_pane))
                .performClick()
            shadowOf(Looper.getMainLooper()).idle()

            openPreview(activity)
            val page = view(activity, "previewPage")

            assertTrue(anyTextViewContains(page, clusterStateText(activity, visible = false)))
            assertEquals(View.GONE, view(activity, "previewCluster").visibility)
            assertEquals(View.GONE, view(activity, "clusterPane").visibility)
            assertFalse(Ntda3SettingsStore(activity).clusterVisible)
            activity.finish()
        }
    }

    private fun clusterStateText(activity: NiPlayActivity, visible: Boolean) =
        activity.getString(R.string.settings_value_format,
            activity.getString(R.string.settings_cluster_pane),
            activity.getString(if (visible) R.string.settings_cluster_shown else R.string.settings_cluster_hidden))

    private fun openPreview(activity: NiPlayActivity) {
        findButton(activity.findViewById(android.R.id.content),
            activity.getString(R.string.settings_preview_title)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openDisplay(activity: NiPlayActivity) {
        findButton(activity.findViewById(android.R.id.content),
            activity.getString(R.string.niplay_display_settings)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun view(activity: NiPlayActivity, field: String): View =
        NiPlayActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.get(activity) as View

    private fun anySurface(root: View): Boolean {
        if (root is SurfaceView) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) if (anySurface(root.getChildAt(index))) return true
        }
        return false
    }

    private fun findCheckBoxOrNull(root: View, description: String): CheckBox? {
        if (root is CheckBox && root.contentDescription?.toString() == description) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findCheckBoxOrNull(root.getChildAt(index), description)?.let { return it }
            }
        }
        return null
    }

    private fun findCheckBox(root: View, description: String): CheckBox =
        findCheckBoxOrNull(root, description) ?: throw AssertionError("Switch not found: $description")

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
