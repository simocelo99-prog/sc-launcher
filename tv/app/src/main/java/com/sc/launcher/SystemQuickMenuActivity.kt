package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.tv.TvInputManager
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * System quick menu (v1.4.23) — the launcher's own equivalent of
 * the Sharp TV's MENU quick menu (photo 200455_13_awgr.jpg).
 *
 * The user pressed MENU on the physical remote while watching TV
 * and showed us what appears: a right-side vertical list over the
 * picture — Picture Mode, Dolby Sound Mode, Sleep Timer (15 min),
 * Source, More — with the focused row as a wide bright-blue pill
 * jutting out to the left. He said "دي اللي انا عايزها" — this is
 * what he wants. The launcher CANNOT open Sharp's proprietary menu
 * (no intent exists for it — it lives in the maker's own TV app),
 * so this panel rebuilds the same menu inside the launcher, with
 * the same items, the same right-side layout and the same blue
 * focused pill.
 *
 * Items (all honest — nothing here fakes a state or an action):
 * - Picture Mode: opens the system picture/display settings
 *   ([PictureMode], v1.4.0) — the mode itself is picked there.
 * - Dolby Sound Mode: opens the system sound settings
 *   ([SystemSettings], ACTION_SOUND_SETTINGS) — the mode is picked
 *   there. There is no public API to read or set the sound mode.
 * - Sleep Timer: the launcher's own picker ([SleepTimer]) with the
 *   real current state on the row (Off / "23 min left", ticking).
 *   It still needs the device admin to turn the screen off — the
 *   NEEDS_ADMIN flow is exactly the v1.4.22 one, and the admin is
 *   currently OFF on this Sharp (no settings entry, activation
 *   intent fails, ADB is the only remaining route). The TV's own
 *   15-min timer in the photo works without an admin because it is
 *   built into the system; ours cannot borrow it.
 * - Source: the launcher's existing passthrough attempt — the
 *   passthrough inputs are listed and fired like the phone remote
 *   does ([LauncherServer.switchInput]); with no inputs / no
 *   handler it falls back to the TV's own source-picker OSD key
 *   (KEYCODE_TV_INPUT, same unproven fallback) and says so.
 * - More: All settings (top-level system Settings).
 *
 * Trigger: MENU in MainActivity when focus is NOT on an app tile
 * (top bar, sidebar, wallpaper area) — a tile focus still opens
 * the tile menu exactly as before. Also a sidebar entry ("System
 * menu"). Remote-only: Up/Down move, OK activates, Back closes.
 * Hidden in Kids Mode (MENU refuses there, and the sidebar entry
 * is gone with the rest).
 */
class SystemQuickMenuActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var panel: LinearLayout
    private lateinit var sleepValue: TextView

    /** How far the focused blue pill juts out left of the panel —
     *  the photo's pill is about one panel-width wider than the
     *  panel itself, so the extension equals the panel width. */
    private var pillExtensionPx = 0

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val metrics = resources.displayMetrics
        val panelWidth = (metrics.widthPixels * 0.42f).toInt()
        pillExtensionPx = panelWidth

        // Same backdrop as Quick Control: opaque base + wallpaper +
        // dim scrim, so the panel reads as translucent dark over a
        // dimmed home (the photo's panel floats over live video).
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
            setBackgroundColor(Color.argb(178, 2, 5, 16))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        })

        // Right-side panel, vertically centered — the photo's menu
        // sits at the right edge. LTR is pinned so the layout
        // (value left, label right) mirrors the photo in every
        // language; only the strings translate. clipChildren is off
        // so the focused pill can jut out left of the panel.
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = QcRows.px(this@SystemQuickMenuActivity, 28f)
                setColor(Color.argb(204, 10, 20, 40))
            }
            setPadding(
                QcRows.pxI(this@SystemQuickMenuActivity, 28f),
                QcRows.pxI(this@SystemQuickMenuActivity, 24f),
                QcRows.pxI(this@SystemQuickMenuActivity, 28f),
                QcRows.pxI(this@SystemQuickMenuActivity, 24f)
            )
            layoutParams = FrameLayout.LayoutParams(
                panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.RIGHT or Gravity.CENTER_VERTICAL
            ).apply { marginEnd = QcRows.pxI(this@SystemQuickMenuActivity, 48f) }
        }
        root.addView(panel)
        setContentView(root)

        var first: View? = null
        first = addRow(getString(R.string.qc_picture_mode_label)) {
            PictureMode.openPictureSettings(this)
        }
        addRow(getString(R.string.sysmenu_sound_mode)) {
            SystemSettings.openSettingsScreen(this, Settings.ACTION_SOUND_SETTINGS)
        }
        addSleepTimerRow()
        addRow(getString(R.string.sysmenu_source)) { openSource() }
        addRow(getString(R.string.sysmenu_more)) { openAllSettings() }

        panel.post { first?.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        RemoteBus.listener = this
        // Same pending-admin handling as Quick Control (v1.4.22):
        // a duration picked before the activation screen starts
        // now that the admin is on; a still-off admin gets the
        // explanation toast instead of silence.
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
            Toast.makeText(
                this,
                getString(R.string.sleep_timer_admin_not_enabled),
                Toast.LENGTH_LONG
            ).show()
        }
        SleepTimer.rearmIfNeeded(this)
        SleepTimer.bindCountdownValueRow(sleepValue)
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // ---------------- RemoteBus (phone remote) ----------------
    // Same pattern as QuickControlActivity: arrows go through the
    // shared synthetic-key path so they behave exactly like the
    // physical remote; OK clicks the focused row; Back closes.
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> {
                ToneSounds.play(this, ToneSounds.Action.SELECT)
                window.decorView.findFocus()?.performClick()
            }
            "back" -> {
                ToneSounds.play(this, ToneSounds.Action.BACK)
                onBackPressedDispatcher.onBackPressed()
            }
            // MENU toggles the menu closed (the physical remote's
            // MENU never reaches here — MainActivity owns it).
            "menu" -> finish()
            "tv_input" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_TV_INPUT)
            "home" -> finish()
        }
    }

    // v1.4.19: select/back blips for the physical remote (the
    // phone remote's OK/Back are covered in onRemoteKey above).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        ToneSounds.onDispatchKeyDown(this, event)
        return super.dispatchKeyEvent(event)
    }

    override fun onHomeRequested() {
        finish()
    }

    // ---------------- Rows ----------------

    /** Bright-blue pill for the focused row (the photo's highlight). */
    private fun focusedPill(): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = QcRows.px(this@SystemQuickMenuActivity, 999f)
            setColor(QcRows.BLUE)
        }

    /**
     * One menu row: value on the left (sleep timer only), label
     * right-aligned like the photo. Focused: blue pill jutting out
     * left of the panel + move blip. Unfocused: transparent.
     */
    private fun addRow(
        labelText: String,
        valueView: TextView? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                QcRows.pxI(this@SystemQuickMenuActivity, 60f)
            ).apply { bottomMargin = QcRows.pxI(this@SystemQuickMenuActivity, 6f) }
        }
        if (valueView != null) row.addView(valueView)
        row.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        row.addView(TextView(this).apply {
            text = labelText
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@SystemQuickMenuActivity, 26f)
            )
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
        })
        row.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
            val lp = v.layoutParams as LinearLayout.LayoutParams
            lp.marginStart = if (focused) -pillExtensionPx else 0
            v.layoutParams = lp
            v.background = if (focused) focusedPill() else null
            if (focused) ToneSounds.play(v.context, ToneSounds.Action.MOVE)
        }
        row.setOnClickListener { onClick() }
        panel.addView(row)
        return row
    }

    // ---------------- Sleep timer ----------------
    // Same picker as Quick Control (NeonMenu, same durations, same
    // NEEDS_ADMIN flow via PowerAdmin.openActivationOrFallback).
    // The row shows the real state (Off / "23 min left", ticking).

    private fun addSleepTimerRow() {
        sleepValue = TextView(this).apply {
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                QcRows.textPx(this@SystemQuickMenuActivity, 22f)
            )
            setTextColor(QcRows.SKY)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        addRow(
            getString(R.string.sleep_timer_title),
            valueView = sleepValue
        ) { showSleepTimerMenu() }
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

    // ---------------- Source ----------------
    // The launcher's existing passthrough attempt (same as the phone
    // remote's /api/inputs/switch): list the passthrough inputs,
    // let the user pick one, resolve the VIEW intent first and fire
    // it from this foreground activity. No inputs / no handler /
    // a failed fire falls back to the TV's own source-picker OSD key
    // (KEYCODE_TV_INPUT) with an honest toast — the synthetic key
    // may never open the picker (only the physical INPUT button's
    // key travels the system pipeline the firmware intercepts), so
    // the toast names the INPUT button as the sure way. Nothing here
    // claims a switch that did not happen.

    private fun openSource() {
        val inputs = passthroughInputs()
        if (inputs.isEmpty()) {
            openSourceOsdFallback()
            return
        }
        val entries = inputs.map { (id, label) ->
            NeonMenu.Entry(label) { firePassthroughInput(id, label) }
        }
        NeonMenu.show(this, getString(R.string.sysmenu_source), entries)
    }

    private fun passthroughInputs(): List<Pair<String, String>> {
        return try {
            val tim = getSystemService(Context.TV_INPUT_SERVICE) as TvInputManager
            tim.tvInputList
                .filter { it.isPassthroughInput }
                .map { info ->
                    val label = try {
                        info.loadLabel(this)?.toString()
                    } catch (e: Exception) {
                        null
                    } ?: info.id
                    info.id to label
                }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun firePassthroughInput(inputId: String, label: String) {
        val uri = android.media.tv.TvContract.buildChannelUriForPassthroughInput(inputId)
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            openSourceOsdFallback()
            return
        }
        try {
            startActivity(intent)
            Toast.makeText(
                this,
                getString(R.string.sysmenu_switching_to, label),
                Toast.LENGTH_SHORT
            ).show()
            finish()
        } catch (e: Exception) {
            openSourceOsdFallback()
        }
    }

    private fun openSourceOsdFallback() {
        if (RemoteBus.dispatch("tv_input")) {
            Toast.makeText(this, getString(R.string.sysmenu_source_osd), Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, getString(R.string.sysmenu_source_unavailable), Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- More ----------------

    /** All settings — top-level system Settings, resolve-checked. */
    private fun openAllSettings() {
        try {
            val intent = Intent(Settings.ACTION_SETTINGS)
            if (intent.resolveActivity(packageManager) == null) {
                Toast.makeText(this, getString(R.string.toast_open_settings_failed), Toast.LENGTH_LONG).show()
            } else {
                startActivity(intent)
            }
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.toast_open_settings_failed), Toast.LENGTH_LONG).show()
        }
    }
}
