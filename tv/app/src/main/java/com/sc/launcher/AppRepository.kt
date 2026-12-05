package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.Toast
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
     * Fire the system uninstall flow; Android itself asks for confirmation.
     *
     * v1.3.4: the old fire-and-forget ACTION_DELETE silently did nothing
     * on this Sharp Google TV — its Leanback PackageInstaller apparently
     * never presents the confirmation, so tapping Uninstall looked dead.
     * Now: resolve-check first, then ACTION_DELETE as the first attempt,
     * and on failure — or when nothing resolves the intent — fall back
     * to the app's system Settings page (ACTION_APPLICATION_DETAILS_SETTINGS),
     * where Uninstall / Disable always works on Google TV. Toasts explain
     * what happened (EN/AR strings); they are posted to the main looper
     * because this is also called from the phone-server thread.
     */
    fun requestUninstall(pkg: String) {
        val pm = context.packageManager
        val deleteIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        @Suppress("DEPRECATION")
        if (deleteIntent.resolveActivity(pm) != null) {
            try {
                context.startActivity(deleteIntent)
                return
            } catch (e: Exception) {
                // Fall through to the Settings fallback below.
            }
        }
        try {
            val settingsIntent = Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$pkg")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settingsIntent)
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
            synchronized(cacheLock) { cachedAll = null }
        }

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
