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
 * the app. MainActivity registers itself as the listener while resumed.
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
        else -> KeyEvent.KEYCODE_UNKNOWN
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
