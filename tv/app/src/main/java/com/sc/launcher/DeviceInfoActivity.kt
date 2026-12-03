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
class DeviceInfoActivity : AppCompatActivity() {

    private lateinit var rows: LinearLayout

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_device_info)
        FocusHelper.accent = Prefs(this).accentColor
        FocusHelper.iconShape = Prefs(this).iconShape
        FocusHelper.iconStyle = Prefs(this).iconStyle
        FocusHelper.performanceMode = Prefs(this).performanceMode
        findViewById<WallpaperView>(R.id.wallpaper).apply {
            level = Prefs(this@DeviceInfoActivity).wallpaperLevel
            accent = Prefs(this@DeviceInfoActivity).accentColor
            staticOnly = Prefs(this@DeviceInfoActivity).performanceMode
        }
        rows = findViewById(R.id.infoRows)
        val refresh = findViewById<View>(R.id.refreshBtn)
        FocusHelper.attach(refresh, 12f)
        refresh.setOnClickListener { loadInfo() }
        loadInfo()
    }

    override fun onResume() {
        super.onResume()
        loadInfo()
    }

    private fun loadInfo() {
        rows.removeAllViews()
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
    }

    private fun addRow(label: String, value: String) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_info_row, rows, false)
        row.findViewById<TextView>(R.id.infoLabel).text = label
        row.findViewById<TextView>(R.id.infoValue).text = value
        rows.addView(row)
    }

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
