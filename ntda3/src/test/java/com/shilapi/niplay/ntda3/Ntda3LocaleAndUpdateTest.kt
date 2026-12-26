package com.shilapi.niplay.ntda3

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Ntda3LocaleAndUpdateTest {
    @Before
    fun resetBefore() {
        val app = RuntimeEnvironment.getApplication()
        Ntda3SettingsStore(app).appLanguage = Ntda3Language.SYSTEM
        Ntda3Locale.apply(app, Ntda3Language.SYSTEM)
    }

    @After
    fun resetAfter() {
        val app = RuntimeEnvironment.getApplication()
        Ntda3SettingsStore(app).appLanguage = Ntda3Language.SYSTEM
        Ntda3Locale.apply(app, Ntda3Language.SYSTEM)
    }

    @Test
    fun localeSwitchesBetweenEnglishSimplifiedChineseAndSystem() {
        val context = RuntimeEnvironment.getApplication()
        Ntda3Locale.apply(context, Ntda3Language.ZH_CN)
        assertEquals("zh", context.resources.configuration.locale.language)
        assertTrue(context.getString(R.string.niplay_wifi_direct).contains("Wi-Fi"))

        Ntda3Locale.apply(context, Ntda3Language.EN)
        assertEquals("en", context.resources.configuration.locale.language)
        assertEquals("Car hotspot", context.getString(R.string.niplay_car_hotspot))
    }
}
