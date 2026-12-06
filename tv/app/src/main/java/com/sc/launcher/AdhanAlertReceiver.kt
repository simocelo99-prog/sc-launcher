package com.sc.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Adhan alarm receiver (v1.4.0) — internal only (exported=false).
 *
 * Fires from the AlarmManager alarm set by [AdhanAlert.scheduleNext]:
 * hands straight to [AdhanAlert.onAlarmReceived], which checks the
 * toggles / Kids Mode, shows the banner and chains the next alarm.
 * This class holds no logic of its own so the behaviour lives in one
 * place (AdhanAlert) and stays testable from the launcher start path.
 */
class AdhanAlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AdhanAlert.ACTION_ADHAN_ALARM) return
        try {
            AdhanAlert.onAlarmReceived(context, intent)
        } catch (e: Exception) {
            // Never crash the broadcast path: a failure here must not
            // kill the alarm chain — the next launcher start re-runs
            // scheduleNext().
        }
    }
}
