package com.shilapi.xcertplay

import android.content.Intent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ImageCropActivityTest {
    @Test
    fun emptyIntentFinishesAndDestroysWithoutUninitializedCropViewCrash() {
        val controller = Robolectric.buildActivity(ImageCropActivity::class.java, Intent())
        controller.create().destroy()
    }
}
