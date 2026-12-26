package com.shilapi.niplay.ntda3

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NiPlayActivityStartWithCarTest {
    @Test
    fun enablingStartWithCarAllowsTheNextBootLaunch() {
        val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
        val context = RuntimeEnvironment.getApplication()
        val checkBox = activity.startWithCarSwitch

        val preferences = context.getSharedPreferences("niplay_carplay", 0)
        // Off by default: the first click opts in and allows the next boot launch, the second opts out.
        assertFalse(checkBox.isChecked)
        checkBox.performClick()
        assertTrue(preferences.getBoolean("start_with_car", false))
        Ntda3BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(NiPlayActivity::class.java.name, shadowOf(context).nextStartedActivity.component?.className)
        checkBox.performClick()
        assertFalse(preferences.getBoolean("start_with_car", false))
        activity.finish()
    }
}
