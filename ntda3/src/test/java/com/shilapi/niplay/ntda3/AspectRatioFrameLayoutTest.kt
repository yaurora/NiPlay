package com.shilapi.niplay.ntda3

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AspectRatioFrameLayoutTest {
    @Test
    fun splitPaneLetterboxesWithoutStretchingAndFullWindowStillFills() {
        val context = RuntimeEnvironment.getApplication()
        val parent = AspectRatioFrameLayout(context).apply { aspectRatio = 800f / 480f }
        val video = View(context)
        parent.addView(video, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER,
        ))

        measureAndLayout(parent, 533, 480)
        assertEquals(533, video.measuredWidth)
        assertEquals(320, video.measuredHeight)
        assertEquals(80, video.top)
        assertEquals(400, video.bottom)

        measureAndLayout(parent, 800, 480)
        assertEquals(800, video.measuredWidth)
        assertEquals(480, video.measuredHeight)
        assertEquals(0, video.top)
    }

    private fun measureAndLayout(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }
}
