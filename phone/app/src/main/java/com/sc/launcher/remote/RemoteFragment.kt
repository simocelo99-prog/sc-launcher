package com.sc.launcher.remote

import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Full remote — luxury UI (v1.3.8, per the approved mock):
 * circular D-pad with glowing radial-gold OK, BACK / HOME /
 * POWER / SOURCE / MENU cards, volume -/+ with a blue-neon level
 * bar, media keys, Quick-launch favorites row (+ YouTube / Netflix).
 *
 * v1.4.8: the number pad is GONE (digits do not work inside Live TV
 * on Android TV 11 and the user finds them useless on home). The TV
 * side still understands digit keys (v1.4.5 home shortcuts) but with
 * no buttons they are unreachable from the phone. PIN entry is
 * unaffected — it was always the physical remote only.
 *
 * v1.2.10: the dead buttons are GONE too — the 4 color buttons,
 * CH+ / CH- and GUIDE / INFO / EXIT. Every one of them sent a
 * synthetic key with no handler on home and no system-wide path:
 * LauncherServer.handleKey routes them to RemoteBus.dispatch(),
 * which drops them whenever the launcher is backgrounded, and
 * MainActivity.onRemoteKey re-dispatches them synthetically into
 * the launcher window where nothing handles them (see the
 * "most of them are no-ops" comment there). No channel-tune path
 * into Live TV exists (RemoteBus dispatch comment: no documented
 * Live TV intent, no global key injection on Android TV 11 / API
 * 30 — the accessibility service only does Back + Home). The
 * media keys SURVIVED the audit and stay: LauncherServer tries
 * RemoteBus.dispatchMediaKey() (AudioManager.dispatchMediaKeyEvent
 * to the active media session) FIRST, so they reach the app
 * actually playing even with the launcher backgrounded; Mute
 * falls back to AudioManager ADJUST_TOGGLE_MUTE when nothing is
 * playing.
 *
 * Every key goes through the existing phone -> TV path
 * (POST /api/key) with the exact key names the TV understands
 * (see TvClient.sendKey / RemoteBus.keyCodeFor on the TV):
 * "play_pause", "mute", "rewind", "fast_forward", "stop", "menu".
 *
 * POWER works both ways: TV reachable -> POST /api/power/off
 * (Device Admin lockNow()); TV unreachable -> IR wake from the
 * phone's blaster (NECext power first, classic Sharp codes only as
 * fallbacks, see SharpIrCodes / IrPower). A reachable TV whose
 * power-off FAILS falls through to the IR wake too (v1.4.11): the
 * Sharp answers ping from standby with its server alive, so ping
 * success does NOT mean the TV is awake — and a 401 (expired
 * pairing) must never leave the POWER button dead.
 *
 * Volume level: the TV's REAL volume when it reports one (GET
 * /api/volume, falling back to GET /api/ping — STREAM_MUSIC on the
 * TV, since TV v1.4.4). The bar is read when the remote tab opens
 * and re-read ~300 ms after every vol/mute press, so it always
 * shows the TV's real level. When the TV reports no volume fields
 * at all (older than v1.4.4), the bar falls back to a SESSION-LOCAL
 * estimate (restored v1.4.3 logic: 15 STREAM_MUSIC steps, starting
 * at the midpoint) and the label says "(estimate)" — the estimate
 * is never presented as the TV's real level, and the connection
 * card hints to update the TV for the real volume.
 */
class RemoteFragment : Fragment() {

    companion object {
        /** Device-admin guidance is shown ONCE per app session. */
        private var powerAdminGuidanceShown = false

        private val YOUTUBE_PACKAGES = listOf("com.google.android.youtube.tv")
        private const val NETFLIX_PACKAGE = "com.netflix.ninja"
        private const val IR_WAKE_WAIT_MS = 4000L
        private const val TAG = "RemoteFragment"
        /** Delay before re-reading the real volume after a vol/mute
         *  press, so the TV has applied the key first. */
        private const val VOLUME_REFETCH_DELAY_MS = 300L
        /** STREAM_MUSIC steps (v1.4.3 estimate): the session-local
         *  volume estimate moves one step per vol press. */
        private const val VOLUME_STEPS = 15
    }

    private lateinit var volBar: ProgressBar
    private lateinit var volLabel: TextView
    private lateinit var quickAdapter: QuickAdapter
    private var quickApps: MutableList<AppInfo> = ArrayList()

    /** Session-local volume estimate (0..VOLUME_STEPS); null = unknown.
     *  Used ONLY when the TV reports no real volume (older than
     *  v1.4.4) — and seeded from the last real level whenever one was
     *  read, so the estimate continues from the truth, not mid-scale. */
    private var volLevel: Int? = null

    /** True when the last volume read returned the TV's real level. */
    private var hasRealVolume = false

    /** IR wake state: which variant is being tried (auto-sweep index). */
    private var irWakeIndex = 0
    private var irWakeInProgress = false

    private fun activity(): MainActivity = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_remote, container, false)
        volBar = view.findViewById(R.id.vol_bar)
        volLabel = view.findViewById(R.id.vol_level_label)

        // D-pad + OK (existing keys, unchanged).
        bindKey(view, R.id.btn_up, "up")
        bindKey(view, R.id.btn_down, "down")
        bindKey(view, R.id.btn_left, "left")
        bindKey(view, R.id.btn_right, "right")
        bindKey(view, R.id.btn_ok, "ok")

        // Back / Home row.
        bindKey(view, R.id.btn_back, "back")
        bindKey(view, R.id.btn_home, "home")
        // Power / Source / Menu row.
        bindKey(view, R.id.btn_menu, "menu")
        view.findViewById<Button>(R.id.btn_power).setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onPowerButton()
        }
        view.findViewById<Button>(R.id.btn_source).setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onSourceButton()
        }

        // Volume -/+ and Mute: send the key, then re-read the TV's
        // real volume (see fetchRealVolume). On a TV with no real
        // volume the bar nudges the local estimate immediately, so
        // the bar always shows a percentage.
        bindVolumeKey(view, R.id.btn_vol_up, "vol_up", +1)
        bindVolumeKey(view, R.id.btn_vol_down, "vol_down", -1)
        view.findViewById<View>(R.id.btn_mute).setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            activity().sendKey("mute")
            view.postDelayed({ if (isAdded) fetchRealVolume() }, VOLUME_REFETCH_DELAY_MS)
        }

        // Play / Pause + transport (media keys: the TV tries the
        // system media session first — see the class comment).
        bindKey(view, R.id.btn_play_pause, "play_pause")
        bindKey(view, R.id.btn_rewind, "rewind")
        bindKey(view, R.id.btn_stop, "stop")
        bindKey(view, R.id.btn_fast_forward, "fast_forward")

        // Quick launch: horizontal favorites row.
        val quickRecycler = view.findViewById<RecyclerView>(R.id.quick_recycler)
        quickRecycler.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        quickAdapter = QuickAdapter()
        quickRecycler.adapter = quickAdapter
        return view
    }

    override fun onResume() {
        super.onResume()
        loadQuickLaunch()
        fetchRealVolume()
    }

    private fun bindKey(view: View, buttonId: Int, key: String) {
        // View, not Button: the D-pad keys are ImageButtons.
        view.findViewById<View>(buttonId).setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            activity().sendKey(key)
        }
    }

    /**
     * Volume keys send the key, then re-read the TV's real volume
     * after a short delay so the TV has applied the key first. On a
     * TV with no real volume ([hasRealVolume] false) the local
     * estimate moves at once, so the bar answers immediately.
     */
    private fun bindVolumeKey(view: View, buttonId: Int, key: String, delta: Int) {
        view.findViewById<Button>(buttonId).setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            activity().sendKey(key)
            if (!hasRealVolume) nudgeVolume(delta)
            view.postDelayed({ if (isAdded) fetchRealVolume() }, VOLUME_REFETCH_DELAY_MS)
        }
    }

    /**
     * Move the session-local estimate one step (restored v1.4.3
     * logic). Shown ONLY when the TV reports no real volume — the
     * label says "(estimate)", never the TV's real level.
     */
    private fun nudgeVolume(delta: Int) {
        val level = ((volLevel ?: VOLUME_STEPS / 2) + delta).coerceIn(0, VOLUME_STEPS)
        volLevel = level
        showVolumeEstimate()
    }

    /** Show the current estimate on the bar + label, "(estimate)". */
    private fun showVolumeEstimate() {
        val level = volLevel ?: (VOLUME_STEPS / 2).also { volLevel = it }
        val percent = level * 100 / VOLUME_STEPS
        volBar.progress = percent
        volLabel.text = getString(R.string.volume_level_estimate, percent)
    }

    /**
     * Read the TV's REAL volume (TvClient.getVolume: /api/volume,
     * falling back to /api/ping) and show it on the bar + label.
     * Unknown (no fields on either endpoint) = the session-local
     * estimate, labeled "(estimate)" — the bar is never empty.
     * A real read also seeds [volLevel] from the true level, so a
     * later fallback continues from the truth.
     */
    private fun fetchRealVolume() {
        if (!isAdded) return
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        Thread {
            val info = try {
                client.getVolume()
            } catch (e: Exception) {
                null
            }
            act.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                if (info == null) {
                    hasRealVolume = false
                    showVolumeEstimate()
                } else {
                    hasRealVolume = true
                    volLevel = (info.volumePercent * VOLUME_STEPS / 100)
                        .coerceIn(0, VOLUME_STEPS)
                    volBar.progress = info.volumePercent
                    volLabel.text = act.getString(R.string.volume_level, info.volumePercent)
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ quick launch

    /**
     * Quick-launch row: the TV's favorites first (in order), then
     * YouTube + Netflix when installed and not already favorites.
     * Tapping one launches it on the TV (PIN prompt for locked apps).
     */
    private fun loadQuickLaunch() {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        Thread {
            try {
                val loaded = client.getApps()
                val row = ArrayList<AppInfo>(8)
                row.addAll(loaded.filter { it.favorite && !it.hidden })
                for (pkg in YOUTUBE_PACKAGES + NETFLIX_PACKAGE) {
                    if (row.any { it.packageName == pkg }) continue
                    loaded.firstOrNull { it.packageName == pkg }?.let { row.add(it) }
                }
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    quickApps.clear()
                    quickApps.addAll(row.take(8))
                    quickAdapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                // Quick launch is a bonus row — a failed load leaves it
                // empty instead of erroring the whole remote screen.
            }
        }.start()
    }

    private fun onQuickAppTapped(app: AppInfo) {
        if (app.locked) {
            promptPinAndLaunch(app)
            return
        }
        launchQuickApp(app, pin = null)
    }

    private fun launchQuickApp(app: AppInfo, pin: String?) {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        Thread {
            try {
                when (client.launchDetailed(app.packageName, pin)) {
                    LaunchResult.OK -> { /* Launched on the TV. */ }
                    LaunchResult.PIN_REQUIRED ->
                        if (isAdded) act.showToast(act.getString(R.string.lock_pin_required))
                    LaunchResult.WRONG_PIN ->
                        if (isAdded) act.showToast(act.getString(R.string.wrong_pin))
                    LaunchResult.FAILED ->
                        if (isAdded) act.showToast(act.getString(R.string.launch_failed))
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.launch_failed))
            }
        }.start()
    }

    /** PIN prompt for a locked quick-launch app (same PIN as Kids Mode). */
    private fun promptPinAndLaunch(app: AppInfo) {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.pin_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.locked_app_title, app.label))
            .setMessage(R.string.locked_app_message)
            .setView(input)
            .setPositiveButton(R.string.launch) { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.length != 4) {
                    activity().showToast(getString(R.string.pin_invalid))
                    return@setPositiveButton
                }
                launchQuickApp(app, pin)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------ power + IR wake

    /**
     * POWER, both ways:
     *  - TV reachable -> POST /api/power/off (Device Admin lockNow());
     *    ok = nothing further (the TV screen goes off).
     *  - TV unreachable -> IR wake (NECext power first, classic
     *    Sharp codes only as fallbacks, from the phone's blaster);
     *    the admin_inactive guidance is shown ONCE per session.
     *  - TV reachable but power-off FAILED (v1.4.11) -> IR wake too.
     *    GET /api/ping is unauthenticated, so a Sharp in standby
     *    answers it with its server alive — "reachable" never meant
     *    "awake". A 401 here means the pairing expired, not that the
     *    TV is gone, and it must never end the POWER press with a
     *    toast while the IR blaster never fires (field failure
     *    2026-12-07: exactly that happened).
     */
    private fun onPowerButton() {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        Thread {
            val reachable = try {
                // v1.4.3: a successful ping also learns the TV's
                // installed version (for TV update notifications).
                // v1.2.8: the same ping refreshes the version line
                // under the connection card.
                val pingJson = client.ping()
                UpdateChecker.recordTvVersion(act, pingJson)
                if (isAdded) act.updateTvVersionDisplay(pingJson)
                true
            } catch (e: Exception) {
                false
            }
            if (!reachable) {
                act.runOnUiThread { if (isAdded) startIrWake() }
                return@Thread
            }
            val result = try {
                client.powerOff()
            } catch (e: Exception) {
                if (isAdded) act.handleApiError(e)
                PowerOffResult.FAILED
            }
            when (result) {
                PowerOffResult.OK -> {
                    // The TV screen goes off; nothing further to do.
                }
                PowerOffResult.ADMIN_INACTIVE -> act.runOnUiThread {
                    if (isAdded) showPowerAdminGuidance()
                }
                PowerOffResult.FAILED -> act.runOnUiThread {
                    // v1.4.11: a failed network power-off is NEVER the
                    // end of the story — fall through to the IR wake.
                    // The TV may be asleep with its server alive, or
                    // the pairing may have expired (401): either way
                    // the POWER press the user asked for still has one
                    // honest path left, the IR power toggle. The old
                    // code stopped here with the "Could not turn off"
                    // toast and the blaster never fired at all.
                    if (isAdded) startIrWake()
                }
            }
        }.start()
    }

    /** Admin-inactive guidance, once per session — never a nag loop. */
    private fun showPowerAdminGuidance() {
        if (powerAdminGuidanceShown) return
        powerAdminGuidanceShown = true
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.power_admin_title)
            .setMessage(R.string.power_admin_message)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    /**
     * IR wake: the TV is asleep (API unreachable, or the network
     * power-off failed — see onPowerButton), so transmit a power
     * code from the phone's IR blaster. v1.4.10: EVERY fresh wake
     * cycle starts with the NECext code (WAKE_CODES[0]) — the GB326
     * remote family's real protocol; the classic Sharp codes proved
     * dead on these TVs (field failure 2026-12-06, "None of the IR
     * codes worked"). v1.4.11: the cycle SWEEPS every code on its
     * own (see attemptIrWake) — no more "try the next code?" dialog
     * between attempts, and each transmit is toasted + logged by
     * name so the field test can say which code woke the TV. A
     * success is still remembered (see attemptIrWake), but it does
     * NOT change the next cycle's starting code — NECext is always
     * first.
     */
    private fun startIrWake() {
        if (irWakeInProgress) return // A wake cycle is already running.
        if (!IrPower.hasIrEmitter(requireContext())) {
            // Plainly, no dead button: this phone cannot wake the TV.
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.ir_no_emitter_title)
                .setMessage(R.string.ir_no_emitter_message)
                .setPositiveButton(R.string.dialog_ok, null)
                .show()
            return
        }
        irWakeInProgress = true
        irWakeIndex = 0 // NECext first on every fresh wake cycle (v1.4.10).
        activity().showToast(getString(R.string.ir_aim_hint))
        attemptIrWake()
    }

    /**
     * v1.4.11 auto-sweep: transmit EVERY bundled wake code in order
     * (NECext first, classic Sharp codes as fallbacks), waiting
     * [IR_WAKE_WAIT_MS] after each one for the TV to wake and rejoin
     * Wi-Fi, and stop at the first code the TV answers to. Each
     * transmit is toasted AND logged with the code's name, so the
     * next field test can report exactly which code worked (or that
     * none did — which would implicate the NECext code VALUE for
     * this exact model, not the flow). The wake check is GET
     * /api/ping, which the TV answers WITHOUT a token, so an expired
     * pairing can never hide a successful wake. Nothing here depends
     * on pairing, on the token, or on any network state — the blaster
     * fires either way.
     *
     * One honest caveat: POWER is a toggle. If a code wakes the TV
     * but Wi-Fi has not rejoined when the ping runs, the sweep moves
     * on and the NEXT code would toggle the TV back off. The 4 s
     * wait is the mitigation; a longer wait would only delay the
     * sweep. If the field test ever reports "TV came on, then went
     * off again", that race — not the code value — is the cause.
     */
    private fun attemptIrWake() {
        val appContext = requireContext().applicationContext
        // v1.2.13: capture the activity on the UI thread — this loop
        // runs 12-15 s on a background thread, long past any tab
        // switch that detaches this fragment.
        val act = activity()
        Thread {
            var wokeIndex = -1
            for (index in irWakeIndex until SharpIrCodes.WAKE_CODES.size) {
                irWakeIndex = index
                val code = SharpIrCodes.WAKE_CODES[index]
                val sent = IrPower.transmit(appContext, code)
                Log.d(TAG, "IR wake: transmitting ${code.id} (${code.description}) -> sent=$sent")
                if (isAdded) act.showToast(act.getString(R.string.ir_sending_code, code.description))
                // The TV needs a moment to wake and rejoin Wi-Fi.
                try {
                    Thread.sleep(IR_WAKE_WAIT_MS)
                } catch (e: InterruptedException) {
                    irWakeInProgress = false
                    return@Thread
                }
                val client = act.makeClient()
                val awake = client != null && try {
                    // v1.4.3: a successful ping also learns the TV's
                    // installed version (for TV update notifications).
                    // v1.2.8: the same ping refreshes the version line
                    // under the connection card.
                    val pingJson = client.ping()
                    UpdateChecker.recordTvVersion(appContext, pingJson)
                    if (isAdded) act.updateTvVersionDisplay(pingJson)
                    true
                } catch (e: Exception) {
                    false
                }
                if (awake) {
                    wokeIndex = index
                    break
                }
            }
            act.runOnUiThread {
                if (!isAdded) {
                    irWakeInProgress = false
                    return@runOnUiThread
                }
                irWakeInProgress = false
                if (wokeIndex >= 0) {
                    IrPower.saveVariantIndex(requireContext(), wokeIndex)
                    Log.d(TAG, "IR wake: TV answered after ${SharpIrCodes.WAKE_CODES[wokeIndex].id}")
                    act.showToast(act.getString(R.string.ir_tv_awake))
                } else {
                    Log.d(TAG, "IR wake: exhausted all ${SharpIrCodes.WAKE_CODES.size} codes, TV never answered")
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.ir_wake_exhausted_title)
                        .setMessage(R.string.ir_wake_exhausted_message)
                        .setPositiveButton(R.string.dialog_ok, null)
                        .show()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ source picker

    /**
     * SOURCE: fetch GET /api/inputs and show a small picker; tapping
     * an input sends POST /api/inputs/switch. {"ok":false} (or a TV
     * without the endpoint) is a toast, never a crash — and it must
     * not flip the connection status, so no handleApiError() here.
     */
    private fun onSourceButton() {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        Thread {
            try {
                val inputs = client.getInputs()
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    if (inputs.isEmpty()) {
                        act.showToast(act.getString(R.string.source_empty))
                    } else {
                        showInputPicker(client, inputs)
                    }
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.showToast(act.getString(R.string.source_unsupported))
            }
        }.start()
    }

    private fun showInputPicker(client: TvClient, inputs: List<TvInput>) {
        val labels = inputs.map { it.label }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.source_title)
            .setItems(labels) { _, which ->
                val input = inputs[which]
                // v1.2.13: capture the activity on the UI thread
                // (this picker-item callback runs on it).
                val act = activity()
                Thread {
                    try {
                        // The real input id is sent — never the label.
                        // The OK toast is deliberately neutral
                        // (v1.2.8): on this Sharp, resolveActivity +
                        // no-throw does NOT prove the input switched,
                        // so it must never claim a completed switch.
                        when (client.switchInput(input.id)) {
                            InputSwitchResult.OK ->
                                if (isAdded) act.showToast(
                                    act.getString(R.string.source_switched, input.label)
                                )
                            InputSwitchResult.FALLBACK_OSD ->
                                // The TV opened its own source-picker
                                // OSD: the user picks the input there.
                                if (isAdded) act.showToast(
                                    act.getString(R.string.source_pick_on_tv)
                                )
                            InputSwitchResult.FAILED ->
                                if (isAdded) act.showToast(act.getString(R.string.source_failed))
                        }
                    } catch (e: Exception) {
                        if (!isAdded) return@Thread
                        act.showToast(act.getString(R.string.source_failed))
                    }
                }.start()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------ quick adapter

    private inner class QuickAdapter : RecyclerView.Adapter<QuickViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QuickViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_quick, parent, false)
            return QuickViewHolder(view)
        }

        override fun onBindViewHolder(holder: QuickViewHolder, position: Int) {
            holder.bind(quickApps[position])
        }

        override fun getItemCount(): Int = quickApps.size
    }

    private inner class QuickViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val iconView: ImageView = view.findViewById(R.id.quick_icon)
        private val labelText: TextView = view.findViewById(R.id.quick_label)

        fun bind(app: AppInfo) {
            labelText.text = app.label
            val client = activity().makeClient()
            if (client != null) {
                // v1.2.10: a white-background icon (YouTube, Netflix)
                // sits small and inset on a dark card — 14dp of dark
                // mat around it (see item_quick.xml + bg_quick_icon)
                // — so it reads as a logo on a dark tile, never as a
                // blank white box. The old 6dp padding on a 52dp view
                // let the white fill most of the tile.
                AppIconCache.load(
                    requireContext(), client, app.packageName, iconView,
                    centerCrop = false
                )
            }
            itemView.setOnClickListener { onQuickAppTapped(app) }
        }
    }
}
