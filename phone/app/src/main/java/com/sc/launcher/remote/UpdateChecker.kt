package com.sc.launcher.remote

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern

/**
 * What the latest GitHub release says about the phone app.
 * [versionCode] comes from a `versionCode: <code>` line in the release
 * body when the release carries one; [versionName] is the release tag
 * without its leading "v"; [notes] is the release body with the
 * versionCode line removed; [downloadUrl] is the browser download URL
 * of the `SC-Launcher-Remote.apk` asset, or null when the release has
 * no such asset (then there is nothing to install).
 */
data class ReleaseInfo(
    val versionCode: Int?,
    val versionName: String,
    val notes: String,
    val downloadUrl: String?
)

/**
 * In-app self-update check (v1.2.0): reads the latest public release of
 * the SC Launcher repo from the GitHub API and decides whether it is
 * newer than the installed build.
 *
 * Fixed contract (shared with the TV app and the release workflow):
 *  - Source: GET https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest
 *    (public repo, no auth).
 *  - Release tag format: `v<versionName>` (e.g. `v1.2.0`).
 *  - Release body contains a machine-readable line `versionCode: <code>`
 *    plus human release notes.
 *  - The phone app downloads the asset named `SC-Launcher-Remote.apk`
 *    (the TV app downloads `SC-Launcher-TV.apk`).
 *  - Newer-version rule: the `versionCode` from the release body wins
 *    when present; otherwise the tag semver is compared with the
 *    installed versionName.
 *
 * Plain HttpURLConnection + org.json only — no new dependencies, same
 * as the rest of the app. Every failure (no network, non-200, malformed
 * JSON) returns null instead of throwing, so the caller can show a
 * short toast and the app never crashes on a failed check.
 * Must run off the UI thread.
 */
object UpdateChecker {

    const val RELEASES_API_URL =
        "https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest"
    const val REMOTE_ASSET_NAME = "SC-Launcher-Remote.apk"

    private const val TIMEOUT_MS = 10000
    private const val PREFS_NAME = "sc_launcher_update"
    private const val KEY_AUTO_CHECK = "auto_check"

    /** One line in the release body, e.g. `versionCode: 3`. */
    private val VERSION_CODE_PATTERN =
        Pattern.compile("(?m)^\\s*versionCode:\\s*(\\d+)\\s*$")

    /** Fetch the latest release, or null on any failure. Never throws. */
    fun fetchLatest(): ReleaseInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(RELEASES_API_URL).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "SC-Launcher-Remote")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            parseRelease(JSONObject(text))
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Parse one releases/latest response. Null when the tag is missing. */
    private fun parseRelease(o: JSONObject): ReleaseInfo? {
        val tag = o.optString("tag_name", "").trim()
        if (tag.isEmpty()) return null
        val versionName = tag.removePrefix("v")
        if (versionName.isEmpty()) return null

        val body = o.optString("body", "")
        val codeMatcher = VERSION_CODE_PATTERN.matcher(body)
        val versionCode =
            if (codeMatcher.find()) codeMatcher.group(1)?.toIntOrNull() else null
        // The release notes shown to the user are the body without the
        // machine-readable versionCode line.
        val notes = VERSION_CODE_PATTERN.matcher(body).replaceAll("").trim()
            .replace(Regex("\n{3,}"), "\n\n")

        var downloadUrl: String? = null
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") == REMOTE_ASSET_NAME) {
                    downloadUrl =
                        asset.optString("browser_download_url", "").ifBlank { null }
                    break
                }
            }
        }
        return ReleaseInfo(versionCode, versionName, notes, downloadUrl)
    }

    /**
     * Is [info] newer than the installed build? The release body's
     * versionCode wins when present; otherwise the tag semver is
     * compared with the installed versionName.
     */
    fun isNewer(info: ReleaseInfo, currentCode: Int, currentName: String): Boolean {
        val code = info.versionCode
        if (code != null) return code > currentCode
        return compareSemver(info.versionName, currentName) > 0
    }

    /** Compare two "x.y.z" versions: > 0 when [a] is newer than [b]. */
    fun compareSemver(a: String, b: String): Int {
        val pa = a.trim().split(".")
        val pb = b.trim().split(".")
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    // ------------------------------------------------------- installed version

    /** The installed versionCode (from the package, never hardcoded). */
    @Suppress("DEPRECATION")
    fun currentVersionCode(context: Context): Int {
        val info = context.packageManager
            .getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            info.versionCode
        }
    }

    /** The installed versionName (from the package, never hardcoded). */
    @Suppress("DEPRECATION")
    fun currentVersionName(context: Context): String {
        return try {
            context.packageManager
                .getPackageInfo(context.packageName, 0)
                .versionName ?: ""
        } catch (e: PackageManager.NameNotFoundException) {
            ""
        }
    }

    // ------------------------------------------------------- auto-check toggle

    /**
     * Automatic update check on launch — plain private prefs (not a
     * secret, so not in the encrypted TokenStore), same pattern as the
     * AppLocale language choice. Default ON.
     */
    fun isAutoCheckEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CHECK, enabled).apply()
    }
}
