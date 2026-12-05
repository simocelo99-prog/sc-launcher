package com.sc.launcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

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
 */
object UpdateChecker {

    const val RELEASES_API_URL =
        "https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest"
    const val TV_ASSET_NAME = "SC-Launcher-TV.apk"

    data class UpdateInfo(
        val versionCode: Int?,
        val versionName: String,
        val notes: String,
        val downloadUrl: String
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
            val code = Regex("""versionCode:\s*(\d+)""").find(releaseBody)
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
            val newer = if (code != null) code > installedCode
            else compareSemver(versionName, installedName) > 0
            return if (newer) {
                CheckResult.UpdateAvailable(UpdateInfo(code, versionName, notes, downloadUrl))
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
     * downloading; a cancelled download deletes the partial file.
     */
    fun downloadApk(
        context: Context,
        url: String,
        onProgress: (Int) -> Unit,
        onDone: (File?) -> Unit,
        isCancelled: () -> Boolean = { false }
    ) {
        Thread {
            val file = File(context.cacheDir, TV_ASSET_NAME)
            var result: File? = null
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "SC-Launcher")
                }
                try {
                    if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                        val total = conn.contentLength
                        var downloaded = 0L
                        var lastReported = -2
                        BufferedInputStream(conn.inputStream).use { input ->
                            FileOutputStream(file).use { out ->
                                val buf = ByteArray(8192)
                                while (true) {
                                    if (isCancelled()) break
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    downloaded += n
                                    val pct = if (total > 0) {
                                        ((downloaded * 100) / total).toInt().coerceIn(0, 100)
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
                        if (!isCancelled() && file.exists() && file.length() > 0) {
                            result = file
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                result = null
            }
            if (result == null && file.exists()) file.delete()
            val done = result
            mainHandler.post { onDone(done) }
        }.start()
    }
}
