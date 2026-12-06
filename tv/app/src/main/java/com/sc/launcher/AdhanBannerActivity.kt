package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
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
 * playing. The activity is small, has noHistory + excludeFromRecents,
 * and finishes itself — it never stays in the back stack.
 *
 * FOCUS (deliberate trade-off, read before changing): the banner takes
 * focus while it is up, because that is what lets OK / Back dismiss it
 * immediately. While focused, D-pad keys go to the banner, not to the
 * app underneath — so the banner's lifetime is kept SHORT (see below)
 * and focus returns to the underlying app the moment it dismisses.
 * The alternative — a non-focusable overlay window — would need the
 * SYSTEM_ALERT_WINDOW special permission granted by hand in TV
 * settings, and the remote could not dismiss it at all. The banner
 * never swallows keys after it is gone: dismiss() always runs
 * (timer / audio end / OK / Back / onPause), and onPause also
 * dismisses, so no state can leave navigation blocked afterwards.
 *
 * LIFETIME:
 * - Sound on and adhan playing: dismiss when playback ends, hard cap
 *   3 minutes (the adhan is ~2 min; the cap is a safety net, not a
 *   target).
 * - Sound off, tone fallback, or audio failed: dismiss after 45 s.
 * - OK / DPAD_CENTER / Back: dismiss immediately.
 *
 * SOUND (never fake, never silent-fail):
 * - Sound toggle on + cached adhan file present: play the file
 *   (MediaPlayer, USAGE_ALARM so it is heard even if the music volume
 *   is low; the file was downloaded once by AdhanAlert and cached).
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

    private val handler = Handler(Looper.getMainLooper())

    /** Auto-dismiss timer (see the lifetime rules above). */
    private val dismissRunnable = Runnable { dismiss() }

    companion object {
        /** Banner lifetime when there is no adhan audio playing. */
        const val AUTO_DISMISS_NO_AUDIO_MS = 45_000L
        /** Hard cap while the adhan is playing (playback end normally
         * dismisses first — this is only the safety net). */
        const val AUTO_DISMISS_MAX_MS = 180_000L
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

        // Take focus so OK / Back reach this activity and dismiss the
        // banner (see the header comment for the trade-off).
        val card = findViewById<View>(R.id.adhanBannerCard)
        card.isFocusable = true
        card.isFocusableInTouchMode = true
        card.requestFocus()

        // OK / Back dismiss; every other key is deliberately NOT
        // consumed here — but while the banner holds focus the system
        // still routes D-pad keys to this window, so the short
        // lifetime above is what keeps that from ever feeling stuck.
        card.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_BACK -> {
                    dismiss()
                    true
                }
                else -> false
            }
        }
        card.setOnClickListener { dismiss() }

        // Start the sound; the dismiss timer depends on whether the
        // adhan is actually playing (audio end dismisses first).
        val adhanPlaying = startAlertSound()
        handler.postDelayed(
            dismissRunnable,
            if (adhanPlaying) AUTO_DISMISS_MAX_MS else AUTO_DISMISS_NO_AUDIO_MS
        )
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
            val adhanPlaying = startAlertSound()
            handler.postDelayed(
                dismissRunnable,
                if (adhanPlaying) AUTO_DISMISS_MAX_MS else AUTO_DISMISS_NO_AUDIO_MS
            )
        }
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
        // Something else came to the front (e.g. the user pressed
        // Home): the banner must not linger behind it — dismiss now.
        // Guarded by [dismissed], and finish() during the normal
        // dismiss path also lands here, so this is idempotent.
        dismiss()
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused card (dismisses); arrows have nowhere to
    // move to on this single-card screen and are harmless no-ops.
    // Back/Home dismiss via onPause's dismiss() as well.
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
        finish()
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
     * Start the alert sound. Returns true when the cached adhan file
     * is actually playing (so the dismiss timer can wait for it).
     * Falls back to a short tone when the file is missing or playback
     * fails; returns false in every non-adhan case (sound off, tone
     * fallback, or total audio failure — visual banner still shows).
     */
    private fun startAlertSound(): Boolean {
        if (!prefs.adhanSoundEnabled) return false
        if (AdhanAlert.hasCachedAudio(this)) {
            try {
                val player = MediaPlayer().apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        setAudioStreamType(AudioManager.STREAM_ALARM)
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
                player.start()
                return true
            } catch (e: Exception) {
                stopSound()
                // Fall through to the tone.
            }
        }
        // No cached adhan (download failed / never completed) or
        // playback failed: a short tone, so the alert is never silent.
        playFallbackTone()
        return false
    }

    /** Short attention tone — the fallback when the adhan file cannot
     * be played. Never throws; a tone failure just leaves the visual
     * banner, which is still an alert. */
    private fun playFallbackTone() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_ALARM, 80)
            toneGenerator = tone
            tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 2000)
            handler.postDelayed({ stopTone() }, 2500)
        } catch (e: Exception) {
            // Tone failed too: visual banner only.
        }
    }

    private fun stopTone() {
        try {
            toneGenerator?.stopTone()
            toneGenerator?.release()
        } catch (e: Exception) {
        }
        toneGenerator = null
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
    }

    /** Dismiss the banner and return focus to the app underneath.
     * Idempotent — safe to call from the timer, audio completion,
     * OK/Back and onPause. */
    private fun dismiss() {
        if (dismissed) return
        dismissed = true
        handler.removeCallbacks(dismissRunnable)
        stopSound()
        finish()
    }
}
