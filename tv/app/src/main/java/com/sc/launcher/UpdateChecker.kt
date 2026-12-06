package com.sc.launcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import io.sigpipe.jbsdiff.Patch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * In-app self-update (v1.2) — checks the public GitHub releases API for a
 * newer SC Launcher release and downloads the TV APK.
 *
 * Contract (shared with the phone app and the release workflow — do not
 * change it unilaterally):
 * - GET https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest
 * - Release tag: v<versionName>; the release body carries a
 *   machine-readable `versionCode: <code>` line plus human release notes.
 * - Stable asset names per release: the TV app downloads
 *   `SC-Launcher-TV.apk` (via its browser_download_url).
 * - Newer-version rule: the versionCode from the body wins when present,
 *   otherwise the tag semver is compared with the installed versionName.
 *
 * No new dependencies: HttpURLConnection + org.json only. Every failure
 * (no network, non-200, malformed JSON, missing asset) is a quiet
 * "no update" — never a crash, never a dialog on its own; a manual check
 * shows a short toast instead.
 *
 * Delta updates (v1.3.5): when the release also carries a patch asset
 * (`SC-Launcher-TV-<from>-to-<to>.patch`) plus its metadata asset
 * (`SC-Launcher-TV-patch.json`), the updater downloads the small patch
 * instead of the whole APK, rebuilds the new APK from the installed
 * one (bsdiff via jbsdiff — pure JVM, no NDK), verifies the rebuilt
 * file's SHA-256 against the metadata, and installs it through the
 * same FileProvider flow. ANY delta failure (no patch for this
 * installed version, download error, patch error, hash mismatch)
 * falls back silently to the full-APK download — the update never
 * fails just because the delta did.
 */
object UpdateChecker {

    const val RELEASES_API_URL =
        "https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest"
    const val TV_ASSET_NAME = "SC-Launcher-TV.apk"
    const val PATCH_META_NAME = "SC-Launcher-TV-patch.json"
    const val PATCH_FILE_NAME = "SC-Launcher-TV.patch"

    // Parallel download (v1.4.1): chunked download is used when at
    // least CHUNK_MIN_BYTES remain; smaller remainders (and servers
    // without Range support) use the single-threaded path. A chunk
    // is never split below CHUNK_MIN_SPLIT_BYTES.
    private const val CHUNK_MIN_BYTES = 1024L * 1024L
    private const val CHUNK_COUNT = 4
    private const val CHUNK_MIN_SPLIT_BYTES = 256L * 1024L
    private const val CHUNK_BUFFER_BYTES = 64 * 1024
    private const val SINGLE_BUFFER_BYTES = 8192

    data class UpdateInfo(
        val versionCode: Int?,
        val versionName: String,
        val notes: String,
        val downloadUrl: String,
        // Delta update (v1.3.5): download URL of the patch for
        // installed -> latest, plus the hashes the rebuilt APK must
        // match. All three are null when no matching patch exists —
        // then the full APK is downloaded as before.
        val patchUrl: String? = null,
        val patchSha256: String? = null,
        val apkSha256: String? = null
    )

    sealed class CheckResult {
        data class UpdateAvailable(val info: UpdateInfo) : CheckResult()
        object UpToDate : CheckResult()
        object Failed : CheckResult()
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Installed (versionCode, versionName) of this app, or (0, "") on failure. */
    @Suppress("DEPRECATION")
    fun installedVersion(context: Context): Pair<Int, String> {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName, PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                info.versionCode
            }
            code to (info.versionName ?: "")
        } catch (e: Exception) {
            0 to ""
        }
    }

    /** One-shot check on a background thread; [callback] runs on the main thread. */
    fun check(context: Context, callback: (CheckResult) -> Unit) {
        Thread {
            val result = fetchLatest(context)
            mainHandler.post { callback(result) }
        }.start()
    }

    /**
     * Runs a check and either shows the update dialog or a short toast.
     * Automatic checks stay silent when there is nothing to install (or
     * when the check fails); manual checks always report the outcome.
     */
    fun checkAndPrompt(activity: AppCompatActivity, manual: Boolean) {
        check(activity) { result ->
            if (activity.isFinishing) return@check
            when (result) {
                is CheckResult.UpdateAvailable ->
                    UpdateDialog.showAvailable(activity, result.info)
                is CheckResult.UpToDate -> if (manual) {
                    Toast.makeText(
                        activity, activity.getString(R.string.updates_up_to_date),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                is CheckResult.Failed -> if (manual) {
                    Toast.makeText(
                        activity, activity.getString(R.string.updates_check_failed),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun fetchLatest(context: Context): CheckResult {
        val (installedCode, installedName) = installedVersion(context)
        val conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 15000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "SC-Launcher")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return CheckResult.Failed
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(text)
            val tag = json.optString("tag_name", "").trim()
            if (tag.isEmpty()) return CheckResult.Failed
            val versionName = tag.removePrefix("v")
            if (versionName.isEmpty()) return CheckResult.Failed
            val releaseBody = json.optString("body", "")
            // Machine-readable versionCode line (parsed below; never
            // shown — cleanReleaseNotes() strips it from the notes).
            // Anchored to the line start: the body also carries a
            // `remoteVersionCode:` line for the phone app, and an
            // unanchored search would match inside it.
            val code = Regex("""(?m)^versionCode:\s*(\d+)""").find(releaseBody)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
            val notes = cleanReleaseNotes(releaseBody)
            val assets = json.optJSONArray("assets") ?: return CheckResult.Failed
            var downloadUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") == TV_ASSET_NAME) {
                    downloadUrl = asset.optString("browser_download_url", "")
                        .takeIf { it.isNotBlank() }
                    break
                }
            }
            // A release with no TV asset has nothing to install for us.
            if (downloadUrl == null) return CheckResult.UpToDate
            // Delta patch (v1.3.5): only when the release carries a
            // patch for exactly this installed build. Any failure here
            // just means the full APK is downloaded instead.
            val patch = findDeltaPatch(json, installedCode, installedName, versionName, code)
            val newer = if (code != null) code > installedCode
            else compareSemver(versionName, installedName) > 0
            return if (newer) {
                CheckResult.UpdateAvailable(
                    UpdateInfo(
                        code, versionName, notes, downloadUrl,
                        patch?.first, patch?.second, patch?.third
                    )
                )
            } else {
                CheckResult.UpToDate
            }
        } catch (e: Exception) {
            return CheckResult.Failed
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Delta patch lookup (v1.3.5): returns (patch download URL,
     * expected patch SHA-256, expected rebuilt-APK SHA-256), or null
     * when the release carries no patch for this installed build.
     * Never throws — any failure means "use the full APK".
     */
    private fun findDeltaPatch(
        releaseJson: JSONObject,
        installedCode: Int,
        installedName: String,
        latestName: String,
        latestCode: Int?
    ): Triple<String, String, String>? {
        try {
            val assets = releaseJson.optJSONArray("assets") ?: return null
            var metaUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") == PATCH_META_NAME) {
                    metaUrl = asset.optString("browser_download_url", "")
                        .takeIf { it.isNotBlank() }
                    break
                }
            }
            if (metaUrl == null) return null
            val meta = fetchJsonObject(metaUrl) ?: return null
            // The patch only applies to the exact build it was made
            // from — a skipped version has no patch and must take the
            // full APK instead.
            if (meta.optInt("fromVersionCode", -1) != installedCode) return null
            if (meta.optString("fromVersionName", "") != installedName) return null
            if (latestCode != null) {
                if (meta.optInt("toVersionCode", -1) != latestCode) return null
            } else if (meta.optString("toVersionName", "") != latestName) {
                return null
            }
            val patchFile = meta.optString("patchFile", "")
                .takeIf { it.isNotBlank() } ?: return null
            val patchSha256 = meta.optString("patchSha256", "")
                .takeIf { it.isNotBlank() } ?: return null
            val apkSha256 = meta.optString("apkSha256", "")
                .takeIf { it.isNotBlank() } ?: return null
            var patchUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") == patchFile) {
                    patchUrl = asset.optString("browser_download_url", "")
                        .takeIf { it.isNotBlank() }
                    break
                }
            }
            if (patchUrl == null) return null
            return Triple(patchUrl, patchSha256, apkSha256)
        } catch (e: Exception) {
            return null
        }
    }

    /** Small GET returning a parsed JSONObject, or null on any failure. */
    private fun fetchJsonObject(url: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "SC-Launcher")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Lower-case hex SHA-256 of [data]. */
    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(b))
        return sb.toString()
    }

    /**
     * Rebuilds the new APK from the installed one plus the patch
     * (bsdiff via jbsdiff — pure JVM). The rebuilt file is only
     * returned when its SHA-256 matches [expectedApkSha256]; any
     * failure (wrong installed build, corrupt patch, hash mismatch)
     * returns null and the caller falls back to the full APK
     * download. Runs on a background thread; [onDone] runs on the
     * main thread. Catches Throwable on purpose: a delta failure
     * must never strand the update dialog.
     */
    fun applyDeltaPatch(
        context: Context,
        patchFile: File,
        expectedApkSha256: String,
        onDone: (File?) -> Unit
    ) {
        Thread {
            var result: File? = null
            try {
                val oldBytes = File(context.applicationInfo.sourceDir).readBytes()
                val patchBytes = patchFile.readBytes()
                val out = ByteArrayOutputStream()
                Patch.patch(oldBytes, patchBytes, out)
                val rebuilt = out.toByteArray()
                if (sha256Hex(rebuilt).equals(expectedApkSha256, ignoreCase = true)) {
                    val file = File(context.cacheDir, TV_ASSET_NAME)
                    FileOutputStream(file).use { it.write(rebuilt) }
                    result = file
                }
            } catch (t: Throwable) {
                result = null
            }
            val done = result
            mainHandler.post { onDone(done) }
        }.start()
    }

    /**
     * Safety net (v1.3.2): the "What's new" text shown in the update
     * dialog must be SHORT, clean, plain language — never raw release
     * markdown. The release workflow already writes clean notes, but
     * an old or hand-edited release body could still carry markdown,
     * so the notes are scrubbed here too before display:
     * - heading lines ("## ...", "### Changes") are dropped;
     * - backticks and bold markers are stripped;
     * - asset-list lines (anything mentioning ".apk") are dropped;
     * - commit-hash tokens (7–40 hex chars — the "86ee489" git-log
     *   hashes the old workflow wrote) are removed;
     * - the machine-readable "versionCode:" line is dropped (parsed
     *   separately, never shown), as is a "What's new:" line (the
     *   dialog already labels the notes that way);
     * - blank lines are dropped, and the result is capped at 10 lines
     *   so the dialog stays compact.
     */
    fun cleanReleaseNotes(raw: String): String {
        val hashToken = Regex("""\b[0-9a-f]{7,40}\b""")
        val extraSpace = Regex("""[ \t]{2,}""")
        return raw.lines()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("#") &&
                    !line.startsWith("versionCode:") &&
                    !line.startsWith("remoteVersionCode:") &&
                    !line.equals("what's new", ignoreCase = true) &&
                    !line.equals("what's new:", ignoreCase = true) &&
                    !line.contains(".apk", ignoreCase = true)
            }
            .map { line ->
                var s = line.replace("`", "")
                    .replace("**", "")
                    .replace("__", "")
                s = hashToken.replace(s, "")
                s = extraSpace.replace(s, " ").trim()
                s
            }
            .filter { it.isNotEmpty() && it != "-" }
            .take(10)
            .joinToString("\n")
    }

    /** Numeric dotted-version compare ("1.10.0" > "1.9.0"); non-numeric parts ignored. */
    private fun compareSemver(a: String, b: String): Int {
        val pa = a.split(".", "-").mapNotNull { it.toIntOrNull() }
        val pb = b.split(".", "-").mapNotNull { it.toIntOrNull() }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrNull(i) ?: 0
            val y = pb.getOrNull(i) ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /**
     * Downloads [url] to the app cache dir as SC-Launcher-TV.apk.
     * [onProgress] gets 0..100 (-1 while the size is unknown, reported
     * once); [onDone] gets the file, or null on failure / cancellation.
     * Callbacks run on the main thread. [isCancelled] is polled while
     * downloading; a cancelled download keeps the partial file so a
     * retry resumes instead of restarting (v1.4.1).
     */
    fun downloadApk(
        context: Context,
        url: String,
        onProgress: (Int) -> Unit,
        onDone: (File?) -> Unit,
        isCancelled: () -> Boolean = { false }
    ) {
        downloadFile(context, url, TV_ASSET_NAME, onProgress, onDone, isCancelled)
    }

    /**
     * Same download as [downloadApk] but to an arbitrary cache file
     * name — used for the delta patch file (v1.3.5).
     *
     * Download strategy (v1.4.1; same signature and callback
     * contract as the v1.2 single-threaded version):
     * - A HEAD probe (falling back to a 1-byte Range probe) learns
     *   the total size and whether the server supports Range.
     * - When Range is supported and at least ~1 MB remains, the file
     *   is downloaded in 4 parallel Range chunks (64 KB buffer each)
     *   writing to the right offsets of the same file; progress is
     *   aggregated across chunks.
     * - When a partial file for the same URL already exists in the
     *   cache dir (0 < length < total) and the server supports Range
     *   with a matching size, the download resumes from the partial
     *   length instead of restarting — the remaining bytes are
     *   chunked the same way, or fetched with a single Range request
     *   when under ~1 MB.
     * - A chunk failure, a server without Range, an unknown size, or
     *   a small file all fall back silently to the original
     *   single-threaded download (10 s connect / 30 s read timeout,
     *   User-Agent "SC-Launcher", redirects followed) — the download
     *   never fails just because chunking did.
     * - A cancelled download, a failed download, and a download whose
     *   final length does not match the advertised size all report
     *   null through [onDone] but KEEP the partial file, so the next
     *   attempt resumes. A partial file is only discarded by
     *   truncating it when a fresh (non-resume) download starts, or
     *   when its length is >= the advertised total (a stale file from
     *   another release — the same cache name is reused across
     *   releases).
     */
    fun downloadFile(
        context: Context,
        url: String,
        fileName: String,
        onProgress: (Int) -> Unit,
        onDone: (File?) -> Unit,
        isCancelled: () -> Boolean = { false }
    ) {
        Thread {
            val file = File(context.cacheDir, fileName)
            var result: File? = null
            try {
                val probe = probeDownload(url)
                val total = probe?.first ?: -1L
                val rangeSupported = probe?.second ?: false
                val existing = if (file.exists()) file.length() else 0L
                // Resume only when the partial file is strictly
                // shorter than the advertised total: length >= total
                // means a stale file from another release, which must
                // be re-downloaded from scratch.
                val startFrom =
                    if (total > 0 && rangeSupported && existing > 0 && existing < total) {
                        existing
                    } else {
                        0L
                    }
                result = if (total > 0 && rangeSupported &&
                    total - startFrom >= CHUNK_MIN_BYTES
                ) {
                    // Parallel chunks over the remaining bytes; any
                    // chunk failure falls back to a fresh
                    // single-threaded download (never a failed
                    // download). No fallback when the user cancelled:
                    // the partial file is kept and the retry resumes.
                    downloadChunked(url, file, total, startFrom, onProgress, isCancelled)
                        ?: if (isCancelled()) {
                            null
                        } else {
                            downloadSingle(url, file, 0L, total, onProgress, isCancelled)
                        }
                } else {
                    // Small remainder, no Range support, or unknown
                    // size — the original single-threaded download,
                    // resuming when possible.
                    downloadSingle(url, file, startFrom, total, onProgress, isCancelled)
                }
            } catch (e: Exception) {
                result = null
            }
            // v1.4.1: the partial file is NEVER deleted here — on
            // cancel, on failure, and on a length mismatch it stays
            // so the next attempt resumes instead of restarting.
            val done = result
            mainHandler.post { onDone(done) }
        }.start()
    }

    /**
     * Learns (total size, Range supported) for [url] without
     * downloading the file: a HEAD request first, then a 1-byte Range
     * probe (GET bytes=0-0) for servers that refuse HEAD or omit the
     * length. Returns null when neither probe answers — the caller
     * then downloads single-threaded with an unknown size, as before.
     * Never throws.
     */
    private fun probeDownload(url: String): Pair<Long, Boolean>? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SC-Launcher")
                requestMethod = "HEAD"
            }
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                val ranges = conn.getHeaderField("Accept-Ranges")
                    ?.contains("bytes", ignoreCase = true) ?: false
                if (total > 0) return total to ranges
                if (!ranges) return -1L to false
                // Range advertised but no length — the Range probe
                // below reads the total from Content-Range.
            }
        } catch (e: Exception) {
            // Fall through to the Range probe.
        } finally {
            conn?.disconnect()
        }
        var rangeConn: HttpURLConnection? = null
        try {
            rangeConn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SC-Launcher")
                setRequestProperty("Range", "bytes=0-0")
            }
            if (rangeConn.responseCode == HttpURLConnection.HTTP_PARTIAL) {
                val total = rangeConn.getHeaderField("Content-Range")
                    ?.substringAfter("/", "")
                    ?.toLongOrNull() ?: -1L
                if (total > 0) return total to true
            }
        } catch (e: Exception) {
            // No usable probe — caller falls back to single-threaded.
        } finally {
            rangeConn?.disconnect()
        }
        return null
    }

    /**
     * The original single-threaded download (v1.2), extended in
     * v1.4.1 with resume and a length check. When [resumeFrom] > 0
     * the request carries `Range: bytes=<resumeFrom>-` and expects
     * 206; a 200 means the server ignored the Range, so the file is
     * truncated and downloaded from scratch. Returns the file only
     * when the download finished (and, when the total is known, the
     * final length matches it); returns null on cancel, failure, or
     * a length mismatch — the partial file is always KEPT for the
     * next attempt. Never throws.
     */
    private fun downloadSingle(
        url: String,
        file: File,
        resumeFrom: Long,
        total: Long,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): File? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SC-Launcher")
                if (resumeFrom > 0) setRequestProperty("Range", "bytes=$resumeFrom-")
            }
            val code = conn.responseCode
            val resumed = resumeFrom > 0 && code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !resumed) return null
            if (resumed && file.length() != resumeFrom) return null
            // Total for progress / the final length check: the probe's
            // value when known, else this response's length (a 206
            // reports only the remaining bytes, so add the offset).
            val effectiveTotal = when {
                total > 0 -> total
                resumed -> {
                    val remaining =
                        conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    if (remaining > 0) resumeFrom + remaining else -1L
                }
                else -> conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            }
            var downloaded = if (resumed) resumeFrom else 0L
            var lastReported = -2
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(file, resumed).use { out ->
                    val buf = ByteArray(SINGLE_BUFFER_BYTES)
                    while (true) {
                        if (isCancelled()) return null
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val pct = if (effectiveTotal > 0) {
                            ((downloaded * 100) / effectiveTotal).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        if (pct != lastReported) {
                            lastReported = pct
                            val p = pct
                            mainHandler.post { onProgress(p) }
                        }
                    }
                }
            }
            if (isCancelled()) return null
            if (effectiveTotal > 0 && file.length() != effectiveTotal) return null
            return if (file.exists() && file.length() > 0) file else null
        } catch (e: Exception) {
            return null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Parallel chunked download (v1.4.1): splits [startFrom, total)
     * into up to 4 contiguous ranges, each fetched on its own thread
     * with a Range request (64 KB buffer) and written to the right
     * offset of [file] via a per-thread RandomAccessFile. Progress
     * is aggregated across chunks through a shared counter and
     * posted on the main thread, deduplicated and in order. Returns
     * the file only when every chunk wrote its full range and the
     * final length matches [total]; returns null on any chunk
     * failure, on cancel, or on a length mismatch — the caller falls
     * back to a fresh single-threaded download (or, when cancelled,
     * keeps the partial file for the next attempt). Never throws;
     * every stream and connection is closed and every chunk thread
     * is joined before returning.
     */
    private fun downloadChunked(
        url: String,
        file: File,
        total: Long,
        startFrom: Long,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): File? {
        // Guard against a file that changed under us: resuming into
        // a file whose length is not the resume offset would leave a
        // zero-filled hole the length check cannot see.
        if (startFrom > 0 && (!file.exists() || file.length() != startFrom)) return null
        val remaining = total - startFrom
        if (remaining <= 0) return null
        val chunkCount = minOf(
            CHUNK_COUNT,
            maxOf(1, (remaining / CHUNK_MIN_SPLIT_BYTES).toInt())
        )
        val downloaded = AtomicLong(startFrom)
        val failed = AtomicBoolean(false)
        val progressLock = Any()
        var lastReported = -2
        fun reportProgress() {
            synchronized(progressLock) {
                val pct = ((downloaded.get() * 100) / total).toInt().coerceIn(0, 100)
                if (pct != lastReported) {
                    lastReported = pct
                    val p = pct
                    mainHandler.post { onProgress(p) }
                }
            }
        }
        val chunkSize = remaining / chunkCount
        val threads = (0 until chunkCount).map { i ->
            val start = startFrom + i * chunkSize
            val end = if (i == chunkCount - 1) total - 1 else start + chunkSize - 1
            Thread {
                if (!downloadRange(
                        url, file, start, end, downloaded, failed,
                        { reportProgress() }, isCancelled
                    )
                ) {
                    failed.set(true)
                }
            }.also { it.start() }
        }
        try {
            threads.forEach { it.join() }
        } catch (e: InterruptedException) {
            // Stop the chunks, wait for them, then report failure.
            failed.set(true)
            threads.forEach { runCatching { it.join() } }
            Thread.currentThread().interrupt()
            return null
        }
        if (isCancelled() || failed.get()) return null
        if (!file.exists() || file.length() != total) return null
        return file
    }

    /**
     * One chunk of a parallel download: GET [start]-[end] with a
     * Range request, writing exactly those bytes at offset [start].
     * Adds every byte read to [downloaded] (shared progress) and
     * stops early when [failed] is set by another chunk or when
     * [isCancelled] is true. Returns true only when the full range
     * was written. Never throws; the connection and the file are
     * always closed.
     */
    private fun downloadRange(
        url: String,
        file: File,
        start: Long,
        end: Long,
        downloaded: AtomicLong,
        failed: AtomicBoolean,
        reportProgress: () -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        var conn: HttpURLConnection? = null
        var raf: RandomAccessFile? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SC-Launcher")
                setRequestProperty("Range", "bytes=$start-$end")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL) return false
            raf = RandomAccessFile(file, "rw")
            raf.seek(start)
            val expected = end - start + 1
            var written = 0L
            BufferedInputStream(conn.inputStream).use { input ->
                val buf = ByteArray(CHUNK_BUFFER_BYTES)
                while (written < expected) {
                    if (isCancelled() || failed.get()) return false
                    val toRead = minOf(buf.size.toLong(), expected - written).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n < 0) break
                    raf.write(buf, 0, n)
                    written += n
                    downloaded.addAndGet(n.toLong())
                    reportProgress()
                }
            }
            return written == expected
        } catch (e: Exception) {
            return false
        } finally {
            try {
                raf?.close()
            } catch (e: Exception) {
                // Ignore close errors — the chunk result is decided
                // by the byte count, not by the close.
            }
            conn?.disconnect()
        }
    }
}
