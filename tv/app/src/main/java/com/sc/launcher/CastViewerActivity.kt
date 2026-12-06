package com.sc.launcher

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity

/**
 * Cast viewer (v1.4.0): fullscreen photo / video the phone cast
 * over the LAN (POST /api/cast). Opened by [CastSession] the moment
 * a photo or video lands — on top of whatever is showing (home, an
 * app, the screensaver) — and Back returns to exactly what was
 * underneath; the launcher itself is never touched.
 *
 * Remote-only navigation (no touch / mouse):
 *  - Left / Up: previous item, Right / Down: next item.
 *  - OK: play / pause while a video is showing.
 *  - Back: exit the viewer (the cast session files are deleted).
 *
 * Photos are decoded downsampled to the screen so a 1920x1080 cast
 * never OOMs the TV. Videos play in the platform VideoView and loop
 * when the last item is a video; when a video ends and a next item
 * exists, it advances to it.
 */
class CastViewerActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var imageView: ImageView
    private lateinit var videoView: VideoView
    private lateinit var counterView: TextView
    private lateinit var hintView: TextView
    private lateinit var pausedView: TextView
    private val handler = Handler(Looper.getMainLooper())

    private var items: List<CastSession.CastItem> = emptyList()
    private var index = 0
    private var videoPaused = false

    /** Hide the hint a few seconds after each navigation. */
    private val hideHint = Runnable { hintView.visibility = View.GONE }

    private val sessionListener = object : CastSession.Listener {
        override fun onSessionChanged() {
            // A new item was cast while the viewer is open: jump to it.
            val fresh = CastSession.snapshot()
            if (fresh.isEmpty()) return
            val wasLast = index >= items.size - 1
            items = fresh
            if (wasLast) index = items.size - 1
            showCurrent()
        }

        override fun onSessionCleared() {
            // Phone pressed Stop casting: exit, nothing to show.
            finish()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            setOnPreparedListener { _ ->
                // No isLooping: the completion listener below restarts
                // the last video and advances to the next item when
                // there is one — isLooping would swallow the
                // completion event if a second item arrived mid-play.
                if (!videoPaused) start()
            }
            setOnCompletionListener {
                // Video ended: advance when there is a next item,
                // otherwise replay from the start.
                if (index < items.size - 1) {
                    index++
                    showCurrent()
                } else {
                    videoView.start()
                }
            }
            setOnErrorListener { _, _, _ ->
                // Unplayable file: skip to the next item instead of
                // sitting on a black screen; exit when nothing is left.
                if (index < items.size - 1) {
                    index++
                    showCurrent()
                } else {
                    finish()
                }
                true
            }
        }
        counterView = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.parseColor("#D8DCE8"))
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = 24 }
        }
        hintView = TextView(this).apply {
            text = getString(R.string.cast_hint)
            textSize = 18f
            setTextColor(Color.parseColor("#8A94AC"))
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = 64 }
        }
        pausedView = TextView(this).apply {
            text = getString(R.string.cast_paused)
            textSize = 22f
            setTextColor(Color.WHITE)
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        root.addView(imageView)
        root.addView(videoView)
        root.addView(counterView)
        root.addView(hintView)
        root.addView(pausedView)
        setContentView(root)

        items = CastSession.snapshot()
        if (items.isEmpty()) {
            // Nothing to show (viewer opened with an empty session):
            // exit rather than sitting on a black screen.
            finish()
            return
        }
        index = items.size - 1 // newest cast item
        CastSession.setListener(sessionListener)
        showCurrent()
    }

    /** Show the item at [index]: photo in the ImageView, video in the VideoView. */
    private fun showCurrent() {
        val item = items.getOrNull(index) ?: run { finish(); return }
        videoPaused = false
        pausedView.visibility = View.GONE
        counterView.text = getString(R.string.cast_counter, index + 1, items.size)
        counterView.visibility = if (items.size > 1) View.VISIBLE else View.GONE
        hintView.visibility = View.VISIBLE
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, 5000)
        if (item.type == CastSession.TYPE_VIDEO) {
            imageView.visibility = View.GONE
            imageView.setImageDrawable(null)
            videoView.visibility = View.VISIBLE
            try {
                videoView.setVideoPath(item.file.absolutePath)
            } catch (e: Exception) {
                finish()
            }
        } else {
            videoView.visibility = View.GONE
            try { videoView.stopPlayback() } catch (e: Exception) { }
            imageView.visibility = View.VISIBLE
            imageView.setImageBitmap(decodeDownsampled(item.file.absolutePath))
        }
    }

    /**
     * Decode the photo downsampled to the screen size: the phone
     * already caps casts at 1920x1080, but a full decode on a
     * low-memory TV still risks an OOM, so the bitmap never exceeds
     * the display. Returns null when the file is undecodable.
     */
    private fun decodeDownsampled(path: String): android.graphics.Bitmap? {
        val metrics = resources.displayMetrics
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > metrics.widthPixels ||
            bounds.outHeight / sample > metrics.heightPixels
        ) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, opts)
    }

    /** Remote-only navigation: arrows move, OK pauses a video, Back exits. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    finish()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> {
                    move(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    move(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    toggleVideoPause()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun move(delta: Int) {
        if (items.size <= 1) return
        index = (index + delta + items.size) % items.size // wraps around
        showCurrent()
    }

    private fun toggleVideoPause() {
        if (videoView.visibility != View.VISIBLE) return
        if (videoView.isPlaying) {
            videoView.pause()
            videoPaused = true
            pausedView.visibility = View.VISIBLE
        } else {
            videoView.start()
            videoPaused = false
            pausedView.visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): same listener pattern as
        // MainActivity/KidsPinActivity — without it, phone-remote keys
        // died here while MainActivity was paused.
        RemoteBus.listener = this
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // Arrows AND OK go through the shared synthetic-key path (RemoteBus)
    // — this activity's dispatchKeyEvent handles them (move / pause),
    // so they must be synthetic events, NOT performClick: there is no
    // focused button to click here. Back/Home exit the viewer.
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_CENTER)
            "back" -> onBackPressedDispatcher.onBackPressed()
            // Extended phone keys (v1.3.8, same mapping as MainActivity):
            // play/pause also toggles the video via dispatchKeyEvent;
            // the rest are no-ops on this screen.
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

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
        // Pause a playing video when the viewer loses the foreground
        // (e.g. user pressed Home): it must not keep playing audio
        // behind another app.
        if (videoView.visibility == View.VISIBLE && videoView.isPlaying) {
            videoView.pause()
            videoPaused = true
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(hideHint)
        try { videoView.stopPlayback() } catch (e: Exception) { }
        CastSession.setListener(null)
        // The session is transient: dismissing the viewer deletes the
        // cast files, so the next cast starts clean. Only when this
        // activity is really finishing — a config change must not wipe
        // the session out from under a recreated viewer.
        if (isFinishing) CastSession.clear(this)
    }
}
