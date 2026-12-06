package com.sc.launcher

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Internet speed test (v1.4.0) — REAL measured throughput only, never
 * a faked or estimated figure. Used by [DeviceInfoActivity].
 *
 * How it measures (Cloudflare's public speed-test endpoints, the same
 * ones speed.cloudflare.com itself uses — a fast anycast CDN, so the
 * result reflects the TV's real connection, not a slow origin server):
 *  - Download: GET https://speed.cloudflare.com/__down?bytes=N — time
 *    the transfer of a known byte count and compute Mbps from
 *    bytes / elapsed time. First pass is 10 MB; if it finishes in
 *    under 2.5 s the link is fast and a short sample is noisy, so a
 *    second 50 MB pass runs and its (longer, steadier) sample is the
 *    result. A pass is also capped at 12 s: on a slow link the result
 *    comes from the bytes actually received in those 12 s, which is
 *    still a real measurement.
 *  - Upload: POST https://speed.cloudflare.com/__up — stream generated
 *    bytes for up to 10 s (or 25 MB) and compute Mbps from bytes
 *    actually written / elapsed time. Upload is best-effort: if it
 *    fails, the download result is still reported and the upload row
 *    says it could not be measured, rather than inventing a number.
 *
 * Threading: everything runs on one plain background thread (same
 * pattern as StorageCleanerActivity — Thread + runOnUiThread in the
 * activity). Nothing here touches the UI or blocks the main thread, so
 * app launching is never held up by a test. All [Listener] callbacks
 * fire on the worker thread — the caller must post to the UI thread.
 *
 * Cancellation: [cancel] sets a flag, disconnects the live connection
 * (which unblocks a thread stuck in read/write) and interrupts the
 * worker. The worker checks the flag on every buffer, so it stops
 * within one buffer (~64 KB) and reports [Listener.onCancelled].
 * The activity also calls [cancel] in onPause/onDestroy, so leaving
 * the screen stops the test cleanly instead of leaking a thread.
 */
class SpeedTest(context: Context) {

    /** Which direction is being measured right now (live progress). */
    enum class Phase { DOWNLOAD, UPLOAD }

    /** Why a test failed — shown plainly, with no invented number. */
    enum class Failure { NO_INTERNET, UNREACHABLE, TIMEOUT }

    interface Listener {
        /** Live throughput so far, in Mbps, while [phase] is running. */
        fun onProgress(phase: Phase, mbpsSoFar: Double)
        /** Both directions done. [uploadMbps] is null when the upload
         *  leg could not be measured (download is still real). */
        fun onFinished(downloadMbps: Double, uploadMbps: Double?)
        fun onFailed(failure: Failure)
        fun onCancelled()
    }

    private val appContext = context.applicationContext
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var currentConnection: HttpURLConnection? = null

    /** True while a test is running on the worker thread. */
    fun isRunning(): Boolean = worker?.isAlive == true

    /** Start a download + upload measurement. Ignored if one is already
     *  running on this instance. */
    fun start(listener: Listener) {
        if (isRunning()) return
        cancelled.set(false)
        worker = Thread {
            try {
                if (!hasNetwork()) {
                    listener.onFailed(Failure.NO_INTERNET)
                    return@Thread
                }
                val downloadMbps = measureDownload(listener)
                val uploadMbps = try {
                    measureUpload(listener)
                } catch (e: TestCancelled) {
                    throw e
                } catch (e: Exception) {
                    // Upload is best-effort: report the real download
                    // and leave upload unmeasured, never faked.
                    null
                }
                listener.onFinished(downloadMbps, uploadMbps)
            } catch (e: TestCancelled) {
                listener.onCancelled()
            } catch (e: TestFailed) {
                listener.onFailed(e.failure)
            } catch (e: Exception) {
                listener.onFailed(Failure.UNREACHABLE)
            } finally {
                worker = null
            }
        }.also { it.start() }
    }

    /** Stop a running test. Safe to call when nothing is running. */
    fun cancel() {
        cancelled.set(true)
        // Disconnect unblocks a thread stuck in read()/write(); the
        // worker maps the resulting SocketException to TestCancelled.
        try {
            currentConnection?.disconnect()
        } catch (e: Exception) {
            // Best effort only — the flag alone stops the loops.
        }
        worker?.interrupt()
    }

    // ---- Download ----

    private fun measureDownload(listener: Listener): Double {
        val first = downloadOnce(DOWNLOAD_BYTES_SMALL, DOWNLOAD_MAX_SECONDS, listener)
        // Fast link + short sample = noisy: take a longer second sample.
        if (first.completed && first.seconds < FAST_PASS_SECONDS) {
            return downloadOnce(DOWNLOAD_BYTES_LARGE, DOWNLOAD_MAX_SECONDS, listener).mbps
        }
        return first.mbps
    }

    private data class DownloadSample(val mbps: Double, val completed: Boolean, val seconds: Double)

    private fun downloadOnce(bytesTarget: Long, maxSeconds: Double, listener: Listener): DownloadSample {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$DOWNLOAD_URL?bytes=$bytesTarget").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                // Plain GET, no caching: a cached response would measure
                // the disk, not the network.
                useCaches = false
            }
            currentConnection = connection
            try {
                connection.connect()
            } catch (e: IOException) {
                throw mapReadError(e)
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw TestFailed(Failure.UNREACHABLE)
            }
            val buffer = ByteArray(BUFFER_SIZE)
            var bytesRead = 0L
            var startNanos = 0L // timed from the FIRST byte, not from connect
            var lastProgressNanos = 0L
            connection.inputStream.use { input ->
                while (true) {
                    throwIfCancelled()
                    val n = try {
                        input.read(buffer)
                    } catch (e: IOException) {
                        throw mapReadError(e)
                    }
                    if (n == -1) break
                    if (startNanos == 0L) {
                        startNanos = System.nanoTime()
                        lastProgressNanos = startNanos
                    }
                    bytesRead += n
                    val now = System.nanoTime()
                    val elapsedSec = (now - startNanos) / 1e9
                    if (now - lastProgressNanos >= PROGRESS_INTERVAL_NANOS && elapsedSec > 0) {
                        lastProgressNanos = now
                        listener.onProgress(Phase.DOWNLOAD, mbps(bytesRead, elapsedSec))
                    }
                    if (bytesRead >= bytesTarget) break
                    if (elapsedSec >= maxSeconds) break
                }
            }
            if (bytesRead == 0L) throw TestFailed(Failure.UNREACHABLE)
            val seconds = max((System.nanoTime() - startNanos) / 1e9, 0.001)
            return DownloadSample(
                mbps = mbps(bytesRead, seconds),
                completed = bytesRead >= bytesTarget,
                seconds = seconds
            )
        } finally {
            currentConnection = null
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                // Ignored — cleanup only.
            }
        }
    }

    // ---- Upload ----

    private fun measureUpload(listener: Listener): Double? {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(UPLOAD_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                // Chunked: no fixed length up front — we stop at the
                // time cap, so the total size is not known in advance.
                setChunkedStreamingMode(BUFFER_SIZE)
                setRequestProperty("Content-Type", "application/octet-stream")
                useCaches = false
            }
            currentConnection = connection
            try {
                connection.connect()
            } catch (e: IOException) {
                throw mapReadError(e)
            }
            // One fixed random block, reused: the server discards the
            // body, so the bytes only need to be real traffic, not new
            // random data per chunk (generating it would cost CPU).
            val chunk = ByteArray(BUFFER_SIZE).also { Random().nextBytes(it) }
            var bytesWritten = 0L
            var startNanos = 0L
            var lastProgressNanos = 0L
            var sinceFlush = 0
            connection.outputStream.use { out ->
                while (bytesWritten < UPLOAD_BYTES_MAX) {
                    throwIfCancelled()
                    try {
                        out.write(chunk)
                    } catch (e: IOException) {
                        throw mapReadError(e)
                    }
                    if (startNanos == 0L) {
                        startNanos = System.nanoTime()
                        lastProgressNanos = startNanos
                    }
                    bytesWritten += chunk.size
                    // Flush regularly so "written" stays close to bytes
                    // actually on the wire, not sitting in a buffer.
                    if (++sinceFlush >= FLUSH_EVERY_CHUNKS) {
                        try {
                            out.flush()
                        } catch (e: IOException) {
                            throw mapReadError(e)
                        }
                        sinceFlush = 0
                    }
                    val now = System.nanoTime()
                    val elapsedSec = (now - startNanos) / 1e9
                    if (now - lastProgressNanos >= PROGRESS_INTERVAL_NANOS && elapsedSec > 0) {
                        lastProgressNanos = now
                        listener.onProgress(Phase.UPLOAD, mbps(bytesWritten, elapsedSec))
                    }
                    if (elapsedSec >= UPLOAD_MAX_SECONDS) break
                }
                try {
                    out.flush()
                } catch (e: IOException) {
                    throw mapReadError(e)
                }
            }
            if (bytesWritten == 0L) return null
            val seconds = max((System.nanoTime() - startNanos) / 1e9, 0.001)
            // Read the server's reply (best effort — the measurement is
            // already done; a missing reply does not invalidate it).
            try {
                connection.responseCode
            } catch (e: Exception) {
                // Ignored.
            }
            return mbps(bytesWritten, seconds)
        } finally {
            currentConnection = null
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                // Ignored — cleanup only.
            }
        }
    }

    // ---- Helpers ----

    private fun hasNetwork(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo ?: return false
                @Suppress("DEPRECATION")
                info.isConnected
            }
        } catch (e: Exception) {
            // If the check itself fails, let the real request decide
            // instead of reporting "no internet" on a guess.
            true
        }
    }

    private fun throwIfCancelled() {
        if (cancelled.get()) throw TestCancelled()
    }

    /** Map a network error to the failure the UI shows. A disconnect
     *  caused by [cancel] always wins over the socket error it causes. */
    private fun mapReadError(e: IOException): Exception {
        if (cancelled.get()) return TestCancelled()
        return when (e) {
            is SocketTimeoutException -> TestFailed(Failure.TIMEOUT)
            is InterruptedIOException -> TestFailed(Failure.TIMEOUT)
            is UnknownHostException, is ConnectException -> TestFailed(Failure.UNREACHABLE)
            else -> TestFailed(Failure.UNREACHABLE)
        }
    }

    private fun mbps(bytes: Long, seconds: Double): Double =
        bytes * 8.0 / seconds / 1_000_000.0

    private class TestCancelled : Exception()
    private class TestFailed(val failure: Failure) : Exception()

    companion object {
        private const val DOWNLOAD_URL = "https://speed.cloudflare.com/__down"
        private const val UPLOAD_URL = "https://speed.cloudflare.com/__up"

        private const val DOWNLOAD_BYTES_SMALL = 10_000_000L // 10 MB first pass
        private const val DOWNLOAD_BYTES_LARGE = 50_000_000L // 50 MB fast-link pass
        private const val DOWNLOAD_MAX_SECONDS = 12.0
        private const val FAST_PASS_SECONDS = 2.5 // under this, re-sample bigger
        private const val UPLOAD_BYTES_MAX = 25_000_000L // 25 MB cap
        private const val UPLOAD_MAX_SECONDS = 10.0

        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val BUFFER_SIZE = 64 * 1024 // 64 KB per read/write
        private const val FLUSH_EVERY_CHUNKS = 16 // flush ~every 1 MB up
        private const val PROGRESS_INTERVAL_NANOS = 250_000_000L // 250 ms

        /** "23.4 Mbps" — one decimal, US digits (same style as the
         *  "%.1f GB" storage figures in DeviceInfoActivity). */
        fun formatMbps(mbps: Double): String =
            String.format(Locale.US, "%.1f Mbps", mbps)
    }
}
