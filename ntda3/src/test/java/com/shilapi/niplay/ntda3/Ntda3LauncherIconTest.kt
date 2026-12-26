package com.shilapi.niplay.ntda3

import android.graphics.drawable.BitmapDrawable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3LauncherIconTest {

    @Test
    fun launcherIconResolvesToHighResolutionBitmapDrawable() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(R.mipmap.ic_launcher, app.applicationInfo.icon)

        @Suppress("DEPRECATION")
        val drawable = app.resources.getDrawable(R.mipmap.ic_launcher)
        assertTrue(
            "HSAE Launcher hard-casts app icon drawable to BitmapDrawable; got ${drawable?.javaClass?.name}",
            drawable is BitmapDrawable,
        )
        val bitmap = (drawable as BitmapDrawable).bitmap
        assertTrue("Expected width >= 120px, got ${bitmap.width}", bitmap.width >= 120)
        assertTrue("Expected height >= 120px, got ${bitmap.height}", bitmap.height >= 120)
    }
}
