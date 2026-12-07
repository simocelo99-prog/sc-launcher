package com.sc.launcher

import android.Manifest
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
import androidx.activity.result.contract.ActivityResultContracts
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
class QuickControlActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var panel: LinearLayout
    private lateinit var wifiRow: TextView
    private lateinit var volumeRow: TextView
    private lateinit var brightnessRow: TextView

    // ---- Bluetooth quick-connect (v1.4.0) — HOOK ----
    // All Bluetooth logic lives in BluetoothQuickConnect.kt; this activity
    // only hosts its section, supplies the permission launcher, and drives
    // its start/stop lifecycle. No other Quick Control code is touched.
    private lateinit var bluetoothQuickConnect: BluetoothQuickConnect
    private lateinit var bluetoothSection: LinearLayout

    /** BLUETOOTH_CONNECT runtime permission (Android 12+, targetSdk 34). */
    private val bluetoothPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            bluetoothQuickConnect.onPermissionResult(granted)
        }
    private lateinit var sleepRow: TextView // sleep timer (v1.4.0)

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
        repo = AppRepository(this, prefs)
        // Bluetooth quick-connect (v1.4.0) — HOOK: created here so
        // buildPanel() below can host its section.
        bluetoothQuickConnect = BluetoothQuickConnect(
            activity = this,
            onRequestPermission = {
                // BLUETOOTH_CONNECT only exists as a runtime permission on
                // Android 12+; below that it is install-time and the
                // permission row never appears, so this never fires there.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
            },
            onOpenBluetoothSettings = { safeStart(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        )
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
        // PHONE REMOTE (v1.4.7): Quick Control never registered a
        // listener, so phone-remote keys died here — same pattern as
        // MainActivity/KidsPinActivity.
        RemoteBus.listener = this
        // Bluetooth quick-connect (v1.4.0) — HOOK: (re)bind the A2DP proxy
        // and receiver, then rebuild the panel so the list is fresh.
        bluetoothQuickConnect.start()
        buildPanel() // refresh live values (e.g. after returning from system settings)
    }

    override fun onPause() {
        // Bluetooth quick-connect (v1.4.0) — HOOK: unbind + unregister so
        // no stale state is kept while Quick Control is not on screen.
        bluetoothQuickConnect.stop()
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused row; arrows go through the shared
    // synthetic-key path (RemoteBus) so they behave exactly like the
    // physical remote — the panel ScrollView moves focus, and the
    // volume/brightness sliders step with left/right through the same
    // key handling. Back/Home leave Quick Control.
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> {
                // v1.4.19: select blip for the phone remote (the
                // physical remote's OK is covered in dispatchKeyEvent).
                ToneSounds.play(this, ToneSounds.Action.SELECT)
                window.decorView.findFocus()?.performClick()
            }
            "back" -> {
                // v1.4.19: back blip for the phone remote (the
                // physical remote's Back is covered in
                // dispatchKeyEvent — the phone path never goes there).
                ToneSounds.play(this, ToneSounds.Action.BACK)
                onBackPressedDispatcher.onBackPressed()
            }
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

    // v1.4.19: select/back blips for the physical remote (the
    // phone remote's OK/Back are covered in onRemoteKey above —
    // that path never goes through dispatchKeyEvent).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        ToneSounds.onDispatchKeyDown(this, event)
        return super.dispatchKeyEvent(event)
    }

    override fun onHomeRequested() {
        finish()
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
            // v1.4.10 (item 9): the row is a menu surface — bar fill
            // + dark text on a light pick. The header above sits on
            // the wallpaper and keeps its colors.
            setTextColor(Colors.menuTextColor(prefs.barColor))
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        Colors.attachMenuRow(volumeRow, prefs.barColor, 12f)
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
            // v1.4.10 (item 9): menu surface, as the volume row above.
            setTextColor(Colors.menuTextColor(prefs.barColor))
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        Colors.attachMenuRow(brightnessRow, prefs.barColor, 12f)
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
        // v1.4.9: ACTION_DISPLAY_SETTINGS has NO TvSettings
        // intent-filter (audited against the AOSP TvSettings manifest),
        // so the bare action shares the Accessibility dead-end bug —
        // route it through the shared fallback chain (explicit
        // Display components first, then top-level Settings).
        optionRow(getString(R.string.quick_open_display_settings), false) {
            SystemSettings.openSettingsScreen(this, Settings.ACTION_DISPLAY_SETTINGS)
        }

        // ---- Picture Mode (v1.4.0, PictureMode.kt) ----
        // Honest shortcut only: there is no public API to set the picture
        // mode, so this just opens the system picture/display settings
        // where the user picks the mode (Cinema / Sports / Standard /
        // Vivid, ...). It never sets or shows a mode itself.
        optionRow(getString(R.string.quick_picture_mode), false) {
            PictureMode.openPictureSettings(this)
        }

        // ---- Quick-switch (v1.4.0, AppSwitcher) ----
        // Last row: jump back to the previous app. Same optionRow as
        // every other row, so it is D-pad focusable with the Neon
        // frame. The label names the real target app when one is
        // known ("Switch to Netflix"); with no previous app it shows
        // the plain label and the tap toasts instead of faking a
        // switch. buildPanel() rebuilds on every onResume, so the
        // label is always the current previous app.
        optionRow(switchLabel(), false) {
            AppSwitcher.switchPrevious(this, repo, prefs)
        }

        // ---- Sleep timer (v1.4.0) — SLEEP TIMER HOOK: one call; all
        // timer logic lives in SleepTimer.kt, this only builds the row. ----
        addSleepTimerRow()

        // ---- Bluetooth quick-connect (v1.4.0) — HOOK ----
        // One small insertion: the whole section (paired audio devices,
        // real states, one-tap connect/disconnect) is built and refreshed
        // by BluetoothQuickConnect.render(); see that file.
        bluetoothSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        panel.addView(bluetoothSection)
        bluetoothQuickConnect.render(bluetoothSection)

        panel.post {
            for (i in 0 until panel.childCount) {
                val v = panel.getChildAt(i)
                if (v.isFocusable) { v.requestFocus(); break }
            }
        }
    }

    /** Quick-switch row label (v1.4.0): names the real target app
     * when one is known, plain label otherwise (never a fake name). */
    private fun switchLabel(): String {
        val label = AppSwitcher.previousLabel(this, repo, prefs)
        return if (label != null) getString(R.string.switch_previous_app_named, label)
        else getString(R.string.switch_previous_app)
    }

    // ---- Sleep timer (v1.4.0) — row + duration menu. All timer logic
    // (persist, alarm, fire, countdown text) lives in SleepTimer.kt. ----
    private fun addSleepTimerRow() {
        // If the user just enabled the device admin from the activation
        // screen we opened, the duration they picked starts now.
        SleepTimer.startPendingIfPossible(this)?.let { minutes ->
            Toast.makeText(
                this,
                getString(
                    R.string.sleep_timer_started,
                    getString(R.string.sleep_timer_minutes, minutes)
                ),
                Toast.LENGTH_SHORT
            ).show()
        }
        // Re-arm the alarm for any persisted timer, so a countdown shown
        // here is always backed by a real scheduled alarm (e.g. after a
        // force-stop cleared it).
        SleepTimer.rearmIfNeeded(this)
        sleepRow = TextView(this).apply {
            textSize = 20f * prefs.fontScale()
            // v1.4.10 (item 9): menu surface, as the volume row above.
            setTextColor(Colors.menuTextColor(prefs.barColor))
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        Colors.attachMenuRow(sleepRow, prefs.barColor, 12f)
        SleepTimer.bindCountdownRow(sleepRow)
        sleepRow.setOnClickListener { showSleepTimerMenu() }
        panel.addView(sleepRow)
    }

    private fun showSleepTimerMenu() {
        val entries = mutableListOf<NeonMenu.Entry>()
        for (minutes in SleepTimer.DURATIONS) {
            entries += NeonMenu.Entry(getString(R.string.sleep_timer_minutes, minutes)) {
                when (SleepTimer.requestStart(this, minutes)) {
                    SleepTimer.StartResult.STARTED -> Toast.makeText(
                        this,
                        getString(
                            R.string.sleep_timer_started,
                            getString(R.string.sleep_timer_minutes, minutes)
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                    SleepTimer.StartResult.NEEDS_ADMIN -> {
                        // Same activation flow as Settings > Power (v1.3.8):
                        // the system ACTION_ADD_DEVICE_ADMIN screen. The
                        // picked duration is kept pending and starts
                        // automatically when this screen resumes with the
                        // admin enabled (see addSleepTimerRow above).
                        Toast.makeText(this, getString(R.string.sleep_timer_needs_admin), Toast.LENGTH_LONG).show()
                        safeStart(PowerAdmin.enableIntent(this))
                    }
                }
                SleepTimer.refreshRow(sleepRow)
            }
        }
        entries += NeonMenu.Entry(getString(R.string.sleep_timer_cancel)) {
            if (SleepTimer.isActive(this)) {
                SleepTimer.cancel(this)
                Toast.makeText(this, getString(R.string.sleep_timer_cancelled), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.sleep_timer_already_off), Toast.LENGTH_SHORT).show()
            }
            SleepTimer.refreshRow(sleepRow)
        }
        NeonMenu.show(this, getString(R.string.sleep_timer_title), entries)
    }

    private fun optionRow(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        val row = TextView(this).apply {
            text = (if (selected) "✓  " else "") + label
            textSize = 20f * prefs.fontScale()
            // v1.4.10 (item 9): menu surface — bar fill + dark text
            // on a light pick (white when unset, exactly as before).
            setTextColor(Colors.menuTextColor(prefs.barColor))
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        Colors.attachMenuRow(row, prefs.barColor, 12f)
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
