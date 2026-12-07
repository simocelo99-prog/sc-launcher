package com.sc.launcher.remote

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import java.util.Locale

/**
 * "Send app to TV" (v1.4.8): pick ONE plain .apk on the phone and
 * send it to the TV over Wi-Fi (POST /api/install-apk, see
 * ApkUploader). The TV validates the file and opens the system
 * installer — the user confirms Install once on the TV (no silent
 * install, ever).
 *
 *  - Picker: system file picker (ACTION_OPEN_DOCUMENT) filtered to
 *    application/vnd.android.package-archive. No storage permission
 *    is needed: the picker grants access to exactly the picked file,
 *    same as the Cast / wallpaper pickers.
 *  - Pre-checks on the phone (the TV does the real validation):
 *    the picked name must end in .apk, and its MIME type must be the
 *    APK type (or absent / generic octet-stream — some file managers
 *    report APKs that way). Anything else is refused with the
 *    split-APK/XAPK note: only a single plain .apk is supported.
 *    A file over 500 MB is refused up front — that is the TV's cap
 *    (ApkInstaller.MAX_APK_BYTES), so a hopeless upload never starts.
 *  - Progress shows % + MB sent/total + MB/s while uploading.
 *
 * Upload runs on a background thread; no cancel button (v1.4.8
 * scope) — a stalled socket aborts on the 10-minute read timeout.
 */
class SendApkFragment : Fragment() {

    private lateinit var statusText: TextView
    private lateinit var fileText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var pickButton: Button

    private var uploading = false

    companion object {
        /** Must match ApkInstaller.MAX_APK_BYTES on the TV. */
        private const val MAX_APK_BYTES = 500L * 1024 * 1024
    }

    private fun activity(): MainActivity = requireActivity() as MainActivity

    private val pickApk = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onApkPicked(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_send_apk, container, false)
        statusText = view.findViewById(R.id.send_apk_status)
        fileText = view.findViewById(R.id.send_apk_file)
        progressBar = view.findViewById(R.id.send_apk_progress)
        progressText = view.findViewById(R.id.send_apk_progress_text)
        pickButton = view.findViewById(R.id.btn_send_apk_pick)
        pickButton.setOnClickListener {
            if (uploading) return@setOnClickListener
            if (!activity().isConnected()) {
                setStatus(getString(R.string.send_apk_not_connected))
                return@setOnClickListener
            }
            pickApk.launch(arrayOf(ApkUploader.APK_MIME))
        }
        return view
    }

    private fun setStatus(text: String) {
        if (isAdded) statusText.text = text
    }

    private fun onApkPicked(uri: Uri) {
        val name = displayName(uri).ifBlank { "app.apk" }
        if (!name.endsWith(".apk", ignoreCase = true)) {
            setStatus(getString(R.string.send_apk_not_apk))
            return
        }
        // MIME gate: the APK type is accepted, and so are "unknown"
        // (null) and generic octet-stream — several file managers
        // report .apk files that way. Any other type (image, video,
        // zip…) is refused: it cannot be a plain installable APK.
        val mime = try {
            requireContext().contentResolver.getType(uri)
        } catch (e: Exception) {
            null
        }
        if (mime != null &&
            mime != ApkUploader.APK_MIME &&
            mime != "application/octet-stream"
        ) {
            setStatus(getString(R.string.send_apk_not_apk))
            return
        }
        val size = fileSize(uri)
        if (size > MAX_APK_BYTES) {
            setStatus(getString(R.string.send_apk_too_large))
            return
        }
        startUpload(uri, name, size)
    }

    private fun startUpload(uri: Uri, fileName: String, totalBytes: Long) {
        // v1.2.14: `main` is captured on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        // Every activity()/getString() use inside Thread { below
        // goes through this captured reference, never activity().
        val main = activity()
        val device = main.currentDevice
        val token = main.token
        if (device == null || token == null) {
            setStatus(getString(R.string.send_apk_not_connected))
            return
        }
        uploading = true
        pickButton.isEnabled = false
        fileText.text = fileName
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        progressBar.isIndeterminate = totalBytes <= 0
        progressText.visibility = View.VISIBLE
        progressText.text = ""
        setStatus(getString(R.string.send_apk_sending, 0))
        val resolver = requireContext().contentResolver
        Thread {
            val result = ApkUploader.upload(
                device, token, resolver, uri, fileName, totalBytes
            ) { sent, total, speed ->
                // v1.2.14: this progress callback runs on the upload
                // (background) thread — never call activity() here.
                if (!isAdded) return@upload
                main.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    if (total > 0) {
                        val percent = (sent * 100 / total).toInt().coerceIn(0, 100)
                        progressBar.progress = percent
                        progressText.text = main.getString(
                            R.string.send_apk_progress,
                            percent, formatMb(sent), formatMb(total), formatMb(speed)
                        )
                        setStatus(main.getString(R.string.send_apk_sending, percent))
                    } else {
                        progressText.text = main.getString(
                            R.string.send_apk_progress_unknown,
                            formatMb(sent), formatMb(speed)
                        )
                    }
                }
            }
            if (!isAdded) return@Thread
            main.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                uploading = false
                pickButton.isEnabled = true
                progressBar.visibility = View.GONE
                progressText.visibility = View.GONE
                when (result) {
                    is ApkUploader.Result.Success -> {
                        val label = result.label.ifBlank { result.packageName }
                        setStatus(main.getString(R.string.send_apk_sent, label))
                        main.showToast(main.getString(R.string.send_apk_sent_toast, label))
                    }
                    is ApkUploader.Result.Failure -> when (result.kind) {
                        ApkUploader.Kind.TV_TOO_OLD ->
                            setStatus(main.getString(R.string.send_apk_tv_too_old))
                        ApkUploader.Kind.INSTALL_BLOCKED ->
                            setStatus(main.getString(R.string.send_apk_install_blocked))
                        ApkUploader.Kind.BAD_FILE ->
                            setStatus(main.getString(R.string.send_apk_bad_file))
                        ApkUploader.Kind.TOO_LARGE ->
                            setStatus(main.getString(R.string.send_apk_too_large))
                        ApkUploader.Kind.UNAUTHORIZED -> {
                            // Pairing token no longer valid: same
                            // central handling as every other
                            // fragment (forget token, re-prompt).
                            main.handleApiError(Exception("401 Unauthorized"))
                            setStatus(main.getString(R.string.send_apk_not_connected))
                        }
                        ApkUploader.Kind.NOT_CONNECTED ->
                            setStatus(main.getString(R.string.send_apk_not_connected))
                        else ->
                            setStatus(main.getString(R.string.send_apk_failed))
                    }
                }
            }
        }.start()
    }

    /** Megabytes with one decimal (12.3), US locale so the decimal
     *  separator is always "." in the progress line. */
    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))

    /** Display name of the picked file (e.g. "app-release.apk"), "" when unknown. */
    private fun displayName(uri: Uri): String {
        return try {
            requireContext().contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                } else {
                    null
                }
            } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /** Size in bytes of the picked file, or -1 when the provider does not report it. */
    private fun fileSize(uri: Uri): Long {
        return try {
            requireContext().contentResolver.query(
                uri, arrayOf(OpenableColumns.SIZE), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE))
                } else {
                    -1L
                }
            } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }
}
