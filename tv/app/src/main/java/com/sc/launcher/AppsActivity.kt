package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Full app grid (all visible apps, D-pad navigable).
 * Long-press OK — or the MENU key — opens the same Neon context menu as
 * the home rows (favorites / hide / move / uninstall / defaults).
 */
class AppsActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private lateinit var grid: RecyclerView
    private var apps: List<AppInfo> = emptyList()
    /** Package of the tile focused when leaving (restored exactly on return). */
    private var savedPkg: String? = null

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
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh() // picks up uninstalls / hides done elsewhere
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
        // Save the focused tile before leaving (e.g. an app was launched).
        val tag = window.decorView.findFocus()?.tag as? String
        if (tag != null && tag.startsWith("app:")) savedPkg = tag.removePrefix("app:")
    }

    private fun refresh() {
        apps = if (prefs.kidsMode) {
            repo.loadAll().filter { it.packageName in prefs.kidsAllowed && !it.hidden }
        } else repo.loadVisible()
        grid.adapter = GridAdapter(apps, ::launchNow, ::openTileMenu)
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
        if (prefs.isLocked(app.packageName)) {
            entries += NeonMenu.Entry(getString(R.string.menu_unlock_app)) {
                prefs.setLocked(app.packageName, false); refresh()
            }
        } else {
            entries += NeonMenu.Entry(getString(R.string.menu_lock_app)) {
                prefs.setLocked(app.packageName, true); refresh()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            val focused = window.decorView.findFocus()
            val tag = focused?.tag as? String
            if (tag != null && tag.startsWith("app:")) {
                val pkg = tag.removePrefix("app:")
                apps.firstOrNull { it.packageName == pkg }?.let { openTileMenu(it) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private class GridAdapter(
        private val items: List<AppInfo>,
        private val onClick: (AppInfo) -> Unit,
        private val onLongPress: (AppInfo) -> Unit
    ) : RecyclerView.Adapter<GridAdapter.VH>() {
        class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_grid_app, parent, false)
            return VH(v)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val app = items[position]
            val icon = h.view.findViewById<ImageView>(R.id.gridIcon)
            val label = h.view.findViewById<TextView>(R.id.gridLabel)
            val fav = h.view.findViewById<TextView>(R.id.gridFav)
            val lock = h.view.findViewById<TextView>(R.id.gridLock)
            if (app.icon != null) icon.setImageDrawable(app.icon)
            label.text = app.label
            label.textSize = 18f * Prefs(h.view.context).fontScale()
            fav.visibility = if (app.favorite) View.VISIBLE else View.GONE
            lock.visibility = if (app.locked) View.VISIBLE else View.GONE
            h.view.tag = "app:${app.packageName}"
            FocusHelper.attach(h.view)
            h.view.setOnClickListener { onClick(app) }
            h.view.setOnLongClickListener { onLongPress(app); true }
        }
    }
}
