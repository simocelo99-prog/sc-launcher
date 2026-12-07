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
 * "المغرب بعد 1:24" / "Maghrib in 1:24", on the same line as the
 * date in the compact top-right chip (v1.4.16).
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
        /** v1.4.3 MISSED-PRAYER FALLBACK: a prayer counts as missed
         * when its time passed this many minutes ago or less. */
        const val MISSED_WINDOW_MINUTES = 5
        /** The five prayers (Sunrise/Midnight excluded — same keys as
         * PrayerTimes.nextPrayer, whose list is private). */
        val MISSED_PRAYER_KEYS = listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")
    }

    private val handler = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var context: Context? = null

    /**
     * v1.4.3 MISSED-PRAYER FALLBACK: called (main thread) for a prayer
     * whose time passed within the last 5 minutes — (prayerKey,
     * displayTime). MainActivity wires it to
     * [AdhanAlert.fireMissedPrayer], which dedupes via
     * adhanLastFired, so repeat ticks for the same prayer are no-ops
     * there. Null = no fallback (countdown display only).
     */
    var onMissedPrayer: ((prayerKey: String, displayTime: String) -> Unit)? = null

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
        // v1.4.16: 11sp — the countdown shares ONE line with the
        // Gregorian date + Hijri date in the compact chip (XML is
        // 11sp too; keep the override in step with it). Was 16f,
        // which re-inflated the line above the XML size.
        view.textSize = 11f * Prefs(context).fontScale()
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
        // v1.4.3 MISSED-PRAYER FALLBACK: the exact alarm can be
        // revoked / dropped with no other safety net (see AdhanAlert).
        // This tick runs every 30 s while home is visible, so it is
        // the cheap safety net: TODAY's already-cached times only
        // (the stale check above already returned), in-memory, no
        // network, no new load. Any prayer that passed within the
        // last 5 minutes is reported to onMissedPrayer — the
        // dedupe there (adhanLastFired) means a prayer the alarm
        // already fired for is never reported twice, and a prayer
        // the alarm missed fires its banner at most ~5 min late.
        checkMissedPrayers(cached, now)
        val (nextKey, nextIsTomorrow) = PrayerTimes.nextPrayer(cached, now)
        val name = prayerName(ctx, nextKey)
        // v1.4.16: the countdown shares ONE 11sp line with the date +
        // Hijri date, so it carries its own leading " • " separator —
        // the line reads "Mon, Dec 07 • … • 🕌 المغرب in 0:23" and
        // stays clean when this view is GONE.
        val text = " • " + if (nextIsTomorrow) {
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

    /**
     * v1.4.3: report every prayer whose time passed within the last 5
     * minutes to [onMissedPrayer]. [day] is TODAY's cached day (the
     * caller already rejected a stale day) — never an earlier day's
     * times, never an invented time. Sunrise/Midnight are not prayers
     * and are never reported (same five keys as
     * PrayerTimes.nextPrayer). Cheap by construction: [day] is already
     * in memory and this does no I/O at all; the listener itself
     * dedupes via adhanLastFired, so a prayer already alerted by the
     * alarm is a no-op there.
     */
    private fun checkMissedPrayers(day: PrayerTimes.Day, now: Calendar) {
        val listener = onMissedPrayer ?: return
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        for (key in MISSED_PRAYER_KEYS) {
            val minutes = day.time(key)?.let { PrayerTimes.parseMinutes(it) } ?: continue
            val passedMinutes = nowMinutes - minutes
            if (passedMinutes in 0..MISSED_WINDOW_MINUTES) {
                listener(key, day.time(key)?.let { PrayerTimes.displayTime(it) } ?: "")
            }
        }
    }

    /** Prayer name — ALWAYS Arabic (v1.4.9, user request), via
     *  [PrayerTimes.arabicName]. The Context parameter is kept for
     *  the existing call sites; the name no longer reads resources. */
    private fun prayerName(context: Context, key: String): String =
        PrayerTimes.arabicName(key)
}
