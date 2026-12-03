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

    fun ensure(context: Context): LauncherServer {
        return server ?: run {
            val appContext = context.applicationContext
            val prefs = Prefs(appContext)
            LauncherServer(appContext, prefs, AppRepository(appContext, prefs))
                .also { server = it }
        }
    }
}
