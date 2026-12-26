package com.shilapi.xcertplay

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import com.shilapi.xcertplay.host.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppLocaleTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(LocaleManager::class.java)

    @Test fun pickerAndSystemSettingsShareTheSamePreference() {
        assertEquals(listOf(AppLocale.SYSTEM, AppLocale.ENGLISH, AppLocale.SIMPLIFIED_CHINESE), AppLocale.ALL)
        AppLocale.save(context, AppLocale.SIMPLIFIED_CHINESE)
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
        manager.applicationLocales = LocaleList.forLanguageTags("en")
        assertEquals(AppLocale.ENGLISH, AppLocale.preference(context))
        assertSame(context, AppLocale.wrap(context))
        AppLocale.save(context, AppLocale.SYSTEM)
        assertTrue(manager.applicationLocales.isEmpty)
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(context))
    }

    @Test fun unsupportedPlatformLocaleFallsBackToSystemPreference() {
        manager.applicationLocales = LocaleList.forLanguageTags("ja")
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(context))
    }

    @Test fun oldPreferenceMigratesOnceAndCannotOverrideLaterSystemChanges() {
        context.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit()
            .putString("app_language", AppLocale.SIMPLIFIED_CHINESE).commit()
        AppLocale.wrap(context)
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
        manager.applicationLocales = LocaleList.getEmptyLocaleList()
        AppLocale.wrap(context)
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(context))
    }

    @Test fun existingSystemChoiceWinsOverLegacyPreference() {
        context.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit()
            .putString("app_language", AppLocale.ENGLISH).commit()
        manager.applicationLocales = LocaleList.forLanguageTags("zh-CN")
        AppLocale.wrap(context)
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
    }

    @Test fun chineseVariantsResolveToSimplifiedChineseOnAndroid13() {
        for (tag in listOf("zh-CN", "zh-Hans-CN", "zh-TW", "zh-HK")) {
            manager.applicationLocales = LocaleList.forLanguageTags(tag)
            assertEquals(tag, AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
        }
        assertEquals("简体中文", AppLocale.displayName(context, AppLocale.SIMPLIFIED_CHINESE))
        assertEquals("English", AppLocale.displayName(context, AppLocale.ENGLISH))
    }

    @Test @Config(sdk = [28, 29, 30, 31, 32])
    fun simplifiedChineseWrapsResourcesOnOlderAndroidAndReturnsToSystem() {
        val original = context.resources.configuration.locales.toLanguageTags()
        AppLocale.save(context, AppLocale.SIMPLIFIED_CHINESE)
        val wrapped = AppLocale.wrap(context)
        assertEquals("zh-CN", wrapped.resources.configuration.locales.toLanguageTags())
        assertEquals(View.LAYOUT_DIRECTION_LTR, wrapped.resources.configuration.layoutDirection)
        assertEquals("应用语言", wrapped.getString(R.string.language_app_language))
        assertEquals(original, context.resources.configuration.locales.toLanguageTags())
        AppLocale.save(context, AppLocale.SYSTEM)
        assertSame(context, AppLocale.wrap(context))
    }

    @Test @Config(sdk = [28, 32])
    fun legacyUnsupportedPreferenceFallsBackToSystemBeforeAndroid13() {
        context.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit()
            .putString("app_language", "ja").commit()
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(context))
        assertSame(context, AppLocale.wrap(context))
        val en = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.ENGLISH)
        })
        assertSame(en, AppLocale.wrap(en))
    }
}
