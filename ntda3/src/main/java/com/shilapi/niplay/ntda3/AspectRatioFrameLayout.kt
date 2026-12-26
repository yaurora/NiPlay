package com.shilapi.niplay.ntda3

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Keeps the negotiated video aspect ratio when a neighbouring pane narrows the available width. */
class AspectRatioFrameLayout(context: Context) : FrameLayout(context) {
    var aspectRatio: Float = 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (aspectRatio <= 0f || childCount == 0) return
        val availableWidth = measuredWidth
        val availableHeight = measuredHeight
        if (availableWidth <= 0 || availableHeight <= 0) return
        var childWidth = availableWidth
        var childHeight = (childWidth / aspectRatio).roundToInt()
        if (childHeight > availableHeight) {
            childHeight = availableHeight
            childWidth = (childHeight * aspectRatio).roundToInt()
        }
        getChildAt(0).measure(
            View.MeasureSpec.makeMeasureSpec(childWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(childHeight, View.MeasureSpec.EXACTLY),
        )
    }
}
