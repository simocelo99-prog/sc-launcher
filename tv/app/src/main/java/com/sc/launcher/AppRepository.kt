package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.Toast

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
 */
class AppRepository(private val context: Context, private val prefs: Prefs) {

    fun loadAll(): List<AppInfo> {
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
        if (savedOrder.isEmpty() && infos.isNotEmpty()) {
            prefs.appOrder = infos.sortedBy { it.label }.map { it.packageName }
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
     */
    fun launch(pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            prefs.recordRecent(pkg)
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

    /** Fire the system uninstall flow; Android itself asks for confirmation. */
    fun requestUninstall(pkg: String) {
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun toastNotInstalled() =
        Toast.makeText(context, context.getString(R.string.app_not_installed), Toast.LENGTH_SHORT).show()

    companion object {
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
