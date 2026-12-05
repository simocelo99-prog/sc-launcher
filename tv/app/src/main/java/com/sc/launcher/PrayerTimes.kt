package com.sc.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Prayer times (v1.3.8) — today's times for Cairo, from the free Aladhan
 * API (no API key, no account):
 *   GET https://api.aladhan.com/v1/timingsByCity?city=Cairo&country=Egypt&method=5
 * method=5 is the Egyptian General Authority of Survey — the same
 * calculation the launcher's Cairo context already implies. The city is
 * fixed to Cairo on purpose (the launcher's weather card is Cairo-based
 * too); it is NOT taken from prefs.city, so a user who changed the
 * weather city does not silently get prayer times for another city.
 *
 * CACHE / FETCH RULES (never fake times):
 * - The timings for one day are fetched ONCE: if the cached day is
 *   today's date, the cache is used and no network call is made.
 * - On open with a stale (or missing) cache, the fetch runs on a
 *   background thread; the home screen and the sidebar are never
 *   blocked on it — the panel shows the cached day (if any) or a
 *   loading state while the fetch runs.
 * - OFFLINE with a stale cache: the last cached day's times are shown
 *   with a "last saved" note (they are real fetched times, just from
 *   an earlier day — never invented).
 * - OFFLINE with NO cache at all: the panel shows a neutral
 *   "unavailable" state. Times are never guessed or hard-coded.
 *
 * No new permissions: INTERNET is already declared (phone companion
 * server + self-update). No new dependencies: HttpURLConnection +
 * org.json, same as UpdateChecker.
 */
object PrayerTimes {

    const val API_URL =
        "https://api.aladhan.com/v1/timingsByCity?city=Cairo&country=Egypt&method=5"

    /** The prayers shown, in order. Sunrise is not a prayer, but the
     * user asked for it alongside the five prayers; Midnight is shown
     * too (trivial — the API returns it in the same object). */
    val DISPLAY_KEYS = listOf(
        "Fajr", "Sunrise", "Dhuhr", "Asr", "Maghrib", "Isha", "Midnight"
    )

    /** The five prayers that count for "next prayer" (Sunrise and
     * Midnight are times, not prayers). */
    private val PRAYER_KEYS = listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")

    private const val PREFS_NAME = "sc_prayer_times"
    private const val KEY_DATE = "date"          // yyyy-MM-dd, device date
    private const val KEY_TIMINGS = "timings"    // raw timings JSON object

    private val mainHandler = Handler(Looper.getMainLooper())

    /** One day of timings, as fetched from the API. Times are the raw
     * "HH:mm" strings exactly as returned (any " (+01)" suffix the API
     * may attach is stripped on parse). */
    data class Day(val dateKey: String, val timings: Map<String, String>) {
        fun time(key: String): String? = timings[key]
    }

    sealed class LoadResult {
        /** Times to show. [isStale] = true when these are the last
         * cached day's times because today's fetch failed (offline). */
        data class Ready(val day: Day, val isStale: Boolean) : LoadResult()
        /** No cached times at all and the fetch failed — show the
         * neutral "unavailable" state, never invented times. */
        object Unavailable : LoadResult()
    }

    /** Today's date key, in the device timezone. */
    fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Load today's times: cached when fresh, else fetch in the
     * background. [callback] always runs on the main thread. */
    fun load(context: Context, callback: (LoadResult) -> Unit) {
        val cached = readCache(context)
        if (cached != null && cached.dateKey == todayKey()) {
            // Fresh cache — no network call at all today.
            callback(LoadResult.Ready(cached, isStale = false))
            return
        }
        Thread {
            val fresh = fetchToday()
            val result: LoadResult = when {
                fresh != null -> {
                    saveCache(context, fresh)
                    LoadResult.Ready(fresh, isStale = false)
                }
                cached != null -> LoadResult.Ready(cached, isStale = true)
                else -> LoadResult.Unavailable
            }
            mainHandler.post { callback(result) }
        }.apply { isDaemon = true; start() }
    }

    /**
     * The NEXT upcoming prayer: the first of Fajr/Dhuhr/Asr/Maghrib/Isha
     * whose time is still ahead of [now]. Returns the key plus true
     * when every prayer today has passed — then the next prayer is
     * tomorrow's Fajr. Sunrise/Midnight never count as "next prayer".
     */
    fun nextPrayer(day: Day, now: Calendar = Calendar.getInstance()): Pair<String, Boolean> {
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        for (key in PRAYER_KEYS) {
            val minutes = day.time(key)?.let { parseMinutes(it) } ?: continue
            if (minutes > nowMinutes) return key to false
        }
        return "Fajr" to true
    }

    /** "HH:mm" -> minutes since midnight, or null when unparseable. */
    fun parseMinutes(raw: String): Int? {
        return try {
            val hhmm = raw.trim().substringBefore(" ")
            val parts = hhmm.split(":")
            if (parts.size != 2) return null
            val h = parts[0].toInt()
            val m = parts[1].toInt()
            if (h !in 0..23 || m !in 0..59) null else h * 60 + m
        } catch (e: Exception) {
            null
        }
    }

    /** "HH:mm" (24h, as returned by the API) -> the launcher's 12h
     * clock format ("hh:mm a", locale-aware — Arabic when Arabic is
     * active, via TvLocale). Falls back to the raw string when the
     * value cannot be parsed, so a weird API value is shown as-is
     * rather than dropped. */
    fun displayTime(raw: String): String {
        val minutes = parseMinutes(raw) ?: return raw
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minutes / 60)
            set(Calendar.MINUTE, minutes % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return SimpleDateFormat("hh:mm a", Locale.getDefault()).format(cal.time)
    }

    // ---- Network ----

    /** One fetch of today's timings, or null on ANY failure (no network,
     * non-200, malformed JSON, missing timings). Never throws. */
    private fun fetchToday(): Day? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "SC-Launcher")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val timingsJson = JSONObject(text)
                .optJSONObject("data")
                ?.optJSONObject("timings")
                ?: return null
            val timings = DISPLAY_KEYS.associateWith { key ->
                timingsJson.optString(key, "").trim()
            }.filterValues { it.isNotBlank() }
            // All seven keys must be present — a partial object is not
            // usable (it would show a half-empty panel), so treat it
            // as a failed fetch and fall back to the cache instead.
            if (timings.size != DISPLAY_KEYS.size) return null
            Day(todayKey(), timings)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ---- Cache (dedicated prefs file — prayer data only) ----

    private fun readCache(context: Context): Day? {
        return try {
            val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val date = sp.getString(KEY_DATE, null) ?: return null
            val raw = sp.getString(KEY_TIMINGS, null) ?: return null
            val json = JSONObject(raw)
            val timings = DISPLAY_KEYS.associateWith { key ->
                json.optString(key, "").trim()
            }.filterValues { it.isNotBlank() }
            if (timings.size != DISPLAY_KEYS.size) null else Day(date, timings)
        } catch (e: Exception) {
            null
        }
    }

    private fun saveCache(context: Context, day: Day) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DATE, day.dateKey)
                .putString(KEY_TIMINGS, JSONObject(day.timings as Map<*, *>).toString())
                .apply()
        } catch (e: Exception) {
            // Cache failure is non-fatal — the fetched times are still
            // shown this session; tomorrow just re-fetches.
        }
    }
}
