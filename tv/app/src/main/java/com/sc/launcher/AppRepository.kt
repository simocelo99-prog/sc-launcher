package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.Locale

/** One launchable app on the TV. */
data class AppInfo(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val order: Int,
    val hidden: Boolean,
    val favorite: Boolean,
    val locked: Boolean = false
)

/**
 * Reads the real installed launchable apps and applies the user's
 * order / hidden / favorite state from [Prefs].
 *
 * PERFORMANCE (v1.3.2): [loadAll] is expensive — it queries
 * PackageManager twice and decodes EVERY app icon — and it used to run
 * on the main thread on every resume / focus restore. The result (list
 * + decoded icons) is now cached process-wide in [cachedAll] and reused
 * by [loadVisible]/[loadFavorites]/[loadRecent], which only re-sort /
 * re-filter the cached list. The cache is invalidated ONLY when the
 * installed set can have changed (package install/remove/replace —
 * see [invalidateCache], called from the activities' package broadcast
 * receivers) or when a Prefs key that feeds [loadAll]'s output changes
 * (order / hidden / favorites / locked — watched via a single
 * SharedPreferences listener registered once per process). Recent-app
 * timestamps do NOT invalidate: [loadRecent] reads them fresh from
 * Prefs on top of the cached list, so launching an app never forces a
 * re-query on the way back home.
 */
class AppRepository(private val context: Context, private val prefs: Prefs) {

    init {
        // One process-wide listener: every AppRepository instance shares
        // the same underlying SharedPreferences file, so one registration
        // covers MainActivity, AppsActivity, SettingsActivity and the
        // phone server — whichever of them changes an app-state key.
        synchronized(cacheLock) {
            if (!prefsListenerRegistered) {
                prefsListenerRegistered = true
                context.applicationContext
                    .getSharedPreferences("sc_launcher", Context.MODE_PRIVATE)
                    .registerOnSharedPreferenceChangeListener(prefsListener)
            }
        }
    }

    fun loadAll(): List<AppInfo> {
        cachedAll?.let { return it }
        synchronized(cacheLock) {
            cachedAll?.let { return it }
            val result = computeLoadAll()
            cachedAll = result
            return result
        }
    }

    private fun computeLoadAll(): List<AppInfo> {
        val pm = context.packageManager
        val seen = LinkedHashMap<String, ResolveInfo>()
        // Leanback apps first, then regular launcher apps; dedupe by package.
        for (category in listOf(
            Intent.CATEGORY_LEANBACK_LAUNCHER,
            Intent.CATEGORY_LAUNCHER
        )) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            val list = pm.queryIntentActivities(intent, 0)
            for (ri in list) {
                val pkg = ri.activityInfo.packageName
                if (pkg == context.packageName) continue // never list ourselves
                seen.putIfAbsent(pkg, ri)
            }
        }
        val savedOrder = prefs.appOrder
        val infos = seen.values.map { ri ->
            val pkg = ri.activityInfo.packageName
            AppInfo(
                packageName = pkg,
                label = ri.loadLabel(pm)?.toString() ?: pkg,
                icon = try { ri.loadIcon(pm) } catch (e: Exception) { null },
                order = savedOrder.indexOf(pkg).let { if (it < 0) Int.MAX_VALUE else it },
                hidden = prefs.isHidden(pkg),
                favorite = prefs.isFavorite(pkg),
                locked = prefs.isLocked(pkg)
            )
        }
        // Persist the discovered order the first time so later reorders are
        // stable even for apps discovered later.
        // v1.3.4: the first-run order is TODAY's dock order — default
        // favorites first, then the rest alphabetically — written in the
        // stored full-order form, because the stored order is now the
        // ONLY ordering rule (orderedDockApps no longer puts favorites
        // first by itself). The default favorites are seeded here too
        // (same set loadFavorites() seeds), so the ★ badges show from
        // the first launch; on a later fresh load the seeded flag stops
        // any re-seed, exactly as before.
        if (savedOrder.isEmpty() && infos.isNotEmpty()) {
            val defaults = infos.filter { app ->
                app.packageName in Prefs.DEFAULT_FAVORITE_PACKAGES || isIptvApp(app.packageName)
            }
            if (defaults.isNotEmpty()) {
                prefs.favoriteApps = defaults.map { it.packageName }.toSet()
            }
            prefs.favoritesSeeded = true
            val favSet = defaults.map { it.packageName }.toSet()
            val ordered = (defaults + infos.filter { it.packageName !in favSet }
                .sortedBy { it.label.lowercase(Locale.getDefault()) })
                .map { it.packageName }
            prefs.appOrder = ordered
            return loadAll()
        }
        return infos.sortedWith(compareBy({ it.order }, { it.label }))
    }

    /** Apps shown on the home rows (hidden apps excluded). */
    fun loadVisible(): List<AppInfo> = loadAll().filter { !it.hidden }

    /**
     * PNG bytes for one app icon (v1.3.8, GET /api/apps/icon).
     * Reuses the cached loadAll() list, so the icon is the same
     * Drawable the dock shows. Encoded once and cached (LRU, 48
     * entries) so repeat requests are cheap; the /api/apps list
     * payload itself stays light (no icons in it). Returns null when
     * the package is unknown or has no icon. The cache is dropped
     * with the app list in [invalidateCache].
     */
    fun appIconPng(pkg: String): ByteArray? {
        val app = loadAll().firstOrNull { it.packageName == pkg } ?: return null
        val icon = app.icon ?: return null
        synchronized(cacheLock) {
            iconPngCache[pkg]?.let { return it }
            val png = drawableToPng(icon) ?: return null
            iconPngCache[pkg] = png
            return png
        }
    }

    /** Encode a launcher icon Drawable to PNG bytes. Bitmap icons are
     * used as-is; anything else is drawn onto a fresh bitmap. A COPY
     * of the Drawable is drawn (never the shared dock instance), so
     * setBounds() here cannot disturb a tile that is on screen. */
    private fun drawableToPng(drawable: Drawable): ByteArray? {
        return try {
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                drawable.bitmap
            } else {
                val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
                val w = copy.intrinsicWidth.takeIf { it > 0 } ?: 192
                val h = copy.intrinsicHeight.takeIf { it > 0 } ?: 192
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                    val canvas = Canvas(bmp)
                    copy.setBounds(0, 0, w, h)
                    copy.draw(canvas)
                }
            }
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            out.toByteArray()
        } catch (e: Exception) {
            null
        }
    }

    /** Quick Access row = the favorites row. */
    fun loadFavorites(): List<AppInfo> {
        val all = loadVisible()
        val favs = all.filter { it.favorite }
        if (favs.isNotEmpty()) {
            // Existing user (already seeded, or chose favorites): the
            // seeded flag may still be false from before v1.3.1 — stamp
            // it now so an emptied list is never re-seeded later.
            prefs.favoritesSeeded = true
            return favs
        }
        // Empty stored favorites AND seeded: the user explicitly emptied
        // them (or restored an empty set) — respect it, NEVER re-seed.
        if (prefs.favoritesSeeded) return emptyList()
        // True first run: default favorites = IPTV + YouTube + Netflix + Prime
        // (only the ones actually installed). Persist so the user can edit.
        val defaults = all.filter { app ->
            app.packageName in Prefs.DEFAULT_FAVORITE_PACKAGES || isIptvApp(app.packageName)
        }
        if (defaults.isNotEmpty()) {
            prefs.favoriteApps = defaults.map { it.packageName }.toSet()
        }
        // Stamp the flag even when no defaults matched (e.g. none of the
        // default apps installed): seeding was attempted once, and a later
        // install must NOT auto-favorite itself.
        prefs.favoritesSeeded = true
        return defaults
    }

    /** Recently used apps, most recent first, max 8, visible only. */
    fun loadRecent(): List<AppInfo> {
        val byPkg = loadVisible().associateBy { it.packageName }
        return prefs.recentPackages().take(8).mapNotNull { byPkg[it] }
    }

    /**
     * One-step reorder (v1.3.4, shared by the home dock, the Apps grid
     * and Settings > Manage Apps): shift ANY visible app one position
     * left/up (delta -1) or right/down (delta +1) in the full stored
     * app order, persisted immediately via [Prefs.appOrder] — no move
     * mode, no confirm step. This is the same swap SettingsActivity
     * used to do on loadAll(); the list here is the visible dock/grid
     * list, so a move reorders dock and grid consistently. At the edges
     * (first app moving left, last moving right) it is a no-op and
     * returns false. Favorites are NOT touched: starring is a separate
     * ★ badge, never a side effect of moving.
     */
    fun moveAppInOrder(pkg: String, delta: Int): Boolean {
        val order = loadVisible().map { it.packageName }.toMutableList()
        val idx = order.indexOf(pkg)
        val target = idx + delta
        if (idx < 0 || target < 0 || target >= order.size) return false
        order.add(target, order.removeAt(idx))
        prefs.appOrder = order
        return true
    }

    fun isInstalled(pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(pkg, 0) != null
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Launch an app. LOCKED RULE: fire the intent IMMEDIATELY on the key
     * press — no animation, no delay, nothing on the UI thread may gate it.
     * Every successful launch (TV remote AND phone /api/launch, which both
     * funnel through here) records the launch time for the Recent row.
     * It also records the package in [pendingAutoClose] so
     * MainActivity / AppsActivity can auto-close it when the user exits
     * back to the launcher (v1.3.2, set-based since v1.3.3). PIN-unlock
     * launches (KidsPinActivity) and the Apps grid funnel through here
     * too, so they are covered as well.
     */
    fun launch(pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            prefs.recordRecent(pkg)
            // v1.4.0 AUTO GAME MODE: runs AFTER startActivity returns,
            // so detection can never delay the game opening — and only
            // on a successful launch (a failed launch must not flip
            // Performance Mode). Covers every path: dock, grid, search,
            // PIN-unlock and the phone /api/launch (all funnel here).
            GameMode.onGameLaunched(context, prefs, pkg)
            synchronized(pendingLock) { pendingAutoClose.add(pkg) }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun launchIptv(): Boolean {
        // 1) stored default IPTV player, if still installed.
        prefs.defaultIptv?.let { if (isInstalled(it)) return launch(it) }
        // 2) any known IPTV player installed on the device.
        KNOWN_IPTV_PACKAGES.firstOrNull { isInstalled(it) }?.let { return launch(it) }
        return false
    }

    fun launchVideoDefault(): Boolean {
        prefs.defaultVideo?.let { if (isInstalled(it)) return launch(it) }
        return false
    }

    /**
     * Uninstall an app: open the app's system Settings page
     * (ACTION_APPLICATION_DETAILS_SETTINGS) immediately, where the
     * user taps Uninstall there. The system page always shows
     * Uninstall / Disable on Google TV.
     *
     * v1.4.1 REVERT to the v1.3.6 behavior: the PackageInstaller
     * path (`packageInstaller.uninstall()` + status receiver) is
     * REMOVED after two field failures on this Sharp Google TV —
     * v1.3.7 (no dialog, no Settings page) and v1.3.7.1 / v1.4.0
     * (FLAG_MUTABLE fix, still no dialog, confirmed 2026-12-06).
     * The Settings page is the ONLY path because it was
     * field-confirmed working on this exact TV on 2026-12-05
     * (long-press CastPlayTV -> tile menu -> Uninstall -> system
     * App info page opened).
     *
     * ACTION_DELETE and ACTION_UNINSTALL_PACKAGE are NOT used
     * either: both silently did nothing on this TV (v1.3.4).
     *
     * Delegates to [openAppSettings]; signature unchanged so the
     * tile menu, Apps grid menu, Settings menu and phone API all
     * keep working with no changes.
     */
    fun requestUninstall(pkg: String) {
        openAppSettings(pkg)
    }

    /**
     * The system App info page intent for a package — the same page
     * [requestUninstall] opens. Shared (v1.4.0): the Storage
     * cleaner opens this page per app so the user can clear that app's
     * cache there, which this launcher cannot do itself. Built here so
     * both call sites use exactly the same intent.
     */
    fun appSettingsIntent(pkg: String): Intent = Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:$pkg")
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * Open the app's system App info page (v1.3.6 behavior, restored
     * as the ONLY uninstall path in v1.4.1 — see [requestUninstall]).
     * The page always shows Uninstall / Disable on Google TV. Also
     * used by the v1.4.0 Storage cleaner per app (via
     * [appSettingsIntent]).
     *
     * Starts the intent from the APPLICATION context, not the repo's
     * (possibly Activity) context, so it works even if the Activity
     * that opened the menu is already destroyed.
     */
    private fun openAppSettings(pkg: String) {
        try {
            context.applicationContext.startActivity(appSettingsIntent(pkg))
            toastOnMain(R.string.toast_uninstall_open_settings)
        } catch (e: Exception) {
            toastOnMain(R.string.toast_uninstall_failed)
        }
    }

    /** Toast from any thread (requestUninstall is also called from the
     * phone-server thread, where a direct Toast would crash). */
    private fun toastOnMain(resId: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                Toast.makeText(context, context.getString(resId), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
            }
        }
    }

    fun toastNotInstalled() =
        Toast.makeText(context, context.getString(R.string.app_not_installed), Toast.LENGTH_SHORT).show()

    companion object {
        // ---- loadAll() cache (v1.3.2, see the class doc) ----
        /** Process-wide cached loadAll() result (list + decoded icons). */
        @Volatile
        private var cachedAll: List<AppInfo>? = null
        private val cacheLock = Any()
        /** Prefs keys whose change alters loadAll()'s output. NOTE: the
         * recent-apps key is deliberately NOT here — loadRecent() reads
         * it fresh from Prefs on top of the cached list, so a launch
         * never forces a re-query. */
        private val APP_STATE_KEYS = setOf(
            Prefs.KEY_ORDER, Prefs.KEY_HIDDEN, Prefs.KEY_FAVORITES, Prefs.KEY_LOCKED
        )
        private var prefsListenerRegistered = false
        private val prefsListener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key in APP_STATE_KEYS) invalidateCache()
            }

        /**
         * Drop the cached app list. Call when the installed set may have
         * changed (package install/remove/replace broadcast) — app-state
         * changes (hide/favorite/order/lock) invalidate automatically
         * via the Prefs listener above.
         */
        fun invalidateCache() {
            synchronized(cacheLock) {
                cachedAll = null
                iconPngCache.clear()
            }
            // v1.4.0 AUTO GAME MODE: a package install/remove/replace
            // can change which apps are games — drop the cached game
            // list too (GameMode.invalidateCache).
            GameMode.invalidateCache()
        }

        /** LRU cache of encoded icon PNGs (see [AppRepository.appIconPng]):
         * 48 entries is ~a full app list on most TVs; eldest evicted
         * first. Guarded by [cacheLock], cleared with the app list. */
        private val iconPngCache = object : LinkedHashMap<String, ByteArray>(48, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
                return size > ICON_PNG_CACHE_MAX
            }
        }
        private const val ICON_PNG_CACHE_MAX = 48

        /**
         * AUTO-CLOSE (v1.3.2, set-based since v1.3.3): packages of the
         * apps successfully launched through [launch] (any path: dock,
         * Apps grid, phone /api/launch, PIN-unlock, IPTV) that have not
         * been auto-closed yet. MainActivity and AppsActivity read and
         * clear the set on resume (see [consumePendingAutoClose]) and
         * kill those apps' background processes once the user is back
         * on the launcher.
         *
         * A SET, not a single slot (v1.3.3 fix): with one slot, launching
         * a second app before returning home overwrote the first
         * package, so the first app was never auto-closed. All access
         * is guarded by [pendingLock]: launch() runs on the main thread
         * and on the phone-server thread; the read happens on the main
         * thread.
         */
        private val pendingAutoClose = mutableSetOf<String>()
        private val pendingLock = Any()

        /** Read all pending packages and clear the set, so each app is
         * only auto-closed once — a later resume (e.g. back from
         * Settings) must not re-kill it. Returns an empty set when no
         * app was launched (first launch, return from Settings, ...). */
        fun consumePendingAutoClose(): Set<String> {
            synchronized(pendingLock) {
                if (pendingAutoClose.isEmpty()) return emptySet()
                val copy = pendingAutoClose.toSet()
                pendingAutoClose.clear()
                return copy
            }
        }

        /** Put packages back into the pending set (v1.3.3): when a
         * scheduled kill is dropped because the user left the launcher
         * again before the posted runnable ran, the packages are
         * re-queued instead of lost, so the next resume retries. */
        fun requeuePendingAutoClose(pkgs: Set<String>) {
            synchronized(pendingLock) { pendingAutoClose.addAll(pkgs) }
        }

        val KNOWN_IPTV_PACKAGES = listOf(
            "ar.tvplayer.tv", "com.nst.iptv", "com.tivimate", "com.tivimate.tv",
            "com.iptv.smarters", "com.smarters.iptv", "com.xtream.iptv",
            "com.tiviplayer", "com.iptv.player", "com.livenettv",
            "com.perfect.player", "com.televizo", "com.ottplayer"
        )
        val YOUTUBE_PACKAGES = listOf(
            "com.google.android.youtube.tv", "com.google.android.youtube"
        )
        val NETFLIX_PACKAGES = listOf("com.netflix.ninja")
        val PRIME_PACKAGES = listOf(
            "com.amazon.amazonvideo.livingroom", "com.amazon.avod"
        )

        fun isIptvApp(pkg: String): Boolean =
            KNOWN_IPTV_PACKAGES.contains(pkg) || pkg.contains("iptv", ignoreCase = true)
    }
}
