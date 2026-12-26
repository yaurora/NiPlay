package com.shilapi.xcertplay

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HomeCompactLayoutTest {
    @Config(qualifiers = "en-w900dp-h400dp-land")
    @Test fun compactLandscapeKeepsWirelessAndUsbInSeparateColumns() {
        verifyCompactArrangement(landscape = true)
    }

    @Config(qualifiers = "en-w400dp-h900dp-port")
    @Test fun compactPortraitStacksWirelessBeforeUsb() {
        verifyCompactArrangement(landscape = false)
    }

    private fun verifyCompactArrangement(landscape: Boolean) {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        val config = activity.resources.configuration
        val width = (config.screenWidthDp * metrics.density).toInt()
        val height = (config.screenHeightDp * metrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        fun text(id: Int) = descendants(root).filterIsInstance<TextView>()
            .single { it.text == activity.getString(id) }
        val connect = text(R.string.connect_phone)
        val usb = text(R.string.connect_with_usb)
        val connectPosition = IntArray(2).also(connect::getLocationOnScreen)
        val usbPosition = IntArray(2).also(usb::getLocationOnScreen)
        if (landscape) assertTrue(usbPosition[0] >= connectPosition[0] + connect.width)
        else assertTrue(usbPosition[1] >= connectPosition[1] + connect.height)
        assertTrue(text(R.string.car_home).visibility == View.VISIBLE)
        assertFalse(descendants(root).filterIsInstance<TextView>().any {
            it.text == activity.getString(R.string.a_familiar_drive) ||
                it.text == activity.getString(R.string.plug_your_iphone_into_a_usb_data_port_allow_carplay_when_y)
        })
        controller.pause().stop().destroy()
    }

    @Config(qualifiers = "en-w2667dp-h1333dp")
    @Test fun fullSizeMultiWindowKeepsTheFullHome() {
        assertFalse(homeIsCompact(multiWindow = true))
    }

    @Config(qualifiers = "en-w1333dp-h400dp")
    @Test fun shortWindowUsesTheCompactHome() {
        assertTrue(homeIsCompact(multiWindow = true))
    }

    @Config(qualifiers = "en-w500dp-h800dp")
    @Test fun narrowWindowUsesTheCompactHome() {
        assertTrue(homeIsCompact(multiWindow = false))
    }

    @Config(qualifiers = "en-w1280dp-h720dp-land")
    @Test fun wideHomeIntegratesAppearanceAndCarHomeInFlushBentoGrid() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        val width = (1280 * metrics.density).toInt()
        val height = (720 * metrics.density).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, width, height)

        val appearance = descendants(root).first { it.tag == "app_appearance_button" }
        val usb = descendants(root).filterIsInstance<TextView>().single { it.text == activity.getString(R.string.connect_with_usb) }
        val settings = descendants(root).filterIsInstance<TextView>().single { it.text == activity.getString(R.string.settings) }
        val carHome = descendants(root).filterIsInstance<TextView>().single { it.text == activity.getString(R.string.car_home) }
        val connect = descendants(root).filterIsInstance<TextView>().single { it.text == activity.getString(R.string.connect_phone) }
        val usbCard = usb.parent as View
        val settingsCard = settings.parent as View
        val carHomeCard = carHome.parent as View
        val connectLoc = IntArray(2).also(connect::getLocationOnScreen)
        val usbCardLoc = IntArray(2).also(usbCard::getLocationOnScreen)
        val settingsCardLoc = IntArray(2).also(settingsCard::getLocationOnScreen)
        val appearanceLoc = IntArray(2).also(appearance::getLocationOnScreen)
        val carHomeCardLoc = IntArray(2).also(carHomeCard::getLocationOnScreen)
        assertTrue(usbCardLoc[0] > connectLoc[0])
        assertTrue(settingsCardLoc[0] > usbCardLoc[0])
        assertEquals(usbCardLoc[1], settingsCardLoc[1])
        assertEquals(usbCard.height, settingsCard.height)
        assertTrue(appearanceLoc[0] > connectLoc[0])
        assertTrue(carHomeCardLoc[0] > appearanceLoc[0])
        assertEquals(appearanceLoc[1], carHomeCardLoc[1])
        assertEquals(appearance.height, carHomeCard.height)
        assertTrue(appearanceLoc[1] >= usbCardLoc[1] + usbCard.height)
        assertTrue(appearance.isClickable)
        assertEquals(View.VISIBLE, carHome.visibility)
        controller.pause().stop().destroy()
    }

    private fun homeIsCompact(multiWindow: Boolean): Boolean {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).setup().get()
        shadowOf(activity).setInMultiWindowMode(multiWindow)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "render")
        val hero = activity.getString(R.string.a_familiar_drive)
        return descendants(activity.window.decorView).filterIsInstance<TextView>().none { it.text == hero }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
