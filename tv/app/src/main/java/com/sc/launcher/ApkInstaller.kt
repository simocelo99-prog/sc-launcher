package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * POST /api/install-apk (v1.4.8): install an APK sent from the phone
 * companion over Wi-Fi. The phone picks one plain .apk and POSTs its
 * raw bytes (Content-Type application/vnd.android.package-archive,
 * X-File-Name: URL-encoded filename, X-SC-Token auth — same pairing
 * token as every other endpoint, checked by LauncherServer before
 * this runs).
 *
 *  - Streaming only: the body is written to cacheDir in 64 KB chunks
 *    and never sits whole in memory. The cap (500 MB) is enforced
 *    WHILE streaming — a larger body is cut off and the partial file
 *    deleted, never buffered.
 *  - The file is validated with PackageManager.getPackageArchiveInfo
 *    before anything is fired: a file that does not parse as an APK
 *    is deleted and answered with an honest bad_file error.
 *  - Install goes through the SYSTEM installer (ACTION_VIEW +
 *    FileProvider URI, same flow as the in-app self-update in
 *    UpdateDialog). HONEST LIMIT: stock Android never installs
 *    silently — the system installer always asks the user to confirm
 *    Install once, and "Install unknown apps" must be granted once
 *    for SC Launcher. When that switch is off the answer is
 *    install_blocked and nothing is fired, so the phone can tell the
 *    user exactly what to enable.
 *  - The installer intent is fired on the main thread from the
 *    foreground activity when it is resumed (same lesson as the HDMI
 *    switch in v1.4.4: a fire-and-forget startActivity from the
 *    service context is silently dropped on this Sharp Google TV),
 *    application context only when the launcher is backgrounded.
 *  - The sent file is left in cacheDir after firing: the installer
 *    reads it asynchronously. The next send prunes stale install-*
 *    files first, so sends never accumulate.
 */
object ApkInstaller {

    /** Hard cap for one sent APK — must match the phone's pre-check. */
    const val MAX_APK_BYTES = 500L * 1024 * 1024

    const val APK_MIME = "application/vnd.android.package-archive"

    /** Error strings in {"ok":false,"error":...} — the phone maps
     *  these to toasts, so they are part of the contract. */
    const val ERROR_BAD_FILE = "bad_file"
    const val ERROR_TOO_LARGE = "too_large"
    const val ERROR_INSTALL_BLOCKED = "install_blocked"
    const val ERROR_SERVER_ERROR = "server_error"
    const val ERROR_BAD_REQUEST = "bad_request"

    private const val BUFFER_BYTES = 64 * 1024

    /**
     * Streams the raw request body to a file, validates it as an APK
     * and fires the system installer. [input] is positioned exactly
     * at the first body byte (LauncherServer reads headers byte-wise
     * so no body byte is buffered ahead). [contentLength] is the
     * Content-Length header (0 when the phone sent chunked transfer
     * encoding, which is the normal path). Returns the HTTP status
     * line + JSON payload for the response.
     */
    fun installFromStream(
        context: Context,
        input: InputStream,
        contentLength: Int,
        headers: Map<String, String>
    ): Pair<String, JSONObject> {
        val fileName = headers["x-file-name"]?.let {
            try {
                java.net.URLDecoder.decode(it, "UTF-8")
            } catch (e: Exception) {
                it
            }
        } ?: ""
        if (!fileName.endsWith(".apk", ignoreCase = true)) {
            return "400 Bad Request" to errorJson(ERROR_BAD_FILE)
        }
        // The phone sends chunked transfer encoding (no
        // Content-Length); a fixed-length body is accepted too. With
        // neither, there is no body to read at all.
        val body: InputStream = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                ChunkedInputStream(input)
            contentLength > 0 -> BoundedInputStream(input, contentLength.toLong())
            else -> return "400 Bad Request" to errorJson(ERROR_BAD_REQUEST)
        }
        // Drop files from earlier sends first (the installer reads
        // asynchronously, so a file is only pruned once a NEW send
        // arrives — never while its own install is in flight).
        pruneStaleInstallFiles(context)
        val file = File(context.cacheDir, "install-${UUID.randomUUID()}.apk")
        return try {
            var total = 0L
            FileOutputStream(file).use { out ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = body.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_APK_BYTES) {
                        // Over the cap: stop reading, drop the file.
                        file.delete()
                        return "413 Payload Too Large" to errorJson(ERROR_TOO_LARGE)
                    }
                    out.write(buffer, 0, n)
                }
            }
            if (total == 0L) {
                file.delete()
                return "400 Bad Request" to errorJson(ERROR_BAD_FILE)
            }
            // Must parse as a real APK before the installer is fired.
            val info = try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            } catch (e: Exception) {
                Log.e(LauncherServer.TAG, "apk parse failed", e)
                null
            }
            if (info == null) {
                file.delete()
                return "400 Bad Request" to errorJson(ERROR_BAD_FILE)
            }
            // "Install unknown apps" gate (API 26+): without it the
            // system installer would only show a dead end, so answer
            // install_blocked and let the phone explain the fix.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                file.delete()
                return "200 OK" to errorJson(ERROR_INSTALL_BLOCKED)
            }
            if (!fireInstall(context, file)) {
                file.delete()
                return "500 Internal Server Error" to errorJson(ERROR_SERVER_ERROR)
            }
            val label = try {
                info.applicationInfo?.loadLabel(context.packageManager)?.toString()
            } catch (e: Exception) {
                null
            } ?: info.packageName
            "200 OK" to JSONObject()
                .put("ok", true)
                .put("package", info.packageName)
                .put("label", label)
                .put("fileName", fileName)
        } catch (e: Exception) {
            Log.e(LauncherServer.TAG, "install-apk failed", e)
            try {
                file.delete()
            } catch (ignored: Exception) {
            }
            "500 Internal Server Error" to errorJson(ERROR_SERVER_ERROR)
        }
    }

    /** ACTION_VIEW + FileProvider URI, same flow as UpdateDialog.
     *  Returns true when the intent was fired (the system installer
     *  then asks the user to confirm Install once — no silent
     *  install, ever). */
    private fun fireInstall(context: Context, apk: File): Boolean {
        val uri = try {
            FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", apk
            )
        } catch (e: Exception) {
            Log.e(LauncherServer.TAG, "fileprovider uri failed", e)
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runOnMain {
            try {
                val activity = ServerHub.foregroundActivity
                if (activity != null && !activity.isFinishing) {
                    activity.startActivity(intent)
                } else {
                    context.startActivity(intent)
                }
                true
            } catch (e: Exception) {
                Log.e(LauncherServer.TAG, "installer intent failed", e)
                false
            }
        }
    }

    /**
     * Runs [block] on the main thread and waits up to 5 s for its
     * result. If the main thread never answers, runs it on this
     * thread instead — startActivity with FLAG_ACTIVITY_NEW_TASK is
     * safe off the main thread. The AtomicBoolean guarantees the
     * block runs exactly once even if the main-thread post lands
     * late (unlike a plain double-run fallback, which would fire
     * the installer twice).
     */
    private fun runOnMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val claimed = AtomicBoolean(false)
        var result = false
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            if (claimed.compareAndSet(false, true)) result = block()
            done.countDown()
        }
        if (!done.await(5, TimeUnit.SECONDS)) {
            if (claimed.compareAndSet(false, true)) result = block()
        }
        return result
    }

    /** Deletes install-*.apk files left in cacheDir by earlier sends. */
    private fun pruneStaleInstallFiles(context: Context) {
        try {
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("install-") && file.name.endsWith(".apk")) {
                    try {
                        file.delete()
                    } catch (ignored: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            // Best effort only — a leftover file never blocks a send.
        }
    }

    private fun errorJson(error: String): JSONObject =
        JSONObject().put("ok", false).put("error", error)

    /**
     * Decodes an HTTP/1.1 chunked body (Transfer-Encoding: chunked)
     * on the fly: chunk-size lines, chunk data, trailers. No chunk
     * is ever buffered whole — read() only pulls what the caller
     * asked for out of the current chunk.
     */
    private class ChunkedInputStream(private val input: InputStream) : InputStream() {
        private val oneByte = ByteArray(1)
        private var remainingInChunk = 0L
        private var eof = false

        override fun read(): Int {
            return if (read(oneByte, 0, 1) < 0) -1 else oneByte[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (remainingInChunk == 0L) {
                if (!nextChunk()) return -1
            }
            val toRead = minOf(len.toLong(), remainingInChunk).toInt()
            val n = input.read(b, off, toRead)
            if (n < 0) {
                eof = true
                return -1
            }
            remainingInChunk -= n
            if (remainingInChunk == 0L) {
                // Consume the CRLF that follows the chunk data.
                readLine()
            }
            return n
        }

        /** Reads the next chunk-size line; false at the terminal 0 chunk. */
        private fun nextChunk(): Boolean {
            val line = readLine() ?: return false
            val size = line.substringBefore(";").trim().toLongOrNull(16) ?: return false
            if (size == 0L) {
                // Terminal chunk: consume trailer headers up to the blank line.
                while (true) {
                    val trailer = readLine() ?: break
                    if (trailer.isEmpty()) break
                }
                eof = true
                return false
            }
            remainingInChunk = size
            return true
        }

        /** One CRLF-terminated line, without the CRLF. Null at EOF. */
        private fun readLine(): String? {
            val bytes = ByteArrayOutputStream()
            var prevCr = false
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (bytes.size() == 0) null
                    else String(bytes.toByteArray(), Charsets.UTF_8)
                }
                if (b == '\n'.code) break
                if (b == '\r'.code) {
                    prevCr = true
                    continue
                }
                if (prevCr) {
                    bytes.write('\r'.code)
                    prevCr = false
                }
                bytes.write(b)
            }
            return String(bytes.toByteArray(), Charsets.UTF_8)
        }
    }

    /** Caps reads at [remaining] bytes (a Content-Length body). */
    private class BoundedInputStream(
        private val input: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
    }
}
