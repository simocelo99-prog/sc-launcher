package com.sc.launcher

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Navigation sounds (v1.4.19) — short, pleasant blips for moving,
 * selecting, going back and opening a menu.
 *
 * - SoundPool, async, NEVER blocks navigation: play() returns
 *   immediately (the pool plays on its own thread) and a click that
 *   launches an app fires the launch intent independently of the
 *   sound — the standing rule "no animation/sound may slow app
 *   opening" holds by construction.
 * - One tiny bundled WAV per tone style (~3–6 KB each, synthesized
 *   sine blips — no licensing issues, no ringtones, no system
 *   notification sounds). The four actions share the style's WAV
 *   and differ by SoundPool playback rate (pitch): move 1.0x,
 *   select 1.25x, back 0.8x, menu 1.4x — so each action is audibly
 *   distinct without shipping twelve files.
 * - Respects [Prefs.toneEnabled] everywhere: off means silent,
 *   except an explicit style preview in Settings (the user asked
 *   to hear that style in order to pick it — same as a ringtone
 *   picker previewing while silent mode is on).
 * - Move sounds are throttled (60 ms) so holding an arrow through
 *   the dock is a soft patter, not a machine gun; opening a menu
 *   suppresses the move tick from the menu's own first-entry focus
 *   for 250 ms, so menu-open is one chime, not two.
 * - Never crashes the launcher: every call is wrapped — a missing
 *   asset, a failed load or a dead SoundPool just means silence.
 */
object ToneSounds {

    enum class Action { MOVE, SELECT, BACK, MENU }

    /** Styles, in order — the names shown in Settings (names only,
     *  same rule as the color names). "soft" is the default. v1.4.23
     *  adds the two calm ones he asked for ("اصوات هادئه"): "calm"
     *  is the quietest (low 440 Hz blip + volume/rate scale below)
     *  and "gentle" sits between calm and soft. */
    val STYLES = listOf("soft", "classic", "pop", "calm", "gentle")
    const val DEFAULT_STYLE = "soft"

    private const val MOVE_THROTTLE_MS = 60L
    private const val MENU_MOVE_SUPPRESS_MS = 250L
    private const val PREVIEW_GAP_MS = 170L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pool: SoundPool? = null
    private var soundId = 0
    private var loaded = false
    private var loadedStyle: String? = null
    private var pendingAction: Action? = null
    private var previewPending = false
    private var lastMoveAt = 0L
    private var suppressMovesUntil = 0L
    private var cachedPrefs: Prefs? = null

    private fun prefs(context: Context): Prefs {
        val cached = cachedPrefs
        if (cached != null) return cached
        return Prefs(context.applicationContext).also { cachedPrefs = it }
    }

    private fun resFor(style: String): Int = when (style) {
        "classic" -> R.raw.tone_classic
        "pop" -> R.raw.tone_pop
        "calm" -> R.raw.tone_calm
        "gentle" -> R.raw.tone_gentle
        else -> R.raw.tone_soft
    }

    private fun rateFor(action: Action): Float = when (action) {
        Action.MOVE -> 1.0f
        Action.SELECT -> 1.25f
        Action.BACK -> 0.8f
        Action.MENU -> 1.4f
    }

    private fun volumeFor(action: Action): Float = when (action) {
        Action.MOVE -> 0.5f
        else -> 0.65f
    }

    /**
     * v1.4.23 calm styles: the WAVs are already quieter, and the
     * playback itself is scaled down too — "calm" plays at 60%
     * volume and 0.9x pitch, "gentle" at 80% / 0.95x — so the calm
     * styles stay unobtrusive on every action. The SoundPool rate
     * is clamped to its 0.5–2.0 range in [playLoaded].
     */
    private fun volumeScaleFor(style: String): Float = when (style) {
        "calm" -> 0.6f
        "gentle" -> 0.8f
        else -> 1.0f
    }

    private fun rateScaleFor(style: String): Float = when (style) {
        "calm" -> 0.9f
        "gentle" -> 0.95f
        else -> 1.0f
    }

    /** Preload the current style's sound (MainActivity / Settings
     *  onCreate) so the first navigation blip is not lost to the
     *  async load. Safe to call repeatedly; a no-op once loaded. */
    fun ensure(context: Context) {
        try {
            ensureLoaded(context.applicationContext, prefs(context).toneStyle)
        } catch (e: Exception) {
            // Silence, never a crash.
        }
    }

    private fun ensureLoaded(appContext: Context, style: String) {
        if (pool == null) {
            pool = SoundPool.Builder()
                .setMaxStreams(4)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()
            pool?.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0 && sampleId == soundId) {
                    loaded = true
                    if (previewPending) {
                        previewPending = false
                        playLoaded(Action.MOVE)
                        mainHandler.postDelayed({ playLoaded(Action.SELECT) }, PREVIEW_GAP_MS)
                    } else {
                        pendingAction?.let { playLoaded(it) }
                        pendingAction = null
                    }
                }
            }
        }
        if (loadedStyle == style && soundId != 0) return
        // Style changed (or first load): drop the old sample and
        // load the new one. A load already in flight for a previous
        // style is ignored by the sampleId check above.
        if (soundId != 0) {
            try { pool?.unload(soundId) } catch (e: Exception) { }
            soundId = 0
            loaded = false
            pendingAction = null
        }
        loadedStyle = style
        soundId = pool?.load(appContext, resFor(style), 1) ?: 0
    }

    private fun playLoaded(action: Action) {
        try {
            val p = pool ?: return
            if (soundId == 0) return
            val style = loadedStyle ?: DEFAULT_STYLE
            val volume = (volumeFor(action) * volumeScaleFor(style)).coerceIn(0f, 1f)
            val rate = (rateFor(action) * rateScaleFor(style)).coerceIn(0.5f, 2.0f)
            p.play(soundId, volume, volume, 1, 0, rate)
        } catch (e: Exception) {
            // Silence, never a crash.
        }
    }

    /** Play one navigation sound, if sounds are on. Async and
     *  non-blocking; a no-op when disabled, throttled (move) or
     *  suppressed (menu-open window). */
    fun play(context: Context, action: Action) {
        try {
            val p = prefs(context)
            if (!p.toneEnabled) return
            if (action == Action.MOVE) {
                val now = SystemClock.uptimeMillis()
                if (now - lastMoveAt < MOVE_THROTTLE_MS) return
                if (now < suppressMovesUntil) return
                lastMoveAt = now
            }
            if (action == Action.MENU) {
                suppressMovesUntil = SystemClock.uptimeMillis() + MENU_MOVE_SUPPRESS_MS
            }
            val appContext = context.applicationContext
            ensureLoaded(appContext, p.toneStyle)
            if (loaded) playLoaded(action) else pendingAction = action
        } catch (e: Exception) {
            // Silence, never a crash.
        }
    }

    /**
     * Preview a style in Settings: its move sound, then its select
     * sound. Plays even when sounds are off — the user tapped the
     * style to hear it. Call after writing the new style to Prefs
     * (or pass the style explicitly — the load follows [style]).
     */
    fun preview(context: Context, style: String) {
        try {
            val appContext = context.applicationContext
            ensureLoaded(appContext, style)
            if (loaded) {
                playLoaded(Action.MOVE)
                mainHandler.postDelayed({ playLoaded(Action.SELECT) }, PREVIEW_GAP_MS)
            } else {
                previewPending = true
            }
        } catch (e: Exception) {
            // Silence, never a crash.
        }
    }

    /**
     * Call at the top of an Activity's dispatchKeyEvent (before
     * super) for the physical remote: plays the select/back sound
     * for the key. Returns nothing and never consumes the key —
     * the event still flows to the focused view / back handling.
     * Only ACTION_DOWN, first press (repeatCount 0): a held OK
     * must not stutter the sound.
     */
    fun onDispatchKeyDown(context: Context, event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                play(context, Action.SELECT)
            KeyEvent.KEYCODE_BACK -> play(context, Action.BACK)
        }
    }
}
