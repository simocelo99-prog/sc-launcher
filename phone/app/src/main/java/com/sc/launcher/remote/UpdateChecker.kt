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
 * [versionCode] comes from a `remoteVersionCode: <code>` line in the
 * release body (v1.3.5) — the phone's OWN versionCode, not the TV's.
 * It is null when the release carries no such line, and then there is
 * NO update to offer (the TV's `versionCode:` line and the tag
 * versionName must never be used as the phone's version — that is
 * what made the phone offer the same update on every launch).
 * [tvVersionCode] (v1.4.3) comes from the TV's `versionCode:` line in
 * the same body — the TV's OWN versionCode, used ONLY to decide
 * whether the TV has an update waiting (never as the phone's
 * version). It is null when the release carries no such line.
 * [versionName] is the release tag without its leading "v"; [notes]
 * is the release body with both machine-readable lines removed;
 * [downloadUrl] is the browser download URL of the
 * `SC-Launcher-Remote.apk` asset, or null when the release has no
 * such asset (then there is nothing to install).
 */
data class ReleaseInfo(
    val versionCode: Int?,
    val versionName: String,
    val notes: String,
    val downloadUrl: String?,
    val tvVersionCode: Int? = null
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
 *  - Release body contains a machine-readable line
 *    `remoteVersionCode: <code>` (the phone's own versionCode) plus
 *    human release notes. The TV's `versionCode:` line is NOT the
 *    phone's version and is never used here as the phone's version
 *    (v1.4.3: it IS read, as [ReleaseInfo.tvVersionCode], only to
 *    decide whether the TV has an update waiting).
 *  - The phone app downloads the asset named `SC-Launcher-Remote.apk`
 *    (the TV app downloads `SC-Launcher-TV.apk`).
 *  - Newer-version rule: the `remoteVersionCode` from the release
 *    body wins; when the release carries no such line there is no
 *    update to offer — never fall back to the TV's versionCode or
 *    the tag semver (the tag is the TV's versionName).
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
    // Update notification (v1.2.2): the remote versionCode we already
    // posted a notification for — one notification per available
    // version, never spam. -1 means "nothing notified yet".
    private const val KEY_LAST_NOTIFIED_CODE = "last_notified_version_code"
    // TV version tracking (v1.4.3): the TV's installed versionCode as
    // last seen in a successful /api/ping (TV v1.4.3 returns the real
    // versionCode there; older TV builds have no such field). -1 means
    // "unknown — never notify for a TV update, that would be a guess".
    private const val KEY_LAST_KNOWN_TV_CODE = "last_known_tv_version_code"
    // TV update notification (v1.4.3): the TV versionCode we already
    // posted a notification for — one notification per TV version,
    // mirroring the phone marker above. -1 means "nothing notified yet".
    private const val KEY_LAST_NOTIFIED_TV_CODE = "last_notified_tv_version_code"
    // POST_NOTIFICATIONS (Android 13+) was asked once already, so the
    // request is never looped.
    private const val KEY_NOTIFICATION_PERMISSION_ASKED =
        "notification_permission_asked"
    // Notification-permission re-ask (v1.4.3): the newest version code
    // (max of the phone / TV codes involved) for which the permission
    // prompt was already shown. The prompt is shown again only when a
    // strictly newer version is waiting — once per version, no nagging.
    // -1 means "never re-asked for any version".
    private const val KEY_NOTIFICATION_PERMISSION_ASKED_FOR_CODE =
        "notification_permission_asked_for_code"

    /** One line in the release body, e.g. `remoteVersionCode: 4`. */
    private val REMOTE_VERSION_CODE_PATTERN =
        Pattern.compile("(?m)^\\s*remoteVersionCode:\\s*(\\d+)\\s*$")

    /** The TV's line — stripped from the shown notes, never used as
     *  the phone's version (v1.3.5: using it is what looped the
     *  update dialog on every launch). */
    private val TV_VERSION_CODE_PATTERN =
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
        // v1.3.5: the phone's OWN code comes from `remoteVersionCode:`.
        // When the release has no such line there is no update to
        // offer (versionCode stays null) — the TV's `versionCode:`
        // line is never read as the phone's version.
        val codeMatcher = REMOTE_VERSION_CODE_PATTERN.matcher(body)
        val versionCode =
            if (codeMatcher.find()) codeMatcher.group(1)?.toIntOrNull() else null
        // v1.4.3: the TV's OWN code comes from its `versionCode:` line.
        // It is read for real now (previously it was only stripped from
        // the notes) — but it is NEVER used as the phone's version; it
        // only decides whether the TV has an update waiting.
        val tvCodeMatcher = TV_VERSION_CODE_PATTERN.matcher(body)
        val tvVersionCode =
            if (tvCodeMatcher.find()) tvCodeMatcher.group(1)?.toIntOrNull() else null
        // The release notes shown to the user are the body without
        // both machine-readable lines.
        val notes = REMOTE_VERSION_CODE_PATTERN.matcher(
            TV_VERSION_CODE_PATTERN.matcher(body).replaceAll("")
        ).replaceAll("").trim()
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
        return ReleaseInfo(versionCode, versionName, notes, downloadUrl, tvVersionCode)
    }

    /**
     * Is [info] newer than the installed build? Only the release
     * body's `remoteVersionCode` decides. When it is absent there is
     * NO update — never fall back to the tag semver (the tag is the
     * TV's versionName, so 1.3.5 would always look "newer" than the
     * phone's 1.2.x and loop the update dialog forever).
     */
    fun isNewer(info: ReleaseInfo, currentCode: Int, currentName: String): Boolean {
        val code = info.versionCode ?: return false
        return code > currentCode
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

    // ------------------------------------------- update-notification state
    // (v1.2.2) — same plain prefs file, same pattern as the toggle above.

    /** The remote versionCode already notified about, or -1. */
    fun getLastNotifiedVersionCode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_NOTIFIED_CODE, -1)

    fun setLastNotifiedVersionCode(context: Context, code: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_NOTIFIED_CODE, code).apply()
    }

    /**
     * Clear the notified marker once the installed build has caught up
     * (user updated, via the notification or the in-app dialog), so a
     * future release notifies again. Called on app launch and by the
     * background worker when the check finds nothing newer.
     */
    fun clearNotifiedVersionIfInstalled(context: Context) {
        val notified = getLastNotifiedVersionCode(context)
        if (notified != -1 && currentVersionCode(context) >= notified) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_LAST_NOTIFIED_CODE).apply()
        }
    }

    /** Was the POST_NOTIFICATIONS runtime permission already asked once? */
    fun isNotificationPermissionAsked(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false)

    fun setNotificationPermissionAsked(context: Context, asked: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, asked).apply()
    }

    // -------------------------------------------------- TV version tracking
    // (v1.4.3) — the TV's installed versionCode, learned from a
    // successful /api/ping. Without it the phone cannot tell whether
    // a TV release is newer than the installed TV build, so a TV
    // update never notifies while the version is unknown.

    /** The TV's installed versionCode as last seen, or -1 = unknown. */
    fun getLastKnownTvVersionCode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_KNOWN_TV_CODE, -1)

    fun setLastKnownTvVersionCode(context: Context, code: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_KNOWN_TV_CODE, code).apply()
    }

    /** The TV versionCode already notified about, or -1. */
    fun getLastNotifiedTvVersionCode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_NOTIFIED_TV_CODE, -1)

    fun setLastNotifiedTvVersionCode(context: Context, code: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_NOTIFIED_TV_CODE, code).apply()
    }

    /**
     * Record the TV's installed versionCode from a successful ping
     * response. TV v1.4.3 returns the REAL versionCode in the ping
     * JSON; older TV builds have no such field, and then the stored
     * value is left unchanged (never overwritten with "unknown").
     * A missing or non-positive value is ignored for the same reason.
     */
    fun recordTvVersion(context: Context, pingJson: JSONObject) {
        val code = pingJson.optInt("versionCode", -1)
        if (code > 0) setLastKnownTvVersionCode(context, code)
    }

    /**
     * Clear the TV notified marker once the TV has caught up (its
     * known installed code reached the notified one), so a future TV
     * release notifies again. Mirrors
     * [clearNotifiedVersionIfInstalled] for the phone side.
     */
    fun clearNotifiedTvVersionIfCaughtUp(context: Context) {
        val notified = getLastNotifiedTvVersionCode(context)
        if (notified != -1 && getLastKnownTvVersionCode(context) >= notified) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_LAST_NOTIFIED_TV_CODE).apply()
        }
    }

    // --------------------------------------- notification-permission re-ask
    // (v1.4.3) — the newest version code for which the permission
    // prompt was already shown. The prompt is shown again only for a
    // strictly newer version, so it never nags for the same release.

    /** Newest version code the permission prompt was shown for, or -1. */
    fun getNotificationPermissionAskedForCode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_NOTIFICATION_PERMISSION_ASKED_FOR_CODE, -1)

    fun setNotificationPermissionAskedForCode(context: Context, code: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_NOTIFICATION_PERMISSION_ASKED_FOR_CODE, code).apply()
    }
}
