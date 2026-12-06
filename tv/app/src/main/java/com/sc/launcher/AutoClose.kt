package com.sc.launcher

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.view.View

/**
 * AUTO-CLOSE + CLOSE ALL (v1.3.2, shared helper since v1.3.3).
 *
 * Both MainActivity (home dock) and AppsActivity (app grid) schedule the
 * same auto-close on resume, so the kill logic, the exclusions and the
 * background-thread behaviour live here exactly once and cannot drift
 * between the two activities.
 *
 * The kill is ActivityManager.killBackgroundProcesses — a
 * background-process kill, NOT a system force-stop: the app's data,
 * defaults and state are untouched, and Android may restart its
 * background components if needed. HONEST LIMIT: Android only lets
 * killBackgroundProcesses kill truly cached processes — an app running
 * a service (IPTV players, Spotify, App Locker, ...) survives it, and
 * no sideloaded launcher can force-stop it (forceStopPackage needs a
 * signature|privileged permission). Close All therefore closes
 * everything it CAN close; it cannot force-stop service apps.
 */
object AutoClose {

    /** True when [pkg] may be killed. Excluded: blank, the launcher
     * itself (exact package match — the double-guard: [killApp] and
     * [closeAllRunning] both check this, so the launcher can never
     * kill itself even if called with its own package), and core
     * Android system packages ("android" / "com.android.*").
     * Preinstalled user-facing apps (Netflix, YouTube, Prime Video,
     * ...) are NOT excluded: on a Google TV they carry FLAG_SYSTEM,
     * and excluding all of them would gut the feature. */
    fun shouldKill(pkg: String, ownPackage: String): Boolean {
        if (pkg.isBlank()) return false
        if (pkg == ownPackage) return false
        if (pkg == "android" || pkg.startsWith("com.android.")) return false
        return true
    }

    /** Kill one app's background processes (best effort — never throws). */
    fun killApp(context: Context, pkg: String) {
        if (!shouldKill(pkg, context.packageName)) return
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.killBackgroundProcesses(pkg)
        } catch (e: Exception) {
            // Best effort: the app was uninstalled since, or the kill
            // was refused — the launcher must never crash over this.
        }
    }

    /**
     * CLOSE ALL (v1.3.3): kill the background processes of every
     * currently running user app. Enumerates
     * ActivityManager.getRunningAppProcesses() and kills each distinct
     * package (a process name may carry a ":suffix" — the package is
     * the part before it), skipping the exclusions in [shouldKill].
     * Returns the number of packages the kill was actually attempted
     * on (skipped packages are not counted). Runs on the caller's
     * thread — call it from a background thread, never the UI thread.
     * v1.4.9: the sidebar Close All entry was REMOVED (the hidden
     * kill cannot close service-holding apps, so the user reported
     * it broken); this helper is kept for the future accessibility
     * force-stop version, which kills here first and force-stops
     * the rest through Settings.
     */
    fun closeAllRunning(context: Context): Int {
        val am = try {
            context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        } catch (e: Exception) {
            return 0
        }
        val own = context.packageName
        val pkgs = try {
            am.runningAppProcesses
                ?.mapNotNull { it.processName?.substringBefore(':') }
                ?.distinct()
                ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        var closed = 0
        for (pkg in pkgs) {
            if (!shouldKill(pkg, own)) continue
            try {
                am.killBackgroundProcesses(pkg)
                closed++
            } catch (e: Exception) {
                // Best effort per app — one refusal must not stop the rest.
            }
        }
        return closed
    }

    /**
     * Schedule the auto-close of every app launched since the last
     * resume (see AppRepository.pendingAutoClose). Call from
     * onResume, passing a view to post on (the dock row in
     * MainActivity, the grid in AppsActivity) and a lambda reporting
     * whether this activity is currently resumed on top.
     *
     * GUARD BEFORE CONSUME (v1.3.3 fix): the resumed check runs
     * BEFORE the set is consumed — a kill dropped because the user
     * left the launcher before the posted runnable ran used to be
     * lost forever (v1.3.2 consumed first, guarded after). If the
     * activity is no longer resumed when the posted runnable runs,
     * the packages are re-queued, so the next resume retries instead
     * of losing them. The kill itself runs on a daemon background
     * thread, posted after the dock/grid is drawn, so it never adds
     * work to the resume path.
     */
    fun scheduleAutoClose(
        activity: Activity,
        postTarget: View,
        isResumed: () -> Boolean
    ) {
        // Guard BEFORE consuming: not resumed on top (or finishing)
        // means the pending set stays intact for the next resume.
        if (!isResumed() || activity.isFinishing) return
        val pkgs = AppRepository.consumePendingAutoClose()
        if (pkgs.isEmpty()) return
        // Post after the dock/grid is drawn — never on the resume path itself.
        postTarget.post {
            if (!isResumed() || activity.isFinishing) {
                // Left again before the draw — re-queue, don't lose it.
                AppRepository.requeuePendingAutoClose(pkgs)
                return@post
            }
            Thread {
                for (pkg in pkgs) killApp(activity.applicationContext, pkg)
            }.apply { isDaemon = true; start() }
        }
    }
}
