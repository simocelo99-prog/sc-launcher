package com.sc.launcher.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import java.io.ByteArrayOutputStream

/**
 * Wallpaper + accent screen:
 *  - 3 wallpaper levels (Dynamic Neon / Cinematic / Pure Black).
 *  - Accent color presets (POST /api/theme — kept working alongside
 *    the glow color in /api/personalization, which is the same accent).
 *  - "Send a photo as wallpaper": pick from the gallery, downscale to
 *    max 1920x1080, JPEG quality ~85, cap ~2 MB, POST as base64.
 */
class WallpaperFragment : Fragment() {

    private lateinit var statusText: TextView

    private fun activity(): MainActivity = requireActivity() as MainActivity

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) sendPhotoAsWallpaper(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_wallpaper, container, false)
        statusText = view.findViewById(R.id.wallpaper_status)

        view.findViewById<Button>(R.id.btn_level_neon).setOnClickListener { setLevel("neon") }
        view.findViewById<Button>(R.id.btn_level_cinematic).setOnClickListener { setLevel("cinematic") }
        view.findViewById<Button>(R.id.btn_level_black).setOnClickListener { setLevel("black") }
        view.findViewById<Button>(R.id.btn_send_photo).setOnClickListener {
            pickPhoto.launch("image/*")
        }

        // Accent presets — same colors as the glow presets on the Style screen.
        val accents = listOf(
            R.id.accent_blue to "#38BDF8",
            R.id.accent_purple to "#8B5CF6",
            R.id.accent_cyan to "#22D3EE",
            R.id.accent_pink to "#EC4899",
            R.id.accent_gold to "#E8B84B",
            R.id.accent_green to "#34D399"
        )
        for ((buttonId, hex) in accents) {
            view.findViewById<Button>(buttonId).setOnClickListener { setAccent(hex) }
        }
        return view
    }

    private fun setLevel(level: String) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        setStatus(getString(R.string.sending))
        Thread {
            try {
                client.setWallpaperLevel(level)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.wallpaper_applied))
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.save_failed))
                }
            }
        }.start()
    }

    private fun setAccent(hex: String) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        Thread {
            try {
                client.setAccent(hex)
                if (isAdded) act.showToast(act.getString(R.string.accent_applied, hex))
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                if (isAdded) act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    private fun setStatus(text: String) {
        if (isAdded) statusText.text = text
    }

    /**
     * Decodes the picked image downsampled so the full-resolution bitmap
     * never sits in memory: a modern phone photo (tens of megapixels)
     * decoded at full size can OOM the app before the downscale step
     * ever runs. inSampleSize brings it near 1920x1080 first; the exact
     * scale below then finishes the job. Returns null if undecodable.
     */
    private fun decodeDownsampled(context: Context, uri: Uri): Bitmap? {
        // v1.2.14: the Context is passed in from the UI thread —
        // this runs on a background thread, where requireContext()
        // throws if the fragment is detached.
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 1920 || bounds.outHeight / sample > 1080) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /**
     * Downscales the picked image to max 1920x1080, JPEG quality ~85,
     * stepping quality down if it is still over ~2 MB, then POSTs it
     * as base64 to /api/wallpaper. Warns and aborts if it cannot fit.
     */
    private fun sendPhotoAsWallpaper(uri: Uri) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        setStatus(getString(R.string.preparing_photo))
        Thread {
            try {
                val original = decodeDownsampled(act, uri)
                    ?: throw IllegalStateException("cannot decode image")

                val scale = minOf(
                    1920f / original.width,
                    1080f / original.height,
                    1.0f
                )
                val bitmap = if (scale < 1.0f) {
                    Bitmap.createScaledBitmap(
                        original,
                        (original.width * scale).toInt(),
                        (original.height * scale).toInt(),
                        true
                    )
                } else {
                    original
                }

                var quality = 85
                var bytes: ByteArray
                do {
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    bytes = out.toByteArray()
                    quality -= 15
                } while (bytes.size > 2 * 1024 * 1024 && quality >= 40)

                if (bytes.size > 2 * 1024 * 1024) {
                    act.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        setStatus(act.getString(R.string.photo_too_large))
                    }
                    return@Thread
                }
                if (bytes.size > 1024 * 1024) {
                    if (isAdded) act.showToast(act.getString(R.string.photo_large_warning))
                }
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                client.setWallpaperImage(base64)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.wallpaper_applied))
                }
            } catch (e: Exception) {
                // Fragment may be gone by now — never touch the activity
                // from this background thread unless still attached.
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.photo_failed))
                }
            }
        }.start()
    }
}
