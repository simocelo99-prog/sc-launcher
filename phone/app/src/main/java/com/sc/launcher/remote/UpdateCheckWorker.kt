package com.sc.launcher.remote

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Background update check (v1.2.2): a periodic WorkManager worker that
 * runs the existing [UpdateChecker] off the UI thread and posts a
 * system notification when a newer phone release exists — so the user
 * hears about an update without opening the app.
 *
 * Reuses UpdateChecker end to end (same GitHub releases/latest fetch,
 * same `remoteVersionCode:` contract, same isNewer rule) — no
 * duplicated network or parsing logic. The worker never throws: any
 * failure returns success, so WorkManager never retry-loops a failed
 * check; the next scheduled run tries again.
 *
 * Enqueued once from MainActivity with ExistingPeriodicWorkPolicy.KEEP,
 * so re-launches never stack duplicate workers. Runs every
 * [CHECK_INTERVAL_HOURS] hours, only when the device is online.
 * Respects the same auto-check toggle as the launch check: if the
 * user turned automatic checks off, the worker stays silent.
 */
class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        return try {
            runCheck()
            Result.success()
        } catch (e: Exception) {
            // A background check must never crash or retry-loop.
            Result.success()
        }
    }

    private fun runCheck() {
        val context = applicationContext
        if (!UpdateChecker.isAutoCheckEnabled(context)) return

        val info = UpdateChecker.fetchLatest() ?: return
        val currentCode = UpdateChecker.currentVersionCode(context)
        val currentName = UpdateChecker.currentVersionName(context)
        if (!UpdateChecker.isNewer(info, currentCode, currentName)) {
            // Up to date (or already updated): drop the notified marker
            // so a future release notifies again.
            UpdateChecker.clearNotifiedVersionIfInstalled(context)
            return
        }
        // Newer release exists but carries no Remote APK to install.
        if (info.downloadUrl == null) return
        val code = info.versionCode ?: return
        // One notification per available version — never spam.
        if (UpdateChecker.getLastNotifiedVersionCode(context) == code) return
        // Without the Android 13+ notification permission there is
        // nothing to show; do NOT record the version, so the next
        // run notifies once the permission is granted.
        if (!UpdateNotifier.canPostNotifications(context)) return
        UpdateNotifier.notifyUpdateAvailable(context, info)
        UpdateChecker.setLastNotifiedVersionCode(context, code)
    }

    companion object {
        const val UNIQUE_WORK_NAME = "sc-update-check"

        /** How often the background check runs. 6 hours: GitHub
         *  releases are infrequent, and the launch check still covers
         *  every app open — this is the "app closed" safety net. */
        const val CHECK_INTERVAL_HOURS = 6L

        /** Enqueue the periodic check (KEEP: never stack duplicates). */
        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(
                CHECK_INTERVAL_HOURS, TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
