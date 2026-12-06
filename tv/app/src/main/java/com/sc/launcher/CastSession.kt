package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Cast session (v1.4.0): photos / videos the phone sent to show
 * fullscreen on the TV (POST /api/cast, /api/cast/begin|chunk|end).
 *
 * One session = the items cast since the viewer was last dismissed.
 * Casting more photos appends to the session, so Left/Right in the
 * viewer walks through all of them. The session is transient: when
 * the viewer is dismissed (Back) or the phone sends /api/cast/clear,
 * the files are deleted. At most [MAX_ITEMS] items are kept — casting
 * past that drops the oldest item (and its file) first.
 *
 * Files live under filesDir/cast/ (internal storage, no permission
 * needed). Uploads in progress live in [uploads] and are NOT part of
 * the session until /api/cast/end renames the temp file into place.
 *
 * Threading: the server threads call addPhoto / beginUpload /
 * appendChunk / endUpload / clear; the viewer runs on the main
 * thread. All state is guarded by [lock] and viewer callbacks are
 * posted to the main thread.
 */
object CastSession {

    const val TAG = "SCCast"
    const val TYPE_PHOTO = "photo"
    const val TYPE_VIDEO = "video"

    /** Max items in one session; older items are dropped first. */
    const val MAX_ITEMS = 20

    /** Max bytes for one cast video (256 MB) — bounds disk use on
     *  small-storage TVs. The phone checks the size up front and
     *  refuses anything larger with a plain message. */
    const val MAX_VIDEO_BYTES = 256L * 1024 * 1024

    /** Max base64 chars in one chunk POST (raw chunk is 512 KB). */
    const val MAX_CHUNK_CHARS = 1_500_000

    /** Max base64 chars in one photo POST (same cap as /api/wallpaper). */
    const val MAX_PHOTO_CHARS = 3_000_000

    data class CastItem(val file: File, val type: String, val name: String)

    /** One video upload in progress (temp file + next chunk index). */
    private data class Upload(val file: File, var nextIndex: Int, var size: Long)

    interface Listener {
        /** Session changed (item added / removed): re-read the items. */
        fun onSessionChanged()
        /** Session was cleared (phone Stop / viewer dismissed): exit. */
        fun onSessionCleared()
    }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val items = ArrayList<CastItem>()
    private val uploads = HashMap<String, Upload>()
    private var listener: Listener? = null

    /** Snapshot of the session items (copy — safe to read anywhere). */
    fun snapshot(): List<CastItem> = synchronized(lock) { items.toList() }

    fun setListener(l: Listener?) {
        synchronized(lock) { listener = l }
    }

    private fun castDir(context: Context): File =
        File(context.filesDir, "cast").apply { if (!exists()) mkdirs() }

    /** Delete every stale file in the cast dir (called on server start). */
    fun pruneStaleFiles(context: Context) {
        try {
            castDir(context).listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.e(TAG, "prune failed", e)
        }
    }

    // ------------------------------------------------------------ photos

    /**
     * Save one decoded photo (already downscaled by the phone to at
     * most 1920x1080) as JPEG and append it to the session. Returns
     * the new item count, or -1 when the save failed.
     */
    fun addPhoto(context: Context, jpegBytes: ByteArray, name: String): Int {
        val file = File(castDir(context), "photo_${UUID.randomUUID()}.jpg")
        try {
            FileOutputStream(file).use { it.write(jpegBytes) }
        } catch (e: Exception) {
            Log.e(TAG, "save photo failed", e)
            return -1
        }
        return addItem(context, CastItem(file, TYPE_PHOTO, name))
    }

    // ------------------------------------------------------------ videos

    /** Start a video upload: creates the temp file, returns its id. */
    fun beginUpload(context: Context, name: String): String {
        val id = UUID.randomUUID().toString()
        val file = File(castDir(context), "upload_$id.tmp")
        synchronized(lock) { uploads[id] = Upload(file, 0, 0) }
        return id
    }

    /**
     * Append one chunk to an upload. Returns the next expected index
     * (index + 1) on success, or -1 when the id is unknown, the index
     * is not the expected one (a chunk was lost / duplicated), or the
     * video would pass [MAX_VIDEO_BYTES].
     */
    fun appendChunk(id: String, index: Int, bytes: ByteArray): Int {
        val upload = synchronized(lock) { uploads[id] } ?: return -1
        synchronized(upload) {
            if (index != upload.nextIndex) return -1
            if (upload.size + bytes.size > MAX_VIDEO_BYTES) return -1
            try {
                FileOutputStream(upload.file, true).use { it.write(bytes) }
            } catch (e: Exception) {
                Log.e(TAG, "append chunk failed", e)
                return -1
            }
            upload.size += bytes.size
            upload.nextIndex++
            return upload.nextIndex
        }
    }

    /**
     * Finish a video upload: renames the temp file to its final name
     * and appends it to the session. Returns the new item count, or
     * -1 when the id is unknown or the file is empty / missing.
     */
    fun endUpload(context: Context, id: String, name: String): Int {
        val upload = synchronized(lock) { uploads.remove(id) } ?: return -1
        val finalFile = File(castDir(context), "video_${UUID.randomUUID()}${videoExtension(name)}")
        val ok = try {
            upload.file.renameTo(finalFile) && finalFile.length() > 0
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            try { upload.file.delete() } catch (e: Exception) { }
            return -1
        }
        return addItem(context, CastItem(finalFile, TYPE_VIDEO, name))
    }

    /** Drop an upload in progress (phone aborted / clear). */
    fun cancelUpload(id: String) {
        val upload = synchronized(lock) { uploads.remove(id) } ?: return
        try { upload.file.delete() } catch (e: Exception) { }
    }

    /** Keep the media extension when it is a known video type, else .mp4. */
    private fun videoExtension(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext in listOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")) ".$ext" else ".mp4"
    }

    // ------------------------------------------------------------ session

    private fun addItem(context: Context, item: CastItem): Int {
        var count: Int
        var dropped: CastItem? = null
        synchronized(lock) {
            if (items.size >= MAX_ITEMS) dropped = items.removeAt(0)
            items.add(item)
            count = items.size
        }
        dropped?.let { try { it.file.delete() } catch (e: Exception) { } }
        openViewer(context)
        notifyChanged()
        return count
    }

    /**
     * Clear the whole session: deletes every cast file and any upload
     * in progress, and tells the viewer (if open) to exit.
     */
    fun clear(context: Context) {
        val files: List<File>
        synchronized(lock) {
            files = items.map { it.file }
            items.clear()
            uploads.values.forEach { try { it.file.delete() } catch (e: Exception) { } }
            uploads.clear()
        }
        files.forEach { try { it.delete() } catch (e: Exception) { } }
        main.post { synchronized(lock) { listener?.onSessionCleared() } }
    }

    /**
     * Bring the fullscreen viewer to the front (or start it when it
     * is not open yet). Called from the server thread after a cast
     * lands, so it posts to the main thread. The viewer is a normal
     * activity on top of whatever is showing — Back from it returns
     * to what was underneath, and the launcher is untouched.
     */
    fun openViewer(context: Context) {
        val hasViewer = synchronized(lock) { listener != null }
        if (hasViewer) {
            // Viewer already open: it re-reads the session and jumps
            // to the new item (see onSessionChanged).
            notifyChanged()
            return
        }
        main.post {
            try {
                val intent = Intent(context, CastViewerActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "open viewer failed", e)
            }
        }
    }

    private fun notifyChanged() {
        main.post { synchronized(lock) { listener?.onSessionChanged() } }
    }
}
