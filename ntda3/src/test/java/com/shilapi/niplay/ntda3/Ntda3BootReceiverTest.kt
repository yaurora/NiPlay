package com.shilapi.niplay.ntda3

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3BootReceiverTest {
    @Test
    fun bootCompletedLaunchesTheCarPlayActivity() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("niplay_carplay", 0).edit().putBoolean("start_with_car", true).apply()

        Ntda3BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        val launched = shadowOf(context).nextStartedActivity
        assertEquals(NiPlayActivity::class.java.name, launched.component?.className)
        assertEquals(Intent.ACTION_MAIN, launched.action)
        assertEquals(Intent.CATEGORY_LAUNCHER, launched.categories.single())
        assertEquals(true, launched.getBooleanExtra(Ntda3BootReceiver.START_WITH_CAR, false))
    }

    @Test
    fun bootDoesNotLaunchWhenStartWithCarWasNeverSet() {
        val context = RuntimeEnvironment.getApplication()

        Ntda3BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(null, shadowOf(context).nextStartedActivity)
    }

    @Test
    fun bootDoesNotLaunchWhenStartWithCarIsDisabled() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("niplay_carplay", 0).edit().putBoolean("start_with_car", false).apply()

        Ntda3BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(null, shadowOf(context).nextStartedActivity)
    }
}
