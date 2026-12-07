package com.sc.launcher.remote

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Backup & restore (GET /api/backup, POST /api/backup/restore).
 *
 * Export downloads the TV's full settings as one JSON document — settings,
 * favorites, hidden apps, order, wallpaper choice, PIN, Kids allowed apps,
 * locked apps, personalization and themes — and saves it with the system
 * file picker (e.g. into Downloads) or shares it with the system share
 * sheet. Import picks a backup JSON file on the phone and uploads it to
 * the TV, which restores everything.
 *
 * The backup CONTAINS the parent PIN: the screen says so plainly and the
 * file must be kept private. No backup JSON is ever stored on the phone
 * beyond the in-memory copy of the current export.
 *
 * All network calls run off the UI thread with the usual 5 s timeouts.
 */
class BackupFragment : Fragment() {

    companion object {
        /**
         * A real backup is a small settings JSON (no images) — the TV writes
         * `{"format":"sc-launcher-backup","version":1,...}` (see TV
         * BackupManager). Anything bigger is not a backup; refuse it
         * before reading it fully into memory or sending it anywhere.
         */
        const val BACKUP_FORMAT = "sc-launcher-backup"
        const val MAX_BACKUP_BYTES = 2 * 1024 * 1024
    }

    private lateinit var statusText: TextView

    private var lastBackupJson: String? = null
    private var lastBackupName: String? = null
    private var pendingShare = false

    private fun activity(): MainActivity = requireActivity() as MainActivity

    /** System save dialog (Storage Access Framework — no permission needed). */
    private val saveBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val json = lastBackupJson ?: return@registerForActivityResult
        // v1.2.14: capture the activity + resolver on the UI thread
        // BEFORE the background Thread — activity()/requireContext()
        // after a tab switch detaches this fragment throws
        // IllegalStateException.
        val act = activity()
        val resolver = requireContext().contentResolver
        Thread {
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("cannot open output")
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    statusText.text = act.getString(R.string.backup_exported)
                }
            } catch (e: Exception) {
                // Fragment may be gone by now — never touch the activity
                // from this background thread unless still attached.
                if (!isAdded) return@Thread
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    statusText.text = act.getString(R.string.backup_export_failed)
                }
            }
        }.start()
    }

    /** System file picker for a backup JSON to restore. */
    private val pickBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importBackup(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_backup, container, false)
        statusText = view.findViewById(R.id.backup_status)
        view.findViewById<Button>(R.id.btn_export_backup).setOnClickListener {
            pendingShare = false
            exportBackup()
        }
        view.findViewById<Button>(R.id.btn_share_backup).setOnClickListener {
            val json = lastBackupJson
            if (json != null) {
                shareBackupJson(json)
            } else {
                // No backup downloaded yet in this session — fetch, then share.
                pendingShare = true
                exportBackup()
            }
        }
        view.findViewById<Button>(R.id.btn_import_backup).setOnClickListener {
            pickBackup.launch(arrayOf("application/json"))
        }
        return view
    }

    /** GET /api/backup, then save (default) or share the downloaded JSON. */
    private fun exportBackup() {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        statusText.text = getString(R.string.loading)
        Thread {
            try {
                val json = client.getBackup()
                // Sanity-check: it must be a JSON document with the SC
                // Launcher backup marker before we hand it out.
                val exported = JSONObject(json)
                if (exported.optString("format", "") != BACKUP_FORMAT) {
                    throw JSONException("not an SC Launcher backup")
                }
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    lastBackupJson = json
                    lastBackupName = "sc-launcher-backup-$stamp.json"
                    if (pendingShare) {
                        pendingShare = false
                        shareBackupJson(json)
                        statusText.text = act.getString(R.string.backup_ready)
                    } else {
                        statusText.text = act.getString(R.string.backup_ready)
                        saveBackup.launch(lastBackupName)
                    }
                }
            } catch (e: Exception) {
                // Fragment may be gone by now — never touch the activity
                // from this background thread unless still attached.
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    statusText.text = act.getString(R.string.backup_export_failed)
                }
            }
        }.start()
    }

    /** Shares the backup JSON as text via the system share sheet. */
    private fun shareBackupJson(json: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_SUBJECT, lastBackupName ?: "sc-launcher-backup.json")
            putExtra(Intent.EXTRA_TEXT, json)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.backup_share)))
    }

    /**
     * Reads the picked file and POSTs it to /api/backup/restore.
     * Validates BEFORE sending anything: the file must be a bounded-size
     * JSON document carrying the SC Launcher backup marker
     * (`"format":"sc-launcher-backup"` — the same marker the TV's own
     * BackupManager.importJson requires). A random JSON file, a text file,
     * or an oversized file is rejected with a clear message and nothing
     * is applied to the TV.
     */
    private fun importBackup(uri: Uri) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        statusText.text = getString(R.string.loading)
        Thread {
            try {
                val json = readBoundedText(act, uri)
                val obj = JSONObject(json) // must be valid JSON, else not a backup
                if (obj.optString("format", "") != BACKUP_FORMAT) {
                    throw JSONException("not an SC Launcher backup")
                }
                val ok = client.restoreBackup(json)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    statusText.text = if (ok) {
                        act.getString(R.string.backup_restored)
                    } else {
                        act.getString(R.string.backup_restore_failed)
                    }
                }
            } catch (e: JSONException) {
                if (!isAdded) return@Thread
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    statusText.text = act.getString(R.string.backup_invalid_file)
                }
            } catch (e: Exception) {
                // Fragment may be gone by now — never touch the activity
                // from this background thread unless still attached.
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    statusText.text = act.getString(R.string.backup_restore_failed)
                }
            }
        }.start()
    }

    /**
     * Reads a picked file as UTF-8 text, refusing anything over
     * [MAX_BACKUP_BYTES] instead of loading an unbounded file into
     * memory. Throws JSONException for an oversized file so the caller
     * shows the "not a valid backup" message.
     * v1.2.14: takes the Context as a parameter — this runs on a
     * background thread, where requireContext() throws if detached.
     */
    private fun readBoundedText(context: Context, uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("cannot open file")
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        input.use { stream ->
            var total = 0
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_BACKUP_BYTES) {
                    throw JSONException("backup file too large")
                }
                out.write(buffer, 0, n)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}
