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
 * system notification when a newer release exists — so the user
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
 *
 * v1.4.3 — WHY the user never got a notification (diagnosed from the
 * code, all four causes below applied):
 *  1. The worker returned early when the auto-check toggle was off,
 *     so the notification path depended on a toggle meant for the
 *     launch-time DIALOG. The notification path no longer respects
 *     the toggle (the dialog still does — see MainActivity).
 *  2. The worker only ever checked PHONE updates: the TV's
 *     `versionCode:` line was parsed only to be stripped from the
 *     notes, so TV-only releases (v1.4.1, v1.4.2 — TV code changed,
 *     remote code stayed 8) could never notify, even though the
 *     original v1.3.6 request was a notification for a phone OR a TV
 *     update. The check now covers the TV too, against the TV's
 *     installed code learned from /api/ping.
 *  3. Without POST_NOTIFICATIONS the worker stayed silent forever:
 *     it returns without recording the version (by design, so the
 *     next run retries), and MainActivity asked for the permission
 *     once ever — one "Not now" and no notification could ever
 *     appear. MainActivity now re-asks once per newer version (see
 *     [NotifyOutcome.pendingCode]).
 *  4. The 6h periodic interval with KEEP could skip whole releases
 *     that landed hours apart, and there was no launch-time
 *     notification check at all. MainActivity now also runs this same
 *     shared check on every launch ([checkNowAndNotify]).
 */
class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        return try {
            checkNowAndNotify(applicationContext)
            Result.success()
        } catch (e: Exception) {
            // A background check must never crash or retry-loop.
            Result.success()
        }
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

        /**
         * Result of one shared notify check: [posted] is true when a
         * notification was actually posted; [pendingCode] is the
         * newest version code (max of the phone / TV codes involved)
         * of an update that is due but could NOT be posted because
         * POST_NOTIFICATIONS is not granted — or -1 when no update is
         * due. The launch path uses [pendingCode] to re-ask for the
         * permission once per version; the worker ignores it (its
         * next run retries on its own).
         */
        data class NotifyOutcome(val posted: Boolean, val pendingCode: Int)

        /**
         * ONE shared notify decision, called by the worker ([doWork])
         * and by MainActivity on every launch — never shows a dialog.
         * Fetches the latest release, decides per side whether an
         * update is waiting, and posts one notification naming which
         * side(s) it is for. Never throws.
         *
         * Phone side (unchanged rule): the release's
         * `remoteVersionCode:` is newer than the installed phone code
         * AND the release carries a Remote APK to install.
         * TV side (v1.4.3): the release's `versionCode:` is newer than
         * the TV's installed code as last learned from /api/ping.
         * When the TV version is unknown there is NO TV notification
         * — notifying would be a guess.
         *
         * One notification per side+version (de-dup markers); markers
         * are recorded only for the sides actually notified, and only
         * when the notification could actually be posted. Without the
         * notification permission nothing is recorded, so the next
         * run (or launch) retries. When nothing is newer, the markers
         * are cleared once the installed builds have caught up.
         */
        fun checkNowAndNotify(context: Context): NotifyOutcome {
            val info = try {
                UpdateChecker.fetchLatest()
            } catch (e: Exception) {
                null
            } ?: return NotifyOutcome(false, -1)
            val currentPhoneCode = UpdateChecker.currentVersionCode(context)
            val phoneNewer = info.versionCode != null &&
                info.versionCode > currentPhoneCode
            // TV side: only when we actually know the TV's installed
            // code — lastKnownTv <= 0 means "unknown", never notify.
            val lastKnownTvCode = UpdateChecker.getLastKnownTvVersionCode(context)
            val tvNewer = info.tvVersionCode != null &&
                lastKnownTvCode > 0 && info.tvVersionCode > lastKnownTvCode
            if (!phoneNewer && !tvNewer) {
                // Up to date (or already updated): drop the notified
                // markers so a future release notifies again.
                UpdateChecker.clearNotifiedVersionIfInstalled(context)
                UpdateChecker.clearNotifiedTvVersionIfCaughtUp(context)
                return NotifyOutcome(false, -1)
            }
            // Which sides still need a notification (not already
            // notified for this version)? A phone update with no
            // Remote APK in the release has nothing to install, so
            // it never notifies.
            val phoneDue = phoneNewer && info.downloadUrl != null &&
                info.versionCode != null &&
                UpdateChecker.getLastNotifiedVersionCode(context) != info.versionCode
            val tvDue = tvNewer && info.tvVersionCode != null &&
                UpdateChecker.getLastNotifiedTvVersionCode(context) != info.tvVersionCode
            if (!phoneDue && !tvDue) return NotifyOutcome(false, -1)
            // Without the Android 13+ notification permission there is
            // nothing to show; do NOT record the markers, so the next
            // run notifies once the permission is granted. Report the
            // newest due code so the launch path can re-ask for the
            // permission once for this version.
            if (!UpdateNotifier.canPostNotifications(context)) {
                val pending = maxOf(
                    if (phoneDue) info.versionCode!! else -1,
                    if (tvDue) info.tvVersionCode!! else -1
                )
                return NotifyOutcome(false, pending)
            }
            val kind = when {
                phoneDue && tvDue -> UpdateNotifier.UpdateKind.BOTH
                tvDue -> UpdateNotifier.UpdateKind.TV
                else -> UpdateNotifier.UpdateKind.PHONE
            }
            UpdateNotifier.notifyUpdateAvailable(context, info, kind)
            if (phoneDue) {
                UpdateChecker.setLastNotifiedVersionCode(context, info.versionCode!!)
            }
            if (tvDue) {
                UpdateChecker.setLastNotifiedTvVersionCode(context, info.tvVersionCode!!)
            }
            return NotifyOutcome(true, -1)
        }
    }
}
