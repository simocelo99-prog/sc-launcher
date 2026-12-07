package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

/**
 * App search (v1.4.0) — search installed apps by name, from the TV.
 *
 * Opened from the Search pill on the home top bar (MainActivity) or
 * from the Apps grid header (AppsActivity). All logic lives here; the
 * two callers only start this activity (see the "v1.4.0 SEARCH" hook
 * comments there).
 *
 * KEYBOARD (no Leanback dependency in this app, by design — see
 * build.gradle): a plain EditText. Focusing it opens the system's
 * on-screen TV keyboard (Gboard TV on Google TV), which is fully
 * D-pad driven — arrows move across its keys, OK types. There is no
 * custom on-screen keyboard to build or maintain, and no extra
 * dependency. Typing on the phone is NOT wired up: that would need a
 * phone-app + server-protocol change, and the TV-side search is the
 * requirement; the phone remote's arrows/OK still navigate this
 * screen exactly like the physical remote (RemoteBus synthetic keys
 * flow through the same focus movement).
 *
 * MATCHING: the app's label as shown on the tile, case-insensitive
 * (lowercase with the device locale — Arabic has no case, so Arabic
 * labels match as typed; English matches regardless of case). The
 * package name is ALSO matched as a fallback, so "netflix" still
 * finds Netflix even if its label is shown localized. Empty query =
 * the full list (same list as the Apps grid: all visible apps, or
 * Kids-allowed apps only in Kids Mode — hidden apps never appear).
 *
 * REMOTE ONLY: EditText -> Clear pill -> result tiles are all
 * D-pad reachable with the Neon focus frame (FocusHelper). Down from
 * the EditText jumps to the first result tile; Up from the first
 * result row returns to the EditText. OK on a result launches it
 * IMMEDIATELY — no animation gates the launch (same launch gate as
 * AppsActivity: a PIN-locked app opens KidsPinActivity first).
 *
 * AUTO-CLOSE: an app launched from here exits back HERE, not to the
 * home dock, so onResume schedules the same shared auto-close as
 * MainActivity / AppsActivity (see AutoClose) — otherwise the
 * just-exited app would never be killed.
 */
class AppSearchActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var searchInput: EditText
    private lateinit var clearButton: View
    private lateinit var resultCount: TextView
    private lateinit var emptyView: TextView
    private lateinit var grid: RecyclerView

    /**
     * v1.4.18 PIN GATE for lock changes (see MainActivity): the tile
     * menu routes lock/unlock through KidsPinActivity, which verifies
     * the parent PIN first and returns RESULT_OK only on success.
     */
    private val lockPinLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) reloadAll()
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
    private var searchResumed = false

    /** Full unfiltered list (visible apps, or Kids-allowed in Kids Mode). */
    private var allApps: List<AppInfo> = emptyList()
    /** Currently shown list (allApps filtered by the query). */
    private var shownApps: List<AppInfo> = emptyList()
    private var gridAdapter: SearchAdapter? = null
    private var gridFontScale: Float = -1f

    /** App installed/removed while search is open: drop the app-list
     * cache (shared process-wide) and re-apply the current filter. */
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action in listOf(
                    Intent.ACTION_PACKAGE_ADDED,
                    Intent.ACTION_PACKAGE_REMOVED,
                    Intent.ACTION_PACKAGE_REPLACED
                )
            ) {
                AppRepository.invalidateCache()
                reloadAll()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // Follows the launcher's language setting (TvLocale) like every
        // other activity, so hints / counts / empty text render in the
        // chosen language with proper RTL layout direction.
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_search)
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

        searchInput = findViewById(R.id.searchInput)
        clearButton = findViewById(R.id.searchClear)
        resultCount = findViewById(R.id.searchResultCount)
        emptyView = findViewById(R.id.searchEmpty)
        grid = findViewById(R.id.searchGrid)
        grid.layoutManager = GridLayoutManager(this, 6)

        // The search field itself gets the Neon frame too, so the user
        // can always see where the focus is.
        // v1.4.10 (item 9): the field + Clear pill are menu surfaces —
        // bar-colored fill, dark text on a light pick. The result
        // tiles are app tiles (not recolored — the Apps grid covers
        // tiles) and the count / empty texts sit on the wallpaper, so
        // they keep their colors.
        Colors.attachMenuRow(searchInput, prefs.barColor, 16f)
        Colors.attachMenuRow(clearButton, prefs.barColor, 16f)
        if (prefs.barColor != Colors.DEFAULT) {
            searchInput.setTextColor(Colors.menuTextColor(prefs.barColor))
            searchInput.setHintTextColor(Colors.menuMutedTextColor(prefs.barColor))
            (clearButton as? ViewGroup)?.let { group ->
                for (i in 0 until group.childCount) {
                    (group.getChildAt(i) as? TextView)
                        ?.setTextColor(Colors.menuTextColor(prefs.barColor))
                }
            }
        }

        // Live filtering: every keystroke re-filters the already-loaded
        // list — no PackageManager query per keystroke (loadAll() is
        // cached in AppRepository), so typing stays instant.
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })
        // Search key on the soft keyboard: dismiss it and move focus to
        // the first result, so the user can pick with the remote.
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                focusFirstResult()
                true
            } else false
        }
        // Down from the text field: the EditText would otherwise keep
        // the key (single-line, so there is no cursor line to move to —
        // but the framework does not always move focus on its own when
        // an IME is open). Jump explicitly to the first result tile.
        searchInput.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                hideKeyboard()
                focusFirstResult()
            } else false
        }
        // Clear pill: empty the query (full list returns) and put focus
        // back in the text field with the keyboard up.
        clearButton.setOnClickListener {
            searchInput.setText("")
            searchInput.requestFocus()
            showKeyboard()
        }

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

        savedInstanceState?.getString(KEY_QUERY)?.let { searchInput.setText(it) }
        reloadAll()
        // Entry point: the text field is focused and the TV keyboard
        // opens, so the user can start typing immediately.
        searchInput.requestFocus()
        searchInput.post { showKeyboard() }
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
        searchResumed = true
        // v1.4.0 AUTO GAME MODE: an app launched from this screen
        // exits back HERE — restore the pre-game Performance Mode
        // state and remember the game for the picture-settings offer.
        val exitedGamePkg = GameMode.onReturnHome(prefs)
        // Picks up installs / uninstalls / hides done elsewhere, and
        // re-applies the current query on top of the fresh list.
        reloadAll()
        // v1.3.2 AUTO-CLOSE (shared helper): an app launched from this
        // screen exits back HERE — kill it the moment the user lands
        // back, exactly as the home dock and the Apps grid do.
        AutoClose.scheduleAutoClose(this, grid) { searchResumed }
        // v1.4.0 AUTO GAME MODE: offer the Game picture-mode switch
        // for the game just exited (posted after layout).
        exitedGamePkg?.let { pkg -> grid.post { GameMode.maybeShowPrompt(this, prefs, pkg) } }
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
        searchResumed = false
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused tile; arrows and digits go through the
    // shared synthetic-key path (RemoteBus) so they behave exactly
    // like the physical remote — digits type into the search field,
    // Down from the field jumps to the first result via its key
    // listener, and the result grid moves focus itself. Back/Home
    // leave search.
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

    // v1.4.19: select/back blips for the physical remote (the
    // phone remote's OK/Back are covered in onRemoteKey above —
    // that path never goes through dispatchKeyEvent).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        ToneSounds.onDispatchKeyDown(this, event)
        return super.dispatchKeyEvent(event)
    }

    // ---------------- MENU (v1.4.17) ----------------
    // This screen had NO MENU handling at all — MENU died silently
    // here (the one real gap the v1.4.15 fallback left: home and the
    // Apps grid got the fallback, search did not). Same pattern as
    // AppsActivity.onKeyDown: walk UP from the focused view to the
    // first ancestor/self tagged "app:…" (result tiles carry that tag
    // — see SearchAdapter.onBindViewHolder), else fall back to the
    // first SHOWN result's menu, else a toast — never silent.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            var view: View? = window.decorView.findFocus()
            while (view != null) {
                val tag = view.tag as? String
                if (tag != null && tag.startsWith("app:")) {
                    val pkg = tag.removePrefix("app:")
                    val app = shownApps.firstOrNull { it.packageName == pkg }
                    if (app != null) openTileMenu(app) else openFirstResultMenu()
                    return true
                }
                view = view.parent as? View
            }
            // Focus on the search field / Clear pill / no focus yet —
            // open the first shown result's menu so MENU never dies
            // silently on this screen either.
            openFirstResultMenu()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * v1.4.17 MENU fallback: open the first SHOWN result's real
     * options menu (Kids Mode: openTileMenu declines internally).
     * When nothing matches the query there is no menu to open, so
     * show a toast instead — the key is consumed either way, never
     * swallowed silently by the window.
     */
    private fun openFirstResultMenu() {
        val first = shownApps.firstOrNull()
        if (first != null) {
            openTileMenu(first)
        } else {
            Toast.makeText(this, getString(R.string.menu_focus_app_first), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * v1.4.17: a result tile's options menu — same entries as the
     * Apps grid (see AppsActivity.openTileMenu): favorite, hide,
     * move left/right, lock/unlock, uninstall, default IPTV/video.
     * Mutations re-apply the current filter (reloadAll) instead of
     * the grid's refresh(). Kids Mode: no management, declines.
     * The interactive "Move" mode stays dock-only (no move-mode UI
     * on this screen), same as the Apps grid.
     */
    private fun openTileMenu(app: AppInfo) {
        if (prefs.kidsMode) return
        val entries = mutableListOf<NeonMenu.Entry>()
        if (prefs.isFavorite(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_remove_favorite)) {
                prefs.setFavorite(app.packageName, false); reloadAll()
            }
        } else {
            entries += NeonMenu.Entry(getString(R.string.menu_add_favorite)) {
                prefs.setFavorite(app.packageName, true); reloadAll()
            }
        }
        entries += NeonMenu.Entry(getString(R.string.menu_hide_app)) {
            prefs.setHidden(app.packageName, true); reloadAll()
        }
        entries += NeonMenu.Entry(getString(R.string.menu_move_left)) {
            repo.moveAppInOrder(app.packageName, -1); reloadAll()
        }
        entries += NeonMenu.Entry(getString(R.string.menu_move_right)) {
            repo.moveAppInOrder(app.packageName, +1); reloadAll()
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_QUERY, searchInput.text.toString())
    }

    /** Reload the full list from AppRepository and re-apply the query. */
    private fun reloadAll() {
        allApps = if (prefs.kidsMode) {
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else repo.loadVisible()
        applyFilter()
    }

    /**
     * Live filter. Empty query (or only whitespace) shows the FULL
     * list; otherwise the label — the name as shown on the tile —
     * must contain the query, case-insensitively. The package name is
     * matched the same way as a fallback (a localized label can hide
     * the familiar English name). No fake data: both sides come from
     * the real installed-app list.
     */
    private fun applyFilter() {
        val query = searchInput.text.toString().trim().lowercase(Locale.getDefault())
        shownApps = if (query.isEmpty()) {
            allApps
        } else {
            allApps.filter { app ->
                app.label.lowercase(Locale.getDefault()).contains(query) ||
                    app.packageName.lowercase(Locale.getDefault()).contains(query)
            }
        }
        val fontScale = prefs.fontScale()
        if (gridAdapter == null || gridFontScale != fontScale) {
            gridFontScale = fontScale
            gridAdapter = SearchAdapter(shownApps, fontScale, ::launchGated)
            grid.adapter = gridAdapter
        } else {
            gridAdapter!!.updateItems(shownApps)
        }
        // Count + empty state: the count is a real count of the shown
        // list; the empty view replaces the grid (which would otherwise
        // be a blank, focus-less screen) when nothing matches.
        resultCount.text = getString(R.string.search_results_count, shownApps.size)
        if (shownApps.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            grid.visibility = View.GONE
        } else {
            emptyView.visibility = View.GONE
            grid.visibility = View.VISIBLE
        }
    }

    /** Focus the first result tile (no-op when there are no results). */
    private fun focusFirstResult(): Boolean {
        if (shownApps.isEmpty()) return false
        grid.post {
            val child = grid.getChildAt(0) ?: return@post
            child.requestFocus()
        }
        return true
    }

    private fun showKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
        } catch (e: Exception) {
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        } catch (e: Exception) {
        }
    }

    /**
     * Launch gate (same as AppsActivity): a PIN-locked app opens the
     * D-pad PIN entry screen first; unlocked apps launch IMMEDIATELY —
     * no animation may gate this call.
     */
    private fun launchGated(app: AppInfo) {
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

    /** Result tiles: same tile layout + focus frame as the Apps grid. */
    private class SearchAdapter(
        private var items: List<AppInfo>,
        private val fontScale: Float,
        private val onClick: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<SearchAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.gridIcon)
            val label: TextView = view.findViewById(R.id.gridLabel)
            val fav: TextView = view.findViewById(R.id.gridFav)
            val lock: TextView = view.findViewById(R.id.gridLock)
            var app: AppInfo? = null
        }
        fun updateItems(newItems: List<AppInfo>) {
            items = newItems
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_grid_app, parent, false)
            val h = VH(v)
            h.label.textSize = 18f * fontScale
            FocusHelper.attach(v)
            v.setOnClickListener { h.app?.let { onClick(it) } }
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

    companion object {
        private const val KEY_QUERY = "search_query"
    }
}
