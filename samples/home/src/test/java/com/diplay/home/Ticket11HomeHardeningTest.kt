package com.diplay.home

import android.content.res.Configuration
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.Handler
import android.os.Looper
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [Ticket11HomeHardeningTest.TrackingSurfacePackageShadow::class])
class Ticket11HomeHardeningTest {

    @Implements(SurfaceControlViewHost.SurfacePackage::class)
    class TrackingSurfacePackageShadow {
        @Implementation
        fun release() {
            releaseCalls++
        }

        companion object {
            var releaseCalls = 0
        }
    }

    @Test
    fun diPlayMapPanelSendsDetachOnSurfaceDestroyedAndReleasesLateSurfacePackage() {
        val context = RuntimeEnvironment.getApplication()
        val panel = DiPlayMapPanel(context)
        val received = mutableListOf<Int>()
        val target = Messenger(Handler(Looper.getMainLooper()) { msg ->
            received += msg.what
            true
        })

        val serviceField = DiPlayMapPanel::class.java.getDeclaredField("service").apply { isAccessible = true }
        val boundField = DiPlayMapPanel::class.java.getDeclaredField("bound").apply { isAccessible = true }
        val surfaceReadyField = DiPlayMapPanel::class.java.getDeclaredField("surfaceReady").apply { isAccessible = true }
        val attachRequestedField = DiPlayMapPanel::class.java.getDeclaredField("attachRequested").apply { isAccessible = true }
        val mapField = DiPlayMapPanel::class.java.getDeclaredField("map").apply { isAccessible = true }
        val onReply = DiPlayMapPanel::class.java.getDeclaredMethod("onReply", Message::class.java).apply { isAccessible = true }

        serviceField.set(panel, target)
        boundField.setBoolean(panel, true)
        surfaceReadyField.setBoolean(panel, true)
        attachRequestedField.setBoolean(panel, true)

        val mapView = mapField.get(panel) as SurfaceView
        val holderShadow = org.robolectric.Shadows.shadowOf(mapView).fakeSurfaceHolder
        val callback = holderShadow.callbacks.last()
        callback.surfaceDestroyed(mapView.holder)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(3), received) // MSG_DETACH
        assertFalse(surfaceReadyField.getBoolean(panel))
        assertFalse(attachRequestedField.getBoolean(panel))

        // Simulate a late MSG_ATTACHED arriving after surfaceDestroyed().
        TrackingSurfacePackageShadow.releaseCalls = 0
        val pkg = Shadow.newInstanceOf(SurfaceControlViewHost.SurfacePackage::class.java)
        val lateMessage = Message.obtain(null, 101).apply {
            data = Bundle().apply { putParcelable("surfacePackage", pkg) }
        }
        onReply.invoke(panel, lateMessage)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, TrackingSurfacePackageShadow.releaseCalls)
        assertEquals(listOf(3, 3), received)
    }

    @Test
    fun widgetBoardPersistsAndRestoresPendingId() {
        val activity = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        val board = WidgetBoard(activity, LinearLayout(activity))
        val pendingField = WidgetBoard::class.java.getDeclaredField("pendingId").apply { isAccessible = true }
        pendingField.set(board, 77)

        val saved = Bundle()
        board.saveInstanceState(saved)

        val restored = WidgetBoard(activity, LinearLayout(activity))
        restored.restoreInstanceState(saved)
        assertEquals(77, pendingField.get(restored))

        pendingField.set(restored, null)
        val cleared = Bundle()
        restored.saveInstanceState(cleared)
        restored.restoreInstanceState(cleared)
        assertNull(pendingField.get(restored))
    }

    @Test
    fun homeActivityUpdatesOrientationOnConfigurationChanged() {
        val activity = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        val contentField = HomeActivity::class.java.getDeclaredField("contentLayout").apply { isAccessible = true }
        val content = contentField.get(activity) as LinearLayout

        val portrait = Configuration(activity.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_PORTRAIT
        }
        activity.onConfigurationChanged(portrait)
        assertEquals(LinearLayout.VERTICAL, content.orientation)

        val landscape = Configuration(activity.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        activity.onConfigurationChanged(landscape)
        assertEquals(LinearLayout.HORIZONTAL, content.orientation)
    }
}
