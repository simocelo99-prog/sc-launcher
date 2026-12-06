package com.sc.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File

/**
 * Neon-styled in-app update dialog (v1.2) — the prompt, the visible
 * download progress, and the install hand-off.
 *
 * REMOTE-ONLY: every button is a focusable view with the glowing focus
 * frame; the dialog opens with "Update" focused; D-pad + OK + Back fully
 * operate it (Back = Later / cancel the download).
 *
 * HONEST LIMIT (shown in the dialog, never hidden): on stock Android the
 * app CANNOT install silently — the system installer always asks the user
 * to confirm Install once, and "Install unknown apps" must be granted
 * once. No root, no silent install is promised anywhere.
 *
 * Install flow: the APK is downloaded to the app cache dir and handed to
 * the system installer via FileProvider + ACTION_VIEW
 * (application/vnd.android.package-archive). If
 * canRequestPackageInstalls() is false (API 26+), a second Neon dialog
 * explains the one-time step and opens system settings
 * (ACTION_MANAGE_UNKNOWN_APP_SOURCES); when the user comes back,
 * [onActivityResult] re-checks and starts the install automatically.
 */
object UpdateDialog {

    const val REQUEST_UNKNOWN_SOURCES = 9001

    /** APK waiting for the unknown-sources permission after a settings round-trip. */
    private var pendingApk: File? = null

    /** Set when the update dialog is dismissed — cancels a running download. */
    private var downloadCancelled = false

    /**
     * [onLater] runs when the user presses "Later" (v1.3.6 — MainActivity
     * uses it to dismiss the home update badge for this version). It does
     * NOT run on Back or on a completed/cancelled download: Back leaves
     * the badge in place as the way back to the dialog.
     */
    fun showAvailable(
        activity: AppCompatActivity,
        info: UpdateChecker.UpdateInfo,
        onLater: (() -> Unit)? = null,
        // v1.4.7: fired when the dialog dismisses for ANY reason
        // (Later / Back / Update pressed and finished / download
        // aborted). MainActivity's launch check uses it to show the
        // update banner once the dialog is gone — the banner must
        // never stack under the dialog, so it waits for the dismiss.
        // Defaults to null: the badge and manual paths are unchanged.
        onDismiss: (() -> Unit)? = null
    ) {
        if (activity.isFinishing) return
        downloadCancelled = false
        val density = activity.resources.displayMetrics.density
        // v1.4.10 (item 9): the dialog is a menu surface — window and
        // text take the chosen bar color (dark text on a light pick);
        // unset keeps the exact v1.4.9 colors below.
        val barColor = Prefs(activity).barColor
        val textColor = Colors.menuTextColor(barColor)
        val mutedColor = Colors.menuMutedTextColor(barColor)
        val goldColor = Colors.menuGoldTextColor(barColor)

        // COMPACT (v1.3.2): tight, even spacing and a notes area sized
        // to its content — the old fixed 320dp notes box left a big
        // empty area under short notes. Nothing here has a fixed height
        // except the notes cap (see below).
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_available_title)
            setTextColor(textColor)
            textSize = 24f
            setPadding(8, 0, 8, 4)
        })
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_available_version, info.versionName)
            setTextColor(goldColor)
            textSize = 20f
            setPadding(8, 0, 8, 12)
        })
        // Release notes (scrollable when long).
        if (info.notes.isNotBlank()) {
            container.addView(TextView(activity).apply {
                text = activity.getString(R.string.updates_release_notes)
                setTextColor(mutedColor)
                textSize = 16f
                setPadding(8, 0, 8, 2)
            })
            val notesText = TextView(activity).apply {
                text = info.notes
                setTextColor(textColor)
                textSize = 17f
                setPadding(8, 0, 8, 8)
            }
            val scroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                isFocusable = true
                isFocusableInTouchMode = true
                addView(notesText)
            }
            // Size to the content instead of a fixed tall box: cap at
            // 320dp only when the notes are actually that long, so
            // long notes still scroll instead of pushing the dialog
            // off-screen. Runs after layout, when the text height is
            // known (before the first drawn frame in practice).
            val maxNotesHeight = (320 * density).toInt()
            scroll.post {
                if (notesText.height > maxNotesHeight) {
                    scroll.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, maxNotesHeight
                    )
                }
            }
            FocusHelper.attach(scroll, 12f)
            container.addView(scroll)
        }
        // Honest limit — always visible, never hidden (kept short).
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_honest_limit)
            setTextColor(mutedColor)
            textSize = 16f
            setPadding(8, 4, 8, 8)
        })

        // Progress view (hidden until Update is pressed).
        val progressLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(8, 0, 8, 8)
        }
        val progressText = TextView(activity).apply {
            text = activity.getString(R.string.updates_downloading, 0)
            setTextColor(textColor)
            textSize = 18f
            setPadding(0, 0, 0, 12)
        }
        val progressBar = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        progressLayout.addView(progressText)
        progressLayout.addView(progressBar)
        container.addView(progressLayout)

        // Buttons: Update (default focus) / Later.
        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val laterButton = TextView(activity).apply {
            text = activity.getString(R.string.updates_later_button)
            setTextColor(textColor)
            textSize = 20f
            setPadding(24, 14, 24, 14)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        FocusHelper.attach(laterButton, 12f)
        val updateButton = TextView(activity).apply {
            text = activity.getString(R.string.updates_update_button)
            setTextColor(goldColor)
            textSize = 20f
            setPadding(24, 14, 24, 14)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (12 * density).toInt() }
        }
        FocusHelper.attach(updateButton, 12f)
        buttonRow.addView(laterButton)
        buttonRow.addView(updateButton)
        container.addView(buttonRow)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setView(container)
            .create()
        val barBg = Colors.menuSurfaceBackground(activity, barColor, 24f)
        if (barBg != null) dialog.window?.setBackgroundDrawable(barBg)
        else dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)
        dialog.setOnDismissListener {
            downloadCancelled = true
            onDismiss?.invoke()
        }

        laterButton.setOnClickListener { onLater?.invoke(); dialog.dismiss() }
        // Shared progress reporting for both download paths.
        val onProgress: (Int) -> Unit = { pct ->
            if (pct >= 0) {
                progressBar.isIndeterminate = false
                progressBar.progress = pct
                progressText.text = activity.getString(R.string.updates_downloading, pct)
            } else {
                progressBar.isIndeterminate = true
            }
        }
        // Full APK download (the original v1.2 path) — also the
        // fallback whenever the delta path fails at any step.
        fun startFullDownload() {
            UpdateChecker.downloadApk(
                activity, info.downloadUrl,
                onProgress = onProgress,
                onDone = { file ->
                    dialog.dismiss()
                    if (file != null) {
                        installApk(activity, file)
                    } else if (!downloadCancelled) {
                        Toast.makeText(
                            activity, activity.getString(R.string.updates_download_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                },
                isCancelled = { downloadCancelled }
            )
        }
        // Delta update (v1.3.5): download the small patch, rebuild the
        // new APK from the installed one, verify its hash, install it.
        // ANY failure here falls back to the full APK download — the
        // update never fails just because the delta did.
        fun startDeltaUpdate() {
            val patchUrl = info.patchUrl
            val apkSha256 = info.apkSha256
            if (patchUrl == null || apkSha256 == null) {
                startFullDownload()
                return
            }
            UpdateChecker.downloadFile(
                activity, patchUrl, UpdateChecker.PATCH_FILE_NAME,
                onProgress = onProgress,
                onDone = { patchFile ->
                    if (patchFile == null) {
                        if (!downloadCancelled) startFullDownload()
                    } else {
                        // Rebuilding: indeterminate progress + preparing text.
                        progressBar.isIndeterminate = true
                        progressText.text = activity.getString(R.string.updates_preparing)
                        UpdateChecker.applyDeltaPatch(
                            activity, patchFile, apkSha256
                        ) { rebuilt ->
                            if (rebuilt != null && !downloadCancelled) {
                                dialog.dismiss()
                                installApk(activity, rebuilt)
                            } else if (rebuilt == null && !downloadCancelled) {
                                // Patch did not verify — delete the
                                // corrupt patch so it is never reused,
                                // then fall back to the full APK.
                                patchFile.delete()
                                progressBar.isIndeterminate = false
                                startFullDownload()
                            }
                        }
                    }
                },
                isCancelled = { downloadCancelled }
            )
        }
        updateButton.setOnClickListener {
            buttonRow.visibility = View.GONE
            progressLayout.visibility = View.VISIBLE
            if (info.patchUrl != null) startDeltaUpdate() else startFullDownload()
        }
        dialog.setOnShowListener { updateButton.requestFocus() }
        dialog.show()
    }

    /**
     * Forward from the hosting activity's onActivityResult. Returns true
     * when the request was the unknown-sources round-trip.
     */
    fun onActivityResult(activity: Activity, requestCode: Int): Boolean {
        if (requestCode != REQUEST_UNKNOWN_SOURCES) return false
        val apk = pendingApk ?: return true
        pendingApk = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            activity.packageManager.canRequestPackageInstalls()
        ) {
            fireInstall(activity, apk)
        } else {
            Toast.makeText(
                activity, activity.getString(R.string.updates_unknown_sources_denied),
                Toast.LENGTH_LONG
            ).show()
        }
        return true
    }

    private fun installApk(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingApk = apk
            showUnknownSourcesDialog(activity)
            return
        }
        fireInstall(activity, apk)
    }

    private fun fireInstall(activity: Activity, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity, "${activity.packageName}.fileprovider", apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                activity, activity.getString(R.string.updates_install_failed),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** One-time "Install unknown apps" step: explain, then open system settings. */
    private fun showUnknownSourcesDialog(activity: Activity) {
        // v1.4.10 (item 9): same bar-colored menu-surface treatment
        // as showAvailable above.
        val barColor = Prefs(activity).barColor
        val textColor = Colors.menuTextColor(barColor)
        val mutedColor = Colors.menuMutedTextColor(barColor)
        val goldColor = Colors.menuGoldTextColor(barColor)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_unknown_sources_title)
            setTextColor(textColor)
            textSize = 26f
            setPadding(8, 0, 8, 12)
        })
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_unknown_sources_note)
            setTextColor(mutedColor)
            textSize = 18f
            setPadding(8, 0, 8, 16)
        })
        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancelButton = TextView(activity).apply {
            text = activity.getString(R.string.cancel)
            setTextColor(textColor)
            textSize = 20f
            setPadding(32, 18, 32, 18)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        FocusHelper.attach(cancelButton, 12f)
        val density = activity.resources.displayMetrics.density
        val openButton = TextView(activity).apply {
            text = activity.getString(R.string.updates_open_settings)
            setTextColor(goldColor)
            textSize = 20f
            setPadding(32, 18, 32, 18)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (16 * density).toInt() }
        }
        FocusHelper.attach(openButton, 12f)
        buttonRow.addView(cancelButton)
        buttonRow.addView(openButton)
        container.addView(buttonRow)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setView(container)
            .create()
        val barBg = Colors.menuSurfaceBackground(activity, barColor, 24f)
        if (barBg != null) dialog.window?.setBackgroundDrawable(barBg)
        else dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)
        cancelButton.setOnClickListener { dialog.dismiss() }
        openButton.setOnClickListener {
            dialog.dismiss()
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivityForResult(intent, REQUEST_UNKNOWN_SOURCES)
            } catch (e: Exception) {
                Toast.makeText(
                    activity, activity.getString(R.string.toast_open_settings_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        dialog.setOnShowListener { openButton.requestFocus() }
        dialog.show()
    }
}
