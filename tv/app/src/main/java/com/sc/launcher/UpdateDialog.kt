package com.sc.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/**
 * Neon-styled in-app update dialog (v1.2; compact card redesign
 * v1.4.25) — the prompt, the visible download progress, and the
 * install hand-off.
 *
 * REMOTE-ONLY: every button is a focusable view with the glowing focus
 * frame; the dialog opens with "Update" focused; D-pad + OK + Back fully
 * operate it (Back = Later / cancel the download). Per Mostafa's
 * v1.4.25 correction, ONE card shows every detail at once: the progress
 * bar (0% before the download starts) and both buttons stay visible in
 * every state; while downloading, Update is disabled/dimmed and focus
 * sits on Later so cancelling is one press.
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
        // v1.4.10 (item 9): the dialog is a menu surface — window and
        // text take the chosen bar color (dark text on a light pick).
        // v1.4.25: unset uses the approved mock's Quick Control navy /
        // gold / muted palette; a picked bar color still recolors the
        // whole card through the same Colors helpers.
        val barColor = Prefs(activity).barColor
        val textColor = Colors.menuTextColor(barColor)
        val mutedColor = Colors.menuMutedTextColor(barColor)
        val goldColor = Colors.menuGoldTextColor(barColor)
        val displayGold = if (barColor == Colors.DEFAULT) QcRows.GOLD else goldColor
        val displayMuted = if (barColor == Colors.DEFAULT) QcRows.MUTED else mutedColor
        val notesTextColor = if (barColor == Colors.DEFAULT) QcRows.LIGHT else textColor
        val progressAccent =
            if (barColor != Colors.DEFAULT && Colors.isLight(barColor)) {
                Color.parseColor("#0369A1")
            } else {
                QcRows.SKY
            }

        // Compact centered card (approved v1.4.25 mock): ~57% of the
        // screen width (set on the window in configureDialog), height
        // hugs the content, and every detail is visible at once.
        val container = createCardContainer(activity)
        addHeader(
            container, activity,
            activity.getString(R.string.updates_available_title), textColor
        )
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_available_version, info.versionName)
            setTextColor(displayGold)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 26f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = QcRows.pxI(activity, 74f)
                topMargin = QcRows.pxI(activity, 14f)
            }
        })
        addDivider(container, activity, displayGold)
        // Release notes (scrollable when long) in a slim contained box.
        // v1.4.25 root-cause fix: the old ScrollView was focusable with
        // FocusHelper.attach(), so focus painted its whole MATCH_PARENT
        // area with the bright focused fill — the giant empty blue box
        // in Mostafa's photo. The box now keeps ONE constant subtle
        // fill in every state; focus only strengthens its thin border
        // (plus the usual move blip), never the fill.
        if (info.notes.isNotBlank()) {
            val notesLabel = activity.getString(R.string.updates_release_notes)
            val arabicLabel = notesLabel.any { it in '\u0600'..'\u06FF' }
            container.addView(TextView(activity).apply {
                // Mock label is tracked-out caps; Arabic must keep its
                // joined letterforms, so no letter-spacing there.
                text = if (arabicLabel) notesLabel else notesLabel.uppercase(Locale.ROOT)
                setTextColor(displayGold)
                typeface = Typeface.DEFAULT_BOLD
                setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 16f))
                if (!arabicLabel) letterSpacing = 0.19f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = QcRows.pxI(activity, 12f) }
            })
            val notesText = TextView(activity).apply {
                text = info.notes
                setTextColor(notesTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 25f))
                setLineSpacing(0f, 1.35f)
                setPadding(
                    QcRows.pxI(activity, 22f), QcRows.pxI(activity, 18f),
                    QcRows.pxI(activity, 22f), QcRows.pxI(activity, 18f)
                )
            }
            val scroll = ScrollView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                isFocusable = true
                isFocusableInTouchMode = true
                addView(notesText)
            }
            val notesBox = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                background = notesBackground(activity, focused = false, textColor)
                addView(scroll)
            }
            scroll.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
                notesBox.background = notesBackground(activity, focused, textColor)
                if (focused) ToneSounds.play(v.context, ToneSounds.Action.MOVE)
            }
            // Height hugs short notes; cap long notes (240 mock px) so
            // they scroll inside the slim box instead of pushing the
            // card off-screen. Runs after layout, when the text height
            // is known (before the first drawn frame in practice).
            val maxNotesHeight = QcRows.pxI(activity, 240f)
            scroll.post {
                if (notesText.height > maxNotesHeight) {
                    notesBox.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, maxNotesHeight
                    )
                    scroll.layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, maxNotesHeight
                    )
                }
            }
            container.addView(notesBox)
        }
        // Honest limit — always visible, never hidden (kept short).
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_honest_limit)
            setTextColor(displayMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 19f))
            setLineSpacing(0f, 1.4f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = QcRows.pxI(activity, 20f) }
        })

        // Progress — visible from the start at 0% (v1.4.25 combined
        // card: progress AND buttons together, exactly like the mock).
        val progressLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = QcRows.pxI(activity, 26f) }
        }
        val progressText = TextView(activity).apply {
            setTextColor(textColor)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 23f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = QcRows.pxI(activity, 12f) }
        }
        // Exact existing string; only the "NN%" part takes the sky
        // accent, as in the mock.
        fun setProgressText(pct: Int) {
            val raw = activity.getString(R.string.updates_downloading, pct)
            val token = pct.toString()
            val start = raw.lastIndexOf(token)
            if (start < 0) {
                progressText.text = raw
                return
            }
            var end = start + token.length
            if (end < raw.length && raw[end] == '%') end++
            progressText.text = SpannableString(raw).apply {
                setSpan(
                    ForegroundColorSpan(progressAccent), start, end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        setProgressText(0)
        val progressBar = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            progressDrawable = makeProgressDrawable(activity, textColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                QcRows.pxI(activity, 10f)
            )
        }
        progressLayout.addView(progressText)
        progressLayout.addView(progressBar)
        container.addView(progressLayout)

        // Buttons: Later / Update (code order, right-aligned, Update
        // focused first). They stay visible during the download.
        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = QcRows.pxI(activity, 32f) }
        }
        val laterButton = makeDialogButton(
            activity, activity.getString(R.string.updates_later_button),
            notesTextColor, barColor, textColor
        )
        val updateButton = makeDialogButton(
            activity, activity.getString(R.string.updates_update_button),
            displayGold, barColor, textColor
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = QcRows.pxI(activity, 18f) }
        }
        buttonRow.addView(laterButton)
        buttonRow.addView(updateButton)
        container.addView(buttonRow)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setView(container)
            .create()
        configureDialog(dialog, activity, barColor, updateButton)
        dialog.setOnDismissListener {
            downloadCancelled = true
            onDismiss?.invoke()
        }

        // Combined-card state (v1.4.25): buttons and progress are
        // always visible together. While downloading, Update is
        // disabled + dimmed (cannot be pressed again) and focus sits
        // on Later, so cancelling is one press; Later then cancels
        // exactly like Back during a download (dismiss only — onLater
        // does NOT run, so the update badge stays).
        var downloading = false
        fun setDownloading(active: Boolean) {
            downloading = active
            updateButton.isEnabled = !active
            updateButton.isFocusable = !active
            updateButton.isFocusableInTouchMode = !active
            updateButton.alpha = if (active) 0.45f else 1f
            if (dialog.isShowing) {
                if (active) laterButton.requestFocus() else updateButton.requestFocus()
            }
        }
        fun resetProgress() {
            progressBar.isIndeterminate = false
            progressBar.progress = 0
            setProgressText(0)
        }
        // Download failure: keep the card open, reset to 0%, re-enable
        // Update for a retry, keep the existing error toast.
        fun onDownloadFailed() {
            if (downloadCancelled || !dialog.isShowing) return
            resetProgress()
            setDownloading(false)
            Toast.makeText(
                activity, activity.getString(R.string.updates_download_failed),
                Toast.LENGTH_LONG
            ).show()
        }
        laterButton.setOnClickListener {
            if (!downloading) onLater?.invoke()
            dialog.dismiss()
        }
        // Shared progress reporting for both download paths.
        val onProgress: (Int) -> Unit = { pct ->
            if (pct >= 0) {
                progressBar.isIndeterminate = false
                progressBar.progress = pct
                setProgressText(pct)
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
                    if (file != null && !downloadCancelled) {
                        dialog.dismiss()
                        installApk(activity, file)
                    } else if (file == null) {
                        onDownloadFailed()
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
                        if (!downloadCancelled) {
                            // Delta download failed — restart cleanly at
                            // 0% on the full-APK path, buttons unchanged.
                            resetProgress()
                            startFullDownload()
                        }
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
                                // then fall back to the full APK from 0%.
                                patchFile.delete()
                                resetProgress()
                                startFullDownload()
                            }
                        }
                    }
                },
                isCancelled = { downloadCancelled }
            )
        }
        updateButton.setOnClickListener {
            if (downloading) return@setOnClickListener
            setDownloading(true)
            if (info.patchUrl != null) startDeltaUpdate() else startFullDownload()
        }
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
        // Same compact card + bar-colored menu-surface treatment as
        // showAvailable above (v1.4.25 styling; strings and behavior
        // unchanged).
        val barColor = Prefs(activity).barColor
        val textColor = Colors.menuTextColor(barColor)
        val goldColor = Colors.menuGoldTextColor(barColor)
        val displayGold = if (barColor == Colors.DEFAULT) QcRows.GOLD else goldColor
        val noteTextColor = if (barColor == Colors.DEFAULT) QcRows.LIGHT else textColor
        val container = createCardContainer(activity)
        addHeader(
            container, activity,
            activity.getString(R.string.updates_unknown_sources_title), textColor
        )
        addDivider(container, activity, displayGold)
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.updates_unknown_sources_note)
            setTextColor(noteTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 21f))
            setLineSpacing(0f, 1.4f)
            setPadding(
                QcRows.pxI(activity, 22f), QcRows.pxI(activity, 18f),
                QcRows.pxI(activity, 22f), QcRows.pxI(activity, 18f)
            )
            background = notesBackground(activity, focused = false, textColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = QcRows.pxI(activity, 32f) }
        }
        val cancelButton = makeDialogButton(
            activity, activity.getString(R.string.cancel),
            noteTextColor, barColor, textColor
        )
        val openButton = makeDialogButton(
            activity, activity.getString(R.string.updates_open_settings),
            displayGold, barColor, textColor
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = QcRows.pxI(activity, 18f) }
        }
        buttonRow.addView(cancelButton)
        buttonRow.addView(openButton)
        container.addView(buttonRow)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setView(container)
            .create()
        configureDialog(dialog, activity, barColor, openButton)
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
        dialog.show()
    }

    // ---- v1.4.25 compact-card building blocks (approved mock) ----
    // All dimensions are mock pixels at 1920 wide, scaled by QcRows
    // exactly like the Quick Control redesign, so the card keeps the
    // mock's proportions on any TV.

    /** Card content column with the mock's padding (46/36/46/32). */
    private fun createCardContainer(activity: Activity): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                QcRows.pxI(activity, 46f), QcRows.pxI(activity, 36f),
                QcRows.pxI(activity, 46f), QcRows.pxI(activity, 32f)
            )
        }

    /** Gold download-icon chip + bold title (mock header row). */
    private fun addHeader(
        container: LinearLayout, activity: Activity, title: String, textColor: Int
    ) {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        header.addView(DownloadIconView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                QcRows.pxI(activity, 56f), QcRows.pxI(activity, 56f)
            )
        })
        header.addView(TextView(activity).apply {
            text = title
            setTextColor(textColor)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 42f))
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = QcRows.pxI(activity, 18f) }
        })
        container.addView(header)
    }

    /** Thin gold-to-blue divider rule under the header (mock). */
    private fun addDivider(container: LinearLayout, activity: Activity, goldColor: Int) {
        container.addView(View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.argb(115, Color.red(goldColor), Color.green(goldColor), Color.blue(goldColor)),
                    Color.argb(46, 30, 144, 255),
                    Color.TRANSPARENT
                )
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                QcRows.pxI(activity, 1f).coerceAtLeast(1)
            ).apply {
                topMargin = QcRows.pxI(activity, 26f)
                bottomMargin = QcRows.pxI(activity, 22f)
            }
        })
    }

    /**
     * Slim contained-box background for the notes / permission note.
     * The fill is CONSTANT in both states (subtle tint of the text
     * color); focus only strengthens the thin border. This is the
     * v1.4.25 fix for the giant focused blue box — no focus fill, ever.
     */
    private fun notesBackground(
        activity: Activity, focused: Boolean, textColor: Int
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = QcRows.px(activity, 16f)
        setColor(
            Color.argb(
                18, Color.red(textColor), Color.green(textColor), Color.blue(textColor)
            )
        )
        if (focused) {
            setStroke(
                QcRows.pxI(activity, 2f).coerceAtLeast(1),
                Color.argb(180, 30, 144, 255)
            )
        } else {
            setStroke(
                QcRows.pxI(activity, 1f).coerceAtLeast(1),
                Color.argb(
                    41, Color.red(textColor), Color.green(textColor), Color.blue(textColor)
                )
            )
        }
    }

    /** Slim rounded progress track + blue fill (mock progress bar). */
    private fun makeProgressDrawable(activity: Activity, textColor: Int): LayerDrawable {
        val track = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = QcRows.px(activity, 999f)
            setColor(
                Color.argb(
                    36, Color.red(textColor), Color.green(textColor), Color.blue(textColor)
                )
            )
        }
        val fill = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(QcRows.BLUE, QcRows.SKY)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = QcRows.px(activity, 999f)
        }
        return LayerDrawable(
            arrayOf(track, ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL))
        ).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    /**
     * Mock button: bold label, 44x16 padding, 16px corners; focused =
     * blue-tinted fill + 4px Neon frame, unfocused = navy fill + thin
     * edge. A picked bar color recolors both fills (focused = darkened
     * bar color, like Colors.attachMenuRow). Focus gain plays the same
     * move blip as every other focusable row.
     */
    private fun makeDialogButton(
        activity: Activity, label: String, labelColor: Int,
        barColor: Int, textColor: Int
    ): TextView {
        val button = TextView(activity).apply {
            text = label
            setTextColor(labelColor)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, QcRows.textPx(activity, 25f))
            setPadding(
                QcRows.pxI(activity, 44f), QcRows.pxI(activity, 16f),
                QcRows.pxI(activity, 44f), QcRows.pxI(activity, 16f)
            )
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val radius = QcRows.px(activity, 16f)
        val focusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(
                if (barColor == Colors.DEFAULT) 0xFF1A2E6B.toInt()
                else darken(barColor, 0.82f)
            )
            setStroke(QcRows.pxI(activity, 4f).coerceAtLeast(1), FocusHelper.accent)
        }
        val unfocusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(if (barColor == Colors.DEFAULT) 0xFF101F4A.toInt() else barColor)
            setStroke(
                QcRows.pxI(activity, 1f).coerceAtLeast(1),
                if (barColor == Colors.DEFAULT) 0xFF1E2F5E.toInt()
                else Color.argb(
                    70, Color.red(textColor), Color.green(textColor), Color.blue(textColor)
                )
            )
        }
        button.background = unfocusedBg
        button.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
            v.background = if (focused) focusedBg else unfocusedBg
            if (focused) ToneSounds.play(v.context, ToneSounds.Action.MOVE)
            v.scaleX = 1f; v.scaleY = 1f
        }
        return button
    }

    /**
     * Card window: opaque navy gradient + Neon border by default
     * (QcRows.cardBackground, the Quick Control card), or the picked
     * bar color with the same corners/border; heavily dimmed behind;
     * width pinned to ~57% of the screen (1100/1920 in the mock),
     * height wraps the content; [focusView] takes initial focus.
     */
    private fun configureDialog(
        dialog: AlertDialog, activity: Activity, barColor: Int, focusView: View
    ) {
        val cardBg: Drawable = if (barColor == Colors.DEFAULT) {
            QcRows.cardBackground(activity)
        } else {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = QcRows.px(activity, 28f)
                setColor(barColor)
                setStroke(
                    QcRows.pxI(activity, 2f).coerceAtLeast(1),
                    Color.argb(140, 30, 144, 255)
                )
            }
        }
        dialog.window?.setBackgroundDrawable(cardBg)
        dialog.window?.setDimAmount(0.75f)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.57f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            dialog.window?.setGravity(Gravity.CENTER)
            focusView.requestFocus()
        }
    }

    private fun darken(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}

/**
 * Gold download tile for the update-dialog header (drawn arrow — a
 * glyph would render as emoji and clash with the gold tile, same
 * reasoning as QcBolt). Mock: 56px gold rounded tile, dark navy
 * down-arrow over a baseline.
 */
private class DownloadIconView(context: Context) : View(context) {

    private val s = QcRows.scale(context)
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.GOLD
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.DARK_TEXT
        style = Paint.Style.STROKE
        strokeWidth = 5f * s
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowPath = Path().apply {
        // Centered in the 56px tile: shaft, arrowhead, baseline.
        moveTo(28f * s, 15f * s)
        lineTo(28f * s, 34f * s)
        moveTo(18f * s, 25f * s)
        lineTo(28f * s, 35f * s)
        lineTo(38f * s, 25f * s)
        moveTo(15f * s, 43f * s)
        lineTo(41f * s, 43f * s)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = 15f * s
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, tilePaint)
        canvas.drawPath(arrowPath, arrowPaint)
    }
}
