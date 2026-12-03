package com.sc.launcher.remote

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.Fragment

/**
 * Single-activity host for the phone companion.
 * Owns the TV connection (device + token), the discovery listener and the
 * connection status bar; the seven tabs are fragments.
 *
 * Connection flow:
 *  1. On start, re-connect to the last TV (if any) and start UDP discovery.
 *  2. If no stored token exists for a TV, show the 4-digit pairing dialog
 *     (code shown on the TV under Settings > Phone) and POST /api/pair.
 *  3. Every request carries X-SC-Token; a 401 clears the token and re-prompts.
 */
class MainActivity : AppCompatActivity() {

    var currentDevice: TvDevice? = null
        private set
    var token: String? = null
        private set

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var connectButton: Button
    private lateinit var retryButton: Button
    private lateinit var tabRemote: Button
    private lateinit var tabApps: Button
    private lateinit var tabWallpaper: Button
    private lateinit var tabDevice: Button
    private lateinit var tabStyle: Button
    private lateinit var tabModes: Button
    private lateinit var tabBackup: Button

    private val discovered = linkedMapOf<String, TvDevice>()
    private var currentTab = TAB_REMOTE

    companion object {
        const val TAB_REMOTE = 0
        const val TAB_APPS = 1
        const val TAB_WALLPAPER = 2
        const val TAB_DEVICE = 3
        const val TAB_STYLE = 4
        const val TAB_MODES = 5
        const val TAB_BACKUP = 6
    }

    override fun attachBaseContext(newBase: Context) {
        // Per-app language (System / العربية / English): wrap the base
        // context so every string, dialog and fragment in this activity
        // uses the chosen language, with RTL layout direction for Arabic.
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.status_text)
        statusDot = findViewById(R.id.status_dot)
        connectButton = findViewById(R.id.connect_button)
        retryButton = findViewById(R.id.retry_button)
        tabRemote = findViewById(R.id.tab_remote)
        tabApps = findViewById(R.id.tab_apps)
        tabWallpaper = findViewById(R.id.tab_wallpaper)
        tabDevice = findViewById(R.id.tab_device)
        tabStyle = findViewById(R.id.tab_style)
        tabModes = findViewById(R.id.tab_modes)
        tabBackup = findViewById(R.id.tab_backup)

        connectButton.setOnClickListener { showTvPicker() }
        retryButton.setOnClickListener { retryConnection() }
        findViewById<Button>(R.id.about_button).setOnClickListener { showAboutDialog() }
        findViewById<Button>(R.id.language_button).setOnClickListener { showLanguageDialog() }
        tabRemote.setOnClickListener { showTab(TAB_REMOTE) }
        tabApps.setOnClickListener { showTab(TAB_APPS) }
        tabWallpaper.setOnClickListener { showTab(TAB_WALLPAPER) }
        tabDevice.setOnClickListener { showTab(TAB_DEVICE) }
        tabStyle.setOnClickListener { showTab(TAB_STYLE) }
        tabModes.setOnClickListener { showTab(TAB_MODES) }
        tabBackup.setOnClickListener { showTab(TAB_BACKUP) }

        showTab(TAB_REMOTE)
        setStatusDisconnected(getString(R.string.status_not_connected))

        // Versioned phone-side storage: stamp/migrate the store (no-op
        // once it is already at the current version) before reading it.
        TokenStore.migrateIfNeeded(this)

        // Re-connect to the last TV, if we ever connected to one.
        TokenStore.getLastHost(this)?.let { host ->
            val name = TokenStore.getLastName(this) ?: "SC Launcher"
            connectTo(TvDevice(host, name), auto = true)
        }

        // Listen for the TV's UDP broadcasts; a new broadcast (e.g. after the
        // TV's IP changed) re-discovers it automatically.
        Discovery.start { device ->
            runOnUiThread {
                val isNew = discovered.put(device.host, device) == null
                if (currentDevice == null && isNew) {
                    Toast.makeText(
                        this,
                        getString(R.string.tv_found, device.displayName),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                if (currentDevice == null) {
                    connectTo(device, auto = true)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Discovery.stop()
    }

    // ------------------------------------------------------------------ tabs

    private fun showTab(tab: Int) {
        currentTab = tab
        tabRemote.isSelected = tab == TAB_REMOTE
        tabApps.isSelected = tab == TAB_APPS
        tabWallpaper.isSelected = tab == TAB_WALLPAPER
        tabDevice.isSelected = tab == TAB_DEVICE
        tabStyle.isSelected = tab == TAB_STYLE
        tabModes.isSelected = tab == TAB_MODES
        tabBackup.isSelected = tab == TAB_BACKUP
        val fragment: Fragment = when (tab) {
            TAB_APPS -> AppsFragment()
            TAB_WALLPAPER -> WallpaperFragment()
            TAB_DEVICE -> DeviceFragment()
            TAB_STYLE -> PersonalizationFragment()
            TAB_MODES -> ModesFragment()
            TAB_BACKUP -> BackupFragment()
            else -> RemoteFragment()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, fragment)
            .commit()
    }

    // ------------------------------------------------------------- connection

    /** A client for the current TV, or null when not connected. */
    fun makeClient(): TvClient? {
        val device = currentDevice ?: return null
        return TvClient(device, token)
    }

    fun isConnected(): Boolean = currentDevice != null && token != null

    fun showToast(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    fun setStatusConnected() {
        runOnUiThread {
            val device = currentDevice
            statusText.text = if (device != null) {
                getString(R.string.status_connected, device.displayName)
            } else {
                getString(R.string.status_connected_generic)
            }
            statusDot.setBackgroundResource(R.drawable.dot_green)
            retryButton.visibility = View.GONE
            connectButton.text = getString(R.string.switch_tv)
        }
    }

    fun setStatusConnecting() {
        runOnUiThread {
            statusText.text = getString(R.string.status_connecting)
            statusDot.setBackgroundResource(R.drawable.dot_grey)
            retryButton.visibility = View.GONE
        }
    }

    fun setStatusDisconnected(message: String) {
        runOnUiThread {
            statusText.text = message
            statusDot.setBackgroundResource(R.drawable.dot_red)
            retryButton.visibility = View.VISIBLE
        }
    }

    /** Connect to a TV: ping it; pair first if we have no stored token. */
    fun connectTo(device: TvDevice, auto: Boolean = false) {
        val storedToken = TokenStore.getToken(this, device.host)
        if (storedToken == null) {
            currentDevice = device
            TokenStore.putLastTv(this, device)
            setStatusDisconnected(getString(R.string.status_needs_pairing, device.displayName))
            if (!auto) showPairDialog(device)
            return
        }
        currentDevice = device
        token = storedToken
        TokenStore.putLastTv(this, device)
        setStatusConnecting()
        Thread {
            try {
                TvClient(device, storedToken).ping()
                runOnUiThread { setStatusConnected() }
            } catch (e: Exception) {
                token = null
                currentDevice = device
                runOnUiThread {
                    setStatusDisconnected(getString(R.string.status_unreachable, device.host))
                }
            }
        }.start()
    }

    private fun retryConnection() {
        val device = currentDevice
        if (device != null) {
            // Re-scan: the TV may have a new IP since we last saw it.
            val found = discovered[device.host]
            connectTo(found ?: device)
        } else {
            showTvPicker()
        }
    }

    /** Send one remote key to the TV (background thread, 5 s timeout). */
    fun sendKey(key: String) {
        val client = makeClient()
        if (client == null) {
            showToast(getString(R.string.not_connected))
            return
        }
        Thread {
            try {
                client.sendKey(key)
            } catch (e: Exception) {
                handleApiError(e)
            }
        }.start()
    }

    /**
     * Central error handling for API calls from fragments: a 401 means the
     * pairing token is no longer valid (TV was reset / re-paired), so forget
     * it and ask for the code again. Anything else is "TV unreachable".
     */
    fun handleApiError(e: Exception) {
        val message = e.message ?: ""
        if (message.contains("401")) {
            currentDevice?.let { TokenStore.clearToken(this, it.host) }
            token = null
            runOnUiThread {
                // Never show a dialog on a finishing/destroyed activity.
                if (isFinishing || isDestroyed) return@runOnUiThread
                setStatusDisconnected(getString(R.string.status_pairing_expired))
                currentDevice?.let { showPairDialog(it) }
            }
        } else {
            runOnUiThread {
                setStatusDisconnected(getString(R.string.status_unreachable_short))
            }
        }
    }

    // ------------------------------------------------------------ TV picker

    private fun showTvPicker() {
        val items = ArrayList<String>()
        val devices = ArrayList<TvDevice>()
        for (device in discovered.values) {
            devices.add(device)
            items.add(device.displayName)
        }
        items.add(getString(R.string.enter_ip_manually))
        AlertDialog.Builder(this)
            .setTitle(R.string.pick_tv)
            .setItems(items.toTypedArray()) { _, which ->
                if (which < devices.size) {
                    connectTo(devices[which])
                } else {
                    showManualIpDialog()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showManualIpDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.ip_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.enter_ip_title)
            .setView(input)
            .setPositiveButton(R.string.connect) { _, _ ->
                val host = input.text.toString().trim()
                if (host.isEmpty()) {
                    showToast(getString(R.string.ip_empty))
                } else if (!isValidHost(host)) {
                    // IPv4 address or hostname only: the client builds
                    // "http://$host:$port", so a bare IPv6 address (with
                    // ':') or other characters could never connect anyway.
                    showToast(getString(R.string.ip_invalid))
                } else {
                    connectTo(TvDevice(host))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** IPv4 address or DNS hostname (letters, digits, dots, hyphens). */
    private fun isValidHost(host: String): Boolean =
        host.length <= 253 && host.matches(Regex("[A-Za-z0-9._-]+"))

    // ---------------------------------------------------------------- About

    /**
     * App language: System default / العربية / English. Each option is
     * shown in its own language (the Arabic and English labels are the
     * languages' own names). Picking one persists the choice and recreates
     * the activity so the whole UI switches immediately; onCreate then
     * re-connects to the last TV automatically (token is stored), so the
     * connection survives the language switch.
     */
    private fun showLanguageDialog() {
        val items = arrayOf(
            getString(R.string.language_system),
            getString(R.string.language_arabic),
            getString(R.string.language_english)
        )
        val checked = AppLocale.LANGUAGE_CODES.indexOf(AppLocale.getLanguage(this))
        AlertDialog.Builder(this)
            .setTitle(R.string.language_title)
            .setSingleChoiceItems(items, checked) { dialog, which ->
                val code = AppLocale.LANGUAGE_CODES[which]
                dialog.dismiss()
                if (code != AppLocale.getLanguage(this)) {
                    AppLocale.applyLanguage(this, code)
                    recreate()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** SC Launcher Remote – Premium Edition: version, free, LAN-only. */
    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setMessage(
                getString(
                    R.string.about_message,
                    getString(R.string.app_version),
                    TokenStore.getStoreVersion(this)
                )
            )
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    // -------------------------------------------------------------- pairing

    private fun showPairDialog(device: TvDevice) {
        val input = EditText(this).apply {
            hint = getString(R.string.pair_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.pair_title, device.displayName))
            .setMessage(R.string.pair_message)
            .setView(input)
            .setPositiveButton(R.string.pair) { _, _ ->
                val code = input.text.toString().trim()
                if (code.length != 4) {
                    showToast(getString(R.string.pair_code_invalid))
                    return@setPositiveButton
                }
                pairWithCode(device, code)
            }
            .setNegativeButton(R.string.cancel, null)
            .setCancelable(false)
            .show()
    }

    private fun pairWithCode(device: TvDevice, code: String) {
        setStatusConnecting()
        Thread {
            try {
                val newToken = TvClient(device, null).pair(code)
                TokenStore.putToken(this, device.host, newToken)
                token = newToken
                currentDevice = device
                TokenStore.putLastTv(this, device)
                TvClient(device, newToken).ping()
                runOnUiThread {
                    setStatusConnected()
                    showToast(getString(R.string.paired))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setStatusDisconnected(getString(R.string.pair_failed))
                    showToast(getString(R.string.pair_failed))
                }
            }
        }.start()
    }
}
