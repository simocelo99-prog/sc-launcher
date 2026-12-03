package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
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
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Home screen — the approved Neon mockup, live.
 *
 * - Sidebar: SC logo, Home / IPTV / Apps / Settings (Kids Mode replaces
 *   everything but Home + "Exit Kids Mode"), weather widget (static 24°,
 *   city from prefs — v1 has no weather API).
 * - Top bar: live clock (digital or analog per Personalization) + date.
 * - Hero: programmatic night-city skyline + "Explore now" (opens Apps).
 * - Quick Access = favorites row (defaults: IPTV, YouTube, Netflix,
 *   Prime Video when installed).
 * - Installed Apps row + Dynamic Wallpapers card (cycles wallpaper level).
 * - Bottom bar: Select / OK / Back hints + Manage Apps.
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
 * app when the user chose it. The on-screen Home item scrolls to top and
 * clears any open screen. See Settings > "Switch launcher" for the way back.
 */
class MainActivity : AppCompatActivity(), RemoteBus.Listener, LauncherServer.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var wallpaper: WallpaperView
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private lateinit var analogClock: AnalogClockView
    private lateinit var contentScroll: View
    private lateinit var quickRow: RecyclerView
    private lateinit var appsRow: RecyclerView
    private lateinit var recentRow: RecyclerView
    private lateinit var recentTitle: View
    private lateinit var heroCard: View
    private lateinit var sidebar: LinearLayout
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

    /**
     * Remote navigation (physical remote AND phone keys, which MainActivity
     * routes through here as synthetic key events — one mapping for both).
     * Up/Down = between sections, Left/Right = between items in a section,
     * Left from a row's first item = sidebar, Right from the sidebar =
     * back to the rows. Move mode keeps its own Left/Right handling, so
     * section navigation is skipped while it is active. Dialogs (NeonMenu)
     * have their own window and never reach this method.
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
     * is gone (uninstalled / hidden), restore falls back to the first item
     * of the same section, then to the hero — never a crash, never a
     * focus-less screen.
     */
    private data class FocusState(
        val section: String, // "sidebar" | "hero" | "quick" | "recent" | "apps" | "card" | "bottom"
        val position: Int = 0,
        val pkg: String? = null,
        val viewId: Int = 0
    )
    private var savedFocus: FocusState? = null
    /** Last content focus, so Right from the sidebar returns to the rows. */
    private var lastContentFocus: FocusState? = null
    private var lastSidebarId: Int = R.id.navHome

    private val sidebarIds = setOf(
        R.id.navHome, R.id.navIptv, R.id.navApps,
        R.id.navFavorites, R.id.navQuick, R.id.navSettings
    )

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // App installed/removed/uninstalled -> refresh rows.
            if (intent?.action in listOf(
                    Intent.ACTION_PACKAGE_ADDED,
                    Intent.ACTION_PACKAGE_REMOVED,
                    Intent.ACTION_PACKAGE_REPLACED
                )
            ) {
                refreshRows()
                // App installed/removed: the focused tile may be gone;
                // restoreFocus falls back to the same section's first item.
                contentScroll.post { restoreFocus() }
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
        contentScroll = findViewById(R.id.contentScroll)
        quickRow = findViewById(R.id.quickRow)
        appsRow = findViewById(R.id.appsRow)
        recentRow = findViewById(R.id.recentRow)
        recentTitle = findViewById(R.id.recentTitle)
        heroCard = findViewById(R.id.heroCard)
        sidebar = findViewById(R.id.sidebar)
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

        quickRow.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        appsRow.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        recentRow.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)

        // Sidebar navigation.
        findViewById<View>(R.id.navHome).apply {
            isSelected = true
            setOnClickListener { goHome() }
        }
        findViewById<View>(R.id.navIptv).setOnClickListener { openIptv() }
        findViewById<View>(R.id.navApps).setOnClickListener { openApps() }
        findViewById<View>(R.id.navFavorites).setOnClickListener { focusFavorites() }
        findViewById<View>(R.id.navQuick).setOnClickListener { openQuickControl() }
        findViewById<View>(R.id.navSettings).setOnClickListener { openSettings() }
        findViewById<View>(R.id.quickControlCard).setOnClickListener { openQuickControl() }
        findViewById<View>(R.id.exploreBtn).setOnClickListener { openApps() }
        findViewById<View>(R.id.wallpaperCard).setOnClickListener { cycleWallpaper() }
        findViewById<View>(R.id.manageAppsHint).setOnClickListener { openSettingsManage() }
        FocusHelper.attach(findViewById(R.id.manageAppsHint), 12f)

        // Record every focus change: this is what makes exact focus
        // restore possible when the user returns from an opened app.
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            newFocus?.let { recordFocus(it) }
        }

        // Hero carousel dots (decorative in v1 — one hero, dots show position).
        val dots = findViewById<LinearLayout>(R.id.heroDots)
        repeat(6) { i ->
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(14, 14).apply {
                    marginStart = 8; marginEnd = 8
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (i == 0) Color.parseColor("#00D4FF") else 0xFF5A6B9A.toInt())
                }
            }
            dots.addView(dot)
        }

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
        // Focus restore runs after layout: adapters were just rebuilt, so
        // the target view only exists once the rows have been laid out.
        contentScroll.post { restoreFocus() }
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

    // ---------------- RemoteBus (phone remote) ----------------

    override fun onRemoteKey(key: String) {
        resetIdleTimer() // phone-remote keys count as activity too
        // Direction keys are re-dispatched as real key events so the phone
        // remote follows EXACTLY the same section navigation as the
        // physical remote (dispatchKeyEvent above). OK/Back keep their
        // direct actions: OK clicks the focused view, Back goes back.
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
            // Rebuilding the rows destroys the focused tile's view: restore
            // focus to the same element (or its fallback) so the screen is
            // never left focus-less after a phone-driven change.
            contentScroll.post { restoreFocus() }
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
        // Menu transparency: sidebar background alpha.
        val alpha = (prefs.menuTransparency * 255 / 100).coerceIn(0, 255)
        sidebar.background?.mutate()?.alpha = alpha
        // City (static 24° in v1 — no weather API). The stored value stays
        // the English name; only the DISPLAY name is localized.
        weatherCity.text = cityDisplayName(prefs.city)
        topWeatherCity.text = cityDisplayName(prefs.city)
        weatherTemp.text = "24°"
        topWeatherTemp.text = "24°"
        updateClock()
        applySectionOrder()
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

    /** Reorder the home rows per Personalization > Section order. */
    private fun applySectionOrder() {
        // The content column is a fixed LinearLayout; reordering is done by
        // re-attaching its section views in the stored order. Sections are
        // identified by tags set in code below (first run only).
        val content = (contentScroll as? android.view.ViewGroup)?.getChildAt(0)
            as? LinearLayout ?: return
        // Tag sections once.
        if (content.getChildAt(0)?.tag == null) {
            content.getChildAt(0).tag = "topbar"
            content.getChildAt(1).tag = "hero"
            content.getChildAt(2).tag = "quickTitle"
            content.getChildAt(3).tag = "quick"
            content.getChildAt(4).tag = "recentTitle"
            content.getChildAt(5).tag = "recent"
            content.getChildAt(6).tag = "appsSection"
        }
        val byTag = mutableMapOf<String, View>()
        for (i in 0 until content.childCount) {
            val v = content.getChildAt(i)
            (v.tag as? String)?.let { byTag[it] = v }
        }
        val order = listOf("topbar") + prefs.sectionOrder.map {
            when (it) {
                "hero" -> listOf("hero")
                // Recent travels with Quick Access (favorites).
                "quick" -> listOf("quickTitle", "quick", "recentTitle", "recent")
                "apps" -> listOf("appsSection")
                "wallpapers" -> emptyList() // wallpapers card lives inside appsSection
                else -> emptyList()
            }
        }.flatten()
        content.removeAllViews()
        for (tag in order) byTag[tag]?.let { content.addView(it) }
        // Any leftover section (should not happen) goes back at the end.
        for ((tag, v) in byTag) if (tag !in order) content.addView(v)
    }

    // ---------------- Kids Mode UI ----------------

    private fun applyKidsModeUi() {
        // Sidebar: only Home + Exit Kids Mode. Settings/IPTV/Apps hidden.
        findViewById<View>(R.id.navIptv).visibility = View.GONE
        findViewById<View>(R.id.navApps).visibility = View.GONE
        findViewById<View>(R.id.navFavorites).visibility = View.GONE
        findViewById<View>(R.id.navQuick).visibility = View.GONE
        findViewById<View>(R.id.navSettings).visibility = View.GONE
        findViewById<View>(R.id.manageAppsHint).visibility = View.GONE
        findViewById<View>(R.id.wallpaperCard).visibility = View.GONE
        findViewById<View>(R.id.quickControlCard).visibility = View.GONE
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
        findViewById<View>(R.id.manageAppsHint).visibility = View.VISIBLE
        findViewById<View>(R.id.wallpaperCard).visibility = View.VISIBLE
        findViewById<View>(R.id.quickControlCard).visibility = View.VISIBLE
        sidebar.findViewWithTag<View>("exitKids")?.let { sidebar.removeView(it) }
    }

    // ---------------- Rows ----------------

    private fun refreshRows() {
        val iconSizePx = when (prefs.iconSize) {
            "small" -> 52
            "large" -> 84
            else -> 68
        }
        val density = resources.displayMetrics.density
        val iconPx = (iconSizePx * density).toInt()
        val fontScale = prefs.fontScale()

        val visible = if (prefs.kidsMode) {
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else repo.loadVisible()

        // Quick Access = favorites (in Kids Mode: allowed apps only).
        val favorites = if (prefs.kidsMode) visible
        else repo.loadFavorites().filter { it.packageName in visible.map { v -> v.packageName } }
        quickRow.adapter = QuickAdapter(favorites, iconPx, fontScale, ::launchGated, ::openTileMenu)
        appsRow.adapter = AppsRowAdapter(visible, favorites, iconPx, fontScale, ::launchGated, ::openTileMenu)

        // Recent row: recently used apps, most recent first, max 8.
        // In Kids Mode only allowed apps appear.
        val recents = if (prefs.kidsMode) {
            repo.loadRecent().filter { it.packageName in prefs.kidsAllowed }
        } else repo.loadRecent()
        if (recents.isEmpty()) {
            recentTitle.visibility = View.GONE
            recentRow.visibility = View.GONE
        } else {
            recentTitle.visibility = View.VISIBLE
            recentRow.visibility = View.VISIBLE
            recentRow.adapter = RecentAdapter(recents, iconPx, fontScale, ::launchGated, ::openTileMenu)
        }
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

    /** Favorites fast access: scroll to the Quick Access row and focus its first tile. */
    private fun focusFavorites() {
        (contentScroll as? android.widget.ScrollView)?.smoothScrollTo(0, 0)
        if (!focusTile(quickRow, 0)) {
            Toast.makeText(this, getString(R.string.toast_no_favorites), Toast.LENGTH_LONG).show()
        }
    }
    private fun openSettingsManage() =
        startActivity(Intent(this, SettingsActivity::class.java).putExtra("section", "manage"))

    private fun cycleWallpaper() {
        val next = when (prefs.wallpaperLevel) {
            "neon" -> "cinematic"
            "cinematic" -> "black"
            "black" -> "neon"
            else -> "neon"
        }
        prefs.wallpaperLevel = next
        applyPersonalization()
        val levelLabel = getString(
            when (next) {
                "cinematic" -> R.string.wallpaper_cinematic
                "black" -> R.string.wallpaper_black
                else -> R.string.wallpaper_neon
            }
        )
        Toast.makeText(this, getString(R.string.toast_wallpaper, levelLabel), Toast.LENGTH_SHORT).show()
    }

    /** On-screen Home: scroll to top, clear move mode, focus the hero. */
    private fun goHome() {
        cancelMoveMode()
        (contentScroll as? android.widget.ScrollView)?.smoothScrollTo(0, 0)
        heroCard.requestFocus()
    }

    // ---------------- Remote navigation model ----------------
    //
    // Up / Down = between SECTIONS (hero -> Quick Access -> Recent ->
    // Installed Apps -> bottom bar). Left / Right = between ITEMS inside
    // a section. Left from a row's first item = sidebar; Right from the
    // sidebar = back to the rows (last content focus). OK opens the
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
            "hero" -> {
                savedFocus = FocusState("hero")
                lastContentFocus = savedFocus
            }
            "quick", "recent", "apps" -> {
                val tag = view.tag as? String
                val pkg = tag?.takeIf { it.startsWith("app:") }?.removePrefix("app:")
                val state = FocusState(section, positionInRow(view), pkg)
                savedFocus = state
                lastContentFocus = state
            }
            "card", "bottom" -> {
                val state = FocusState(section, 0, null, view.id)
                savedFocus = state
                lastContentFocus = state
            }
            else -> { /* clock, dots, etc.: not restorable, keep previous */ }
        }
    }

    /** Which home-screen section contains [view] (walks up the parents). */
    private fun sectionOf(view: View): String {
        var v: View? = view
        while (v != null) {
            when (v.id) {
                R.id.sidebar -> return "sidebar"
                R.id.heroCard -> return "hero"
                R.id.quickRow -> return "quick"
                R.id.recentRow -> return "recent"
                R.id.appsRow -> return "apps"
                R.id.wallpaperCard, R.id.quickControlCard -> return "card"
                R.id.manageAppsHint -> return "bottom"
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

    /** Up/Down: move between sections, keeping the column position. */
    private fun navigateVertical(dir: Int): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        val section = sectionOf(focused)
        if (section == "sidebar") return false // default: between nav items
        val pos = positionInRow(focused)
        val order = mutableListOf("hero", "quick")
        if (recentRow.visibility == View.VISIBLE) order += "recent"
        order += "apps"
        order += "bottom"
        val idx = when (section) {
            "hero" -> 0
            "quick" -> 1
            "recent" -> order.indexOf("recent")
            "apps", "card" -> order.indexOf("apps")
            "bottom" -> order.lastIndex
            else -> return false
        }
        val target = idx + dir
        if (target !in order.indices) {
            // Up from the hero goes to the sidebar; Down past the bottom
            // bar goes nowhere.
            if (dir < 0 && section == "hero") {
                findViewById<View>(lastSidebarId)?.requestFocus()
                return true
            }
            return false
        }
        return when (order[target]) {
            "hero" -> { heroCard.requestFocus(); true }
            "quick" -> focusTile(quickRow, pos)
            "recent" -> focusTile(recentRow, pos)
            "apps" -> focusTile(appsRow, pos)
            "bottom" -> {
                findViewById<View>(R.id.manageAppsHint)?.requestFocus(); true
            }
            else -> false
        }
    }

    /** Left: previous item in the row, or the sidebar from the first item. */
    private fun navigateLeft(): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        return when (sectionOf(focused)) {
            "sidebar" -> false // already at the left edge
            "hero" -> {
                findViewById<View>(lastSidebarId)?.requestFocus(); true
            }
            "quick", "recent", "apps" -> {
                if (positionInRow(focused) > 0) false // default: previous tile
                else {
                    findViewById<View>(lastSidebarId)?.requestFocus(); true
                }
            }
            "card" -> {
                // Cards sit right of the apps row: Left goes into that row.
                focusTile(appsRow, (appsRow.adapter?.itemCount ?: 1) - 2)
            }
            "bottom" -> {
                findViewById<View>(lastSidebarId)?.requestFocus(); true
            }
            else -> false
        }
    }

    /** Right: next item in the row, or back to the rows from the sidebar. */
    private fun navigateRight(): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        if (sectionOf(focused) != "sidebar") return false // default: next tile
        return when (val target = lastContentFocus) {
            null -> focusTile(quickRow, 0)
            else -> when (target.section) {
                "quick" -> focusTile(quickRow, target.position)
                "recent" -> focusTile(recentRow, target.position)
                "apps" -> focusTile(appsRow, target.position)
                "hero" -> { heroCard.requestFocus(); true }
                "card" -> {
                    findViewById<View>(target.viewId)?.requestFocus() ?: false
                }
                "bottom" -> {
                    findViewById<View>(R.id.manageAppsHint)?.requestFocus(); true
                }
                else -> focusTile(quickRow, 0)
            }
        }
    }

    /**
     * Restore focus EXACTLY where the user left it (same section +
     * position + package). Called on every resume, after the rows are
     * rebuilt. Fallbacks, in order: same package elsewhere in the
     * section -> same position -> first item of the same section ->
     * hero. Never a crash, never a focus-less screen.
     */
    private fun restoreFocus() {
        val state = savedFocus
        if (state == null) {
            heroCard.requestFocus() // first launch: hero is the entry point
            return
        }
        when (state.section) {
            "sidebar" -> {
                val target = findViewById<View>(state.viewId)
                    ?.takeIf { it.visibility == View.VISIBLE }
                    ?: findViewById<View>(R.id.navHome)
                target?.requestFocus() ?: heroCard.requestFocus()
            }
            "hero" -> heroCard.requestFocus()
            "quick", "recent", "apps" -> {
                val row = when (state.section) {
                    "quick" -> quickRow
                    "recent" -> recentRow
                    else -> appsRow
                }
                val items = sectionItems(state.section)
                val pos = when {
                    state.pkg != null && items.indexOf(state.pkg) >= 0 ->
                        items.indexOf(state.pkg)
                    state.position < items.size -> state.position
                    items.isNotEmpty() -> 0
                    else -> -1
                }
                if (pos < 0 || !focusTile(row, pos)) heroCard.requestFocus()
            }
            "card" -> {
                findViewById<View>(state.viewId)
                    ?.takeIf { it.visibility == View.VISIBLE }
                    ?.requestFocus() ?: heroCard.requestFocus()
            }
            "bottom" -> {
                findViewById<View>(R.id.manageAppsHint)?.requestFocus()
                    ?: heroCard.requestFocus()
            }
        }
    }

    /** Package names in a home section, in row order (for restore lookup). */
    private fun sectionItems(section: String): List<String> {
        val visible = if (prefs.kidsMode) {
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else repo.loadVisible()
        return when (section) {
            "quick" -> if (prefs.kidsMode) visible.map { it.packageName }
            else repo.loadFavorites()
                .filter { it.packageName in visible.map { v -> v.packageName } }
                .map { it.packageName }
            "recent" -> repo.loadRecent()
                .filter { if (prefs.kidsMode) it.packageName in prefs.kidsAllowed else true }
                .map { it.packageName }
            else -> visible.map { it.packageName }
        }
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
        entries += NeonMenu.Entry(getString(R.string.menu_move)) { startMoveMode(app) }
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
        moveTarget = app
        moveList = repo.loadVisible().toMutableList()
        moveHint.visibility = View.VISIBLE
        Toast.makeText(this, getString(R.string.toast_move_mode), Toast.LENGTH_LONG).show()
    }

    private fun cancelMoveMode() {
        moveTarget = null
        moveHint.visibility = View.GONE
    }

    private fun confirmMoveMode() {
        moveTarget?.let {
            prefs.appOrder = moveList.map { a -> a.packageName }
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
                        appsRow.adapter = AppsRowAdapter(
                            moveList, repo.loadFavorites(), 68, prefs.fontScale(), ::launchGated, ::openTileMenu
                        )
                        appsRow.scrollToPosition(idx - 1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (idx in 0 until moveList.size - 1) {
                        moveList.add(idx + 1, moveList.removeAt(idx))
                        appsRow.adapter = AppsRowAdapter(
                            moveList, repo.loadFavorites(), 68, prefs.fontScale(), ::launchGated, ::openTileMenu
                        )
                        appsRow.scrollToPosition(idx + 1)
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
            label.textSize = 19f * fontScale
            star.visibility = View.VISIBLE
            h.view.tag = "app:${app.packageName}"
            FocusHelper.attach(h.view)
            h.view.setOnClickListener { onClick(app) }
            h.view.setOnLongClickListener { onLongPress(app); true }
        }
    }

    private class AppsRowAdapter(
        private val items: List<AppInfo>,
        private val favorites: List<AppInfo>,
        private val iconPx: Int,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<AppsRowAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app_tile, parent, false)
            return VH(v)
        }
        override fun getItemCount() = items.size + 1 // + "+" tile
        override fun onBindViewHolder(h: VH, position: Int) {
            val icon = h.view.findViewById<ImageView>(R.id.appIcon)
            val textIcon = h.view.findViewById<TextView>(R.id.appTextIcon)
            val label = h.view.findViewById<TextView>(R.id.appLabel)
            val lock = h.view.findViewById<TextView>(R.id.lockBadge)
            if (position == items.size) {
                // "+" tile -> full Apps grid.
                icon.visibility = View.GONE
                textIcon.visibility = View.VISIBLE
                textIcon.text = "+"
                label.text = h.view.context.getString(R.string.all_apps)
                label.textSize = 15f * fontScale
                lock.visibility = View.GONE
                h.view.tag = "plus"
                FocusHelper.attach(h.view)
                h.view.setOnClickListener {
                    h.view.context.startActivity(
                        Intent(h.view.context, AppsActivity::class.java)
                    )
                }
                return
            }
            val app = items[position]
            if (app.icon != null) {
                icon.setImageDrawable(app.icon); icon.visibility = View.VISIBLE
                textIcon.visibility = View.GONE
            } else {
                icon.visibility = View.GONE
                textIcon.visibility = View.VISIBLE
                textIcon.text = app.label.take(1).uppercase(Locale.getDefault())
            }
            icon.layoutParams.width = iconPx; icon.layoutParams.height = iconPx
            label.text = app.label
            label.textSize = 15f * fontScale
            lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            h.view.tag = "app:${app.packageName}"
            FocusHelper.attach(h.view)
            h.view.setOnClickListener { onClick(app) }
            h.view.setOnLongClickListener { onLongPress(app); true }
        }
    }

    /** Recent row: same tile as Installed Apps, no "+" tile. */
    private class RecentAdapter(
        private val items: List<AppInfo>,
        private val iconPx: Int,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app_tile, parent, false)
            return VH(v)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            val icon = h.view.findViewById<ImageView>(R.id.appIcon)
            val textIcon = h.view.findViewById<TextView>(R.id.appTextIcon)
            val label = h.view.findViewById<TextView>(R.id.appLabel)
            val lock = h.view.findViewById<TextView>(R.id.lockBadge)
            if (app.icon != null) {
                icon.setImageDrawable(app.icon); icon.visibility = View.VISIBLE
                textIcon.visibility = View.GONE
            } else {
                icon.visibility = View.GONE
                textIcon.visibility = View.VISIBLE
                textIcon.text = app.label.take(1).uppercase(Locale.getDefault())
            }
            icon.layoutParams.width = iconPx; icon.layoutParams.height = iconPx
            label.text = app.label
            label.textSize = 15f * fontScale
            lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            h.view.tag = "app:${app.packageName}"
            FocusHelper.attach(h.view)
            h.view.setOnClickListener { onClick(app) }
            h.view.setOnLongClickListener { onLongPress(app); true }
        }
    }
}
