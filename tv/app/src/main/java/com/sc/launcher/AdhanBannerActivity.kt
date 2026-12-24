package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Adhan banner (v1.4.0) — a BANNER, not a full-screen takeover.
 *
 * The window is translucent (Theme.SCLauncher.AdhanBanner): only a
 * small top-center card is drawn, the rest of the window is fully
 * transparent, so the video/app underneath stays visible and keeps
 * playing. The activity lives in its OWN task (taskAffinity in the
 * manifest) with excludeFromRecents: pressing Home backgrounds it
 * WITHOUT finishing it, so the adhan keeps playing (see below), and
 * it finishes itself when playback ends.
 *
 * ONLY BACK STOPS THE ADHAN (user rule, v1.4.24): Back on the
 * physical remote (or the phone remote) while the banner is up is
 * the ONE button that stops it. OK, arrows, volume, channel and
 * Home do NOT stop it — Home just backgrounds the banner (not
 * visible, not focused, navigation unblocked) and the adhan plays
 * to the end; the completion listener / cap timer then dismisses
 * and finishes the activity, so no state can leak or linger.
 *
 * FOCUS (deliberate trade-off, read before changing): the banner takes
 * focus while it is up, because that is what lets Back stop it
 * immediately. While focused, D-pad keys go to the banner, not to the
 * app underneath — Home returns navigation at once (adhan keeps
 * playing), Back stops the adhan and returns focus. The alternative
 * — a non-focusable overlay window — would need the
 * SYSTEM_ALERT_WINDOW special permission granted by hand in TV
 * settings, and the remote could not stop it at all.
 *
 * LIFETIME:
 * - Sound on and adhan playing: dismiss when playback ends; the
 *   safety-net cap is the file's real duration + 10 s (the adhan
 *   file is 3:34 long — an earlier fixed 3-minute cap cut the last
 *   ~34 s off every adhan). Playback end normally dismisses first;
 *   the cap only fires if completion never arrives.
 * - Sound off, tone fallback, or audio failed: dismiss after 45 s.
 * - Back: stop immediately. Every other button: adhan keeps playing.
 *
 * SOUND (never fake, never silent-fail):
 * - Sound toggle on + cached adhan file present: play the file
 *   (MediaPlayer, USAGE_MEDIA / CONTENT_TYPE_MUSIC at full player
 *   volume; the file was downloaded once by AdhanAlert and cached).
 * - Before playback (and before the fallback tone) the banner
 *   requests AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE with the SAME
 *   media attributes. On Android TV this is the mechanism that can
 *   make the system duck/mute other audio — including, on some
 *   sets, HDMI input sound such as a game console — while the
 *   adhan plays. It is an attempt, not a guarantee: HDMI audio can
 *   bypass Android apps entirely. If focus is denied or has no
 *   effect, the adhan still plays normally; focus is never allowed
 *   to block or delay it. Focus is abandoned on EVERY exit path
 *   (completion, cap timer, Back, destroy, tone end) via one
 *   idempotent helper, so other audio can never stay ducked.
 *   Losing focus mid-adhan (Assistant, a call) does NOT stop or
 *   duck the adhan — only Back stops it (user rule above).
 * - Sound on but no file / playback failed: a short tone via
 *   ToneGenerator — the visual alert still shows, plus the tone.
 * - Sound toggle off: visual banner only, no audio at all.
 * - ToneGenerator failing too: visual only (still an alert, just
 *   silent — the banner itself is the fallback of last resort).
 *
 * KIDS MODE: the receiver already refuses to show the banner in Kids
 * Mode; this activity double-checks on creation and finishes
 * immediately if Kids Mode is on (belt and braces — e.g. Kids Mode
 * was turned on between the alarm firing and the activity starting).
 *
 * Language follows the launcher's setting via TvLocale.wrap, like
 * every other screen; the layout uses start/end attributes, so Arabic
 * gets full RTL mirroring.
 */
class AdhanBannerActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs

    private var mediaPlayer: MediaPlayer? = null
    private var toneGenerator: ToneGenerator? = null
    private var dismissed = false

    // Transient-exclusive audio focus (v1.4.26): held only while the
    // adhan / fallback tone is actually sounding, then abandoned via
    // releaseAdhanAudioFocus() on every exit path. The request object
    // is typed as Any so this class still loads on pre-API-26 devices
    // (AudioFocusRequest does not exist there; the legacy
    // requestAudioFocus(listener, stream, gain) path is used instead).
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: Any? = null
    private var audioFocusHeld = false
    private var audioFocusLost = false

    /** Focus changes are noted only: losing focus mid-adhan must not
     * stop or duck the adhan (only Back stops it). The request stays
     * ours to abandon at the end even if another app took focus. */
    private val audioFocusChangeListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            audioFocusLost = change != AudioManager.AUDIOFOCUS_GAIN
        }

    /** Guards the fallback tone's delayed stop: a stop scheduled by
     * an earlier tone must never kill a later tone (or release the
     * audio focus a later adhan is holding). */
    private var toneGeneration = 0

    private val handler = Handler(Looper.getMainLooper())

    /** Auto-dismiss timer (see the lifetime rules above). */
    private val dismissRunnable = Runnable { dismiss() }

    companion object {
        /** Banner lifetime when there is no adhan audio playing. */
        const val AUTO_DISMISS_NO_AUDIO_MS = 45_000L
        /** Safety-net cap while the adhan is playing: the file's
         * real duration plus this buffer (playback end normally
         * dismisses first — the timer is only the net). */
        const val AUTO_DISMISS_BUFFER_MS = 10_000L
        /** Cap used only when the player cannot report a duration
         * (unknown / <= 0): generous, so it can never cut a real
         * adhan short the way the old fixed 3-minute cap did. */
        const val AUTO_DISMISS_FALLBACK_MS = 300_000L
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        // Kids Mode: never show the alert inside it (second check —
        // the receiver is the first).
        if (prefs.kidsMode) {
            finish()
            return
        }
        setContentView(R.layout.activity_adhan_banner)
        // No prayer key in the intent: there is nothing real to show —
        // finish rather than display an invented prayer name.
        if (intent.getStringExtra(AdhanAlert.EXTRA_PRAYER_KEY).isNullOrBlank()) {
            finish()
            return
        }
        fillBanner(intent)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.performanceMode = prefs.performanceMode

        // Take focus so Back reaches this activity and can stop the
        // adhan (see the header comment for the trade-off).
        val card = findViewById<View>(R.id.adhanBannerCard)
        card.isFocusable = true
        card.isFocusableInTouchMode = true
        card.requestFocus()

        // ONLY Back stops the adhan (user rule, v1.4.24): OK / arrows
        // / every other key deliberately do nothing here, and there
        // is no click-to-dismiss either (the phone remote's OK reaches
        // the card via performClick — it must not stop the adhan).
        // Home backgrounds the banner and the adhan plays on.
        card.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    dismiss()
                    true
                }
                else -> false
            }
        }

        // Start the sound; it returns how long the banner may stay
        // (adhan duration + buffer while playing, 45 s otherwise —
        // audio end normally dismisses first).
        handler.postDelayed(dismissRunnable, startAlertSound())
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): same listener pattern as
        // MainActivity/KidsPinActivity — without it, a phone-remote OK
        // could not dismiss the banner while MainActivity was paused.
        RemoteBus.listener = this
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // singleTop: a second prayer arriving while the banner is up
        // (should not happen — the receiver dedupes — but be safe):
        // refresh the text and restart the dismiss timer.
        if (intent != null) {
            dismissed = false
            fillBanner(intent)
            handler.removeCallbacks(dismissRunnable)
            // Stop any sound already playing before starting the new
            // one — never two adhan streams at once.
            stopSound()
            handler.postDelayed(dismissRunnable, startAlertSound())
        }
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
        // Something else came to the front (e.g. the user pressed
        // Home): do NOT dismiss — only Back stops the adhan (user
        // rule, v1.4.24). The banner is backgrounded in its own task
        // (not visible, not focused, navigation unblocked) and the
        // adhan keeps playing; the completion listener / cap timer
        // dismisses and finishes this activity when it ends, so
        // nothing leaks even if playback hangs.
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // Only phone Back stops the adhan (user rule, v1.4.24): OK clicks
    // the focused card, which has no click listener any more, so it
    // does nothing; arrows have nowhere to move to on this
    // single-card screen and are harmless no-ops; phone Home goes
    // home and the adhan keeps playing (onHomeRequested below).
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> window.decorView.findFocus()?.performClick()
            "back" -> onBackPressedDispatcher.onBackPressed()
            // Extended phone keys (v1.3.8, same mapping as MainActivity):
            // no-ops on this screen, routed the same way.
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "play_pause", "rewind", "fast_forward", "stop",
            "channel_up", "channel_down",
            "red", "green", "yellow", "blue",
            "menu", "guide", "info", "exit",
            "tv_input" -> {
                val code = RemoteBus.keyCodeFor(key)
                if (code != KeyEvent.KEYCODE_UNKNOWN) RemoteBus.dispatchSyntheticKey(this, code)
            }
        }
    }

    override fun onHomeRequested() {
        // Phone-remote Home must NOT stop the adhan (user rule,
        // v1.4.24 — only Back stops it): go home exactly like the
        // physical Home key, which backgrounds this banner's own
        // task while playback continues. The accessibility global
        // action is the true system Home; when the service is off,
        // starting MainActivity reaches the same home screen (the
        // banner's separate task means singleTask clearing cannot
        // finish it).
        if (!ScAccessibilityService.performGlobalHome()) {
            try {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                // Home unreachable: the banner simply stays up; Back
                // still stops the adhan, and it ends on its own.
            }
        }
    }

    override fun onDestroy() {
        stopSound()
        handler.removeCallbacks(dismissRunnable)
        super.onDestroy()
    }

    /** Fill the banner text from the alarm's extras. The prayer name
     * and time are real data carried from the schedule (never invented
     * here): the key + display time come from the cached prayer times
     * via AdhanAlert.scheduleNext. The caller guarantees the key is
     * present (onCreate finishes without one). */
    private fun fillBanner(intent: Intent) {
        val prayerKey = intent.getStringExtra(AdhanAlert.EXTRA_PRAYER_KEY) ?: return
        val prayerTime = intent.getStringExtra(AdhanAlert.EXTRA_PRAYER_TIME) ?: ""
        val name = AdhanAlert.prayerDisplayName(this, prayerKey)
        findViewById<TextView>(R.id.adhanBannerTitle).text =
            getString(R.string.adhan_banner_title, name)
        findViewById<TextView>(R.id.adhanBannerSubtitle).text =
            if (prayerTime.isNotBlank()) {
                getString(R.string.adhan_banner_subtitle_time, prayerTime)
            } else {
                getString(R.string.adhan_banner_subtitle)
            }
    }

    /**
     * Start the alert sound and return how long the banner may stay
     * before the safety-net auto-dismiss fires. While the adhan is
     * actually playing that is the file's real duration + buffer
     * (the completion listener normally dismisses first); in every
     * non-adhan case (sound off, tone fallback, total audio failure
     * — visual banner still shows) it is the short no-audio lifetime.
     * Falls back to a short tone when the file is missing or playback
     * fails.
     */
    private fun startAlertSound(): Long {
        if (!prefs.adhanSoundEnabled) return AUTO_DISMISS_NO_AUDIO_MS
        if (AdhanAlert.hasCachedAudio(this)) {
            try {
                val player = MediaPlayer().apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        // Same attributes as the audio-focus request,
                        // so the system treats this as the media
                        // playback that took transient-exclusive focus.
                        setAudioAttributes(adhanAudioAttributes())
                    } else {
                        @Suppress("DEPRECATION")
                        setAudioStreamType(AudioManager.STREAM_MUSIC)
                    }
                    setDataSource(AdhanAlert.audioFile(this@AdhanBannerActivity).absolutePath)
                    setOnCompletionListener { dismiss() }
                    setOnErrorListener { _, _, _ ->
                        // Corrupt/truncated file despite the .tmp +
                        // rename guard: release it and fall back to a
                        // tone rather than a silent banner.
                        stopSound()
                        playFallbackTone()
                        true
                    }
                }
                // Assign BEFORE prepare() so the error listener above
                // can release this player via stopSound().
                mediaPlayer = player
                player.prepare()
                // The cap comes from the file's REAL duration (the
                // adhan is 3:34) — never a fixed guess: the old fixed
                // 3-minute cap cut the last ~34 s off every adhan.
                val durationMs = try {
                    player.duration
                } catch (e: Exception) {
                    -1
                }
                // Take transient-exclusive focus right before playback
                // so the system can duck/mute other audio (game/HDMI
                // sound included, where the set honours it). Denied or
                // ineffective focus never blocks the adhan.
                requestAdhanAudioFocus()
                player.setVolume(1.0f, 1.0f)
                player.start()
                return if (durationMs > 0) {
                    durationMs + AUTO_DISMISS_BUFFER_MS
                } else {
                    AUTO_DISMISS_FALLBACK_MS
                }
            } catch (e: Exception) {
                stopSound()
                // Fall through to the tone.
            }
        }
        // No cached adhan (download failed / never completed) or
        // playback failed: a short tone, so the alert is never silent.
        playFallbackTone()
        return AUTO_DISMISS_NO_AUDIO_MS
    }

    /** Short attention tone — the fallback when the adhan file cannot
     * be played. Never throws; a tone failure just leaves the visual
     * banner, which is still an alert. Takes the same transient-
     * exclusive focus as the adhan, released when the tone ends
     * (not held for the banner's whole 45 s). */
    private fun playFallbackTone() {
        if (dismissed) return
        if (toneGenerator != null) stopTone()
        requestAdhanAudioFocus()
        try {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            toneGenerator = tone
            val generation = ++toneGeneration
            tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 2000)
            handler.postDelayed(
                { if (generation == toneGeneration) stopTone() },
                2500
            )
        } catch (e: Exception) {
            // Tone failed too: visual banner only — and never leave
            // focus held for a tone that never sounded.
            stopTone()
            releaseAdhanAudioFocus()
        }
    }

    private fun stopTone() {
        // Invalidate any delayed stop scheduled by this tone, so it
        // cannot fire later against a newer tone/adhan.
        toneGeneration++
        val hadTone = toneGenerator != null
        try {
            toneGenerator?.stopTone()
            toneGenerator?.release()
        } catch (e: Exception) {
        }
        toneGenerator = null
        // Only the tone that held focus releases it here; a stale
        // delayed stop (hadTone == false) must not release focus a
        // later adhan is holding. stopSound() releases regardless.
        if (hadTone) releaseAdhanAudioFocus()
    }

    private fun stopSound() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (e: Exception) {
        }
        mediaPlayer = null
        stopTone()
        // Every exit path funnels through here (completion, cap
        // timer, Back, onNewIntent restart, onDestroy): focus is
        // always abandoned, so other audio can never stay ducked.
        releaseAdhanAudioFocus()
    }

    /** The one set of attributes shared by the player and the focus
     * request: media/music, so the system sees a media takeover. */
    private fun adhanAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    /**
     * Request transient-exclusive audio focus for the adhan. Best
     * effort only: a denied request, a missing AudioManager, or any
     * exception leaves playback to proceed exactly as before — the
     * adhan is never blocked or delayed on focus. Idempotent while
     * focus is already held.
     */
    private fun requestAdhanAudioFocus() {
        if (audioFocusHeld) return
        try {
            val manager = audioManager
                ?: (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                    ?.also { audioManager = it }
                ?: return
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
                    .setAudioAttributes(adhanAudioAttributes())
                    .setAcceptsDelayedFocusGain(false)
                    // The adhan must not be ducked by the system if
                    // something else asks for focus mid-playback;
                    // only Back stops it (see the header comment).
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(
                        audioFocusChangeListener, handler
                    )
                    .build()
                val r = manager.requestAudioFocus(request)
                if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                    r == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
                ) {
                    audioFocusRequest = request
                }
                r
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
            }
            audioFocusHeld =
                result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                    result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
            audioFocusLost = false
        } catch (e: Exception) {
            audioFocusRequest = null
            audioFocusHeld = false
        }
    }

    /**
     * Abandon audio focus. Idempotent and safe to call from every
     * exit path, including when focus was never granted. State is
     * cleared BEFORE abandoning so a re-entrant call cannot leak or
     * double-abandon.
     */
    private fun releaseAdhanAudioFocus() {
        val request = audioFocusRequest
        val wasHeld = audioFocusHeld
        audioFocusRequest = null
        audioFocusHeld = false
        audioFocusLost = false
        if (!wasHeld && request == null) return
        try {
            val manager = audioManager
                ?: (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                    ?.also { audioManager = it }
                ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusRequest = request as? AudioFocusRequest
                if (focusRequest != null) {
                    manager.abandonAudioFocusRequest(focusRequest)
                    return
                }
            }
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(audioFocusChangeListener)
        } catch (e: Exception) {
            // Abandon failed at the system level: our state is already
            // cleared, and process/activity teardown reclaims focus.
        }
    }

    /** Stop the adhan, dismiss the banner and return focus to the
     * app underneath. Idempotent — called from the cap timer, audio
     * completion, and Back (the only button that stops the adhan). */
    private fun dismiss() {
        if (dismissed) return
        dismissed = true
        handler.removeCallbacks(dismissRunnable)
        stopSound()
        finish()
    }
}
