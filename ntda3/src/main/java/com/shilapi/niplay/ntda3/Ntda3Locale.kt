package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import java.util.Locale

internal object Ntda3Locale {
    @Volatile
    private var initialLocale: Locale? = null
    @Volatile
    private var lastAppliedOverride: Ntda3Language? = null

    fun apply(context: Context, language: Ntda3Language) {
        val currentLocale = readCurrentLocale(context.resources.configuration)
        if (initialLocale == null) {
            initialLocale = readCurrentLocale(Resources.getSystem().configuration) ?: currentLocale
        }
        val target = when (language) {
            Ntda3Language.SYSTEM -> {
                if (lastAppliedOverride == null) return
                lastAppliedOverride = null
                readCurrentLocale(Resources.getSystem().configuration) ?: initialLocale ?: Locale.getDefault()
            }
            Ntda3Language.EN -> {
                lastAppliedOverride = language
                Locale.ENGLISH
            }
            Ntda3Language.ZH_CN -> {
                lastAppliedOverride = language
                Locale.SIMPLIFIED_CHINESE
            }
        }
        val config = Configuration(context.resources.configuration)
        config.setLocale(target)
        config.setLayoutDirection(target)
        @Suppress("DEPRECATION")
        context.resources.updateConfiguration(config, context.resources.displayMetrics)
    }

    @Suppress("DEPRECATION")
    private fun readCurrentLocale(configuration: Configuration): Locale? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            configuration.locales.let { if (it.isEmpty) null else it[0] }
        } else {
            configuration.locale
        }
}
