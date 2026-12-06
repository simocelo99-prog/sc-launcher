package com.sc.launcher.remote

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Collections

/**
 * App management screen (professional, v1):
 *  - tap an app -> launches it on the TV IMMEDIATELY (see onAppTapped).
 *    No animation gates the request and no animation holds the UI thread;
 *    any animation is cosmetic only and the network call fires at once.
 *  - drag rows to reorder (ItemTouchHelper); up/down buttons as fallback.
 *  - star = favorite (shows in the TV Quick Access row).
 *  - hide/unhide (hidden apps stay listed here, dimmed, with an unhide option).
 *  - lock/unlock per app (padlock icon): a locked app asks for the parent PIN
 *    on the phone before it launches — same PIN as Kids Mode (default
 *    0000, changeable in Modes). A wrong PIN shows a clear error and the
 *    TV also prompts for the PIN on its own screen.
 *  - uninstall (v1.4.8): a VISIBLE red trash icon on every row —
 *    no longer edit-mode-only. Tap -> system-app + TV-version gates
 *    (see onUninstallTapped) -> phone confirmation dialog -> the TV
 *    shows its own confirmation dialog on its screen (the user
 *    confirms with the remote). The endpoint only confirms the TV
 *    accepted the request; the real outcome is the TV's own toast
 *    plus the app disappearing from this list on refresh.
 *  - default IPTV player / default video app pickers at the top.
 *
 * Icons (v1.3.8): the real icon from the TV (GET /api/apps/icon),
 * loaded lazily per visible row via AppIconCache — a neutral
 * placeholder tile until it arrives, never a fake brand tile.
 */
class AppsFragment : Fragment() {

    private lateinit var adapter: AppAdapter
    private lateinit var emptyText: TextView
    private lateinit var appsTitleText: TextView
    private lateinit var appsCounts: TextView
    private lateinit var iptvSpinner: Spinner
    private lateinit var videoSpinner: Spinner
    private lateinit var defaultsNote: TextView
    private lateinit var defaultsBody: View
    private lateinit var defaultsChevron: ImageView
    private var apps: MutableList<AppInfo> = ArrayList()
    private var editMode = false
    private var defaultsUiReady = false

    /** Collapsed/expanded state of the Default-apps card (v1.2.8):
     *  collapsed by default, persisted so it survives rotation and
     *  reopening. The dropdowns keep working while collapsed — they
     *  are only hidden, never removed. */
    private var defaultsExpanded = false

    companion object {
        private const val PREFS_NAME = "sc_launcher_settings"
        private const val KEY_DEFAULTS_EXPANDED = "defaults_expanded"

        /**
         * Uninstall needs the TV's REQUEST_DELETE_PACKAGES flow
         * (TV v1.4.2, versionCode 17). A TV older than that has no
         * /api/apps/uninstall route at all, so the tap must be
         * refused with an "update the TV first" message, never sent.
         */
        private const val MIN_TV_VERSION_CODE_FOR_UNINSTALL = 17

        /**
         * Delay before refreshing the list after an uninstall request
         * is sent: the user still has to confirm on the TV screen
         * with the remote, so an instant refresh would always show
         * the app as still there. 8 s covers a quick confirm; a slow
         * user just taps Refresh.
         */
        private const val UNINSTALL_REFRESH_DELAY_MS = 8000L

        /**
         * System-app gating (v1.4.8) — HEURISTIC ONLY, and deliberately
         * narrow, because neither side of the API reports it:
         *  - the phone's AppInfo (TvClient.kt) has no system flag, and
         *  - the TV's GET /api/apps (LauncherServer.appsJson) emits
         *    only package / label / order / hidden / favorite / locked.
         * TvClient.kt is read-only for this round, so the exact fix —
         * the TV emitting "system" from ApplicationInfo.FLAG_SYSTEM
         * and the phone parsing it — is still open for the TV side.
         * What IS certain on Android TV: AOSP packages (com.android.*)
         * and TV system components (com.google.android.tv*) are
         * system apps, plus the launcher / Play services packages
         * below. Netflix, YouTube and Prime Video are DELIBERATELY
         * NOT listed: on some TVs they are user-installed from the
         * Play Store (uninstallable), on others preinstalled system
         * apps — the phone cannot tell which, so the button stays and
         * the TV itself refuses with its own toast if it is a system
         * app. A wrongly hidden button would take uninstall away
         * from a user-installed app; a wrongly shown one only costs
         * one failed attempt with a clear TV-side message.
         */
        private val KNOWN_SYSTEM_PACKAGES = setOf(
            "com.google.android.tvlauncher",
            "com.google.android.leanbacklauncher",
            "com.google.android.gms",
            "com.google.android.gsf"
        )
        private val SYSTEM_PACKAGE_PREFIXES = listOf(
            "com.android.",
            "com.google.android.tv"
        )
    }

    /** Best-effort system-app test — see KNOWN_SYSTEM_PACKAGES. */
    private fun isSystemApp(packageName: String): Boolean {
        if (packageName in KNOWN_SYSTEM_PACKAGES) return true
        return SYSTEM_PACKAGE_PREFIXES.any { packageName.startsWith(it) }
    }

    private fun activity(): MainActivity = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_apps, container, false)
        emptyText = view.findViewById(R.id.apps_empty)
        appsTitleText = view.findViewById(R.id.apps_title_text)
        appsCounts = view.findViewById(R.id.apps_counts)
        iptvSpinner = view.findViewById(R.id.spinner_iptv)
        videoSpinner = view.findViewById(R.id.spinner_video)
        defaultsNote = view.findViewById(R.id.defaults_note)
        defaultsBody = view.findViewById(R.id.defaults_body)
        defaultsChevron = view.findViewById(R.id.defaults_chevron)

        // Default-apps card (v1.2.8): collapsed by default — tap the
        // header to expand/collapse. State persists across rotation
        // and reopening; the dropdowns work either way.
        defaultsExpanded = requireContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DEFAULTS_EXPANDED, false)
        applyDefaultsCardState()
        view.findViewById<View>(R.id.defaults_header).setOnClickListener {
            defaultsExpanded = !defaultsExpanded
            requireContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_DEFAULTS_EXPANDED, defaultsExpanded).apply()
            applyDefaultsCardState()
        }

        val recycler = view.findViewById<RecyclerView>(R.id.apps_recycler)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        adapter = AppAdapter()
        recycler.adapter = adapter

        // Drag-to-reorder: long-press a row (or its drag handle) to drag it.
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                Collections.swap(apps, from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun isLongPressDragEnabled(): Boolean = true

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                postOrder()
            }
        })
        touchHelper.attachToRecyclerView(recycler)

        view.findViewById<Button>(R.id.btn_edit).setOnClickListener { button ->
            editMode = !editMode
            (button as Button).text =
                if (editMode) getString(R.string.done) else getString(R.string.edit)
            adapter.notifyDataSetChanged()
        }
        view.findViewById<Button>(R.id.btn_refresh_apps).setOnClickListener { refresh() }

        // Luxury title (mock): "Apps on the TV" with "TV" in gold.
        val title = getString(R.string.apps_title)
        val spannable = SpannableString(title)
        val tvStart = title.indexOf("TV")
        if (tvStart >= 0) {
            spannable.setSpan(
                ForegroundColorSpan(requireContext().getColor(R.color.gold)),
                tvStart, tvStart + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        appsTitleText.text = spannable
        return view
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    /** Show/hide the Default-apps body + point the chevron. */
    private fun applyDefaultsCardState() {
        defaultsBody.visibility = if (defaultsExpanded) View.VISIBLE else View.GONE
        defaultsChevron.setImageResource(
            if (defaultsExpanded) R.drawable.ic_chevron_up
            else R.drawable.ic_chevron_down
        )
    }

    // ------------------------------------------------------------ data load

    private fun refresh() {
        // v1.2.13: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            // Silent no-op when not connected (v1.2.4): the top
            // connection card is the single visible state.
            return
        }
        Thread {
            try {
                val loaded = client.getApps()
                val defaults = try {
                    client.getDefaults()
                } catch (e: Exception) {
                    Defaults(null, null)
                }
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    apps.clear()
                    apps.addAll(loaded)
                    adapter.notifyDataSetChanged()
                    emptyText.visibility = if (apps.isEmpty()) View.VISIBLE else View.GONE
                    // Counts line (mock): "14 apps • 3 hidden • 4 favorites".
                    appsCounts.text = act.getString(
                        R.string.apps_counts,
                        apps.size,
                        apps.count { it.hidden },
                        apps.count { it.favorite }
                    )
                    setupDefaultsSpinners(defaults)
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.load_failed))
            }
        }.start()
    }

    // ------------------------------------------------------------- defaults

    private fun setupDefaultsSpinners(defaults: Defaults) {
        defaultsUiReady = false
        val labels = ArrayList<String>()
        val packages = ArrayList<String?>()
        labels.add(getString(R.string.none))
        packages.add(null)
        for (app in apps) {
            labels.add(app.label)
            packages.add(app.packageName)
        }
        val spinnerAdapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, labels
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        iptvSpinner.adapter = spinnerAdapter
        videoSpinner.adapter = spinnerAdapter
        iptvSpinner.setSelection(indexOfPackage(packages, defaults.iptv))
        videoSpinner.setSelection(indexOfPackage(packages, defaults.video))
        iptvSpinner.onItemSelectedListener = defaultSelectedListener("iptv", packages)
        videoSpinner.onItemSelectedListener = defaultSelectedListener("video", packages)
        defaultsNote.text = getString(R.string.defaults_note)
        // Ignore the selection events fired by the setup itself.
        iptvSpinner.post { defaultsUiReady = true }
    }

    private fun indexOfPackage(packages: List<String?>, target: String?): Int {
        if (target == null) return 0
        val index = packages.indexOf(target)
        return if (index < 0) 0 else index
    }

    private fun defaultSelectedListener(
        action: String,
        packages: List<String?>
    ): AdapterView.OnItemSelectedListener {
        return object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>, view: View?, position: Int, id: Long
            ) {
                if (!defaultsUiReady) return
                val pkg = packages[position]
                // v1.2.13: capture the activity on the UI thread.
                val act = activity()
                val client = act.makeClient() ?: return
                Thread {
                    try {
                        if (pkg == null) client.clearDefault(action) else client.setDefault(action, pkg)
                        if (isAdded) act.showToast(act.getString(R.string.default_saved))
                    } catch (e: Exception) {
                        if (!isAdded) return@Thread
                        act.handleApiError(e)
                        act.showToast(act.getString(R.string.save_failed))
                    }
                }.start()
            }

            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    // -------------------------------------------------------------- actions

    /**
     * INSTANT LAUNCH (firm v1 constraint): the launch command is sent the
     * moment the row is tapped. No animation, no delay, nothing runs on the
     * UI thread — the background thread is started directly from the tap.
     * Exception: a PIN-locked app asks for the parent PIN first — the TV
     * would refuse the launch without it.
     */
    private fun onAppTapped(app: AppInfo) {
        if (app.locked) {
            promptPinAndLaunch(app)
            return
        }
        launchApp(app, pin = null)
    }

    /** Sends the launch (with an optional PIN) and handles PIN failures. */
    private fun launchApp(app: AppInfo, pin: String?) {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            // Silent no-op when not connected (v1.2.4): the top
            // connection card is the single visible state.
            return
        }
        Thread {
            try {
                when (client.launchDetailed(app.packageName, pin)) {
                    LaunchResult.OK -> {
                        // Launched on the TV.
                    }
                    LaunchResult.PIN_REQUIRED -> act.runOnUiThread {
                        if (isAdded) showPinLaunchError(app, act.getString(R.string.lock_pin_required))
                    }
                    LaunchResult.WRONG_PIN -> act.runOnUiThread {
                        if (isAdded) showPinLaunchError(app, act.getString(R.string.wrong_pin))
                    }
                    LaunchResult.FAILED -> {
                        if (isAdded) act.showToast(act.getString(R.string.launch_failed))
                    }
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.launch_failed))
            }
        }.start()
    }

    /** PIN prompt for a locked app; the PIN is sent with the launch. */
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
                launchApp(app, pin)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Wrong/missing PIN: clear error, a retry, and the on-TV prompt note. */
    private fun showPinLaunchError(app: AppInfo, message: String) {
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.locked_app_title, app.label))
            .setMessage(getString(R.string.lock_pin_error, message))
            .setPositiveButton(R.string.try_again) { _, _ -> promptPinAndLaunch(app) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Lock/unlock one app (POST /api/apps/lock). */
    private fun toggleLocked(app: AppInfo) {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        val newValue = !app.locked
        Thread {
            try {
                client.setLocked(app.packageName, newValue)
                app.locked = newValue
                act.runOnUiThread { if (isAdded) adapter.notifyDataSetChanged() }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    private fun toggleFavorite(app: AppInfo) {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        val newValue = !app.favorite
        Thread {
            try {
                client.setFavorite(app.packageName, newValue)
                app.favorite = newValue
                act.runOnUiThread { if (isAdded) adapter.notifyDataSetChanged() }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    private fun toggleHidden(app: AppInfo) {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        val newValue = !app.hidden
        Thread {
            try {
                client.setHidden(app.packageName, newValue)
                app.hidden = newValue
                act.runOnUiThread { if (isAdded) adapter.notifyDataSetChanged() }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    private fun moveApp(app: AppInfo, delta: Int) {
        val from = apps.indexOf(app)
        val to = from + delta
        if (from < 0 || to < 0 || to >= apps.size) return
        Collections.swap(apps, from, to)
        adapter.notifyItemMoved(from, to)
        postOrder()
    }

    private fun postOrder() {
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        val order = apps.map { it.packageName }
        Thread {
            try {
                client.setOrder(order)
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    /**
     * VISIBLE UNINSTALL (v1.4.8) — the trash icon on every row.
     * Gates, in order, before anything is sent:
     *  1. System app (heuristic, see [isSystemApp]) -> an info dialog
     *     explaining it cannot be uninstalled (hide it instead). The
     *     request is never sent for a system app.
     *  2. TV too old (versionCode < 17) -> an "update the TV first"
     *     dialog. The version comes from the stored /api/ping value
     *     (UpdateChecker.getLastKnownTvVersionCode); when it is
     *     unknown or older than the gate, a LIVE ping is tried so a
     *     TV updated since the last ping is not wrongly refused.
     *     A ping that answers but reports no versionCode at all is an
     *     old TV (fields added in TV v1.4.3) -> refused as too old.
     *     A ping that FAILS is a connection problem, not a version
     *     problem, so it reports the connection error instead.
     *     KNOWN GAP: a TV on exactly v1.4.2 supports uninstall but its
     *     ping carries no versionCode (fields added in v1.4.3), so it
     *     is asked to update — a safe instruction, just unnecessary.
     *  3. Otherwise -> the phone confirmation dialog ([confirmUninstall]).
     */
    private fun onUninstallTapped(app: AppInfo) {
        if (isSystemApp(app.packageName)) {
            showSystemAppInfo(app)
            return
        }
        // v1.2.13: capture the activity on the UI thread.
        val act = activity()
        val client = act.makeClient() ?: return
        Thread {
            try {
                val code = resolveTvVersionCode(client, act)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    if (code == null || code < MIN_TV_VERSION_CODE_FOR_UNINSTALL) {
                        showTvTooOldForUninstall()
                    } else {
                        confirmUninstall(app)
                    }
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    /**
     * The TV's installed versionCode, or null when the TV does not
     * report one. Stored value first (>= gate returns at once — a TV
     * never downgrades); otherwise a live ping, recorded for later
     * via UpdateChecker.recordTvVersion, so the next tap is instant.
     * Throws when the ping itself fails (unreachable TV).
     * v1.2.13: takes the Context as a parameter — this runs on a
     * background thread, where requireContext() throws if detached.
     */
    private fun resolveTvVersionCode(client: TvClient, context: Context): Int? {
        val stored = UpdateChecker.getLastKnownTvVersionCode(context)
        if (stored >= MIN_TV_VERSION_CODE_FOR_UNINSTALL) return stored
        val pingJson = client.ping()
        UpdateChecker.recordTvVersion(context, pingJson)
        val live = pingJson.optInt("versionCode", -1)
        return if (live > 0) live else null
    }

    /** System app: no uninstall — explain why, and point at Hide. */
    private fun showSystemAppInfo(app: AppInfo) {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.uninstall_system_title)
            .setMessage(getString(R.string.uninstall_system_message, app.label))
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    /** TV too old for phone uninstall — update the TV first. */
    private fun showTvTooOldForUninstall() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.uninstall_tv_too_old_title)
            .setMessage(R.string.uninstall_tv_too_old_message)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    private fun confirmUninstall(app: AppInfo) {
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.uninstall_title, app.label))
            .setMessage(R.string.uninstall_message)
            .setPositiveButton(R.string.uninstall) { _, _ ->
                // v1.2.13: capture the activity on the UI thread
                // (this dialog-button callback runs on it).
                val act = activity()
                val client = act.makeClient() ?: return@setPositiveButton
                Thread {
                    try {
                        // HONEST LIMIT: POST /api/apps/uninstall always
                        // answers {"ok":true} (LauncherServer fires the
                        // flow and returns at once), so `sent` only
                        // means the TV server ACCEPTED the request — it
                        // is NOT proof the app was uninstalled. The
                        // real outcome is the TV's own toast (success /
                        // cancelled / failed, from AppRepository) plus
                        // the app disappearing from this list on the
                        // delayed refresh below. The toast therefore
                        // says "requested — confirm it on the TV" and
                        // never claims success.
                        val sent = client.requestUninstall(app.packageName)
                        if (!sent) {
                            if (!isAdded) return@Thread
                            act.showToast(act.getString(R.string.uninstall_failed))
                            return@Thread
                        }
                        if (isAdded) act.showToast(act.getString(R.string.uninstall_sent))
                        // The list refreshes after the user confirms on the TV.
                        Thread.sleep(UNINSTALL_REFRESH_DELAY_MS)
                        // v1.2.13: refresh() must run on the UI thread
                        // (it captures the activity up front) — never
                        // call it straight from this background thread.
                        act.runOnUiThread { if (isAdded) refresh() }
                    } catch (e: Exception) {
                        if (!isAdded) return@Thread
                        act.handleApiError(e)
                        act.showToast(act.getString(R.string.uninstall_failed))
                    }
                }.start()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // -------------------------------------------------------------- adapter

    private inner class AppAdapter : RecyclerView.Adapter<AppViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app, parent, false)
            return AppViewHolder(view)
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
            holder.bind(apps[position])
        }

        override fun getItemCount(): Int = apps.size
    }

    private inner class AppViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val iconView: ImageView = view.findViewById(R.id.app_icon)
        private val labelText: TextView = view.findViewById(R.id.app_label)
        private val packageText: TextView = view.findViewById(R.id.app_package)
        private val starButton: ImageButton = view.findViewById(R.id.btn_favorite)
        private val lockButton: ImageButton = view.findViewById(R.id.btn_lock)
        private val hideButton: Button = view.findViewById(R.id.btn_hide)
        private val upButton: Button = view.findViewById(R.id.btn_up)
        private val downButton: Button = view.findViewById(R.id.btn_down)
        // v1.4.8: uninstall is a VISIBLE trash icon on the main row
        // (was an edit-mode-only text button in the edit row below).
        private val uninstallButton: ImageButton = view.findViewById(R.id.btn_uninstall)
        // System apps get this muted tag in the trash icon's place.
        private val systemTag: TextView = view.findViewById(R.id.system_tag)

        fun bind(app: AppInfo) {
            labelText.text = app.label
            packageText.text = app.packageName
            // Real icon from the TV, loaded lazily (placeholder until
            // it arrives — see AppIconCache). Never a fake brand tile.
            val client = activity().makeClient()
            if (client != null) {
                AppIconCache.load(requireContext(), client, app.packageName, iconView)
            }
            // Favorite: gold filled star + gold card border.
            // (v1.2.7: the FAVORITE tag pill is gone — the star and
            // the border carry the state, so the row stays compact.)
            starButton.setImageResource(
                if (app.favorite) R.drawable.ic_star else R.drawable.ic_star_outline
            )
            // Locked: gold padlock (no LOCKED tag pill since v1.2.7 —
            // the closed gold padlock carries the state).
            lockButton.setImageResource(
                if (app.locked) R.drawable.ic_lock else R.drawable.ic_lock_open
            )
            lockButton.setColorFilter(
                requireContext().getColor(
                    if (app.locked) R.color.gold_light else R.color.muted
                )
            )
            itemView.setBackgroundResource(
                if (app.favorite) R.drawable.bg_card_luxury_fav
                else R.drawable.bg_card_luxury
            )
            hideButton.text =
                if (app.hidden) getString(R.string.unhide) else getString(R.string.hide)
            // Hidden apps stay listed here, dimmed, so they can be unhidden.
            itemView.alpha = if (app.hidden) 0.55f else 1.0f

            val editVisible = if (editMode) View.VISIBLE else View.GONE
            upButton.visibility = editVisible
            downButton.visibility = editVisible
            // v1.4.8: uninstall is ALWAYS visible — never gated on edit
            // mode. System apps show the muted "System" tag instead of
            // the trash icon (tap the tag for why it can't be removed).
            val systemApp = isSystemApp(app.packageName)
            uninstallButton.visibility = if (systemApp) View.GONE else View.VISIBLE
            systemTag.visibility = if (systemApp) View.VISIBLE else View.GONE

            // Tap = launch, but only outside edit mode (in edit mode taps
            // must not fire a launch while the user is rearranging).
            itemView.setOnClickListener {
                if (!editMode) onAppTapped(app)
            }
            itemView.setOnLongClickListener {
                if (!editMode) {
                    editMode = true
                    adapter.notifyDataSetChanged()
                    activity().showToast(getString(R.string.edit_mode_hint))
                }
                true
            }
            starButton.setOnClickListener { toggleFavorite(app) }
            lockButton.setOnClickListener { toggleLocked(app) }
            hideButton.setOnClickListener { toggleHidden(app) }
            upButton.setOnClickListener { moveApp(app, -1) }
            downButton.setOnClickListener { moveApp(app, 1) }
            uninstallButton.setOnClickListener { onUninstallTapped(app) }
            systemTag.setOnClickListener { showSystemAppInfo(app) }
        }
    }
}
