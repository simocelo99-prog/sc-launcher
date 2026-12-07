package com.sc.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import java.util.Calendar

/**
 * Hijri date on the home screen (v1.4.0) — e.g. "١٤ جمادى الآخرة ١٤٤٧هـ"
 * / "14 Jumada II 1447H", on the same line as the Gregorian date in
 * the compact top-right chip (v1.4.16).
 *
 * REUSES the v1.3.8 prayer-times data: the date comes ONLY from the
 * Aladhan response's date.hijri object (see PrayerTimes.HijriDate) —
 * the same fetch that already loads today's prayer times, cached with
 * it on the same daily refresh. This file adds NO fetch path and NO
 * API call of its own, and the Hijri date is NEVER computed locally
 * from the Gregorian date.
 *
 * HONESTY RULES (same as PrayerTimes — never fake a date):
 * - No cached prayer data yet (never fetched / offline with no cache),
 *   or the cache has no Hijri date (e.g. cached before v1.4.0): the
 *   view stays GONE — nothing is shown rather than an invented date.
 * - Only TODAY's cached day is ever used. A stale cache from an
 *   earlier day is ignored (its Hijri date belongs to that day), so
 *   the view stays hidden until today's data arrives.
 * - A one-shot refresh is scheduled for just after midnight, so the
 *   date rolls over even if home stays visible overnight.
 *
 * Non-interactive display only: not focusable, no click handler, so
 * D-pad navigation is untouched. Language follows the launcher's
 * setting (TvLocale) — Arabic month names + Eastern Arabic digits
 * when Arabic is active, transliterated English names otherwise.
 * Animation-free: this never touches app launching.
 */
class HijriDateDisplay {

    private val handler = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var context: Context? = null
    private var loadInFlight = false
    private var started = false

    /** Midnight rollover: re-load once just after midnight so the
     * date updates even if home stays visible overnight. */
    private val midnightRefresh = Runnable {
        if (!started) return@Runnable
        loadDate()
        scheduleMidnightRefresh()
    }

    /** Start showing the Hijri date in [view]; safe to call again
     * after [stop]. Call from onResume; [stop] from onPause. */
    fun start(context: Context, view: TextView) {
        this.context = context
        this.view = view
        // v1.4.16: 11sp — the Hijri date shares ONE line with the
        // Gregorian date + countdown in the compact chip (XML is
        // 11sp too; keep the override in step with it). Was 16f,
        // which re-inflated the line above the XML size.
        view.textSize = 11f * Prefs(context).fontScale()
        started = true
        loadDate()
        scheduleMidnightRefresh()
    }

    fun stop() {
        started = false
        handler.removeCallbacks(midnightRefresh)
        view = null
        context = null
    }

    private fun scheduleMidnightRefresh() {
        handler.removeCallbacks(midnightRefresh)
        val now = Calendar.getInstance()
        val nextMidnight = (now.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val delay = (nextMidnight.timeInMillis - now.timeInMillis)
            .coerceAtLeast(60_000L)
        handler.postDelayed(midnightRefresh, delay)
    }

    /** One load through the shared v1.3.8 path (cache-first, fetch
     * on a background thread when stale — see PrayerTimes.load). */
    private fun loadDate() {
        val ctx = context ?: return
        if (loadInFlight) return
        loadInFlight = true
        PrayerTimes.load(ctx) { result ->
            loadInFlight = false
            if (!started) return@load
            val day = when (result) {
                is PrayerTimes.LoadResult.Ready -> result.day
                is PrayerTimes.LoadResult.Unavailable -> null
            }
            show(day)
        }
    }

    private fun show(day: PrayerTimes.Day?) {
        val ctx = context
        val v = view
        if (ctx == null || v == null || !started) return
        // No (usable) Hijri date, or only an earlier day's: hide
        // rather than show a fake or stale date.
        val hijri = day?.takeIf { it.dateKey == PrayerTimes.todayKey() }?.hijri
        if (hijri == null) {
            if (v.visibility != View.GONE) v.visibility = View.GONE
            return
        }
        // v1.4.16: the Hijri date shares ONE 11sp line with the
        // Gregorian date + countdown, so it carries its own leading
        // " • " separator — the line reads "Mon, Dec 07 • 27 Jumada
        // II 1448H • …" and stays clean when this view is GONE.
        val text = " • " + formatHijri(ctx, hijri)
        // Only setText when the string changed, so a resume never
        // re-lays out the top bar for no reason.
        if (v.text.toString() != text) v.text = text
        if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
    }

    /** "١٤ جمادى الآخرة ١٤٤٧هـ" in Arabic, "14 Jumada II 1447H"
     * in English. The day/month/year NUMBERS always come from the
     * Aladhan response; only the month NAME comes from resources
     * (Arabic) or the short display form below (English). */
    private fun formatHijri(context: Context, hijri: PrayerTimes.HijriDate): String {
        val arabic = TvLocale.localeFor(TvLocale.getLanguage(context)).language == "ar"
        // v1.4.16 COMPACT CHIP: the English month is abbreviated for
        // DISPLAY only ("Jumada al-Akhirah" -> "Jumada II") so the
        // Hijri date fits the one shared 11sp line — the day / month /
        // year VALUES are untouched. Arabic names are already short
        // and stay full (from resources, as before).
        val month = if (arabic) monthName(context, hijri.month)
            else shortMonthName(hijri.month)
        return if (arabic) {
            context.getString(
                R.string.hijri_date_format,
                toEasternArabicDigits(hijri.day),
                month,
                toEasternArabicDigits(hijri.year)
            )
        } else {
            context.getString(
                R.string.hijri_date_format,
                hijri.day.toString(),
                month,
                hijri.year.toString()
            )
        }
    }

    /** Localized month name from the launcher's own string resources
     * (plain names, no diacritics) — NOT the API's raw month strings. */
    private fun monthName(context: Context, month: Int): String = context.getString(
        when (month) {
            1 -> R.string.hijri_month_1
            2 -> R.string.hijri_month_2
            3 -> R.string.hijri_month_3
            4 -> R.string.hijri_month_4
            5 -> R.string.hijri_month_5
            6 -> R.string.hijri_month_6
            7 -> R.string.hijri_month_7
            8 -> R.string.hijri_month_8
            9 -> R.string.hijri_month_9
            10 -> R.string.hijri_month_10
            11 -> R.string.hijri_month_11
            else -> R.string.hijri_month_12
        }
    )

    /** Short English month name, DISPLAY ONLY (v1.4.16 compact chip):
     * same month, abbreviated — "Rabi al-Awwal" -> "Rabi I",
     * "Jumada al-Akhirah" -> "Jumada II". The month VALUE is never
     * changed; only its rendered form is shorter. */
    private fun shortMonthName(month: Int): String = when (month) {
        1 -> "Muharram"
        2 -> "Safar"
        3 -> "Rabi I"
        4 -> "Rabi II"
        5 -> "Jumada I"
        6 -> "Jumada II"
        7 -> "Rajab"
        8 -> "Shaban"
        9 -> "Ramadan"
        10 -> "Shawwal"
        11 -> "Dhul-Qidah"
        else -> "Dhul-Hijjah"
    }

    /** Western digits -> Eastern Arabic digits (٠١٢٣٤٥٦٧٨٩). */
    private fun toEasternArabicDigits(value: Int): String =
        value.toString().map { c ->
            if (c in '0'..'9') ('\u0660' + (c - '0')) else c
        }.joinToString("")
}
