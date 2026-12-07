package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Hidden Apps vault (v1.4.9) — replaces the Favorites view (removed
 * 2026-12-06, user decision: "خلي بدل favourit ف القايمه يكون في
 * بدالها التطبيقات اللي خفتها ويكون ليها باسورد"). The sidebar
 * "Hidden apps" entry is PIN-gated (KidsPinActivity "vault" mode)
 * and opens this screen. v1.4.10: the vault PIN is INDEPENDENT of
 * the Kids / per-app lock PIN (Prefs.vaultPin, default 0000,
 * changed from Settings > Kids Mode) — the "vault" mode checks
 * vaultPin, never kidsPin. A correct PIN opens this screen, a
 * wrong PIN stays on the PIN screen with a toast, Back cancels
 * to home. Same grid tiles and the SAME tile options menu as the
 * Apps grid (AppsActivity.openTileMenu, copied here — the menu code
 * lives per-activity in this codebase): OK launches, long-press OK — or
 * the MENU key — opens the menu. The menu offers UNHIDE first
 * (returns the app to the dock / Apps grid at once — refresh()
 * runs after every menu action); favoriting / move / lock /
 * uninstall / defaults are the same as elsewhere.
 *
 * Data: AppRepository.loadAll().filter { it.hidden } — the same
 * hidden set the phone APPS tab toggles (Prefs hiddenApps); hiding
 * an app from the dock/phone makes it appear here, unhiding removes
 * it at once. The ★ favorites data and dock ordering are untouched
 * by this screen. Hidden in Kids Mode with the rest of the sidebar
 * (see MainActivity.applyKidsModeUi), AND guarded here: the activity
 * finishes immediately if Kids Mode is on. Back returns to home
 * (MainActivity sits below this on the stack).
 *
 * Empty state: when nothing is hidden, a friendly message (the
 * empty_hidden_apps text) replaces the grid — never a blank,
 * focus-less screen.
 */
class HiddenAppsActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var grid: RecyclerView
    private lateinit var emptyView: TextView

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
    /** True while this activity is resumed on top (see MainActivity.launcherResumed). */
    private var hiddenResumed = false
    private var hidden: List<AppInfo> = emptyList()
    /** Package of the tile focused when leaving (restored exactly on return). */
    private var savedPkg: String? = null
    /**
     * PERFORMANCE (v1.3.2): ONE adapter for the life of this activity
     * — refresh() updates the list in place instead of building new
     * adapters (and holders) on every resume. Recreated only when
     * the font scale changes (holders bake the label size at creation).
     */
    private var gridAdapter: HiddenAdapter? = null
    private var gridFontScale: Float = -1f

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
        prefs = Prefs(this)
        repo = AppRepository(this, prefs)
        // Kids Mode guard: the sidebar item is hidden in Kids Mode, so
        // this screen is unreachable from there — but finish at once
        // if it is ever started anyway (e.g. a stale phone command).
        if (prefs.kidsMode) {
            finish()
            return
        }
        setContentView(R.layout.activity_hidden_apps)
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
        emptyView = findViewById(R.id.emptyState)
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
        // MainActivity/AppsActivity — without it, phone-remote keys
        // died here while MainActivity was paused.
        RemoteBus.listener = this
        hiddenResumed = true
        // v1.4.0 AUTO GAME MODE: an app launched from this grid exits
        // back HERE — restore the pre-game Performance Mode state and
        // remember the game for the picture-settings offer below.
        val exitedGamePkg = GameMode.onReturnHome(prefs)
        refresh() // picks up apps hidden/unhidden elsewhere
        // v1.3.3 AUTO-CLOSE: an app launched from this grid exits back
        // HERE, not to the home dock — schedule the kill from the grid
        // too (shared helper with MainActivity), posted after the grid
        // is drawn, so the app is killed the moment he lands back here.
        AutoClose.scheduleAutoClose(this, grid) { hiddenResumed }
        // v1.4.0 AUTO GAME MODE: offer the Game picture-mode switch
        // for the game just exited (posted after layout — the dialog
        // must never fight the focus restore below).
        exitedGamePkg?.let { pkg -> grid.post { GameMode.maybeShowPrompt(this, prefs, pkg) } }
        // Focus restore: exact tile if it still exists, else first tile.
        grid.post {
            val pos = savedPkg?.let { pkg -> hidden.indexOfFirst { it.packageName == pkg } }
                ?.takeIf { it >= 0 } ?: 0
            if (hidden.isNotEmpty()) {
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
        hiddenResumed = false
        // Save the focused tile before leaving (e.g. an app was launched).
        if (::grid.isInitialized) {
            val tag = window.decorView.findFocus()?.tag as? String
            if (tag != null && tag.startsWith("app:")) savedPkg = tag.removePrefix("app:")
        }
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused tile (launches the app); arrows go through
    // the shared synthetic-key path (RemoteBus) so they behave exactly
    // like the physical remote — the grid RecyclerView moves focus
    // itself. MENU opens the tile menu via onKeyDown above, same as
    // the physical remote. Back/Home leave the hidden-apps list.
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
        // loadAll() reads the one cached result — no PackageManager
        // pass per refresh — and carries the hidden flag, so the
        // vault is exactly the hidden set, in stored dock order.
        hidden = repo.loadAll().filter { it.hidden }
        val fontScale = prefs.fontScale()
        if (gridAdapter == null || gridFontScale != fontScale) {
            gridFontScale = fontScale
            gridAdapter = HiddenAdapter(hidden, fontScale, ::launchNow, ::openTileMenu)
            grid.adapter = gridAdapter
        } else {
            gridAdapter!!.updateItems(hidden)
        }
        // Empty state: the message replaces the grid (which would
        // otherwise be a blank, focus-less screen) when no app is
        // hidden. Back / Home still leave the screen.
        if (hidden.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            grid.visibility = View.GONE
        } else {
            emptyView.visibility = View.GONE
            grid.visibility = View.VISIBLE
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

    /**
     * The SAME tile options menu as the home dock / Apps grid
     * (AppsActivity.openTileMenu): UNHIDE first (every app here is
     * hidden — unhiding returns it to the dock / Apps grid at once),
     * then favorite / move / lock / uninstall / defaults. Every
     * action refreshes this list at once, so an unhidden app leaves
     * the vault immediately.
     */
    fun openTileMenu(app: AppInfo) {
        if (prefs.kidsMode) return
        val entries = mutableListOf<NeonMenu.Entry>()
        entries += NeonMenu.Entry(getString(R.string.menu_unhide_app)) {
            prefs.setHidden(app.packageName, false); refresh()
        }
        if (prefs.isFavorite(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_remove_favorite)) {
                prefs.setFavorite(app.packageName, false); refresh()
            }
        } else {
            entries += NeonMenu.Entry(getString(R.string.menu_add_favorite)) {
                prefs.setFavorite(app.packageName, true); refresh()
            }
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
                    hidden.firstOrNull { it.packageName == pkg }?.let { openTileMenu(it) }
                    return true
                }
                view = view.parent as? View
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Same tile layout + focus frame as the Apps grid. */
    private class HiddenAdapter(
        private var items: List<AppInfo>,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<HiddenAdapter.VH>() {
        /** Cached child views — no findViewById / Prefs lookup per bind. */
        class VH(val view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.gridIcon)
            val label: TextView = view.findViewById(R.id.gridLabel)
            val fav: TextView = view.findViewById(R.id.gridFav)
            val lock: TextView = view.findViewById(R.id.gridLock)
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
            h.view.tag = "app:${app.packageName}"
        }
    }
}
