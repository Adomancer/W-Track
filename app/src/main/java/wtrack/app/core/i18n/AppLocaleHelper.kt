package wtrack.app.core.i18n

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

enum class AppLanguage(val tag: String) {
    SYSTEM(""),
    INDONESIAN("id"),
    ENGLISH("en"),
}

object AppLocaleHelper {
    private const val PREFS_NAME = "wtrack_locale_prefs"
    private const val KEY_LANGUAGE_TAG = "language_tag"

    fun activeLocale(context: Context? = null): Locale {
        if (context != null) {
            val locales = context.resources.configuration.locales
            if (!locales.isEmpty) {
                return locales[0]
            }
        }
        return Locale.getDefault()
    }

    fun isIndonesian(locale: Locale = activeLocale()): Boolean {
        val lang = locale.language.lowercase(Locale.ROOT)
        return lang == "id" || lang == "in"
    }

    fun selectedLanguage(context: Context): AppLanguage {
        val rawTag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val locales = context.getSystemService(LocaleManager::class.java)?.applicationLocales
            if (locales == null || locales.isEmpty) "" else locales[0].language
        } else {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANGUAGE_TAG, "")
                .orEmpty()
        }
        return when (rawTag.lowercase(Locale.ROOT)) {
            "id", "in" -> AppLanguage.INDONESIAN
            "en" -> AppLanguage.ENGLISH
            else -> AppLanguage.SYSTEM
        }
    }

    fun applyLanguage(context: Context, language: AppLanguage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val lm = context.getSystemService(LocaleManager::class.java)
            lm?.applicationLocales = if (language == AppLanguage.SYSTEM) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(language.tag)
            }
        } else {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LANGUAGE_TAG, language.tag)
                .commit()
            findActivity(context)?.recreate()
        }
    }

    fun wrapContext(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return base
        }
        val tag = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, "")
            .orEmpty()
        if (tag.isBlank()) return base
        val config = Configuration(base.resources.configuration)
        config.setLocale(Locale.forLanguageTag(tag))
        return base.createConfigurationContext(config)
    }

    private tailrec fun findActivity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }
}
