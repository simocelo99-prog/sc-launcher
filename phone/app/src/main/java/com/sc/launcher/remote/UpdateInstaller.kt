package com.sc.launcher.remote

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Download + install for in-app self-updates (v1.2.0).
 *
 * Download: plain HttpURLConnection, streamed to a file in the app's
 * cache dir so a slow connection never holds the whole APK in memory.
 * A partial file (cancel / failure) is deleted, never left behind.
 *
 * Install: the APK is handed to the system installer through a
 * FileProvider URI (`ACTION_VIEW`,
 * `application/vnd.android.package-archive`). HONEST LIMIT, shown
 * plainly in the update dialog: on stock Android the app CANNOT
 * install silently — the system installer always asks the user to
 * confirm Install once, and "Install unknown apps" must be granted
 * once (see [canInstallUnknownApps] /
 * [unknownSourcesSettingsIntent]). No root, no silent install.
 *
 * Must run off the UI thread (download). [installApk] only fires the
 * intent; the system installer does the rest.
 */
object UpdateInstaller {

    /** File name of the downloaded update inside the cache dir. */
    const val APK_FILE_NAME = "SC-Launcher-Remote.apk"

    private const val TIMEOUT_MS = 15000

    /**
     * Download [url] to the app cache dir.
     * [onProgress] is called with 0..100 only when the server reports a
     * content length; [isCancelled] is checked while reading so the
     * dialog's Cancel button stops the download promptly.
     * Returns the downloaded file, or null on failure / cancel.
     * Never throws.
     */
    fun downloadApk(
        context: Context,
        url: String,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): File? {
        val dir = context.externalCacheDir ?: context.cacheDir
        val outFile = File(dir, APK_FILE_NAME)
        var conn: HttpURLConnection? = null
        var ok = false
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "SC-Launcher-Remote")
            conn.connect()
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val total = conn.contentLengthLong // -1 when the server hides it
            var downloaded = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        if (isCancelled()) return null
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val percent =
                                ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
            if (isCancelled()) return null
            ok = true
            return outFile
        } catch (e: Exception) {
            return null
        } finally {
            conn?.disconnect()
            // Failure / cancel: never leave a partial APK behind.
            if (!ok) outFile.delete()
        }
    }

    /**
     * May this app install APKs? On Android 8+ this is the per-app
     * "Install unknown apps" switch; below Android 8 there is no
     * per-app switch, so installing is allowed (the system may still
     * ask once about unknown sources globally).
     */
    fun canInstallUnknownApps(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    /** Intent for the one-time "Install unknown apps" system screen. */
    fun unknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:" + context.packageName)
        }
    }

    /**
     * Hand [apkFile] to the system installer. The installer shows its
     * own Install confirmation — the user taps Install once and the
     * update installs over this app (same signing key).
     */
    fun installApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        context.startActivity(intent)
    }
}
