package com.sc.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import java.util.Calendar
import java.util.Locale

/**
 * Next-prayer countdown on the home screen (v1.4.0) — e.g.
 * "المغرب بعد 1:24" / "Maghrib in 1:24", shown in the top bar
 * under the clock + date.
 *
 * REUSES the v1.3.8 prayer-times data: the timings come only from
 * [PrayerTimes.load] (its own cache + Aladhan fetch — the same call
 * the Prayer Times panel makes). This file adds NO fetch path and NO
 * API call of its own.
 *
 * HONESTY RULES (same as PrayerTimes — never fake a time):
 * - No cached times yet (never fetched / offline with no cache):
 *   the view stays GONE — nothing is shown rather than a countdown
 *   to an invented time.
 * - Only TODAY's cached times are ever used for the countdown. A
 *   stale cache from an earlier day is ignored (its times belong to
 *   that day, not today), so the view stays hidden until today's
 *   times arrive.
 * - After Isha, the next prayer is tomorrow's Fajr — but tomorrow's
 *   times are not fetched yet, so no time is shown for it: the view
 *   just reads "الفجر غدًا" / "Fajr tomorrow" with no countdown
 *   digits. At midnight the cached day rolls over, today's times
 *   are re-loaded, and the countdown resumes.
 *
 * Non-interactive display only: not focusable, no click handler,
 * so D-pad navigation is untouched. Updates every 30 s while home
 * is visible (started in MainActivity.onResume, stopped in
 * onPause); the text is only re-set when it actually changed, so
 * the tick never re-lays out the top bar for no reason. Language
 * follows the launcher's setting via string resources (TvLocale) —
 * Arabic prayer names + "بعد" when Arabic is active, English
 * otherwise. Animation-free: this never touches app launching.
 */
class PrayerCountdown {

    private companion object {
        /** Tick interval while home is visible. */
        const val TICK_MS = 30_000L
        /** Re-try a load at most this often while no usable times are
         * cached (offline / waiting for a fetch) — avoids queueing a
         * load attempt on every tick. */
        const val LOAD_RETRY_MS = 5 * 60_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var context: Context? = null

    /** Today's cached timings (null until PrayerTimes.load answers).
     * Kept across stop()/start() so a resume shows instantly. */
    private var day: PrayerTimes.Day? = null
    private var loadInFlight = false
    private var lastLoadAttemptMs = 0L
    private var started = false

    private val tick: Runnable = Runnable {
        if (!started) return@Runnable
        refresh()
        handler.postDelayed(tick, TICK_MS)
    }

    /** Start showing the countdown in [view]; safe to call again
     * after [stop]. Call from onResume; [stop] from onPause. */
    fun start(context: Context, view: TextView) {
        this.context = context
        this.view = view
        // Match the clock's user font scale (MainActivity.updateClock
        // does the same for clockTime/clockDate).
        view.textSize = 16f * Prefs(context).fontScale()
        started = true
        loadTimes()
        refresh()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(tick)
        view = null
        context = null
    }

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
            refresh()
        }
    }

    private fun refresh() {
        val ctx = context
        val v = view
        if (ctx == null || v == null || !started) return
        val cached = day
        // No times yet, or only an earlier day's times: show nothing
        // (see the honesty rules above) and retry the load on a
        // throttled schedule.
        if (cached == null || cached.dateKey != PrayerTimes.todayKey()) {
            v.visibility = View.GONE
            loadTimes()
            return
        }
        val now = Calendar.getInstance()
        val (nextKey, nextIsTomorrow) = PrayerTimes.nextPrayer(cached, now)
        val name = prayerName(ctx, nextKey)
        val text = if (nextIsTomorrow) {
            // Tomorrow's Fajr: no time shown — its times are not
            // fetched yet, so a countdown would be invented.
            ctx.getString(R.string.prayer_countdown_tomorrow, name)
        } else {
            val target = cached.time(nextKey)?.let { PrayerTimes.parseMinutes(it) }
            val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            val remaining = if (target != null) target - nowMinutes else null
            if (remaining == null || remaining <= 0) {
                // Unparseable time (should not happen — the cache is
                // validated on fetch): hide rather than show a wrong
                // countdown. The next tick re-derives it.
                v.visibility = View.GONE
                return
            }
            ctx.getString(
                R.string.prayer_countdown,
                name,
                formatRemaining(remaining)
            )
        }
        // Only setText when the string changed — the tick runs every
        // 30 s but the text only changes once a minute.
        if (v.text.toString() != text) v.text = text
        if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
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
