package com.sc.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * Foreground service that keeps the phone-control server (HTTP 4567 +
 * UDP discovery 4568) alive while SC Launcher is the home screen.
 * Started from MainActivity.onCreate; no UI of its own.
 */
class LauncherServerService : Service() {

    private var server: LauncherServer? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "SC Launcher phone control",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("SC Launcher")
                .setContentText("Phone control is on (port 4567)")
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .build()
            startForeground(1, notification)
        }
        server = ServerHub.ensure(this).apply { start() }
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "sc_launcher_phone"
    }
}
