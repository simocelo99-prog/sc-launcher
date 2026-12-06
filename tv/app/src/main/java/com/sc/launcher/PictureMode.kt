package com.sc.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.widget.Toast

/**
 * Picture Mode quick switch (v1.4.0) — HONEST implementation.
 *
 * There is NO public Android API for a third-party app to read or set the
 * TV's picture mode (Cinema / Sports / Standard / Vivid, ...): the mode
 * lives in the TV maker's own settings. So this entry NEVER sets a mode
 * and never shows a fake one — it only opens the system screen where the
 * user picks the mode himself.
 *
 * Candidates, in order — each one is checked with resolveActivity() first
 * and only opened when something on the device actually handles it:
 *  1. AOSP TV Settings "Display & sound" screen (explicit component,
 *     android:exported="true" in the AOSP TvSettings manifest): on stock
 *     Android TV / Google TV this is the screen that holds the vendor
 *     Picture entry (picture mode lives there, not in a separate page).
 *  2. The older AOSP TV Settings "Display" activity (same package).
 *  3. Settings.ACTION_DISPLAY_SETTINGS — the public display-settings
 *     action; on a Sharp (or any TV whose maker replaced TvSettings)
 *     this lands on the maker's own display settings, where Picture
 *     mode lives.
 * If nothing resolves, a toast says so plainly instead of pretending.
 *
 * Package visibility (targetSdk 34): the Settings app is a system app,
 * which Android 11+ always exposes, so the implicit fallback needs no
 * declaration — but a <queries> package entry for com.android.tv.settings
 * is declared anyway so resolveActivity() of the explicit components
 * stays reliable even if the maker moved Settings out of the system image.
 */
object PictureMode {

    /** AOSP TV Settings package (stock Android TV / Google TV). */
    private const val TV_SETTINGS_PACKAGE = "com.android.tv.settings"

    /** Display & sound screen — holds the vendor Picture entry. */
    private const val DISPLAY_SOUND_ACTIVITY =
        "com.android.tv.settings.device.displaysound.DisplaySoundActivity"

    /** Older AOSP TV Settings display screen. */
    private const val DISPLAY_ACTIVITY =
        "com.android.tv.settings.device.display.DisplayActivity"

    @Suppress("DEPRECATION")
    private fun resolves(context: Context, intent: Intent, flags: Int): Boolean =
        context.packageManager.resolveActivity(intent, flags) != null

    /**
     * Opens the best available system picture/display settings screen.
     * Returns true when a screen was opened, false when nothing on this
     * TV handles any of the candidates (toast shown in that case).
     * Callers pass an Activity context (QuickControlActivity does); a
     * non-Activity context gets FLAG_ACTIVITY_NEW_TASK added.
     */
    fun openPictureSettings(context: Context): Boolean {
        val candidates = listOf(
            // Explicit components: no category matching needed (flag 0).
            Intent(Intent.ACTION_MAIN).setComponent(
                ComponentName(TV_SETTINGS_PACKAGE, DISPLAY_SOUND_ACTIVITY)
            ) to 0,
            Intent(Intent.ACTION_MAIN).setComponent(
                ComponentName(TV_SETTINGS_PACKAGE, DISPLAY_ACTIVITY)
            ) to 0,
            // Implicit public action: only a DEFAULT-category handler counts.
            Intent(Settings.ACTION_DISPLAY_SETTINGS) to
                PackageManager.MATCH_DEFAULT_ONLY
        )
        for ((intent, flags) in candidates) {
            if (!resolves(context, intent, flags)) continue
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
                return true
            } catch (e: Exception) {
                // Activity vanished (or is not exported) between resolve
                // and start: fall through to the next candidate.
            }
        }
        Toast.makeText(
            context,
            context.getString(R.string.toast_picture_settings_unavailable),
            Toast.LENGTH_LONG
        ).show()
        return false
    }
}
