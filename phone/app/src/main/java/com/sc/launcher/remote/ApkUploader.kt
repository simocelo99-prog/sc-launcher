package com.sc.launcher.remote

import android.content.ContentResolver
import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * POST /api/install-apk (v1.4.8): send one plain .apk from the phone
 * to the TV over the same LAN / pairing-token transport as everything
 * else (TvDevice.baseUrl, X-SC-Token header — same token as TvClient).
 *
 *  - Chunked streaming (setChunkedStreamingMode, 64 KB buffer): the
 *    APK is read from the picker URI and written to the socket as it
 *    is read, so it is never held whole in memory. The TV enforces
 *    the 500 MB cap while streaming and validates the file as a real
 *    APK before firing the system installer.
 *  - HONEST LIMIT: stock Android never installs silently — after a
 *    successful upload the TV opens the system installer and the
 *    user confirms Install once on the TV. "Install unknown apps"
 *    must also be granted once for SC Launcher on the TV; when it
 *    is off the TV answers install_blocked instead of firing.
 *  - A TV older than 1.4.8 has no such endpoint (HTTP 404) — that
 *    maps to TV_TOO_OLD so the UI can say "update the TV first"
 *    instead of a generic failure.
 *  - Single plain .apk only: split APKs / XAPK are NOT supported.
 *    The fragment rejects non-.apk picks before this ever runs; the
 *    TV does the real validation (getPackageArchiveInfo).
 *
 * Must run off the UI thread. [onProgress] is called from the upload
 * thread with (sentBytes, totalBytes, bytesPerSec); totalBytes is -1
 * when the picker does not report a size.
 */
object ApkUploader {

    const val APK_MIME = "application/vnd.android.package-archive"

    private const val BUFFER_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000

    /**
     * A stalled socket read aborts after 10 minutes — a 500 MB APK
     * on a slow LAN can legitimately take minutes to upload, so the
     * timeout is long but not infinite.
     */
    private const val READ_TIMEOUT_MS = 600_000

    sealed class Result {
        /** TV accepted the file and fired the system installer. */
        data class Success(val packageName: String, val label: String) : Result()
        data class Failure(val kind: Kind, val detail: String = "") : Result()
    }

    enum class Kind {
        NOT_CONNECTED,
        BAD_FILE,
        TOO_LARGE,
        TV_TOO_OLD,
        INSTALL_BLOCKED,
        UNAUTHORIZED,
        NETWORK,
        TV_ERROR
    }

    fun upload(
        device: TvDevice?,
        token: String?,
        resolver: ContentResolver,
        uri: Uri,
        fileName: String,
        totalBytes: Long,
        onProgress: (sent: Long, total: Long, bytesPerSec: Long) -> Unit
    ): Result {
        if (device == null || token == null) return Result.Failure(Kind.NOT_CONNECTED)
        var connection: HttpURLConnection? = null
        return try {
            val url = URL("${device.baseUrl}/api/install-apk")
            connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            // Chunked streaming: the body is written as it is read,
            // so a large APK never sits in memory.
            connection.setChunkedStreamingMode(BUFFER_BYTES)
            connection.setRequestProperty("Content-Type", APK_MIME)
            connection.setRequestProperty("X-SC-Token", token)
            connection.setRequestProperty(
                "X-File-Name", URLEncoder.encode(fileName, "UTF-8")
            )
            val input = resolver.openInputStream(uri)
                ?: return Result.Failure(Kind.BAD_FILE)
            val startedAt = System.currentTimeMillis()
            var sent = 0L
            input.use { inputStream ->
                connection.outputStream.use { out ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val n = inputStream.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        sent += n
                        val elapsedSec = (System.currentTimeMillis() - startedAt) / 1000.0
                        val speed = if (elapsedSec > 0) (sent / elapsedSec).toLong() else 0L
                        onProgress(sent, totalBytes, speed)
                    }
                    out.flush()
                }
            }
            val code = connection.responseCode
            val bodyText = try {
                val stream =
                    if (code in 200..299) connection.inputStream else connection.errorStream
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            } catch (e: Exception) {
                ""
            }
            when (code) {
                HttpURLConnection.HTTP_NOT_FOUND -> Result.Failure(Kind.TV_TOO_OLD)
                HttpURLConnection.HTTP_UNAUTHORIZED -> Result.Failure(Kind.UNAUTHORIZED)
                else -> {
                    val json = try {
                        JSONObject(bodyText)
                    } catch (e: Exception) {
                        null
                    }
                    if (json != null && json.optBoolean("ok", false)) {
                        Result.Success(
                            json.optString("package", ""),
                            json.optString("label", "")
                        )
                    } else {
                        when (json?.optString("error", "")) {
                            "bad_file" -> Result.Failure(Kind.BAD_FILE)
                            "too_large" -> Result.Failure(Kind.TOO_LARGE)
                            "install_blocked" -> Result.Failure(Kind.INSTALL_BLOCKED)
                            else -> Result.Failure(Kind.TV_ERROR, bodyText)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            Result.Failure(Kind.NETWORK, e.message ?: "")
        } catch (e: Exception) {
            Result.Failure(Kind.NETWORK, e.message ?: "")
        } finally {
            connection?.disconnect()
        }
    }
}
