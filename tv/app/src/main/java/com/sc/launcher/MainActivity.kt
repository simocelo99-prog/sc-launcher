package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home screen (v1.3 redesign) — full-screen photo wallpaper, nothing
 * translucent over it except the bottom dock scrim.
 *
 * - Top bar: compact "Setting" pill (top-left, opens SettingsActivity) ·
 *   live clock (digital or analog per Personalization) + date + weather
 *   (static 24°, city from prefs — v1 has no weather API), top-right.
 * - ONE wide bottom dock row of small tiles = ALL visible apps on a
 *   translucent dark-navy strip: favorites first (in their custom
 *   order, ★-marked), then the rest alphabetically by label. The dock
 *   scrolls horizontally; same tile component as v1 (icon + label,
 *   Neon focus frame).
 * - NO hero banner, NO persistent sidebar, NO persistent bottom hints
 *   bar, NO other rows on the home screen. Installed Apps live in
 *   AppsActivity (full grid, Recent row on top); wallpapers live in
 *   Settings > Theme Store / Personalization; Quick Control lives in
 *   the sidebar overlay.
 * - Sidebar = OVERLAY (opaque dark navy panel + dim backdrop): Left
 *   from the dock's first tile (or from the Setting pill) opens it;
 *   Right returns to the dock; Back closes it. In Kids Mode it shows
 *   only Home + "Exit Kids Mode".
 *
 * REMOTE ONLY: every control is D-pad focusable with a glowing frame.
 * Long-press OK on any tile opens the Neon context menu; the MENU key
 * opens the same menu (some remotes have no long-press).
 *
 * LAUNCH SPEED (locked): pressing OK fires the launch intent IMMEDIATELY
 * — no animation, no delay, nothing gates the startActivity call.
 *
 * HOME (locked): this activity is the registered HOME/LEANBACK_LAUNCHER
 * (see AndroidManifest). KEYCODE_HOME cannot be intercepted by a regular
 * app — the system delivers Home to the default launcher, which is this
 * app when the user chose it. The on-screen Home item focuses the dock
 * and clears any open screen. See Settings > "Switch launcher" for the
 * way back.
 */
class MainActivity : AppCompatActivity(), RemoteBus.Listener, LauncherServer.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var wallpaper: WallpaperView
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private lateinit var analogClock: AnalogClockView
    private lateinit var dockRow: RecyclerView
    private lateinit var sidebar: LinearLayout
    private lateinit var sidebarOverlay: View
    private lateinit var overlayDim: View
    private lateinit var settingPill: View
    private lateinit var moveHint: TextView
    private lateinit var weatherTemp: TextView
    private lateinit var weatherCity: TextView
    private lateinit var topWeatherTemp: TextView
    private lateinit var topWeatherCity: TextView

    private val clockHandler = Handler(Looper.getMainLooper())
    private val twinkleHandler = Handler(Looper.getMainLooper())
    private val idleHandler = Handler(Looper.getMainLooper())
    private var twinklePhase = 0f

    /** Screensaver idle timer — runs only while the launcher is foreground. */
    private val idleRunnable = Runnable {
        if (prefs.screensaverTimeoutMin > 0 && !isFinishing) {
            startActivity(Intent(this, ScreensaverActivity::class.java))
        }
    }

    private fun resetIdleTimer() {
        idleHandler.removeCallbacks(idleRunnable)
        val minutes = prefs.screensaverTimeoutMin
        if (minutes > 0) idleHandler.postDelayed(idleRunnable, minutes * 60_000L)
    }

    /** Back closes the sidebar overlay when it is open (else normal Back). */
    private val overlayBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            closeSidebarOverlay()
        }
    }

    /**
     * Remote navigation (physical remote AND phone keys, which MainActivity
     * routes through here as synthetic key events — one mapping for both).
     * Up/Down = top bar <-> dock, Left/Right = between dock tiles,
     * Left from the dock's first tile (or the Setting pill) = sidebar
     * overlay, Right from the sidebar = back to the dock. Move mode keeps
     * its own Left/Right handling, so section navigation is skipped while
     * it is active. Dialogs (NeonMenu) have their own window and never
     * reach this method.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            resetIdleTimer()
            if (moveTarget == null) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> if (navigateVertical(-1)) return true
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (navigateVertical(1)) return true
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (navigateLeft()) return true
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (navigateRight()) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Move mode: the app currently being moved with D-pad left/right. */
    private var moveTarget: AppInfo? = null
    private var moveList: MutableList<AppInfo> = mutableListOf()

    /**
     * Focus state — what was focused when the user left the home screen.
     * Recorded continuously by the global focus listener and re-read in
     * onPause, so returning from an opened app restores focus EXACTLY on
     * the launched element (section + position + package). If that element
     * is gone (uninstalled / hidden), restore falls back to the same
     * package elsewhere, then the same position, then the dock's first
     * tile, then the Setting pill — never a crash, never a focus-less
     * screen.
     */
    private data class FocusState(
        val section: String, // "sidebar" | "topbar" | "dock"
        val position: Int = 0,
        val pkg: String? = null,
        val viewId: Int = 0
    )
    private var savedFocus: FocusState? = null
    /** Last home focus (top bar or dock), so Right from the sidebar returns to it. */
    private var lastContentFocus: FocusState? = null
    /** Last dock column, so Down from the top bar returns to the same tile. */
    private var lastDockPosition: Int = 0
    private var lastSidebarId: Int = R.id.navHome

    private val sidebarIds = setOf(
        R.id.navHome, R.id.navIptv, R.id.navApps,
        R.id.navFavorites, R.id.navQuick, R.id.navSettings
    )

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // App installed/removed/uninstalled -> refresh the dock.
            if (intent?.action in listOf(
                    Intent.ACTION_PACKAGE_ADDED,
                    Intent.ACTION_PACKAGE_REMOVED,
                    Intent.ACTION_PACKAGE_REPLACED
                )
            ) {
                refreshRows()
                // App installed/removed: the focused tile may be gone;
                // restoreFocus falls back to the same section's first item.
                dockRow.post { restoreFocus() }
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        repo = AppRepository(this, prefs)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode

        wallpaper = findViewById(R.id.wallpaper)
        clockTime = findViewById(R.id.clockTime)
        clockDate = findViewById(R.id.clockDate)
        dockRow = findViewById(R.id.dockRow)
        sidebar = findViewById(R.id.sidebar)
        sidebarOverlay = findViewById(R.id.sidebarOverlay)
        overlayDim = findViewById(R.id.overlayDim)
        settingPill = findViewById(R.id.settingPill)
        moveHint = findViewById(R.id.moveModeHint)
        weatherTemp = findViewById(R.id.weatherTemp)
        weatherCity = findViewById(R.id.weatherCity)
        topWeatherTemp = findViewById(R.id.topWeatherTemp)
        topWeatherCity = findViewById(R.id.topWeatherCity)

        analogClock = AnalogClockView(this).apply {
            layoutParams = LinearLayout.LayoutParams(110, 110)
            visibility = View.GONE
        }
        (clockTime.parent as? LinearLayout)?.addView(analogClock, 0)

        dockRow.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        dockRow.addItemDecoration(
            TileSpacingDecoration(
                resources.getDimensionPixelSize(R.dimen.dock_tile_spacing)
            )
        )

        // Top bar: Setting pill opens SettingsActivity.
        settingPill.setOnClickListener { openSettings() }
        FocusHelper.attach(settingPill, 16f)

        // Sidebar overlay navigation.
        findViewById<View>(R.id.navHome).apply {
            isSelected = true
            setOnClickListener { goHome() }
        }
        findViewById<View>(R.id.navIptv).setOnClickListener { openIptv() }
        findViewById<View>(R.id.navApps).setOnClickListener { openApps() }
        findViewById<View>(R.id.navFavorites).setOnClickListener { focusFavorites() }
        findViewById<View>(R.id.navQuick).setOnClickListener { openQuickControl() }
        findViewById<View>(R.id.navSettings).setOnClickListener { openSettings() }

        // Record every focus change: this is what makes exact focus
        // restore possible when the user returns from an opened app.
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            newFocus?.let { recordFocus(it) }
        }

        onBackPressedDispatcher.addCallback(this, overlayBackCallback)

        // Keep the phone server alive + attach UI refresh listener.
        startService(Intent(this, LauncherServerService::class.java))
        ServerHub.ensure(this).listener = this

        // RECEIVER_NOT_EXPORTED / the 3-arg overload need API 26+; on
        // API 21-25 use the classic 2-arg registration (same receiver,
        // same filter — the flag only hardens delivery on newer Android).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            registerReceiver(
                packageReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                },
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(
                packageReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                }
            )
        }
        applyPersonalization()
        refreshRows()
        updateClock()
        resetIdleTimer()
        clockHandler.postDelayed(clockTick, 1000)
        twinkleHandler.postDelayed(twinkleTick, 400)

        // v1.2: in-app self-update — automatic check, a few seconds after
        // the home UI is up so it NEVER delays the home screen or app
        // launching. Runs once per launch; silent when there is nothing
        // to install (or when the check fails). Toggle in Settings >
        // App updates (default ON). Suppressed in Kids Mode: children
        // must never see an update/download dialog.
        if (prefs.autoUpdateCheck && !prefs.kidsMode) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isFinishing) UpdateChecker.checkAndPrompt(this, manual = false)
            }, 3000)
        }
    }

    override fun onResume() {
        super.onResume()
        // Language may have changed in Settings while this activity sat in
        // the back stack: recreate so the home screen renders in the new
        // language immediately (TvLocale.wrap only runs at creation).
        if (!TvLocale.isCurrent(this)) {
            recreate()
            return
        }
        RemoteBus.listener = this
        // Refresh: app list may have changed (uninstall confirm, etc.).
        prefs = Prefs(this)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        applyPersonalization()
        refreshRows()
        updateClock()
        resetIdleTimer()
        if (prefs.kidsMode) applyKidsModeUi()
        // Focus restore runs after layout: the adapter was just rebuilt, so
        // the target view only exists once the dock has been laid out.
        dockRow.post { restoreFocus() }
    }

    override fun onPause() {
        super.onPause()
        // Leaving the launcher (e.g. an app was just launched): the focus
        // listener has already recorded the focused element; keep it so
        // onResume can restore it exactly.
        window.decorView.findFocus()?.let { recordFocus(it) }
        idleHandler.removeCallbacks(idleRunnable)
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(packageReceiver) } catch (e: Exception) { }
        clockHandler.removeCallbacks(clockTick)
        twinkleHandler.removeCallbacks(twinkleTick)
        idleHandler.removeCallbacks(idleRunnable)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Home key (as default launcher) lands here: return to home state.
        goHome()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        // v1.2: return from the "Install unknown apps" system settings —
        // UpdateDialog re-checks the permission and starts the install.
        if (UpdateDialog.onActivityResult(this, requestCode)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    // ---------------- RemoteBus (phone remote) ----------------

    override fun onRemoteKey(key: String) {
        resetIdleTimer() // phone-remote keys count as activity too
        // Direction keys are re-dispatched as real key events so the phone
        // remote follows EXACTLY the same navigation as the physical
        // remote (dispatchKeyEvent above). OK/Back keep their direct
        // actions: OK clicks the focused view, Back goes back (and closes
        // the sidebar overlay first, via the back callback).
        when (key) {
            "up" -> dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
            "down" -> dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
            "left" -> dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            "right" -> dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
            "ok" -> window.decorView.findFocus()?.performClick()
            "back" -> onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun onHomeRequested() = goHome()

    override fun onDataChanged() {
        runOnUiThread {
            prefs = Prefs(this)
            applyPersonalization()
            refreshRows()
            // Rebuilding the dock destroys the focused tile's view: restore
            // focus to the same element (or its fallback) so the screen is
            // never left focus-less after a phone-driven change.
            dockRow.post { restoreFocus() }
        }
    }

    // ---------------- Clock ----------------

    private val clockTick = object : Runnable {
        override fun run() {
            updateClock()
            clockHandler.postDelayed(this, 1000)
        }
    }

    private fun updateClock() {
        val now = Date()
        val scale = prefs.fontScale()
        if (prefs.clockStyle == "analog") {
            clockTime.visibility = View.GONE
            clockDate.visibility = View.VISIBLE
            analogClock.visibility = View.VISIBLE
            analogClock.accent = prefs.accentColor
            analogClock.invalidate()
        } else {
            analogClock.visibility = View.GONE
            clockTime.visibility = View.VISIBLE
            clockDate.visibility = View.VISIBLE
            clockTime.textSize = 40f * scale
            clockTime.text = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(now)
        }
        clockDate.textSize = 18f * scale
        clockDate.text = SimpleDateFormat("EEEE, MMMM dd", Locale.getDefault()).format(now)
    }

    private val twinkleTick = object : Runnable {
        override fun run() {
            if (!prefs.performanceMode && prefs.wallpaperLevel == "neon") {
                twinklePhase += 0.35f
                wallpaper.setTwinkle(twinklePhase)
            }
            twinkleHandler.postDelayed(this, 400)
        }
    }

    // ---------------- Personalization ----------------

    private fun applyPersonalization() {
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        wallpaper.level = prefs.wallpaperLevel
        wallpaper.accent = prefs.accentColor
        wallpaper.staticOnly = prefs.performanceMode
        // Menu transparency: the sidebar panel itself stays OPAQUE by
        // design (v1.1 — no wallpaper bleed-through), so the setting now
        // drives the overlay's dim backdrop instead: 100% transparency =
        // no dim at all, 0% = fully black behind the panel.
        val dimAlpha = ((100 - prefs.menuTransparency) * 255 / 100).coerceIn(0, 255)
        overlayDim.background?.mutate()?.alpha = dimAlpha
        // City (static 24° in v1 — no weather API). The stored value stays
        // the English name; only the DISPLAY name is localized.
        weatherCity.text = cityDisplayName(prefs.city)
        topWeatherCity.text = cityDisplayName(prefs.city)
        weatherTemp.text = "24°"
        topWeatherTemp.text = "24°"
        updateClock()
        // NOTE (v1.1): prefs.sectionOrder is kept for the phone protocol
        // and backup, but the home screen is a single dock now, so the
        // stored order is ignored here — there is nothing to reorder.
        if (prefs.kidsMode) applyKidsModeUi() else applyNormalUi()
    }

    /** Localized display name for a stored (English) city name. */
    private fun cityDisplayName(stored: String): String = getString(
        when (stored) {
            "Alexandria" -> R.string.city_alexandria
            "Giza" -> R.string.city_giza
            "Riyadh" -> R.string.city_riyadh
            "Jeddah" -> R.string.city_jeddah
            "Dubai" -> R.string.city_dubai
            "Doha" -> R.string.city_doha
            "Kuwait City" -> R.string.city_kuwait
            else -> R.string.city_cairo
        }
    )

    // ---------------- Kids Mode UI ----------------

    private fun applyKidsModeUi() {
        // Sidebar overlay: only Home + Exit Kids Mode. Settings/IPTV/Apps
        // hidden — and the top-bar Setting pill is hidden too, so a child
        // cannot reach Settings from the home screen at all.
        findViewById<View>(R.id.navIptv).visibility = View.GONE
        findViewById<View>(R.id.navApps).visibility = View.GONE
        findViewById<View>(R.id.navFavorites).visibility = View.GONE
        findViewById<View>(R.id.navQuick).visibility = View.GONE
        findViewById<View>(R.id.navSettings).visibility = View.GONE
        settingPill.visibility = View.GONE
        findViewById<View>(R.id.navHome).setOnClickListener { goHome() }
        // Add the Exit tile if not present yet.
        if (sidebar.findViewWithTag<View>("exitKids") == null) {
            val exit = LinearLayout(this).apply {
                tag = "exitKids"
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(24, 0, 16, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 72
                ).apply { topMargin = 12 }
                background = resources.getDrawable(R.drawable.nav_item_bg, theme)
                isFocusable = true
                isFocusableInTouchMode = true
            }
            val lock = TextView(this).apply {
                text = "🔒"; textSize = 28f
            }
            val label = TextView(this).apply {
                text = getString(R.string.exit_kids_mode); textSize = 22f
                setTextColor(Color.WHITE)
                setPadding(20, 0, 0, 0)
            }
            exit.addView(lock); exit.addView(label)
            FocusHelper.attach(exit)
            exit.setOnClickListener {
                startActivity(Intent(this, KidsPinActivity::class.java))
            }
            sidebar.addView(exit, 4) // after the four nav items
        }
    }

    private fun applyNormalUi() {
        findViewById<View>(R.id.navIptv).visibility = View.VISIBLE
        findViewById<View>(R.id.navApps).visibility = View.VISIBLE
        findViewById<View>(R.id.navFavorites).visibility = View.VISIBLE
        findViewById<View>(R.id.navQuick).visibility = View.VISIBLE
        findViewById<View>(R.id.navSettings).visibility = View.VISIBLE
        settingPill.visibility = View.VISIBLE
        sidebar.findViewWithTag<View>("exitKids")?.let { sidebar.removeView(it) }
    }

    // ---------------- Sidebar overlay ----------------

    private fun isSidebarOpen(): Boolean = sidebarOverlay.visibility == View.VISIBLE

    private fun openSidebarOverlay() {
        sidebarOverlay.visibility = View.VISIBLE
        overlayBackCallback.isEnabled = true
        val target = findViewById<View>(lastSidebarId)
            ?.takeIf { it.visibility == View.VISIBLE }
            ?: findViewById<View>(R.id.navHome)
        target?.requestFocus()
    }

    private fun closeSidebarOverlay() {
        sidebarOverlay.visibility = View.GONE
        overlayBackCallback.isEnabled = false
        // Return focus to the last home focus (dock tile or Setting pill).
        when (val target = lastContentFocus) {
            null -> focusTile(dockRow, 0)
            else -> when (target.section) {
                "dock" -> focusTile(dockRow, target.position)
                "topbar" -> settingPill.requestFocus()
                else -> focusTile(dockRow, 0)
            }
        }
    }

    // ---------------- Dock ----------------

    /** Icon size (px) for dock tiles, from the Personalization setting.
     *  v1.3: the dock tiles are small, so the medium default is 52dp
     *  (was 68dp on the old 220×150dp tiles). */
    private fun dockIconPx(): Int {
        val iconSizeDp = when (prefs.iconSize) {
            "small" -> 40
            "large" -> 64
            else -> 52
        }
        return (iconSizeDp * resources.displayMetrics.density).toInt()
    }

    /**
     * Dock order (v1.3): the given favorites first, in their existing
     * order, then every other visible app alphabetically by label.
     * Used for the live dock and, during move mode, for the working
     * favorites list — reordering only ever moves favorites among
     * themselves at the front; non-favorites stay alphabetical after.
     */
    private fun orderedDockApps(favorites: List<AppInfo>): List<AppInfo> {
        val visible = repo.loadVisible()
        val favPkgs = favorites.map { it.packageName }.toSet()
        val rest = visible.filter { it.packageName !in favPkgs }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
        return favorites + rest
    }

    /** The full dock list: all visible apps, favorites first. */
    private fun dockApps(): List<AppInfo> =
        orderedDockApps(repo.loadFavorites())

    private fun refreshRows() {
        val iconPx = dockIconPx()
        val fontScale = prefs.fontScale()

        val dock = if (prefs.kidsMode) {
            // Kids Mode: allowed apps only (unchanged — no favorites
            // ordering, no reordering inside Kids Mode).
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else dockApps()
        dockRow.adapter = QuickAdapter(dock, iconPx, fontScale, ::launchGated, ::openTileMenu)
    }

    /**
     * Launch gate: a PIN-locked app opens the D-pad PIN entry screen
     * first (same parent PIN as Kids Mode); a correct PIN launches it.
     * Unlocked apps launch IMMEDIATELY — no animation may gate this call.
     */
    private fun launchGated(app: AppInfo) {
        // Save the exact element being launched before leaving the screen.
        window.decorView.findFocus()?.let { recordFocus(it) }
        if (prefs.isLocked(app.packageName)) {
            startActivity(
                Intent(this, KidsPinActivity::class.java)
                    .putExtra("mode", "unlock")
                    .putExtra("package", app.packageName)
                    .putExtra("label", app.label)
            )
        } else if (!repo.launch(app.packageName)) {
            repo.toastNotInstalled()
        }
    }

    private fun openIptv() {
        // Resolve the IPTV target first so a locked IPTV player is gated too.
        val target = prefs.defaultIptv?.takeIf { repo.isInstalled(it) }
            ?: AppRepository.KNOWN_IPTV_PACKAGES.firstOrNull { repo.isInstalled(it) }
        if (target == null) {
            Toast.makeText(this, getString(R.string.no_iptv_player), Toast.LENGTH_LONG).show()
            return
        }
        if (prefs.isLocked(target)) {
            val label = repo.loadAll().firstOrNull { it.packageName == target }?.label ?: target
            startActivity(
                Intent(this, KidsPinActivity::class.java)
                    .putExtra("mode", "unlock")
                    .putExtra("package", target)
                    .putExtra("label", label)
            )
            return
        }
        if (!repo.launch(target)) {
            Toast.makeText(this, getString(R.string.no_iptv_player), Toast.LENGTH_LONG).show()
        }
    }

    private fun openApps() = startActivity(Intent(this, AppsActivity::class.java))
    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))
    private fun openQuickControl() = startActivity(Intent(this, QuickControlActivity::class.java))

    /** Favorites fast access: focus the dock's first tile. */
    private fun focusFavorites() {
        closeSidebarOverlay()
        if (!focusTile(dockRow, 0)) {
            Toast.makeText(this, getString(R.string.toast_no_favorites), Toast.LENGTH_LONG).show()
        }
    }

    /** On-screen Home: close the overlay, clear move mode, focus the dock. */
    private fun goHome() {
        cancelMoveMode()
        if (isSidebarOpen()) closeSidebarOverlay()
        focusTile(dockRow, 0)
    }

    // ---------------- Remote navigation model ----------------
    //
    // Up / Down = top bar <-> dock. Left / Right = between dock tiles.
    // Left from the dock's first tile (or the Setting pill) opens the
    // sidebar overlay; Right from the sidebar returns to the dock (last
    // content focus); Back closes the overlay. Up/Down inside the sidebar
    // move between its nav items (default focus search). OK opens the
    // focused app; Back goes back; Home returns here (onNewIntent).
    // Long-press OK (or the MENU key) opens the options menu — see
    // openTileMenu / onKeyDown. Every focused element shows the Neon
    // focus frame (tile_bg / nav_item_bg selectors + FocusHelper).

    /** Record what is focused right now (called on every focus change). */
    private fun recordFocus(view: View) {
        when (val section = sectionOf(view)) {
            "sidebar" -> {
                if (view.id in sidebarIds) lastSidebarId = view.id
                savedFocus = FocusState("sidebar", 0, null, view.id)
            }
            "topbar" -> {
                val state = FocusState("topbar", 0, null, view.id)
                savedFocus = state
                lastContentFocus = state
            }
            "dock" -> {
                val tag = view.tag as? String
                val pkg = tag?.takeIf { it.startsWith("app:") }?.removePrefix("app:")
                val state = FocusState("dock", positionInRow(view), pkg)
                savedFocus = state
                lastContentFocus = state
                lastDockPosition = state.position
            }
            else -> { /* clock, weather, etc.: not restorable, keep previous */ }
        }
    }

    /** Which home-screen section contains [view] (walks up the parents). */
    private fun sectionOf(view: View): String {
        var v: View? = view
        while (v != null) {
            when (v.id) {
                R.id.sidebar -> return "sidebar"
                R.id.settingPill -> return "topbar"
                R.id.dockRow -> return "dock"
            }
            v = v.parent as? View
        }
        return "other"
    }

    /** Adapter position of a tile inside its row (0 when not in a row). */
    private fun positionInRow(view: View): Int {
        var v: View? = view
        while (v != null) {
            val parent = v.parent
            if (parent is RecyclerView) return parent.getChildAdapterPosition(v)
            v = parent as? View
        }
        return 0
    }

    /** Focus the tile at [position] in [row] (scrolls it into view first). */
    private fun focusTile(row: RecyclerView, position: Int): Boolean {
        val adapter = row.adapter ?: return false
        if (adapter.itemCount == 0 || row.visibility != View.VISIBLE) return false
        val pos = position.coerceIn(0, adapter.itemCount - 1)
        (row.layoutManager as? LinearLayoutManager)?.scrollToPosition(pos)
        // Double post: the first runs after the scroll is queued, the
        // second after the row has actually been laid out.
        row.post {
            row.post {
                val lm = row.layoutManager as? LinearLayoutManager ?: return@post
                val first = lm.findFirstVisibleItemPosition()
                val last = lm.findLastVisibleItemPosition()
                val child = if (pos in first..last) row.getChildAt(pos - first)
                else row.getChildAt(0)
                child?.requestFocus()
            }
        }
        return true
    }

    /** Up/Down: top bar <-> dock. Inside the sidebar, default nav applies. */
    private fun navigateVertical(dir: Int): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        if (isSidebarOpen()) return false // default: between nav items
        return when (sectionOf(focused)) {
            "dock" -> if (dir < 0) {
                if (settingPill.visibility == View.VISIBLE) {
                    settingPill.requestFocus(); true
                } else false
            } else false
            "topbar" -> if (dir > 0) focusTile(dockRow, lastDockPosition)
            else false
            else -> false
        }
    }

    /** Left: previous tile, or the sidebar overlay from the first tile / Setting pill. */
    private fun navigateLeft(): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        return when (sectionOf(focused)) {
            "sidebar" -> false // already at the left edge
            "topbar" -> { openSidebarOverlay(); true }
            "dock" -> {
                if (positionInRow(focused) > 0) false // default: previous tile
                else { openSidebarOverlay(); true }
            }
            else -> false
        }
    }

    /** Right: next tile, or back to the dock from the sidebar overlay. */
    private fun navigateRight(): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        if (sectionOf(focused) != "sidebar") return false // default: next tile
        closeSidebarOverlay()
        return true
    }

    /**
     * Restore focus EXACTLY where the user left it (same section +
     * position + package). Called on every resume, after the dock is
     * rebuilt. Fallbacks, in order: same package in the dock -> same
     * position -> dock's first tile -> Setting pill. Never a crash,
     * never a focus-less screen.
     */
    private fun restoreFocus() {
        val state = savedFocus
        if (state == null) {
            // First launch: the dock's first tile is the entry point.
            if (!focusTile(dockRow, 0) && settingPill.visibility == View.VISIBLE) {
                settingPill.requestFocus()
            }
            return
        }
        when (state.section) {
            "sidebar" -> {
                if (isSidebarOpen()) {
                    val target = findViewById<View>(state.viewId)
                        ?.takeIf { it.visibility == View.VISIBLE }
                        ?: findViewById<View>(R.id.navHome)
                    target?.requestFocus() ?: focusTile(dockRow, 0)
                } else {
                    // Overlay was closed while away: restore the dock instead.
                    focusTile(dockRow, 0)
                }
            }
            "topbar" -> {
                if (settingPill.visibility == View.VISIBLE) settingPill.requestFocus()
                else focusTile(dockRow, 0)
            }
            "dock" -> {
                val items = dockPackages()
                val pos = when {
                    state.pkg != null && items.indexOf(state.pkg) >= 0 ->
                        items.indexOf(state.pkg)
                    state.position < items.size -> state.position
                    items.isNotEmpty() -> 0
                    else -> -1
                }
                if (pos < 0 || !focusTile(dockRow, pos)) {
                    if (settingPill.visibility == View.VISIBLE) settingPill.requestFocus()
                }
            }
        }
    }

    /** Package names in the dock, in row order (for restore lookup).
     *  Mirrors [refreshRows] exactly, so a restored position lands on
     *  the same app. */
    private fun dockPackages(): List<String> {
        return if (prefs.kidsMode) {
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
                .map { it.packageName }
        } else dockApps().map { it.packageName }
    }

    // ---------------- Context menu + move mode ----------------

    fun openTileMenu(app: AppInfo) {
        if (prefs.kidsMode) return // no management inside Kids Mode
        val entries = mutableListOf<NeonMenu.Entry>()
        if (prefs.isFavorite(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_remove_favorite)) {
                prefs.setFavorite(app.packageName, false); refreshRows()
            }
        } else {
            entries += NeonMenu.Entry(getString(R.string.menu_add_favorite)) {
                prefs.setFavorite(app.packageName, true); refreshRows()
            }
        }
        entries += NeonMenu.Entry(getString(R.string.menu_hide_app)) {
            prefs.setHidden(app.packageName, true); refreshRows()
        }
        // Move is a favorites-only action: the dock order is the
        // favorites order at the front (non-favorites stay alphabetical
        // after). A non-favorite can be added to favorites first, then
        // moved. Offering Move on a non-favorite would be a dead end —
        // move mode has no non-favorite slot to move it to.
        if (prefs.isFavorite(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_move)) { startMoveMode(app) }
        }
        if (prefs.isLocked(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_unlock_app)) {
                prefs.setLocked(app.packageName, false)
                Toast.makeText(this, getString(R.string.toast_app_unlocked, app.label), Toast.LENGTH_SHORT).show()
                refreshRows()
            }
        } else {
            entries += NeonMenu.Entry(getString(R.string.menu_lock_app)) {
                prefs.setLocked(app.packageName, true)
                Toast.makeText(this, getString(R.string.toast_app_locked, app.label), Toast.LENGTH_SHORT).show()
                refreshRows()
            }
        }
        entries += NeonMenu.Entry(getString(R.string.menu_uninstall)) { repo.requestUninstall(app.packageName) }
        if (AppRepository.isIptvApp(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_set_default_iptv)) {
                prefs.defaultIptv = app.packageName
                Toast.makeText(this, getString(R.string.toast_default_iptv, app.label), Toast.LENGTH_SHORT).show()
            }
        }
        entries += NeonMenu.Entry(getString(R.string.menu_set_default_video)) {
            prefs.defaultVideo = app.packageName
            Toast.makeText(this, getString(R.string.toast_default_video, app.label), Toast.LENGTH_SHORT).show()
        }
        NeonMenu.show(this, app.label, entries)
    }

    private fun startMoveMode(app: AppInfo) {
        if (!prefs.isFavorite(app.packageName)) return // Move is favorites-only (see openTileMenu).
        moveTarget = app
        // Move mode reorders the FAVORITES at the front of the dock.
        // The working list is the favorites in dock order; confirm
        // splices it back into the full app order so non-favorite apps
        // keep their positions (they stay alphabetical after the
        // favorites). During move mode the dock still shows ALL apps —
        // only the favorites block moves.
        moveList = repo.loadFavorites().toMutableList()
        moveHint.visibility = View.VISIBLE
        Toast.makeText(this, getString(R.string.toast_move_mode), Toast.LENGTH_LONG).show()
    }

    private fun cancelMoveMode() {
        moveTarget = null
        moveHint.visibility = View.GONE
    }

    private fun confirmMoveMode() {
        moveTarget?.let {
            val full = repo.loadVisible().map { a -> a.packageName }.toMutableList()
            val favPositions = full.indices.filter { i -> full[i] in moveList.map { m -> m.packageName } }
            favPositions.forEachIndexed { i, pos -> full[pos] = moveList[i].packageName }
            prefs.appOrder = full
        }
        cancelMoveMode()
        refreshRows()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (moveTarget != null) {
            val idx = moveList.indexOfFirst { it.packageName == moveTarget!!.packageName }
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (idx > 0) {
                        moveList.add(idx - 1, moveList.removeAt(idx))
                        dockRow.adapter = QuickAdapter(
                            orderedDockApps(moveList), dockIconPx(), prefs.fontScale(), ::launchGated, ::openTileMenu
                        )
                        dockRow.scrollToPosition(idx - 1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (idx in 0 until moveList.size - 1) {
                        moveList.add(idx + 1, moveList.removeAt(idx))
                        dockRow.adapter = QuickAdapter(
                            orderedDockApps(moveList), dockIconPx(), prefs.fontScale(), ::launchGated, ::openTileMenu
                        )
                        dockRow.scrollToPosition(idx + 1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    confirmMoveMode(); return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    cancelMoveMode(); refreshRows(); return true
                }
            }
        }
        // MENU key opens the same context menu as long-press OK.
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            val focused = window.decorView.findFocus()
            val tag = focused?.tag as? String
            if (tag != null && tag.startsWith("app:")) {
                val pkg = tag.removePrefix("app:")
                repo.loadAll().firstOrNull { it.packageName == pkg }?.let { openTileMenu(it) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------------- Adapters ----------------

    /** Horizontal gap between dock tiles (v1.3: 12dp, @dimen/dock_tile_spacing). */
    private class TileSpacingDecoration(private val spacingPx: Int) :
        RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect, view: View, parent: RecyclerView,
            state: RecyclerView.State
        ) {
            outRect.right = spacingPx
        }
    }

    private class QuickAdapter(
        private val items: List<AppInfo>,
        private val iconPx: Int,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<QuickAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_quick_tile, parent, false)
            return VH(v)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            val icon = h.view.findViewById<ImageView>(R.id.tileIcon)
            val textIcon = h.view.findViewById<TextView>(R.id.tileTextIcon)
            val label = h.view.findViewById<TextView>(R.id.tileLabel)
            val star = h.view.findViewById<TextView>(R.id.favStar)
            val lock = h.view.findViewById<TextView>(R.id.lockBadge)
            lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            if (app.icon != null) {
                icon.setImageDrawable(app.icon); icon.visibility = View.VISIBLE
                textIcon.visibility = View.GONE
            } else {
                icon.visibility = View.GONE
                textIcon.visibility = View.VISIBLE
                textIcon.text = app.label.take(2).uppercase(Locale.getDefault())
            }
            icon.layoutParams.width = iconPx; icon.layoutParams.height = iconPx
            label.text = app.label
            label.textSize = 14f * fontScale
            // ★ marks favorites ONLY (v1.3: the dock shows all apps, so
            // the star must not be on every tile — it used to be set
            // VISIBLE unconditionally, which was invisible while the
            // dock was favorites-only).
            star.visibility = if (app.favorite) View.VISIBLE else View.GONE
            h.view.tag = "app:${app.packageName}"
            FocusHelper.attach(h.view)
            h.view.setOnClickListener { onClick(app) }
            h.view.setOnLongClickListener { onLongPress(app); true }
        }
    }
}
