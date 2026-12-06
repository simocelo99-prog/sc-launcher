package com.sc.launcher

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SC Screensaver — elegant idle screen (v1.4.0).
 *
 * Big clock + Gregorian date + Hijri date + REAL weather + next
 * prayer + countdown, over the user's current wallpaper. If the
 * current wallpaper is a built-in level (neon / cinematic / black /
 * light) it rotates through the four levels every 30 s; a custom
 * phone-sent wallpaper stays put. ANY remote keypress exits
 * immediately.
 *
 * NO fake data: the Hijri date comes from the cached Aladhan
 * response (HijriDateDisplay — same data as the home screen), the
 * weather from the cached Open-Meteo value (IdleScreenInfo — the
 * same cache the home card paints from), the next prayer from the
 * cached prayer times. A piece with no cached real data yet simply
 * stays hidden — clock + Gregorian date always show.
 *
 * Started only by MainActivity's idle timer, which runs only while
 * the launcher is in the foreground — so it never fights the
 * system's own screensaver while another app is in front.
 */
class ScreensaverActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var wallpaper: WallpaperView
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var rotateIndex = 0

    /** v1.4.0 ELEGANT IDLE SCREEN: Hijri date (reused home helper)
     * + weather / next-prayer block (IdleScreenInfo). */
    private val hijriDate = HijriDateDisplay()
    private val idleInfo = IdleScreenInfo()

    private val clockTick = object : Runnable {
        override fun run() {
            val now = Date()
            clockTime.text = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(now)
            clockDate.text = SimpleDateFormat("EEEE, MMMM dd", Locale.getDefault()).format(now)
            handler.postDelayed(this, 1000)
        }
    }

    private val rotateTick = object : Runnable {
        override fun run() {
            // Rotate built-in wallpapers only; custom wallpaper stays.
            if (prefs.wallpaperLevel != "custom") {
                val levels = listOf("neon", "cinematic", "black", "light")
                rotateIndex = (rotateIndex + 1) % levels.size
                wallpaper.level = levels[rotateIndex]
            }
            handler.postDelayed(this, 30_000)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        FocusHelper.accent = prefs.accentColor

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }
        wallpaper = WallpaperView(this).apply {
            level = prefs.wallpaperLevel
            accent = prefs.accentColor
            staticOnly = true // screensaver is calm: no twinkle animation
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(wallpaper)

        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val scale = prefs.fontScale()
        clockTime = TextView(this).apply {
            textSize = 110f * scale
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setShadowLayer(24f, 0f, 0f, prefs.accentColor)
        }
        clockDate = TextView(this).apply {
            textSize = 30f * scale
            setTextColor(Color.parseColor("#B8C4E0"))
            gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
        }
        // v1.4.0 ELEGANT IDLE SCREEN: Hijri date under the Gregorian
        // date. HijriDateDisplay owns the text + visibility (GONE
        // until a real Hijri date is cached); it sets 16sp in
        // start(), so the idle-screen size is applied after start()
        // below. Gold, to match the launcher's black x blue Neon x
        // gold identity.
        val hijriDateView = TextView(this).apply {
            textSize = 24f * scale
            setTextColor(Color.parseColor("#D8B45A"))
            gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
            visibility = View.GONE
        }
        // v1.4.0 ELEGANT IDLE SCREEN: real weather row (condition
        // icon + temperature, no city label — the cached temperature
        // is always Cairo's, so no place name is claimed). GONE
        // until a real cached value exists.
        val weatherIconView = TextView(this).apply {
            textSize = 44f * scale
            gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
        }
        val weatherTempView = TextView(this).apply {
            textSize = 44f * scale
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
            setPadding(16, 0, 0, 0)
        }
        val weatherRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 36, 0, 0)
            visibility = View.GONE
        }
        weatherRow.addView(weatherIconView)
        weatherRow.addView(weatherTempView)
        // v1.4.0 ELEGANT IDLE SCREEN: next-prayer block — small
        // "Next prayer" label, prayer name, big countdown. The whole
        // block stays GONE until today's real prayer times are
        // cached (see IdleScreenInfo).
        val prayerLabelView = TextView(this).apply {
            text = getString(R.string.prayer_next)
            textSize = 20f * scale
            setTextColor(Color.parseColor("#7C8AB0"))
            gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
        }
        val prayerNameView = TextView(this).apply {
            textSize = 34f * scale
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
        }
        val prayerCountdownView = TextView(this).apply {
            textSize = 54f * scale
            setTextColor(prefs.accentColor)
            gravity = Gravity.CENTER
            setShadowLayer(16f, 0f, 0f, prefs.accentColor)
        }
        val prayerBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 44, 0, 0)
            visibility = View.GONE
        }
        prayerBlock.addView(prayerLabelView)
        prayerBlock.addView(prayerNameView)
        prayerBlock.addView(prayerCountdownView)
        val hint = TextView(this).apply {
            text = getString(R.string.screensaver_exit_hint)
            textSize = 18f * scale
            setTextColor(Color.parseColor("#7C8AB0"))
            gravity = Gravity.CENTER
            setPadding(0, 64, 0, 0)
        }
        center.addView(clockTime)
        center.addView(clockDate)
        center.addView(hijriDateView)
        center.addView(weatherRow)
        center.addView(prayerBlock)
        center.addView(hint)
        root.addView(center)
        setContentView(root)

        rotateIndex = when (prefs.wallpaperLevel) {
            "cinematic" -> 1
            "black" -> 2
            "light" -> 3
            else -> 0
        }
        handler.post(clockTick)
        handler.postDelayed(rotateTick, 30_000)
        // v1.4.0 ELEGANT IDLE SCREEN: start the Hijri date + the
        // weather / next-prayer block. Both reuse the v1.3.8 cached
        // data only — no new API calls, nothing faked.
        hijriDate.start(this, hijriDateView)
        // HijriDateDisplay sets 16sp (home top-bar size); the idle
        // screen wants it bigger — it never re-sets the size after
        // start(), so overriding here is stable.
        hijriDateView.textSize = 24f * scale
        idleInfo.start(
            this, weatherRow, weatherIconView, weatherTempView,
            prayerBlock, prayerNameView, prayerCountdownView
        )
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): the screensaver dismisses on ANY key,
        // but it never registered a listener, so a phone-remote key
        // died in RemoteBus.dispatch while the screensaver was up.
        // Same pattern as MainActivity/KidsPinActivity.
        RemoteBus.listener = this
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // Any phone key dismisses the screensaver, exactly like any
    // physical key (see dispatchKeyEvent below). Home does the same.
    override fun onRemoteKey(key: String) {
        finish()
    }

    override fun onHomeRequested() {
        finish()
    }

    /** ANY keypress exits the screensaver. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            finish()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(clockTick)
        handler.removeCallbacks(rotateTick)
        hijriDate.stop() // v1.4.0: stop the Hijri date (incl. midnight refresh)
        idleInfo.stop() // v1.4.0: stop the weather / next-prayer tick
    }
}
