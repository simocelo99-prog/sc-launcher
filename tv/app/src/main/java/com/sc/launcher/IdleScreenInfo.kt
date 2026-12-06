package com.sc.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Elegant idle screen info (v1.4.0) — the REAL weather + next-prayer
 * countdown shown on the screensaver, under the big clock.
 *
 * REUSES the v1.3.8 data, adds NO fetch path and NO API call of its own:
 * - Weather: read straight from the Prefs cache (the same cache
 *   MainActivity.applyWeather paints from). Home owns the refresh
 *   policy (every 2 h while visible, on resume when stale), so by the
 *   time the idle timer fires the cache is fresh. The idle screen
 *   never fetches weather itself.
 * - Next prayer: the same shared [PrayerTimes.load] path the home
 *   countdown (PrayerCountdown) and the Hijri date (HijriDateDisplay)
 *   use — cache-first, fetch on a background thread only when the
 *   cached day is stale. No new endpoint, no new fetch code.
 *
 * HONESTY RULES (same as PrayerTimes / PrayerCountdown — never fake):
 * - No cached weather yet: the weather row stays GONE — nothing is
 *   shown rather than an invented temperature.
 * - No cached prayer times yet, or only an earlier day's times: the
 *   whole prayer block stays GONE until today's real times arrive.
 * - After Isha, the next prayer is tomorrow's Fajr — but tomorrow's
 *   times are not fetched yet, so no countdown digits are shown for
 *   it: the block reads "Fajr / tomorrow" (localized). At midnight
 *   the cached day rolls over, today's times are re-loaded, and the
 *   countdown resumes.
 *
 * Non-interactive display only: not focusable, no click handler, so
 * D-pad navigation is untouched (any key dismisses the screensaver
 * via ScreensaverActivity.dispatchKeyEvent). Animation-free: this
 * never touches app launching. Language follows the launcher's
 * setting via string resources (TvLocale).
 */
class IdleScreenInfo {

    private companion object {
        /** Tick interval while the idle screen is visible. */
        const val TICK_MS = 30_000L
        /** Re-try a prayer-times load at most this often while no
         * usable times are cached (offline / waiting for a fetch) —
         * avoids queueing a load attempt on every tick. */
        const val LOAD_RETRY_MS = 5 * 60_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var weatherIconView: TextView? = null
    private var weatherTempView: TextView? = null
    private var weatherRow: View? = null
    private var prayerBlock: View? = null
    private var prayerNameView: TextView? = null
    private var prayerCountdownView: TextView? = null

    /** Today's cached timings (null until PrayerTimes.load answers).
     * Kept across stop()/start() so a re-open shows instantly. */
    private var day: PrayerTimes.Day? = null
    private var loadInFlight = false
    private var lastLoadAttemptMs = 0L
    private var started = false

    private val tick: Runnable = Runnable {
        if (!started) return@Runnable
        refreshPrayer()
        handler.postDelayed(tick, TICK_MS)
    }

    /**
     * Start showing weather + next prayer in the given views; safe to
     * call again after [stop]. Call from onCreate; [stop] from
     * onDestroy. The prayer label view is static text (already set by
     * the caller to R.string.prayer_next) — only the name/countdown
     * are driven here.
     */
    fun start(
        context: Context,
        weatherRow: View,
        weatherIconView: TextView,
        weatherTempView: TextView,
        prayerBlock: View,
        prayerNameView: TextView,
        prayerCountdownView: TextView
    ) {
        this.context = context
        this.weatherRow = weatherRow
        this.weatherIconView = weatherIconView
        this.weatherTempView = weatherTempView
        this.prayerBlock = prayerBlock
        this.prayerNameView = prayerNameView
        this.prayerCountdownView = prayerCountdownView
        started = true
        showWeather()
        loadTimes()
        refreshPrayer()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(tick)
        context = null
        weatherRow = null
        weatherIconView = null
        weatherTempView = null
        prayerBlock = null
        prayerNameView = null
        prayerCountdownView = null
    }

    // ---- Weather (cache-only, never fetched here) ----

    /** Paints the weather row from the Prefs cache; GONE with no
     * cache yet (see the honesty rules above). No city label: the
     * fetched temperature is always Cairo's (v1.3.8), so no place
     * name is claimed at all. */
    private fun showWeather() {
        val ctx = context ?: return
        val prefs = Prefs(ctx)
        val row = weatherRow
        if (row == null) return
        if (!prefs.hasWeatherCache()) {
            if (row.visibility != View.GONE) row.visibility = View.GONE
            return
        }
        val icon = WeatherFetcher.iconForCode(prefs.weatherCode)
        weatherIconView?.let {
            if (it.text.toString() != icon.glyph) it.text = icon.glyph
            it.setTextColor(icon.color)
        }
        val tempText = "${prefs.weatherTempC.roundToInt()}°"
        weatherTempView?.let {
            if (it.text.toString() != tempText) it.text = tempText
        }
        if (row.visibility != View.VISIBLE) row.visibility = View.VISIBLE
    }

    // ---- Next prayer (shared PrayerTimes.load path) ----

    /** One load through the shared v1.3.8 path (cache-first, fetch
     * on a background thread when stale — see PrayerTimes.load).
     * Throttled so repeated ticks while offline do not queue loads. */
    private fun loadTimes() {
        val ctx = context ?: return
        if (loadInFlight) return
        val now = System.currentTimeMillis()
        if (now - lastLoadAttemptMs < LOAD_RETRY_MS) return
        lastLoadAttemptMs = now
        loadInFlight = true
        PrayerTimes.load(ctx) { result ->
            loadInFlight = false
            if (!started) return@load
            day = when (result) {
                is PrayerTimes.LoadResult.Ready -> result.day
                is PrayerTimes.LoadResult.Unavailable -> null
            }
            refreshPrayer()
        }
    }

    private fun refreshPrayer() {
        val ctx = context
        val block = prayerBlock
        val nameView = prayerNameView
        val countdownView = prayerCountdownView
        if (ctx == null || block == null || nameView == null || countdownView == null || !started) return
        val cached = day
        // No times yet, or only an earlier day's times: show nothing
        // (see the honesty rules above) and retry the load on a
        // throttled schedule.
        if (cached == null || cached.dateKey != PrayerTimes.todayKey()) {
            if (block.visibility != View.GONE) block.visibility = View.GONE
            loadTimes()
            return
        }
        val now = Calendar.getInstance()
        val (nextKey, nextIsTomorrow) = PrayerTimes.nextPrayer(cached, now)
        val name = prayerName(ctx, nextKey)
        val countdown = if (nextIsTomorrow) {
            // Tomorrow's Fajr: no time shown — its times are not
            // fetched yet, so a countdown would be invented.
            ctx.getString(R.string.idle_prayer_tomorrow)
        } else {
            val target = cached.time(nextKey)?.let { PrayerTimes.parseMinutes(it) }
            val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            val remaining = if (target != null) target - nowMinutes else null
            if (remaining == null || remaining <= 0) {
                // Unparseable time (should not happen — the cache is
                // validated on fetch): hide rather than show a wrong
                // countdown. The next tick re-derives it.
                if (block.visibility != View.GONE) block.visibility = View.GONE
                return
            }
            ctx.getString(R.string.idle_prayer_in, formatRemaining(remaining))
        }
        // Only setText when the string changed — the tick runs every
        // 30 s but the text only changes once a minute.
        if (nameView.text.toString() != name) nameView.text = name
        if (countdownView.text.toString() != countdown) countdownView.text = countdown
        if (block.visibility != View.VISIBLE) block.visibility = View.VISIBLE
    }

    /** Remaining minutes -> "H:MM" (Western digits, as in "1:24"). */
    private fun formatRemaining(minutes: Int): String =
        String.format(Locale.US, "%d:%02d", minutes / 60, minutes % 60)

    /** Localized prayer name — the same string resources the Prayer
     * Times panel uses, so the language always matches TvLocale. */
    private fun prayerName(context: Context, key: String): String = context.getString(
        when (key) {
            "Fajr" -> R.string.prayer_fajr
            "Dhuhr" -> R.string.prayer_dhuhr
            "Asr" -> R.string.prayer_asr
            "Maghrib" -> R.string.prayer_maghrib
            "Isha" -> R.string.prayer_isha
            else -> R.string.prayer_fajr
        }
    )
}
