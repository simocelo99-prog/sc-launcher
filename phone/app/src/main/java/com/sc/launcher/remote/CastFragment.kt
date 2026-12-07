package com.sc.launcher.remote

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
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
 * Cast screen (v1.4.0): pick a photo or video on the phone and show
 * it FULLSCREEN on the TV, over the same LAN / pairing-token transport
 * as everything else (POST /api/cast, /api/cast/begin|chunk|end).
 *
 *  - Photos: pick several at once — each is downscaled to max
 *    1920x1080, JPEG ~85, cap ~2 MB (same path as "Send a photo as
 *    wallpaper") and sent in one POST; on the TV they queue up, so
 *    Left/Right on the remote walks through them.
 *  - Video: sent chunked (512 KB raw per chunk, base64) so a long
 *    video never sits whole in memory on either side; progress is
 *    shown while it uploads. Videos over 256 MB are refused up
 *    front — that is the TV's cap (CastSession.MAX_VIDEO_BYTES).
 *  - "Stop casting" ends the TV viewer and deletes the cast files.
 *
 * No storage permission is needed: the system pickers
 * (GetContent / GetMultipleContents) grant access to exactly the
 * picked item(s), same as the wallpaper photo picker.
 */
class CastFragment : Fragment() {

    private lateinit var statusText: TextView

    private fun activity(): MainActivity = requireActivity() as MainActivity

    companion object {
        /** Raw bytes per video chunk (base64 inflates it to ~683 KB). */
        private const val VIDEO_CHUNK_BYTES = 512 * 1024

        /** TV-side cap for one cast video — must match
         *  CastSession.MAX_VIDEO_BYTES on the TV. */
        private const val MAX_VIDEO_BYTES = 256L * 1024 * 1024

        /** Per-photo cap, same as the wallpaper photo path. */
        private const val MAX_PHOTO_BYTES = 2 * 1024 * 1024
    }

    private val pickPhotos =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            if (uris.isNotEmpty()) sendPhotos(uris)
        }

    private val pickVideo = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) sendVideo(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_cast, container, false)
        statusText = view.findViewById(R.id.cast_status)

        view.findViewById<Button>(R.id.btn_cast_photos).setOnClickListener {
            pickPhotos.launch("image/*")
        }
        view.findViewById<Button>(R.id.btn_cast_video).setOnClickListener {
            pickVideo.launch("video/*")
        }
        view.findViewById<Button>(R.id.btn_cast_stop).setOnClickListener { stopCasting() }
        return view
    }

    private fun setStatus(text: String) {
        if (isAdded) statusText.text = text
    }

    private fun stopCasting() {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            setStatus(getString(R.string.cast_not_connected))
            return
        }
        setStatus(getString(R.string.cast_stopping))
        Thread {
            try {
                client.clearCast()
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.cast_stopped))
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.cast_failed))
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ photos

    private fun sendPhotos(uris: List<Uri>) {
        // v1.2.14: capture the activity + resolver on the UI thread
        // BEFORE the background Thread — requireActivity() /
        // requireContext() after a tab switch detaches this fragment
        // throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            setStatus(getString(R.string.cast_not_connected))
            return
        }
        val resolver = requireContext().contentResolver
        Thread {
            try {
                for ((i, uri) in uris.withIndex()) {
                    act.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        setStatus(act.getString(R.string.cast_sending_photo, i + 1, uris.size))
                    }
                    val bytes = encodePhoto(uri, resolver)
                        ?: throw IllegalStateException("cannot decode image")
                    if (!client.castPhoto(
                            Base64.encodeToString(bytes, Base64.NO_WRAP),
                            displayName(uri, resolver)
                        )
                    ) {
                        throw IllegalStateException("cast rejected")
                    }
                }
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.cast_sent))
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.cast_failed))
                }
            }
        }.start()
    }

    /**
     * Downscales the picked image to max 1920x1080, JPEG quality ~85,
     * stepping quality down if it is still over ~2 MB. Returns null
     * when the image cannot be decoded or cannot fit. Same approach
     * as WallpaperFragment's photo path.
     * v1.2.14: takes the ContentResolver as a parameter — this runs
     * on a background thread, where requireContext() throws if detached.
     */
    private fun encodePhoto(uri: Uri, resolver: ContentResolver): ByteArray? {
        val original = decodeDownsampled(uri, resolver) ?: return null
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
        } while (bytes.size > MAX_PHOTO_BYTES && quality >= 40)
        if (bytes.size > MAX_PHOTO_BYTES) return null
        return bytes
    }

    /**
     * Decodes the picked image downsampled so the full-resolution
     * bitmap never sits in memory: a modern phone photo (tens of
     * megapixels) decoded at full size can OOM the app before the
     * downscale step ever runs.
     * v1.2.14: takes the ContentResolver as a parameter — this runs
     * on a background thread, where requireContext() throws if detached.
     */
    private fun decodeDownsampled(uri: Uri, resolver: ContentResolver): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 1920 || bounds.outHeight / sample > 1080) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    // ------------------------------------------------------------ video

    private fun sendVideo(uri: Uri) {
        // v1.2.14: capture the activity + resolver on the UI thread
        // BEFORE the background Thread — requireActivity() /
        // requireContext() after a tab switch detaches this fragment
        // throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            setStatus(getString(R.string.cast_not_connected))
            return
        }
        val resolver = requireContext().contentResolver
        val size = fileSize(uri)
        if (size > MAX_VIDEO_BYTES) {
            setStatus(getString(R.string.cast_video_too_large))
            return
        }
        val name = displayName(uri, resolver)
        setStatus(getString(R.string.cast_sending_video, 0))
        Thread {
            var uploadId: String? = null
            try {
                uploadId = client.castVideoBegin(name)
                val buffer = ByteArray(VIDEO_CHUNK_BYTES)
                var index = 0
                var sent = 0L
                resolver.openInputStream(uri)?.use { input ->
                    while (true) {
                        var offset = 0
                        while (offset < buffer.size) {
                            val n = input.read(buffer, offset, buffer.size - offset)
                            if (n < 0) break
                            offset += n
                        }
                        if (offset == 0) break
                        val chunk = buffer.copyOf(offset)
                        val base64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
                        if (!client.castVideoChunk(uploadId, index, base64)) {
                            throw IllegalStateException("chunk rejected")
                        }
                        index++
                        sent += offset
                        val percent = if (size > 0) (sent * 100 / size).toInt() else -1
                        act.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            setStatus(
                                if (percent >= 0) {
                                    act.getString(R.string.cast_sending_video, percent)
                                } else {
                                    act.getString(R.string.cast_sending_video_unknown, index)
                                }
                            )
                        }
                    }
                } ?: throw IllegalStateException("cannot open video")
                if (!client.castVideoEnd(uploadId)) {
                    throw IllegalStateException("cast end rejected")
                }
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.cast_sent))
                }
            } catch (e: Exception) {
                // Drop the half-uploaded temp file on the TV; the
                // session itself (earlier cast items) is untouched.
                uploadId?.let {
                    try { client.cancelCastUpload(it) } catch (ignored: Exception) { }
                }
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    setStatus(act.getString(R.string.cast_failed))
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ picker metadata

    /** Display name of the picked item (e.g. "IMG_1234.jpg"), "" when unknown.
     *  v1.2.14: takes the ContentResolver as a parameter — this is
     *  reached from a background thread (sendPhotos), where
     *  requireContext() throws if detached. */
    private fun displayName(uri: Uri, resolver: ContentResolver): String {
        return try {
            resolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                } else {
                    null
                }
            } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /** Size in bytes of the picked item, or -1 when the provider does not report it. */
    private fun fileSize(uri: Uri): Long {
        return try {
            requireContext().contentResolver.query(
                uri, arrayOf(OpenableColumns.SIZE), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE))
                } else {
                    -1L
                }
            } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }
}
