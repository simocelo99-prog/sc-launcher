package com.sc.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Build
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * AUTO GAME MODE (v1.4.0).
 *
 * When the user launches a GAME app, the launcher switches itself to
 * game-friendly settings; when the user exits the game and returns
 * home, the previous settings are restored exactly.
 *
 * WHAT IT DOES — and what it honestly does NOT do:
 *  - Performance Mode ON while a game runs: fully in-app (the same
 *    [Prefs.performanceMode] the Settings toggle writes, applied the
 *    same way every activity applies it — [FocusHelper.performanceMode]
 *    + static wallpaper). No system setting is touched.
 *  - Picture mode: there is NO public Android API for a third-party
 *    app to read or SET the TV's picture mode (Game / Cinema / ...).
 *    The prompt therefore only OPENS the system picture settings via
 *    [PictureMode.openPictureSettings] — exactly the honest limit the
 *    Picture Mode feature documents — and never claims to have
 *    switched anything itself.
 *
 * TIMING (why the prompt shows on RETURN home, not at launch): the
 * prompt must never block launching the game, and a dialog shown at
 * launch would be instantly buried under the game and could only be
 * acted on after the game ends anyway. So the launch itself is
 * untouched — the game fires immediately — and the offer is made the
 * first moment the user can act on it: when the launcher resumes
 * after the game. The pending prompt is persisted in [Prefs], so it
 * survives even a launcher process death while the game runs.
 *
 * HOOK POINTS (all funnel through [AppRepository.launch], so every
 * launch path is covered with ONE hook — dock, Apps grid, search,
 * PIN-unlock and the phone companion's /api/launch):
 *  - [onGameLaunched]: called from AppRepository.launch() AFTER
 *    startActivity() returns, so detection can never delay the game
 *    opening — and only on a successful launch (a failed launch must
 *    not flip Performance Mode).
 *  - [onReturnHome]: called at the top of MainActivity /
 *    AppsActivity / AppSearchActivity onResume, BEFORE those
 *    activities read [Prefs.performanceMode] into FocusHelper /
 *    applyPersonalization(), so the restored value is what the home
 *    screen actually renders with.
 *  - [maybeShowPrompt]: posted after layout from the same onResume,
 *    so the dialog never fights the focus restore.
 *
 * KIDS MODE: the Performance Mode switch + restore still apply (they
 * are in-app and invisible to the child), but the prompt is NEVER
 * shown — it opens system Settings, which must not be reachable from
 * inside Kids Mode.
 */
object GameMode {

    // ---- Detection ----

    /**
     * True when [pkg] is a game, from real PackageManager data only —
     * never a hardcoded list, never a label guess:
     *  1. The app's own manifest category is CATEGORY_GAME
     *     (ApplicationInfo.category, API 26+).
     *  2. The app declares android:isGame="true"
     *     (ApplicationInfo.FLAG_IS_GAME, API 26+).
     *  3. The app has a launcher activity whose ApplicationInfo carries
     *     the game category/flag (same signals, enumerated once via the
     *     MAIN/LAUNCHER query and cached — see [gamePackages]).
     *
     * PACKAGE VISIBILITY (targetSdk 34): (1) and (2) read the app by
     * package name — every launchable app is already visible through
     * the manifest's MAIN/LAUNCHER + MAIN/LEANBACK_LAUNCHER <queries>,
     * so getApplicationInfo() works for any app on the dock/grid, and
     * (3) queries that same MAIN/LAUNCHER intent, so it sees exactly
     * those packages. All three checks are best-effort: any PM failure
     * means "not a game", never a crash, never a fake positive.
     */
    fun isGame(context: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        val pm = context.packageManager
        try {
            @Suppress("DEPRECATION")
            val ai = pm.getApplicationInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (ai.category == ApplicationInfo.CATEGORY_GAME) return true
                if (ai.flags and ApplicationInfo.FLAG_IS_GAME != 0) return true
            }
        } catch (e: Exception) {
            // Unknown package (uninstalled between list and launch) or
            // a visibility gap: fall through to the intent query.
        }
        return pkg in gamePackages(context)
    }

    /** Packages with a CATEGORY_GAME launcher activity. The query is a
     * binder call, so the result is cached process-wide and dropped
     * only when the installed set can have changed — see
     * [invalidateCache], called from AppRepository.invalidateCache().
     *
     * v1.4.0 coordinator fix: there is no Intent.CATEGORY_GAME, so the
     * query enumerates ACTION_MAIN + CATEGORY_LAUNCHER activities (the
     * same set the manifest <queries> already makes visible) and keeps
     * the ones whose ApplicationInfo carries the game category/flag —
     * the same signals (1) and (2) above, computed once and cached. */
    @Volatile
    private var cachedGamePkgs: Set<String>? = null
    private val gameCacheLock = Any()

    private fun gamePackages(context: Context): Set<String> {
        cachedGamePkgs?.let { return it }
        synchronized(gameCacheLock) {
            cachedGamePkgs?.let { return it }
            val pkgs = try {
                val intent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                context.packageManager.queryIntentActivities(intent, 0)
                    .mapNotNull { it.activityInfo?.applicationInfo }
                    .filter {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                            (it.category == ApplicationInfo.CATEGORY_GAME ||
                                (it.flags and ApplicationInfo.FLAG_IS_GAME != 0))
                    }
                    .map { it.packageName }
                    .toSet()
            } catch (e: Exception) {
                emptySet()
            }
            cachedGamePkgs = pkgs
            return pkgs
        }
    }

    /** Drop the cached CATEGORY_GAME result (install / remove /
     * replace can change which apps are games). Called from
     * AppRepository.invalidateCache(), which already runs on every
     * package broadcast in all three launcher activities. */
    fun invalidateCache() {
        synchronized(gameCacheLock) { cachedGamePkgs = null }
    }

    // ---- Launch: switch Performance Mode on ----

    /**
     * Called after a successful launch. Non-games return false and
     * change nothing. For a game: remember the Performance Mode state
     * from BEFORE the game (only when no game session is already
     * active — a second game launched mid-session must not overwrite
     * the saved state), switch Performance Mode ON, and record the
     * game so the return-home prompt knows what was played.
     * Runs after startActivity(), never before it — detection cost is
     * kept off the launch path entirely.
     */
    fun onGameLaunched(context: Context, prefs: Prefs, pkg: String): Boolean {
        if (!isGame(context, pkg)) return false
        if (!prefs.gameModeActive) {
            prefs.gameModePrevPerf = prefs.performanceMode
            prefs.gameModeActive = true
        }
        prefs.performanceMode = true
        FocusHelper.performanceMode = true
        prefs.gameModePromptPkg = pkg
        return true
    }

    // ---- Return home: restore, and say which game was played ----

    /**
     * Called at the top of the launcher activities' onResume. When no
     * game session is active this is a no-op (returns null) — the
     * normal case (return from Settings, first launch, ...).
     * When a game session IS active, the user has just exited a game
     * back to the launcher: restore the Performance Mode state from
     * before the game (if it was OFF, turn it back OFF; if it was
     * already ON, leave it ON), clear the session, and return the game
     * package so the caller can offer the picture-settings prompt.
     * The prompt package is consumed here — one offer per game
     * session, never a repeat on the next resume.
     */
    fun onReturnHome(prefs: Prefs): String? {
        if (!prefs.gameModeActive) return null
        prefs.gameModeActive = false
        if (!prefs.gameModePrevPerf) {
            prefs.performanceMode = false
            FocusHelper.performanceMode = false
        }
        val pkg = prefs.gameModePromptPkg
        prefs.gameModePromptPkg = null
        return pkg
    }

    // ---- Prompt: one-tap offer to open the picture settings ----

    /**
     * Shows the Game Mode offer for the game just exited: title +
     * plain-language message, then three remote-navigable rows in the
     * same Neon style as [NeonMenu] (glowing focus frame on every row,
     * first row focused on open, Back dismisses). Never shown in Kids
     * Mode (it opens system Settings) or after the user chose
     * "Don't ask again" — the Performance Mode auto-switch still
     * applies in both cases. Callers post this after layout from
     * onResume; it is a no-op when the activity is finishing.
     */
    fun maybeShowPrompt(activity: Activity, prefs: Prefs, pkg: String) {
        if (prefs.kidsMode) return
        if (prefs.gameModeNoPrompt) return
        if (activity.isFinishing) return
        val label = gameLabel(activity, pkg)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val titleView = TextView(activity).apply {
            text = activity.getString(R.string.gamemode_prompt_title, label)
            setTextColor(Color.WHITE)
            textSize = 24f
            setPadding(8, 0, 8, 12)
        }
        container.addView(titleView)
        val messageView = TextView(activity).apply {
            text = activity.getString(R.string.gamemode_prompt_message)
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(8, 0, 8, 20)
        }
        container.addView(messageView)

        val dialog = AlertDialog.Builder(
            activity, android.R.style.Theme_Material_Dialog_NoActionBar
        ).setView(container).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)

        val entries = listOf(
            activity.getString(R.string.gamemode_open_picture_settings) to {
                // Opens the system picture settings; the mode switch
                // itself is the user's tap there, never faked here.
                PictureMode.openPictureSettings(activity)
            },
            activity.getString(R.string.gamemode_dont_ask_again) to {
                prefs.gameModeNoPrompt = true
            },
            activity.getString(R.string.gamemode_not_now) to { }
        )
        var first: TextView? = null
        for ((text, onPick) in entries) {
            val row = TextView(activity).apply {
                this.text = text
                setTextColor(Color.WHITE)
                textSize = 20f
                setPadding(24, 18, 24, 18)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            FocusHelper.attach(row, 12f)
            row.setOnClickListener { dialog.dismiss(); onPick() }
            container.addView(row)
            if (first == null) first = row
        }
        dialog.setOnShowListener { first?.requestFocus() }
        dialog.show()
    }

    /** Real display label from PackageManager; the package name when
     * the label cannot be read (never a placeholder label). */
    private fun gameLabel(context: Context, pkg: String): String {
        return try {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai)?.toString()
                ?.takeIf { it.isNotBlank() } ?: pkg
        } catch (e: Exception) {
            pkg
        }
    }
}
