package com.example

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

enum class AppLanguage(val code: String, val badge: String) {
    SYSTEM("system", "AUTO"),
    EN("en", "EN"),
    RU("ru", "RU");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code == code } ?: SYSTEM
    }
}

object LocaleHelper {
    private val LOCALE_RU = Locale("ru")

    @Volatile
    var currentLanguage: AppLanguage = AppLanguage.SYSTEM

    fun resolveLocale(language: AppLanguage = currentLanguage): Locale = when (language) {
        AppLanguage.EN -> Locale.ENGLISH
        AppLanguage.RU -> LOCALE_RU
        AppLanguage.SYSTEM -> {
            val sys = Locale.getDefault()
            if (sys.language.equals("ru", ignoreCase = true)) LOCALE_RU else Locale.ENGLISH
        }
    }

    fun isRussian(language: AppLanguage = currentLanguage): Boolean =
        resolveLocale(language).language.equals("ru", ignoreCase = true)

    fun wrapContext(base: Context, language: AppLanguage = currentLanguage): Context {
        val locale = resolveLocale(language)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        val configContext = base.createConfigurationContext(config)
        return object : ContextWrapper(base) {
            override fun getResources(): Resources = configContext.resources
            override fun getAssets(): AssetManager = configContext.assets
        }
    }
}
