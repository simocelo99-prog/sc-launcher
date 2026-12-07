package com.sc.launcher

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color

/**
 * Single source of truth for every persisted launcher setting.
 *
 * NOTE (honest limitation): the Kids Mode PIN is stored in plain
 * SharedPreferences. That is a parental lock, not high-security storage —
 * it keeps small children out, it does not resist a determined attacker
 * with adb/root access.
 */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("sc_launcher", Context.MODE_PRIVATE)

    init {
        migrateIfNeeded()
    }

    /**
     * Versioned settings storage (current version [SETTINGS_VERSION]).
     * - Fresh install / pre-versioned v1 data (no key stored): baseline,
     *   nothing to migrate — just stamp version 1.
     * - Future update: bump SETTINGS_VERSION and add a step here, e.g.
     *   `if (stored < 2) { /* rename key X -> Y */ }`, then stamp the
     *   new version. Migrations run once, in order, never crash the
     *   launcher: a bad stored value is replaced by its default.
     */
    private fun migrateIfNeeded() {
        val stored = sp.getInt(KEY_SETTINGS_VERSION, 0)
        if (stored == SETTINGS_VERSION) return
        if (stored == 0) {
            sp.edit().putInt(KEY_SETTINGS_VERSION, SETTINGS_VERSION).apply()
            return
        }
        // Future migrations go here (stored < SETTINGS_VERSION steps).
        sp.edit().putInt(KEY_SETTINGS_VERSION, SETTINGS_VERSION).apply()
    }

    // ---- App order / visibility / favorites ----
    /**
     * Ordered list of package names, as last saved by the user or phone.
     *
     * STORAGE (v1.3.2): ONE comma-joined string, in order
     * ("pkg1,pkg2,pkg3"). The previous form — a StringSet — is an
     * UNORDERED HashSet, so the stored order was not reliably preserved
     * (a moved favorite could come back in a different place after a
     * restart). The getter migrates a pre-v1.3.2 StringSet once, on
     * first read: the set is sorted (a set carries no order, so a
     * deterministic order is the best that can be recovered) and
     * persisted in the new form. The API is unchanged (List<String>),
     * so the phone protocol (/api/apps/order), backup/restore and
     * Settings all keep working untouched.
     */
    var appOrder: List<String>
        get() {
            try {
                val raw = sp.getString(KEY_ORDER, null) ?: return emptyList()
                return raw.split(",").filter { it.isNotBlank() }
            } catch (e: ClassCastException) {
                // Pre-v1.3.2 value: a StringSet under the same key.
                val old = try {
                    sp.getStringSet(KEY_ORDER, emptySet())
                } catch (e2: Exception) {
                    emptySet()
                } ?: emptySet()
                val migrated = old.sorted()
                sp.edit().remove(KEY_ORDER)
                    .putString(KEY_ORDER, migrated.joinToString(",")).apply()
                return migrated
            }
        }
        set(v) = sp.edit().putString(KEY_ORDER, v.joinToString(",")).apply()

    var hiddenApps: Set<String>
        get() = sp.getStringSet(KEY_HIDDEN, emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet(KEY_HIDDEN, v).apply()

    var favoriteApps: Set<String>
        get() = sp.getStringSet(KEY_FAVORITES, emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet(KEY_FAVORITES, v).apply()

    fun isHidden(pkg: String) = hiddenApps.contains(pkg)
    fun setHidden(pkg: String, hidden: Boolean) {
        hiddenApps = if (hidden) hiddenApps + pkg else hiddenApps - pkg
    }
    fun isFavorite(pkg: String) = favoriteApps.contains(pkg)
    fun setFavorite(pkg: String, fav: Boolean) {
        favoriteApps = if (fav) favoriteApps + pkg else favoriteApps - pkg
    }

    /**
     * True once the default favorites have been seeded (or the user
     * already has favorites). Distinguishes "user never set favorites"
     * (first run — seed the defaults) from "user explicitly emptied
     * favorites" (respect the empty set, NEVER re-seed). Without this,
     * removing the last favorite made loadFavorites() treat the empty
     * set as a first run and resurrect every default (v1.3.0 bug).
     */
    var favoritesSeeded: Boolean
        get() = sp.getBoolean(KEY_FAVORITES_SEEDED, false)
        set(v) = sp.edit().putBoolean(KEY_FAVORITES_SEEDED, v).apply()

    // ---- Per-app PIN lock (Kids & Parental Mode extension) ----
    var lockedApps: Set<String>
        get() = sp.getStringSet(KEY_LOCKED, emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet(KEY_LOCKED, v).apply()

    fun isLocked(pkg: String) = lockedApps.contains(pkg)
    fun setLocked(pkg: String, locked: Boolean) {
        lockedApps = if (locked) lockedApps + pkg else lockedApps - pkg
    }

    // ---- Recent apps (most recent first, max 8) ----
    /** Stored as "pkg=epochMs,pkg=epochMs" — most recent first. */
    fun recordRecent(pkg: String) {
        if (pkg.isBlank()) return
        val now = System.currentTimeMillis()
        val kept = recentPackages().filter { it != pkg }.take(7)
        val raw = (listOf(pkg) + kept).joinToString(",") { p ->
            "$p=${if (p == pkg) now else recentTimestamps()[p] ?: now}"
        }
        sp.edit().putString(KEY_RECENT, raw).apply()
    }

    fun recentPackages(): List<String> {
        val raw = sp.getString(KEY_RECENT, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(",").mapNotNull { it.substringBefore("=").takeIf { s -> s.isNotBlank() } }
    }

    private fun recentTimestamps(): Map<String, Long> {
        val raw = sp.getString(KEY_RECENT, "") ?: ""
        if (raw.isBlank()) return emptyMap()
        return raw.split(",").mapNotNull {
            val parts = it.split("=")
            if (parts.size == 2) parts[0] to (parts[1].toLongOrNull() ?: 0L) else null
        }.toMap()
    }

    // ---- Defaults (per-action) ----
    var defaultIptv: String?
        get() = sp.getString(KEY_DEFAULT_IPTV, null)
        set(v) = sp.edit().putString(KEY_DEFAULT_IPTV, v).apply()
    var defaultVideo: String?
        get() = sp.getString(KEY_DEFAULT_VIDEO, null)
        set(v) = sp.edit().putString(KEY_DEFAULT_VIDEO, v).apply()

    // ---- Wallpaper / theme ----
    /** "neon" | "cinematic" | "black" | "light" | "custom" */
    var wallpaperLevel: String
        get() = sp.getString(KEY_WALLPAPER, "neon") ?: "neon"
        set(v) = sp.edit().putString(KEY_WALLPAPER, v).apply()

    /**
     * Accent / glow colour. ONE source of truth: POST /api/theme and the
     * personalization "glow" field both read/write this value.
     */
    var accentColor: Int
        get() = sp.getInt(KEY_ACCENT, Color.parseColor("#1E90FF"))
        set(v) = sp.edit().putInt(KEY_ACCENT, v).apply()

    var city: String
        get() = sp.getString(KEY_CITY, "Cairo") ?: "Cairo"
        set(v) = sp.edit().putString(KEY_CITY, v).apply()

    // ---- Real weather cache (v1.3.8) ----
    /** Last fetched Cairo temperature in °C (Float.NaN = never fetched). */
    var weatherTempC: Float
        get() = sp.getFloat(KEY_WEATHER_TEMP, Float.NaN)
        set(v) = sp.edit().putFloat(KEY_WEATHER_TEMP, v).apply()
    /** Last fetched WMO weather code (-1 = never fetched). */
    var weatherCode: Int
        get() = sp.getInt(KEY_WEATHER_CODE, -1)
        set(v) = sp.edit().putInt(KEY_WEATHER_CODE, v).apply()
    /** Epoch ms of the last successful weather fetch (0 = never). */
    var weatherFetchedAt: Long
        get() = sp.getLong(KEY_WEATHER_FETCHED_AT, 0L)
        set(v) = sp.edit().putLong(KEY_WEATHER_FETCHED_AT, v).apply()
    /**
     * Cached 3-day forecast (v1.4.0), one string encoded by
     * [WeatherFetcher.encodeForecast] ("yyyy-MM-dd,high,low,code;...").
     * "" = never fetched. Shares [weatherFetchedAt] with the current
     * temperature — same fetch, same 2 h refresh; a failed fetch never
     * clears it, so the last-known REAL forecast stays on screen.
     */
    var weatherForecast: String
        get() = sp.getString(KEY_WEATHER_FORECAST, "") ?: ""
        set(v) = sp.edit().putString(KEY_WEATHER_FORECAST, v).apply()

    /** True once a real temperature has been fetched at least once. */
    fun hasWeatherCache(): Boolean =
        !weatherTempC.isNaN() && weatherCode >= 0 && weatherFetchedAt > 0L

    // ---- Personalization ----
    /** "small" | "medium" | "large" */
    var iconSize: String
        get() = sp.getString(KEY_ICON_SIZE, "medium") ?: "medium"
        set(v) = sp.edit().putString(KEY_ICON_SIZE, v).apply()

    /** Tile corner shape: "rounded" | "square" | "circle" (kept in sync with themes). */
    var iconShape: String
        get() = sp.getString(KEY_ICON_SHAPE, "rounded") ?: "rounded"
        set(v) = sp.edit().putString(KEY_ICON_SHAPE, v).apply()

    /** "neon" | "flat" — tile icon style (Phase 2). Unknown value -> "neon". */
    var iconStyle: String
        get() = sp.getString(KEY_ICON_STYLE, "neon")
            ?.takeIf { it in listOf("neon", "flat") } ?: "neon"
        set(v) = sp.edit().putString(KEY_ICON_STYLE, v).apply()

    /**
     * App language: "system" | "ar" | "en" (Phase 2, single source of
     * truth — TvLocale reads/writes this, never a separate prefs file).
     * Unknown value -> "system".
     */
    var language: String
        get() = sp.getString(KEY_LANGUAGE, "system")
            ?.takeIf { it in listOf("system", "ar", "en") } ?: "system"
        set(v) = sp.edit().putString(KEY_LANGUAGE, v).apply()

    /** UI text size: "small" | "medium" | "large" */
    var fontSize: String
        get() = sp.getString(KEY_FONT_SIZE, "medium") ?: "medium"
        set(v) = sp.edit().putString(KEY_FONT_SIZE, v).apply()

    /** Multiplier applied to launcher UI text sizes. */
    fun fontScale(): Float = when (fontSize) {
        "small" -> 0.85f
        "large" -> 1.2f
        else -> 1.0f
    }

    /** Active theme id from the Theme Store (e.g. "neon"). */
    var themeId: String
        get() = sp.getString(KEY_THEME, "neon") ?: "neon"
        set(v) = sp.edit().putString(KEY_THEME, v).apply()

    /** Screensaver idle timeout in minutes; 0 = off. Default 5. */
    var screensaverTimeoutMin: Int
        get() = sp.getInt(KEY_SCREENSAVER_TIMEOUT, 5).coerceIn(0, 15)
        set(v) = sp.edit().putInt(KEY_SCREENSAVER_TIMEOUT, v.coerceIn(0, 15)).apply()

    /**
     * Home-row order, e.g. ["hero","quick","apps","wallpapers"].
     * VESTIGIAL on the home screen since v1.1: the home screen is a
     * single all-apps dock now and ignores this value. The key is
     * kept (and still carried by GET/POST /api/personalization and by
     * backup/restore) so the phone companion keeps working unchanged.
     */
    var sectionOrder: List<String>
        get() {
            val raw = sp.getString(KEY_SECTION_ORDER, null)
            return if (raw.isNullOrBlank()) DEFAULT_SECTIONS
            else raw.split(",").filter { it in DEFAULT_SECTIONS }
                .let { if (it.size == DEFAULT_SECTIONS.size) it else DEFAULT_SECTIONS }
        }
        set(v) = sp.edit().putString(KEY_SECTION_ORDER, v.joinToString(",")).apply()

    /** "digital" | "analog" */
    var clockStyle: String
        get() = sp.getString(KEY_CLOCK, "digital") ?: "digital"
        set(v) = sp.edit().putString(KEY_CLOCK, v).apply()

    /** Sidebar/menu background opacity, 0..100. */
    var menuTransparency: Int
        get() = sp.getInt(KEY_MENU_ALPHA, 85).coerceIn(0, 100)
        set(v) = sp.edit().putInt(KEY_MENU_ALPHA, v.coerceIn(0, 100)).apply()

    /**
     * Bar & menu surface color (v1.4.8): the dock strip + sidebar
     * panel. 0 = unset = the v1.4.7 look (dock_strip_bg drawable +
     * #071233 sidebar); any other value is an opaque 0xFFRRGGBB
     * color from Colors.PALETTE. New key with a safe default, so
     * existing installs keep today's look — no migration needed.
     * Separate from the accent/glow color and from the themes.
     */
    var barColor: Int
        get() = sp.getInt(KEY_BAR_COLOR, Colors.DEFAULT)
        set(v) = sp.edit().putInt(KEY_BAR_COLOR, v).apply()

    // ---- Navigation sounds (v1.4.19) ----
    /** Navigation sounds on/off. Default ON (the feature was requested). */
    var toneEnabled: Boolean
        get() = sp.getBoolean(KEY_TONE_ENABLED, true)
        set(v) = sp.edit().putBoolean(KEY_TONE_ENABLED, v).apply()
    /** Tone style: "soft" | "classic" | "pop" | "calm" | "gentle"
     *  (names only, like the color names — the WAV lives in res/raw,
     *  never in the label). Unknown value -> "soft". */
    var toneStyle: String
        get() = sp.getString(KEY_TONE_STYLE, ToneSounds.DEFAULT_STYLE)
            ?.takeIf { it in ToneSounds.STYLES } ?: ToneSounds.DEFAULT_STYLE
        set(v) = sp.edit().putString(KEY_TONE_STYLE, v).apply()

    // ---- Modes ----
    var kidsMode: Boolean
        get() = sp.getBoolean(KEY_KIDS_MODE, false)
        set(v) = sp.edit().putBoolean(KEY_KIDS_MODE, v).apply()

    var kidsAllowed: Set<String>
        get() = sp.getStringSet(KEY_KIDS_ALLOWED, emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet(KEY_KIDS_ALLOWED, v).apply()

    var kidsPin: String
        get() = sp.getString(KEY_KIDS_PIN, "0000") ?: "0000"
        set(v) = sp.edit().putString(KEY_KIDS_PIN, v).apply()

    /**
     * Hidden-apps vault PIN (v1.4.10) — INDEPENDENT of [kidsPin].
     * The vault shipped in v1.4.9 sharing the master/Kids PIN; the
     * vault password is now its own 4-digit PIN (default "0000"),
     * checked by KidsPinActivity "vault" mode and changed from
     * Settings > Kids Mode ("Change hidden apps PIN", KidsPinActivity
     * "change_vault" mode: current vault PIN, then the new PIN
     * twice). The Kids Mode exit PIN and the per-app lock PIN are
     * still [kidsPin] — untouched.
     *
     * NOTE: BackupManager does not export this key yet (it is not
     * part of this release's file set) — a backup restore leaves the
     * vault PIN at its default "0000" while kidsPin restores. The
     * backup owner needs one line: export/import "vaultPin" next to
     * "kidsPin".
     */
    var vaultPin: String
        get() = sp.getString(KEY_VAULT_PIN, "0000") ?: "0000"
        set(v) = sp.edit().putString(KEY_VAULT_PIN, v).apply()

    var performanceMode: Boolean
        get() = sp.getBoolean(KEY_PERF_MODE, false)
        set(v) = sp.edit().putBoolean(KEY_PERF_MODE, v).apply()

    // ---- Auto Game Mode (v1.4.0) ----
    /** True while a game session is active (a game was launched and
     * the user has not returned home since). */
    var gameModeActive: Boolean
        get() = sp.getBoolean(KEY_GAME_MODE_ACTIVE, false)
        set(v) = sp.edit().putBoolean(KEY_GAME_MODE_ACTIVE, v).apply()
    /** Performance Mode state from before the active game session, so
     * returning home can restore it exactly. */
    var gameModePrevPerf: Boolean
        get() = sp.getBoolean(KEY_GAME_MODE_PREV_PERF, false)
        set(v) = sp.edit().putBoolean(KEY_GAME_MODE_PREV_PERF, v).apply()
    /** Package of the game whose exit should offer the
     * picture-settings prompt (null = no prompt pending). Consumed
     * on return home — one offer per game session. */
    var gameModePromptPkg: String?
        get() = sp.getString(KEY_GAME_MODE_PROMPT_PKG, null)
        set(v) = sp.edit().putString(KEY_GAME_MODE_PROMPT_PKG, v).apply()
    /** User chose "Don't ask again" on the Game Mode prompt: never
     * offer the picture-settings switch again (the Performance Mode
     * auto-switch still applies). */
    var gameModeNoPrompt: Boolean
        get() = sp.getBoolean(KEY_GAME_MODE_NO_PROMPT, false)
        set(v) = sp.edit().putBoolean(KEY_GAME_MODE_NO_PROMPT, v).apply()

    // ---- Adhan alert at prayer time (v1.4.0) ----
    /** The adhan banner itself. Default ON (the feature was requested). */
    var adhanAlertEnabled: Boolean
        get() = sp.getBoolean(KEY_ADHAN_ALERT, true)
        set(v) = sp.edit().putBoolean(KEY_ADHAN_ALERT, v).apply()
    /** The adhan sound, separate from the banner: the user can have the
     * banner without sound. Default ON. */
    var adhanSoundEnabled: Boolean
        get() = sp.getBoolean(KEY_ADHAN_SOUND, true)
        set(v) = sp.edit().putBoolean(KEY_ADHAN_SOUND, v).apply()
    /** "yyyy-MM-dd|PrayerKey" of the last adhan alert actually shown —
     * dedupe so a re-delivered alarm never shows the banner twice. */
    var adhanLastFired: String
        get() = sp.getString(KEY_ADHAN_LAST_FIRED, "") ?: ""
        set(v) = sp.edit().putString(KEY_ADHAN_LAST_FIRED, v).apply()

    // ---- In-app self-update (v1.2) ----
    /** Automatic check for a newer release on launch. Default ON. */
    var autoUpdateCheck: Boolean
        get() = sp.getBoolean(KEY_AUTO_UPDATE_CHECK, true)
        set(v) = sp.edit().putBoolean(KEY_AUTO_UPDATE_CHECK, v).apply()

    // ---- Update badge (v1.3.6) ----
    /** Available versionCode the home badge was last shown for (0 = none).
     * One badge per available version: the badge is only (re-)shown when
     * a check finds a code different from this one. Cleared when the
     * installed build is up to date again (update applied). */
    var lastShownUpdateCode: Int
        get() = sp.getInt(KEY_LAST_SHOWN_UPDATE_CODE, 0)
        set(v) = sp.edit().putInt(KEY_LAST_SHOWN_UPDATE_CODE, v).apply()
    /** Available versionCode the user dismissed with "Later" (0 = none).
     * A dismissed version never badges again; cleared together with
     * [lastShownUpdateCode] once the installed build is up to date. */
    var dismissedUpdateCode: Int
        get() = sp.getInt(KEY_DISMISSED_UPDATE_CODE, 0)
        set(v) = sp.edit().putInt(KEY_DISMISSED_UPDATE_CODE, v).apply()
    /**
     * v1.4.3 UPDATE BANNER: available versionCode the small home
     * notification banner was last shown for (0 = none). Same pattern
     * as [lastShownUpdateCode], but for the banner (which only the
     * resume re-check shows — the launch check shows the dialog
     * instead). One banner per available version: a version already
     * bannered is not re-announced. Cleared together with the badge
     * state once the installed build is up to date.
     */
    var updateBannerShownCode: Int
        get() = sp.getInt(KEY_UPDATE_BANNER_SHOWN_CODE, 0)
        set(v) = sp.edit().putInt(KEY_UPDATE_BANNER_SHOWN_CODE, v).apply()
    /**
     * v1.4.21 RESUME UPDATE CHECK: wall-clock time
     * (System.currentTimeMillis) of the last AUTOMATIC update check
     * (launch check or resume check), 0 = never checked. The resume
     * check is time-based: onResume schedules the next check for
     * last + 30 min (or last + 5 min after a failure, see
     * [lastUpdateCheckFailed]) instead of a fresh 30-min delay, so
     * leaving home never resets the schedule.
     */
    var lastUpdateCheckMillis: Long
        get() = sp.getLong(KEY_LAST_UPDATE_CHECK_MILLIS, 0L)
        set(v) = sp.edit().putLong(KEY_LAST_UPDATE_CHECK_MILLIS, v).apply()
    /** v1.4.21: true when the last automatic update check FAILED
     * (network / non-200 / malformed JSON) — the next check is then
     * due ~5 min after it instead of 30 min, so a failed check is
     * retried soon instead of staying invisible. */
    var lastUpdateCheckFailed: Boolean
        get() = sp.getBoolean(KEY_LAST_UPDATE_CHECK_FAILED, false)
        set(v) = sp.edit().putBoolean(KEY_LAST_UPDATE_CHECK_FAILED, v).apply()
    /**
     * v1.4.3 EXACT-ALARM PROMPT: true once the one-time "exact alarms
     * are off, the prayer alert may be late" prompt has been shown.
     * Shown at most once ever — never nagging, never blocking.
     */
    var adhanExactAlarmPromptShown: Boolean
        get() = sp.getBoolean(KEY_ADHAN_EXACT_ALARM_PROMPT_SHOWN, false)
        set(v) = sp.edit().putBoolean(KEY_ADHAN_EXACT_ALARM_PROMPT_SHOWN, v).apply()

    /**
     * v1.4.6 PHONE REMOTE INSIDE OTHER APPS: true once the one-time
     * prompt offering system Settings > Accessibility (so the phone's
     * Back/Home buttons work inside other apps) has been shown.
     * Shown at most once ever — never nagging, never blocking.
     */
    var remoteInAppsPromptShown: Boolean
        get() = sp.getBoolean(KEY_REMOTE_IN_APPS_PROMPT_SHOWN, false)
        set(v) = sp.edit().putBoolean(KEY_REMOTE_IN_APPS_PROMPT_SHOWN, v).apply()

    // ---- Phone pairing ----
    var pairingCode: String
        get() = sp.getString(KEY_PAIR_CODE, null) ?: generatePairCode()
        set(v) = sp.edit().putString(KEY_PAIR_CODE, v).apply()
    var phoneToken: String?
        get() = sp.getString(KEY_TOKEN, null)
        set(v) = sp.edit().putString(KEY_TOKEN, v).apply()

    fun generatePairCode(): String {
        val code = (1000..9999).random().toString()
        pairingCode = code
        return code
    }

    companion object {
        /** Current settings-storage version (see migrateIfNeeded). */
        const val SETTINGS_VERSION = 1
        const val KEY_SETTINGS_VERSION = "settings_version"
        const val KEY_ORDER = "app_order"
        const val KEY_HIDDEN = "hidden_apps"
        const val KEY_FAVORITES = "favorite_apps"
        const val KEY_FAVORITES_SEEDED = "favorites_seeded"
        const val KEY_LOCKED = "locked_apps"
        const val KEY_RECENT = "recent_apps"
        const val KEY_DEFAULT_IPTV = "default_iptv"
        const val KEY_DEFAULT_VIDEO = "default_video"
        const val KEY_WALLPAPER = "wallpaper_level"
        const val KEY_ACCENT = "accent_color"
        const val KEY_CITY = "city"
        const val KEY_WEATHER_TEMP = "weather_temp_c"
        const val KEY_WEATHER_CODE = "weather_code"
        const val KEY_WEATHER_FETCHED_AT = "weather_fetched_at"
        const val KEY_WEATHER_FORECAST = "weather_forecast"
        const val KEY_ICON_SIZE = "icon_size"
        const val KEY_ICON_SHAPE = "icon_shape"
        const val KEY_ICON_STYLE = "icon_style"
        const val KEY_LANGUAGE = "language"
        const val KEY_FONT_SIZE = "font_size"
        const val KEY_THEME = "theme_id"
        const val KEY_SCREENSAVER_TIMEOUT = "screensaver_timeout_min"
        const val KEY_SECTION_ORDER = "section_order"
        const val KEY_CLOCK = "clock_style"
        const val KEY_MENU_ALPHA = "menu_transparency"
        const val KEY_BAR_COLOR = "bar_color"
        const val KEY_KIDS_MODE = "kids_mode"
        const val KEY_KIDS_ALLOWED = "kids_allowed"
        const val KEY_KIDS_PIN = "kids_pin"
        const val KEY_VAULT_PIN = "vault_pin"
        const val KEY_TONE_ENABLED = "tone_enabled"
        const val KEY_TONE_STYLE = "tone_style"
        const val KEY_PERF_MODE = "performance_mode"
        const val KEY_GAME_MODE_ACTIVE = "game_mode_active"
        const val KEY_GAME_MODE_PREV_PERF = "game_mode_prev_perf"
        const val KEY_GAME_MODE_PROMPT_PKG = "game_mode_prompt_pkg"
        const val KEY_GAME_MODE_NO_PROMPT = "game_mode_no_prompt"
        const val KEY_AUTO_UPDATE_CHECK = "auto_update_check"
        const val KEY_ADHAN_ALERT = "adhan_alert_enabled"
        const val KEY_ADHAN_SOUND = "adhan_sound_enabled"
        const val KEY_ADHAN_LAST_FIRED = "adhan_last_fired"
        const val KEY_LAST_SHOWN_UPDATE_CODE = "last_shown_update_code"
        const val KEY_DISMISSED_UPDATE_CODE = "dismissed_update_code"
        const val KEY_UPDATE_BANNER_SHOWN_CODE = "update_banner_shown_code"
        const val KEY_LAST_UPDATE_CHECK_MILLIS = "last_update_check_millis"
        const val KEY_LAST_UPDATE_CHECK_FAILED = "last_update_check_failed"
        const val KEY_ADHAN_EXACT_ALARM_PROMPT_SHOWN = "adhan_exact_alarm_prompt_shown"
        const val KEY_REMOTE_IN_APPS_PROMPT_SHOWN = "remote_in_apps_prompt_shown"
        const val KEY_PAIR_CODE = "pairing_code"
        const val KEY_TOKEN = "phone_token"

        val DEFAULT_SECTIONS = listOf("hero", "quick", "apps", "wallpapers")

        /** Default favorites when the user has never chosen any. */
        val DEFAULT_FAVORITE_PACKAGES = listOf(
            "com.google.android.youtube.tv",
            "com.google.android.youtube",
            "com.netflix.ninja",
            "com.amazon.amazonvideo.livingroom"
        )
    }
}
