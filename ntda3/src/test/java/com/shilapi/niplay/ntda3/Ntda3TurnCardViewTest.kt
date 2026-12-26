package com.shilapi.niplay.ntda3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import com.shilapi.xcertplay.hud.ClusterTurnCardView
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3TurnCardViewTest {
    @Test
    fun rasterGuidanceCardDrawsWithNtda3Resources() {
        val view = ClusterTurnCardView(RuntimeEnvironment.getApplication())
        view.setGuidance(ClusterTurnGuidance(3, 0, 100, "Road"))
        view.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 400, 300)
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)

        view.draw(Canvas(bitmap))

        assertEquals(View.VISIBLE, view.visibility)
        assertTrue((0 until bitmap.height).any { y ->
            (0 until bitmap.width).any { x -> bitmap.getPixel(x, y) != 0 }
        })
    }
}
