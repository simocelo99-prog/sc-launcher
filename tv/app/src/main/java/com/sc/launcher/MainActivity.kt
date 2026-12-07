package com.sc.launcher

import android.app.AlarmManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.DateFormatSymbols
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Home screen (v1.3 redesign) — full-screen photo wallpaper, nothing
 * translucent over it except the bottom dock scrim.
 *
 * - Top bar: compact "Setting" pill (top-left, opens SettingsActivity) ·
 *   live clock (digital or analog per Personalization) + date + Hijri
 *   date under the Gregorian date (v1.4.0, from the same Aladhan
 *   response as the prayer times) + next-prayer countdown + weather
 *   (live Cairo temperature + condition icon from Open-Meteo, v1.3.8),
 *   top-right.
 * - ONE wide bottom dock row of small tiles = ALL visible apps on a
 *   translucent dark-navy strip, in the user's custom order
 *   (v1.3.4 — favorites are ★-marked but no longer jump to the front;
 *   first run is favorites first, then the rest alphabetically). The dock
 *   scrolls horizontally; same tile component as v1 (icon + label,
 *   Neon focus frame).
 * - NO hero banner, NO persistent sidebar, NO persistent bottom hints
 *   bar, NO other rows on the home screen. Installed Apps live in
 *   AppsActivity (full grid, Recent row on top); wallpapers live in
 *   Settings > Theme Store / Personalization; Quick Control lives in
 *   the sidebar overlay.
 * - Sidebar = OVERLAY (opaque dark navy panel + dim backdrop): OK on
 *   the Setting pill opens it (v1.3.2 — Left from the dock's first tile
 *   used to open it too, but that was removed: Left now simply does
 *   nothing there); Right returns to the dock; Back closes it. In Kids
 *   Mode it shows only Home + "Exit Kids Mode".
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

    companion object {
        /**
         * v1.4.15 one-shot MENU handoff from SettingsActivity: Settings
         * has no app tile of its own, so its MENU key sets this flag
         * and finishes — onResume below opens the first dock tile's
         * real options menu (see [openFallbackTileMenu]). Consumed
         * on the next resume; survives recreate() (language change)
         * because it lives on the companion, not the instance.
         */
        var pendingFirstTileMenu = false

        /**
         * v1.4.21 RESUME UPDATE CHECK timings (see [scheduleResumeUpdateCheck]):
         * - RESUME_UPDATE_CHECK_DELAY_MS: how soon after returning home a
         *   due check fires (~15 s — home has settled, no dialog pops).
         * - UPDATE_CHECK_DEBOUNCE_MS: at most one automatic check per
         *   5 min of wall-clock time (the launch check counts too).
         * - UPDATE_CHECK_FAILED_RETRY_MS: a FAILED check is retried
         *   after ~5 min instead of waiting a full interval.
         * - UPDATE_CHECK_INTERVAL_MS: gap after a successful check
         *   (up-to-date or update found) — 30 min, as before.
         */
        private const val RESUME_UPDATE_CHECK_DELAY_MS = 15_000L
        private const val UPDATE_CHECK_DEBOUNCE_MS = 5 * 60_000L
        private const val UPDATE_CHECK_FAILED_RETRY_MS = 5 * 60_000L
        private const val UPDATE_CHECK_INTERVAL_MS = 30 * 60_000L
    }

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository

    /**
     * v1.4.18 PIN GATE for lock changes: the tile menu never locks or
     * unlocks an app directly — it opens KidsPinActivity ("lock_app" /
     * "remove_lock"), which verifies the parent PIN first and only
     * then changes the lock, returning RESULT_OK. A wrong PIN (or
     * Back) leaves the lock exactly as it was. Refresh on success.
     */
    private val lockPinLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) refreshRows()
        }

    private fun requestLockChange(app: AppInfo, lock: Boolean) {
        lockPinLauncher.launch(
            Intent(this, KidsPinActivity::class.java)
                .putExtra("mode", if (lock) "lock_app" else "remove_lock")
                .putExtra("package", app.packageName)
                .putExtra("label", app.label)
        )
    }
    private lateinit var wallpaper: WallpaperView
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private lateinit var analogClock: AnalogClockView
    private lateinit var dockRow: RecyclerView
    private lateinit var sidebar: LinearLayout
    private lateinit var sidebarOverlay: View
    private lateinit var dockStrip: View
    private lateinit var sidebarScroll: View
    private lateinit var overlayDim: View
    private lateinit var settingPill: View
    private lateinit var updateBadge: View
    /** v1.4.3 UPDATE BANNER: small home notification card (see
     * activity_main.xml) — shown only by the resume re-check. */
    private lateinit var updateBanner: View
    /** View that had focus before the banner took it (BACK on the
     * banner returns focus here). */
    private var bannerPreviousFocus: View? = null
    // v1.4.0 SEARCH: top-bar Search pill — OK opens AppSearchActivity.
    private lateinit var searchPill: View
    private lateinit var moveHint: TextView
    private lateinit var weatherTemp: TextView
    private lateinit var weatherCity: TextView
    private lateinit var weatherIcon: TextView
    // v1.4.0 3-DAY FORECAST (hook): container in the sidebar weather
    // card (activity_main.xml) that applyWeather() fills with one
    // non-focusable row per cached forecast day.
    private lateinit var forecastContainer: LinearLayout
    private lateinit var topWeatherTemp: TextView
    private lateinit var topWeatherCity: TextView
    private lateinit var topWeatherIcon: TextView
    private lateinit var prayerCountdownView: TextView
    private lateinit var hijriDateView: TextView

    /** v1.4.0 NEXT-PRAYER COUNTDOWN: non-interactive "next prayer in
     * H:MM" under the clock (see PrayerCountdown) — reuses the v1.3.8
     * cached Aladhan times, shows nothing until real times are
     * cached. Started in onResume, stopped in onPause. */
    private val prayerCountdown = PrayerCountdown()

    /** v1.4.0 HIJRI DATE: non-interactive Hijri date under the
     * Gregorian date (see HijriDateDisplay) — reuses the SAME v1.3.8
     * cached Aladhan response (date.hijri), shows nothing until a
     * real Hijri date is cached. Started in onResume, stopped in
     * onPause. */
    private val hijriDate = HijriDateDisplay()

    private val clockHandler = Handler(Looper.getMainLooper())
    private val twinkleHandler = Handler(Looper.getMainLooper())
    private val idleHandler = Handler(Looper.getMainLooper())
    private val updateCheckHandler = Handler(Looper.getMainLooper())
    private val weatherHandler = Handler(Looper.getMainLooper())

    /** True while a weather fetch is in flight (guards double fetches). */
    private var weatherFetchInFlight = false

    /** Latest available update, if a check found one (drives the badge). */
    private var pendingUpdate: UpdateChecker.UpdateInfo? = null

    /** v1.4.21 RESUME UPDATE CHECK — replaces the old v1.3.6 30-min
     * postDelayed loop. The old loop re-armed a fresh 30 min on EVERY
     * onResume and onPause cancelled it, so any app launch, Settings
     * visit, PIN screen or Quick Control reset the clock and a release
     * that landed while the TV was on was only noticed at the next
     * process launch (or a manual check). The new check is TIME-based:
     * the last automatic check (wall-clock, in SharedPreferences —
     * see Prefs.lastUpdateCheckMillis) decides when the next one is
     * due, so leaving home and coming back never resets the schedule.
     * - onResume schedules a check ~15 s after returning home when
     *   one is due (or at its due time when the last check was
     *   recent), debounced to at most one automatic check per 5 min
     *   (the launch check counts — it records its time too, so the
     *   resume check never fires twice right after launch).
     * - A FAILED check is retried after ~5 min instead of 30 min
     *   (failures used to stay invisible until the next 30-min slot).
     * - A successful check (up-to-date or update found) waits 30 min.
     * - Badge + banner only, NEVER a dialog from this path; Kids Mode
     *   suppresses it like every other automatic check. No background
     *   service, no WorkManager — Handler only, while home is visible. */
    private val resumeUpdateCheck = Runnable {
        if (isFinishing || !prefs.autoUpdateCheck || prefs.kidsMode) return@Runnable
        val now = System.currentTimeMillis()
        val last = prefs.lastUpdateCheckMillis
        if (last != 0L && now - last < UPDATE_CHECK_DEBOUNCE_MS) {
            // A check ran very recently (e.g. the launch check fired
            // after this resume check was scheduled) — wait for the
            // next due time instead of checking twice.
            scheduleResumeUpdateCheck()
            return@Runnable
        }
        runUpdateCheck(showDialog = false)
    }

    /** Schedules the next resume update check from the stored
     * last-check time (never a fresh 30-min delay per resume):
     * overdue (or never checked) -> ~15 s after resume; otherwise
     * exactly when due (last + 30 min, or last + 5 min after a
     * failure). onPause still drops the pending callback — the next
     * onResume recomputes from the same stored time, so the schedule
     * survives leaving home. */
    private fun scheduleResumeUpdateCheck() {
        if (!prefs.autoUpdateCheck || prefs.kidsMode) return
        updateCheckHandler.removeCallbacks(resumeUpdateCheck)
        val interval = if (prefs.lastUpdateCheckFailed) {
            UPDATE_CHECK_FAILED_RETRY_MS
        } else {
            UPDATE_CHECK_INTERVAL_MS
        }
        val last = prefs.lastUpdateCheckMillis
        val dueIn = if (last == 0L) 0L else last + interval - System.currentTimeMillis()
        val delay = dueIn.coerceIn(RESUME_UPDATE_CHECK_DELAY_MS, interval)
        updateCheckHandler.postDelayed(resumeUpdateCheck, delay)
    }
    private var twinklePhase = 0f

    /**
     * PERFORMANCE (v1.3.2): ONE dock adapter for the life of this
     * activity — refreshRows() updates its list in place instead of
     * building a new adapter (and new ViewHolders) on every refresh.
     * It is recreated only when an appearance input changes (icon size /
     * font scale / icon shape / style / accent / Performance Mode —
     * tracked in [dockAdapterSignature]), because holders bake those
     * into their layout sizes and focus drawables at creation.
     */
    private var dockAdapter: QuickAdapter? = null
    private var dockAdapterSignature: String? = null
    /** True while the first (background) dock load is still in flight. */
    private var dockLoadPending = false

    /** Clock formats, cached (SimpleDateFormat allocs every second before). */
    private var clockLocale: Locale? = null
    private var timeFormat: SimpleDateFormat? = null
    private var dateFormat: SimpleDateFormat? = null
    /** Font scale the clock text sizes were last set for (-1 = never). */
    private var lastClockFontScale: Float = -1f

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
     * OK on the Setting pill = sidebar overlay, Right from the sidebar
     * = back to the dock. Move mode keeps its own Left/Right handling,
     * so section navigation is skipped while it is active. Dialogs
     * (NeonMenu) have their own window and never reach this method.
     *
     * Direction keys go through [handleDirection]: the explicit
     * navigate* functions answer first; when they decline, a PHYSICAL
     * key is left to the framework's default focus movement, while a
     * SYNTHETIC phone key gets the same movement via
     * RemoteBus.moveFocus() (v1.3.2 — synthetic events never trigger
     * the framework's default movement, so phone Right/Down used to
     * silently do nothing).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            resetIdleTimer()
            // v1.4.19: select/back blips for the physical remote
            // (never consumes — the key still flows on). Runs first
            // so it also fires on the early returns below (move-mode
            // confirm, menu open).
            ToneSounds.onDispatchKeyDown(this, event)
            // v1.4.8 MENU (see openFocusedTileOptions): KEYCODE_MENU
            // is intercepted HERE, before super.dispatchKeyEvent —
            // the only previous handler was Activity.onKeyDown, whose
            // MENU branch fired only when the focused view itself
            // carried an "app:" tag, and on the hardware path
            // PhoneWindow then swallows the key silently (its
            // onKeyDown returns true after a failed options-panel
            // prepare, with no menu ever shown). Intercepting here
            // covers the physical remote and the phone remote
            // (dispatchSyntheticKey) identically, and the key never
            // reaches the window's silent swallow.
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (openFocusedTileOptions()) return true
            }
            if (moveTarget == null) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (handleDirection(event.keyCode)) return true
                }
            } else {
                // MOVE MODE (v1.3.5): OK must CONFIRM the move. A focused,
                // clickable dock tile consumes DPAD_CENTER in View.onKeyDown
                // before Activity.onKeyDown ever runs, so the confirm branch
                // there was dead code — a held OK fired long-press -> tile
                // menu, a quick OK fired performClick -> launchGated and
                // abandoned the move. Intercept here, before the view
                // hierarchy sees the key.
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        confirmMoveMode(); return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * True while a phone-remote key is being re-dispatched as a synthetic
     * key event (see [dispatchSyntheticKey]). Physical-remote keys arrive
     * with this false. Main-thread only, set and cleared synchronously
     * around the dispatch, so it can never leak into a physical key.
     */
    private var syntheticKeyDispatch = false

    /** True while this activity is the resumed (foreground) activity. */
    private var launcherResumed = false

    /** Uptime (ms) of the last HOME intent — double-press Home
     * detection for quick-switch (v1.4.0, see onNewIntent). */
    private var lastHomeIntentAt = 0L

    /** Re-dispatch a phone-remote direction key as a synthetic key event. */
    private fun dispatchSyntheticKey(keyCode: Int) {
        syntheticKeyDispatch = true
        try {
            dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        } finally {
            syntheticKeyDispatch = false
        }
    }

    /**
     * Direction-key handling, shared by the physical remote and the phone
     * remote. The explicit navigate* functions answer first. When they
     * decline ("default" focus movement), a PHYSICAL key is left to the
     * framework — returning false lets Android move focus itself, so the
     * fallback must NOT run or the focus would move twice. A SYNTHETIC
     * phone key never gets the framework's default movement (the event
     * was injected at the Activity level, not through the input
     * pipeline), so the same movement is done explicitly via
     * RemoteBus.moveFocus() (findFocus()?.focusSearch(direction)?
     * .requestFocus()). That is why phone Right/Down used to do
     * nothing: Right declined whenever the focus was not in the
     * sidebar, Down declined everywhere except top-bar -> dock, and the
     * declined key simply died. Down from a dock tile still correctly
     * does nothing — focusSearch finds nothing below the dock — while
     * Down inside the open sidebar now moves between nav items via the
     * same fallback. Left/Up get the fallback too, for symmetry.
     */
    private fun handleDirection(keyCode: Int): Boolean {
        val handled = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> navigateVertical(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> navigateVertical(1)
            KeyEvent.KEYCODE_DPAD_LEFT -> navigateLeft()
            KeyEvent.KEYCODE_DPAD_RIGHT -> navigateRight()
            else -> false
        }
        if (handled) return true
        if (!syntheticKeyDispatch) return false // physical remote: framework moves focus
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return false
        }
        return RemoteBus.moveFocus(window.decorView, direction)
    }

    /** Move mode: the app currently being moved with D-pad left/right. */
    private var moveTarget: AppInfo? = null
    private var moveList: MutableList<AppInfo> = mutableListOf()

    /** v1.4.5 DIGIT SHORTCUTS: true once the first-use hint toast has
     * been shown this activity lifetime — the hint is shown once per
     * session, never again (see handleDigitShortcut). */
    private var digitShortcutHintShown = false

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
        R.id.navHidden, R.id.navUpdate, R.id.navAbout,
        R.id.navQuick, R.id.navSysMenu, R.id.navSettings,
        R.id.navPrayer, R.id.navSystem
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
                AppRepository.invalidateCache()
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
        // v1.4.19: preload the navigation-sound sample so the first
        // dock move is heard, not lost to the async SoundPool load.
        ToneSounds.ensure(this)

        wallpaper = findViewById(R.id.wallpaper)
        clockTime = findViewById(R.id.clockTime)
        clockDate = findViewById(R.id.clockDate)
        dockRow = findViewById(R.id.dockRow)
        sidebar = findViewById(R.id.sidebar)
        sidebarOverlay = findViewById(R.id.sidebarOverlay)
        dockStrip = findViewById(R.id.dockStrip)
        sidebarScroll = findViewById(R.id.sidebarScroll)
        overlayDim = findViewById(R.id.overlayDim)
        settingPill = findViewById(R.id.settingPill)
        updateBadge = findViewById(R.id.updateBadge)
        updateBanner = findViewById(R.id.updateBanner)
        searchPill = findViewById(R.id.searchPill)
        moveHint = findViewById(R.id.moveModeHint)
        weatherTemp = findViewById(R.id.weatherTemp)
        weatherCity = findViewById(R.id.weatherCity)
        weatherIcon = findViewById(R.id.weatherIcon)
        forecastContainer = findViewById(R.id.forecastContainer)
        topWeatherTemp = findViewById(R.id.topWeatherTemp)
        topWeatherCity = findViewById(R.id.topWeatherCity)
        topWeatherIcon = findViewById(R.id.topWeatherIcon)
        prayerCountdownView = findViewById(R.id.prayerCountdown)
        hijriDateView = findViewById(R.id.hijriDate) // v1.4.0 HIJRI DATE (hook)

        analogClock = AnalogClockView(this).apply {
            // v1.4.16: 56dp — the analog clock lives inside the compact
            // top-right chip now (first child of the time row), so it
            // must stay small like the rest of the chip (was 110dp).
            layoutParams = LinearLayout.LayoutParams(56, 56)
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

        // Top bar: Setting pill opens the sidebar overlay (v1.3.2 —
        // the sidebar is reached ONLY from here; Settings itself is
        // an item inside the sidebar).
        settingPill.setOnClickListener { openSidebarOverlay() }
        FocusHelper.attach(settingPill, 16f)

        // v1.4.0 SEARCH (hook): the Search pill opens the app search
        // screen. The search logic itself lives in AppSearchActivity —
        // this is only the entry point.
        searchPill.setOnClickListener {
            startActivity(Intent(this, AppSearchActivity::class.java))
        }
        FocusHelper.attach(searchPill, 16f)

        // Update badge (v1.3.6): OK re-opens the update dialog for the
        // pending version. Focusable, same Neon frame as the pill.
        updateBadge.setOnClickListener { openUpdateDialogFromBadge() }
        FocusHelper.attach(updateBadge, 16f)

        // v1.4.3 UPDATE BANNER: OK opens the update dialog (the banner
        // hides first, so it never sits under the dialog); BACK
        // dismisses the banner and returns focus where it was. The
        // click listener is the OK path — exactly like the badge, so
        // the physical remote and the phone remote behave the same.
        // DPAD_DOWN needs no handler here: sectionOf() reports the
        // banner as "topbar", so navigateVertical moves to the dock.
        updateBanner.setOnClickListener { openUpdateDialogFromBanner() }
        FocusHelper.attach(updateBanner, 16f)
        updateBanner.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_BACK
            ) {
                dismissUpdateBannerView()
                true
            } else {
                false
            }
        }

        // Sidebar overlay navigation.
        findViewById<View>(R.id.navHome).apply {
            isSelected = true
            setOnClickListener { goHome() }
        }
        findViewById<View>(R.id.navIptv).setOnClickListener { openIptv() }
        findViewById<View>(R.id.navApps).setOnClickListener { openApps() }
        // v1.4.9 HIDDEN APPS: PIN-gated vault (see openHiddenApps) —
        // replaces the Favorites entry in this slot.
        findViewById<View>(R.id.navHidden).setOnClickListener { openHiddenApps() }
        // v1.4.10 APP UPDATES + ABOUT (see openUpdateFromSidebar /
        // openAboutDialog below). Both hidden in Kids Mode.
        findViewById<View>(R.id.navUpdate).setOnClickListener { openUpdateFromSidebar() }
        findViewById<View>(R.id.navAbout).setOnClickListener { openAboutDialog() }
        findViewById<View>(R.id.navQuick).setOnClickListener { openQuickControl() }
        // v1.4.23 SYSTEM QUICK MENU: the Sharp MENU equivalent
        // (Picture Mode / Sound Mode / Sleep Timer / Source / More).
        findViewById<View>(R.id.navSysMenu).setOnClickListener { openSystemQuickMenu() }
        // v1.3.8 PRAYER TIMES: opens the Cairo prayer-times panel.
        findViewById<View>(R.id.navPrayer).setOnClickListener { openPrayerTimes() }
        findViewById<View>(R.id.navSettings).setOnClickListener { openSettings() }
        // v1.4.7 SYSTEM SETTINGS: the TV's own Android Settings app.
        // v1.4.8: a submenu of the main sections (see
        // openSystemSettingsMenu), not a straight jump to the top level.
        findViewById<View>(R.id.navSystem).setOnClickListener { openSystemSettingsMenu() }

        // Record every focus change: this is what makes exact focus
        // restore possible when the user returns from an opened app.
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            newFocus?.let { recordFocus(it) }
        }

        onBackPressedDispatcher.addCallback(this, overlayBackCallback)

        // Keep the phone server alive + attach UI refresh listener.
        startService(Intent(this, LauncherServerService::class.java))
        ServerHub.ensure(this).listener = this

        // v1.4.0 ADHAN ALERT: (re-)schedule the next prayer-time alarm.
        // Idempotent (re-sets the same single alarm) and cheap — the
        // chain self-heals here on every launcher start, so an alarm
        // lost to a reboot, an update or a force-stop comes back.
        AdhanAlert.scheduleNext(this)

        // v1.4.3 MISSED-PRAYER FALLBACK: the PrayerCountdown 30 s tick
        // reports prayers that passed within the last 5 minutes and
        // nothing fired for — AdhanAlert.fireMissedPrayer dedupes via
        // adhanLastFired, so this only ever fires the banner the alarm
        // itself missed. The tick only runs while home is visible, so
        // the fallback can never fire over another app.
        prayerCountdown.onMissedPrayer = { key, time ->
            AdhanAlert.fireMissedPrayer(this, key, time)
        }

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
        // PERFORMANCE (v1.3.2): draw the shell (wallpaper + clock) FIRST,
        // then load the apps on a background thread and populate the dock
        // when ready — the first draw is never blocked on loadAll().
        loadDockAsync()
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
                if (!isFinishing) runUpdateCheck(showDialog = true)
            }, 3000)
        }
    }

    // ---------------- Update check + home badge (v1.3.6) ----------------
    //
    // Android TV has no notification shade, so an available update is
    // shown as a small gold pill in the top bar, next to the Setting
    // pill. It is driven by the SAME check as the launch-time dialog:
    // the launch check still shows the dialog (showDialog = true),
    // while the resume re-check (v1.4.21: ~15 s after returning
    // home when due, then every 30 min, home visible only) only
    // lights the badge and banner. Tapping the badge re-opens the dialog
    // for the pending version. No background service, no animation.
    // v1.4.7: the small banner (below) ALSO announces the update at
    // launch — once the launch dialog closes, never under it.

    /** One update check; [showDialog] = true only for the launch-time
     * check. Up-to-date / failed stays silent here, exactly as the old
     * auto check did (manual checks in Settings still toast). */
    private fun runUpdateCheck(showDialog: Boolean) {
        if (isFinishing) return
        UpdateChecker.check(this) { result ->
            if (isFinishing) return@check
            handleUpdateCheckResult(result, showDialog)
        }
    }

    private fun handleUpdateCheckResult(
        result: UpdateChecker.CheckResult,
        showDialog: Boolean
    ) {
        // v1.4.21: EVERY automatic check (launch check + resume check)
        // records its wall-clock time and outcome, so the resume check
        // can debounce (max one check per ~5 min) and retry a failure
        // after ~5 min instead of 30. Manual checks never reach here
        // (UpdateChecker.checkAndPrompt), so they are unaffected.
        prefs.lastUpdateCheckMillis = System.currentTimeMillis()
        prefs.lastUpdateCheckFailed = result is UpdateChecker.CheckResult.Failed
        if (!showDialog && launcherResumed && !isFinishing) {
            // Resume check done while still home — schedule the next
            // one (30 min, or 5 min after a failure). When paused, the
            // next onResume recomputes from the stored time instead,
            // so leaving home never resets the schedule.
            scheduleResumeUpdateCheck()
        }
        when (result) {
            is UpdateChecker.CheckResult.UpdateAvailable -> {
                pendingUpdate = result.info
                maybeShowUpdateBadge(result.info)
                if (showDialog) {
                    UpdateDialog.showAvailable(this, result.info, onLater = {
                        dismissUpdateBadge(result.info.versionCode ?: 0)
                    }, onDismiss = {
                        // v1.4.7: the banner ALSO announces the update
                        // at launch — but only once this dialog is
                        // gone, so the two never stack. "Later" already
                        // recorded the version as dismissed (see
                        // onLater above), so the banner's own dismissed
                        // guard skips it then; Back / an aborted
                        // download leaves the banner as the persistent
                        // way back to the dialog. If the user pressed
                        // Update and the install was cancelled, the
                        // banner is likewise the way back; if the
                        // install proceeds, the next launch is
                        // UpToDate and clears the banner state.
                        maybeShowUpdateBanner(result.info)
                    })
                } else {
                    // v1.4.3: the resume re-check never pops a dialog —
                    // it shows the small banner instead.
                    maybeShowUpdateBanner(result.info)
                }
            }
            is UpdateChecker.CheckResult.UpToDate -> {
                // Installed is the latest: any stored badge state is
                // stale (update applied) — clear it so the NEXT version
                // can badge again.
                pendingUpdate = null
                updateBadge.visibility = View.GONE
                syncSidebarUpdateDot()
                prefs.lastShownUpdateCode = 0
                prefs.dismissedUpdateCode = 0
                // v1.4.3: same for the banner — hide it and clear its
                // shown-code so the next version can banner again.
                updateBanner.visibility = View.GONE
                prefs.updateBannerShownCode = 0
            }
            is UpdateChecker.CheckResult.Failed -> { /* silent, as before */ }
        }
    }

    /** Show the badge for [info], once per available version. A version
     * the user dismissed with "Later" never badges again; a version
     * already shown is not re-announced (the pill just stays visible).
     * The one exception is a hidden pill for the still-current version
     * (e.g. after a process restart) — that is a restore, not a new
     * notification, so it is shown again. Suppressed in Kids Mode, like
     * the auto-check. A release with no versionCode (semver-only) cannot
     * be de-duplicated, so it always shows the badge. */
    private fun maybeShowUpdateBadge(info: UpdateChecker.UpdateInfo) {
        if (prefs.kidsMode) return
        val code = info.versionCode ?: 0
        if (code != 0) {
            if (code == prefs.dismissedUpdateCode) return
            if (code == prefs.lastShownUpdateCode &&
                updateBadge.visibility == View.VISIBLE) return
            prefs.lastShownUpdateCode = code
        }
        updateBadge.visibility = View.VISIBLE
        syncSidebarUpdateDot()
    }

    /** v1.4.10: the gold dot on the sidebar "App updates" item
     *  mirrors the top-bar update badge EXACTLY — same state, no
     *  second network check. Called everywhere the badge visibility
     *  changes, so the two can never disagree. */
    private fun syncSidebarUpdateDot() {
        findViewById<View>(R.id.navUpdateDot)?.visibility =
            if (updateBadge.visibility == View.VISIBLE) View.VISIBLE else View.GONE
    }

    /** "Later" in the update dialog: hide the badge and remember this
     * version as dismissed, so no later check badges it again. Back
     * out of the dialog does NOT dismiss — the badge stays as the way
     * back to the dialog (see UpdateDialog.onLater). */
    private fun dismissUpdateBadge(code: Int) {
        updateBadge.visibility = View.GONE
        syncSidebarUpdateDot()
        // v1.4.3: "Later" also hides the banner — the user said no to
        // this version, so neither the badge nor the banner may
        // re-announce it (the dismissed code already blocks the badge;
        // the banner checks it too in maybeShowUpdateBanner).
        updateBanner.visibility = View.GONE
        if (code != 0) prefs.dismissedUpdateCode = code
        // code == 0 (semver-only release) cannot be recorded as
        // dismissed, so at least drop the in-memory pending update —
        // otherwise the next resume would re-show the badge.
        if (pendingUpdate?.versionCode == code || code == 0) pendingUpdate = null
    }

    /** OK on the badge: re-open the update dialog for the pending
     * version (same dialog the launch check shows). */
    private fun openUpdateDialogFromBadge() {
        val info = pendingUpdate ?: return
        UpdateDialog.showAvailable(this, info, onLater = {
            dismissUpdateBadge(info.versionCode ?: 0)
        })
    }

    // ---------------- Update banner (v1.4.3) ----------------
    //
    // A SMALL dismissible notification card on the home screen, IN
    // ADDITION to the gold badge (which is untouched). v1.4.3 showed
    // it only from the resume re-check; v1.4.7 also shows it from
    // the launch check — once the launch dialog closes, never while
    // it is open (see onDismiss in handleUpdateCheckResult). No
    // sound, no auto-download, no second network check: it reuses
    // the check result it was shown from. Home-only by construction:
    // the resume check only runs while home is visible, and the
    // show below re-checks that.

    /** Show the banner for [info], once per available version. A
     * version the user dismissed with "Later" never banners again,
     * and a version already bannered is never re-announced — even if
     * the user dismissed the card with BACK (the gold badge stays as
     * the way back to the dialog). A release with no versionCode
     * (semver-only) cannot be de-duplicated, so it never banners —
     * the badge is the fallback for those. Suppressed in Kids Mode,
     * like the badge and the auto-check. */
    private fun maybeShowUpdateBanner(info: UpdateChecker.UpdateInfo) {
        if (prefs.kidsMode) return
        val code = info.versionCode ?: 0
        if (code == 0) return
        if (code == prefs.dismissedUpdateCode) return
        if (code == prefs.updateBannerShownCode) return
        // Home-visible only: never over another app or video, never
        // while the sidebar is open (the banner would sit under it
        // and steal focus from the nav), never while finishing.
        if (!launcherResumed || isFinishing || isSidebarOpen()) return
        prefs.updateBannerShownCode = code
        // Remember what had focus so BACK on the banner can return to
        // it. Focus is only taken when the current focus is a home
        // view (top bar / dock): if a dialog is open on top it owns
        // its own window's focus, so taking focus in the activity
        // window cannot steal keys from it — the banner just waits
        // underneath until the dialog is gone.
        val previous = window.decorView.findFocus()
        bannerPreviousFocus =
            if (previous != null && previous != updateBanner) previous else null
        updateBanner.visibility = View.VISIBLE
        val homeFocused = previous?.let { sectionOf(it) } in listOf("topbar", "dock")
        if (homeFocused) updateBanner.requestFocus()
    }

    /** Hide the banner without touching focus (OK path + "Later" +
     * up-to-date clear). The remembered focus is dropped: the dialog
     * about to open owns focus next. */
    private fun hideUpdateBanner() {
        updateBanner.visibility = View.GONE
        bannerPreviousFocus = null
    }

    /** BACK on the banner: hide it and return focus where it was (or
     * restoreFocus() when that view is gone / hidden meanwhile). */
    private fun dismissUpdateBannerView() {
        updateBanner.visibility = View.GONE
        val previous = bannerPreviousFocus
        bannerPreviousFocus = null
        if (previous != null && previous.visibility == View.VISIBLE) {
            previous.requestFocus()
        } else {
            restoreFocus()
        }
    }

    /** OK on the banner: hide it first, then open the update dialog
     * for the pending version (same dialog the badge opens). */
    private fun openUpdateDialogFromBanner() {
        hideUpdateBanner()
        openUpdateDialogFromBadge()
    }

    // ---------------- Exact-alarm prompt (v1.4.3) ----------------
    //
    // On Android 12+ SCHEDULE_EXACT_ALARM is user-revocable: when it
    // is off, AdhanAlert.setAlarm falls back to setAndAllowWhileIdle
    // and the prayer alert may arrive a few minutes late (the
    // missed-prayer fallback above still catches it, at most ~5 min
    // late). This one-time prompt tells the user why and offers the
    // system exact-alarm screen. It is shown AT MOST ONCE EVER
    // (Prefs.adhanExactAlarmPromptShown, set the moment it shows),
    // only when home is visible and never in Kids Mode — it opens
    // system Settings, which must not be reachable from Kids Mode.
    // It blocks nothing: "Not now" / Back just dismisses it.
    // True when the dialog was actually shown (v1.4.6: onResume
    // chains the two one-time prompts so at most one dialog shows
    // per resume — the remote prompt runs only if this one did not).
    private fun maybeShowExactAlarmPrompt(): Boolean {
        if (!prefs.adhanAlertEnabled || prefs.kidsMode) return false
        if (prefs.adhanExactAlarmPromptShown) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (!launcherResumed || isFinishing || isSidebarOpen()) return false
        val canExact = try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            am?.canScheduleExactAlarms() ?: true
        } catch (e: Exception) {
            true // AlarmManager unavailable: do not prompt on a guess.
        }
        if (canExact) return false
        prefs.adhanExactAlarmPromptShown = true
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val titleView = TextView(this).apply {
            text = getString(R.string.adhan_exact_alarm_title)
            setTextColor(Color.WHITE)
            textSize = 24f
            setPadding(8, 0, 8, 12)
        }
        container.addView(titleView)
        val messageView = TextView(this).apply {
            text = getString(R.string.adhan_exact_alarm_message)
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(8, 0, 8, 20)
        }
        container.addView(messageView)
        // Same Neon dialog style as GameMode.maybeShowPrompt: rows
        // with the glowing focus frame, first row focused on open.
        val dialog = AlertDialog.Builder(
            this, android.R.style.Theme_Material_Dialog_NoActionBar
        ).setView(container).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)
        val entries = listOf(
            getString(R.string.adhan_exact_alarm_open) to {
                try {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                    )
                } catch (e: Exception) {
                    // No system screen for this (should not happen on
                    // Android 12+): the prompt is already recorded as
                    // shown, so this just silently does nothing.
                }
            },
            getString(R.string.adhan_exact_alarm_not_now) to { }
        )
        var first: TextView? = null
        for ((text, onPick) in entries) {
            val row = TextView(this).apply {
                this.text = text
                setTextColor(Color.WHITE)
                textSize = 20f
                setPadding(24, 18, 24, 18)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            FocusHelper.attach(row, 12f)
            row.setOnClickListener { dialog.dismiss(); onPick() }
            container.addView(row)
            if (first == null) first = row
        }
        dialog.setOnShowListener { first?.requestFocus() }
        dialog.show()
        return true
    }

    // ---------------- Remote-inside-other-apps prompt (v1.4.6) ----------------
    //
    // The phone remote's Back/Home buttons only work on the home screen
    // until the user enables the launcher's accessibility service once
    // in system Settings > Accessibility — then they also work inside
    // other apps (Back + Home only; the service never reads the screen
    // or collects data). Same one-time pattern as the exact-alarm
    // prompt above: shown AT MOST ONCE EVER (Prefs
    // .remoteInAppsPromptShown, set the moment it shows), only when
    // home is visible and never in Kids Mode — it opens system
    // Settings, which must not be reachable from Kids Mode. It blocks
    // nothing: "Not now" / Back just dismisses it, and Back/Home keep
    // behaving exactly as today while the service stays disabled.
    private fun maybeShowRemoteInAppsPrompt() {
        if (prefs.kidsMode) return
        if (prefs.remoteInAppsPromptShown) return
        if (ScAccessibilityService.isEnabled(this)) return
        if (!launcherResumed || isFinishing || isSidebarOpen()) return
        prefs.remoteInAppsPromptShown = true
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val titleView = TextView(this).apply {
            text = getString(R.string.remote_in_apps_prompt_title)
            setTextColor(Color.WHITE)
            textSize = 24f
            setPadding(8, 0, 8, 12)
        }
        container.addView(titleView)
        val messageView = TextView(this).apply {
            text = getString(R.string.remote_in_apps_prompt_message)
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(8, 0, 8, 20)
        }
        container.addView(messageView)
        // Same Neon dialog style as the exact-alarm prompt above: rows
        // with the glowing focus frame, first row focused on open.
        val dialog = AlertDialog.Builder(
            this, android.R.style.Theme_Material_Dialog_NoActionBar
        ).setView(container).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)
        val entries = listOf(
            getString(R.string.remote_in_apps_prompt_open) to {
                // v1.4.9: the shared fallback chain (TvSettings' own
                // Accessibility page first, then the standard action,
                // then top-level Settings) — the bare action alone
                // lands on Google TV's "You don't have an app that
                // can do this" placeholder on this TV.
                SystemSettings.openAccessibilitySettings(this)
            },
            getString(R.string.remote_in_apps_prompt_not_now) to { }
        )
        var first: TextView? = null
        for ((text, onPick) in entries) {
            val row = TextView(this).apply {
                this.text = text
                setTextColor(Color.WHITE)
                textSize = 20f
                setPadding(24, 18, 24, 18)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            FocusHelper.attach(row, 12f)
            row.setOnClickListener { dialog.dismiss(); onPick() }
            container.addView(row)
            if (first == null) first = row
        }
        dialog.setOnShowListener { first?.requestFocus() }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        launcherResumed = true
        // Language may have changed in Settings while this activity sat in
        // the back stack: recreate so the home screen renders in the new
        // language immediately (TvLocale.wrap only runs at creation).
        if (!TvLocale.isCurrent(this)) {
            recreate()
            return
        }
        RemoteBus.listener = this
        // v1.4.4: publish the foreground activity so the phone server
        // can fire intents (HDMI switch) from this context on the main
        // thread — see ServerHub.foregroundActivity.
        ServerHub.foregroundActivity = this
        // Refresh: app list may have changed (uninstall confirm, etc.).
        prefs = Prefs(this)
        // v1.4.0 AUTO GAME MODE: the user just exited a game back to
        // home — restore the Performance Mode state from before the
        // game BEFORE the FocusHelper / applyPersonalization lines
        // below read it, and remember the game so the picture-settings
        // offer can be shown once the dock is drawn (posted below).
        val exitedGamePkg = GameMode.onReturnHome(prefs)
        // v1.4.17: returning from Settings via MENU — the first tile's
        // menu opens at the end of this resume, so the posted one-time
        // prompts below must NOT run: a prompt posted now runs after
        // layout (after the menu opens) and would cover the menu. The
        // exact-alarm / remote prompts just defer to the next resume
        // (their "shown" flags are set only when they show); the Game
        // Mode offer for this one return is skipped (its pkg was
        // already consumed by onReturnHome above).
        val skipOneTimePrompts = pendingFirstTileMenu
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        applyPersonalization()
        // While the first background dock load is still in flight, skip
        // the synchronous refresh — it would block on the same load.
        // The async completion applies the dock and restores focus.
        if (!dockLoadPending) refreshRows()
        updateClock()
        resetIdleTimer()
        if (prefs.kidsMode) applyKidsModeUi()
        // Focus restore runs after layout: the target tile only exists
        // once the dock has been laid out.
        dockRow.post { restoreFocus() }
        // v1.3.2 AUTO-CLOSE: if the user just exited an app back to the
        // launcher, free its RAM (posted after the dock is drawn, never
        // on the resume path itself — see scheduleAutoClose).
        scheduleAutoClose()
        // v1.4.0 AUTO GAME MODE: offer the Game picture-mode switch
        // for the game just exited (posted after layout — the dialog
        // must never fight the focus restore above). Dismissible and
        // never a launch gate: the game already ran; this only opens
        // the system picture settings. Skipped on the Settings-MENU
        // return path (v1.4.17, see skipOneTimePrompts above) so it
        // can never cover the menu.
        exitedGamePkg?.let { pkg -> if (!skipOneTimePrompts) dockRow.post { GameMode.maybeShowPrompt(this, prefs, pkg) } }
        // v1.4.3 EXACT-ALARM PROMPT: posted after layout like the Game
        // Mode prompt above, so it never fights the focus restore.
        // One-time, never nagging — see maybeShowExactAlarmPrompt.
        // v1.4.6 REMOTE-INSIDE-OTHER-APPS PROMPT: chained after it in
        // the SAME post, so at most one of the two one-time dialogs
        // shows per resume (the remote one runs only when the alarm
        // one did not show) — see maybeShowRemoteInAppsPrompt.
        // Skipped on the Settings-MENU return path (v1.4.17, see
        // skipOneTimePrompts above) so no prompt can cover the menu.
        if (!skipOneTimePrompts) dockRow.post { if (!maybeShowExactAlarmPrompt()) maybeShowRemoteInAppsPrompt() }
        // v1.4.21: resume update check while home is visible
        // (badge + banner only, never a dialog) — time-based, so
        // returning home never resets the schedule (see
        // scheduleResumeUpdateCheck).
        scheduleResumeUpdateCheck()
        // v1.3.8 REAL WEATHER: refresh on resume when the cached value
        // is older than 2 h, and re-check every 2 h while home is visible.
        refreshWeatherIfStale()
        scheduleWeatherRefresh()
        // v1.4.0 NEXT-PRAYER COUNTDOWN: start the 30 s tick (stopped
        // in onPause); shows nothing until the v1.3.8 cached prayer
        // times arrive.
        prayerCountdown.start(this, prayerCountdownView)
        // v1.4.0 HIJRI DATE: show the Hijri date under the Gregorian
        // date (stopped in onPause); shows nothing until the v1.3.8
        // cached Aladhan response carries a Hijri date.
        hijriDate.start(this, hijriDateView)
        // v1.4.15 MENU from Settings: the user pressed MENU in
        // SettingsActivity — open the first dock tile's real options
        // menu now that home is foreground again. The flag is
        // consumed here, so a later unrelated resume never re-opens
        // it; if a language change recreates the activity, the flag
        // survives on the companion and the new instance opens it.
        if (pendingFirstTileMenu) {
            pendingFirstTileMenu = false
            openFallbackTileMenu()
        }
    }

    override fun onPause() {
        super.onPause()
        launcherResumed = false
        // v1.3.5: leaving home mid-move (app launched, Settings opened,
        // PIN screen, ...) must never leave a dangling moveTarget behind.
        cancelMoveMode()
        // Leaving the launcher (e.g. an app was just launched): the focus
        // listener has already recorded the focused element; keep it so
        // onResume can restore it exactly.
        window.decorView.findFocus()?.let { recordFocus(it) }
        idleHandler.removeCallbacks(idleRunnable)
        updateCheckHandler.removeCallbacks(resumeUpdateCheck)
        weatherHandler.removeCallbacks(weatherRefreshRunnable)
        prayerCountdown.stop() // v1.4.0: stop the countdown tick
        hijriDate.stop() // v1.4.0: stop the Hijri date (incl. midnight refresh)
        if (RemoteBus.listener == this) RemoteBus.listener = null
        if (ServerHub.foregroundActivity == this) ServerHub.foregroundActivity = null
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(packageReceiver) } catch (e: Exception) { }
        clockHandler.removeCallbacks(clockTick)
        twinkleHandler.removeCallbacks(twinkleTick)
        idleHandler.removeCallbacks(idleRunnable)
        updateCheckHandler.removeCallbacks(resumeUpdateCheck)
        weatherHandler.removeCallbacks(weatherRefreshRunnable)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // QUICK-SWITCH (v1.4.0, AppSwitcher): two Home presses within
        // the window jump back to the previous app instead of just
        // returning home — first press from an app lands here (goHome),
        // second press while already home switches. Suppressed during
        // move mode (Home must cancel the move, never launch an app)
        // and when there is no previous app (AppSwitcher toasts).
        // BEST-EFFORT: some firmwares swallow a Home press while the
        // launcher is already foreground, so the second intent may
        // never arrive — the Quick Control row always works.
        // v1.4.8: only a REAL Home press (ACTION_MAIN) counts for
        // double-press. LauncherServer.bringLauncherToFront() (SOURCE
        // switch from another app) starts MainActivity with a bare
        // explicit intent (no action) — counting it as a Home press
        // could misread a SOURCE press within 900 ms of a real Home
        // press as a second Home press and jump to the previous app
        // instead of switching inputs.
        val isHomeIntent = intent?.action == Intent.ACTION_MAIN
        val now = AppSwitcher.nowUptimeMs()
        val doublePress = isHomeIntent && now - lastHomeIntentAt <= AppSwitcher.DOUBLE_HOME_WINDOW_MS
        if (isHomeIntent) lastHomeIntentAt = now
        if (doublePress && moveTarget == null) {
            AppSwitcher.switchPrevious(this, repo, prefs)
            return
        }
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
            "up" -> dispatchSyntheticKey(KeyEvent.KEYCODE_DPAD_UP)
            "down" -> dispatchSyntheticKey(KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> dispatchSyntheticKey(KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> dispatchSyntheticKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> {
                // v1.4.19: select blip for the phone remote (the
                // physical remote's OK is covered in dispatchKeyEvent).
                ToneSounds.play(this, ToneSounds.Action.SELECT)
                if (moveTarget != null) confirmMoveMode() else window.decorView.findFocus()?.performClick()
            }
            "back" -> {
                // v1.4.19: back blip for the phone remote (the
                // physical remote's Back is covered in
                // dispatchKeyEvent — the phone path never goes there).
                ToneSounds.play(this, ToneSounds.Action.BACK)
                onBackPressedDispatcher.onBackPressed()
            }
            // v1.3.8: the extended phone keys (digits, colours,
            // channels, media, menu/guide/info/exit) go through the
            // SAME synthetic-key path as the arrows — one mapping for
            // the physical remote and the phone (RemoteBus.keyCodeFor).
            // Inside the launcher most of them are no-ops (nothing
            // handles them — MENU opens the tile menu via onKeyDown,
            // the rest do nothing on this screen); media keys are
            // already tried against the system media session first
            // (see LauncherServer.handleKey), so by the time they
            // arrive here the session path has failed. Digits jump
            // focus to the Nth dock app on home (v1.4.5, see
            // handleDigitShortcut in onKeyDown) and type the PIN on
            // the PIN screen, which registers its own listener while
            // it is foreground.
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "play_pause", "rewind", "fast_forward", "stop",
            "channel_up", "channel_down",
            "red", "green", "yellow", "blue",
            "menu", "guide", "info", "exit",
            // v1.4.4: SOURCE fallback — KEYCODE_TV_INPUT opens the
            // TV's own source-picker OSD (same key as the physical
            // INPUT button). Synthetic dispatch only reaches this
            // window, so whether the OSD opens depends on the Sharp
            // firmware intercepting the key system-wide; the field
            // test decides. Dispatched like every other extended key.
            "tv_input" -> {
                val code = RemoteBus.keyCodeFor(key)
                if (code != KeyEvent.KEYCODE_UNKNOWN) dispatchSyntheticKey(code)
            }
        }
    }

    /**
     * AUTO-CLOSE ON EXIT (v1.3.2, set-based + shared helper since
     * v1.3.3): kill the background processes of every app the user
     * just exited, freeing their RAM. This is
     * ActivityManager.killBackgroundProcesses — a background-process
     * kill, NOT a system force-stop: the app's data, defaults and state
     * are untouched, and Android may restart its background components
     * if needed. It runs only when the launcher is actually resumed on
     * top (so an app the user re-launched in the meantime is never
     * touched) and only once per launch — consumePendingAutoClose()
     * clears the tracker, so a later resume (e.g. back from Settings)
     * does not re-kill. No-op when no app was launched (first launch,
     * return from Settings, ...). The kill itself runs on a background
     * thread, posted after the dock is drawn, so it never adds work to
     * the already-heavy resume path. Excluded: the launcher itself,
     * and core Android system packages ("android" /
     * "com.android.*"). Preinstalled user-facing apps (Netflix,
     * YouTube, Prime Video, ...) ARE closed: on a Google TV they carry
     * FLAG_SYSTEM, and excluding all of them would gut the feature.
     * The kill is safe for them — killBackgroundProcesses only ever
     * touches BACKGROUND processes: a foreground app's process is left
     * alone by the system even if the kill is requested while the app
     * is in front. All of the above lives in [AutoClose], shared with
     * AppsActivity so the two activities cannot drift apart.
     */
    private fun scheduleAutoClose() {
        AutoClose.scheduleAutoClose(this, dockRow) { launcherResumed }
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
        // Clock text sizes are set once per font scale, not every second.
        // v1.4.16: the XML sizes ARE the intended sizes (clock 24sp,
        // date 11sp) — keep the override in step with the XML: 24f /
        // 11f x scale. (v1.4.11: same rule at 32f / 15f — the old
        // 40f / 18f override re-applied the pre-v1.4.10 sizes on the
        // first tick and the v1.4.10 XML shrink never survived.)
        if (scale != lastClockFontScale) {
            lastClockFontScale = scale
            clockTime.textSize = 24f * scale
            clockDate.textSize = 11f * scale
        }
        // Cached formats (rebuilt only if the locale changed, e.g. after
        // a language switch + activity recreation).
        val locale = Locale.getDefault()
        if (timeFormat == null || clockLocale != locale) {
            clockLocale = locale
            timeFormat = SimpleDateFormat("hh:mm a", locale)
            // v1.4.16: SHORT date — the date shares ONE 11sp line with
            // the Hijri date + countdown, so "Monday, December 07"
            // becomes "Mon, Dec 07".
            dateFormat = SimpleDateFormat("EEE, MMM dd", locale)
        }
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
            // Only setText when the string actually changed — the old
            // code re-set it (and re-laid out the top bar) every second.
            val timeStr = timeFormat!!.format(now)
            if (clockTime.text.toString() != timeStr) clockTime.text = timeStr
        }
        val dateStr = dateFormat!!.format(now)
        if (clockDate.text.toString() != dateStr) clockDate.text = dateStr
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
        // City label (v1.3.8: the temperature + icon are REAL now — see
        // applyWeather(); the stored value stays the English name and
        // only the DISPLAY name is localized).
        weatherCity.text = cityDisplayName(prefs.city)
        topWeatherCity.text = cityDisplayName(prefs.city)
        applyWeather()
        updateClock()
        // NOTE (v1.1): prefs.sectionOrder is kept for the phone protocol
        // and backup, but the home screen is a single dock now, so the
        // stored order is ignored here — there is nothing to reorder.
        if (prefs.kidsMode) applyKidsModeUi() else applyNormalUi()
        // PERFORMANCE (v1.3.2): FocusHelper prebuilds the pill's focus
        // drawables at attach time, so re-attach here (once per resume,
        // not per focus change) to pick up accent / shape / style edits.
        FocusHelper.attach(settingPill, 16f)
        FocusHelper.attach(updateBadge, 16f)
        // v1.4.3 UPDATE BANNER: re-attach like the badge above.
        FocusHelper.attach(updateBanner, 16f)
        // v1.4.0 SEARCH: re-attach so the pill picks up accent / shape
        // / style edits, like the Setting pill above.
        FocusHelper.attach(searchPill, 16f)
        // v1.4.8 BAR & MENU COLORS: the dock strip + sidebar panel
        // follow prefs.barColor (default = the v1.4.7 XML surfaces).
        // Runs last so the Kids-Mode exit tile (added just above) is
        // included in the sidebar text flip.
        applyBarColor()
    }

    /** v1.4.8 BAR & MENU COLORS: recolor the dock strip + sidebar
     *  panel from prefs.barColor (see Colors.kt). A light color also
     *  flips the sidebar's own text (logo + nav labels) to dark navy
     *  so it stays readable; the gold ★ keeps its gold, and the
     *  weather card keeps its own dark gradient. Dock tiles keep
     *  their own dark tile_bg, so their white labels never flip. */
    private fun applyBarColor() {
        Colors.applyBarColor(this, dockStrip, sidebarScroll, prefs.barColor)
        val light = prefs.barColor != Colors.DEFAULT && Colors.isLight(prefs.barColor)
        val textColor = if (light) Colors.DARK_NAVY else Color.WHITE
        // Logo: "SC" white + "Launcher" cyan on a dark panel; both
        // dark navy on a light one.
        findViewById<TextView>(R.id.logoSc)?.setTextColor(textColor)
        findViewById<TextView>(R.id.logoLauncher)?.setTextColor(
            if (light) textColor else Color.parseColor("#00D4FF")
        )
        for (id in sidebarIds) {
            val item = findViewById<ViewGroup>(id) ?: continue
            forEachTextView(item) { tv ->
                if (tv.text.toString() == "★") return@forEachTextView // gold star stays gold
                tv.setTextColor(textColor)
            }
        }
        // Kids-Mode exit tile (dynamic, found by tag).
        sidebar.findViewWithTag<ViewGroup>("exitKids")?.let { exit ->
            forEachTextView(exit) { tv -> tv.setTextColor(textColor) }
        }
    }

    /** Every TextView under [root], depth-first. */
    private fun forEachTextView(root: ViewGroup, action: (TextView) -> Unit) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            when (child) {
                is TextView -> action(child)
                is ViewGroup -> forEachTextView(child, action)
            }
        }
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

    // ---------------- Real weather (v1.3.8) ----------------
    //
    // The sidebar card + top bar used to show a hardcoded "24°" with a
    // fixed sun. They now show the live Cairo temperature + condition
    // from Open-Meteo (see WeatherFetcher). NOTE on the city setting:
    // Settings offers other cities, but the LABEL is the only thing that
    // follows prefs.city — the fetched temperature is always Cairo's
    // (fixed coordinates, per the v1.3.8 spec: the card already says
    // Cairo). Wiring per-city coordinates is a follow-up, not done here.
    // The fetch is NOT suppressed in Kids Mode: it is a silent display
    // read with no dialog and no interaction.

    /**
     * Paints BOTH temperature readouts (sidebar card + top bar) from the
     * cached fetch. Offline, the last-known REAL value stays on screen;
     * with no cache yet the card shows "—" and hides the icon rather
     * than inventing a temperature.
     *
     * v1.4.0 3-DAY FORECAST (hook): the sidebar card also shows one row
     * per cached forecast day (today + next 2) — day label, condition
     * icon from the day's real WMO code, high/low. The rows are
     * non-interactive (no focus, no Neon frame) and are rebuilt from
     * the cache on every call; with no forecast cached the container
     * stays empty — never fake numbers.
     */
    private fun applyWeather() {
        if (!prefs.hasWeatherCache()) {
            weatherTemp.text = "—"
            topWeatherTemp.text = "—"
            weatherIcon.visibility = View.INVISIBLE
            topWeatherIcon.visibility = View.INVISIBLE
            forecastContainer.removeAllViews()
            return
        }
        val tempText = "${prefs.weatherTempC.roundToInt()}°"
        weatherTemp.text = tempText
        topWeatherTemp.text = tempText
        val icon = WeatherFetcher.iconForCode(prefs.weatherCode)
        for (view in listOf(weatherIcon, topWeatherIcon)) {
            view.text = icon.glyph
            view.setTextColor(icon.color)
            view.visibility = View.VISIBLE
        }
        // v1.4.0 3-DAY FORECAST: rebuild the rows from the cached
        // forecast (same fetch / same 2 h refresh as the current temp).
        forecastContainer.removeAllViews()
        val days = WeatherFetcher.decodeForecast(prefs.weatherForecast)
        for ((index, day) in days.withIndex()) {
            forecastContainer.addView(buildForecastRow(day, forecastDayLabel(day, index)))
        }
    }

    /**
     * Day label for a forecast row, in the launcher's language
     * (TvLocale): row 0 is "Today" (اليوم in Arabic); rows 1–2 are
     * the real weekday name of the forecast date in that locale
     * (e.g. "Monday" / "الاثنين"). A date that cannot be parsed falls
     * back to the weekday of today + index — never a wrong day name
     * from a bad string.
     */
    private fun forecastDayLabel(day: WeatherFetcher.DayForecast, index: Int): String {
        if (index == 0) return getString(R.string.forecast_today)
        val locale = TvLocale.localeFor(prefs.language)
        val dayOfWeek = dayOfWeekOf(day.date) ?: run {
            // Unparseable date: weekday of (today + index) in the
            // device calendar — the forecast is ordered, so the offset
            // is still the right weekday.
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, index)
            cal.get(Calendar.DAY_OF_WEEK)
        }
        return DateFormatSymbols(locale).weekdays[dayOfWeek]
    }

    /** Calendar.DAY_OF_WEEK for a "yyyy-MM-dd" date, or null if it
     * does not parse (fields are set explicitly, so the result does
     * not depend on the device timezone). */
    private fun dayOfWeekOf(date: String): Int? {
        val parts = date.split("-")
        if (parts.size != 3) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        val day = parts[2].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        return try {
            Calendar.getInstance().apply {
                set(year, month - 1, day)
            }.get(Calendar.DAY_OF_WEEK)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * One forecast row: day label (start, weight 1) + condition icon
     * from the day's real WMO code + "high° / low°". Non-focusable
     * and non-clickable by design — display only, so the D-pad focus
     * order is untouched and no Neon frame is attached.
     */
    private fun buildForecastRow(day: WeatherFetcher.DayForecast, label: String): LinearLayout {
        val scale = prefs.fontScale()
        val icon = WeatherFetcher.iconForCode(day.code)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 6 }
            isFocusable = false
            addView(TextView(context).apply {
                text = label
                textSize = 16f * scale
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = icon.glyph
                textSize = 20f * scale
                setTextColor(icon.color)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = 8 }
            })
            addView(TextView(context).apply {
                text = "${day.highC.roundToInt()}° / ${day.lowC.roundToInt()}°"
                textSize = 16f * scale
                setTextColor(Color.parseColor("#B8C4E0"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = 8 }
            })
        }
    }

    /**
     * Fetches live weather when the cache is stale (older than 2 h or
     * absent). Never blocks: the fetch runs on a background thread and
     * a failure silently keeps whatever the card already shows.
     * Guarded against overlapping fetches (resume + timer firing
     * together, or a slow network).
     */
    private fun refreshWeatherIfStale() {
        if (!WeatherFetcher.isStale(prefs.weatherFetchedAt)) return
        if (weatherFetchInFlight) return
        weatherFetchInFlight = true
        WeatherFetcher.fetch { result ->
            weatherFetchInFlight = false
            if (isFinishing) return@fetch
            if (result != null) {
                prefs.weatherTempC = result.tempC.toFloat()
                prefs.weatherCode = result.code
                // v1.4.0 3-DAY FORECAST: same fetch, same timestamp —
                // the forecast cache is only ever written from a real
                // Open-Meteo response, never invented.
                prefs.weatherForecast = WeatherFetcher.encodeForecast(result.forecast)
                prefs.weatherFetchedAt = System.currentTimeMillis()
                applyWeather()
            }
            // Failed fetch: keep the cached value (or "—" with no cache).
        }
    }

    /** Re-check every 2 h while home is visible; started in onResume,
     * stopped in onPause — no background service. */
    private val weatherRefreshRunnable = Runnable {
        refreshWeatherIfStale()
        scheduleWeatherRefresh()
    }

    private fun scheduleWeatherRefresh() {
        weatherHandler.removeCallbacks(weatherRefreshRunnable)
        weatherHandler.postDelayed(weatherRefreshRunnable, WeatherFetcher.REFRESH_INTERVAL_MS)
    }

    // ---------------- Kids Mode UI ----------------

    private fun applyKidsModeUi() {
        // Sidebar overlay: only Home + Exit Kids Mode. Settings/IPTV/Apps
        // hidden — and the top-bar Setting pill is hidden too, so a child
        // cannot reach Settings from the home screen at all.
        findViewById<View>(R.id.navIptv).visibility = View.GONE
        findViewById<View>(R.id.navApps).visibility = View.GONE
        findViewById<View>(R.id.navHidden).visibility = View.GONE
        findViewById<View>(R.id.navUpdate).visibility = View.GONE // v1.4.10
        findViewById<View>(R.id.navAbout).visibility = View.GONE // v1.4.10
        findViewById<View>(R.id.navQuick).visibility = View.GONE
        findViewById<View>(R.id.navSysMenu).visibility = View.GONE // v1.4.23
        findViewById<View>(R.id.navPrayer).visibility = View.GONE
        findViewById<View>(R.id.navSettings).visibility = View.GONE
        findViewById<View>(R.id.navSystem).visibility = View.GONE
        settingPill.visibility = View.GONE
        updateBadge.visibility = View.GONE // v1.3.6: no update badge for kids
        updateBanner.visibility = View.GONE // v1.4.3: no update banner for kids either
        findViewById<View>(R.id.navHome).setOnClickListener { goHome() }
        // Add the Exit tile if not present yet.
        if (sidebar.findViewWithTag<View>("exitKids") == null) {
            val exit = LinearLayout(this).apply {
                tag = "exitKids"
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(12, 0, 8, 0) // v1.4.10: matches the nav rows
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 72
                ).apply { topMargin = 12 }
                background = resources.getDrawable(R.drawable.nav_item_bg, theme)
                isFocusable = true
                isFocusableInTouchMode = true
            }
            val lock = TextView(this).apply {
                text = "🔒"; textSize = 24f // v1.4.10: matches the nav icons
            }
            val label = TextView(this).apply {
                // v1.4.10: 17sp like every other nav label, so the
                // exit label fits on one line too (was 22sp).
                text = getString(R.string.exit_kids_mode); textSize = 17f
                setTextColor(Color.WHITE)
                setPadding(10, 0, 0, 0)
            }
            exit.addView(lock); exit.addView(label)
            FocusHelper.attach(exit)
            exit.setOnClickListener {
                startActivity(Intent(this, KidsPinActivity::class.java))
            }
            sidebar.addView(exit, 4) // right after Home visually —
                // the items between are GONE in Kids Mode
        }
    }

    private fun applyNormalUi() {
        findViewById<View>(R.id.navIptv).visibility = View.VISIBLE
        findViewById<View>(R.id.navApps).visibility = View.VISIBLE
        findViewById<View>(R.id.navHidden).visibility = View.VISIBLE
        findViewById<View>(R.id.navUpdate).visibility = View.VISIBLE // v1.4.10
        findViewById<View>(R.id.navAbout).visibility = View.VISIBLE // v1.4.10
        findViewById<View>(R.id.navQuick).visibility = View.VISIBLE
        findViewById<View>(R.id.navSysMenu).visibility = View.VISIBLE // v1.4.23
        findViewById<View>(R.id.navPrayer).visibility = View.VISIBLE
        findViewById<View>(R.id.navSettings).visibility = View.VISIBLE
        findViewById<View>(R.id.navSystem).visibility = View.VISIBLE
        settingPill.visibility = View.VISIBLE
        // v1.3.6: restore the update badge if an update is still pending
        // for a version the user has not dismissed.
        val pending = pendingUpdate
        updateBadge.visibility =
            if (pending != null && pending.versionCode != prefs.dismissedUpdateCode) View.VISIBLE
            else View.GONE
        syncSidebarUpdateDot() // v1.4.10: dot mirrors the restored badge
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
     *  v1.4.10: the dock icons grew — medium (the default) is 64dp
     *  (was 52dp), small 48dp (was 40dp), large 76dp (was 64dp).
     *  The tile is 150x116dp, so the icon's weight-1 FrameLayout is
     *  ~80dp tall and even the 76dp icon fits with no clipping. */
    private fun dockIconPx(): Int {
        val iconSizeDp = when (prefs.iconSize) {
            "small" -> 48
            "large" -> 76
            else -> 64
        }
        return (iconSizeDp * resources.displayMetrics.density).toInt()
    }

    /**
     * Dock order (v1.3.4): the stored FULL app order, for ALL visible
     * apps — the user's custom order is the only ordering rule now.
     * Favorites keep their ★ badge (and the first-run default order,
     * seeded favorites-first by AppRepository), but they no longer jump
     * to the front: after the first run the dock is purely the order
     * the user arranged, favorites and non-favorites alike. Newly
     * installed apps not yet in the stored order append alphabetically
     * at the end. loadFavorites() no longer drives dock order.
     */
    private fun orderedDockApps(apps: List<AppInfo>): List<AppInfo> {
        val orderIndex = prefs.appOrder.withIndex()
            .associate { it.value to it.index }
        return apps.sortedWith(
            compareBy(
                { orderIndex[it.packageName] ?: Int.MAX_VALUE },
                { it.label.lowercase(Locale.getDefault()) }
            )
        )
    }

    /** The full dock list: all visible apps, in the stored custom order. */
    private fun dockApps(): List<AppInfo> =
        orderedDockApps(repo.loadVisible())

    /** The dock list: all visible apps, in the stored custom order (or Kids-allowed). */
    private fun computeDockList(): List<AppInfo> {
        return if (prefs.kidsMode) {
            // Kids Mode: allowed apps only (unchanged — no favorites
            // ordering, no reordering inside Kids Mode).
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else dockApps()
    }

    /**
     * Appearance inputs the dock adapter bakes into its holders at
     * creation (icon size, font scale, icon shape/style, accent,
     * Performance Mode). When any of them changes, the adapter is
     * recreated; otherwise its list is updated in place.
     */
    private fun dockAppearanceSignature(iconPx: Int, fontScale: Float): String =
        "$iconPx|$fontScale|${FocusHelper.iconShape}|${FocusHelper.iconStyle}|" +
            "${FocusHelper.accent}|${FocusHelper.performanceMode}"

    /** Apply a freshly computed dock list to the ONE dock adapter. */
    private fun applyDock(dock: List<AppInfo>, iconPx: Int, fontScale: Float) {
        val sig = dockAppearanceSignature(iconPx, fontScale)
        val current = dockAdapter
        if (current == null || dockAdapterSignature != sig) {
            dockAdapter = QuickAdapter(dock, iconPx, fontScale, ::launchGated, ::openTileMenu)
            dockAdapterSignature = sig
            dockRow.adapter = dockAdapter
        } else {
            current.updateItems(dock)
        }
    }

    private fun refreshRows() {
        applyDock(computeDockList(), dockIconPx(), prefs.fontScale())
    }

    /**
     * First dock load, off the main thread: the home shell (wallpaper +
     * clock) is already drawn by the time this returns, so startup is
     * never blocked on PackageManager + icon decoding. Later refreshes
     * reuse the AppRepository cache and stay synchronous.
     */
    private fun loadDockAsync() {
        dockLoadPending = true
        Thread {
            val dock = computeDockList()
            val iconPx = dockIconPx()
            val fontScale = prefs.fontScale()
            runOnUiThread {
                dockLoadPending = false
                if (isFinishing) return@runOnUiThread
                applyDock(dock, iconPx, fontScale)
                // First launch: focus the dock's first tile once the
                // adapter is populated (onResume skipped its restore
                // while this load was pending).
                dockRow.post { restoreFocus() }
            }
        }.apply { isDaemon = true; start() }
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
            ?: repo.loadAll().firstOrNull { AppRepository.isIptvApp(it.packageName) }?.packageName
        if (target == null) {
            // v1.4.10: no default and no recognized IPTV player — open
            // the Default apps picker (which now lists every video
            // player) so he picks one once, instead of a dead-end toast.
            closeSidebarOverlay()
            startActivity(
                Intent(this, SettingsActivity::class.java).putExtra("section", "defaults")
            )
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
    /** v1.4.9 HIDDEN APPS: replaces the Favorites view (removed).
     *  The vault is PIN-gated: tapping the sidebar item opens the
     *  existing KidsPinActivity in "vault" mode (same master PIN,
     *  default 0000 — no second PIN system). A correct PIN opens
     *  HiddenAppsActivity, a wrong PIN stays on the PIN screen with
     *  a toast, Back cancels to home. */
    private fun openHiddenApps() {
        closeSidebarOverlay()
        startActivity(
            Intent(this, KidsPinActivity::class.java).putExtra("mode", "vault")
        )
    }

    /** v1.4.10 APP UPDATES (sidebar): the same update flow as
     *  Settings > App updates. When an update is already known
     *  (pendingUpdate — the same state behind the top-bar badge and
     *  the sidebar gold dot), the update dialog re-opens for it;
     *  otherwise a manual check runs, exactly like Settings'
     *  "Check now" (UpdateChecker.checkAndPrompt, manual = true —
     *  toast when up-to-date or when the check fails). */
    private fun openUpdateFromSidebar() {
        closeSidebarOverlay()
        if (pendingUpdate != null) {
            openUpdateDialogFromBadge()
        } else {
            UpdateChecker.checkAndPrompt(this, manual = true)
        }
    }

    /** v1.4.10 ABOUT (sidebar): the same short About as Settings >
     *  About — title + version + Developer + Contact ONLY. No shared
     *  About component exists (SettingsActivity builds its own rows),
     *  so the same 4 lines are built here with the same strings and
     *  the live installed version (never hardcoded). One focusable OK
     *  row dismisses it — remote-only, like the other dialogs. */
    private fun openAboutDialog() {
        closeSidebarOverlay()
        val (_, name) = UpdateChecker.installedVersion(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val titleView = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(Color.WHITE)
            textSize = 24f
            setPadding(8, 0, 8, 12)
        }
        container.addView(titleView)
        val messageView = TextView(this).apply {
            text = listOf(
                getString(R.string.about_version, name),
                getString(R.string.about_developer),
                getString(R.string.about_contact)
            ).joinToString("\n")
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(8, 0, 8, 20)
        }
        container.addView(messageView)
        val dialog = AlertDialog.Builder(
            this, android.R.style.Theme_Material_Dialog_NoActionBar
        ).setView(container).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)
        val okRow = TextView(this).apply {
            text = getString(R.string.ok)
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        FocusHelper.attach(okRow, 12f)
        okRow.setOnClickListener { dialog.dismiss() }
        container.addView(okRow)
        dialog.setOnShowListener { okRow.requestFocus() }
        dialog.show()
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))
    private fun openQuickControl() = startActivity(Intent(this, QuickControlActivity::class.java))
    /** v1.4.23: the system quick menu (Sharp MENU equivalent). */
    private fun openSystemQuickMenu() = startActivity(Intent(this, SystemQuickMenuActivity::class.java))
    private fun openPrayerTimes() = startActivity(Intent(this, PrayerTimesActivity::class.java))

    /** v1.4.7: the TV's own Android Settings app — the launcher only
     *  shows its own settings; picture, sound, network and the rest
     *  live in the system app. Never crashes and never silently does
     *  nothing: no handler (or a throw) shows a toast instead. */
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

    /** v1.4.8 SYSTEM SETTINGS SUBMENU: the sidebar's "System
     *  settings" entry now opens a D-pad-navigable menu of the main
     *  system sections (NeonMenu — same remote-only pattern as the
     *  tile menus: first entry focused, D-pad + OK + Back) instead
     *  of jumping straight to the top-level Settings screen. "All
     *  settings" is the old direct entry. Hidden in Kids Mode with
     *  the rest of the sidebar, so system settings stay unreachable
     *  from Kids Mode. */
    private fun openSystemSettingsMenu() {
        val entries = listOf(
            R.string.system_wifi to Settings.ACTION_WIFI_SETTINGS,
            R.string.system_display to Settings.ACTION_DISPLAY_SETTINGS,
            R.string.system_sound to Settings.ACTION_SOUND_SETTINGS,
            R.string.system_apps to Settings.ACTION_APPLICATION_SETTINGS,
            R.string.system_storage to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            R.string.system_about to Settings.ACTION_DEVICE_INFO_SETTINGS,
            R.string.system_accessibility to Settings.ACTION_ACCESSIBILITY_SETTINGS
        ).map { (labelRes, action) ->
            NeonMenu.Entry(getString(labelRes)) { openSystemSettingsScreen(action) }
        } + NeonMenu.Entry(getString(R.string.system_all)) { openSystemSettings() }
        NeonMenu.show(this, getString(R.string.system_settings), entries)
    }

    /** Open one system Settings screen by action; never crashes,
     *  never silently does nothing — the shared fallback chain in
     *  SystemSettings (v1.4.9): the action itself (stub-aware), then
     *  top-level Settings, then a toast. Display goes through the
     *  explicit TvSettings Display components first, because
     *  ACTION_DISPLAY_SETTINGS has no TvSettings intent-filter. */
    private fun openSystemSettingsScreen(action: String) {
        SystemSettings.openSettingsScreen(this, action)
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
    // OK on the Setting pill opens the sidebar overlay; Left from the
    // dock's first tile does NOT open it any more (v1.3.2 — it simply
    // does nothing); Right from the sidebar returns to the dock (last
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
                R.id.updateBadge -> return "topbar"
                R.id.updateBanner -> return "topbar" // v1.4.3 UPDATE BANNER
                R.id.searchPill -> return "topbar" // v1.4.0 SEARCH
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
                // v1.4.0 SEARCH: in Kids Mode the Setting pill is hidden
                // but the Search pill stays visible — Up must still land
                // on a top-bar element instead of doing nothing.
                if (settingPill.visibility == View.VISIBLE) {
                    settingPill.requestFocus(); true
                } else if (searchPill.visibility == View.VISIBLE) {
                    searchPill.requestFocus(); true
                } else false
            } else false
            "topbar" -> if (dir > 0) focusTile(dockRow, lastDockPosition)
            else false
            else -> false
        }
    }

    /** Left: previous tile. v1.3.2: Left NEVER opens the sidebar any
     * more — not from the first dock tile, not from the Setting pill.
     * The sidebar opens ONLY with OK on the Setting pill (see onCreate).
     * A declined Left simply does nothing in LTR: there is nothing to
     * the left of the first tile / pill, so the framework's default
     * movement (physical remote) and the RemoteBus.moveFocus() fallback
     * (synthetic phone key — handleDirection() is unchanged) both find
     * no target; in RTL declining lets the framework move within the
     * row, as its direction handling dictates. The one exception is
     * Kids Mode, where the Setting pill is hidden: Left from the first
     * tile still opens the sidebar there, because it is the only way
     * to reach "Exit Kids Mode". */
    private fun navigateLeft(): Boolean {
        val focused = window.decorView.findFocus() ?: return false
        return when (sectionOf(focused)) {
            "sidebar" -> false // already at the left edge
            "topbar" -> false // v1.3.2: no sidebar from the pill; nothing to the left
            "dock" -> {
                if (positionInRow(focused) > 0) false // default: previous tile
                else if (prefs.kidsMode) { openSidebarOverlay(); true }
                else false // first tile: decline — nothing to the left (see above)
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
     * DIGIT SHORTCUTS (v1.4.5): pressing 1–9 on home moves FOCUS to
     * the Nth visible dock app in dock order (1 = first, 9 = ninth);
     * 0 is the tenth, if it exists. Focus ONLY — never auto-launch:
     * a single digit must never open an app by accident, OK still
     * launches. Rationale: digits must do something visible and
     * useful on home, and dock-position shortcuts are the standard
     * TV-launcher convention for number keys. Reached from BOTH
     * remotes through onKeyDown: the physical remote's digits arrive
     * there directly, the phone's arrive as synthetic KEYCODE_0..9
     * via onRemoteKey -> dispatchSyntheticKey (one mapping for both,
     * as with the direction keys).
     *
     * Guards (all must hold, otherwise a silent no-op):
     * - not Kids Mode: digits there belong to the PIN screen, which
     *   registers its own RemoteBus listener while foreground;
     * - no move mode active, sidebar closed (home in its normal
     *   state — a digit must never fight a move or steal focus
     *   from the open sidebar);
     * - the activity window has focus: a dialog (tile menu, update
     *   dialog, Game Mode / exact-alarm prompt) owns its own window
     *   and takes window focus, so hasWindowFocus() is false while
     *   one is open. This matters for the PHONE path, which calls
     *   dispatchKeyEvent directly and would otherwise reach onKeyDown
     *   underneath the dialog; physical keys never reach here while
     *   a dialog is open (the dialog's window owns them).
     * - the digit is within the dock: beyond the dock count is a
     *   silent no-op (and shows no hint — a hint for a jump that
     *   did not happen would be a lie).
     *
     * Discoverability: a short toast the FIRST time a digit jumps in
     * a session, never again that session (digitShortcutHintShown).
     * Home has no persistent hints bar to reuse (removed in v1.3),
     * so the one-time toast is the minimal option — no help screen.
     * A digit held by RemoteBus and flushed late (v1.4.5 pending
     * digit) lands here too when home re-registers; that is harmless
     * — focus only, never a launch.
     */
    private fun handleDigitShortcut(digit: Int): Boolean {
        if (prefs.kidsMode) return false
        if (moveTarget != null) return false
        if (isSidebarOpen()) return false
        if (!hasWindowFocus()) return false
        val count = dockAdapter?.itemCount ?: 0
        val index = if (digit == 0) 9 else digit - 1
        if (index >= count) return false
        if (!digitShortcutHintShown) {
            digitShortcutHintShown = true
            Toast.makeText(
                this,
                getString(R.string.toast_digit_shortcut, index + 1),
                Toast.LENGTH_SHORT
            ).show()
        }
        return focusTile(dockRow, index)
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
                // Restore the exact top-bar element (Setting pill or
                // update badge) when it is still visible.
                val target = findViewById<View>(state.viewId)
                    ?.takeIf { it.visibility == View.VISIBLE }
                if (target != null) target.requestFocus()
                else if (settingPill.visibility == View.VISIBLE) settingPill.requestFocus()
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

    /**
     * v1.4.8 MENU: open the options menu for the currently focused
     * dock tile — the SAME menu a long-press opens ([openTileMenu]).
     *
     * ROOT CAUSE (why MENU did nothing on home): the only previous
     * handler was the KEYCODE_MENU branch in [onKeyDown], which read
     * `window.decorView.findFocus()?.tag` directly — it fired only
     * when the focused view itself was a dock tile root carrying an
     * "app:<package>" tag. In every other home focus state (Setting
     * pill, search pill, update badge/banner, sidebar item, the dock
     * row itself, or no focus after a failed restore) the branch
     * declined silently — and on the hardware path PhoneWindow then
     * swallows the key with no visible effect (PhoneWindow.onKeyDown
     * returns true after its options-panel prepare fails, because
     * this launcher has no options menu). The phone path died the
     * same way: dispatchSyntheticKey sends ACTION_DOWN only, which
     * is enough for onKeyDown to fire (digits/arrows prove the path
     * works) — the key simply never matched a tag.
     *
     * This helper is reached from [dispatchKeyEvent] (first stop for
     * BOTH remotes, before the window can swallow the key) and from
     * the [onKeyDown] fallback below, so the two paths cannot drift
     * apart again. It resolves the tile by walking UP from the
     * focused view to the first ancestor (or self) tagged "app:…",
     * so focus landing on a tile child or the row still opens the
     * right tile's menu.
     *
     * Guards (same as long-press): Kids Mode has no tile management
     * ([openTileMenu] also refuses there); no menu during move mode
     * (MENU must not fight a move); the activity window must have
     * focus — the phone path calls dispatchKeyEvent directly and
     * would otherwise reach here underneath a dialog, exactly as
     * [handleDigitShortcut] guards. v1.4.15: when no dock tile is
     * focused (top bar, banner, sidebar) this no longer declines
     * silently — it fell back to [openFallbackTileMenu] (last
     * focused dock tile, first tile if none), so MENU on home always
     * did something visible. v1.4.23: that fallback is replaced by
     * the SYSTEM QUICK MENU ([SystemQuickMenuActivity]) — the user
     * showed us the Sharp TV's own MENU list (Picture Mode / Dolby
     * Sound Mode / Sleep Timer / Source / More) and said that is
     * what he wants, so MENU with no tile focused now opens the
     * launcher's equivalent panel instead of a tile menu. The key
     * is consumed either way and never reaches PhoneWindow's silent
     * swallow. [openFallbackTileMenu] itself is unchanged and still
     * serves the Settings-screen MENU handoff ([pendingFirstTileMenu]).
     * Inside Live TV / any other app this is NOT fixable on this TV
     * (Sharp Android TV 11 / API 30 — no global key injection;
     * AccessibilityService.dispatchKeyEvent needs API 33,
     * performGlobalAction has no Menu action), so nothing here
     * pretends to send MENU to another app.
     */
    private fun openFocusedTileOptions(): Boolean {
        if (prefs.kidsMode) return false // no management inside Kids Mode
        if (moveTarget != null) return false
        if (!hasWindowFocus()) return false // a dialog owns the keys
        var v: View? = window.decorView.findFocus()
        while (v != null) {
            val tag = v.tag as? String
            if (tag != null && tag.startsWith("app:")) {
                val pkg = tag.removePrefix("app:")
                val app = repo.loadAll().firstOrNull { it.packageName == pkg }
                    ?: return openFallbackTileMenu()
                openTileMenu(app)
                return true
            }
            v = v.parent as? View
        }
        // v1.4.23: no tile focused — open the system quick menu
        // (the launcher's equivalent of the Sharp TV's MENU list)
        // instead of the old v1.4.15 fallback tile menu. A tile
        // focus still opens that tile's menu above, unchanged.
        openSystemQuickMenu()
        return true
    }

    /**
     * v1.4.15 MENU fallback: open the options menu for the last
     * focused dock tile ([lastDockPosition], first tile if none yet)
     * — used when MENU is pressed on home with no tile focused, and
     * by the Settings-screen MENU handoff (see
     * [pendingFirstTileMenu]). Returns true whenever the key is
     * consumed: menu opened, or a toast when the dock is empty
     * (no app exists whose menu could open). Kids Mode still
     * refuses (no tile management there) and returns false.
     */
    private fun openFallbackTileMenu(): Boolean {
        if (prefs.kidsMode) return false
        val dock = dockApps()
        if (dock.isEmpty()) {
            Toast.makeText(this, getString(R.string.menu_focus_app_first), Toast.LENGTH_SHORT).show()
            return true
        }
        openTileMenu(dock[lastDockPosition.coerceIn(0, dock.size - 1)])
        return true
    }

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
        // Move works for EVERY app (v1.3.4): the dock is one full custom
        // order, so any tile can move left/right or enter move mode.
        // Moving never stars the app — favorites stay a separate ★.
        entries += NeonMenu.Entry(getString(R.string.menu_move)) { startMoveMode(app) }
        entries += NeonMenu.Entry(getString(R.string.menu_move_left)) {
            repo.moveAppInOrder(app.packageName, -1); refreshRows()
        }
        entries += NeonMenu.Entry(getString(R.string.menu_move_right)) {
            repo.moveAppInOrder(app.packageName, +1); refreshRows()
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
        // Move mode reorders the FULL dock: the working list is every
        // visible app in dock order (v1.3.4 — no longer favorites-only).
        // Confirm writes the whole list back as the stored app order,
        // so non-favorites move exactly like favorites. During move mode
        // the dock still shows ALL apps.
        moveList = dockApps().toMutableList()
        moveHint.visibility = View.VISIBLE
        Toast.makeText(this, getString(R.string.toast_move_mode), Toast.LENGTH_LONG).show()
    }

    private fun cancelMoveMode() {
        moveTarget = null
        moveHint.visibility = View.GONE
    }

    private fun confirmMoveMode() {
        // The working list IS the full dock order — persist it as-is.
        moveTarget?.let { prefs.appOrder = moveList.map { it.packageName } }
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
                        // moveList IS the dock order in progress — do NOT
                        // re-sort it through orderedDockApps (that would
                        // undo the move, the stored order is not updated
                        // until confirm).
                        applyDock(moveList, dockIconPx(), prefs.fontScale())
                        dockRow.scrollToPosition(idx - 1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (idx in 0 until moveList.size - 1) {
                        moveList.add(idx + 1, moveList.removeAt(idx))
                        applyDock(moveList, dockIconPx(), prefs.fontScale())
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
        // v1.4.5 DIGIT SHORTCUTS: 1–9 / 0 jump focus to the Nth dock
        // app (see handleDigitShortcut). Runs AFTER the move-mode
        // block above, so digits never act during a move; the guards
        // inside handleDigitShortcut (Kids Mode, sidebar, dialog,
        // dock size) decide whether the digit does anything at all.
        // Both remotes land here: physical digits arrive via the
        // framework, phone digits via dispatchSyntheticKey.
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            if (handleDigitShortcut(keyCode - KeyEvent.KEYCODE_0)) return true
        }
        // MENU key opens the same context menu as long-press OK.
        // Normally intercepted earlier in dispatchKeyEvent (see
        // openFocusedTileOptions) — this is the fallback for any
        // path that still reaches onKeyDown, same helper, same
        // guards, so the two can never drift apart again.
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (openFocusedTileOptions()) return true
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
        private var items: List<AppInfo>,
        private val iconPx: Int,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<QuickAdapter.VH>() {
        /** Cached child views — no findViewById per bind any more. */
        class VH(val view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.tileIcon)
            val textIcon: TextView = view.findViewById(R.id.tileTextIcon)
            val label: TextView = view.findViewById(R.id.tileLabel)
            val star: TextView = view.findViewById(R.id.favStar)
            val lock: TextView = view.findViewById(R.id.lockBadge)
            /** App bound to this holder (set in onBindViewHolder). */
            var app: AppInfo? = null
        }
        /** Update the list in place — the adapter (and its holders) live on. */
        fun updateItems(newItems: List<AppInfo>) {
            items = newItems
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_quick_tile, parent, false)
            val h = VH(v)
            // Sizes set ONCE per holder (icon size / label size never
            // change without an adapter rebuild — see applyDock).
            h.icon.layoutParams.width = iconPx
            h.icon.layoutParams.height = iconPx
            h.label.textSize = 14f * fontScale
            FocusHelper.attach(v)
            v.setOnClickListener { h.app?.let { onClick(it) } }
            v.setOnLongClickListener { h.app?.let { onLongPress(it) }; true }
            return h
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            h.app = app
            h.lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            if (app.icon != null) {
                h.icon.setImageDrawable(app.icon); h.icon.visibility = View.VISIBLE
                h.textIcon.visibility = View.GONE
            } else {
                h.icon.visibility = View.GONE
                h.textIcon.visibility = View.VISIBLE
                h.textIcon.text = app.label.take(2).uppercase(Locale.getDefault())
            }
            h.label.text = app.label
            // ★ marks favorites ONLY (v1.3: the dock shows all apps, so
            // the star must not be on every tile — it used to be set
            // VISIBLE unconditionally, which was invisible while the
            // dock was favorites-only).
            h.star.visibility = if (app.favorite) View.VISIBLE else View.GONE
            h.view.tag = "app:${app.packageName}"
        }
    }
}
