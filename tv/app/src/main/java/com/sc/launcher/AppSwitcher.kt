package com.sc.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast

/**
 * QUICK-SWITCH BETWEEN THE LAST TWO APPS (v1.4.0).
 *
 * One action jumps back to the previous app the user was in, via its
 * normal launcher intent. Triggered from two places (both cheap, both
 * wired in by a one-line call each):
 *  - Quick Control Center: a "Switch to previous app" row (shows the
 *    target app's real name when one is known).
 *  - Double-press Home on the remote: MainActivity.onNewIntent —
 *    two HOME intents within [DOUBLE_HOME_WINDOW_MS] switch instead
 *    of just returning home.
 *
 * HOW THE PREVIOUS APP IS DETERMINED — no second tracking store, no
 * UsageStatsManager: it reuses the launcher's existing launch history,
 * [Prefs.recentPackages] (most recent first, max 8), which
 * [AppRepository.launch] records on EVERY successful launch — dock,
 * Apps grid, phone /api/launch, PIN-unlock and IPTV alike. A separate
 * UsageStats query would only add apps launched OUTSIDE the launcher
 * (voice assistant, system) at the cost of the PACKAGE_USAGE_STATS
 * permission plus a user grant in Settings; the launch history already
 * covers every launch the user makes through this launcher, so it is
 * not used here.
 *
 * TOGGLE, NOT JUST "BACK TO LAST": a plain most-recent lookup would
 * always return the same app (launching it re-records it at the front
 * of the recent list). [lastSwitchedPkg] — process memory only, the
 * persisted recent list stays the source of truth — remembers the
 * package the last quick-switch launched: if the most recent app IS
 * that package and a second recent app exists, the switch goes to the
 * second one instead, so repeated switches alternate A <-> B. Any
 * manual launch (dock, grid, phone) changes the recent list's head,
 * so the next switch correctly targets the newly launched app instead.
 * A process restart clears the memory, and the first switch after it
 * simply goes to the most recent app — still correct.
 *
 * HONEST LIMITS (never faked):
 *  - No previous app known (fresh boot / nothing launched yet): the
 *    action does NOTHING except a toast saying so — never a fake
 *    switch, never a guessed app.
 *  - The candidate must still be installed AND visible (hidden apps
 *    are excluded, same rule as the Recent row). Uninstalled / hidden
 *    since launch: skipped; if nothing valid remains, toast as above.
 *  - Kids Mode: only kids-allowed apps are candidates.
 *  - A PIN-locked app is NEVER launched directly: the PIN screen
 *    opens first (same "unlock" flow as the dock / Apps grid), and a
 *    correct PIN launches it from there.
 *  - AUTO-CLOSE interplay (v1.3.2): returning home may already have
 *    killed the previous app's background processes, so a switch back
 *    to it is a fresh start through its normal launcher intent — the
 *    switch still lands in the right app, just not a resume.
 *  - DOUBLE-HOME is best-effort: Android delivers the HOME intent to
 *    the default launcher, but some firmwares swallow a Home press
 *    while the launcher is already foreground, so the second press
 *    may never arrive. The Quick Control row always works, which is
 *    why both triggers exist.
 *
 * LAUNCH SPEED (locked): the launch intent fires immediately on the
 * key press / tap — no animation, no delay, nothing gates it.
 */
object AppSwitcher {

    /** Two HOME intents this close together count as a double-press. */
    const val DOUBLE_HOME_WINDOW_MS = 900L

    /** Package the last quick-switch launched (process memory only). */
    @Volatile
    private var lastSwitchedPkg: String? = null

    /**
     * The package a quick-switch would go to right now, or null when
     * no previous app is known. Candidates come from the launch
     * history, filtered to apps that are still installed, still
     * visible, and (in Kids Mode) allowed. The launcher itself is
     * never a candidate.
     */
    fun previousPackage(context: Context, repo: AppRepository, prefs: Prefs): String? {
        val visible = try {
            repo.loadVisible().map { it.packageName }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
        var recents = prefs.recentPackages()
            .filter { it.isNotBlank() && it != context.packageName }
            .filter { it in visible }
            .filter { repo.isInstalled(it) }
        if (prefs.kidsMode) recents = recents.filter { it in prefs.kidsAllowed }
        if (recents.isEmpty()) return null
        // Toggle: just switched to the head of the list and came back —
        // go to the other app instead, so A <-> B alternates.
        return if (recents[0] == lastSwitchedPkg && recents.size > 1) recents[1]
        else recents[0]
    }

    /** Display label of the switch target, or null when there is none. */
    fun previousLabel(context: Context, repo: AppRepository, prefs: Prefs): String? {
        val pkg = previousPackage(context, repo, prefs) ?: return null
        return labelFor(context, pkg)
    }

    /** Real app label from PackageManager (no icon decode, no cache
     * touch) — falls back to the package name, never a blank label. */
    private fun labelFor(context: Context, pkg: String): String {
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
    }

    /**
     * Perform the switch. Returns true when an app was launched or the
     * PIN screen was opened for a locked app; false when there was no
     * previous app (toast shown) or the launch failed (not-installed
     * toast shown). Callers do nothing else — the toast is shown here.
     */
    fun switchPrevious(activity: Activity, repo: AppRepository, prefs: Prefs): Boolean {
        val pkg = previousPackage(activity, repo, prefs)
        if (pkg == null) {
            Toast.makeText(
                activity,
                activity.getString(R.string.switch_no_previous),
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        // PIN-locked: same gate as the dock / Apps grid — PIN screen
        // first, never a direct launch. The switch is NOT recorded:
        // the PIN screen launches via repo.launch() on success, which
        // re-records the app at the front of the recent list.
        if (prefs.isLocked(pkg)) {
            activity.startActivity(
                Intent(activity, KidsPinActivity::class.java)
                    .putExtra("mode", "unlock")
                    .putExtra("package", pkg)
                    .putExtra("label", labelFor(activity, pkg))
            )
            return true
        }
        // Normal launcher intent, fired immediately (see class doc).
        if (!repo.launch(pkg)) {
            repo.toastNotInstalled()
            return false
        }
        lastSwitchedPkg = pkg
        return true
    }

    /** Elapsed-realtime clock for the double-Home window (immune to
     * wall-clock changes, unlike System.currentTimeMillis). */
    fun nowUptimeMs(): Long = SystemClock.uptimeMillis()
}
