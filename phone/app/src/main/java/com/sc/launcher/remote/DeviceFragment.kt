package com.sc.launcher.remote

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.Fragment

/**
 * Device Info Center: shows the TV's storage space, RAM used/available,
 * internet status, Android version and device info (GET /api/device-info).
 * If the TV build does not support the endpoint yet, a clear note is
 * shown instead of stale or invented numbers.
 */
class DeviceFragment : Fragment() {

    private lateinit var infoText: TextView

    private fun activity(): MainActivity = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_device, container, false)
        infoText = view.findViewById(R.id.device_info_text)
        view.findViewById<Button>(R.id.btn_refresh_device).setOnClickListener { refresh() }
        return view
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val client = activity().makeClient()
        if (client == null) {
            // Not connected (v1.2.4): hide the info card instead of
            // writing "Not connected to a TV yet" into it — the top
            // connection card already shows the state, once.
            infoText.visibility = View.GONE
            return
        }
        infoText.visibility = View.VISIBLE
        infoText.text = getString(R.string.loading)
        Thread {
            try {
                val info = client.getDeviceInfo()
                val text = buildString {
                    appendLine(getString(R.string.device_model, info.model ?: "—"))
                    appendLine(getString(R.string.device_android, info.androidVersion ?: "—"))
                    appendLine(getString(R.string.device_ip, info.ipAddress ?: "—"))
                    appendLine(
                        getString(
                            R.string.device_internet,
                            if (info.internetConnected) getString(R.string.online)
                            else getString(R.string.offline)
                        )
                    )
                    appendLine()
                    appendLine(getString(R.string.device_storage))
                    appendLine(formatBytesLine(info.storageFreeBytes, info.storageTotalBytes))
                    appendLine()
                    appendLine(getString(R.string.device_ram))
                    appendLine(
                        formatBytesLine(
                            info.ramAvailableBytes,
                            info.ramTotalBytes,
                            usedLabel = true
                        )
                    )
                }
                activity().runOnUiThread { if (isAdded) infoText.text = text }
            } catch (e: Exception) {
                // Most likely the TV build has no /api/device-info yet.
                activity().runOnUiThread {
                    if (isAdded) infoText.text = getString(R.string.device_info_unsupported)
                }
            }
        }.start()
    }

    /** "Free X of Y (Z% free)" — or "Used X of Y" for RAM. */
    private fun formatBytesLine(freeOrAvailable: Long, total: Long, usedLabel: Boolean = false): String {
        if (total <= 0) return "—"
        val used = total - freeOrAvailable
        val shown = if (usedLabel) used else freeOrAvailable
        val percent = (shown * 100 / total).toInt()
        val verb = if (usedLabel) getString(R.string.used) else getString(R.string.free)
        return getString(
            R.string.bytes_line,
            verb,
            formatBytes(shown),
            formatBytes(total),
            percent
        )
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        if (gb >= 1.0) return getString(R.string.gigabytes, gb)
        val mb = bytes / (1024.0 * 1024.0)
        return getString(R.string.megabytes, mb)
    }
}
