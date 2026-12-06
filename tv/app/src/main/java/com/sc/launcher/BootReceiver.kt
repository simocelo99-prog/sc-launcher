package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Boot receiver — starts the phone-control server service right after
 * boot so the phone can reach the TV even before the launcher UI opens.
 *
 * Honest note: the launcher itself starts on boot by definition — it is
 * the registered default HOME / LEANBACK_LAUNCHER (see AndroidManifest),
 * and MainActivity starts the same service in onCreate. This receiver is
 * a best-effort head start only: on Android 12+ the system may defer a
 * foreground-service start from a boot receiver, in which case the
 * service simply starts a moment later when the home UI opens.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            val service = Intent(context, LauncherServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service)
            } else {
                context.startService(service)
            }
        } catch (e: Exception) {
            // System refused the early start (Android 12+ background
            // restriction): the service starts when the home UI opens.
        }
        // v1.4.0 ADHAN ALERT: alarms do not survive a reboot, so
        // re-schedule the next prayer-time alarm here (best effort —
        // MainActivity.onCreate re-runs the same call when home opens).
        try {
            AdhanAlert.scheduleNext(context)
        } catch (e: Exception) {
            // Never break boot over the alert: home still opens and
            // re-schedules it.
        }
    }
}
