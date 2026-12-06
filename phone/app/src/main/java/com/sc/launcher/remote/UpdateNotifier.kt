package com.sc.launcher.remote

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Update notifications (v1.2.2): the phone app notifies about ITS OWN
 * update — a system notification that appears even when the app is not
 * open, posted by [UpdateCheckWorker] after a background check.
 *
 * v1.4.3: the notification also covers TV updates — the release's TV
 * `versionCode:` line is compared against the TV's installed code
 * (learned from /api/ping, see [UpdateChecker.recordTvVersion]), so a
 * TV-only release notifies too. The notification names WHICH side has
 * the update ([UpdateKind]), and tapping it carries that kind to
 * MainActivity so a TV-only tap leads somewhere useful instead of
 * silently doing nothing.
 *
 * Tapping the notification opens MainActivity with [EXTRA_SHOW_UPDATE],
 * which reuses the existing in-app update dialog / download flow — no
 * second updater exists. The notification is posted at most once per
 * available versionCode per side (see [UpdateChecker]
 * get/setLastNotifiedVersionCode and get/setLastNotifiedTvVersionCode);
 * the marker is cleared once the installed build catches up.
 *
 * Android 13+ needs the POST_NOTIFICATIONS runtime permission: without
 * it [notifyUpdateAvailable] silently does nothing and the marker is
 * NOT recorded, so the next worker run notifies once the permission
 * is granted. The in-app dialog on launch is the fallback.
 */
object UpdateNotifier {

    const val CHANNEL_ID = "sc_update"
    private const val NOTIFICATION_ID = 1001

    /** Which side(s) the update is for (v1.4.3). */
    enum class UpdateKind {
        PHONE, TV, BOTH;

        /** The value carried in the tap intent extra. */
        val extraValue: String
            get() = name.lowercase()

        companion object {
            /** Parse the tap intent extra; anything unknown is PHONE. */
            fun fromExtra(value: String?): UpdateKind = when (value) {
                "tv" -> TV
                "both" -> BOTH
                else -> PHONE
            }
        }
    }

    /** Intent extra: MainActivity opens the update flow when launched
     *  from the notification. */
    const val EXTRA_SHOW_UPDATE = "com.sc.launcher.remote.SHOW_UPDATE"

    /** Intent extra: which side(s) the notification was about —
     *  "phone" | "tv" | "both" (see [UpdateKind]). */
    const val EXTRA_UPDATE_KIND = "com.sc.launcher.remote.UPDATE_KIND"

    /** Create the update channel once (no-op when it already exists). */
    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.update_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description =
                context.getString(R.string.update_notification_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    /** May we post notifications? Below Android 13 no runtime
     *  permission exists, so this is always true there. */
    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Post the "update available" notification. Silently does nothing
     * when the notification permission is not granted — never throws,
     * never crashes. Callers record the notified versionCode(s) only
     * when this actually posted (see [UpdateCheckWorker]).
     * The title and text name WHICH side has the update ([kind]) in
     * plain language, in the phone's language (AppLocale): a TV-only
     * update says so, instead of implying a phone update exists.
     */
    fun notifyUpdateAvailable(
        context: Context,
        info: ReleaseInfo,
        kind: UpdateKind = UpdateKind.PHONE
    ) {
        ensureChannel(context)
        if (!canPostNotifications(context)) return
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_SHOW_UPDATE, true)
            putExtra(EXTRA_UPDATE_KIND, kind.extraValue)
            // Bring the existing task forward instead of stacking a
            // second MainActivity on top of it.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // The release tag is the TV's versionName, which is also the
        // version shown for a TV update; a phone update shows the same
        // tag (the phone and TV ship in one release).
        val titleRes = when (kind) {
            UpdateKind.TV -> R.string.update_notification_tv_title
            UpdateKind.BOTH -> R.string.update_notification_both_title
            UpdateKind.PHONE -> R.string.update_notification_title
        }
        val textRes = when (kind) {
            UpdateKind.TV -> R.string.update_notification_tv_text
            UpdateKind.BOTH -> R.string.update_notification_both_text
            UpdateKind.PHONE -> R.string.update_notification_text
        }
        // The BOTH title carries no version placeholder; passing the
        // version anyway is harmless (String.format ignores extras).
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(titleRes, info.versionName))
            .setContentText(context.getString(textRes))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }
}
