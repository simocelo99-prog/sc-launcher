package com.sc.launcher

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Prayer Times panel (v1.3.8) — opened from the sidebar's "Prayer
 * Times" item. Shows today's Fajr / Sunrise / Dhuhr / Asr / Maghrib /
 * Isha / Midnight for Cairo (Aladhan API, method 5 — Egyptian General
 * Authority of Survey), with the NEXT upcoming prayer highlighted.
 *
 * Language follows the launcher's setting exactly like every other
 * screen: TvLocale.wrap() in attachBaseContext() makes getString()
 * return the Arabic labels (الفجر / الشروق / الظهر / العصر / المغرب /
 * العشاء / منتصف الليل) when Arabic is active and the English ones
 * otherwise — the names are string resources, never hard-coded.
 *
 * Loading states:
 * - Cached times for today: shown immediately, no network call.
 * - Stale/missing cache: the fetch runs on a background thread
 *   (PrayerTimes.load); a loading line is shown meanwhile. The home
 *   screen and the sidebar are never blocked on the fetch.
 * - Offline with a stale cache: the last cached day's real times are
 *   shown, with a "last saved" note — never invented times.
 * - Offline with no cache: a neutral "unavailable" state + a Try
 *   again row. Times are never guessed.
 *
 * Fully D-pad operable (focusable rows, glowing frame); Back closes
 * the panel and returns to home, like Quick Control.
 */
class PrayerTimesActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var panel: LinearLayout

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.performanceMode = prefs.performanceMode
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#04081A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val wallpaper = WallpaperView(this).apply {
            level = prefs.wallpaperLevel
            accent = prefs.accentColor
            staticOnly = prefs.performanceMode
        }
        root.addView(wallpaper)

        val scroll = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 48, 64, 48)
        }
        scroll.addView(panel)
        root.addView(scroll)
        setContentView(root)

        showLoading()
        PrayerTimes.load(this) { result ->
            if (isFinishing) return@load
            when (result) {
                is PrayerTimes.LoadResult.Ready -> showTimes(result.day, result.isStale)
                is PrayerTimes.LoadResult.Unavailable -> showUnavailable()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): same listener pattern as
        // MainActivity/KidsPinActivity — without it, phone-remote keys
        // died here while MainActivity was paused.
        RemoteBus.listener = this
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused row (Try again); arrows go through the
    // shared synthetic-key path (RemoteBus) so they behave exactly
    // like the physical remote — the panel ScrollView moves focus.
    // Back/Home close the panel.
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> window.decorView.findFocus()?.performClick()
            "back" -> onBackPressedDispatcher.onBackPressed()
            // Extended phone keys (v1.3.8, same mapping as MainActivity):
            // no-ops on this screen, routed the same way.
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "play_pause", "rewind", "fast_forward", "stop",
            "channel_up", "channel_down",
            "red", "green", "yellow", "blue",
            "menu", "guide", "info", "exit",
            "tv_input" -> {
                val code = RemoteBus.keyCodeFor(key)
                if (code != KeyEvent.KEYCODE_UNKNOWN) RemoteBus.dispatchSyntheticKey(this, code)
            }
        }
    }

    override fun onHomeRequested() {
        finish()
    }

    private fun showLoading() {
        panel.removeAllViews()
        panel.addView(header())
        panel.addView(TextView(this).apply {
            text = getString(R.string.prayer_loading)
            textSize = 20f * prefs.fontScale()
            setTextColor(Color.parseColor("#B8C4E0"))
            setPadding(0, 24, 0, 0)
        })
    }

    private fun showUnavailable() {
        panel.removeAllViews()
        panel.addView(header())
        panel.addView(TextView(this).apply {
            text = getString(R.string.prayer_unavailable)
            textSize = 20f * prefs.fontScale()
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 24)
        })
        // Try again: re-runs the load (fresh fetch attempt, cache
        // fallback included — see PrayerTimes.load).
        val retry = TextView(this).apply {
            text = getString(R.string.prayer_retry)
            textSize = 20f * prefs.fontScale()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        FocusHelper.attach(retry, 12f)
        retry.setOnClickListener {
            showLoading()
            PrayerTimes.load(this) { result ->
                if (isFinishing) return@load
                when (result) {
                    is PrayerTimes.LoadResult.Ready -> showTimes(result.day, result.isStale)
                    is PrayerTimes.LoadResult.Unavailable -> showUnavailable()
                }
            }
        }
        panel.addView(retry)
        panel.post { retry.requestFocus() }
    }

    private fun showTimes(day: PrayerTimes.Day, isStale: Boolean) {
        panel.removeAllViews()
        panel.addView(header())
        if (isStale) {
            panel.addView(TextView(this).apply {
                text = getString(R.string.prayer_last_saved)
                textSize = 16f * prefs.fontScale()
                setTextColor(Color.parseColor("#FFC107"))
                setPadding(0, 0, 0, 16)
            })
        }
        val (nextKey, nextIsTomorrow) = PrayerTimes.nextPrayer(day)
        val scale = prefs.fontScale()
        var firstFocusable: View? = null
        for (key in PrayerTimes.DISPLAY_KEYS) {
            val raw = day.time(key) ?: continue
            val isNext = key == nextKey
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(24, 18, 24, 18)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8 }
            }
            FocusHelper.attach(row, 12f)
            val nameColor = if (isNext) prefs.accentColor else Color.WHITE
            row.addView(TextView(this).apply {
                text = prayerName(key)
                textSize = 22f * scale
                setTextColor(nameColor)
                setTypeface(typeface, if (isNext) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (isNext) {
                row.addView(TextView(this).apply {
                    text = getString(
                        if (nextIsTomorrow) R.string.prayer_next_tomorrow
                        else R.string.prayer_next
                    )
                    textSize = 16f * scale
                    setTextColor(Color.parseColor("#FFC107"))
                    setPadding(0, 0, 24, 0)
                })
            }
            row.addView(TextView(this).apply {
                text = PrayerTimes.displayTime(raw)
                textSize = 22f * scale
                setTextColor(nameColor)
                setTypeface(typeface, if (isNext) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            })
            panel.addView(row)
            if (firstFocusable == null) firstFocusable = row
        }
        panel.post { firstFocusable?.requestFocus() }
    }

    /** Title + today's date, same date format as the home clock. */
    private fun header(): LinearLayout {
        val scale = prefs.fontScale()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = getString(R.string.prayer_times)
                textSize = 32f * scale
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, 8)
            })
            addView(TextView(context).apply {
                text = SimpleDateFormat("EEEE, MMMM dd", Locale.getDefault()).format(Date())
                textSize = 16f * scale
                setTextColor(Color.parseColor("#B8C4E0"))
                setPadding(0, 0, 0, 24)
            })
        }
    }

    /** Localized prayer name — string resources, so the language
     * follows the launcher's setting (TvLocale), never hard-coded. */
    private fun prayerName(key: String): String = getString(
        when (key) {
            "Fajr" -> R.string.prayer_fajr
            "Sunrise" -> R.string.prayer_sunrise
            "Dhuhr" -> R.string.prayer_dhuhr
            "Asr" -> R.string.prayer_asr
            "Maghrib" -> R.string.prayer_maghrib
            "Isha" -> R.string.prayer_isha
            "Midnight" -> R.string.prayer_midnight
            else -> R.string.prayer_fajr
        }
    )
}
