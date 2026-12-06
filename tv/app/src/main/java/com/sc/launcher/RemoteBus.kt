package com.sc.launcher

import android.media.AudioManager
import android.os.Handler
import android.os.Looper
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
    private val main = Handler(Looper.getMainLooper())

    fun dispatch(key: String) {
        main.post { listener?.onRemoteKey(key) }
    }

    fun dispatchHome() {
        main.post { listener?.onHomeRequested() }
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

    fun adjustVolume(context: android.content.Context, key: String) {
        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
        when (key) {
            "vol_up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "vol_down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
        }
    }
}
