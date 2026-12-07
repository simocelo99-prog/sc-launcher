package com.sc.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.TextView

/**
 * Sleep timer (v1.4.0) — TV only.
 *
 * The user picks 30 / 60 / 90 minutes in the Quick Control Center; when
 * the countdown ends the screen turns off through the Device Admin
 * lockNow() path built in v1.3.8 ([PowerAdmin.tryLock]) — never IR, the
 * TV turns itself off.
 *
 * How it survives the launcher being backgrounded (or its process
 * killed): the end time is persisted in the SAME "sc_launcher"
 * SharedPreferences file [Prefs] uses (key [KEY_END_MS], 0 = no timer)
 * and the wake-up is a real [AlarmManager] alarm, not a Handler in the
 * UI process — so it fires even while the user is inside another app,
 * and after a reboot [SleepTimerReceiver] re-arms it from the persisted
 * end time.
 *
 * Deliberate scope notes:
 * - The end time lives in the shared prefs FILE but NOT in Prefs.kt:
 *   Prefs.kt is shared with other v1.4.0 workers, so this feature keeps
 *   its own key here and never edits Prefs.kt. It is also deliberately
 *   NOT in BackupManager's export (a timer is transient state — a
 *   restored backup must not resurrect a stale countdown).
 * - The alarm is exact when the system allows it
 *   (SCHEDULE_EXACT_ALARM, API 31+): a sleep timer that fires minutes
 *   late is a broken sleep timer. If the user revoked exact alarms in
 *   system settings, it falls back to an inexact wake-up alarm, which
 *   may fire late while dozing — the UI never claims otherwise.
 * - A force-stop of the app clears scheduled alarms (Android
 *   behaviour). The persisted end time survives, and opening the Quick
 *   Control Center re-arms the alarm ([rearmIfNeeded]), so a countdown
 *   the user can SEE is always backed by a real alarm — but a
 *   force-stopped timer that nobody re-opens will not fire. There is no
 *   silent fake countdown anywhere.
 * - If the device admin is disabled after the timer was set, the alarm
 *   still fires but lockNow() cannot run ([PowerAdmin.tryLock] returns
 *   "admin_inactive") — the timer is cleared and nothing is faked.
 */
object SleepTimer {

    const val ACTION_FIRE = "com.sc.launcher.SLEEP_TIMER_FIRE"

    /** Durations offered in the menu, in minutes. */
    val DURATIONS = listOf(30, 60, 90)

    private const val PREFS_NAME = "sc_launcher" // same file Prefs uses
    private const val KEY_END_MS = "sleep_timer_end_ms"
    private const val REQUEST_CODE = 21001

    /** A duration picked while the device admin was off, waiting for the
     * user to come back from the activation screen. In-memory only: if
     * the process dies mid-activation the user just picks again. */
    private var pendingMinutes: Int? = null

    enum class StartResult { STARTED, NEEDS_ADMIN }

    // ---- State ----

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Persisted end time (epoch ms), 0 = no timer. */
    fun endTimeMillis(context: Context): Long =
        try { prefs(context).getLong(KEY_END_MS, 0L) } catch (e: Exception) { 0L }

    fun isActive(context: Context): Boolean =
        endTimeMillis(context) > System.currentTimeMillis()

    /** Whole minutes left, rounded UP (29:59 left still reads "30 min"). */
    fun remainingMinutes(context: Context): Long {
        val left = endTimeMillis(context) - System.currentTimeMillis()
        return if (left <= 0L) 0L else (left + 59_999L) / 60_000L
    }

    // ---- Start / cancel ----

    /**
     * Start (or replace) a timer of [minutes]. Refuses to start when the
     * device admin is off — a timer that cannot turn the screen off
     * would be a fake — and keeps the choice pending so the caller can
     * open the SAME activation screen Settings > Power uses (via the
     * shared [PowerAdmin.openActivationOrFallback]); [startPendingIfPossible] then starts
     * it when the user comes back with the admin enabled.
     */
    fun requestStart(context: Context, minutes: Int): StartResult {
        if (!PowerAdmin.isActive(context)) {
            pendingMinutes = minutes
            return StartResult.NEEDS_ADMIN
        }
        startInternal(context, minutes)
        return StartResult.STARTED
    }

    /** True when a duration was picked while the admin was off and is
     * still waiting for the activation screen (v1.4.22): lets the
     * caller tell a still-off admin apart from "nothing was picked",
     * so a silently-finished activation screen gets an explanation
     * toast instead of silent nothing. */
    fun hasPending(): Boolean = pendingMinutes != null

    /** Start the pending duration (if any) now that the admin is on.
     * Returns the started minutes, or null when nothing was pending or
     * the admin is still off. Called from QuickControlActivity (via its
     * panel build on resume) after the activation screen. */
    fun startPendingIfPossible(context: Context): Int? {
        val minutes = pendingMinutes ?: return null
        if (!PowerAdmin.isActive(context)) return null
        pendingMinutes = null
        startInternal(context, minutes)
        return minutes
    }

    private fun startInternal(context: Context, minutes: Int) {
        val end = System.currentTimeMillis() + minutes * 60_000L
        prefs(context).edit().putLong(KEY_END_MS, end).apply()
        scheduleAlarm(context, end)
    }

    /** Cancel the timer (and any pending choice). Never throws. */
    fun cancel(context: Context) {
        pendingMinutes = null
        prefs(context).edit().remove(KEY_END_MS).apply()
        cancelAlarm(context)
    }

    /**
     * (Re-)schedule the alarm for a persisted future end time. Idempotent
     * (same PendingIntent, FLAG_UPDATE_CURRENT), so it is safe to call
     * whenever the countdown is shown: a displayed countdown is always
     * backed by a real alarm. Also drops a stale (already past) end time.
     */
    fun rearmIfNeeded(context: Context) {
        val end = endTimeMillis(context)
        if (end > System.currentTimeMillis()) scheduleAlarm(context, end)
        else if (end != 0L) prefs(context).edit().remove(KEY_END_MS).apply()
    }

    // ---- Firing ----

    /**
     * Called by [SleepTimerReceiver] when the alarm fires. Clears the
     * timer first, then locks the screen. If the alarm fired early
     * (inexact fallback) the timer is re-scheduled instead of locking
     * early. If the admin is off by now, tryLock reports it and the
     * timer is simply gone — no prompt is possible from a receiver.
     */
    fun onAlarmFired(context: Context) {
        val end = endTimeMillis(context)
        if (end == 0L) return // stray alarm, no timer was set
        if (System.currentTimeMillis() < end) {
            scheduleAlarm(context, end) // fired early — wait for the real end
            return
        }
        prefs(context).edit().remove(KEY_END_MS).apply()
        cancelAlarm(context)
        PowerAdmin.tryLock(context)
    }

    /**
     * After a reboot the alarm is gone but the persisted end time is not:
     * re-arm future timers, silently drop expired ones (the TV was off
     * during the expiry window — locking the screen right after boot
     * would be a surprise, not what the user asked for).
     */
    fun rearmAfterBoot(context: Context) = rearmIfNeeded(context)

    // ---- Alarm plumbing ----

    private fun alarmIntent(context: Context): Intent =
        Intent(context, SleepTimerReceiver::class.java).setAction(ACTION_FIRE)

    private fun alarmPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQUEST_CODE, alarmIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun scheduleAlarm(context: Context, endMillis: Long) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = alarmPendingIntent(context)
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMillis, pi)
                    } else {
                        // Exact alarms revoked in system settings: inexact
                        // wake-up may fire late while dozing.
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMillis, pi)
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMillis, pi)
                }
                else -> {
                    am.setExact(AlarmManager.RTC_WAKEUP, endMillis, pi)
                }
            }
        } catch (e: Exception) {
            // AlarmManager unavailable / SecurityException: the persisted
            // end time stays, and rearmIfNeeded() retries next time the
            // countdown is shown. Never crash the launcher over a timer.
        }
    }

    private fun cancelAlarm(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(alarmPendingIntent(context))
            alarmPendingIntent(context).cancel()
        } catch (e: Exception) {
            // Best effort — a stale PendingIntent alone cannot fire
            // anything once the persisted end time is gone.
        }
    }

    // ---- Countdown row ----

    /** Row text for the current state — the only place the countdown is
     * rendered, so it can never show a time that is not persisted. */
    fun rowText(context: Context): String {
        val mins = remainingMinutes(context)
        return if (mins <= 0L) context.getString(R.string.sleep_timer_row_off)
        else context.getString(
            R.string.sleep_timer_row_left,
            context.getString(R.string.sleep_timer_remaining_min, mins.toInt())
        )
    }

    /** Set the row text from the real persisted state, right now. */
    fun refreshRow(row: TextView) {
        row.text = rowText(row.context)
    }

    /**
     * Keep a Quick Control row ticking once a second while it is visible.
     * The ticker stops itself when the row is detached (panel rebuilt)
     * or its window is hidden (activity left the foreground), and
     * re-binding removes any previous ticker first, so a row never has
     * two tickers. When the timer ends the row flips to "Off" by itself.
     */
    fun bindCountdownRow(row: TextView) {
        (row.tag as? Runnable)?.let { row.removeCallbacks(it) }
        refreshRow(row)
        val ticker = object : Runnable {
            override fun run() {
                if (!row.isAttachedToWindow || row.windowVisibility != View.VISIBLE) return
                refreshRow(row)
                if (isActive(row.context)) row.postDelayed(this, 1000L)
            }
        }
        row.tag = ticker
        row.postDelayed(ticker, 1000L)
    }

    // ---- Value-only countdown (v1.4.20) ----
    // Same countdown, without the label: the redesigned Quick Control
    // row has its own "Sleep timer" label, so the value TextView must
    // show only "Off" / "23 min left". Mirrors rowText/refreshRow/
    // bindCountdownRow exactly, so the two can never disagree.

    /** Value-only text for the current state ("Off" / "23 min left"). */
    fun valueText(context: Context): String {
        val mins = remainingMinutes(context)
        return if (mins <= 0L) context.getString(R.string.sleep_timer_value_off)
        else context.getString(
            R.string.sleep_timer_value_left,
            context.getString(R.string.sleep_timer_remaining_min, mins.toInt())
        )
    }

    /** Set a value TextView from the real persisted state, right now. */
    fun refreshValueRow(row: TextView) {
        row.text = valueText(row.context)
    }

    /** Keep a value TextView ticking once a second while it is visible. */
    fun bindCountdownValueRow(row: TextView) {
        (row.tag as? Runnable)?.let { row.removeCallbacks(it) }
        refreshValueRow(row)
        val ticker = object : Runnable {
            override fun run() {
                if (!row.isAttachedToWindow || row.windowVisibility != View.VISIBLE) return
                refreshValueRow(row)
                if (isActive(row.context)) row.postDelayed(this, 1000L)
            }
        }
        row.tag = ticker
        row.postDelayed(ticker, 1000L)
    }
}

/**
 * Receives the sleep-timer alarm and BOOT_COMPLETED (re-arm after reboot).
 * Exported=false: only our own PendingIntent and the system boot
 * broadcast can reach it. Declared in AndroidManifest.xml.
 */
class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            SleepTimer.ACTION_FIRE -> SleepTimer.onAlarmFired(context)
            Intent.ACTION_BOOT_COMPLETED -> SleepTimer.rearmAfterBoot(context)
        }
    }
}
