package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Settings — Neon design, fully remote-operable (D-pad + OK + Back).
 * Left menu, right detail panel. No touch-only or mouse-only element:
 * every row is focusable with the glowing frame, sliders step with
 * D-pad left/right, and every dialog is D-pad navigable.
 *
 * Sections: Wallpaper, Personalization, Manage Apps, Default apps,
 * Phone pairing, Weather city, Kids Mode, Performance Mode,
 * Device Info, Switch launcher (the way back to the stock launcher).
 */
class SettingsActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var panelContent: LinearLayout
    private lateinit var menuList: RecyclerView
    private var currentSection = "wallpaper"

    /**
     * v1.4.18 PIN GATE for lock changes (see MainActivity): the Manage
     * Apps menu routes lock/unlock through KidsPinActivity, which
     * verifies the parent PIN first and returns RESULT_OK only on
     * success.
     */
    private val lockPinLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) showSection("manage")
        }

    private fun requestLockChange(app: AppInfo, lock: Boolean) {
        lockPinLauncher.launch(
            Intent(this, KidsPinActivity::class.java)
                .putExtra("mode", if (lock) "lock_app" else "remove_lock")
                .putExtra("package", app.packageName)
                .putExtra("label", app.label)
        )
    }

    /** Menu sections, in order — Language first so it is easy to find.
     *  Built in onCreate (not a field initializer) because the labels
     *  come from resources, which need the wrapped base context. */
    private lateinit var sections: List<Pair<String, String>>

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Keep the user on the same section across recreate() — in
        // particular after a language switch from the Language section.
        outState.putString("section", currentSection)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)
        repo = AppRepository(this, prefs)
        // v1.4.19: preload the navigation-sound sample so a style
        // preview plays instantly on first tap.
        ToneSounds.ensure(this)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        sections = listOf(
            "language" to getString(R.string.language_button),
            "wallpaper" to getString(R.string.wallpaper),
            "personalization" to getString(R.string.settings_personalization),
            // v1.4.19 — Tone: navigation sounds on/off + style.
            "tone" to getString(R.string.tone_title),
            // v1.4.8 — Bar & menu colors: the dock strip + sidebar
            // panel (separate from the glow/accent and the themes).
            "colors" to getString(R.string.colors_title),
            "themes" to getString(R.string.settings_theme_store),
            "quick" to getString(R.string.quick_control),
            "screensaver" to getString(R.string.settings_screensaver),
            "manage" to getString(R.string.manage_apps),
            "defaults" to getString(R.string.settings_default_apps),
            "pairing" to getString(R.string.phone_pairing),
            "city" to getString(R.string.weather_city),
            // v1.4.0 — Adhan alert: sits next to the city (prayer times
            // are Cairo-based, like the weather card).
            "adhan" to getString(R.string.adhan_settings_title),
            "kids" to getString(R.string.settings_kids_mode),
            "performance" to getString(R.string.settings_performance_mode),
            "backup" to getString(R.string.backup_title),
            "deviceinfo" to getString(R.string.settings_device_info),
            // v1.4.0 — Storage cleaner (own cache clear + real per-app
            // sizes). Placed next to Device Info: both are about what
            // the device is really doing.
            "storage" to getString(R.string.settings_storage),
            "power" to getString(R.string.settings_power),
            // v1.4.7 — System settings: the TV's own Android Settings
            // app (picture, sound, network, ...). The launcher only
            // ever shows its OWN settings.
            "system" to getString(R.string.system_settings),
            "switch" to getString(R.string.settings_switch_launcher)
        )
        findViewById<WallpaperView>(R.id.wallpaper).apply {
            level = prefs.wallpaperLevel
            accent = prefs.accentColor
            staticOnly = prefs.performanceMode
        }
        panelContent = findViewById(R.id.panelContent)
        menuList = findViewById(R.id.menuList)
        menuList.layoutManager = LinearLayoutManager(this)
        menuList.adapter = MenuAdapter(sections, prefs.barColor) { key ->
            currentSection = key
            showSection(key)
        }
        currentSection = savedInstanceState?.getString("section")
            ?: intent.getStringExtra("section") ?: "wallpaper"
        // v1.4.11: the "updates" and "about" sections were removed
        // (they live in the sidebar now) — a stale saved-state or
        // intent key must not land on an empty panel.
        if (currentSection == "updates" || currentSection == "about") currentSection = "wallpaper"
        showSection(currentSection)
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): Settings never registered a listener,
        // so phone-remote keys died here — MainActivity is paused and
        // clears the listener when Settings comes up. Same pattern as
        // MainActivity/KidsPinActivity: set in onResume, cleared in
        // onPause only if still ours.
        RemoteBus.listener = this
        showSection(currentSection)
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // v1.4.15 MENU: Settings has no app tile of its own, so MENU
    // used to die silently here — no onKeyDown override, and
    // PhoneWindow swallows the key (same silent swallow MainActivity
    // fixed in v1.4.8 by intercepting in dispatchKeyEvent). Intercept
    // it here the same way, for BOTH remotes: the physical remote
    // arrives via the framework, the phone remote via
    // dispatchSyntheticKey (see onRemoteKey below) — both funnel
    // through this method. There is no per-row menu in Settings, so
    // hand the key back to home: set the one-shot flag and finish —
    // MainActivity opens the first dock tile's REAL options menu on
    // resume (see MainActivity.pendingFirstTileMenu). Kids Mode:
    // MENU is consumed without setting the flag (no tile management
    // there). System settings / other apps are NOT attempted — MENU
    // cannot reach another app on Android TV 11 (see
    // MainActivity.openFocusedTileOptions KDoc).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // v1.4.19: select/back blips for the physical remote (the
        // phone remote's OK/Back are covered in onRemoteKey below —
        // that path never goes through dispatchKeyEvent).
        ToneSounds.onDispatchKeyDown(this, event)
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (!prefs.kidsMode) {
                MainActivity.pendingFirstTileMenu = true
                finish()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused row; arrows go through the shared
    // synthetic-key path (RemoteBus) so they behave exactly like the
    // physical remote — the menu list and the panel ScrollView move
    // focus themselves, and the moveFocus fallback covers the rows
    // nothing consumed the key on. Back leaves Settings; Home does too.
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
            // no-ops on this screen, but routed the same way so a key
            // never silently dies here while the screen is foreground.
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
        // Home from a sub-screen: leave it — home (MainActivity) is
        // underneath in the back stack.
        finish()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        // v1.2: return from the "Install unknown apps" system settings —
        // UpdateDialog re-checks the permission and starts the install.
        if (UpdateDialog.onActivityResult(this, requestCode)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    // ---------------- Panel builders ----------------

    /**
     * v1.4.10 (item 9): the Settings panel is a menu surface — it
     * takes the chosen bar color (or keeps card_bg when unset).
     * Runs at the top of showSection(), so picking a color in the
     * Colors section recolors the panel at once, and onResume
     * re-applies it after returning from a sub-screen.
     */
    private fun applyPanelBarColor() {
        val panel = findViewById<View>(R.id.panel)
        val bar = Colors.menuSurfaceBackground(this, prefs.barColor, 24f)
        if (bar != null) panel.background = bar
        else panel.setBackgroundResource(R.drawable.card_bg)
    }

    private fun showSection(key: String) {
        panelContent.removeAllViews()
        applyPanelBarColor()
        // v1.4.10 (item 9): the left menu is a menu surface too — its
        // rows take the bar color live when the user picks one in the
        // Colors section (the adapter is built once in onCreate).
        (menuList.adapter as? MenuAdapter)?.updateBarColor(prefs.barColor)
        when (key) {
            "language" -> showLanguage()
            "wallpaper" -> showWallpaper()
            "personalization" -> showPersonalization()
            // v1.4.19 — Tone (navigation sounds).
            "tone" -> showTone()
            "colors" -> showColors()
            "themes" -> showThemes()
            "quick" -> showQuickControlEntry()
            "screensaver" -> showScreensaver()
            "manage" -> showManageApps()
            "defaults" -> showDefaults()
            "pairing" -> showPairing()
            "city" -> showCity()
            // v1.4.0 — Adhan alert hook.
            "adhan" -> showAdhan()
            "kids" -> showKids()
            "performance" -> showPerformance()
            "deviceinfo" -> showDeviceInfoEntry()
            // v1.4.0 — Storage cleaner hook: a single entry row that
            // opens StorageCleanerActivity (same pattern as Device Info).
            "storage" -> showStorageEntry()
            "power" -> showPower()
            "backup" -> showBackup()
            // v1.4.7 — System settings entry (see showSystemSettings).
            "system" -> showSystemSettings()
            "switch" -> showSwitchLauncher()
        }
        // Default focus: first focusable row in the panel.
        panelContent.post {
            for (i in 0 until panelContent.childCount) {
                val v = panelContent.getChildAt(i)
                if (v.isFocusable) { v.requestFocus(); break }
            }
        }
    }

    /** Scale a base text size by the user's font-size setting. */
    private fun fs(base: Float) = base * prefs.fontScale()

    // v1.4.10 (item 9): titles and notes sit ON the panel, so when
    // the panel takes the bar color their text flips to dark on a
    // light pick (Colors.menuTextColor / menuMutedTextColor). The
    // helpers return the exact v1.4.9 colors when unset, so the
    // default look is unchanged.
    private fun title(text: String) {
        panelContent.addView(TextView(this).apply {
            this.text = text
            textSize = fs(26f)
            setTextColor(Colors.menuTextColor(prefs.barColor))
            setPadding(0, 0, 0, 20)
        })
    }

    private fun note(text: String) {
        panelContent.addView(TextView(this).apply {
            this.text = text
            textSize = fs(16f)
            setTextColor(Colors.menuMutedTextColor(prefs.barColor))
            setPadding(0, 0, 0, 16)
        })
    }

    /**
     * A focusable option row with the Neon focus frame.
     * v1.4.10 (item 9): the row is a menu surface — its fill is the
     * bar color ([Colors.attachMenuRow] mirrors FocusHelper.attach
     * but keeps the bar color as the base fill instead of snapping
     * back to dark navy) and its text flips to dark on a light pick.
     */
    private fun optionRow(label: String, selected: Boolean = false, onClick: () -> Unit): TextView {
        val row = TextView(this).apply {
            text = (if (selected) "✓  " else "     ") + label
            textSize = fs(20f)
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
        panelContent.addView(row)
        return row
    }

    /** Language (Phase 2): System default / العربية / English. Picking
     *  one applies immediately — TvLocale.applyLanguage + recreate() —
     *  so this screen itself re-renders in the new language. */
    private fun showLanguage() {
        title(getString(R.string.language_title))
        optionRow(getString(R.string.language_row, languageLabel(prefs.language)), false) {
            val entries = TvLocale.LANGUAGE_CODES.map { code ->
                NeonMenu.Entry((if (prefs.language == code) "✓  " else "") + languageLabel(code)) {
                    TvLocale.applyLanguage(this, code)
                    recreate()
                }
            }
            NeonMenu.show(this, getString(R.string.language_title), entries)
        }
    }

    private fun languageLabel(code: String): String = getString(
        when (code) {
            TvLocale.ARABIC -> R.string.language_arabic
            TvLocale.ENGLISH -> R.string.language_english
            else -> R.string.language_system
        }
    )

    private fun showWallpaper() {
        title(getString(R.string.wallpaper))
        note(getString(R.string.wallpaper_note))
        for ((level, labelRes) in listOf(
            "neon" to R.string.wallpaper_neon,
            "cinematic" to R.string.wallpaper_cinematic,
            "black" to R.string.wallpaper_black_lightest,
            "light" to R.string.wallpaper_light
        )) {
            optionRow(getString(labelRes), prefs.wallpaperLevel == level) {
                prefs.wallpaperLevel = level
                findViewById<WallpaperView>(R.id.wallpaper).level = level
                showSection("wallpaper")
            }
        }
        if (prefs.wallpaperLevel == "custom") {
            optionRow(getString(R.string.wallpaper_custom_option), true) { }
        } else {
            note(getString(R.string.wallpaper_custom_note))
        }
    }

    private fun showPersonalization() {
        title(getString(R.string.settings_personalization))
        // (a) Glow colour — names ONLY (v1.4.10, item 11): the hex
        // stays in the data (Prefs.accentColor), never in the label.
        // The original 6 glows plus the 12 modern colors (same set
        // as the Bar & menu colors palette — Crimson #DC143C first
        // among them). The Themes picker does NOT gain new themes:
        // a theme drives glow + background + icon shape together.
        note(getString(R.string.glow_title))
        val swatches = listOf(
            "#1E90FF" to R.string.glow_neon_blue, "#00D4FF" to R.string.glow_cyan,
            "#8B5CF6" to R.string.glow_purple, "#EC4899" to R.string.glow_pink,
            "#22C55E" to R.string.glow_green, "#D4AF37" to R.string.glow_gold
        ) + Colors.MODERN_GLOWS.map { it.hex to it.nameRes }
        for ((hex, nameRes) in swatches) {
            val selected = "#%06X".format(0xFFFFFF and prefs.accentColor) == hex
            optionRow(getString(nameRes), selected) {
                prefs.accentColor = Color.parseColor(hex)
                FocusHelper.accent = prefs.accentColor
                showSection("personalization")
            }
        }
        // (b) Icon size.
        note(getString(R.string.icon_size_title))
        for ((size, labelRes) in listOf(
            "small" to R.string.icon_small,
            "medium" to R.string.icon_medium,
            "large" to R.string.icon_large
        )) {
            optionRow(getString(labelRes), prefs.iconSize == size) {
                prefs.iconSize = size
                showSection("personalization")
            }
        }
        // (b2) Icon shape — kept in sync with the Theme Store.
        note(getString(R.string.icon_shape_title))
        for ((shape, labelRes) in listOf(
            "rounded" to R.string.icon_rounded,
            "square" to R.string.icon_square,
            "circle" to R.string.icon_circle
        )) {
            optionRow(getString(labelRes), prefs.iconShape == shape) {
                prefs.iconShape = shape
                FocusHelper.iconShape = shape
                showSection("personalization")
            }
        }
        // (b3) Icon style — Neon glow (default) or Flat. Applies live:
        // FocusHelper reads iconStyle on every focus change.
        note(getString(R.string.icon_style_title))
        for ((style, labelRes) in listOf(
            "neon" to R.string.icon_style_neon,
            "flat" to R.string.icon_style_flat
        )) {
            optionRow(getString(labelRes), prefs.iconStyle == style) {
                prefs.iconStyle = style
                FocusHelper.iconStyle = style
                showSection("personalization")
            }
        }
        // (b4) Font size — applies to launcher UI text, live.
        note(getString(R.string.font_size_title))
        for ((size, labelRes) in listOf(
            "small" to R.string.font_small,
            "medium" to R.string.font_medium,
            "large" to R.string.font_large
        )) {
            optionRow(getString(labelRes), prefs.fontSize == size) {
                prefs.fontSize = size
                showSection("personalization")
            }
        }
        // (c) Section order — VESTIGIAL since v1.1: the home screen is a
        // single all-apps dock, so there is nothing to reorder. The
        // stored value is kept for the phone protocol / backup only, and
        // the reorder UI is deliberately gone (it would change nothing).
        note(getString(R.string.section_order_vestigial))
        // (d) Clock shape.
        note(getString(R.string.clock_title))
        for ((style, labelRes) in listOf(
            "digital" to R.string.clock_digital,
            "analog" to R.string.clock_analog
        )) {
            optionRow(getString(labelRes), prefs.clockStyle == style) {
                prefs.clockStyle = style
                showSection("personalization")
            }
        }
        // (e) Background = wallpaper level.
        note(getString(R.string.background_title))
        for ((level, labelRes) in listOf(
            "neon" to R.string.wallpaper_neon,
            "cinematic" to R.string.background_cinematic,
            "black" to R.string.wallpaper_black,
            "light" to R.string.wallpaper_light,
            "custom" to R.string.wallpaper_custom_option
        )) {
            optionRow(getString(labelRes), prefs.wallpaperLevel == level) {
                if (level != "custom") prefs.wallpaperLevel = level
                showSection("personalization")
            }
        }
        // (f) Menu transparency — D-pad left/right slider row.
        note(getString(R.string.transparency_note, prefs.menuTransparency))
        val slider = TextView(this).apply {
            text = transparencyBar(prefs.menuTransparency)
            textSize = 22f
            setTextColor(Colors.menuTextColor(prefs.barColor))
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        Colors.attachMenuRow(slider, prefs.barColor, 12f)
        slider.setOnKeyListener { _, keyCode, _ ->
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    prefs.menuTransparency = prefs.menuTransparency - 5
                    slider.text = transparencyBar(prefs.menuTransparency)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    prefs.menuTransparency = prefs.menuTransparency + 5
                    slider.text = transparencyBar(prefs.menuTransparency)
                    true
                }
                else -> false
            }
        }
        panelContent.addView(slider)
    }

    // ---------------- Tone — navigation sounds (v1.4.19) ----------------

    /**
     * Its own section, as requested: one on/off toggle plus the
     * NAMED styles (names only — the WAV lives in res/raw, never in
     * the label, same rule as the color names). Picking a style plays
     * a preview of that style's move + select sounds right there,
     * even when sounds are off (the user tapped the style to hear
     * it). Turning sounds ON previews the current style too; turning
     * them OFF plays nothing — off means silent.
     */
    private fun showTone() {
        title(getString(R.string.tone_title))
        note(getString(R.string.tone_note))
        val state = if (prefs.toneEnabled) getString(R.string.on) else getString(R.string.off)
        optionRow(getString(R.string.tone_row, state), prefs.toneEnabled) {
            prefs.toneEnabled = !prefs.toneEnabled
            if (prefs.toneEnabled) ToneSounds.preview(this, prefs.toneStyle)
            showSection("tone")
        }
        note(getString(R.string.tone_style_title))
        for ((style, labelRes) in listOf(
            "soft" to R.string.tone_style_soft,
            "classic" to R.string.tone_style_classic,
            "pop" to R.string.tone_style_pop
        )) {
            optionRow(getString(labelRes), prefs.toneStyle == style) {
                prefs.toneStyle = style
                ToneSounds.preview(this, style)
                showSection("tone")
            }
        }
    }

    // ---------------- Bar & menu colors (v1.4.8) ----------------

    /** Bar & menu surface colors: the dock strip + sidebar panel.
     *  Separate from the glow/accent (Personalization) and from the
     *  themes (Theme Store) — this recolors surfaces only, never the
     *  accent. The Default row restores the exact v1.4.7 look; the
     *  Dark Navy swatch is the same color as the dock today. Applies
     *  live on home: MainActivity re-applies in
     *  applyPersonalization() on resume. */
    private fun showColors() {
        title(getString(R.string.colors_title))
        note(getString(R.string.colors_note))
        optionRow(getString(R.string.colors_default), prefs.barColor == Colors.DEFAULT) {
            prefs.barColor = Colors.DEFAULT
            showSection("colors")
        }
        for (swatch in Colors.PALETTE) {
            val color = Color.parseColor(swatch.hex)
            val selected = prefs.barColor == color
            // v1.4.10 (item 11): name only — the hex stays in the
            // data (Prefs.barColor), never in the label.
            optionRow(getString(swatch.nameRes), selected) {
                prefs.barColor = color
                showSection("colors")
            }
        }
    }

    private fun transparencyBar(pct: Int): String {
        val filled = (pct / 5).coerceIn(0, 20)
        return "▮".repeat(filled) + "▯".repeat(20 - filled) + "  $pct%"
    }

    private fun showManageApps() {
        title(getString(R.string.manage_apps))
        note(getString(R.string.manage_note))
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@SettingsActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        panelContent.addView(list)
        val all = repo.loadAll()
        list.adapter = ManageAdapter(all, prefs, onPick = { app ->
            val entries = mutableListOf<NeonMenu.Entry>()
            if (app.hidden) {
                entries += NeonMenu.Entry(getString(R.string.menu_unhide_app)) {
                    prefs.setHidden(app.packageName, false); showSection("manage")
                }
            } else {
                entries += NeonMenu.Entry(getString(R.string.menu_hide_app)) {
                    prefs.setHidden(app.packageName, true); showSection("manage")
                }
            }
            if (prefs.isFavorite(app.packageName)) {
                entries += NeonMenu.Entry(getString(R.string.menu_remove_favorite)) {
                    prefs.setFavorite(app.packageName, false); showSection("manage")
                }
            } else {
                entries += NeonMenu.Entry(getString(R.string.menu_add_favorite)) {
                    prefs.setFavorite(app.packageName, true); showSection("manage")
                }
            }
            if (prefs.isLocked(app.packageName)) {
                entries += NeonMenu.Entry(getString(R.string.menu_unlock_app)) {
                    requestLockChange(app, false)
                }
            } else {
                entries += NeonMenu.Entry(getString(R.string.menu_lock_app)) {
                    requestLockChange(app, true)
                }
            }
            entries += NeonMenu.Entry(getString(R.string.menu_move_up_order)) {
                moveApp(app.packageName, -1); showSection("manage")
            }
            entries += NeonMenu.Entry(getString(R.string.menu_move_down_order)) {
                moveApp(app.packageName, 1); showSection("manage")
            }
            entries += NeonMenu.Entry(getString(R.string.menu_uninstall)) { repo.requestUninstall(app.packageName) }
            NeonMenu.show(this, app.label, entries)
        })
    }

    private fun moveApp(pkg: String, delta: Int) {
        val order = repo.loadAll().map { it.packageName }.toMutableList()
        val idx = order.indexOf(pkg)
        val target = idx + delta
        if (idx < 0 || target !in order.indices) return
        order.add(target, order.removeAt(idx))
        prefs.appOrder = order
    }


    // ---------------- Theme Store (local gallery only) ----------------

    private fun showThemes() {
        title(getString(R.string.settings_theme_store))
        note(getString(R.string.themes_note))
        for (theme in Themes.BUILTIN) {
            // Resolve via byId() so a pre-v1.4.2 stored id
            // ("neon-blue" etc.) still highlights its theme.
            val selected = Themes.byId(prefs.themeId)?.id == theme.id
            // v1.4.10 (item 11): name only for the color — the old
            // format printed the glow hex ("glow #22B8FF"). The
            // background and icon shape are kept (they are part of
            // what a theme is); the 8 themes themselves are unchanged.
            val backgroundLabel = getString(
                when (theme.background) {
                    "cinematic" -> R.string.background_cinematic
                    "black" -> R.string.wallpaper_black
                    "light" -> R.string.wallpaper_light
                    else -> R.string.wallpaper_neon
                }
            )
            val shapeLabel = getString(
                when (theme.iconShape) {
                    "square" -> R.string.icon_square
                    "circle" -> R.string.icon_circle
                    else -> R.string.icon_rounded
                }
            )
            optionRow(
                getString(R.string.theme_row_v1410, theme.name, backgroundLabel, shapeLabel),
                selected
            ) {
                Themes.apply(prefs, theme.id)
                FocusHelper.accent = prefs.accentColor
                FocusHelper.iconShape = prefs.iconShape
                findViewById<WallpaperView>(R.id.wallpaper).level = prefs.wallpaperLevel
                Toast.makeText(this, getString(R.string.toast_theme_applied, theme.name), Toast.LENGTH_SHORT).show()
                showSection("themes")
            }
        }
        // The user's own wallpaper received from the phone.
        val customExists = java.io.File(filesDir, "wallpaper_custom.jpg").exists()
        if (customExists) {
            optionRow(getString(R.string.wallpaper_custom_option), prefs.wallpaperLevel == "custom") {
                prefs.wallpaperLevel = "custom"
                findViewById<WallpaperView>(R.id.wallpaper).level = "custom"
                showSection("themes")
            }
        } else {
            note(getString(R.string.themes_no_custom_note))
        }
    }

    // ---------------- Quick Control entry ----------------

    private fun showQuickControlEntry() {
        title(getString(R.string.quick_control))
        note(getString(R.string.quick_entry_note))
        optionRow(getString(R.string.quick_open_center), false) {
            startActivity(Intent(this, QuickControlActivity::class.java))
        }
    }

    // ---------------- Screensaver ----------------

    private fun showScreensaver() {
        title(getString(R.string.settings_screensaver))
        note(getString(R.string.screensaver_note))
        val options = listOf(
            0 to R.string.screensaver_off,
            1 to R.string.screensaver_after_1_minute,
            2 to R.string.screensaver_after_2_minutes,
            5 to R.string.screensaver_after_5_minutes,
            10 to R.string.screensaver_after_10_minutes,
            15 to R.string.screensaver_after_15_minutes
        )
        for ((minutes, labelRes) in options) {
            optionRow(getString(labelRes), prefs.screensaverTimeoutMin == minutes) {
                prefs.screensaverTimeoutMin = minutes
                Toast.makeText(
                    this,
                    if (minutes == 0) getString(R.string.toast_screensaver_off)
                    else getString(R.string.toast_screensaver_on, getString(labelRes)),
                    Toast.LENGTH_SHORT
                ).show()
                showSection("screensaver")
            }
        }
        optionRow(getString(R.string.screensaver_preview), false) {
            startActivity(Intent(this, ScreensaverActivity::class.java))
        }
    }

    // ---------------- Backup & restore ----------------

    private fun showBackup() {
        title(getString(R.string.backup_title))
        note(getString(R.string.backup_note))
        val file = BackupManager.exportFile(this)
        optionRow(getString(R.string.backup_export_row), false) {
            val written = BackupManager.exportToFile(this, prefs)
            if (written != null) {
                Toast.makeText(this, getString(R.string.toast_backup_saved, written.absolutePath), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.toast_backup_write_failed), Toast.LENGTH_LONG).show()
            }
            showSection("backup")
        }
        note(getString(R.string.backup_file_note, file.absolutePath, getString(if (file.exists()) R.string.backup_file_exists else R.string.backup_file_missing)))
        optionRow(getString(R.string.backup_import_row), false) {
            if (!file.exists()) {
                Toast.makeText(this, getString(R.string.toast_backup_not_found), Toast.LENGTH_LONG).show()
                return@optionRow
            }
            if (BackupManager.importFromFile(this, prefs)) {
                FocusHelper.accent = prefs.accentColor
                FocusHelper.iconShape = prefs.iconShape
                FocusHelper.iconStyle = prefs.iconStyle
                FocusHelper.performanceMode = prefs.performanceMode
                Toast.makeText(this, getString(R.string.toast_backup_restored), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.toast_backup_corrupt), Toast.LENGTH_LONG).show()
            }
            showSection("backup")
        }
    }

    private fun showDefaults() {
        title(getString(R.string.settings_default_apps))
        note(getString(R.string.defaults_tv_note))
        // v1.4.10 (item 1): the IPTV picker lists EVERY video-capable
        // app — all launcher apps UNION every ACTION_VIEW video/*
        // handler — not just the hardcoded isIptvApp() list, which
        // only ever showed PLAYSTOP while real players (NOVA,
        // LiveTV, MBC Shahid, Yango Play, …) were installed. The
        // current default is marked ✓. The stored default is what
        // the sidebar IPTV item opens (MainActivity.openIptv reads
        // prefs.defaultIptv first) and what AppRepository.launchIptv
        // uses — both already respect it, so no call-site fix was
        // needed; only the picker was too narrow.
        val iptvLabel = prefs.defaultIptv?.let { pkg ->
            repo.loadAll().firstOrNull { it.packageName == pkg }?.label ?: pkg
        } ?: getString(R.string.defaults_not_set)
        optionRow(getString(R.string.defaults_iptv_row, iptvLabel), false) {
            val candidates = repo.loadVideoCapableApps()
            val entries = candidates.map { app ->
                NeonMenu.Entry((if (prefs.defaultIptv == app.packageName) "✓  " else "") + app.label) {
                    prefs.defaultIptv = app.packageName; showSection("defaults")
                }
            } + NeonMenu.Entry(getString(R.string.menu_clear_default)) {
                prefs.defaultIptv = null; showSection("defaults")
            }
            NeonMenu.show(this, getString(R.string.choose_default_iptv), entries)
        }
        val videoLabel = prefs.defaultVideo?.let { pkg ->
            repo.loadAll().firstOrNull { it.packageName == pkg }?.label ?: pkg
        } ?: getString(R.string.defaults_not_set)
        optionRow(getString(R.string.defaults_video_row, videoLabel), false) {
            // The video picker already listed all launcher apps; it
            // now uses the same broadened list (icon-less video
            // handlers included) and marks the current default ✓.
            val entries = repo.loadVideoCapableApps().map { app ->
                NeonMenu.Entry((if (prefs.defaultVideo == app.packageName) "✓  " else "") + app.label) {
                    prefs.defaultVideo = app.packageName; showSection("defaults")
                }
            } + NeonMenu.Entry(getString(R.string.menu_clear_default)) {
                prefs.defaultVideo = null; showSection("defaults")
            }
            NeonMenu.show(this, getString(R.string.choose_default_video), entries)
        }
    }

    private fun showPairing() {
        title(getString(R.string.phone_pairing))
        note(getString(R.string.pairing_note))
        val codeView = TextView(this).apply {
            text = prefs.pairingCode.chunked(2).joinToString("  ")
            textSize = 56f
            // v1.4.10 (item 9): the code sits on the bar-colored
            // panel — gold turns dark amber on a light pick.
            setTextColor(Colors.menuGoldTextColor(prefs.barColor))
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
        }
        panelContent.addView(codeView)
        note(if (prefs.phoneToken == null) getString(R.string.pairing_status_not_paired) else getString(R.string.pairing_status_paired))
        // v1.4.6 — Phone remote inside other apps: the phone's Back /
        // Home buttons only reach the launcher while it is foreground.
        // Enabling the service once in system Settings > Accessibility
        // lets them work inside other apps too (Back + Home only — it
        // never reads the screen). onResume re-runs showSection, so
        // the state refreshes after returning from the system screen.
        note(getString(R.string.remote_in_apps_note))
        val remoteEnabled = ScAccessibilityService.isEnabled(this)
        val remoteState = getString(if (remoteEnabled) R.string.on else R.string.off)
        optionRow(getString(R.string.remote_in_apps_row, remoteState), remoteEnabled) {
            // v1.4.9: the shared fallback chain (TvSettings' own
            // Accessibility page first, then the standard action,
            // then top-level Settings) — the bare action alone lands
            // on Google TV's "You don't have an app that can do this"
            // placeholder on this TV.
            SystemSettings.openAccessibilitySettings(this)
        }
        optionRow(getString(R.string.pairing_new_code), false) {
            prefs.generatePairCode()
            prefs.phoneToken = null
            showSection("pairing")
        }
    }

    private fun showCity() {
        title(getString(R.string.weather_city))
        note(getString(R.string.city_note))
        for ((city, labelRes) in listOf(
            "Cairo" to R.string.city_cairo,
            "Alexandria" to R.string.city_alexandria,
            "Giza" to R.string.city_giza,
            "Riyadh" to R.string.city_riyadh,
            "Jeddah" to R.string.city_jeddah,
            "Dubai" to R.string.city_dubai,
            "Doha" to R.string.city_doha,
            "Kuwait City" to R.string.city_kuwait
        )) {
            optionRow(getString(labelRes), prefs.city == city) {
                prefs.city = city
                showSection("city")
            }
        }
    }

    // ---------------- Adhan alert (v1.4.0) ----------------

    /** Two separate toggles (same optionRow pattern as the update
     * auto-check): the banner itself, and the adhan sound on its own —
     * so the user can have the banner without sound. Enabling the
     * alert (re-)schedules the next prayer alarm; disabling it cancels
     * the pending alarms. Enabling sound starts the one-time adhan
     * download in the background. The "next alert" line is filled in
     * asynchronously from the same cached prayer times the countdown
     * uses — it shows the honest "no times saved" state when the times
     * have never loaded, never an invented time. */
    private fun showAdhan() {
        title(getString(R.string.adhan_settings_title))
        note(getString(R.string.adhan_settings_note))
        val alertState = if (prefs.adhanAlertEnabled) getString(R.string.on) else getString(R.string.off)
        optionRow(getString(R.string.adhan_alert_row, alertState), prefs.adhanAlertEnabled) {
            prefs.adhanAlertEnabled = !prefs.adhanAlertEnabled
            if (prefs.adhanAlertEnabled) AdhanAlert.scheduleNext(this)
            else AdhanAlert.cancel(this)
            showSection("adhan")
        }
        val soundState = if (prefs.adhanSoundEnabled) getString(R.string.on) else getString(R.string.off)
        optionRow(getString(R.string.adhan_sound_row, soundState), prefs.adhanSoundEnabled) {
            prefs.adhanSoundEnabled = !prefs.adhanSoundEnabled
            if (prefs.adhanSoundEnabled) AdhanAlert.ensureAudioCached(this)
            showSection("adhan")
        }
        note(getString(R.string.adhan_kids_note))
        // Next scheduled alert (async; the view is only updated while
        // this section is still showing, so a late callback after the
        // user moved on cannot write into another section).
        val statusView = TextView(this).apply {
            textSize = fs(16f)
            // v1.4.10 (item 9): sits on the bar-colored panel.
            setTextColor(Colors.menuMutedTextColor(prefs.barColor))
            setPadding(0, 0, 0, 16)
        }
        panelContent.addView(statusView)
        PrayerTimes.load(this) { result ->
            if (currentSection != "adhan") return@load
            val day = (result as? PrayerTimes.LoadResult.Ready)?.day
            statusView.text = if (day != null && day.dateKey == PrayerTimes.todayKey()) {
                val (nextKey, nextIsTomorrow) = PrayerTimes.nextPrayer(day)
                if (nextIsTomorrow) {
                    getString(R.string.adhan_next_alert_none)
                } else {
                    val raw = day.time(nextKey) ?: ""
                    getString(
                        R.string.adhan_next_alert,
                        AdhanAlert.prayerDisplayName(this, nextKey),
                        PrayerTimes.displayTime(raw)
                    )
                }
            } else {
                getString(R.string.adhan_next_alert_none)
            }
        }
    }

    private fun showKids() {
        title(getString(R.string.settings_kids_mode))
        note(getString(R.string.kids_note))
        val state = if (prefs.kidsMode) getString(R.string.kids_state_on) else getString(R.string.kids_state_off)
        optionRow(getString(R.string.kids_row, state), prefs.kidsMode) {
            if (prefs.kidsMode) {
                // Turning OFF from the TV also needs the PIN.
                startActivity(Intent(this, KidsPinActivity::class.java)
                    .putExtra("mode", "disable"))
            } else {
                prefs.kidsMode = true
                Toast.makeText(this, getString(R.string.toast_kids_on), Toast.LENGTH_SHORT).show()
                showSection("kids")
            }
        }
        note(getString(R.string.kids_allowed_note))
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@SettingsActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        panelContent.addView(list)
        val all = repo.loadVisible()
        list.adapter = KidsCheckAdapter(all, prefs.kidsAllowed, prefs.barColor) { pkg, allowed ->
            prefs.kidsAllowed = if (allowed) prefs.kidsAllowed + pkg else prefs.kidsAllowed - pkg
        }
        optionRow(getString(R.string.kids_change_pin), false) {
            startActivity(Intent(this, KidsPinActivity::class.java)
                .putExtra("mode", "change"))
        }
        // v1.4.10 (item 7): the Hidden-apps vault PIN is independent
        // of the Kids / per-app lock PIN above. Changing it verifies
        // the current vault PIN, then asks for the new 4-digit PIN
        // twice (KidsPinActivity "change_vault" mode) — the Kids Mode
        // exit and per-app lock PINs are untouched by that flow.
        optionRow(getString(R.string.vault_change_pin), false) {
            startActivity(Intent(this, KidsPinActivity::class.java)
                .putExtra("mode", "change_vault"))
        }
    }

    private fun showPerformance() {
        title(getString(R.string.settings_performance_mode))
        note(getString(R.string.performance_tv_note))
        val state = if (prefs.performanceMode) getString(R.string.on) else getString(R.string.off)
        optionRow(getString(R.string.performance_row, state), prefs.performanceMode) {
            prefs.performanceMode = !prefs.performanceMode
            FocusHelper.performanceMode = prefs.performanceMode
            Toast.makeText(
                this,
                if (prefs.performanceMode) getString(R.string.toast_performance_on) else getString(R.string.toast_performance_off),
                Toast.LENGTH_SHORT
            ).show()
            showSection("performance")
        }
    }

    private fun showDeviceInfoEntry() {
        title(getString(R.string.settings_device_info))
        note(getString(R.string.device_info_entry_note))
        optionRow(getString(R.string.device_info_open), false) {
            startActivity(Intent(this, DeviceInfoActivity::class.java))
        }
    }

    // v1.4.0 — Storage cleaner entry: same "open a dedicated screen"
    // pattern as Device Info above.
    private fun showStorageEntry() {
        title(getString(R.string.settings_storage))
        note(getString(R.string.storage_entry_note))
        optionRow(getString(R.string.storage_open), false) {
            startActivity(Intent(this, StorageCleanerActivity::class.java))
        }
    }

    // ---------------- Power (device admin, v1.3.8) ----------------

    /** Power Off needs the device admin: enable once here (system
     * activation screen), disable from the same place before
     * uninstalling — Android blocks uninstall while an admin is
     * active. onResume re-runs showSection, so the status refreshes
     * after returning from the activation screen. */
    private fun showPower() {
        title(getString(R.string.settings_power))
        note(getString(R.string.power_note))
        val active = PowerAdmin.isActive(this)
        note(getString(R.string.power_status_row, getString(if (active) R.string.on else R.string.off)))
        if (active) {
            optionRow(getString(R.string.power_disable_admin), false) {
                PowerAdmin.disable(this)
                Toast.makeText(this, getString(R.string.power_admin_disabled), Toast.LENGTH_SHORT).show()
                showSection("power")
            }
        } else {
            optionRow(getString(R.string.power_enable_admin), false) {
                try {
                    val intent = PowerAdmin.enableIntent(this)
                    if (intent.resolveActivity(packageManager) == null) {
                        // No handler for the activation screen on this TV
                        // (some firmwares hide DeviceAdminAdd): say so
                        // plainly and fall back to Security settings,
                        // where the admin can be enabled from the
                        // device-admin list instead. NEVER add
                        // FLAG_ACTIVITY_NEW_TASK here — TvSettings
                        // DeviceAdminAdd silently finishes when it is set.
                        Toast.makeText(this, getString(R.string.power_admin_unavailable), Toast.LENGTH_LONG).show()
                        startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                    } else {
                        startActivity(intent)
                    }
                } catch (e: Exception) {
                    Toast.makeText(this, getString(R.string.power_admin_failed), Toast.LENGTH_LONG).show()
                }
            }
        }
        note(getString(R.string.power_uninstall_note))
    }

    // v1.4.7 — System settings: the TV's own Android Settings app.
    // The launcher only ever shows its OWN settings; picture, sound,
    // network and the rest live in the system app, which this opens.
    // Never crashes and never silently does nothing: no handler (or a
    // throw) shows a toast instead. No FLAG_ACTIVITY_NEW_TASK — this
    // is fired from an Activity context, like every other launcher
    // intent.
    private fun showSystemSettings() {
        title(getString(R.string.system_settings))
        note(getString(R.string.system_settings_note))
        optionRow(getString(R.string.system_settings_open), false) {
            openSystemSettings()
        }
    }

    private fun openSystemSettings() {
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

    private fun showSwitchLauncher() {
        title(getString(R.string.settings_switch_launcher))
        note(getString(R.string.switch_launcher_note))
        optionRow(getString(R.string.switch_launcher_open), false) {
            try {
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
            } catch (e: Exception) {
                try {
                    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    startActivity(Intent.createChooser(home, getString(R.string.switch_launcher_chooser)))
                } catch (e2: Exception) {
                    Toast.makeText(
                        this,
                        getString(R.string.switch_launcher_hint),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // ---------------- Adapters ----------------

    private class MenuAdapter(
        private val items: List<Pair<String, String>>,
        // v1.4.10 (item 9): the left menu rows are menu surfaces —
        // bar-colored fill + dark text on a light pick, kept live via
        // updateBarColor() (called from showSection()).
        private var barColor: Int,
        private val onPick: (String) -> Unit
    ) : RecyclerView.Adapter<MenuAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)

        fun updateBarColor(color: Int) {
            if (barColor == color) return
            barColor = color
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = TextView(parent.context).apply {
                textSize = 22f
                setPadding(24, 20, 24, 20)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8 }
            }
            return VH(tv)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val tv = h.view as TextView
            tv.text = items[position].second
            tv.setTextColor(Colors.menuTextColor(barColor))
            Colors.attachMenuRow(tv, barColor, 12f)
            tv.setOnClickListener { onPick(items[position].first) }
        }
    }

    private class ManageAdapter(
        private val items: List<AppInfo>,
        private val prefs: Prefs,
        private val onPick: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<ManageAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_manage_app, parent, false)
            return VH(v)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            h.view.findViewById<ImageView>(R.id.manageIcon).setImageDrawable(app.icon)
            h.view.findViewById<TextView>(R.id.manageLabel).apply {
                text = app.label
                // v1.4.10 (item 9): the row is a menu surface — label
                // flips to dark on a light pick (white when unset,
                // exactly as before).
                setTextColor(Colors.menuTextColor(prefs.barColor))
            }
            val ctx = h.view.context
            val status = buildList {
                if (app.hidden) add(ctx.getString(R.string.hidden))
                if (app.locked) add(ctx.getString(R.string.status_locked))
                if (app.favorite) add(ctx.getString(R.string.status_favorite))
                if (app.packageName == prefs.defaultIptv) add(ctx.getString(R.string.status_default_iptv))
                if (app.packageName == prefs.defaultVideo) add(ctx.getString(R.string.status_default_video))
            }.joinToString(" • ").ifEmpty { ctx.getString(R.string.shown) }
            h.view.findViewById<TextView>(R.id.manageStatus).apply {
                text = status
                setTextColor(Colors.menuMutedTextColor(prefs.barColor))
            }
            Colors.attachMenuRow(h.view, prefs.barColor, 12f)
            h.view.setOnClickListener { onPick(app) }
        }
    }

    private class KidsCheckAdapter(
        private val items: List<AppInfo>,
        private var allowed: Set<String>,
        // v1.4.10 (item 9): the rows are menu surfaces (see
        // MenuAdapter) — rebuilt on every showKids(), so the color
        // passed here is always current.
        private val barColor: Int,
        private val onToggle: (String, Boolean) -> Unit
    ) : RecyclerView.Adapter<KidsCheckAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = TextView(parent.context).apply {
                textSize = 20f
                setPadding(24, 18, 24, 18)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8 }
            }
            return VH(tv)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            val checked = app.packageName in allowed
            (h.view as TextView).apply {
                text = (if (checked) "☑  " else "☐  ") + app.label
                setTextColor(Colors.menuTextColor(barColor))
            }
            Colors.attachMenuRow(h.view, barColor, 12f)
            h.view.setOnClickListener {
                val now = !(app.packageName in allowed)
                allowed = if (now) allowed + app.packageName else allowed - app.packageName
                onToggle(app.packageName, now)
                notifyItemChanged(position)
            }
        }
    }
}
