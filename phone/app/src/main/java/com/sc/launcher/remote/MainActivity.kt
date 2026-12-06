package com.sc.launcher.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.Fragment
import org.json.JSONObject

/**
 * Single-activity host for the phone companion.
 * Owns the TV connection (device + token), the discovery listener and the
 * connection status bar; the eight tabs are fragments.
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
    /** TV version line under the connection card (v1.2.8): the TV's
     *  real version from GET /api/ping, or GONE when unknown. */
    private lateinit var tvVersionText: TextView
    private lateinit var tabRemote: Button
    private lateinit var tabApps: Button
    private lateinit var tabWallpaper: Button
    private lateinit var tabDevice: Button
    private lateinit var tabStyle: Button
    private lateinit var tabModes: Button
    private lateinit var tabBackup: Button
    private lateinit var tabCast: Button
    /** Send APK tab (v1.4.8): "Send app to TV" — SendApkFragment. */
    private lateinit var tabSendApk: Button

    private val discovered = linkedMapOf<String, TvDevice>()
    // v1.2.13: -1 (no tab yet), NOT TAB_REMOTE — onCreate's first
    // showTab(TAB_REMOTE) must run, so the same-tab guard in showTab
    // must not treat the initial tab as already shown.
    private var currentTab = -1
    /** The pairing dialog, if one is showing — never stack two
     *  identical pairing dialogs (v1.2.13: rapid 401s from several
     *  fragments used to open one dialog each). */
    private var pairDialog: AlertDialog? = null

    // In-app self-update (v1.2.0): the release waiting for the one-time
    // "Install unknown apps" grant, and the download-cancel flag (set on
    // the UI thread, read on the download thread).
    private var pendingUpdate: ReleaseInfo? = null
    @Volatile
    private var downloadCancelled = false

    /**
     * Returns from the system "Install unknown apps" screen: re-check the
     * one-time permission and continue the waiting update when granted.
     */
    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = pendingUpdate ?: return@registerForActivityResult
        if (UpdateInstaller.canInstallUnknownApps(this)) {
            startUpdateDownload(pending)
        } else {
            showToast(getString(R.string.update_unknown_sources_denied))
        }
    }

    /**
     * POST_NOTIFICATIONS (Android 13+, v1.2.2): asked once, with a
     * short in-app explanation first (see
     * [maybeRequestNotificationPermission]). Granted or denied, the
     * result changes nothing here — the in-app update dialog on
     * launch is the fallback, and the request is never repeated.
     */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* no-op: granted -> worker notifies; denied -> dialog fallback */ }

    companion object {
        const val TAB_REMOTE = 0
        const val TAB_APPS = 1
        const val TAB_WALLPAPER = 2
        const val TAB_DEVICE = 3
        const val TAB_STYLE = 4
        const val TAB_MODES = 5
        const val TAB_BACKUP = 6
        const val TAB_CAST = 7
        const val TAB_SEND_APK = 8

        /** TV v1.4.4 (versionCode 19) added the real volume level
         *  (GET /api/volume + volume fields in /api/ping). A TV
         *  older than this shows the update hint under its version. */
        private const val TV_REAL_VOLUME_MIN_CODE = 19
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
        tvVersionText = findViewById(R.id.tv_version_text)
        tabRemote = findViewById(R.id.tab_remote)
        tabApps = findViewById(R.id.tab_apps)
        tabWallpaper = findViewById(R.id.tab_wallpaper)
        tabDevice = findViewById(R.id.tab_device)
        tabStyle = findViewById(R.id.tab_style)
        tabModes = findViewById(R.id.tab_modes)
        tabBackup = findViewById(R.id.tab_backup)
        tabCast = findViewById(R.id.tab_cast)
        tabSendApk = findViewById(R.id.tab_send_apk)

        connectButton.setOnClickListener { showTvPicker() }

        // Luxury header (v1.3.8, mock): "SC Launcher" with "Launcher"
        // in gold, over the luxury logo.
        // v1.4.10 bidi fix: the brand name is Latin, so it is forced
        // LTR — in Arabic mode the RTL paragraph direction used to
        // render it word-swapped as "Launcher SC". (The same
        // textDirection is set on the TextView in activity_main.xml;
        // this line keeps the fix next to the code that sets the text.)
        val headerTitle = findViewById<TextView>(R.id.header_title)
        headerTitle.textDirection = View.TEXT_DIRECTION_LTR
        val headerText = "SC Launcher"
        val headerSpannable = SpannableString(headerText)
        headerSpannable.setSpan(
            ForegroundColorSpan(getColor(R.color.gold)),
            3, headerText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        headerTitle.text = headerSpannable
        // Settings gear (v1.2.4): Language / About / App updates moved
        // out of the header into one dialog, so the title is no longer
        // crushed into "•••" dots by the three pills.
        findViewById<ImageButton>(R.id.settings_button).setOnClickListener { showSettingsDialog() }
        tabRemote.setOnClickListener { showTab(TAB_REMOTE) }
        tabApps.setOnClickListener { showTab(TAB_APPS) }
        tabWallpaper.setOnClickListener { showTab(TAB_WALLPAPER) }
        tabDevice.setOnClickListener { showTab(TAB_DEVICE) }
        tabStyle.setOnClickListener { showTab(TAB_STYLE) }
        tabModes.setOnClickListener { showTab(TAB_MODES) }
        tabBackup.setOnClickListener { showTab(TAB_BACKUP) }
        tabCast.setOnClickListener { showTab(TAB_CAST) }
        tabSendApk.setOnClickListener { showTab(TAB_SEND_APK) }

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

        // In-app self-update (v1.2.0): automatic check on launch, on a
        // background thread, only when the toggle is on (default ON).
        // It never delays the UI — the check runs after everything above
        // is already up, and a newer version only shows a dialog.
        // Skipped when launched from the update notification: the tap
        // runs the same check below, and two concurrent checks could
        // stack two identical dialogs.
        if (UpdateChecker.isAutoCheckEnabled(this) &&
            !intent.getBooleanExtra(UpdateNotifier.EXTRA_SHOW_UPDATE, false)
        ) {
            Thread { checkForUpdates(auto = true) }.start()
        }

        // Update notifications (v1.4.3): the SAME shared check the
        // background worker runs, on EVERY launch, regardless of the
        // auto-check toggle — the toggle gates the launch DIALOG only,
        // never the notification (v1.4.1 / v1.4.2 landed hours apart
        // and the 6h worker could miss a release entirely). It never
        // shows a dialog; the de-dup markers make a repeat
        // notification for the same version impossible, so running it
        // even when the dialog above is about to show is harmless.
        // When an update is due but POST_NOTIFICATIONS is not
        // granted, re-ask for the permission once for that version.
        Thread {
            val outcome = UpdateCheckWorker.checkNowAndNotify(this)
            if (!outcome.posted && outcome.pendingCode > 0) {
                runOnUiThread {
                    maybeRequestNotificationPermissionForVersion(outcome.pendingCode)
                }
            }
        }.start()

        // Update notifications (v1.2.2): the background worker checks
        // for a newer phone release even when the app is closed and
        // posts a system notification (one per version). Enqueued with
        // KEEP, so re-launches never stack duplicate workers. The
        // channel is created once here; the POST_NOTIFICATIONS
        // permission is requested once, with an explanation, and if it
        // is denied the in-app dialog above stays the fallback.
        UpdateNotifier.ensureChannel(this)
        UpdateChecker.clearNotifiedVersionIfInstalled(this)
        UpdateChecker.clearNotifiedTvVersionIfCaughtUp(this)
        UpdateCheckWorker.enqueue(this)
        maybeRequestNotificationPermission()

        // Opened from the update notification: run the same check and
        // show the same update dialog when a newer version is waiting.
        handleUpdateIntent(intent)
    }

    /**
     * The notification tap brings the existing task forward
     * (FLAG_ACTIVITY_CLEAR_TOP) instead of stacking a second activity,
     * so the extra arrives here rather than in a fresh onCreate.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        Discovery.stop()
    }

    // ------------------------------------------------------------------ tabs

    private fun showTab(tab: Int) {
        // v1.2.13: re-tapping the active tab is a no-op — recreating
        // the fragment on every tap detached the old one mid-fetch
        // and crashed the app (APPS tab tapped 2-3x fast).
        if (tab == currentTab) return
        currentTab = tab
        tabRemote.isSelected = tab == TAB_REMOTE
        tabApps.isSelected = tab == TAB_APPS
        tabWallpaper.isSelected = tab == TAB_WALLPAPER
        tabDevice.isSelected = tab == TAB_DEVICE
        tabStyle.isSelected = tab == TAB_STYLE
        tabModes.isSelected = tab == TAB_MODES
        tabBackup.isSelected = tab == TAB_BACKUP
        tabCast.isSelected = tab == TAB_CAST
        tabSendApk.isSelected = tab == TAB_SEND_APK
        // Active tab label in gold (mock), the rest muted.
        val gold = getColor(R.color.gold_light)
        val muted = getColor(R.color.muted)
        tabRemote.setTextColor(if (tab == TAB_REMOTE) gold else muted)
        tabApps.setTextColor(if (tab == TAB_APPS) gold else muted)
        tabWallpaper.setTextColor(if (tab == TAB_WALLPAPER) gold else muted)
        tabDevice.setTextColor(if (tab == TAB_DEVICE) gold else muted)
        tabStyle.setTextColor(if (tab == TAB_STYLE) gold else muted)
        tabModes.setTextColor(if (tab == TAB_MODES) gold else muted)
        tabBackup.setTextColor(if (tab == TAB_BACKUP) gold else muted)
        tabCast.setTextColor(if (tab == TAB_CAST) gold else muted)
        tabSendApk.setTextColor(if (tab == TAB_SEND_APK) gold else muted)
        val fragment: Fragment = when (tab) {
            TAB_APPS -> AppsFragment()
            TAB_WALLPAPER -> WallpaperFragment()
            TAB_DEVICE -> DeviceFragment()
            TAB_STYLE -> PersonalizationFragment()
            TAB_MODES -> ModesFragment()
            TAB_BACKUP -> BackupFragment()
            TAB_CAST -> CastFragment()
            TAB_SEND_APK -> SendApkFragment()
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
            connectButton.text = getString(R.string.switch_tv)
        }
    }

    fun setStatusConnecting() {
        runOnUiThread {
            statusText.text = getString(R.string.status_connecting)
            statusDot.setBackgroundResource(R.drawable.dot_grey)
        }
    }

    fun setStatusDisconnected(message: String) {
        runOnUiThread {
            statusText.text = message
            statusDot.setBackgroundResource(R.drawable.dot_red)
        }
    }

    /**
     * TV version line under the connection card (v1.2.8): the TV's
     * REAL version from a successful GET /api/ping — "version"
     * (versionName) + "versionCode", available since TV v1.4.3.
     * A ping with no version fields hides the line: a version is
     * never invented. A TV older than v1.4.4 (code 19, the version
     * that added the real volume) also gets the update hint, so the
     * user can see at a glance why the volume bar is an estimate.
     * Safe to call from a background thread; shows the last known
     * version until the next successful ping replaces it.
     */
    fun updateTvVersionDisplay(pingJson: JSONObject) {
        runOnUiThread {
            val version = pingJson.optString("version", "")
            if (version.isBlank()) {
                tvVersionText.visibility = View.GONE
                return@runOnUiThread
            }
            val code = pingJson.optInt("versionCode", -1)
            val text = getString(R.string.tv_version, version)
            tvVersionText.text =
                if (code > 0 && code < TV_REAL_VOLUME_MIN_CODE) {
                    // One line ("TV 1.4.3 • Update the TV …") so the
                    // line never eats a second row of app space.
                    "$text • ${getString(R.string.tv_version_old_hint)}"
                } else {
                    text
                }
            tvVersionText.visibility = View.VISIBLE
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
                // v1.4.3: a successful ping is where the TV's installed
                // version becomes known — TV v1.4.3 returns the real
                // versionCode here, so a TV update can notify later.
                // Older TV builds have no such field; recordTvVersion
                // then leaves the stored value unchanged.
                val pingJson = TvClient(device, storedToken).ping()
                UpdateChecker.recordTvVersion(this, pingJson)
                updateTvVersionDisplay(pingJson)
                runOnUiThread { setStatusConnected() }
            } catch (e: Exception) {
                // v1.4.11: a failed ping says NOTHING about the token —
                // GET /api/ping needs no auth, so it fails only when the
                // TV is off / rebooting / off Wi-Fi (e.g. right after a
                // TV update). The old code nulled the in-memory token
                // here, so the next authenticated call went out with NO
                // X-SC-Token header, the TV answered 401, and
                // handleApiError then DELETED the stored token — a valid
                // pairing "expired" for no reason (field failure
                // 2026-12-07, after the 1.4.10 TV update). Only a real
                // 401 may clear the token (see handleApiError); an
                // unreachable TV keeps the token it already has.
                currentDevice = device
                runOnUiThread {
                    setStatusDisconnected(getString(R.string.status_unreachable, device.host))
                }
            }
        }.start()
    }

    /** Send one remote key to the TV (background thread, 5 s timeout).
     *  Silent no-op when not connected (v1.2.4): the connection card
     *  already shows the state, so no "Not connected" toast here. */
    fun sendKey(key: String) {
        val client = makeClient()
        if (client == null) {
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
     * Settings (v1.2.4): the header gear opens one small dialog with the
     * three items that used to be header pills — Language, About, App
     * updates — each opening its existing dialog, unchanged.
     */
    private fun showSettingsDialog() {
        val items = arrayOf(
            getString(R.string.language_button),
            getString(R.string.about_button),
            getString(R.string.updates_button)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showLanguageDialog()
                    1 -> showAboutDialog()
                    else -> showUpdateSettingsDialog()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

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

    /** Short About (v1.2.2, same as the TV since v1.3.2): title +
     *  version + developer + contact only. Luxury styling (v1.3.8):
     *  luxury logo, gold title, same short format — the wording is
     *  unchanged (Developer: Mostafa Mahmoud, Contact:
     *  SC.downloder@gmail.com, exact spelling). */
    private fun showAboutDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_about, null)
        view.findViewById<TextView>(R.id.about_message).text =
            getString(
                R.string.about_message,
                getString(R.string.app_version)
            )
        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    // ------------------------------------------------------- in-app updates
    // v1.2.0: the phone app checks the latest GitHub release itself,
    // downloads SC-Launcher-Remote.apk with visible progress and hands
    // it to the system installer. HONEST LIMIT: stock Android never
    // installs silently — the system installer always asks the user to
    // confirm Install once, and "Install unknown apps" must be granted
    // once. That is stated in the update dialog, never hidden.

    /** Updates dialog: current version, auto-check toggle, check now. */
    private fun showUpdateSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.update_title)
            .setMessage(
                getString(
                    R.string.update_current_version,
                    UpdateChecker.currentVersionName(this)
                )
            )
            .setMultiChoiceItems(
                arrayOf(getString(R.string.update_auto_check)),
                booleanArrayOf(UpdateChecker.isAutoCheckEnabled(this))
            ) { _, _, isChecked ->
                UpdateChecker.setAutoCheckEnabled(this, isChecked)
            }
            .setNeutralButton(R.string.update_check_now) { _, _ ->
                Thread { checkForUpdates(auto = false) }.start()
            }
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    /**
     * Notification tap (v1.2.2): run the same silent-unless-newer
     * check as the launch check, so the tap opens the same update
     * dialog — no second updater. The extra is consumed once, so a
     * language-change recreate does not re-open the dialog.
     * v1.4.3: the tap also carries WHICH side the notification was
     * about ([UpdateNotifier.EXTRA_UPDATE_KIND]). A TV-only tap must
     * lead somewhere useful: when no phone update exists, the check
     * shows the TV update info dialog instead of silently doing
     * nothing (see [checkForUpdates]).
     */
    private fun handleUpdateIntent(intent: Intent) {
        if (!intent.getBooleanExtra(UpdateNotifier.EXTRA_SHOW_UPDATE, false)) return
        intent.removeExtra(UpdateNotifier.EXTRA_SHOW_UPDATE)
        val kind = UpdateNotifier.UpdateKind.fromExtra(
            intent.getStringExtra(UpdateNotifier.EXTRA_UPDATE_KIND)
        )
        intent.removeExtra(UpdateNotifier.EXTRA_UPDATE_KIND)
        Thread { checkForUpdates(auto = true, updateKind = kind) }.start()
    }

    /**
     * POST_NOTIFICATIONS (Android 13+, v1.2.2): request it once, with
     * a short in-app explanation of why (update notifications), and
     * never again — denied means the in-app dialog on launch stays
     * the fallback, and the user can still enable notifications later
     * in the system settings (the worker then notifies on its next
     * run). Below Android 13 there is no runtime permission.
     */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (UpdateNotifier.canPostNotifications(this)) return
        if (UpdateChecker.isNotificationPermissionAsked(this)) return
        UpdateChecker.setNotificationPermissionAsked(this, true)
        showNotificationPermissionDialog()
    }

    /**
     * Permission re-ask, once per version (v1.4.3): the once-ever ask
     * above is not enough — one "Not now" used to silence the worker
     * forever. When the shared launch check finds a newer version but
     * cannot post its notification, the explanation dialog is shown
     * ONE more time for that version code, then never again for it.
     * Never blocks the remote on this prompt. Only runs after the
     * first ask already happened (the first ask is owned by
     * [maybeRequestNotificationPermission] in this same onCreate),
     * so the two dialogs can never stack on one launch.
     */
    private fun maybeRequestNotificationPermissionForVersion(code: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (UpdateNotifier.canPostNotifications(this)) return
        if (!UpdateChecker.isNotificationPermissionAsked(this)) return
        if (UpdateChecker.getNotificationPermissionAskedForCode(this) >= code) return
        UpdateChecker.setNotificationPermissionAskedForCode(this, code)
        showNotificationPermissionDialog()
    }

    /** The "why notifications" explanation dialog, shared by the
     *  once-ever ask and the once-per-version re-ask above. */
    private fun showNotificationPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.update_notification_permission_title)
            .setMessage(R.string.update_notification_permission_message)
            .setPositiveButton(R.string.update_notification_permission_allow) { _, _ ->
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            .setNegativeButton(R.string.update_notification_permission_not_now, null)
            .show()
    }

    /**
     * One update check (background thread). A manual check ([auto] =
     * false) always reports the outcome with a toast; an automatic
     * launch check stays silent unless a newer version exists.
     * v1.4.3: [updateKind] is which side(s) the notification tap was
     * about (PHONE for the launch / manual checks). When no PHONE
     * update exists but the tap was for a TV update, the TV side is
     * re-verified live first (see [isTvUpdateWaiting]) and the user
     * gets the TV info dialog — a TV-only tap used to silently do
     * nothing. When the TV has already caught up, the "up to date"
     * toast shows instead of the dialog.
     */
    private fun checkForUpdates(
        auto: Boolean,
        updateKind: UpdateNotifier.UpdateKind = UpdateNotifier.UpdateKind.PHONE
    ) {
        val info = UpdateChecker.fetchLatest()
        // TV-only tap (v1.4.3): re-verify liveness BEFORE showing
        // anything — the TV may have updated since the notification
        // was posted. Runs here, on the background thread, never on
        // the UI thread. null = "not a TV tap" (phone flow below).
        val currentPhoneCode = UpdateChecker.currentVersionCode(this)
        val currentPhoneName = UpdateChecker.currentVersionName(this)
        val tvUpdateWaiting: Boolean? =
            if (info != null &&
                !UpdateChecker.isNewer(info, currentPhoneCode, currentPhoneName) &&
                updateKind != UpdateNotifier.UpdateKind.PHONE &&
                info.tvVersionCode != null
            ) {
                isTvUpdateWaiting(info.tvVersionCode)
            } else {
                null
            }
        runOnUiThread {
            // Never show a dialog on a finishing/destroyed activity.
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (info == null) {
                if (!auto) showToast(getString(R.string.update_check_failed))
                return@runOnUiThread
            }
            val currentCode = UpdateChecker.currentVersionCode(this)
            val currentName = UpdateChecker.currentVersionName(this)
            if (!UpdateChecker.isNewer(info, currentCode, currentName)) {
                when (tvUpdateWaiting) {
                    true -> showTvUpdateAvailableDialog(info)
                    false -> showToast(getString(R.string.update_tv_up_to_date))
                    null -> if (!auto) {
                        showToast(getString(R.string.update_up_to_date, currentName))
                    }
                }
                return@runOnUiThread
            }
            if (info.downloadUrl == null) {
                // Newer release exists but carries no Remote APK to install.
                if (!auto) showToast(getString(R.string.update_check_failed))
                return@runOnUiThread
            }
            showUpdateAvailableDialog(info)
        }
    }

    /**
     * TV-only tap liveness check (v1.4.3, background thread): is the
     * TV still behind [tvCode]? When connected, ping the TV and read
     * its LIVE versionCode — that is the truth, and it also refreshes
     * the stored known version. When not connected, or the ping fails,
     * or the TV build reports no version (older than v1.4.3), fall
     * back to the last-known TV version; with no known version at
     * all, assume the update is still waiting — there is no evidence
     * it caught up, and the notification itself was posted when the
     * version was known.
     */
    private fun isTvUpdateWaiting(tvCode: Int): Boolean {
        if (isConnected()) {
            try {
                val pingJson = makeClient()?.ping()
                if (pingJson != null) {
                    UpdateChecker.recordTvVersion(this, pingJson)
                    val liveCode = pingJson.optInt("versionCode", -1)
                    if (liveCode > 0) return liveCode < tvCode
                }
            } catch (e: Exception) {
                // Ping failed: fall through to the last-known version.
            }
        }
        val lastKnown = UpdateChecker.getLastKnownTvVersionCode(this)
        if (lastKnown <= 0) return true
        return lastKnown < tvCode
    }

    /**
     * TV update info (v1.4.3): the phone cannot install a TV update
     * itself — say which version is waiting and how to install it
     * from the TV (Settings → App updates, with the TV remote).
     */
    private fun showTvUpdateAvailableDialog(info: ReleaseInfo) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_tv_available_title, info.versionName))
            .setMessage(getString(R.string.update_tv_available_message, info.versionName))
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    /** Newer version found: version + release notes + the honest limit. */
    private fun showUpdateAvailableDialog(info: ReleaseInfo) {
        val notes = info.notes.ifBlank { getString(R.string.update_no_notes) }
        val message = getString(
            R.string.update_available_message,
            info.versionName,
            notes,
            getString(R.string.update_honest_limit)
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available_title, info.versionName))
            .setMessage(message)
            .setPositiveButton(R.string.update_now) { _, _ -> startUpdate(info) }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    /** Start the update: unknown-sources gate first, then the download. */
    private fun startUpdate(info: ReleaseInfo) {
        pendingUpdate = info
        if (!UpdateInstaller.canInstallUnknownApps(this)) {
            showUnknownSourcesDialog()
            return
        }
        startUpdateDownload(info)
    }

    /**
     * The one-time "Install unknown apps" step: explain it, open the
     * system screen, and continue the waiting update when the user
     * comes back with the switch on (see [unknownSourcesLauncher]).
     */
    private fun showUnknownSourcesDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.update_unknown_sources_title)
            .setMessage(R.string.update_unknown_sources_message)
            .setPositiveButton(R.string.update_open_settings) { _, _ ->
                try {
                    unknownSourcesLauncher.launch(
                        UpdateInstaller.unknownSourcesSettingsIntent(this)
                    )
                } catch (e: Exception) {
                    showToast(getString(R.string.update_check_failed))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Download the Remote APK with a visible progress bar, then install. */
    private fun startUpdateDownload(info: ReleaseInfo) {
        val url = info.downloadUrl ?: return
        downloadCancelled = false
        val density = resources.displayMetrics.density
        val progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            isIndeterminate = false
        }
        val percentText = TextView(this).apply {
            text = getString(R.string.update_downloading, 0)
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (24 * density).toInt(),
                (16 * density).toInt(),
                (24 * density).toInt(),
                (8 * density).toInt()
            )
            addView(
                progressBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(percentText)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available_title, info.versionName))
            .setView(layout)
            .setNegativeButton(R.string.cancel) { _, _ -> downloadCancelled = true }
            .setCancelable(false)
            .show()
        Thread {
            val file = UpdateInstaller.downloadApk(
                this,
                url,
                { percent ->
                    runOnUiThread {
                        progressBar.progress = percent
                        percentText.text = getString(R.string.update_downloading, percent)
                    }
                },
                { downloadCancelled }
            )
            runOnUiThread {
                dialog.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    downloadCancelled ->
                        showToast(getString(R.string.update_download_cancelled))
                    file == null ->
                        showToast(getString(R.string.update_download_failed))
                    else -> {
                        showToast(getString(R.string.update_install_started))
                        try {
                            UpdateInstaller.installApk(this, file)
                        } catch (e: Exception) {
                            showToast(getString(R.string.update_download_failed))
                        }
                    }
                }
            }
        }.start()
    }

    // -------------------------------------------------------------- pairing

    private fun showPairDialog(device: TvDevice) {
        // v1.2.13: never stack two identical pairing dialogs.
        if (pairDialog?.isShowing == true) return
        val input = EditText(this).apply {
            hint = getString(R.string.pair_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        pairDialog = AlertDialog.Builder(this)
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
            .setOnDismissListener { pairDialog = null }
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
                // v1.4.3: same as connectTo — a successful ping learns
                // the TV's installed version (see recordTvVersion).
                // v1.2.8: the same ping fills the version line under
                // the connection card.
                val pingJson = TvClient(device, newToken).ping()
                UpdateChecker.recordTvVersion(this, pingJson)
                updateTvVersionDisplay(pingJson)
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
