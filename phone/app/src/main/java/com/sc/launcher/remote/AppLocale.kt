package com.sc.launcher.remote

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Per-app language: System default / العربية / English (v1).
 *
 * The choice is stored in plain private prefs ("sc_launcher_settings") —
 * it is not a secret, so it deliberately does NOT live in the encrypted
 * TokenStore. English (values/strings.xml) is the fallback: a missing
 * Arabic string falls back to its English value, never to a crash.
 *
 * Adding another language later is just a new res/values-xx/strings.xml
 * folder plus one entry in [LANGUAGE_CODES] and in the language dialog
 * in MainActivity — no other code changes.
 *
 * How it applies (minSdk 23, so no LocaleManager):
 *  - [wrap] is called from MainActivity.attachBaseContext() so every
 *    activity/fragment/dialog is created with the chosen locale, on all
 *    API levels. It also sets the layout direction, so Arabic gets full
 *    RTL mirroring (the manifest already has supportsRtl="true" and all
 *    layouts use start/end attributes, never left/right).
 *  - [applyLanguage] also calls AppCompatDelegate.setApplicationLocales()
 *    so the choice is reflected in the system per-app language settings
 *    on Android 13+; the caller then recreates the activity so the new
 *    language takes effect immediately.
 */
object AppLocale {

    const val SYSTEM = "system"
    const val ARABIC = "ar"
    const val ENGLISH = "en"

    /** The three choices, in the same order as the language dialog items. */
    val LANGUAGE_CODES = listOf(SYSTEM, ARABIC, ENGLISH)

    private const val PREFS_NAME = "sc_launcher_settings"
    private const val KEY_LANGUAGE = "app_language"

    /** Stored choice, or [SYSTEM] when nothing was ever picked. */
    fun getLanguage(context: Context): String {
        val code = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, SYSTEM) ?: SYSTEM
        return if (code in LANGUAGE_CODES) code else SYSTEM
    }

    /** Persist the choice. Does not apply it — see [applyLanguage]. */
    fun setLanguage(context: Context, code: String) {
        val safe = if (code in LANGUAGE_CODES) code else SYSTEM
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LANGUAGE, safe).apply()
    }

    /** The [Locale] for a stored choice; SYSTEM resolves to the device locale. */
    fun localeFor(context: Context, code: String): Locale = when (code) {
        ARABIC -> Locale(ARABIC)
        ENGLISH -> Locale(ENGLISH)
        else -> systemLocale()
    }

    /** The device locale, read from the system resources (never from the app config). */
    private fun systemLocale(): Locale {
        val config = Resources.getSystem().configuration
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.locales.get(0)
        } else {
            @Suppress("DEPRECATION")
            config.locale
        }
    }

    /**
     * Wrap a base context with the stored language (locale + layout
     * direction). Called from MainActivity.attachBaseContext().
     */
    fun wrap(context: Context): Context {
        val locale = localeFor(context, getLanguage(context))
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return context.createConfigurationContext(config)
    }

    /**
     * Persist [code] and publish it to AppCompat (system per-app language
     * settings on Android 13+). The caller must recreate the activity —
     * MainActivity does — for the switch to take effect immediately.
     */
    fun applyLanguage(context: Context, code: String) {
        setLanguage(context, code)
        AppCompatDelegate.setApplicationLocales(
            if (code == SYSTEM) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(code)
            }
        )
    }
}
