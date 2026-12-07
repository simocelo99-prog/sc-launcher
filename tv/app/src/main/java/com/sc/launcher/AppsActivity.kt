package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Full app grid (all visible apps, D-pad navigable).
 * Long-press OK — or the MENU key — opens the same Neon context menu as
 * the home rows (favorites / hide / move / uninstall / defaults).
 */
class AppsActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var grid: RecyclerView
    private lateinit var recentRow: RecyclerView

    /**
     * v1.4.18 PIN GATE for lock changes (see MainActivity): the tile
     * menu routes lock/unlock through KidsPinActivity, which verifies
     * the parent PIN first and returns RESULT_OK only on success.
     */
    private val lockPinLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) refresh()
        }

    private fun requestLockChange(app: AppInfo, lock: Boolean) {
        lockPinLauncher.launch(
            Intent(this, KidsPinActivity::class.java)
                .putExtra("mode", if (lock) "lock_app" else "remove_lock")
                .putExtra("package", app.packageName)
                .putExtra("label", app.label)
        )
    }
    private lateinit var recentTitle: View
    /** True while this activity is resumed on top (see MainActivity.launcherResumed). */
    private var appsResumed = false
    private var apps: List<AppInfo> = emptyList()
    /** Package of the tile focused when leaving (restored exactly on return). */
    private var savedPkg: String? = null
    /**
     * PERFORMANCE (v1.3.2): ONE adapter per row for the life of this
     * activity — refresh() updates the list in place instead of building
     * new adapters (and holders) on every resume. Recreated only when
     * the font scale changes (holders bake the label size at creation).
     */
    private var gridAdapter: GridAdapter? = null
    private var gridFontScale: Float = -1f
    private var recentAdapter: RecentAdapter? = null
    private var recentFontScale: Float = -1f

    /** App installed/removed while the grid is open: drop the app-list
     * cache (shared process-wide) and refresh the grid live. */
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action in listOf(
                    Intent.ACTION_PACKAGE_ADDED,
                    Intent.ACTION_PACKAGE_REMOVED,
                    Intent.ACTION_PACKAGE_REPLACED
                )
            ) {
                AppRepository.invalidateCache()
                refresh()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        prefs = Prefs(this)
        repo = AppRepository(this, prefs)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        findViewById<WallpaperView>(R.id.wallpaper).apply {
            level = prefs.wallpaperLevel
            accent = prefs.accentColor
            staticOnly = prefs.performanceMode
        }
        grid = findViewById(R.id.grid)
        grid.layoutManager = GridLayoutManager(this, 6)
        // v1.4.0 SEARCH (hook): the Search pill in the header opens the
        // app search screen. The search logic itself lives in
        // AppSearchActivity — this is only the entry point.
        findViewById<View>(R.id.searchPill).apply {
            setOnClickListener {
                startActivity(Intent(this@AppsActivity, AppSearchActivity::class.java))
            }
            FocusHelper.attach(this)
        }
        recentRow = findViewById(R.id.recentRow)
        recentTitle = findViewById(R.id.recentTitle)
        recentRow.layoutManager =
            androidx.recyclerview.widget.LinearLayoutManager(
                this, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false
            )
        // RECEIVER_NOT_EXPORTED / the 3-arg overload need API 26+; on
        // API 21-25 use the classic 2-arg registration (same as MainActivity).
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
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(packageReceiver) } catch (e: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): same listener pattern as
        // MainActivity/KidsPinActivity — without it, phone-remote keys
        // died here while MainActivity was paused.
        RemoteBus.listener = this
        appsResumed = true
        // v1.4.0 AUTO GAME MODE: an app launched from this grid exits
        // back HERE — restore the pre-game Performance Mode state and
        // remember the game for the picture-settings offer below.
        val exitedGamePkg = GameMode.onReturnHome(prefs)
        refresh() // picks up uninstalls / hides done elsewhere
        // v1.3.3 AUTO-CLOSE: an app launched from this grid exits back
        // HERE, not to the home dock — schedule the kill from the grid
        // too (shared helper with MainActivity), posted after the grid
        // is drawn, so the app is killed the moment he lands back here.
        AutoClose.scheduleAutoClose(this, grid) { appsResumed }
        // v1.4.0 AUTO GAME MODE: offer the Game picture-mode switch
        // for the game just exited (posted after layout — the dialog
        // must never fight the focus restore below).
        exitedGamePkg?.let { pkg -> grid.post { GameMode.maybeShowPrompt(this, prefs, pkg) } }
        // Focus restore: exact tile if it still exists, else first tile.
        grid.post {
            val pos = savedPkg?.let { pkg -> apps.indexOfFirst { it.packageName == pkg } }
                ?.takeIf { it >= 0 } ?: 0
            if (apps.isNotEmpty()) {
                (grid.layoutManager as? androidx.recyclerview.widget.GridLayoutManager)
                    ?.scrollToPosition(pos)
                grid.post {
                    val lm = grid.layoutManager
                        as? androidx.recyclerview.widget.GridLayoutManager ?: return@post
                    val first = lm.findFirstVisibleItemPosition()
                    val child = if (pos in first..lm.findLastVisibleItemPosition())
                        grid.getChildAt(pos - first) else grid.getChildAt(0)
                    child?.requestFocus()
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
        appsResumed = false
        // Save the focused tile before leaving (e.g. an app was launched).
        val tag = window.decorView.findFocus()?.tag as? String
        if (tag != null && tag.startsWith("app:")) savedPkg = tag.removePrefix("app:")
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused tile (launches the app); arrows go through
    // the shared synthetic-key path (RemoteBus) so they behave exactly
    // like the physical remote — the grid RecyclerView moves focus
    // itself. MENU opens the tile menu via onKeyDown above, same as
    // the physical remote. Back/Home leave the grid.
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
            // Extended phone keys (v1.3.8, same mapping as MainActivity).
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
        finish()
    }

    private fun refresh() {
        // PERFORMANCE (v1.3.2): loadVisible() + loadRecent() used to be
        // two full PackageManager + icon-decode passes per refresh; both
        // now read the one cached loadAll() result in AppRepository.
        apps = if (prefs.kidsMode) {
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else repo.loadVisible()
        val fontScale = prefs.fontScale()
        if (gridAdapter == null || gridFontScale != fontScale ||
            gridAdapter!!.barColor != prefs.barColor
        ) {
            gridFontScale = fontScale
            gridAdapter = GridAdapter(apps, fontScale, ::launchNow, ::openTileMenu, prefs.barColor)
            grid.adapter = gridAdapter
        } else {
            gridAdapter!!.updateItems(apps)
        }

        // Recent row (v1.1: moved here from the home screen): recently
        // used apps, most recent first, max 8. In Kids Mode only allowed
        // apps appear. Hidden when empty.
        val recents = if (prefs.kidsMode) {
            repo.loadRecent().filter { it.packageName in prefs.kidsAllowed }
        } else repo.loadRecent()
        if (recents.isEmpty()) {
            recentTitle.visibility = View.GONE
            recentRow.visibility = View.GONE
        } else {
            recentTitle.visibility = View.VISIBLE
            recentRow.visibility = View.VISIBLE
            if (recentAdapter == null || recentFontScale != fontScale) {
                recentFontScale = fontScale
                recentAdapter = RecentAdapter(recents, fontScale, ::launchNow, ::openTileMenu)
                recentRow.adapter = recentAdapter
            } else {
                recentAdapter!!.updateItems(recents)
            }
        }
    }

    /**
     * Launch gate: a PIN-locked app opens the D-pad PIN entry screen
     * first (same parent PIN as Kids Mode). Unlocked apps launch
     * IMMEDIATELY — no animation may gate this call.
     */
    private fun launchNow(app: AppInfo) {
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

    fun openTileMenu(app: AppInfo) {
        if (prefs.kidsMode) return
        val entries = mutableListOf<NeonMenu.Entry>()
        if (prefs.isFavorite(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_remove_favorite)) {
                prefs.setFavorite(app.packageName, false); refresh()
            }
        } else {
            entries += NeonMenu.Entry(getString(R.string.menu_add_favorite)) {
                prefs.setFavorite(app.packageName, true); refresh()
            }
        }
        entries += NeonMenu.Entry(getString(R.string.menu_hide_app)) {
            prefs.setHidden(app.packageName, true); refresh()
        }
        // Move left/right (v1.3.4): same shared helper as the dock —
        // the grid follows the same stored app order, so a grid move
        // reorders dock and grid consistently. The interactive "Move"
        // mode stays dock-only (the grid has no move-mode UI).
        entries += NeonMenu.Entry(getString(R.string.menu_move_left)) {
            repo.moveAppInOrder(app.packageName, -1); refresh()
        }
        entries += NeonMenu.Entry(getString(R.string.menu_move_right)) {
            repo.moveAppInOrder(app.packageName, +1); refresh()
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
            }
        }
        entries += NeonMenu.Entry(getString(R.string.menu_set_default_video)) {
            prefs.defaultVideo = app.packageName
        }
        NeonMenu.show(this, app.label, entries)
    }

    // v1.4.19: select/back blips for the physical remote (the
    // phone remote's OK/Back are covered in onRemoteKey above —
    // that path never goes through dispatchKeyEvent).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        ToneSounds.onDispatchKeyDown(this, event)
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            // v1.4.8: walk UP from the focused view to the first
            // ancestor/self tagged "app:…" — focus often sits on a
            // tile child (icon/label) whose own tag is null, so
            // reading only the focused view's tag (the old code)
            // silently declined everywhere except the tile root.
            // Same pattern as MainActivity.openFocusedTileOptions().
            var view: View? = window.decorView.findFocus()
            while (view != null) {
                val tag = view.tag as? String
                if (tag != null && tag.startsWith("app:")) {
                    val pkg = tag.removePrefix("app:")
                    val app = apps.firstOrNull { it.packageName == pkg }
                    if (app != null) openTileMenu(app) else openFirstGridMenu()
                    return true
                }
                view = view.parent as? View
            }
            // v1.4.15 fallback: no tile focused (search box, header,
            // no focus yet) — open the first grid app's menu so MENU
            // never dies silently on this screen either.
            openFirstGridMenu()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * v1.4.15 MENU fallback: open the first grid app's real options
     * menu (Kids Mode: openTileMenu declines internally). When the
     * grid is empty there is no menu to open, so show a toast
     * instead — the key is consumed either way, never swallowed
     * silently by the window.
     */
    private fun openFirstGridMenu() {
        val first = apps.firstOrNull()
        if (first != null) {
            openTileMenu(first)
        } else {
            Toast.makeText(this, getString(R.string.menu_focus_app_first), Toast.LENGTH_SHORT).show()
        }
    }

    private class GridAdapter(
        private var items: List<AppInfo>,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit,
        /** Chosen bar color (Prefs.barColor); DEFAULT = the XML tile_bg. */
        var barColor: Int
    ) : RecyclerView.Adapter<GridAdapter.VH>() {
        /** Cached child views — no findViewById / Prefs lookup per bind. */
        class VH(val view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.gridIcon)
            val label: TextView = view.findViewById(R.id.gridLabel)
            val fav: TextView = view.findViewById(R.id.gridFav)
            val lock: TextView = view.findViewById(R.id.gridLock)
            /** v1.4.10 bar tint (null when barColor is DEFAULT). */
            var tint: GradientDrawable? = null
            var app: AppInfo? = null
        }
        /** Update the list in place — the adapter (and its holders) live on. */
        fun updateItems(newItems: List<AppInfo>) {
            items = newItems
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_grid_app, parent, false)
            val h = VH(v)
            h.label.textSize = 18f * fontScale
            // v1.4.9 GRID FIX: rounded-rectangle tiles like the home
            // dock — never circles, whatever the icon-shape setting.
            FocusHelper.attach(v, forceRounded = true)
            // v1.4.10 BAR COLOR: the grid tiles follow prefs.barColor
            // like the dock strip (see Colors.applyBarColor — same
            // 0xCC alpha, 1dp #2A3A6B stroke, 20dp corners).
            // FocusHelper owns the focus swap and paints its own dark
            // unfocused fill, so the bar tint is chained onto its
            // listener: focused keeps the accent glow, unfocused shows
            // the bar color. One drawable per holder — never shared
            // across views. A light bar color also flips the label to
            // dark navy so it stays readable (Colors.menuTextColor);
            // the gold ★ and the 🔒 keep their own colors.
            if (barColor != Colors.DEFAULT) {
                val density = parent.context.resources.displayMetrics.density
                h.tint = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(
                        Color.argb(
                            0xCC, Color.red(barColor),
                            Color.green(barColor), Color.blue(barColor)
                        )
                    )
                    setStroke((1 * density).toInt(), Color.parseColor("#2A3A6B"))
                    cornerRadius = 20 * density
                }
                h.label.setTextColor(Colors.menuTextColor(barColor))
                v.background = h.tint
                val prevListener = v.onFocusChangeListener
                v.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
                    prevListener?.onFocusChange(view, focused)
                    if (!focused) view.background = h.tint
                }
            }
            v.setOnClickListener { h.app?.let { onClick(it) } }
            v.setOnLongClickListener { h.app?.let { onLongPress(it) }; true }
            return h
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            h.app = app
            if (app.icon != null) h.icon.setImageDrawable(app.icon)
            h.label.text = app.label
            h.fav.visibility = if (app.favorite) View.VISIBLE else View.GONE
            h.lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            // v1.4.10: a recycled holder can still carry the focused
            // glow while unfocused — re-assert the bar tint.
            if (h.tint != null && !h.view.hasFocus()) h.view.background = h.tint
            h.view.tag = "app:${app.packageName}"
        }
    }

    /** Recent row: same tile as the grid rows (no "+" tile). */
    private class RecentAdapter(
        private var items: List<AppInfo>,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.VH>() {
        /** Cached child views — no findViewById / Prefs lookup per bind. */
        class VH(val view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.appIcon)
            val textIcon: TextView = view.findViewById(R.id.appTextIcon)
            val label: TextView = view.findViewById(R.id.appLabel)
            val lock: TextView = view.findViewById(R.id.lockBadge)
            var app: AppInfo? = null
        }
        /** Update the list in place — the adapter (and its holders) live on. */
        fun updateItems(newItems: List<AppInfo>) {
            items = newItems
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app_tile, parent, false)
            val h = VH(v)
            h.label.textSize = 15f * fontScale
            // v1.4.9: same rounded-rectangle tiles as the grid below
            // (see the GridAdapter note) — the Recent row never
            // overlapped, but its tiles mixed circles/rounded rects
            // the same way once focus moved through them.
            FocusHelper.attach(v, forceRounded = true)
            v.setOnClickListener { h.app?.let { onClick(it) } }
            v.setOnLongClickListener { h.app?.let { onLongPress(it) }; true }
            return h
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            h.app = app
            if (app.icon != null) {
                h.icon.setImageDrawable(app.icon); h.icon.visibility = View.VISIBLE
                h.textIcon.visibility = View.GONE
            } else {
                h.icon.visibility = View.GONE
                h.textIcon.visibility = View.VISIBLE
                h.textIcon.text = app.label.take(1).uppercase(java.util.Locale.getDefault())
            }
            h.label.text = app.label
            h.lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            h.view.tag = "app:${app.packageName}"
        }
    }
}
