package com.sc.launcher

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Storage cleaner screen (v1.4.0) — REAL numbers only.
 *
 * - The launcher's OWN cache is measured live and can be cleared here
 *   with one tap; the result shows the real before → after sizes.
 * - OTHER apps' caches CANNOT be cleared by this launcher (Android
 *   allows each app to clear only its own cache). Per-app sizes come
 *   from StorageStatsManager and need usage access (granted in system
 *   Settings — a row here opens that page); until granted the screen
 *   says so plainly and shows only the launcher's own cache. Tapping
 *   an app opens its system App info page, where its cache can be
 *   cleared — the same page the uninstall fallback opens.
 * - All measuring runs on a background thread; the UI never blocks.
 *   Fully remote-operable: every row is focusable with the Neon frame.
 */
class StorageCleanerActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var rows: LinearLayout
    private lateinit var repo: AppRepository
    private var clearingOwnCache = false
    /** Guards against a slow background pass overwriting a newer load
     *  (e.g. the user pressed Refresh twice, or came back from the
     *  usage-access settings while a pass was still running). */
    private var loadGeneration = 0

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_storage_cleaner)
        prefs = Prefs(this)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        findViewById<WallpaperView>(R.id.wallpaper).apply {
            level = prefs.wallpaperLevel
            accent = prefs.accentColor
            staticOnly = prefs.performanceMode
        }
        repo = AppRepository(this, prefs)
        rows = findViewById(R.id.storageRows)
        val refresh = findViewById<View>(R.id.refreshBtn)
        FocusHelper.attach(refresh, 12f)
        refresh.setOnClickListener { load() }
        load()
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): same listener pattern as
        // MainActivity/KidsPinActivity — without it, phone-remote keys
        // died here while MainActivity was paused.
        RemoteBus.listener = this
        // Re-measure on return: the user may have just granted usage
        // access, or cleared an app's cache from its system page.
        load()
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused row (clear own cache / open an app's
    // system page); arrows go through the shared synthetic-key path
    // (RemoteBus) so they behave exactly like the physical remote —
    // the rows ScrollView moves focus. Back/Home leave the cleaner.
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> window.decorView.findFocus()?.performClick()
            "back" -> onBackPressedDispatcher.onBackPressed()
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

    override fun onHomeRequested() {
        finish()
    }

    private fun load() {
        val generation = ++loadGeneration
        rows.removeAllViews()

        // The honest limit, stated up front — never implied otherwise.
        addNote(getString(R.string.storage_honest_note))

        // ---- The launcher's own cache (always measurable) ----
        val ownValue = addInfoRow(getString(R.string.storage_own_cache), "…")
        addActionRow(getString(R.string.storage_clear_own_cache)) {
            clearOwnCache(ownValue)
        }
        addNote(getString(R.string.storage_kept_update))

        // ---- Usage access: the gate for per-app sizes ----
        val measurable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            StorageCleaner.hasUsageAccess(this)
        when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O -> {
                addNote(getString(R.string.storage_old_android))
            }
            !StorageCleaner.hasUsageAccess(this) -> {
                addNote(getString(R.string.storage_usage_note))
                addActionRow(getString(R.string.storage_grant_usage_access)) {
                    try {
                        startActivity(StorageCleaner.usageAccessIntent())
                    } catch (e: Exception) {
                        Toast.makeText(
                            this,
                            getString(R.string.storage_usage_settings_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                addNote(getString(R.string.storage_usage_denied_only_own))
            }
            else -> {
                addNote(getString(R.string.storage_usage_granted))
            }
        }

        // ---- Per-app list (background measurement) ----
        var measuringNote: TextView? = null
        if (measurable) {
            addNote(getString(R.string.storage_open_app_page_hint))
            measuringNote = addNote(getString(R.string.storage_measuring))
        }

        Thread {
            val ownBytes = StorageCleaner.ownCacheBytes(this)
            val apps = if (measurable) {
                StorageCleaner.measureApps(this, repo.loadAll())
            } else {
                emptyList()
            }
            runOnUiThread {
                if (generation != loadGeneration || isFinishing || isDestroyed) return@runOnUiThread
                ownValue.text = StorageCleaner.formatMb(ownBytes)
                measuringNote?.let { rows.removeView(it) }
                if (!measurable) {
                    focusFirst()
                    return@runOnUiThread
                }
                val totalCache = apps.filter { it.measured }.sumOf { it.cacheBytes }
                addInfoRow(
                    getString(R.string.storage_total_cache),
                    StorageCleaner.formatMb(totalCache)
                )
                if (apps.isEmpty()) {
                    addNote(getString(R.string.storage_no_apps))
                } else {
                    for (app in apps) addAppRow(app)
                }
                focusFirst()
            }
        }.start()
    }

    /** One-tap clear of the launcher's OWN cache, with a real
     *  before → after result. Runs off the main thread; double taps
     *  while a clear is running are ignored. */
    private fun clearOwnCache(ownValue: TextView) {
        if (clearingOwnCache) return
        clearingOwnCache = true
        ownValue.text = getString(R.string.storage_clearing)
        Thread {
            // Both ends are measured inside clearOwnCache (off the main
            // thread — walking the cache dirs can take a moment).
            val result = StorageCleaner.clearOwnCache(this)
            runOnUiThread {
                clearingOwnCache = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                ownValue.text = StorageCleaner.formatMb(result.afterBytes)
                Toast.makeText(
                    this,
                    getString(
                        R.string.storage_cleared,
                        StorageCleaner.formatMb(result.freedBytes),
                        StorageCleaner.formatMb(result.afterBytes)
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    // ---- Rows (same Neon patterns as DeviceInfoActivity / Settings) ----

    private fun addNote(text: String): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(android.graphics.Color.parseColor("#B8C4E0"))
            setPadding(0, 0, 0, 16)
        }
        rows.addView(tv)
        return tv
    }

    /** Label + live value row (item_info_row, as in Device Info).
     *  Returns the value view so the background pass can fill it in. */
    private fun addInfoRow(label: String, value: String): TextView {
        val row = LayoutInflater.from(this).inflate(R.layout.item_info_row, rows, false)
        row.findViewById<TextView>(R.id.infoLabel).text = label
        val valueView = row.findViewById<TextView>(R.id.infoValue)
        valueView.text = value
        // v1.4.10 (item 9): menu surface — bar-colored card, dark
        // text on a light pick (XML card_bg + white / #B8C4E0 when
        // unset, exactly as before).
        val bar = Colors.menuSurfaceBackground(this, prefs.barColor, 24f)
        if (bar != null) row.background = bar
        row.findViewById<TextView>(R.id.infoLabel)
            .setTextColor(Colors.menuMutedTextColor(prefs.barColor))
        valueView.setTextColor(Colors.menuTextColor(prefs.barColor))
        rows.addView(row)
        return valueView
    }

    /** A focusable action row with the Neon focus frame. */
    private fun addActionRow(label: String, onClick: () -> Unit): TextView {
        val row = TextView(this).apply {
            text = label
            textSize = 20f
            // v1.4.10 (item 9): menu surface — bar fill + dark text
            // on a light pick (white when unset, as before).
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
        rows.addView(row)
        return row
    }

    /** One app: icon + label + real sizes. Tapping opens the app's
     *  system App info page, where its cache can be cleared — the
     *  launcher itself cannot clear it. */
    private fun addAppRow(app: StorageCleaner.AppStorage) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_manage_app, rows, false)
        val info = repo.loadAll().firstOrNull { it.packageName == app.packageName }
        row.findViewById<ImageView>(R.id.manageIcon).setImageDrawable(info?.icon)
        // v1.4.10 (item 9): menu surface — label/status flip to dark
        // on a light pick (white / #B8C4E0 when unset, as the XML).
        row.findViewById<TextView>(R.id.manageLabel).apply {
            text = app.label
            setTextColor(Colors.menuTextColor(prefs.barColor))
        }
        row.findViewById<TextView>(R.id.manageStatus).apply {
            text = if (app.measured) {
                getString(
                    R.string.storage_app_sizes,
                    StorageCleaner.formatMb(app.cacheBytes),
                    StorageCleaner.formatMb(app.totalBytes)
                )
            } else {
                getString(R.string.device_unavailable)
            }
            setTextColor(Colors.menuMutedTextColor(prefs.barColor))
        }
        Colors.attachMenuRow(row, prefs.barColor, 12f)
        row.setOnClickListener {
            try {
                startActivity(repo.appSettingsIntent(app.packageName))
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.storage_open_app_page_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        rows.addView(row)
    }

    /** Default focus: the first focusable row, so the remote never
     *  lands nowhere after a (re)load. */
    private fun focusFirst() {
        rows.post {
            for (i in 0 until rows.childCount) {
                val v = rows.getChildAt(i)
                if (v.isFocusable) {
                    v.requestFocus()
                    return@post
                }
            }
        }
    }
}
