package com.sc.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import android.widget.Toast

/**
 * Opening system Settings screens, done honestly (v1.4.9).
 *
 * THE BUG (field failure 2026-12-06, Sharp Android TV 11): tapping
 * "Accessibility" showed "You don't have an app that can do this".
 * `Settings.ACTION_ACCESSIBILITY_SETTINGS` does NOT resolve to a real
 * page on Google TV — it resolves to Google's framework placeholder
 * (`com.google.android.tv.frameworkpackagestubs`, whose only job is
 * to show that message). A plain resolveActivity() check cannot see
 * this: the stub DOES resolve, startActivity() succeeds, and the
 * dead-end screen appears — so no resolve check / fallback ever ran.
 *
 * The real page is TvSettings' own Accessibility screen. VERIFIED
 * from the AOSP TvSettings manifest (platform/packages/apps/
 * TvSettings, Settings/AndroidManifest.xml): activity
 * `.oemlink.AccessibilitySettingsActivity`, exported=true, no
 * permission, intent-filter priority 1 with BOTH actions
 * `android.settings.ACCESSIBILITY_TV_OEM_LINK` and
 * `android.settings.ACCESSIBILITY_SETTINGS` + DEFAULT category. The
 * same fix was proved independently on a TCL Android 11 Google TV
 * (GlassLauncherTV PR #45): the OEM link resolves to the real page
 * while the standard action resolves to the stub. The explicit
 * component below is that same verified activity, never a guess.
 *
 * The chain (each step resolve-checked first, startActivity() in
 * try/catch so a vanished activity falls through to the next):
 *  1. The OEM-link action (tries TvSettings' own page first).
 *  2. The explicit TvSettings Accessibility component.
 *  3. The standard action — ONLY when it resolves to a real page,
 *     never to a framework stub.
 *  4. Top-level system Settings (from which Accessibility is one
 *     navigation away: Device Preferences → Accessibility).
 *  5. A toast that names that next step, never a dead end.
 *
 * The same stub-aware check guards every other submenu screen in
 * [openSettingsScreen]: the other actions were AUDITED against the
 * AOSP TvSettings manifest (android-10 tag + current minSdk 31) —
 * Wi-Fi (NetworkActivity), Sound (DisplaySoundActivity), Apps
 * (AppsActivity), Storage (StorageResetActivity) and About
 * (AboutActivity) all carry intent-filters for their actions, so
 * they resolve; DISPLAY_SETTINGS has NO filter in either manifest,
 * so it goes through the explicit Display components first (the
 * same verified list as PictureMode.kt: DisplaySoundActivity, then
 * the older DisplayActivity, then the implicit action) and falls
 * back to top-level Settings like the rest.
 *
 * Package visibility (targetSdk 34): com.android.tv.settings already
 * has a <queries> package entry (Picture Mode), so resolveActivity()
 * of the explicit components stays reliable.
 */
object SystemSettings {

    /** AOSP TV Settings package (stock Android TV / Google TV). */
    private const val TV_SETTINGS_PACKAGE = "com.android.tv.settings"

    /**
     * TvSettings' own Accessibility page — VERIFIED in the AOSP
     * TvSettings manifest (see the class doc): exported, no
     * permission, filter priority 1.
     */
    private const val ACCESSIBILITY_ACTIVITY =
        "com.android.tv.settings.oemlink.AccessibilitySettingsActivity"

    /**
     * TvSettings' own Accessibility action — VERIFIED in the same
     * manifest (same intent-filter as the standard action). No public
     * Settings constant exists for it, so the literal action string
     * is used, exactly as AOSP declares it.
     */
    private const val ACCESSIBILITY_TV_OEM_LINK =
        "android.settings.ACCESSIBILITY_TV_OEM_LINK"

    /** Display & sound screen — same verified list as PictureMode.kt. */
    private const val DISPLAY_SOUND_ACTIVITY =
        "com.android.tv.settings.device.displaysound.DisplaySoundActivity"

    /** Older AOSP TV Settings display screen — same as PictureMode.kt. */
    private const val DISPLAY_ACTIVITY =
        "com.android.tv.settings.device.display.DisplayActivity"

    /**
     * Google TV's placeholder app: it catches settings actions the TV
     * does not support and only shows "You don't have an app that can
     * do this". A resolution to any package containing this marker is
     * treated as NO resolution at all.
     */
    private const val FRAMEWORK_STUB_MARKER = "frameworkpackagestubs"

    @Suppress("DEPRECATION")
    private fun resolvesUsable(context: Context, intent: Intent, flags: Int): Boolean {
        val info: ResolveInfo? = try {
            context.packageManager.resolveActivity(intent, flags)
        } catch (e: Exception) {
            null
        }
        val pkg = info?.activityInfo?.packageName ?: return false
        return !pkg.contains(FRAMEWORK_STUB_MARKER)
    }

    /** Try one candidate: resolve (stub-aware) then start. False when
     *  it does not resolve or the start throws — the caller tries the
     *  next candidate. Callers pass an Activity context; a
     *  non-Activity context gets FLAG_ACTIVITY_NEW_TASK added. */
    private fun tryStart(context: Context, intent: Intent, flags: Int): Boolean {
        if (!resolvesUsable(context, intent, flags)) return false
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Open the Accessibility settings screen. Returns true when a
     * screen was opened, false when nothing on this TV handles any
     * candidate (toast names the manual path in that case).
     */
    fun openAccessibilitySettings(context: Context): Boolean {
        // 1. TvSettings' own page via its OEM-link action.
        if (tryStart(
                context,
                Intent(ACCESSIBILITY_TV_OEM_LINK),
                PackageManager.MATCH_DEFAULT_ONLY
            )
        ) return true
        // 2. The same page as an explicit component.
        if (tryStart(
                context,
                Intent(Intent.ACTION_MAIN).setComponent(
                    ComponentName(TV_SETTINGS_PACKAGE, ACCESSIBILITY_ACTIVITY)
                ),
                0
            )
        ) return true
        // 3. The standard action — only to a real page, never the stub.
        if (tryStart(
                context,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                PackageManager.MATCH_DEFAULT_ONLY
            )
        ) return true
        // 4. Top-level system Settings: Accessibility is reachable
        //    from there (Device Preferences → Accessibility).
        if (tryStart(
                context,
                Intent(Settings.ACTION_SETTINGS),
                PackageManager.MATCH_DEFAULT_ONLY
            )
        ) return true
        Toast.makeText(
            context,
            context.getString(R.string.toast_accessibility_unavailable),
            Toast.LENGTH_LONG
        ).show()
        return false
    }

    /**
     * Open one system Settings screen by action (the System settings
     * submenu). Display is special-cased — ACTION_DISPLAY_SETTINGS
     * has no TvSettings intent-filter (see the class doc) — so it
     * goes through the explicit Display components first. Every
     * other action is tried implicit (stub-aware), then top-level
     * Settings. Returns true when a screen was opened; false shows
     * the plain "could not open" toast.
     */
    fun openSettingsScreen(context: Context, action: String): Boolean {
        if (action == Settings.ACTION_DISPLAY_SETTINGS) {
            // Explicit components first (no category matching, flag 0),
            // then the implicit action — same order as PictureMode.kt.
            if (tryStart(
                    context,
                    Intent(Intent.ACTION_MAIN).setComponent(
                        ComponentName(TV_SETTINGS_PACKAGE, DISPLAY_SOUND_ACTIVITY)
                    ),
                    0
                )
            ) return true
            if (tryStart(
                    context,
                    Intent(Intent.ACTION_MAIN).setComponent(
                        ComponentName(TV_SETTINGS_PACKAGE, DISPLAY_ACTIVITY)
                    ),
                    0
                )
            ) return true
        } else {
            if (tryStart(
                    context,
                    Intent(action),
                    PackageManager.MATCH_DEFAULT_ONLY
                )
            ) return true
        }
        // Implicit display action (last display candidate) or the
        // top-level fallback for every other screen.
        if (action == Settings.ACTION_DISPLAY_SETTINGS) {
            if (tryStart(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    PackageManager.MATCH_DEFAULT_ONLY
                )
            ) return true
        }
        if (tryStart(
                context,
                Intent(Settings.ACTION_SETTINGS),
                PackageManager.MATCH_DEFAULT_ONLY
            )
        ) return true
        Toast.makeText(
            context,
            context.getString(R.string.toast_open_settings_failed),
            Toast.LENGTH_LONG
        ).show()
        return false
    }
}
