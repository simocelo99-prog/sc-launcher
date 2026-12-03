package com.sc.launcher

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SC Screensaver — cinematic idle screen.
 *
 * Big clock + date over the user's current wallpaper. If the current
 * wallpaper is a built-in level (neon / cinematic / black) it rotates
 * through the three levels every 30 s; a custom phone-sent wallpaper
 * stays put. ANY remote keypress exits immediately.
 *
 * Started only by MainActivity's idle timer, which runs only while the
 * launcher is in the foreground — so it never fights the system's own
 * screensaver while another app is in front.
 */
class ScreensaverActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var wallpaper: WallpaperView
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var rotateIndex = 0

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
                val levels = listOf("neon", "cinematic", "black")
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
        }
        val hint = TextView(this).apply {
            text = getString(R.string.screensaver_exit_hint)
            textSize = 18f * scale
            setTextColor(Color.parseColor("#7C8AB0"))
            gravity = Gravity.CENTER
            setPadding(0, 48, 0, 0)
        }
        center.addView(clockTime)
        center.addView(clockDate)
        center.addView(hint)
        root.addView(center)
        setContentView(root)

        rotateIndex = when (prefs.wallpaperLevel) {
            "cinematic" -> 1
            "black" -> 2
            else -> 0
        }
        handler.post(clockTick)
        handler.postDelayed(rotateTick, 30_000)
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
    }
}
