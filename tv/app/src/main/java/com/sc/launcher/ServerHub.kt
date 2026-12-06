package com.sc.launcher

import android.content.Context

/**
 * Single shared server instance: the foreground service creates it once,
 * and MainActivity attaches its UI listener to the same instance.
 * (Two instances would fight over port 4567.)
 */
object ServerHub {
    var server: LauncherServer? = null
        private set

    /**
     * The launcher activity while it is resumed (foreground), null
     * otherwise. Set/cleared by MainActivity in onResume/onPause.
     * Lets the phone-control server fire intents (e.g. the HDMI
     * passthrough switch, v1.4.4) from the foreground activity
     * context on the main thread instead of the bare application
     * context on the server thread — a fire-and-forget startActivity
     * from the service context is silently dropped by this Sharp
     * Google TV. Volatile: written on the main thread, read from
     * server threads. Never a leaked reference: onPause clears it.
     */
    @Volatile
    var foregroundActivity: android.app.Activity? = null

    fun ensure(context: Context): LauncherServer {
        return server ?: run {
            val appContext = context.applicationContext
            val prefs = Prefs(appContext)
            LauncherServer(appContext, prefs, AppRepository(appContext, prefs))
                .also { server = it }
        }
    }
}
