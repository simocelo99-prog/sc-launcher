package com.sc.launcher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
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
     * v1.4.10 — every app that can play video, for the Default apps
     * pickers (Settings > Default apps). ALL launcher apps UNION every
     * installed ACTION_VIEW video/* handler, deduplicated by package,
     * in dock order (non-launcher handlers sort after, by label).
     *
     * The old IPTV picker filtered on [isIptvApp] — a hardcoded list
     * plus "iptv" in the package name — so real players the user has
     * (NOVA, LiveTV, MBC Shahid, Yango Play, …) never appeared and
     * only PLAYSTOP was listed. A video/IPTV player is picked from
     * this list instead; the stored default is used by
     * [launchIptv]/[launchVideoDefault] and by MainActivity.openIptv.
     *
     * HONEST LIMIT: the ACTION_VIEW video/* half needs a matching
     * <queries> entry in the manifest to see anything on Android 11+
     * (targetSdk 34); the manifest declares only MAIN/LAUNCHER +
     * ACTION_VIEW passthrough today, so on this TV the union is
     * effectively the launcher list — which already covers every
     * player with an icon. The query is still run (and guarded):
     * it finds icon-less players on older APIs and the moment the
     * manifest entry is added, with no code change.
     */
    fun loadVideoCapableApps(): List<AppInfo> {
        val all = loadAll()
        val seen = all.map { it.packageName }.toMutableSet()
        val pm = context.packageManager
        val videoIntent = Intent(Intent.ACTION_VIEW).apply { type = "video/*" }
        val handlers = try {
            pm.queryIntentActivities(videoIntent, 0)
        } catch (e: Exception) {
            emptyList()
        }
        val extra = handlers.mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == context.packageName || pkg in seen) return@mapNotNull null
            seen += pkg
            AppInfo(
                packageName = pkg,
                label = ri.loadLabel(pm)?.toString() ?: pkg,
                icon = try { ri.loadIcon(pm) } catch (e: Exception) { null },
                order = Int.MAX_VALUE,
                hidden = false,
                favorite = false,
                locked = false
            )
        }.sortedBy { it.label.lowercase(Locale.getDefault()) }
        return all + extra
    }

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
     * Mutable per-uninstall-attempt state (v1.3.7). Written on the main
     * thread (status receiver + timeout runnable) and read on
     * requestUninstall's calling thread at setup — hence @Volatile,
     * not plain vars. [fallbackFired] is the once-only guard for the
     * Settings fallback; [settled] marks a terminal status so the
     * timeout and the receiver are both dropped exactly once.
     */
    private class UninstallState {
        @Volatile var fallbackFired = false
        @Volatile var settled = false
        @Volatile var registered = false
    }

    /**
     * Fire the system uninstall flow; Android itself asks for confirmation.
     *
     * v1.4.2: RESTORED from v1.4.0 — the v1.4.1 revert is undone.
     * ROOT CAUSE (proved from AOSP source): the manifest never
     * declared android.permission.REQUEST_DELETE_PACKAGES, which
     * PackageInstallerService.uninstall() enforces for targetSdk >= P
     * (throws SecurityException synchronously) and which
     * UninstallerActivity also requires (it silently finishes without
     * it). That is why v1.3.7 / v1.4.0 showed the failure toast with
     * no dialog and no status callback. The FLAG_MUTABLE theory is
     * REFUTED — uninstall() throws before any PendingIntent is used.
     * The permission is now declared in the manifest (normal
     * protection level, auto-granted at install), so this v1.4.0 code
     * is correct as-is.
     *
     * v1.3.7: FIRST attempt is PackageInstaller's own API —
     * `packageInstaller.uninstall(pkg, statusReceiver)` — with a
     * dynamically-registered status receiver. The system answers with
     * STATUS_PENDING_USER_ACTION + EXTRA_INTENT (the small confirmation
     * dialog, which this code starts) and then a terminal status
     * (STATUS_SUCCESS / STATUS_FAILURE_ABORTED / other failure).
     *
     * v1.3.4 ACTION_DELETE and ACTION_UNINSTALL_PACKAGE are NOT used:
     * both silently did nothing on this Sharp Google TV — the intent
     * resolved and startActivity() returned normally, but NO
     * confirmation UI was ever presented, so the tap looked dead.
     *
     * TIMEOUT FALLBACK (~20 s): if NO status callback arrives at all
     * (the dialog never appeared on this TV), the v1.3.6 Settings page
     * is opened exactly once — see [openAppSettings]. A callback
     * arriving at all cancels the timeout, so the fallback can never
     * fire after the flow proved alive; a LATE callback after the
     * fallback only toasts, never opens Settings again.
     *
     * v1.3.7.1: two fixes for the v1.3.7 field failure (no dialog AND
     * no Settings page, 2026-12-06): the status PendingIntent is now
     * FLAG_MUTABLE so the framework can fill in the status extras,
     * and [openAppSettings] starts from the application context so
     * the delayed fallback cannot throw on a stale Activity.
     *
     * Cancel (STATUS_FAILURE_ABORTED) and any other failure only toast
     * — the user chose not to uninstall, so Settings is NOT opened.
     *
     * The receiver is registered on the APPLICATION context (this repo
     * is also built with Activity contexts, which may die while the
     * confirmation dialog is up) BEFORE uninstall() is called, so the
     * first status callback can never be missed. Registration uses the
     * same SDK-gated RECEIVER_NOT_EXPORTED pattern as MainActivity /
     * AppsActivity: targetSdk 34 REQUIRES the export flag on API 33+
     * (SecurityException without it), and the 3-arg overload needs
     * API 26+. Toasts are posted to the main looper because this is
     * also called from the phone-server thread (LauncherServer.mainCall
     * runs it on the main thread, but falls back to the server thread
     * if the main thread does not answer within 5 s).
     */
    fun requestUninstall(pkg: String) {
        val appContext = context.applicationContext
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val state = UninstallState()
        var receiver: BroadcastReceiver? = null
        var timeoutRunnable: Runnable? = null

        // Unregister exactly once, from any path — never throws
        // (already-unregistered is swallowed).
        fun unregisterQuietly() {
            if (!state.registered) return
            state.registered = false
            try {
                receiver?.let { appContext.unregisterReceiver(it) }
            } catch (e: Exception) {
            }
        }

        // A terminal status arrived: stop the timeout, drop the receiver.
        fun settle() {
            if (state.settled) return
            state.settled = true
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            unregisterQuietly()
        }

        try {
            // Timeout: no status callback within ~20 s means the system
            // dialog never appeared — open the v1.3.6 Settings fallback
            // exactly once. The receiver is deliberately NOT unregistered
            // here: a late status callback must still be able to toast
            // (success / cancelled / failed) — it just must never open
            // Settings again (guarded by fallbackFired). Its lifetime
            // is still bounded: if nothing ever arrives it is dropped
            // after a further 60 s.
            timeoutRunnable = Runnable {
                if (state.settled || state.fallbackFired) return@Runnable
                state.fallbackFired = true
                openAppSettings(pkg)
                mainHandler.postDelayed(
                    { unregisterQuietly() },
                    UNINSTALL_RECEIVER_GRACE_MS
                )
            }

            // Local val (not the var above): passing the var would rely
            // on a smart cast the compiler cannot prove, because the
            // var is also read by unregisterQuietly().
            val statusReceiverObj = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val status = intent.getIntExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE
                    )
                    when (status) {
                        PackageInstaller.STATUS_SUCCESS -> {
                            settle()
                            toastOnMain(R.string.toast_uninstall_success)
                        }
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            // The flow is alive: cancel the timeout —
                            // the confirmation dialog is the whole
                            // point, and it may take a moment to appear.
                            // NOT terminal: keep the receiver registered
                            // for the final success / aborted result.
                            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                            @Suppress("DEPRECATION")
                            val confirm =
                                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            if (confirm != null) {
                                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                try {
                                    appContext.startActivity(confirm)
                                } catch (e: Exception) {
                                }
                            } else {
                                // The docs guarantee EXTRA_INTENT
                                // accompanies this status; if it is
                                // missing the flow is broken — report it
                                // instead of hanging silently.
                                settle()
                                toastOnMain(R.string.toast_uninstall_failed)
                            }
                        }
                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            // User cancelled the confirmation: respect
                            // it — do NOT open Settings.
                            settle()
                            toastOnMain(R.string.toast_uninstall_cancelled)
                        }
                        else -> {
                            // Any other failure: report it, do NOT open
                            // Settings (only the timeout path does).
                            settle()
                            toastOnMain(R.string.toast_uninstall_failed)
                        }
                    }
                }
            }

            // Register BEFORE calling uninstall(), so the first status
            // callback can never be missed.
            receiver = statusReceiverObj
            val filter = IntentFilter(ACTION_UNINSTALL_STATUS + pkg)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.registerReceiver(
                    statusReceiverObj, filter, Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(statusReceiverObj, filter)
            }
            state.registered = true

            val statusIntent = Intent(ACTION_UNINSTALL_STATUS + pkg)
                .setPackage(context.packageName)
            // v1.3.7.1: FLAG_MUTABLE, not FLAG_IMMUTABLE. The framework
            // delivers the status by filling EXTRA_STATUS / EXTRA_INTENT
            // into this PendingIntent when it sends it — an immutable
            // PendingIntent cannot be filled in, so on this Sharp TV the
            // status callback NEVER arrived and the confirmation dialog
            // never appeared (field failure v1.3.7, 2026-12-06). AOSP
            // uses FLAG_MUTABLE for uninstall status receivers.
            val statusReceiver = PendingIntent.getBroadcast(
                appContext,
                pkg.hashCode(),
                statusIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            ).intentSender

            timeoutRunnable?.let { mainHandler.postDelayed(it, UNINSTALL_TIMEOUT_MS) }
            context.packageManager.packageInstaller.uninstall(pkg, statusReceiver)
        } catch (e: Exception) {
            // Registration failed, uninstall() threw, or anything else
            // before the flow started: stop the timeout (if posted),
            // drop the receiver, report the failure. uninstall() is the
            // last statement in the try, so a throw here can never
            // cancel a flow that already started.
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            unregisterQuietly()
            toastOnMain(R.string.toast_uninstall_failed)
        }
    }

    /**
     * The system App info page intent for a package — the same page
     * the uninstall fallback opens below. Shared (v1.4.0): the Storage
     * cleaner opens this page per app so the user can clear that app's
     * cache there, which this launcher cannot do itself. Built here so
     * both call sites use exactly the same intent.
     */
    fun appSettingsIntent(pkg: String): Intent = Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:$pkg")
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * v1.3.6 Settings fallback, used ONLY by the uninstall timeout
     * (v1.3.7): the app's Settings page always shows Uninstall /
     * Disable on Google TV. Never called on cancel or failure.
     *
     * v1.3.7.1: starts the intent from the APPLICATION context, not
     * the repo's (possibly Activity) context. The timeout fires ~20 s
     * after the menu tap, by which time the Activity that opened the
     * menu may be destroyed — starting from that stale context threw
     * and the fallback silently failed on v1.3.7 (field failure
     * 2026-12-06: "Could not open uninstall" toast). FLAG_ACTIVITY_NEW_TASK
     * was already set; the context was the problem, not the flag.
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
        // ---- Uninstall via PackageInstaller (v1.3.7) ----
        /** No status callback within this long → the system dialog
         * never appeared: open the v1.3.6 Settings fallback once. */
        private const val UNINSTALL_TIMEOUT_MS = 20_000L
        /** After the timeout fallback, keep the status receiver alive
         * this long for a late callback (toast only), then drop it so
         * a dead flow cannot leak a receiver. */
        private const val UNINSTALL_RECEIVER_GRACE_MS = 60_000L
        /** Status-broadcast action, suffixed with the package name so
         * each uninstall attempt has its own action + requestCode. */
        private const val ACTION_UNINSTALL_STATUS =
            "com.sc.launcher.UNINSTALL_STATUS."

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
