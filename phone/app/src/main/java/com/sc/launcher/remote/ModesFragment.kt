package com.sc.launcher.remote

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment

/**
 * SC Kids Mode + SC Performance Mode (GET/POST /api/modes):
 *
 * Kids Mode — toggle on/off from the phone; pick the allowed kids apps
 * (checklist of the TV's apps, GET/POST /api/kids/apps); change the PIN
 * (POST /api/kids/pin {"current","new"}). Turning Kids Mode OFF from the
 * phone REQUIRES the PIN: the phone prompts for it and sends it with the
 * request; a wrong PIN comes back HTTP 403 {"ok":false,"error":"wrong_pin"}
 * and shows a clear error. Default PIN is 0000 until changed.
 *
 * Performance Mode — a simple toggle (on = reduce/disable animations,
 * disable glow/blur, force a static background, reduce memory on the TV).
 *
 * The current state of both modes is loaded when the screen opens and
 * shown clearly at the top.
 */
class ModesFragment : Fragment() {

    private lateinit var stateText: TextView
    private lateinit var kidsSwitch: Switch
    private lateinit var performanceSwitch: Switch
    private lateinit var kidsList: ListView
    private lateinit var kidsNote: TextView

    private var apps: List<AppInfo> = emptyList()
    private var allowedPackages: MutableSet<String> = HashSet()
    private var switchesReady = false
    private var kidsOn = false

    private fun activity(): MainActivity = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_modes, container, false)
        stateText = view.findViewById(R.id.modes_state)
        kidsSwitch = view.findViewById(R.id.switch_kids)
        performanceSwitch = view.findViewById(R.id.switch_performance)
        kidsList = view.findViewById(R.id.kids_apps_list)
        kidsNote = view.findViewById(R.id.kids_note)
        kidsNote.text = getString(R.string.kids_pin_default_note)

        kidsSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!switchesReady) return@setOnCheckedChangeListener
            if (isChecked) setKidsMode(true, pin = null) else promptPinToTurnKidsOff()
        }
        performanceSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!switchesReady) return@setOnCheckedChangeListener
            setPerformanceMode(isChecked)
        }
        view.findViewById<Button>(R.id.btn_save_kids_apps).setOnClickListener { saveAllowedApps() }
        view.findViewById<Button>(R.id.btn_change_pin).setOnClickListener { showChangePinDialog() }
        view.findViewById<Button>(R.id.btn_refresh_modes).setOnClickListener { refresh() }
        return view
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            stateText.visibility = View.GONE
            return
        }
        stateText.visibility = View.VISIBLE
        stateText.text = getString(R.string.loading)
        Thread {
            try {
                val modes = client.getModes()
                val loadedApps = client.getApps()
                val allowed = client.getKidsAllowedApps()
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    switchesReady = false
                    kidsOn = modes.kids
                    kidsSwitch.isChecked = modes.kids
                    performanceSwitch.isChecked = modes.performance
                    apps = loadedApps
                    allowedPackages.clear()
                    allowedPackages.addAll(allowed)
                    val labels = loadedApps.map { it.label }
                    val listAdapter = ArrayAdapter(
                        requireContext(),
                        android.R.layout.simple_list_item_multiple_choice,
                        labels
                    )
                    kidsList.adapter = listAdapter
                    kidsList.choiceMode = ListView.CHOICE_MODE_MULTIPLE
                    for (i in loadedApps.indices) {
                        kidsList.setItemChecked(i, allowedPackages.contains(loadedApps[i].packageName))
                    }
                    updateStateText(modes)
                    switchesReady = true
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (isAdded) stateText.text = act.getString(R.string.load_failed)
                }
            }
        }.start()
    }

    private fun updateStateText(modes: Modes) {
        stateText.text = getString(
            R.string.modes_state,
            if (modes.kids) getString(R.string.on) else getString(R.string.off),
            if (modes.performance) getString(R.string.on) else getString(R.string.off)
        )
    }

    // ------------------------------------------------------------- kids mode

    private fun setKidsMode(enabled: Boolean, pin: String?) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            revertKidsSwitch()
            return
        }
        Thread {
            try {
                client.setModes(kids = enabled, pin = pin)
                kidsOn = enabled
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    updateStateText(Modes(kidsOn, performanceSwitch.isChecked))
                    act.showToast(
                        act.getString(if (enabled) R.string.kids_on else R.string.kids_off)
                    )
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                val wrongPin = (e.message ?: "").contains("403") ||
                    (e.message ?: "").contains("wrong_pin")
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    revertKidsSwitch()
                    act.showToast(
                        act.getString(if (wrongPin) R.string.wrong_pin else R.string.save_failed)
                    )
                }
            }
        }.start()
    }

    private fun revertKidsSwitch() {
        switchesReady = false
        kidsSwitch.isChecked = kidsOn
        switchesReady = true
    }

    /** Turning Kids Mode OFF requires the PIN — prompt for it first. */
    private fun promptPinToTurnKidsOff() {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.pin_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.kids_pin_title)
            .setMessage(R.string.kids_pin_exit_message)
            .setView(input)
            .setPositiveButton(R.string.turn_off) { _, _ ->
                // v1.2.14: the dialog outlives this fragment if the user
                // switches tabs while it is open — requireActivity()
                // throws once detached, so bail out first.
                if (!isAdded) return@setPositiveButton
                val pin = input.text.toString().trim()
                if (pin.length != 4) {
                    revertKidsSwitch()
                    activity().showToast(getString(R.string.pin_invalid))
                    return@setPositiveButton
                }
                setKidsMode(false, pin)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> revertKidsSwitch() }
            .setOnCancelListener { revertKidsSwitch() }
            .show()
    }

    private fun saveAllowedApps() {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient() ?: return
        val selected = ArrayList<String>()
        for (i in apps.indices) {
            if (kidsList.isItemChecked(i)) selected.add(apps[i].packageName)
        }
        Thread {
            try {
                client.setKidsAllowedApps(selected)
                allowedPackages.clear()
                allowedPackages.addAll(selected)
                // v1.2.14: was activity().showToast(getString(...))
                // straight from this background thread — same
                // detach crash as AppsFragment.refresh().
                if (isAdded) act.showToast(act.getString(R.string.kids_apps_saved))
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    private fun showChangePinDialog() {
        val layout = LayoutInflater.from(requireContext())
            .inflate(R.layout.dialog_change_pin, null)
        val currentInput: EditText = layout.findViewById(R.id.pin_current)
        val newInput: EditText = layout.findViewById(R.id.pin_new)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.change_pin_title)
            .setView(layout)
            .setPositiveButton(R.string.change_pin) { _, _ ->
                // v1.2.14: the dialog outlives this fragment if the user
                // switches tabs while it is open — requireActivity()
                // throws once detached, so bail out first.
                if (!isAdded) return@setPositiveButton
                val current = currentInput.text.toString().trim()
                val newPin = newInput.text.toString().trim()
                if (current.length != 4 || newPin.length != 4) {
                    activity().showToast(getString(R.string.pin_invalid))
                    return@setPositiveButton
                }
                // v1.2.14: capture the activity on the UI thread
                // (this dialog-button callback runs on it) BEFORE the
                // background Thread — requireActivity() after a tab
                // switch detaches this fragment throws
                // IllegalStateException.
                val act = activity()
                val client = act.makeClient() ?: return@setPositiveButton
                Thread {
                    try {
                        client.changeKidsPin(current, newPin)
                        if (isAdded) act.showToast(act.getString(R.string.pin_changed))
                    } catch (e: Exception) {
                        if (!isAdded) return@Thread
                        val wrongPin = (e.message ?: "").contains("403") ||
                            (e.message ?: "").contains("wrong_pin")
                        act.showToast(
                            act.getString(if (wrongPin) R.string.wrong_pin else R.string.save_failed)
                        )
                    }
                }.start()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------- performance mode

    private fun setPerformanceMode(enabled: Boolean) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient() ?: return
        Thread {
            try {
                client.setModes(performance = enabled)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    updateStateText(Modes(kidsSwitch.isChecked, enabled))
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    switchesReady = false
                    performanceSwitch.isChecked = !enabled
                    switchesReady = true
                }
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }
}
