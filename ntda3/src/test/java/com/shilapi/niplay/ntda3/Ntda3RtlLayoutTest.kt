package com.shilapi.niplay.ntda3

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Right-to-left support is proven by measured geometry, not by having used the relative APIs:
 * an Arabic configuration must actually mirror a settings row and resolve START to the right edge.
 */
@RunWith(RobolectricTestRunner::class)
class Ntda3RtlLayoutTest {

    @Test
    @Config(qualifiers = "ar-rSA-w1280dp-h720dp")
    fun anArabicConfigurationMirrorsTheSettingsRow() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            assertEquals(View.LAYOUT_DIRECTION_RTL, view(activity, "displayPage").layoutDirection)
            val row = clusterPaneRow(activity)
            layoutRow(activity, row)
            val label = row.getChildAt(0)
            val control = row.getChildAt(1)
            assertTrue("the label moves to the right edge", label.left > control.left)
            assertTrue("the control moves to the left edge", control.right <= label.left)
            // marginEnd must resolve to the left side, so the gap still separates the two.
            assertEquals(dp(activity, Ntda3UiTokens.GAP_M), label.left - control.right)

            val option = optionButton(activity, R.string.niplay_car_hotspot)
            assertEquals(Gravity.RIGHT,
                Gravity.getAbsoluteGravity(option.gravity, View.LAYOUT_DIRECTION_RTL) and
                    Gravity.HORIZONTAL_GRAVITY_MASK)

            val clusterContentBtn = view(activity, "clusterContentButton") as Button
            val chevron = clusterContentBtn.compoundDrawablesRelative[2] as Ntda3DirectionDrawable
            assertEquals(Ntda3DirectionDrawable.Kind.CHEVRON, chevron.kind)
            assertEquals(true, chevron.rtl)

            val displayPage = view(activity, "displayPage") as ViewGroup
            val backLayer = ((displayPage.getChildAt(0) as ViewGroup).getChildAt(0) as Button)
                .background as android.graphics.drawable.LayerDrawable
            val backArrow = backLayer.getDrawable(1) as Ntda3DirectionDrawable
            assertEquals(Ntda3DirectionDrawable.Kind.BACK_ARROW, backArrow.kind)
            assertEquals(true, backArrow.rtl)
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "ar-rSA-w1280dp-h720dp")
    fun anArabicConfigurationMirrorsHeroPhoneCardAndPhonePickerDialog() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val phoneCard = view(activity, "overviewPhoneCard") as ViewGroup
            assertEquals(View.LAYOUT_DIRECTION_RTL, phoneCard.layoutDirection)
            layoutRow(activity, phoneCard)
            val phoneBadge = phoneCard.getChildAt(0)
            val phoneTextCol = phoneCard.getChildAt(1)
            val switchButton = phoneCard.getChildAt(2) as Button
            assertTrue("Phone badge moves to right edge in RTL", phoneBadge.left >= phoneTextCol.right)
            assertTrue("Switch pill moves to left edge in RTL", switchButton.right <= phoneTextCol.left)
            val switchChevron = switchButton.compoundDrawablesRelative[2] as Ntda3DirectionDrawable
            assertEquals(Ntda3DirectionDrawable.Kind.CHEVRON, switchChevron.kind)
            assertEquals(true, switchChevron.rtl)

            val snapshot = AnwBluetoothSnapshot(
                powered = true,
                connectedAddress = "90:B7:90:ED:99:8A",
                connectedName = "iPhone 16 Pro",
                pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone 16 Pro", 0)),
            )
            val picker = Ntda3PhoneChoices.let {
                NiPlayActivity::class.java.getDeclaredMethod(
                    "showPreferredPhoneDialog",
                    AnwBluetoothSnapshot::class.java,
                    Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }.invoke(activity, snapshot, true)
                NiPlayActivity::class.java.getDeclaredField("activePhonePickerDialog")
                    .apply { isAccessible = true }.get(activity) as Ntda3PhonePickerDialog
            }
            assertEquals(View.LAYOUT_DIRECTION_RTL, picker.rootView.layoutDirection)
            val dialogWidth = dp(activity, Ntda3UiTokens.PHONE_PICKER_MAX_WIDTH)
            picker.rootView.measure(
                View.MeasureSpec.makeMeasureSpec(dialogWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            picker.rootView.layout(0, 0, dialogWidth, picker.rootView.measuredHeight)
            val header = picker.rootView.getChildAt(0) as ViewGroup
            val headerTitleCol = header.getChildAt(0)
            val headerStatusPill = header.getChildAt(1)
            assertTrue("Dialog header title moves right of status pill in RTL", headerTitleCol.left >= headerStatusPill.right)

            val firstCard = findFirstPhoneCard(picker.rootView)!!
            val cardBadge = firstCard.getChildAt(0)
            val cardText = firstCard.getChildAt(1)
            val cardTrailing = firstCard.getChildAt(2)
            assertTrue("Picker card icon moves to right edge in RTL", cardBadge.left >= cardText.right)
            assertTrue("Picker card check/pill moves to left edge in RTL", cardTrailing.right <= cardText.left)

            picker.dismiss()
            activity.finish()
        }
    }

    private fun findFirstPhoneCard(root: View): ViewGroup? {
        if (root is ViewGroup && root.isClickable && root.childCount == 3 && root.getChildAt(0) is Ntda3PhoneIconBadge) {
            return root
        }
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findFirstPhoneCard(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    @Test
    @Config(qualifiers = "en-rUS-w1280dp-h720dp")
    fun anEnglishConfigurationKeepsTheControlAtTheEndEdge() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            assertEquals(View.LAYOUT_DIRECTION_LTR, view(activity, "displayPage").layoutDirection)
            val row = clusterPaneRow(activity)
            layoutRow(activity, row)
            val label = row.getChildAt(0)
            val control = row.getChildAt(1)
            assertTrue(control.left >= label.right)
            assertEquals(dp(activity, Ntda3UiTokens.GAP_M), control.left - label.right)

            val option = optionButton(activity, R.string.niplay_car_hotspot)
            assertEquals(Gravity.LEFT,
                Gravity.getAbsoluteGravity(option.gravity, View.LAYOUT_DIRECTION_LTR) and
                    Gravity.HORIZONTAL_GRAVITY_MASK)
            activity.finish()
        }
    }

    private fun dp(activity: NiPlayActivity, value: Int) =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun layoutRow(activity: NiPlayActivity, row: View) {
        val width = activity.resources.displayMetrics.widthPixels
        row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, width, row.measuredHeight)
    }

    private fun clusterPaneRow(activity: NiPlayActivity): ViewGroup {
        val switch = findCheckBox(view(activity, "displayPage"),
            activity.getString(R.string.settings_cluster_pane))
        return switch.parent as ViewGroup
    }

    private fun optionButton(activity: NiPlayActivity, title: Int): Button {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        findButton(root, activity.getString(R.string.niplay_connection_settings)).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return findButton(root, activity.getString(title))
    }

    private fun findCheckBox(root: View, description: String): CheckBox {
        if (root is CheckBox && root.contentDescription?.toString() == description) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findCheckBox(root.getChildAt(index), description) }
            }
        }
        throw AssertionError("Switch not found: $description")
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

    private fun view(activity: NiPlayActivity, name: String): View =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as View
}
