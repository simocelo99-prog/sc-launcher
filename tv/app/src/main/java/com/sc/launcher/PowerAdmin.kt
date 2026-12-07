package com.sc.launcher

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast

/**
 * Device-admin power control (v1.3.8): the phone companion's Power
 * Off button locks the TV screen via DevicePolicyManager.lockNow().
 *
 * The admin holds ONLY the force-lock policy (see
 * res/xml/device_admin.xml) — no wipe, no password rules, nothing
 * else. The user enables it once in Settings > Power (system
 * activation screen) and can disable it from the same place — Android
 * blocks uninstalling the app while an admin is active, so the
 * disable path must stay reachable.
 */
object PowerAdmin {

    fun componentName(context: Context): ComponentName =
        ComponentName(context, ScDeviceAdminReceiver::class.java)

    fun isActive(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.isAdminActive(componentName(context))
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Lock the screen now. Returns null on success, otherwise the
     * error string for the /api/power/off response: "admin_inactive"
     * when the admin was never enabled, or the exception message when
     * lockNow() itself threw. Never throws.
     */
    fun tryLock(context: Context): String? {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (!dpm.isAdminActive(componentName(context))) return "admin_inactive"
            dpm.lockNow()
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    /** System activation screen (ACTION_ADD_DEVICE_ADMIN). */
    fun enableIntent(context: Context): Intent =
        Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName(context))
            .putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                context.getString(R.string.power_admin_explanation)
            )

    /**
     * Open the device-admin activation screen, with the Settings > Power
     * safety net (v1.4.22): if no activity resolves the activation
     * intent on this TV (some firmwares hide DeviceAdminAdd), say so
     * plainly and fall back to Security settings, where the admin can
     * be enabled from the device-admin list instead. Shared by
     * Settings > Power and the sleep timer so the two paths cannot
     * drift apart again. Returns true when an intent was started,
     * false when nothing could be opened (the caller shows its own
     * failure toast). Never throws, and NEVER adds
     * FLAG_ACTIVITY_NEW_TASK — TvSettings DeviceAdminAdd silently
     * finishes when it is set.
     */
    fun openActivationOrFallback(activity: Activity): Boolean {
        return try {
            val intent = enableIntent(activity)
            if (intent.resolveActivity(activity.packageManager) == null) {
                // No handler for the activation screen on this TV.
                Toast.makeText(
                    activity,
                    activity.getString(R.string.power_admin_unavailable),
                    Toast.LENGTH_LONG
                ).show()
                try {
                    activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                    true
                } catch (e: Exception) {
                    false
                }
            } else {
                activity.startActivity(intent)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Deactivate our own admin (no confirmation needed for self-removal). */
    fun disable(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.removeActiveAdmin(componentName(context))
        } catch (e: Exception) {
            // Best effort — the Settings row re-reads the real state.
        }
    }
}
