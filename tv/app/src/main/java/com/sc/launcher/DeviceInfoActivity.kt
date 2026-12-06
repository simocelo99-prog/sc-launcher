package com.sc.launcher

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Device Info Center — LIVE values only, read from Android when the
 * screen opens (and on resume / refresh). LOCKED RULE: never hardcode or
 * estimate these numbers. If a value cannot be read, show "unavailable".
 *
 * - Storage: StatFs on Environment.getDataDirectory() (used / free / total).
 * - RAM: ActivityManager.MemoryInfo (availMem / totalMem; used = total - avail).
 * - Internet: ConnectivityManager active network; Wi-Fi SSID via WifiManager
 *   (Android 10+ needs location permission for the SSID — if it cannot be
 *   read, show "Connected (Wi-Fi)" with no name, never a fake name).
 * - Android version: Build.VERSION.RELEASE + API level.
 * - Device: Build.MODEL / BRAND / MANUFACTURER.
 */
class DeviceInfoActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var rows: LinearLayout

    // ---- Internet speed test (v1.4.0) — SPEED TEST HOOK ----
    // All measurement logic lives in SpeedTest.kt; this activity only
    // owns the section UI + lifecycle (start/cancel/stop-on-leave) and
    // the last result, so a test survives a rotation-free rebuild of
    // the rows (loadInfo() re-adds the section from these fields).
    // Results are real measured throughput only — never faked.
    private var speedTest: SpeedTest? = null
    private var speedRunning = false
    private var speedPhase: SpeedTest.Phase? = null
    private var speedLiveMbps = 0.0
    private var lastDownloadMbps: Double? = null
    private var lastUploadMbps: Double? = null
    private var speedError: SpeedTest.Failure? = null
    private var speedCancelled = false
    // Live refs into the section rows (rebuilt by loadInfo()): progress
    // updates edit the status value in place instead of rebuilding the
    // whole list (which would steal D-pad focus on every tick).
    private var speedStatusValue: TextView? = null
    private var speedActionRow: View? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_device_info)
        prefs = Prefs(this)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.iconShape = prefs.iconShape
        FocusHelper.iconStyle = prefs.iconStyle
        FocusHelper.performanceMode = prefs.performanceMode
        findViewById<WallpaperView>(R.id.wallpaper).apply {
            level = prefs.wallpaperLevel
            accent = prefs.accentColor
            staticOnly = prefs.performanceMode
        }
        rows = findViewById(R.id.infoRows)
        val refresh = findViewById<View>(R.id.refreshBtn)
        FocusHelper.attach(refresh, 12f)
        // Refresh stops a running test first — loadInfo() rebuilds the
        // rows, which would otherwise orphan the live progress views.
        refresh.setOnClickListener { speedTest?.cancel(); loadInfo() }
        loadInfo()
    }

    override fun onResume() {
        super.onResume()
        // PHONE REMOTE (v1.4.7): same listener pattern as
        // MainActivity/KidsPinActivity — without it, phone-remote keys
        // died here while MainActivity was paused.
        RemoteBus.listener = this
        loadInfo()
    }

    // A test must stop cleanly when the user leaves this screen — it
    // never keeps a thread (or the network) busy in the background.
    override fun onPause() {
        speedTest?.cancel()
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    // ---------------- RemoteBus (phone remote, v1.4.7) ----------------
    // OK clicks the focused row (Refresh / speed-test action); arrows
    // go through the shared synthetic-key path (RemoteBus) so they
    // behave exactly like the physical remote — the rows ScrollView
    // moves focus, with the moveFocus fallback for anything it does
    // not consume. Back/Home leave Device Info.
    override fun onRemoteKey(key: String) {
        when (key) {
            "up" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_UP)
            "down" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> RemoteBus.dispatchSyntheticKey(this, KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> window.decorView.findFocus()?.performClick()
            "back" -> onBackPressedDispatcher.onBackPressed()
            // Extended phone keys (v1.3.8, same mapping as MainActivity):
            // no-ops on this screen, routed the same way.
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "play_pause", "rewind", "fast_forward", "stop",
            "channel_up", "channel_down",
            "red", "green", "yellow", "blue",
            "menu", "guide", "info", "exit",
            "tv_input" -> {
                val code = RemoteBus.keyCodeFor(key)
                if (code != KeyEvent.KEYCODE_UNKNOWN) RemoteBus.dispatchSyntheticKey(this, code)
            }
        }
    }

    override fun onHomeRequested() {
        finish()
    }

    override fun onDestroy() {
        speedTest?.cancel()
        super.onDestroy()
    }

    private fun loadInfo() {
        rows.removeAllViews()
        // The rows below are destroyed with the list — drop the live
        // refs; addSpeedTestSection() recreates them.
        speedStatusValue = null
        speedActionRow = null
        addRow(getString(R.string.device_storage_total), storageTotal())
        addRow(getString(R.string.device_storage_used), storageUsed())
        addRow(getString(R.string.device_storage_free), storageFree())
        addRow(getString(R.string.device_ram_total), ramTotal())
        addRow(getString(R.string.device_ram_available), ramAvailable())
        addRow(getString(R.string.device_ram_used), ramUsed())
        addRow(getString(R.string.device_internet), internetStatus())
        addRow(getString(R.string.device_wifi_network), wifiSsid())
        addRow(getString(R.string.device_android_version), getString(R.string.device_android_value, Build.VERSION.RELEASE, Build.VERSION.SDK_INT))
        addRow(getString(R.string.device_model), Build.MODEL ?: getString(R.string.device_unavailable))
        addRow(getString(R.string.device_brand), Build.BRAND ?: getString(R.string.device_unavailable))
        addRow(getString(R.string.device_manufacturer), Build.MANUFACTURER ?: getString(R.string.device_unavailable))
        addSpeedTestSection()
    }

    private fun addRow(label: String, value: String) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_info_row, rows, false)
        row.findViewById<TextView>(R.id.infoLabel).text = label
        row.findViewById<TextView>(R.id.infoValue).text = value
        styleInfoRow(row)
        rows.addView(row)
    }

    /**
     * v1.4.10 (item 9): an info row is a menu surface — its card
     * background takes the bar color and its label/value flip to dark
     * on a light pick. Unset keeps the XML card_bg and its colors
     * exactly (menuSurfaceBackground returns null; the menu colors
     * return the same white / #B8C4E0 the XML uses).
     */
    private fun styleInfoRow(row: View) {
        val bar = Colors.menuSurfaceBackground(this, prefs.barColor, 24f)
        if (bar != null) row.background = bar
        row.findViewById<TextView>(R.id.infoLabel)
            ?.setTextColor(Colors.menuMutedTextColor(prefs.barColor))
        row.findViewById<TextView>(R.id.infoValue)
            ?.setTextColor(Colors.menuTextColor(prefs.barColor))
    }

    // ---- Internet speed test (v1.4.0) — SPEED TEST HOOK ----
    // Section at the bottom of the info list: a status row (idle /
    // live Mbps / last result / plain failure message), result rows for
    // the last real download/upload figures, and one focusable action
    // row — Start, then Cancel while a test runs, then Test again.
    // The action row is a normal focusable view with the Neon focus
    // frame (v1.4.10: Colors.attachMenuRow, so the bar color survives
    // focus changes), so it is reachable by D-pad, like the Refresh
    // button. Layout uses start/end only, so Arabic gets full RTL
    // mirroring via TvLocale (attachBaseContext) — no left/right.
    private fun addSpeedTestSection() {
        val statusRow = LayoutInflater.from(this).inflate(R.layout.item_info_row, rows, false)
        statusRow.findViewById<TextView>(R.id.infoLabel).text = getString(R.string.speedtest_title)
        val statusValue = statusRow.findViewById<TextView>(R.id.infoValue)
        statusValue.text = speedStatusText()
        speedStatusValue = statusValue
        styleInfoRow(statusRow)
        rows.addView(statusRow)
        lastDownloadMbps?.let { addRow(getString(R.string.speedtest_download), SpeedTest.formatMbps(it)) }
        lastUploadMbps?.let { addRow(getString(R.string.speedtest_upload), SpeedTest.formatMbps(it)) }

        val label = TextView(this).apply {
            text = speedActionText()
            // v1.4.10 (item 9): the action row is a menu surface —
            // dark text on a light pick (white when unset).
            setTextColor(Colors.menuTextColor(prefs.barColor))
            textSize = 20f
        }
        val action = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.tile_bg)
            setPadding(dp(24), dp(16), dp(24), dp(16))
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
            addView(label)
        }
        speedActionRow = action
        // Bar-colored fill when set (FocusHelper would snap it back
        // to dark navy on focus change); tile_bg when unset.
        Colors.attachMenuRow(action, prefs.barColor, 12f)
        action.setOnClickListener {
            if (speedRunning) speedTest?.cancel() else startSpeedTest()
        }
        rows.addView(action)
    }

    private fun speedActionText(): String = when {
        speedRunning -> getString(R.string.speedtest_cancel)
        lastDownloadMbps != null || speedError != null || speedCancelled ->
            getString(R.string.speedtest_test_again)
        else -> getString(R.string.speedtest_start)
    }

    // Never shows an invented number: idle / live / last real result /
    // a plain failure message — nothing else.
    private fun speedStatusText(): String = when {
        speedRunning -> when (speedPhase) {
            SpeedTest.Phase.UPLOAD -> getString(R.string.speedtest_uploading, SpeedTest.formatMbps(speedLiveMbps))
            else -> getString(R.string.speedtest_downloading, SpeedTest.formatMbps(speedLiveMbps))
        }
        lastDownloadMbps != null && lastUploadMbps == null ->
            getString(R.string.speedtest_done_no_upload, SpeedTest.formatMbps(lastDownloadMbps!!))
        lastDownloadMbps != null -> SpeedTest.formatMbps(lastDownloadMbps!!)
        speedError == SpeedTest.Failure.NO_INTERNET -> getString(R.string.speedtest_no_internet)
        speedError != null -> getString(R.string.speedtest_failed)
        speedCancelled -> getString(R.string.speedtest_cancelled)
        else -> getString(R.string.speedtest_idle)
    }

    private fun startSpeedTest() {
        if (speedRunning) return
        speedRunning = true
        speedPhase = SpeedTest.Phase.DOWNLOAD
        speedLiveMbps = 0.0
        speedError = null
        speedCancelled = false
        lastDownloadMbps = null
        lastUploadMbps = null
        loadInfo() // rebuilds the section in its running state (Cancel)
        speedActionRow?.requestFocus()
        val test = SpeedTest(this)
        speedTest = test
        test.start(object : SpeedTest.Listener {
            // Callbacks fire on the worker thread — post to the UI
            // thread, and drop them if the activity is already gone.
            override fun onProgress(phase: SpeedTest.Phase, mbpsSoFar: Double) {
                runOnUiThread {
                    if (isFinishing || isDestroyed || !speedRunning) return@runOnUiThread
                    speedPhase = phase
                    speedLiveMbps = mbpsSoFar
                    speedStatusValue?.text = speedStatusText()
                }
            }

            override fun onFinished(downloadMbps: Double, uploadMbps: Double?) {
                runOnUiThread {
                    speedRunning = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    lastDownloadMbps = downloadMbps
                    lastUploadMbps = uploadMbps
                    speedError = null
                    loadInfo()
                    speedActionRow?.requestFocus()
                }
            }

            override fun onFailed(failure: SpeedTest.Failure) {
                runOnUiThread {
                    speedRunning = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    speedError = failure
                    loadInfo()
                    speedActionRow?.requestFocus()
                }
            }

            override fun onCancelled() {
                runOnUiThread {
                    speedRunning = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    speedCancelled = true
                    loadInfo()
                    speedActionRow?.requestFocus()
                }
            }
        })
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // ---- Storage (StatFs, real data) ----
    private fun statFs(): StatFs? = try {
        StatFs(Environment.getDataDirectory().absolutePath)
    } catch (e: Exception) {
        null
    }

    private fun storageTotal(): String {
        val fs = statFs() ?: return getString(R.string.device_unavailable)
        return formatBytes(fs.blockSizeLong * fs.blockCountLong)
    }

    private fun storageFree(): String {
        val fs = statFs() ?: return getString(R.string.device_unavailable)
        return formatBytes(fs.blockSizeLong * fs.availableBlocksLong)
    }

    private fun storageUsed(): String {
        val fs = statFs() ?: return getString(R.string.device_unavailable)
        val total = fs.blockSizeLong * fs.blockCountLong
        val free = fs.blockSizeLong * fs.availableBlocksLong
        return formatBytes((total - free).coerceAtLeast(0))
    }

    // ---- RAM (ActivityManager.MemoryInfo, real data) ----
    private fun memInfo(): ActivityManager.MemoryInfo? = try {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    } catch (e: Exception) {
        null
    }

    private fun ramTotal(): String {
        val mi = memInfo() ?: return getString(R.string.device_unavailable)
        return formatBytes(mi.totalMem)
    }

    private fun ramAvailable(): String {
        val mi = memInfo() ?: return getString(R.string.device_unavailable)
        return formatBytes(mi.availMem)
    }

    private fun ramUsed(): String {
        val mi = memInfo() ?: return getString(R.string.device_unavailable)
        return formatBytes((mi.totalMem - mi.availMem).coerceAtLeast(0))
    }

    // ---- Internet (ConnectivityManager, real data) ----
    // activeNetwork / getNetworkCapabilities need API 23+; on API 21/22
    // use the deprecated activeNetworkInfo instead (same result, no crash).
    private fun internetStatus(): String {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val network = cm.activeNetwork ?: return getString(R.string.device_not_connected)
                val caps = cm.getNetworkCapabilities(network) ?: return getString(R.string.device_not_connected)
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> getString(R.string.device_connected_wifi)
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> getString(R.string.device_connected_ethernet)
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> getString(R.string.device_connected_mobile)
                    else -> getString(R.string.device_connected)
                }
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo ?: return getString(R.string.device_not_connected)
                @Suppress("DEPRECATION")
                if (!info.isConnected) return getString(R.string.device_not_connected)
                @Suppress("DEPRECATION")
                when (info.type) {
                    ConnectivityManager.TYPE_WIFI -> getString(R.string.device_connected_wifi)
                    ConnectivityManager.TYPE_ETHERNET -> getString(R.string.device_connected_ethernet)
                    ConnectivityManager.TYPE_MOBILE -> getString(R.string.device_connected_mobile)
                    else -> getString(R.string.device_connected)
                }
            }
        } catch (e: Exception) {
            getString(R.string.device_unavailable)
        }
    }

    private fun wifiSsid(): String {
        return try {
            @Suppress("DEPRECATION")
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val info = wifi.connectionInfo ?: return "—"
            val ssid = info.ssid?.trim('"') ?: return "—"
            if (ssid.isBlank() || ssid == "<unknown ssid>") "—" else ssid
        } catch (e: Exception) {
            "—"
        }
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes.toDouble() / (1024 * 1024 * 1024)
        return if (gb >= 1) "%.1f GB".format(gb) else "%d MB".format(bytes / (1024 * 1024))
    }
}
