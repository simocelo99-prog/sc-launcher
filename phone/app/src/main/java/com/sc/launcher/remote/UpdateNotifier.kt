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
 * Tapping the notification opens MainActivity with [EXTRA_SHOW_UPDATE],
 * which reuses the existing in-app update dialog / download flow — no
 * second updater exists. The notification is posted at most once per
 * available remote versionCode (see [UpdateChecker]
 * get/setLastNotifiedVersionCode); the marker is cleared once the
 * installed build catches up.
 *
 * Android 13+ needs the POST_NOTIFICATIONS runtime permission: without
 * it [notifyUpdateAvailable] silently does nothing and the marker is
 * NOT recorded, so the next worker run notifies once the permission
 * is granted. The in-app dialog on launch is the fallback.
 */
object UpdateNotifier {

    const val CHANNEL_ID = "sc_update"
    private const val NOTIFICATION_ID = 1001

    /** Intent extra: MainActivity opens the update flow when launched
     *  from the notification. */
    const val EXTRA_SHOW_UPDATE = "com.sc.launcher.remote.SHOW_UPDATE"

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
     * never crashes. Callers record the notified versionCode only
     * when this actually posted (see [UpdateCheckWorker]).
     */
    fun notifyUpdateAvailable(context: Context, info: ReleaseInfo) {
        ensureChannel(context)
        if (!canPostNotifications(context)) return
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_SHOW_UPDATE, true)
            // Bring the existing task forward instead of stacking a
            // second MainActivity on top of it.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                context.getString(R.string.update_notification_title, info.versionName)
            )
            .setContentText(context.getString(R.string.update_notification_text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }
}
