package com.shilapi.niplay.ntda3

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3DrivingUiTest {
    @Before fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun firstFrameFromDecoderThreadHidesOverlayOnUiThread() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val callback = { millis: Long ->
                NiPlayActivity::class.java.getDeclaredMethod("showFirstFrame", Long::class.java)
                    .apply { isAccessible = true }.invoke(activity, millis)
            }
            Thread { callback(1L) }.apply { start(); join() }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.GONE, settingsOverlay(activity).visibility)
            activity.finish()
        }
    }

    @Test
    fun noSessionBackDoesNotRevealABlankScreen() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            activity.onKeyDown(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            activity.onKeyUp(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))

            assertEquals(View.VISIBLE, settingsOverlay(activity).visibility)
            activity.finish()
        }
    }

    @Test
    fun pageActionDiagnosticKeepsThePageTheDriverIsOn() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            NiPlayActivity::class.java.getDeclaredMethod("showConnection")
                .apply { isAccessible = true }.invoke(activity)
            NiPlayActivity::class.java.getDeclaredMethod("showDiagnostic", String::class.java)
                .apply { isAccessible = true }.invoke(activity, "Same LAN: Enter the router name")
            shadowOf(Looper.getMainLooper()).idle()

            val home = NiPlayActivity::class.java.getDeclaredField("homePage")
                .apply { isAccessible = true }.get(activity) as View
            val connection = NiPlayActivity::class.java.getDeclaredField("connectionPage")
                .apply { isAccessible = true }.get(activity) as View
            val status = NiPlayActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as android.widget.TextView
            assertEquals(View.VISIBLE, connection.visibility)
            assertEquals(View.GONE, home.visibility)
            assertTrue(status.text.toString().contains("Same LAN: Enter the router name"))
            activity.finish()
        }
    }

    @Test
    fun settingsCanBeDismissedWithoutTouchingTheController() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            `when`(construction.constructed().single().isCarPlayActive).thenReturn(true)
            NiPlayActivity::class.java.getDeclaredMethod("showFirstFrame", Long::class.java)
                .apply { isAccessible = true }.invoke(activity, 1L)
            NiPlayActivity::class.java.getDeclaredMethod("showSettings")
                .apply { isAccessible = true }.invoke(activity)

            assertEquals(View.VISIBLE, settingsOverlay(activity).visibility)
            activity.onKeyDown(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            activity.onKeyUp(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))

            assertEquals(View.GONE, settingsOverlay(activity).visibility)
            assertTrue(mockingDetails(construction.constructed().single()).invocations.none {
                it.method.name == "sendKnob" || it.method.name == "close"
            })
            activity.finish()
        }
    }

    @Test
    fun handledSettingsGestureDoesNotResumeTouches() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val handle = NiPlayActivity::class.java.getDeclaredMethod("handleSettingsGesture", android.view.MotionEvent::class.java)
                .apply { isAccessible = true }
            NiPlayActivity::class.java.getDeclaredMethod("showFirstFrame", Long::class.java)
                .apply { isAccessible = true }.invoke(activity, 1L)
            val down = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 0f, 0f, 0)
            val move = android.view.MotionEvent.obtain(0, 1, android.view.MotionEvent.ACTION_MOVE, 0f, 150f, 0)
            NiPlayActivity::class.java.getDeclaredField("settingsGestureActive")
                .apply { isAccessible = true }.setBoolean(activity, true)
            NiPlayActivity::class.java.getDeclaredField("settingsGestureDownY")
                .apply { isAccessible = true }.setFloat(activity, 0f)

            assertTrue(handle.invoke(activity, move) as Boolean)
            assertTrue(handle.invoke(activity, move) as Boolean)

            assertTrue(mockingDetails(construction.constructed().single()).invocations.count {
                it.method.name == "sendTouch"
            } == 1)
            down.recycle(); move.recycle(); activity.finish()
        }
    }

    @Test
    fun runningWiredControllerDoesNotStartAgainOnReplug() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().single()
            `when`(session.isWiredControllerRunning).thenReturn(true)
            val device = mock(UsbDevice::class.java)
            `when`(device.vendorId).thenReturn(IphoneUsbMatcher.APPLE_VENDOR_ID)
            val attach = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

            NiPlayActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                .apply { isAccessible = true }.invoke(activity, attach)

            assertTrue(mockingDetails(session).invocations.none { it.method.name == "reconnect" })
            activity.finish()
        }
    }

    @Test
    fun siriButtonQueuesTheRequestWithoutPromisingDelivery() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().single()
            `when`(session.requestSiri()).thenReturn(true)

            findButton(activity.findViewById(android.R.id.content), activity.getString(R.string.niplay_siri))
                .performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(anyTextViewContains(activity.findViewById(android.R.id.content),
                activity.getString(R.string.niplay_siri_requested)))
            activity.finish()
        }
    }

    @Test
    fun siriButtonWithoutASessionSaysSo() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { _ ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            findButton(activity.findViewById(android.R.id.content), activity.getString(R.string.niplay_siri))
                .performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(anyTextViewContains(activity.findViewById(android.R.id.content),
                activity.getString(R.string.niplay_siri_no_session)))
            activity.finish()
        }
    }

    private fun settingsOverlay(activity: NiPlayActivity): View {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        var result: View? = null
        fun walk(view: View) {
            if (view is android.widget.ScrollView) result = view
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        walk(root)
        return requireNotNull(result)
    }

    private fun findButton(root: View, text: String): android.widget.Button {
        if (root is android.widget.Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }

    private fun anyTextViewContains(root: View, text: String): Boolean {
        if (root is android.widget.TextView && root.text.toString().contains(text)) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyTextViewContains(root.getChildAt(index), text)) return true
            }
        }
        return false
    }
}
