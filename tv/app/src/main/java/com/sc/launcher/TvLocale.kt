package com.sc.launcher

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Per-app language: System default / العربية / English (Phase 2).
 *
 * Mirrors the phone companion's AppLocale (same constants, same
 * LANGUAGE_CODES order, same wrap() / applyLanguage() behaviour) with
 * ONE difference: the choice is stored in the TV's [Prefs] (single
 * source of truth) — there is no separate prefs file.
 *
 * English (values/strings.xml) is the fallback: a missing Arabic string
 * falls back to its English value, never to a crash.
 *
 * How it applies (minSdk 21, so no LocaleManager):
 *  - [wrap] is called from attachBaseContext() of every activity so
 *    every activity/dialog is created with the chosen locale, on all API
 *    levels. It also sets the layout direction, so Arabic gets full RTL
 *    mirroring (the manifest has supportsRtl="true" and all layouts use
 *    start/end attributes, never left/right).
 *  - [applyLanguage] also calls AppCompatDelegate.setApplicationLocales()
 *    so the choice is reflected in the system per-app language settings
 *    on Android 13+; the caller then recreates the activity so the new
 *    language takes effect immediately.
 *  - [isCurrent] lets the home screen (MainActivity) detect in onResume
 *    that the language changed while it sat in the back stack (e.g. the
 *    user switched language in Settings) and recreate itself, so the
 *    home screen does not stay in the old language until a restart.
 */
object TvLocale {

    const val SYSTEM = "system"
    const val ARABIC = "ar"
    const val ENGLISH = "en"

    /** The three choices, in the same order as the language menu items. */
    val LANGUAGE_CODES = listOf(SYSTEM, ARABIC, ENGLISH)

    /** Stored choice, or [SYSTEM] when nothing was ever picked. */
    fun getLanguage(context: Context): String = Prefs(context).language

    /** Persist the choice. Does not apply it — see [applyLanguage]. */
    fun setLanguage(context: Context, code: String) {
        Prefs(context).language = if (code in LANGUAGE_CODES) code else SYSTEM
    }

    /** The [Locale] for a stored choice; SYSTEM resolves to the device locale. */
    fun localeFor(code: String): Locale = when (code) {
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

    /** The locale the activity's resources are currently using. */
    private fun currentLocale(context: Context): Locale {
        val config = context.resources.configuration
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.locales.get(0)
        } else {
            @Suppress("DEPRECATION")
            config.locale
        }
    }

    /** True when the activity is already running with the stored language. */
    fun isCurrent(context: Context): Boolean =
        localeFor(getLanguage(context)).language == currentLocale(context).language

    /**
     * Wrap a base context with the stored language (locale + layout
     * direction). Called from every activity's attachBaseContext().
     */
    fun wrap(context: Context): Context {
        val locale = localeFor(getLanguage(context))
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return context.createConfigurationContext(config)
    }

    /**
     * Persist [code] and publish it to AppCompat (system per-app language
     * settings on Android 13+). The caller must recreate the activity —
     * SettingsActivity does — for the switch to take effect immediately.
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
