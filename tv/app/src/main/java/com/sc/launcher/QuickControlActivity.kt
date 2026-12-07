package com.sc.launcher

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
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
 * Fully D-pad operable (focusable rows, gold Neon frame, ← → sliders).
 *
 * v1.4.20 REDESIGN (user-approved mock): compact centered card (~61%
 * of the screen width), opaque dark-navy body over a heavily dimmed
 * scrim, gold section labels, real sliders (QcSlider) and a real
 * Wi-Fi toggle (QcToggle). The old panel drew light menu-surface rows
 * over the live wallpaper, so text garbled against the photo — every
 * surface here is fully opaque (see QcRows.kt). NO character-block
 * bars (▮▯) anywhere in this panel anymore. Redesign only: every
 * control below is the same one buildPanel() had before, same
 * behaviour, same order.
 */
class QuickControlActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var panel: LinearLayout

    // Live refs into the rebuilt panel (buildPanel() re-creates them).
    private lateinit var wifiSub: TextView
    private lateinit var wifiState: TextView
    private lateinit var wifiToggle: QcToggle
    private lateinit var volumeSlider: QcSlider
    private lateinit var volumeValue: TextView
    private lateinit var muteChip: TextView
    private lateinit var brightnessSlider: QcSlider
    private lateinit var brightnessValue: TextView
    private lateinit var sleepValue: TextView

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

        // v1.4.20: opaque card over a heavily dimmed scrim. The root
        // keeps the wallpaper underneath, but the scrim (alpha 205/255)
        // dims it so far down that the card — itself fully opaque —
        // never shows the photo through any row.
        val metrics = resources.displayMetrics
        val cardWidth = (metrics.widthPixels * 0.61f).toInt()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#02040A"))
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
        root.addView(View(this).apply {
            setBackgroundColor(Color.argb(205, 2, 5, 16))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        })

        val scroll = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isVerticalScrollBarEnabled = false
            isFillViewport = true
        }
        // Centers the card vertically; minHeight = screen height so a
        // short panel still sits in the middle, and the ScrollView
        // scrolls if the panel ever grows taller than the screen.
        val centerWrap = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            minimumHeight = metrics.heightPixels
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = QcRows.cardBackground(this@QuickControlActivity)
            elevation = QcRows.px(this@QuickControlActivity, 24f)
            setPadding(
                QcRows.pxI(this@QuickControlActivity, 42f),
                QcRows.pxI(this@QuickControlActivity, 30f),
                QcRows.pxI(this@QuickControlActivity, 42f),
                QcRows.pxI(this@QuickControlActivity, 26f)
            )
            layoutParams = FrameLayout.LayoutParams(
                cardWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        centerWrap.addView(panel)
        scroll.addView(centerWrap)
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

        // ---- Header: gold bolt + title + original subtitle + Back pill ----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = QcRows.pxI(this@QuickControlActivity, 18f) }
        }
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(QcBolt(this))
        titleRow.addView(TextView(this).apply {
            text = getString(R.string.quick_control)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@QuickControlActivity, 40f)
            )
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = QcRows.pxI(this@QuickControlActivity, 16f) }
        })
        leftCol.addView(titleRow)
        leftCol.addView(TextView(this).apply {
            text = getString(R.string.quick_subtitle)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@QuickControlActivity, 19f)
            )
            setTextColor(QcRows.MUTED)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = QcRows.pxI(this@QuickControlActivity, 68f)
                topMargin = QcRows.pxI(this@QuickControlActivity, 6f)
            }
        })
        header.addView(leftCol)
        header.addView(TextView(this).apply {
            text = getString(R.string.qc_back_to_close)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@QuickControlActivity, 17f)
            )
            setTextColor(QcRows.LIGHT)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = QcRows.pillBackground(this@QuickControlActivity)
            setPadding(
                QcRows.pxI(this@QuickControlActivity, 16f),
                QcRows.pxI(this@QuickControlActivity, 8f),
                QcRows.pxI(this@QuickControlActivity, 16f),
                QcRows.pxI(this@QuickControlActivity, 8f)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = QcRows.pxI(this@QuickControlActivity, 8f) }
        })
        panel.addView(header)

        // ---- Wi-Fi ----
        panel.addView(QcRows.sectionLabel(this, getString(R.string.qc_section_connection)))
        val wifiRow = QcRows.row(this)
        wifiRow.addView(QcRows.icon(this, "📶"))
        wifiRow.addView(QcRows.label(this, getString(R.string.qc_wifi_label)))
        wifiSub = QcRows.sub(this, "")
        wifiRow.addView(wifiSub)
        wifiRow.addView(QcRows.spacer(this))
        wifiState = TextView(this).apply {
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@QuickControlActivity, 20f)
            )
            setTextColor(QcRows.SKY)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = QcRows.pxI(this@QuickControlActivity, 12f) }
        }
        wifiRow.addView(wifiState)
        wifiToggle = QcToggle(this)
        wifiRow.addView(wifiToggle)
        wifiRow.setOnClickListener { toggleWifi() }
        panel.addView(wifiRow)
        refreshWifiRow()
        addNavRow("⚙️", getString(R.string.quick_open_wifi_settings), null) {
            safeStart(Intent(Settings.ACTION_WIFI_SETTINGS))
        }

        // ---- Volume (AudioManager — works) ----
        panel.addView(QcRows.sectionLabel(this, getString(R.string.qc_section_sound)))
        val volumeRow = QcRows.sliderRow(this)
        volumeRow.addView(QcRows.icon(this, "🔊"))
        volumeRow.addView(QcRows.label(this, getString(R.string.qc_volume_label)))
        volumeSlider = QcSlider(this)
        volumeRow.addView(volumeSlider)
        volumeValue = QcRows.sliderValue(this, "")
        volumeRow.addView(volumeValue)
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
        refreshVolumeRow()
        val muteRow = QcRows.row(this)
        muteRow.addView(QcRows.icon(this, "🔇"))
        muteRow.addView(QcRows.label(this, getString(R.string.quick_mute)))
        muteRow.addView(QcRows.spacer(this))
        muteChip = QcRows.chip(this, "", false)
        muteRow.addView(muteChip)
        muteRow.setOnClickListener {
            adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
            refreshMuteChip()
        }
        panel.addView(muteRow)
        refreshMuteChip()

        // ---- Brightness (real value; control only if WRITE_SETTINGS granted) ----
        panel.addView(QcRows.sectionLabel(this, getString(R.string.qc_section_screen)))
        if (brightnessValue() < 0) {
            // Unreadable brightness: honest text row, no fake slider.
            val infoRow = QcRows.row(this)
            infoRow.isFocusable = false
            infoRow.isFocusableInTouchMode = false
            infoRow.addView(QcRows.icon(this, "☀️", gold = true))
            infoRow.addView(QcRows.label(this, getString(R.string.brightness_unavailable)))
            panel.addView(infoRow)
        } else {
            val brightnessRow = QcRows.sliderRow(this)
            brightnessRow.addView(QcRows.icon(this, "☀️", gold = true))
            brightnessRow.addView(QcRows.label(this, getString(R.string.qc_brightness_label)))
            brightnessSlider = QcSlider(this)
            brightnessRow.addView(brightnessSlider)
            brightnessValue = QcRows.sliderValue(this, "")
            brightnessRow.addView(brightnessValue)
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
                brightnessRow.setOnClickListener { requestBrightnessPermission() }
            }
            panel.addView(brightnessRow)
            refreshBrightnessRow()
        }
        if (!brightnessWritable()) {
            panel.addView(
                QcRows.hint(this, getString(R.string.quick_brightness_hint), italic = true)
            )
        }

        // ---- Screen settings shortcut ----
        // v1.4.9: ACTION_DISPLAY_SETTINGS has NO TvSettings
        // intent-filter (audited against the AOSP TvSettings manifest),
        // so the bare action shares the Accessibility dead-end bug —
        // route it through the shared fallback chain (explicit
        // Display components first, then top-level Settings).
        addNavRow("🖥️", getString(R.string.quick_open_display_settings), null) {
            SystemSettings.openSettingsScreen(this, Settings.ACTION_DISPLAY_SETTINGS)
        }

        // ---- Picture Mode (v1.4.0, PictureMode.kt) ----
        // Honest shortcut only: there is no public API to set the picture
        // mode, so this just opens the system picture/display settings
        // where the user picks the mode (Cinema / Sports / Standard /
        // Vivid, ...). It never sets or shows a mode itself.
        addNavRow(
            "🖼️",
            getString(R.string.qc_picture_mode_label),
            getString(R.string.qc_opens_system_settings)
        ) {
            PictureMode.openPictureSettings(this)
        }

        // ---- Quick actions ----
        panel.addView(QcRows.sectionLabel(this, getString(R.string.qc_section_quick_actions)))
        // ---- Quick-switch (v1.4.0, AppSwitcher) ----
        // Jump back to the previous app. The label names the real
        // target app when one is known ("Switch to Netflix"); with no
        // previous app it shows the plain label and the tap toasts
        // instead of faking a switch. buildPanel() rebuilds on every
        // onResume, so the label is always the current previous app.
        // (The "⇄" prefix from the string is dropped — the row has its
        // own icon.)
        addNavRow("⇄", switchLabel().removePrefix("⇄ ").trim(), null) {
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

        // ---- Keys hint ----
        panel.addView(TextView(this).apply {
            text = getString(R.string.qc_keys_hint)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@QuickControlActivity, 16f)
            )
            setTextColor(QcRows.FAINT)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = QcRows.pxI(this@QuickControlActivity, 16f) }
        })

        panel.post { findFirstFocusable(panel)?.requestFocus() }
    }

    /** First focusable view in the panel, recursing into nested layouts
     * (the Bluetooth section is a LinearLayout inside the panel). */
    private fun findFirstFocusable(root: ViewGroup): View? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child.isFocusable) return child
            if (child is ViewGroup) {
                findFirstFocusable(child)?.let { return it }
            }
        }
        return null
    }

    /**
     * A navigation row: icon + label (+ optional sub) + chevron.
     * Builds the row, wires the click, adds it to the panel.
     */
    private fun addNavRow(
        iconGlyph: String,
        labelText: String,
        subText: String?,
        onClick: () -> Unit
    ) {
        val row = QcRows.row(this)
        row.addView(QcRows.icon(this, iconGlyph))
        row.addView(QcRows.label(this, labelText))
        if (subText != null) row.addView(QcRows.sub(this, subText))
        row.addView(QcRows.spacer(this))
        row.addView(QcRows.chevron(this))
        row.setOnClickListener { onClick() }
        panel.addView(row)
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
        val startedMinutes = SleepTimer.startPendingIfPossible(this)
        if (startedMinutes != null) {
            Toast.makeText(
                this,
                getString(
                    R.string.sleep_timer_started,
                    getString(R.string.sleep_timer_minutes, startedMinutes)
                ),
                Toast.LENGTH_SHORT
            ).show()
        } else if (SleepTimer.hasPending()) {
            // v1.4.22: the activation screen was opened but the admin
            // is STILL off on resume — it silently finished (or the
            // user backed out without enabling) — so say so plainly
            // and point at the manual path instead of leaving the
            // user staring at a blank screen with no timer. The
            // choice stays pending: enabling the admin and coming
            // back still starts it.
            Toast.makeText(
                this,
                getString(R.string.sleep_timer_admin_not_enabled),
                Toast.LENGTH_LONG
            ).show()
        }
        // Re-arm the alarm for any persisted timer, so a countdown shown
        // here is always backed by a real scheduled alarm (e.g. after a
        // force-stop cleared it).
        SleepTimer.rearmIfNeeded(this)
        val row = QcRows.row(this)
        row.addView(QcRows.icon(this, "🌙"))
        row.addView(QcRows.label(this, getString(R.string.sleep_timer_title)))
        row.addView(QcRows.spacer(this))
        sleepValue = QcRows.value(this, "")
        row.addView(sleepValue)
        row.addView(QcRows.chevron(this))
        row.setOnClickListener { showSleepTimerMenu() }
        panel.addView(row)
        SleepTimer.bindCountdownValueRow(sleepValue)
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
                        // Same activation flow as Settings > Power (v1.3.8),
                        // via the shared helper (v1.4.22): it checks
                        // resolveActivity() first and falls back to
                        // Security settings when this TV has no
                        // activation screen. The picked duration is kept
                        // pending and starts automatically when this
                        // screen resumes with the admin enabled (see
                        // addSleepTimerRow above); if the admin is still
                        // off on resume, the user gets an explanation
                        // toast with the manual path instead of silence.
                        Toast.makeText(this, getString(R.string.sleep_timer_needs_admin), Toast.LENGTH_LONG).show()
                        if (!PowerAdmin.openActivationOrFallback(this)) {
                            Toast.makeText(this, getString(R.string.power_admin_failed), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                SleepTimer.refreshValueRow(sleepValue)
            }
        }
        entries += NeonMenu.Entry(getString(R.string.sleep_timer_cancel)) {
            if (SleepTimer.isActive(this)) {
                SleepTimer.cancel(this)
                Toast.makeText(this, getString(R.string.sleep_timer_cancelled), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.sleep_timer_already_off), Toast.LENGTH_SHORT).show()
            }
            SleepTimer.refreshValueRow(sleepValue)
        }
        NeonMenu.show(this, getString(R.string.sleep_timer_title), entries)
    }

    // ---- Wi-Fi ----

    private fun wifiManager(): WifiManager? =
        applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    /** Connected network name, or null when off / unknown. */
    private fun wifiSsidName(): String? {
        val wm = wifiManager() ?: return null
        if (!wm.isWifiEnabled) return null
        val ssid = try { wm.connectionInfo?.ssid } catch (e: Exception) { null }
        return ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }

    /** Refresh the Wi-Fi row's sub-label (network name), ON/OFF text and toggle. */
    private fun refreshWifiRow() {
        val wm = wifiManager()
        val enabled = wm?.isWifiEnabled == true
        wifiToggle.on = enabled
        wifiState.text = getString(
            if (enabled) R.string.qc_toggle_on else R.string.qc_toggle_off
        )
        wifiSub.text = when {
            wm == null -> getString(R.string.qc_wifi_unavailable)
            !enabled -> ""
            else -> wifiSsidName() ?: getString(R.string.qc_wifi_not_connected)
        }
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
        refreshWifiRow()
    }

    // ---- Volume ----

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun volumeLevels(): Pair<Int, Int> {
        val am = audioManager()
        return am.getStreamVolume(AudioManager.STREAM_MUSIC) to
            am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    }

    /** Slider fill + "16 / 100" value from the real stream volume. */
    private fun refreshVolumeRow() {
        val (cur, max) = volumeLevels()
        volumeSlider.fraction = if (max > 0) cur.toFloat() / max else 0f
        volumeValue.text = "$cur / $max"
    }

    private fun adjustVolume(direction: Int) {
        audioManager().adjustStreamVolume(
            AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI
        )
        refreshVolumeRow()
    }

    /** True when STREAM_MUSIC is muted (API 23+; below that, never muted). */
    private fun isMuted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        return try {
            audioManager().isStreamMute(AudioManager.STREAM_MUSIC)
        } catch (e: Exception) {
            false
        }
    }

    private fun refreshMuteChip() {
        val muted = isMuted()
        QcRows.styleChip(
            this, muteChip,
            getString(if (muted) R.string.qc_muted else R.string.qc_sound_on),
            muted
        )
    }

    // ---- Brightness ----

    private fun brightnessValue(): Int {
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (e: Exception) {
            -1
        }
    }

    /** Slider fill + "40%" value from the real brightness. */
    private fun refreshBrightnessRow() {
        val v = brightnessValue()
        if (v < 0) return
        val pct = (v * 100 / 255).coerceIn(0, 100)
        brightnessSlider.fraction = pct / 100f
        brightnessValue.text = "$pct%"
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
        refreshBrightnessRow()
    }

    /** Not writable yet: explain + open the grant screen (same flow as before). */
    private fun requestBrightnessPermission() {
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

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.toast_open_settings_failed), Toast.LENGTH_SHORT).show()
        }
    }
}
