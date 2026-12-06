package com.sc.launcher

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Bluetooth quick-connect (v1.4.0) — paired audio devices in Quick Control.
 *
 * HONEST-STATE RULE (same as the rest of Quick Control): every state
 * shown comes from the real Bluetooth stack, never from a guess:
 *  - The device list is [BluetoothAdapter.getBondedDevices], filtered to
 *    audio devices (BluetoothClass major AUDIO_VIDEO — headphones /
 *    speakers). No discovery, no invented devices.
 *  - The per-device state is [BluetoothProfile.getConnectionState] on
 *    the live A2DP proxy (public API). "Connecting…" is only shown while
 *    a real connect attempt is in flight; "Couldn't connect" is only
 *    shown after a real attempt returned false / timed out with no
 *    state change.
 *  - Connect/disconnect use the A2DP profile proxy. Android exposes no
 *    public A2DP connect() — the standard route is the hidden
 *    BluetoothA2dp.connect()/disconnect() via reflection. On builds
 *    where the hidden API is blocked (NoSuchMethodException /
 *    SecurityException / false return) we NEVER pretend the device
 *    connected: the row keeps its real state, a toast explains that
 *    this TV does not let apps connect Bluetooth audio, and the
 *    system Bluetooth settings are opened (same pattern as the
 *    Wi-Fi toggle fallback in QuickControlActivity).
 *
 * Permissions: BLUETOOTH_CONNECT is a runtime permission on Android 12+
 * (targetSdk 34). Below Android 12, BLUETOOTH is an install-time
 * permission. This class never assumes the permission is granted: with
 * no permission it renders a "tap to allow" row and the activity
 * requests it through the Activity Result API (see
 * QuickControlActivity.bluetoothPermissionLauncher).
 *
 * Refresh: the list is rebuilt every time Quick Control opens
 * (QuickControlActivity.onResume -> start() + buildPanel() -> render())
 * and again on every Bluetooth broadcast while the screen is open
 * (A2DP connection state, adapter on/off, bond state), so a stale
 * connected state is never cached.
 *
 * Remote-only: every row is focusable and gets the Neon focus frame
 * via FocusHelper.attach(), exactly like the other Quick Control rows.
 * Language/RTL follow TvLocale (the activity wraps its base context),
 * so all strings come from res/values(-ar)/strings_bluetooth.xml.
 */
class BluetoothQuickConnect(
    private val activity: AppCompatActivity,
    /** Called when the user taps the "permission needed" row (API 31+ only). */
    private val onRequestPermission: () -> Unit,
    /** Opens the system Bluetooth settings screen. */
    private val onOpenBluetoothSettings: () -> Unit
) {

    /** Real connection state of one paired audio device. */
    enum class BtState {
        CONNECTED, CONNECTING, DISCONNECTED, DISCONNECTING, FAILED, UNKNOWN
    }

    data class BtDevice(
        val device: BluetoothDevice,
        val name: String,
        val state: BtState
    )

    private val handler = Handler(Looper.getMainLooper())

    /** The section container QuickControlActivity hosts; null while paused. */
    private var container: LinearLayout? = null

    private var a2dpProxy: BluetoothProfile? = null
    private var receiverRegistered = false

    /** Addresses with a connect/disconnect attempt in flight (real, not cached state). */
    private val pendingConnect = mutableSetOf<String>()
    private val pendingDisconnect = mutableSetOf<String>()

    /** Addresses whose last connect attempt genuinely failed. Cleared on any state change. */
    private val failedAddresses = mutableSetOf<String>()

    /** One timeout per in-flight address, so a silent attempt becomes FAILED, not "connecting" forever. */
    private val timeoutRunnables = mutableMapOf<String, Runnable>()

    // ---- Bluetooth stack access ----

    private fun adapter(): BluetoothAdapter? =
        (activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /** True when the app may touch Bluetooth on this API level. */
    fun hasPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                activity, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            // BLUETOOTH is an install-time permission below Android 12.
            ContextCompat.checkSelfPermission(
                activity, Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** Result of the Activity Result permission request (wired in QuickControlActivity). */
    fun onPermissionResult(granted: Boolean) {
        if (granted) {
            bindProxy()
            refresh()
        } else {
            Toast.makeText(
                activity,
                activity.getString(R.string.bt_toast_permission_denied),
                Toast.LENGTH_LONG
            ).show()
            refresh()
        }
    }

    // ---- Lifecycle: bind proxy + listen while Quick Control is open ----

    /** Register the receiver and (re)bind the A2DP proxy. Safe to call repeatedly. */
    fun start() {
        if (!receiverRegistered) {
            // Real actions: A2DP connection changes, adapter on/off, bond changes.
            val realFilter = IntentFilter().apply {
                addAction(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            try {
                activity.registerReceiver(btReceiver, realFilter)
                receiverRegistered = true
            } catch (e: Exception) {
                // Receiver registration must never crash Quick Control.
            }
        }
        bindProxy()
    }

    /** Unregister, unbind, drop in-flight state. Called from onPause. */
    fun stop() {
        if (receiverRegistered) {
            try {
                activity.unregisterReceiver(btReceiver)
            } catch (e: Exception) {
                // Already unregistered — harmless.
            }
            receiverRegistered = false
        }
        timeoutRunnables.values.forEach { handler.removeCallbacks(it) }
        timeoutRunnables.clear()
        pendingConnect.clear()
        pendingDisconnect.clear()
        // A FAILED mark belongs to the visit that produced it; the next
        // open re-reads the real state from scratch.
        failedAddresses.clear()
        closeProxy()
        container = null
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProxy = proxy
                refresh()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProxy = null
                refresh()
            }
        }
    }

    /** Bind the A2DP profile proxy (async — real states arrive in onServiceConnected). */
    private fun bindProxy() {
        if (a2dpProxy != null || !hasPermission()) return
        val ad = adapter() ?: return
        if (!ad.isEnabled) return
        try {
            // False = the system refused the bind; rows stay UNKNOWN and
            // render() retries the bind on the next refresh.
            ad.getProfileProxy(activity, serviceListener, BluetoothProfile.A2DP)
        } catch (e: SecurityException) {
            // Permission revoked between check and call — render() shows the permission row.
        } catch (e: Exception) {
            // Never crash Quick Control over Bluetooth.
        }
    }

    private fun closeProxy() {
        val proxy = a2dpProxy ?: return
        a2dpProxy = null
        try {
            adapter()?.closeProfileProxy(BluetoothProfile.A2DP, proxy)
        } catch (e: Exception) {
            // Best effort only.
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            // A state change for a device clears its FAILED mark and its
            // in-flight timeout — the stack has now spoken for real.
            var wasConnecting = false
            var wasDisconnecting = false
            device?.address?.let { address ->
                wasConnecting = pendingConnect.contains(address)
                wasDisconnecting = pendingDisconnect.contains(address)
                failedAddresses.remove(address)
                timeoutRunnables.remove(address)?.let { handler.removeCallbacks(it) }
                pendingConnect.remove(address)
                pendingDisconnect.remove(address)
            }
            // Confirm a connect/disconnect the user started with a toast —
            // only when the stack actually reports the new state.
            if (intent.action == android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED
                && device != null
            ) {
                val state = intent.getIntExtra(
                    android.bluetooth.BluetoothA2dp.EXTRA_STATE,
                    BluetoothProfile.STATE_DISCONNECTED
                )
                val name = try {
                    device.name?.takeIf { it.isNotBlank() }
                } catch (e: Exception) {
                    null
                } ?: device.address
                if (state == BluetoothProfile.STATE_CONNECTED && wasConnecting) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.bt_toast_connected, name),
                        Toast.LENGTH_SHORT
                    ).show()
                } else if (state == BluetoothProfile.STATE_DISCONNECTED && wasDisconnecting) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.bt_toast_disconnected, name),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            refresh()
        }
    }

    // ---- Real device list + state ----

    /**
     * Paired audio devices with their REAL connection state, connected
     * first, then the rest alphabetically. Empty when there is no
     * permission, no adapter, or Bluetooth is off — the caller renders
     * the matching explanation row instead.
     */
    fun devices(): List<BtDevice> {
        val ad = adapter() ?: return emptyList()
        if (!hasPermission() || !ad.isEnabled) return emptyList()
        val bonded = try {
            ad.bondedDevices
        } catch (e: SecurityException) {
            return emptyList()
        } catch (e: Exception) {
            return emptyList()
        } ?: return emptyList()
        return bonded
            .filter { device ->
                // Audio devices only: headphones / speakers. Devices with
                // no class info are left out rather than guessed as audio.
                device.bluetoothClass?.majorDeviceClass ==
                    BluetoothClass.Device.Major.AUDIO_VIDEO
            }
            .map { device ->
                val name = try {
                    device.name?.takeIf { it.isNotBlank() }
                } catch (e: SecurityException) {
                    null
                } catch (e: Exception) {
                    null
                } ?: device.address
                BtDevice(device, name, stateOf(device))
            }
            .sortedWith(
                compareByDescending<BtDevice> { it.state == BtState.CONNECTED }
                    .thenBy { it.name.lowercase() }
            )
    }

    /** Real state from the A2DP proxy, overlaid with in-flight/failed attempts. */
    private fun stateOf(device: BluetoothDevice): BtState {
        val proxy = a2dpProxy ?: return BtState.UNKNOWN
        val proxyState = try {
            proxy.getConnectionState(device)
        } catch (e: SecurityException) {
            return BtState.UNKNOWN
        } catch (e: Exception) {
            return BtState.UNKNOWN
        }
        return when (proxyState) {
            BluetoothProfile.STATE_CONNECTED -> BtState.CONNECTED
            BluetoothProfile.STATE_CONNECTING -> BtState.CONNECTING
            BluetoothProfile.STATE_DISCONNECTING -> BtState.DISCONNECTING
            else -> when {
                pendingConnect.contains(device.address) -> BtState.CONNECTING
                failedAddresses.contains(device.address) -> BtState.FAILED
                else -> BtState.DISCONNECTED
            }
        }
    }

    // ---- Connect / disconnect (one tap) ----

    /** Tap behaviour: connected -> disconnect, anything else connectable -> connect. */
    fun toggle(item: BtDevice) {
        when (item.state) {
            BtState.CONNECTED -> disconnect(item)
            BtState.DISCONNECTED, BtState.FAILED -> connect(item)
            // CONNECTING / DISCONNECTING / UNKNOWN: a tap while the stack
            // is busy does nothing except say so — never a fake toggle.
            else -> Toast.makeText(
                activity,
                activity.getString(R.string.bt_toast_busy),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun connect(item: BtDevice) {
        val proxy = a2dpProxy
        if (proxy == null) {
            // Proxy not bound yet (still starting): retry the bind and
            // ask the user to tap again in a moment — never fake it.
            bindProxy()
            Toast.makeText(
                activity,
                activity.getString(R.string.bt_toast_starting),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val started: Boolean = try {
            // Hidden API (no public A2DP connect exists): the standard
            // reflection route. May throw / return false on builds that
            // block it — handled below, never faked.
            val method = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
            (method.invoke(proxy, item.device) as? Boolean) ?: false
        } catch (e: Exception) {
            // NoSuchMethodException (hidden API blocked on this build),
            // SecurityException, InvocationTargetException, ...
            connectBlocked(item)
            return
        }
        if (!started) {
            connectBlocked(item)
            return
        }
        pendingConnect.add(item.device.address)
        refresh()
        // If the stack never reports back, the row must not say
        // "Connecting…" forever: re-read the real state after 10 s.
        val timeout = Runnable {
            timeoutRunnables.remove(item.device.address)
            pendingConnect.remove(item.device.address)
            if (stateOf(item.device) != BtState.CONNECTED) {
                failedAddresses.add(item.device.address)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.bt_toast_connect_failed, item.name),
                    Toast.LENGTH_LONG
                ).show()
            }
            refresh()
        }
        timeoutRunnables[item.device.address] = timeout
        handler.postDelayed(timeout, 10_000)
    }

    /** This build does not let apps connect A2DP: say so, stay honest, open system settings. */
    private fun connectBlocked(item: BtDevice) {
        failedAddresses.add(item.device.address)
        Toast.makeText(
            activity,
            activity.getString(R.string.bt_toast_connect_blocked),
            Toast.LENGTH_LONG
        ).show()
        refresh()
        onOpenBluetoothSettings()
    }

    private fun disconnect(item: BtDevice) {
        val proxy = a2dpProxy
        if (proxy == null) {
            bindProxy()
            Toast.makeText(
                activity,
                activity.getString(R.string.bt_toast_starting),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val started: Boolean = try {
            val method = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
            (method.invoke(proxy, item.device) as? Boolean) ?: false
        } catch (e: Exception) {
            false
        }
        if (!started) {
            Toast.makeText(
                activity,
                activity.getString(R.string.bt_toast_disconnect_failed, item.name),
                Toast.LENGTH_LONG
            ).show()
            refresh()
            return
        }
        pendingDisconnect.add(item.device.address)
        refresh()
        val timeout = Runnable {
            timeoutRunnables.remove(item.device.address)
            pendingDisconnect.remove(item.device.address)
            refresh()
        }
        timeoutRunnables[item.device.address] = timeout
        handler.postDelayed(timeout, 8_000)
    }

    // ---- Rendering into the Quick Control panel ----

    /** (Re)build the whole Bluetooth section inside [section]. Called on open and on every state change. */
    fun render(section: LinearLayout) {
        container = section
        // Keep D-pad focus on the same device across refreshes.
        val focusedAddress = (0 until section.childCount)
            .map { section.getChildAt(it) }
            .firstOrNull { it.isFocused }
            ?.tag as? String
        section.removeAllViews()
        val scale = Prefs(activity).fontScale()

        section.addView(TextView(activity).apply {
            text = activity.getString(R.string.bt_section_title)
            textSize = 24f * scale
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, 16, 0, 4)
        })
        section.addView(TextView(activity).apply {
            text = activity.getString(R.string.bt_hint)
            textSize = 16f * scale
            setTextColor(android.graphics.Color.parseColor("#B8C4E0"))
            setPadding(0, 0, 0, 8)
        })

        val ad = adapter()
        when {
            ad == null -> {
                section.addView(infoText(activity.getString(R.string.bt_unavailable), scale))
                section.addView(settingsRow(scale))
            }
            !ad.isEnabled -> {
                section.addView(infoText(activity.getString(R.string.bt_off), scale))
                section.addView(settingsRow(scale))
            }
            !hasPermission() -> {
                section.addView(actionRow(activity.getString(R.string.bt_need_permission), scale) {
                    onRequestPermission()
                })
                section.addView(settingsRow(scale))
            }
            else -> {
                val list = devices()
                if (list.isEmpty()) {
                    section.addView(infoText(activity.getString(R.string.bt_no_paired), scale))
                } else {
                    list.forEach { item -> section.addView(deviceRow(item, scale)) }
                }
                section.addView(settingsRow(scale))
            }
        }

        // Restore focus to the same device row if it had focus.
        if (focusedAddress != null) {
            (0 until section.childCount)
                .map { section.getChildAt(it) }
                .firstOrNull { it.tag == focusedAddress }
                ?.requestFocus()
        }
    }

    /** Re-render the hosted section, if it is still on screen. */
    fun refresh() {
        container?.let { render(it) }
    }

    private fun stateText(state: BtState): String = when (state) {
        BtState.CONNECTED -> activity.getString(R.string.bt_state_connected)
        BtState.CONNECTING -> activity.getString(R.string.bt_state_connecting)
        BtState.DISCONNECTED -> activity.getString(R.string.bt_state_disconnected)
        BtState.DISCONNECTING -> activity.getString(R.string.bt_state_disconnecting)
        BtState.FAILED -> activity.getString(R.string.bt_state_failed)
        BtState.UNKNOWN -> activity.getString(R.string.bt_state_unknown)
    }

    private fun deviceRow(item: BtDevice, scale: Float): TextView {
        val mark = if (item.state == BtState.CONNECTED) "✓  " else ""
        return TextView(activity).apply {
            text = mark + "🎧  " + item.name + "  —  " + stateText(item.state)
            textSize = 20f * scale
            // v1.4.10 (item 9): Bluetooth rows are menu surfaces too —
            // bar fill + dark text on a light pick, like the other
            // Quick Control rows.
            setTextColor(Colors.menuTextColor(Prefs(activity).barColor))
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            tag = item.device.address
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
            Colors.attachMenuRow(this, Prefs(activity).barColor, 12f)
            setOnClickListener { toggle(item) }
        }
    }

    /** Non-focusable explanation line (same style as the other Quick Control hints). */
    private fun infoText(text: String, scale: Float): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 16f * scale
            setTextColor(android.graphics.Color.parseColor("#B8C4E0"))
            setPadding(0, 0, 0, 16)
        }

    /** Focusable row, same look as QuickControlActivity.optionRow. */
    private fun actionRow(label: String, scale: Float, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = 20f * scale
            // v1.4.10 (item 9): menu surface, as deviceRow above.
            setTextColor(Colors.menuTextColor(Prefs(activity).barColor))
            setPadding(24, 18, 24, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
            Colors.attachMenuRow(this, Prefs(activity).barColor, 12f)
            setOnClickListener { onClick() }
        }

    private fun settingsRow(scale: Float): TextView =
        actionRow(activity.getString(R.string.bt_open_settings), scale) {
            onOpenBluetoothSettings()
        }
}
