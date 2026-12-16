package com.sc.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

/**
 * Adhan alert at prayer time (v1.4.0).
 *
 * MECHANISM — why an AlarmManager alarm, not a Handler in MainActivity:
 * the alert must fire even when another app (e.g. YouTube) is in the
 * foreground, possibly with the launcher process dead. A system alarm
 * survives that: it fires at the prayer time, the receiver checks the
 * toggles / Kids Mode, shows the banner, and chains the next alarm.
 * No polling, no background service, no wake lock held between prayers.
 *
 * TIMES — reuse ONLY the v1.3.8 cached data: [PrayerTimes.load] (its own
 * cache + Aladhan fetch). This file adds NO timings API call of its own.
 * Honesty rules, same as PrayerCountdown:
 * - No cached times for today (never fetched / offline with no cache):
 *   nothing is scheduled — a resync alarm 30 min later retries the load
 *   instead of inventing a time.
 * - After Isha the next prayer is tomorrow's Fajr, whose times are not
 *   fetched yet: a resync alarm at 00:01 re-runs the schedule, which then
 *   loads tomorrow's real times and schedules Fajr. Never a guessed Fajr.
 * - A stale cache (an earlier day's times) is never used for today.
 *
 * EXACTNESS: setExactAndAllowWhileIdle so the alarm fires on time even
 * in Doze. On Android 12+ that needs SCHEDULE_EXACT_ALARM (declared in
 * the manifest; granted at install, user-revocable). When it is revoked
 * (canScheduleExactAlarms() == false) we fall back to
 * setAndAllowWhileIdle — the banner may then arrive a few minutes late,
 * but it still arrives; the failure mode is lateness, never silence.
 *
 * BACKGROUND ACTIVITY START: an alarm fired with
 * setExactAndAllowWhileIdle / setAndAllowWhileIdle temporarily whitelists
 * the app, so the receiver may start the banner activity over the
 * foreground app. setAlarmClock was NOT used (it would also work, but it
 * puts a permanent alarm-clock icon in the status bar for a prayer alert).
 *
 * CHAIN: every fire (and every boot, and every launcher start) calls
 * [scheduleNext], which schedules exactly ONE next alarm — the chain is
 * self-healing across reboots, updates and process death. Disabling the
 * alert cancels the pending alarms.
 *
 * DEDUPE: the receiver records "yyyy-MM-dd|PrayerKey" in
 * Prefs.adhanLastFired when it shows the banner; a re-delivered alarm
 * for the same prayer is ignored (never a double banner / double adhan).
 */
object AdhanAlert {

    /** Action of the prayer-time alarm PendingIntent. */
    const val ACTION_ADHAN_ALARM = "com.sc.launcher.action.ADHAN_ALARM"

    /** Intent extras carried by the alarm -> receiver -> banner. */
    const val EXTRA_PRAYER_KEY = "prayer_key"      // "Fajr" | "Dhuhr" | ...
    const val EXTRA_PRAYER_TIME = "prayer_time"    // display string, e.g. "06:05 PM"
    const val EXTRA_RESYNC = "resync"              // true = no banner, just re-schedule

    /** Adhan audio: Aladhan CDN, downloaded ONCE and cached on device
     * (see [ensureAudioCached]). a1 = Mishary Rashid Alafasy. */
    const val ADHAN_AUDIO_URL = "https://cdn.aladhan.com/audio/adhans/a1.mp3"
    const val ADHAN_AUDIO_FILE = "adhan_a1.mp3"

    /** Retry the timings load this often while no usable times are
     * cached (offline) — the chain keeps trying instead of going quiet. */
    private const val RESYNC_RETRY_MS = 30 * 60_000L

    /** Distinct request codes: PendingIntent equality IGNORES extras,
     * so the prayer alarm and the resync alarm must differ here or they
     * would overwrite each other. */
    private const val REQUEST_PRAYER = 9101
    private const val REQUEST_RESYNC = 9102

    // ---------------- Scheduling ----------------

    /** (Re-)schedule the next adhan alarm. Idempotent: calling it again
     * just re-sets the same single alarm (FLAG_UPDATE_CURRENT). Safe to
     * call from MainActivity.onCreate, BootReceiver, the receiver itself
     * and the Settings toggle. Does nothing when the alert is off or
     * Kids Mode is on (and cancels any pending alarm in that case). */
    fun scheduleNext(context: Context) {
        val appContext = context.applicationContext
        val prefs = Prefs(appContext)
        if (!prefs.adhanAlertEnabled || prefs.kidsMode) {
            cancel(appContext)
            return
        }
        // Cache-first load; a fetch runs on a background thread only
        // when today's cache is stale — the same call the Prayer Times
        // panel and the countdown already make, no extra API traffic
        // beyond what the app does anyway.
        PrayerTimes.load(appContext) { result ->
            val day = (result as? PrayerTimes.LoadResult.Ready)?.day
            if (day == null || day.dateKey != PrayerTimes.todayKey()) {
                // No usable times for today: do NOT invent a prayer time.
                // Retry the load in 30 min — if the network is back by
                // then, the alert is scheduled; if not, we retry again.
                scheduleResync(appContext, System.currentTimeMillis() + RESYNC_RETRY_MS)
                return@load
            }
            val (nextKey, nextIsTomorrow) = PrayerTimes.nextPrayer(day)
            if (nextIsTomorrow) {
                // Tomorrow's Fajr: its times are not fetched yet, so
                // schedule a resync just after midnight; the resync
                // loads tomorrow's real times and schedules Fajr.
                scheduleResync(appContext, nextMidnightPlusOneMinute())
                return@load
            }
            val minutes = day.time(nextKey)?.let { PrayerTimes.parseMinutes(it) }
            if (minutes == null) {
                scheduleResync(appContext, System.currentTimeMillis() + RESYNC_RETRY_MS)
                return@load
            }
            val trigger = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, minutes / 60)
                set(Calendar.MINUTE, minutes % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            if (trigger <= System.currentTimeMillis()) {
                // Prayer minute already passed (e.g. the device was off
                // at prayer time): never fire immediately for a missed
                // prayer — just re-check in 30 min for the next one.
                scheduleResync(appContext, System.currentTimeMillis() + RESYNC_RETRY_MS)
                return@load
            }
            val intent = Intent(appContext, AdhanAlertReceiver::class.java).apply {
                action = ACTION_ADHAN_ALARM
                putExtra(EXTRA_PRAYER_KEY, nextKey)
                putExtra(EXTRA_PRAYER_TIME, PrayerTimes.displayTime(day.time(nextKey)!!))
            }
            setAlarm(appContext, REQUEST_PRAYER, trigger, intent)
            // Pre-fetch the adhan audio in the background so it is
            // already on the device when the prayer arrives (a no-op
            // when the file is cached or sound is off).
            ensureAudioCached(appContext)
        }
    }

    /** Cancel every pending adhan / resync alarm (alert toggled off, or
     * Kids Mode turned on). */
    fun cancel(context: Context) {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        for (requestCode in listOf(REQUEST_PRAYER, REQUEST_RESYNC)) {
            val pi = PendingIntent.getBroadcast(
                appContext,
                requestCode,
                Intent(appContext, AdhanAlertReceiver::class.java).apply {
                    action = ACTION_ADHAN_ALARM
                },
                pendingIntentFlags()
            )
            am.cancel(pi)
            pi.cancel()
        }
    }

    /** Called by [AdhanAlertReceiver] when an alarm fires. */
    fun onAlarmReceived(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val prefs = Prefs(appContext)
        if (intent.getBooleanExtra(EXTRA_RESYNC, false)) {
            // Midnight / retry resync: no banner, just re-run the
            // schedule (which loads today's real times).
            scheduleNext(appContext)
            return
        }
        if (!prefs.adhanAlertEnabled || prefs.kidsMode) {
            // Toggled off / Kids Mode on since the alarm was set: stay
            // silent, and clear the chain (scheduleNext cancels).
            scheduleNext(appContext)
            return
        }
        val prayerKey = intent.getStringExtra(EXTRA_PRAYER_KEY) ?: run {
            scheduleNext(appContext)
            return
        }
        // Dedupe: a re-delivered alarm for the same prayer must never
        // show the banner (or play the adhan) twice.
        val firedKey = "${PrayerTimes.todayKey()}|$prayerKey"
        if (prefs.adhanLastFired == firedKey) {
            scheduleNext(appContext)
            return
        }
        prefs.adhanLastFired = firedKey
        showBanner(appContext, prayerKey, intent.getStringExtra(EXTRA_PRAYER_TIME) ?: "")
        scheduleNext(appContext)
    }

    /**
     * MISSED-PRAYER FALLBACK (v1.4.3): the exact alarm can be revoked
     * on Android 12+ (SCHEDULE_EXACT_ALARM is user-revocable) and even
     * the inexact fallback can be late or dropped — with no other
     * safety net the prayer would pass silently. The home screen's
     * 30 s PrayerCountdown tick calls this when a prayer time passed
     * within the last 5 minutes and nothing fired for it yet (see
     * PrayerCountdown.onMissedPrayer). Same dedupe ([Prefs.adhanLastFired]),
     * same banner, same sound rules as the alarm path — the ONLY
     * difference is the trigger (home-visible tick instead of the
     * alarm). Never fires for a stale day's cache: the caller only
     * passes keys from TODAY's cached times, and the fired key below
     * is stamped with today's date key. Safe to call on every tick:
     * the dedupe makes repeat calls for the same prayer a no-op.
     */
    fun fireMissedPrayer(context: Context, prayerKey: String, displayTime: String) {
        val appContext = context.applicationContext
        val prefs = Prefs(appContext)
        if (!prefs.adhanAlertEnabled || prefs.kidsMode) return
        if (prayerKey.isBlank()) return
        val firedKey = "${PrayerTimes.todayKey()}|$prayerKey"
        if (prefs.adhanLastFired == firedKey) return
        prefs.adhanLastFired = firedKey
        showBanner(appContext, prayerKey, displayTime)
    }

    /**
     * Show the adhan banner for [prayerKey] over whatever app is in
     * the foreground. Shared by the alarm path ([onAlarmReceived]) and
     * the missed-prayer fallback ([fireMissedPrayer]) so the banner +
     * sound behaviour is identical whichever trigger fires first.
     * (Allowed: the alarm temporarily whitelists the app for a
     * background activity start; the fallback only runs while home is
     * visible, i.e. the launcher is already in the foreground.)
     */
    private fun showBanner(appContext: Context, prayerKey: String, prayerTime: String) {
        // Show the banner over whatever app is in the foreground.
        // (Allowed: the alarm temporarily whitelists the app for a
        // background activity start — see the header comment.)
        try {
            appContext.startActivity(
                Intent(appContext, AdhanBannerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(EXTRA_PRAYER_KEY, prayerKey)
                    putExtra(EXTRA_PRAYER_TIME, prayerTime)
                }
            )
        } catch (e: Exception) {
            // System refused the start (e.g. a device that blocks
            // background starts despite the alarm whitelist): the
            // failure is silent here only because there is no UI to
            // report it on — the chain still continues below, so the
            // NEXT prayer still alerts.
        }
    }

    // ---------------- Alarm plumbing ----------------

    /** Tomorrow 00:01 local — just after midnight, so the resync loads
     * the new day's real times before Fajr. */
    private fun nextMidnightPlusOneMinute(): Long =
        Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    /** A resync alarm (no banner when it fires — the receiver just
     * re-runs [scheduleNext]). */
    private fun scheduleResync(context: Context, triggerMs: Long) {
        val intent = Intent(context, AdhanAlertReceiver::class.java).apply {
            action = ACTION_ADHAN_ALARM
            putExtra(EXTRA_RESYNC, true)
        }
        setAlarm(context, REQUEST_RESYNC, triggerMs, intent)
    }

    /** Exact when the system allows it, inexact otherwise (see header). */
    private fun setAlarm(context: Context, requestCode: Int, triggerMs: Long, intent: Intent) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = PendingIntent.getBroadcast(
            context, requestCode, intent,
            pendingIntentFlags() or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                am.canScheduleExactAlarms()
            } catch (e: Exception) {
                false
            }
        } else {
            true
        }
        try {
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            }
        } catch (e: Exception) {
            // Exact alarm refused at the last moment (permission revoked
            // between the check and the call): fall back to inexact so
            // the alert still fires, just possibly a few minutes late.
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            } catch (e2: Exception) {
                // AlarmManager unavailable: nothing more can be done here;
                // the next launcher start re-runs scheduleNext.
            }
        }
    }

    private fun pendingIntentFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }

    // ---------------- Adhan audio (download once, cache, play) ----------------

    /** The cached adhan file, or null when it has never been downloaded. */
    fun audioFile(context: Context): File = File(context.filesDir, ADHAN_AUDIO_FILE)

    /** True when a non-empty cached adhan file exists. */
    fun hasCachedAudio(context: Context): Boolean =
        audioFile(context).let { it.exists() && it.length() > 0L }

    /**
     * Download the adhan audio ONCE (background thread) when sound is
     * enabled and the file is not cached yet. Never throws, never blocks
     * the caller. A failed download simply leaves the file missing —
     * the banner then falls back to a short tone (see
     * AdhanBannerActivity), never to a fake alert and never silently.
     * Writes to a .tmp file and renames, so a truncated download (the
     * user's slow connection) never leaves a half-file that plays as
     * garbage — a partial file is deleted, not kept. The downloaded
     * length is also checked against the server's Content-Length
     * when one is sent, so a silently truncated file is deleted and
     * retried instead of being cached incomplete forever.
     */
    fun ensureAudioCached(context: Context) {
        val appContext = context.applicationContext
        if (!Prefs(appContext).adhanSoundEnabled || hasCachedAudio(appContext)) return
        Thread {
            try {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(ADHAN_AUDIO_URL).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 60_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "SC-Launcher")
                    }
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) return@Thread
                    // Expected size when the server sends one (-1 =
                    // unknown). A download cut short by the slow
                    // connection can still end "cleanly" from the
                    // stream's point of view — without this check the
                    // truncated file would be cached and the adhan
                    // would play incomplete forever.
                    val expectedLength = conn.contentLength.toLong()
                    val tmp = File(appContext.filesDir, "$ADHAN_AUDIO_FILE.tmp")
                    conn.inputStream.use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    val complete = tmp.length() > 0L &&
                        (expectedLength <= 0L || tmp.length() == expectedLength)
                    if (complete) {
                        tmp.renameTo(audioFile(appContext))
                    } else {
                        tmp.delete()
                    }
                } finally {
                    conn?.disconnect()
                }
            } catch (e: Exception) {
                // Download failed (offline, slow connection, CDN down):
                // leave the file missing — the banner falls back to a
                // tone. The next scheduleNext() retries the download.
                try {
                    File(appContext.filesDir, "$ADHAN_AUDIO_FILE.tmp").delete()
                } catch (ignored: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /** Prayer name — ALWAYS Arabic (v1.4.9, user request), via
     *  [PrayerTimes.arabicName]. The Context parameter is kept for
     *  the existing call sites (AdhanBannerActivity); the name no
     *  longer reads resources. */
    fun prayerDisplayName(context: Context, key: String): String =
        PrayerTimes.arabicName(key)
}
