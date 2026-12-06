package com.sc.launcher

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Accessibility service for GLOBAL Back + Home ONLY (v1.4.6).
 *
 * The problem: the phone remote works on the launcher home ONLY and is
 * dead inside other apps (only volume works). The phone keys arrive at
 * the TV server but drop at the null RemoteBus listener when the
 * launcher is not foreground — the synthetic-key path only reaches the
 * launcher's own window. The user approved adding global Back/Home
 * buttons ("أيوه، ضيفهم").
 *
 * Why performGlobalAction and not dispatchKeyEvent: this Sharp 4T runs
 * Android TV 11 (API 30), and AccessibilityService.dispatchKeyEvent
 * was added in API 33 — blocked here. performGlobalAction(
 * GLOBAL_ACTION_BACK / GLOBAL_ACTION_HOME) exists since API 16 and is
 * the system-wide Back/Home the physical remote's buttons produce.
 *
 * Scope is deliberately minimal:
 * - No events are consumed: onAccessibilityEvent / onInterrupt are
 *   no-ops, the config requests only typeWindowStateChanged (the
 *   smallest event type the build accepts — the service needs no
 *   callbacks at all), canRetrieveWindowContent is false, no flags,
 *   no gestures, no key-event filtering.
 * - Back + Home ONLY. D-pad, OK, digits, Menu, colours, channels,
 *   media and tv_input are never routed through here.
 * - The service is only ever called from RemoteBus when the launcher
 *   listener is null at delivery time (launcher backgrounded). When
 *   the launcher IS foreground, MainActivity handles Back/Home
 *   exactly as before and this service is never called — so a key can
 *   never be handled twice.
 * - The user enables it once in system Settings > Accessibility (see
 *   the Settings row in SettingsActivity.showPairing and the one-time
 *   prompt in MainActivity.maybeShowRemoteInAppsPrompt). When it is
 *   NOT enabled, performGlobalBack/Home return false and Back/Home
 *   behave exactly as today (keys drop inside other apps, work on
 *   home) — no breakage, no error toast on any press.
 */
class ScAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // The service needs no event callbacks: it only performs the two
    // global actions on demand from RemoteBus.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object {
        @Volatile
        private var instance: ScAccessibilityService? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * True when the user has enabled this service in system
         * Settings > Accessibility. Reads the secure-settings list of
         * enabled services and matches our own flattened component
         * name — no AccessibilityManager call, no new permission.
         * Never throws: any failure reads as "not enabled".
         */
        fun isEnabled(context: Context): Boolean {
            return try {
                val component = ComponentName(context, ScAccessibilityService::class.java)
                    .flattenToString()
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(":").any { it == component }
            } catch (e: Exception) {
                false
            }
        }

        /** Global Back, via the system action. False when the service
         *  is not enabled/running — never throws, never fakes success. */
        fun performGlobalBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

        /** Global Home, via the system action. False when the service
         *  is not enabled/running — never throws, never fakes success. */
        fun performGlobalHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

        private fun performGlobalAction(action: Int): Boolean {
            val service = instance ?: return false
            // performGlobalAction must run on the service's (main)
            // thread. RemoteBus already calls from the main thread, so
            // this is the fast path; off-thread callers wait briefly
            // for the real result instead of guessing one.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return try {
                    service.performGlobalAction(action)
                } catch (e: Exception) {
                    false
                }
            }
            val latch = CountDownLatch(1)
            var result = false
            mainHandler.post {
                result = try {
                    service.performGlobalAction(action)
                } catch (e: Exception) {
                    false
                }
                latch.countDown()
            }
            return try {
                latch.await(1, TimeUnit.SECONDS)
                result
            } catch (e: Exception) {
                false
            }
        }
    }
}
