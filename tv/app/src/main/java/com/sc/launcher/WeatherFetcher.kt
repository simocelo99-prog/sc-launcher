package com.sc.launcher

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * REAL WEATHER (v1.3.8, forecast extended v1.4.0) — current conditions
 * + 3-day forecast for Cairo from Open-Meteo (free, no API key, no
 * account):
 *   GET https://api.open-meteo.com/v1/forecast?latitude=30.0444
 *       &longitude=31.2357&current=temperature_2m,weather_code
 *       &daily=temperature_2m_max,temperature_2m_min,weather_code
 *       &forecast_days=3&timezone=auto
 *
 * - Cairo is FIXED: the card already says Cairo and these are its
 *   coordinates. (Settings offers other cities for the LABEL only; the
 *   fetched temperature is always Cairo's — see the v1.3.8 note in
 *   MainActivity.applyWeather.)
 * - No new permissions: INTERNET was already declared (update checks).
 * - Every fetch runs on a background thread; the callback runs on the
 *   main thread; home startup is never blocked on the network.
 * - The last good value is cached in Prefs (temperature + WMO code +
 *   3-day forecast + fetch time). Offline, the card keeps showing that
 *   last-known REAL value — never a hardcoded temperature. With no
 *   cache at all and a failed fetch, the card shows "—" and no icon
 *   rather than inventing a temperature; the forecast rows simply stay
 *   empty (no fake forecast numbers, ever).
 * - Refresh policy (MainActivity): every 2 h while home is visible,
 *   plus on home resume when the cached value is older than 2 h.
 *   A failed fetch never clears the cache and never shows an error.
 *   The forecast rides the SAME fetch and the SAME 2 h refresh as the
 *   current temperature — no extra network call.
 */
object WeatherFetcher {

    /** Cairo (30.0444 N, 31.2357 E) — matches the card's city label. */
    const val FORECAST_URL =
        "https://api.open-meteo.com/v1/forecast?latitude=30.0444&longitude=31.2357" +
            "&current=temperature_2m,weather_code" +
            "&daily=temperature_2m_max,temperature_2m_min,weather_code" +
            "&forecast_days=3&timezone=auto"

    /** Refresh interval: 2 hours (the user asked for every 2–3 hours). */
    const val REFRESH_INTERVAL_MS = 2 * 60 * 60 * 1000L

    /** One forecast day: Open-Meteo date ("yyyy-MM-dd"), high/low °C,
     * and the day's WMO weather code (same table as [iconForCode]). */
    data class DayForecast(
        val date: String,
        val highC: Double,
        val lowC: Double,
        val code: Int
    )

    data class Weather(
        val tempC: Double,
        val code: Int,
        /** Today + next 2 days from the live "daily" block; empty when
         * the response had no usable daily data (never invented). */
        val forecast: List<DayForecast> = emptyList()
    )

    /**
     * Forecast cache codec (v1.4.0): the 3 days are stored in Prefs as
     * ONE string, "yyyy-MM-dd,high,low,code;..." (doubles formatted
     * with Locale.US so a comma-decimal locale can never corrupt it).
     * [decodeForecast] drops any malformed day instead of crashing and
     * caps the result at 3 days; an empty string decodes to an empty
     * list (no cache = no forecast rows, never fake numbers).
     */
    fun encodeForecast(days: List<DayForecast>): String =
        days.take(3).joinToString(";") { day ->
            "${day.date}," +
                String.format(java.util.Locale.US, "%.1f", day.highC) + "," +
                String.format(java.util.Locale.US, "%.1f", day.lowC) + "," +
                day.code
        }

    fun decodeForecast(raw: String): List<DayForecast> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DayForecast>()
        for (part in raw.split(";")) {
            if (out.size >= 3) break
            val f = part.split(",")
            if (f.size != 4) continue
            try {
                val high = f[1].toDouble()
                val low = f[2].toDouble()
                val code = f[3].toInt()
                if (high.isNaN() || low.isNaN() || code < 0) continue
                out += DayForecast(f[0], high, low, code)
            } catch (e: Exception) {
                // Malformed cached day: skip it, keep the rest.
            }
        }
        return out
    }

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
            val root = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val current = root.optJSONObject("current") ?: return null
            val temp = current.optDouble("temperature_2m", Double.NaN)
            val code = current.optInt("weather_code", -1)
            if (temp.isNaN() || code < 0) return null
            // v1.4.0: daily forecast (today + next 2 days). Any missing
            // or short array just yields fewer days — never invented
            // values; a missing "daily" block yields an empty list.
            val forecast = parseDaily(root.optJSONObject("daily"))
            Weather(temp, code, forecast)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Parses the Open-Meteo "daily" block (parallel arrays time[],
     * temperature_2m_max[], temperature_2m_min[], weather_code[]) into
     * at most 3 [DayForecast]s. Days with a missing/invalid high, low
     * or code are skipped; if the arrays disagree in length, only the
     * days present in ALL of them are used.
     */
    private fun parseDaily(daily: JSONObject?): List<DayForecast> {
        if (daily == null) return emptyList()
        val times = daily.optJSONArray("time") ?: return emptyList()
        val highs = daily.optJSONArray("temperature_2m_max") ?: return emptyList()
        val lows = daily.optJSONArray("temperature_2m_min") ?: return emptyList()
        val codes = daily.optJSONArray("weather_code") ?: return emptyList()
        val count = minOf(times.length(), highs.length(), lows.length(), codes.length(), 3)
        val out = mutableListOf<DayForecast>()
        for (i in 0 until count) {
            val date = times.optString(i, "").takeIf { it.isNotBlank() } ?: continue
            val high = highs.optDouble(i, Double.NaN)
            val low = lows.optDouble(i, Double.NaN)
            val code = codes.optInt(i, -1)
            if (high.isNaN() || low.isNaN() || code < 0) continue
            out += DayForecast(date, high, low, code)
        }
        return out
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
