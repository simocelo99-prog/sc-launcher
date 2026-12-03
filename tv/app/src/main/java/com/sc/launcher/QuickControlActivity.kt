package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Quick Control Center — Wi-Fi, sound/volume, brightness, screen settings.
 *
 * HONEST-CONTROL RULE: only what the device actually allows is a live
 * control; everything else shows the real status and/or opens the matching
 * system settings screen instead of a fake control.
 *
 * - Wi-Fi: status is real (WifiManager). Toggling calls
 *   WifiManager.setWifiEnabled — on Android 10+ a regular app cannot
 *   toggle Wi-Fi, so if the state does not change we say so and open the
 *   system Wi-Fi settings instead of pretending the toggle worked.
 * - Volume: AudioManager STREAM_MUSIC — works on every TV; D-pad slider.
 * - Brightness: the current value is read live (Settings.System).
 *   Changing it needs WRITE_SETTINGS, which the user grants in system
 *   settings; until granted there is NO fake slider — only the real value
 *   + a shortcut to grant it / to system display settings.
 * - Screen settings: shortcut to the system display settings screen.
 *
 * Fully D-pad operable (focusable rows, glowing frame, ← → sliders).
 */
class QuickControlActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var panel: LinearLayout
    private lateinit var wifiRow: TextView
    private lateinit var volumeRow: TextView
    private lateinit var brightnessRow: TextView

    /**
     * Settings.System.canWrite() exists only from API 23 (Marshmallow).
     * Calling it on API 21/22 would crash with NoSuchMethodError, so it
     * is guarded here. On API 21/22 WRITE_SETTINGS is a declared
     * install-time permission, so writing is attempted directly and any
     * SecurityException is caught in setBrightness().
     */
    private fun brightnessWritable(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            Settings.System.canWrite(this)
        } else {
            true
        }
    }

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
            setBackgroundColor(android.graphics.Color.parseColor("#04081A"))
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
        buildPanel()
    }

    override fun onResume() {
        super.onResume()
        buildPanel() // refresh live values (e.g. after returning from system settings)
    }

    private fun buildPanel() {
        panel.removeAllViews()
        val scale = prefs.fontScale()
        panel.addView(TextView(this).apply {
            text = getString(R.string.quick_control)
            textSize = 32f * scale
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, 0, 0, 8)
        })
        panel.addView(TextView(this).apply {
            text = getString(R.string.quick_subtitle)
            textSize = 16f * scale
            setTextColor(android.graphics.Color.parseColor("#B8C4E0"))
            setPadding(0, 0, 0, 24)
        })

        // ---- Wi-Fi ----
        wifiRow = optionRow(wifiStatusText(), false) { toggleWifi() }
        optionRow(getString(R.string.quick_open_wifi_settings), false) {
            safeStart(Intent(Settings.ACTION_WIFI_SETTINGS))
        }

        // ---- Volume (AudioManager — works) ----
        volumeRow = TextView(this).apply {
            text = volumeText()
            textSize = 20f * scale
            setTextColor(android.graphics.Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        FocusHelper.attach(volumeRow, 12f)
        volumeRow.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    adjustVolume(AudioManager.ADJUST_LOWER); true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    adjustVolume(AudioManager.ADJUST_RAISE); true
                }
                else -> false
            }
        }
        panel.addView(volumeRow)
        optionRow(getString(R.string.quick_mute), false) {
            adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
        }

        // ---- Brightness (real value; control only if WRITE_SETTINGS granted) ----
        brightnessRow = TextView(this).apply {
            text = brightnessText()
            textSize = 20f * scale
            setTextColor(android.graphics.Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        FocusHelper.attach(brightnessRow, 12f)
        if (brightnessWritable()) {
            brightnessRow.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        setBrightness(brightnessValue() - 13); true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        setBrightness(brightnessValue() + 13); true
                    }
                    else -> false
                }
            }
        } else {
            brightnessRow.setOnClickListener {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    Toast.makeText(
                        this,
                        getString(R.string.toast_brightness_permission),
                        Toast.LENGTH_LONG
                    ).show()
                    safeStart(
                        Intent(
                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.toast_brightness_unavailable),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        panel.addView(brightnessRow)
        if (!brightnessWritable()) {
            panel.addView(TextView(this).apply {
                text = getString(R.string.quick_brightness_hint)
                textSize = 16f * scale
                setTextColor(android.graphics.Color.parseColor("#B8C4E0"))
                setPadding(0, 0, 0, 16)
            })
        }

        // ---- Screen settings shortcut ----
        optionRow(getString(R.string.quick_open_display_settings), false) {
            safeStart(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        }
        panel.post {
            for (i in 0 until panel.childCount) {
                val v = panel.getChildAt(i)
                if (v.isFocusable) { v.requestFocus(); break }
            }
        }
    }

    private fun optionRow(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        val row = TextView(this).apply {
            text = (if (selected) "✓  " else "") + label
            textSize = 20f * prefs.fontScale()
            setTextColor(android.graphics.Color.WHITE)
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        FocusHelper.attach(row, 12f)
        row.setOnClickListener { onClick() }
        panel.addView(row)
        return row
    }

    // ---- Wi-Fi ----

    private fun wifiManager(): WifiManager? =
        applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private fun wifiStatusText(): String {
        val wm = wifiManager() ?: return getString(R.string.wifi_unavailable)
        if (!wm.isWifiEnabled) return getString(R.string.wifi_off_try_on)
        val ssid = try { wm.connectionInfo?.ssid } catch (e: Exception) { null }
        val name = ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        return if (name != null) getString(R.string.wifi_on_named, name)
        else getString(R.string.wifi_on_connected)
    }

    @Suppress("DEPRECATION")
    private fun toggleWifi() {
        val wm = wifiManager() ?: return
        val target = !wm.isWifiEnabled
        try {
            wm.isWifiEnabled = target
        } catch (e: Exception) {
            // fall through to the state check below
        }
        // Android 10+ blocks apps from toggling Wi-Fi: verify the real state.
        if (wm.isWifiEnabled == target) {
            Toast.makeText(
                this,
                if (target) getString(R.string.toast_wifi_on) else getString(R.string.toast_wifi_off),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(
                this,
                getString(R.string.toast_wifi_blocked),
                Toast.LENGTH_LONG
            ).show()
            safeStart(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        wifiRow.text = wifiStatusText()
    }

    // ---- Volume ----

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun volumeText(): String {
        val am = audioManager()
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val filled = if (max > 0) (cur * 20 / max).coerceIn(0, 20) else 0
        val bars = "▮".repeat(filled) + "▯".repeat(20 - filled)
        return getString(R.string.volume_row, bars, cur, max)
    }

    private fun adjustVolume(direction: Int) {
        audioManager().adjustStreamVolume(
            AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI
        )
        volumeRow.text = volumeText()
    }

    // ---- Brightness ----

    private fun brightnessValue(): Int {
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (e: Exception) {
            -1
        }
    }

    private fun brightnessText(): String {
        val v = brightnessValue()
        if (v < 0) return getString(R.string.brightness_unavailable)
        val pct = (v * 100 / 255).coerceIn(0, 100)
        val filled = (pct / 5).coerceIn(0, 20)
        val bars = "▮".repeat(filled) + "▯".repeat(20 - filled)
        val control = if (brightnessWritable()) getString(R.string.brightness_change_hint)
        else getString(R.string.brightness_tap_hint)
        return getString(R.string.brightness_row, bars, pct, control)
    }

    private fun setBrightness(value: Int) {
        if (!brightnessWritable()) return
        val v = value.coerceIn(1, 255)
        try {
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, v)
        } catch (e: Exception) {
            // SecurityException on TVs that refuse the write: never crash.
            Toast.makeText(this, getString(R.string.toast_brightness_failed), Toast.LENGTH_SHORT).show()
        }
        brightnessRow.text = brightnessText()
    }

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.toast_open_settings_failed), Toast.LENGTH_SHORT).show()
        }
    }
}
