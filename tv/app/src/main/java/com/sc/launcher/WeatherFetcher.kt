package com.sc.launcher

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * REAL WEATHER (v1.3.8) — current conditions for Cairo from Open-Meteo
 * (free, no API key, no account):
 *   GET https://api.open-meteo.com/v1/forecast?latitude=30.0444
 *       &longitude=31.2357&current=temperature_2m,weather_code&timezone=auto
 *
 * - Cairo is FIXED: the card already says Cairo and these are its
 *   coordinates. (Settings offers other cities for the LABEL only; the
 *   fetched temperature is always Cairo's — see the v1.3.8 note in
 *   MainActivity.applyWeather.)
 * - No new permissions: INTERNET was already declared (update checks).
 * - Every fetch runs on a background thread; the callback runs on the
 *   main thread; home startup is never blocked on the network.
 * - The last good value is cached in Prefs (temperature + WMO code +
 *   fetch time). Offline, the card keeps showing that last-known REAL
 *   value — never a hardcoded temperature. With no cache at all and a
 *   failed fetch, the card shows "—" and no icon rather than inventing
 *   a temperature.
 * - Refresh policy (MainActivity): every 2 h while home is visible,
 *   plus on home resume when the cached value is older than 2 h.
 *   A failed fetch never clears the cache and never shows an error.
 */
object WeatherFetcher {

    /** Cairo (30.0444 N, 31.2357 E) — matches the card's city label. */
    const val FORECAST_URL =
        "https://api.open-meteo.com/v1/forecast?latitude=30.0444&longitude=31.2357" +
            "&current=temperature_2m,weather_code&timezone=auto"

    /** Refresh interval: 2 hours (the user asked for every 2–3 hours). */
    const val REFRESH_INTERVAL_MS = 2 * 60 * 60 * 1000L

    data class Weather(val tempC: Double, val code: Int)

    /** Glyph + tint for a condition icon, drawn as text like the old "☀". */
    data class ConditionIcon(val glyph: String, val color: Int)

    private val mainHandler = Handler(Looper.getMainLooper())

    /** True when there is no cached value or it is older than [REFRESH_INTERVAL_MS]. */
    fun isStale(fetchedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        fetchedAtMs <= 0L || nowMs - fetchedAtMs >= REFRESH_INTERVAL_MS

    /**
     * One-shot fetch on a background thread; [callback] runs on the main
     * thread with the live conditions, or null on ANY failure (no network,
     * non-200, malformed JSON, missing fields) — the caller keeps the
     * cached value in that case.
     */
    fun fetch(callback: (Weather?) -> Unit) {
        Thread {
            val result = fetchSync()
            mainHandler.post { callback(result) }
        }.start()
    }

    private fun fetchSync(): Weather? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(FORECAST_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "SC-Launcher")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val current = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                .optJSONObject("current") ?: return null
            val temp = current.optDouble("temperature_2m", Double.NaN)
            val code = current.optInt("weather_code", -1)
            if (temp.isNaN() || code < 0) return null
            Weather(temp, code)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * WMO weather-code table (https://open-meteo.com/en/docs — "WMO
     * Weather interpretation codes"): 0 clear, 1/2/3 mainly clear /
     * partly cloudy / overcast, 45/48 fog, 51/53/55 drizzle, 56/57
     * freezing drizzle, 61/63/65 rain, 66/67 freezing rain, 71/73/75
     * snow, 77 snow grains, 80/81/82 rain showers, 85/86 snow showers,
     * 95 thunderstorm, 96/99 thunderstorm with hail. Unknown codes fall
     * back to a neutral grey cloud — never a sun that implies "clear".
     */
    fun iconForCode(code: Int): ConditionIcon = when (code) {
        0 -> ConditionIcon("☀", Color.parseColor("#FFC107"))
        1 -> ConditionIcon("🌤", Color.parseColor("#FFC107"))
        2 -> ConditionIcon("⛅", Color.parseColor("#FFC107"))
        3 -> ConditionIcon("☁", Color.parseColor("#B0BEC5"))
        45, 48 -> ConditionIcon("🌫", Color.parseColor("#B0BEC5"))
        51, 53, 55, 56, 57 -> ConditionIcon("🌦", Color.parseColor("#64B5F6"))
        61, 63, 65, 66, 67, 80, 81, 82 -> ConditionIcon("🌧", Color.parseColor("#64B5F6"))
        71, 73, 75, 77, 85, 86 -> ConditionIcon("❄", Color.parseColor("#B3E5FC"))
        95, 96, 99 -> ConditionIcon("⛈", Color.parseColor("#FFCA28"))
        else -> ConditionIcon("☁", Color.parseColor("#9E9E9E"))
    }
}
