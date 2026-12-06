package com.sc.launcher

import android.app.Activity
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View

/**
 * Bridge between the phone HTTP server and the visible launcher UI.
 *
 * The server runs on a background thread; every remote key is posted to
 * the main thread and dispatched as the equivalent D-pad/key action inside
 * the app. MainActivity registers itself as the listener while resumed;
 * KidsPinActivity does the same while the PIN screen is foreground, so
 * phone digits can type a PIN (v1.3.8).
 *
 * Volume keys adjust AudioManager STREAM_MUSIC directly (they are not
 * D-pad keys, so they do not go through focus navigation).
 */
object RemoteBus {
    interface Listener {
        fun onRemoteKey(key: String)
        fun onHomeRequested()
    }

    var listener: Listener? = null
        set(value) {
            field = value
            // v1.4.5: a digit pressed in the gap between MainActivity
            // pausing and the PIN screen resuming was posted to a null
            // listener and lost. Flush a held digit to the new
            // listener as soon as one registers (see flushPendingDigit).
            if (value != null) flushPendingDigit()
        }
    private val main = Handler(Looper.getMainLooper())

    /**
     * Last digit received while no listener was registered, plus when
     * it arrived (v1.4.5, digits only — see [dispatch]). A digit has
     * exactly one meaningful late recipient: the PIN screen, which
     * registers as listener when it resumes. Any other key held this
     * way would be a surprise (e.g. an arrow pressed inside another
     * app firing on home after the user returns), so only digits are
     * ever held, and only the latest one — a stale digit is discarded
     * after [PENDING_DIGIT_WINDOW_MS]. Digits delivered late to home
     * jump focus to the Nth dock app (v1.4.5 digit shortcuts), which
     * is harmless — focus only, never a launch — so the flush is safe
     * whichever launcher screen registers next.
     */
    private var pendingDigit: String? = null
    private var pendingDigitAtMs: Long = 0L
    private const val PENDING_DIGIT_WINDOW_MS = 1000L

    /** Post a remote key to the foreground launcher window.
     *  Returns true when a listener was registered at call time, so
     *  the key will reach a window; false when the launcher is
     *  backgrounded and the key is dropped (digits are the exception
     *  — they are held briefly, see below). Callers that report a
     *  result to the phone (e.g. the SOURCE OSD fallback) must use
     *  this return value instead of assuming the key landed. The
     *  posted delivery itself routes "back" through the accessibility
     *  service when no listener is registered (v1.4.6, see below);
     *  every other non-digit key is still dropped with no listener. */
    fun dispatch(key: String): Boolean {
        val hadListener = listener != null
        main.post {
            val l = listener
            if (l != null) {
                l.onRemoteKey(key)
            } else if (key.length == 1 && key[0] in '0'..'9') {
                // No listener (launcher backgrounded, or mid-transition
                // to the PIN screen): hold the digit briefly instead of
                // dropping it — the listener setter flushes it.
                pendingDigit = key
                pendingDigitAtMs = SystemClock.uptimeMillis()
            } else if (key == "back") {
                // v1.4.6 GLOBAL BACK: no listener means the launcher is
                // backgrounded, so the synthetic-key path has no window
                // to reach — route Back through the accessibility
                // service's performGlobalAction instead (works inside
                // any app; API 30-safe, unlike dispatchKeyEvent which
                // needs API 33). Only "back" takes this path — every
                // other non-digit key is still dropped below. The
                // service returns false when it is not enabled, in
                // which case Back behaves exactly as before (dropped).
                ScAccessibilityService.performGlobalBack()
            }
            // Every other key with no listener is dropped, as before:
            // with no launcher window foreground there is nothing
            // Activity-level dispatch could reach (see the digit
            // diagnosis in MainActivity / LauncherServer.handleKey).
            // v1.4.5 CASE 1 VERDICT (digits inside another app, e.g.
            // Live TV com.smartdevice.livetv): NO global digit path
            // exists for a third-party app on this TV, so nothing is
            // implemented here — do not "fix" this by holding or
            // re-firing digits, they would only surprise the user on
            // return to home. The only system-wide key-injection API,
            // AccessibilityService.dispatchKeyEvent, was added in API
            // 33 (Android 13) and this Sharp 4T runs Android TV 11
            // (API 30); INJECT_EVENTS is signature-level,
            // Instrumentation needs an instrumented process, and
            // dispatchMediaKeyEvent carries media keys only. The
            // LiveTV app also exposes no documented channel-tune
            // intent or deep link (Skyworth OEM app — web search
            // 2026-12-06 found only the package name, no API). What
            // would be needed: a TV running Android 13+ AND the
            // launcher shipping an AccessibilityService (user-enabled
            // in Settings > Accessibility) that calls
            // dispatchKeyEvent. On this TV the physical remote's
            // digits still reach LiveTV through the system input
            // pipeline, which no third-party app can inject into.
            // v1.4.6 UPDATE: that AccessibilityService now exists —
            // but only for Back + Home, via performGlobalAction
            // (API 16+, works on this API 30 TV), NOT dispatchKeyEvent.
            // Digits and every other key stay dropped here by design.
        }
        return hadListener
    }

    /** Deliver a held digit to the listener that just registered, if
     * it is still fresh; otherwise drop it. Main thread only. */
    private fun flushPendingDigit() {
        val key = pendingDigit ?: return
        pendingDigit = null
        if (SystemClock.uptimeMillis() - pendingDigitAtMs <= PENDING_DIGIT_WINDOW_MS) {
            listener?.onRemoteKey(key)
        }
    }

    /**
     * Deliver a Home request. When the launcher is foreground the
     * listener handles it as today (MainActivity.onHomeRequested ->
     * goHome). When it is backgrounded (listener null at DELIVERY time
     * — decided inside the posted lambda, not at call time, so there
     * is no race with MainActivity pausing), route Home through the
     * accessibility service's performGlobalAction instead, so the
     * phone's Home button works inside other apps too (v1.4.6).
     * Returns false from the service when it is not enabled, in which
     * case Home behaves exactly as before (dropped). */
    fun dispatchHome() {
        main.post {
            val l = listener
            if (l != null) l.onHomeRequested()
            else ScAccessibilityService.performGlobalHome()
        }
    }

    /** Convert a protocol key name to an Android keycode for dispatch. */
    fun keyCodeFor(key: String): Int = when (key) {
        "up" -> KeyEvent.KEYCODE_DPAD_UP
        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
        "back" -> KeyEvent.KEYCODE_BACK
        "home" -> KeyEvent.KEYCODE_HOME
        // v1.3.8: extended phone keys — digits, colours, channels,
        // media, menu/guide/info/exit. Dispatched through the same
        // synthetic-key path as the arrows (see MainActivity).
        "0" -> KeyEvent.KEYCODE_0
        "1" -> KeyEvent.KEYCODE_1
        "2" -> KeyEvent.KEYCODE_2
        "3" -> KeyEvent.KEYCODE_3
        "4" -> KeyEvent.KEYCODE_4
        "5" -> KeyEvent.KEYCODE_5
        "6" -> KeyEvent.KEYCODE_6
        "7" -> KeyEvent.KEYCODE_7
        "8" -> KeyEvent.KEYCODE_8
        "9" -> KeyEvent.KEYCODE_9
        "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        "mute" -> KeyEvent.KEYCODE_VOLUME_MUTE
        "channel_up" -> KeyEvent.KEYCODE_CHANNEL_UP
        "channel_down" -> KeyEvent.KEYCODE_CHANNEL_DOWN
        "red" -> KeyEvent.KEYCODE_PROG_RED
        "green" -> KeyEvent.KEYCODE_PROG_GREEN
        "yellow" -> KeyEvent.KEYCODE_PROG_YELLOW
        "blue" -> KeyEvent.KEYCODE_PROG_BLUE
        "menu" -> KeyEvent.KEYCODE_MENU
        "guide" -> KeyEvent.KEYCODE_GUIDE
        "info" -> KeyEvent.KEYCODE_INFO
        "exit" -> KeyEvent.KEYCODE_ESCAPE
        // v1.4.4: SOURCE fallback — the physical INPUT button's key.
        // Opens the TV's own source-picker OSD when the HDMI
        // passthrough intent has no handler (see switchInput).
        "tv_input" -> KeyEvent.KEYCODE_TV_INPUT
        "rewind" -> KeyEvent.KEYCODE_MEDIA_REWIND
        "fast_forward" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
        else -> KeyEvent.KEYCODE_UNKNOWN
    }

    /**
     * Best-effort media-key delivery to the system's active media
     * session (v1.3.8) — the app actually playing, even when the
     * launcher sits in the background. The normal synthetic-key path
     * only reaches the launcher's own window, so it can never pause
     * a video playing in another app. Sends DOWN + UP, as a real
     * remote key does. Returns false only when the dispatch threw,
     * so the caller can fall back to the normal key path; a silent
     * no-op (no active session) cannot be detected — the call still
     * returns true.
     */
    fun dispatchMediaKey(context: android.content.Context, key: String): Boolean {
        val code = keyCodeFor(key)
        if (code == KeyEvent.KEYCODE_UNKNOWN) return false
        return try {
            val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * True while something is playing on STREAM_MUSIC — the only
     * cheap signal that a media session plausibly exists. Used for
     * mute (v1.3.8): dispatchMediaKeyEvent silently no-ops with no
     * active session, and mute on the home screen must keep working
     * via the volume toggle instead.
     */
    fun isMusicActive(context: android.content.Context): Boolean {
        return try {
            val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            am.isMusicActive
        } catch (e: Exception) {
            false
        }
    }

    /** Move focus in [direction] from the currently focused view. */
    fun moveFocus(root: View?, direction: Int): Boolean {
        val current = root?.findFocus() ?: return false
        val next = current.focusSearch(direction) ?: return false
        return next.requestFocus()
    }

    /**
     * Phone-remote D-pad key for a launcher SUB-screen (v1.4.7).
     * Dispatches a synthetic DOWN+UP pair to the Activity's window so
     * the key goes through exactly the same handlers as the physical
     * remote (RecyclerView / ScrollView navigation, sliders, the
     * CastViewer's dispatchKeyEvent, the search field's key listener,
     * MENU in the app grid). A synthetic key injected at the Activity
     * level never gets the framework's default focus movement (see
     * MainActivity), so when no view consumed the DOWN event the focus
     * is moved explicitly with [moveFocus] — the same fallback
     * KidsPinActivity uses for its arrows. A consumed key did its own
     * thing (slider step, list scroll, cursor move) and is left alone,
     * so the phone remote ends up behaving exactly like the physical
     * remote on every sub-screen.
     */
    fun dispatchSyntheticKey(activity: Activity, keyCode: Int) {
        val consumed = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        if (consumed) return
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return
        }
        moveFocus(activity.window.decorView, direction)
    }

    fun adjustVolume(context: android.content.Context, key: String) {
        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
        when (key) {
            "vol_up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "vol_down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
        }
    }
}
