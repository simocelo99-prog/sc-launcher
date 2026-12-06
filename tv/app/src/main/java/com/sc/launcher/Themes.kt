package com.sc.launcher

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject

/**
 * SC Theme Store — v1 is a LOCAL gallery only: bundled themes plus the
 * user's own wallpapers received from the phone. No server, no downloads.
 *
 * A theme = glow colour + background (wallpaper level) + icon shape.
 * Applying a theme updates glow / background / icon shape live and
 * persists (single source of truth stays in [Prefs]).
 *
 * ACCENT = GLOW = FOCUS FRAME: the launcher has ONE accent colour
 * ([Prefs.accentColor]) — every activity sets FocusHelper.accent from
 * it, and the wallpaper arcs use it too — so a theme's `glow` drives
 * the accent, the glow and the focus-frame colour together, app-wide.
 *
 * v1.4.2: 8 built-in themes. "neon" is the default and looks EXACTLY
 * like the launcher before v1.4.2 (same glow #22B8FF, same "neon"
 * background, same rounded tiles). "light" is the Day theme: a light
 * sky gradient (dark slate at the top so the white top-bar clock and
 * the white activity titles stay readable — see WallpaperView).
 */
data class ThemeDef(
    val id: String,
    val name: String,
    /** "#RRGGBB" glow / accent / focus-frame colour. */
    val glow: String,
    /** Wallpaper level: "neon" | "cinematic" | "black" | "light" | "custom". */
    val background: String,
    /** "rounded" | "square" | "circle". */
    val iconShape: String
)

object Themes {

    val BUILTIN = listOf(
        ThemeDef("neon", "Neon", "#22B8FF", "neon", "rounded"),
        ThemeDef("luxury-gold", "Luxury Gold", "#D4AF37", "neon", "rounded"),
        ThemeDef("crimson", "Crimson", "#E63946", "black", "rounded"),
        ThemeDef("emerald", "Emerald", "#10B981", "black", "rounded"),
        ThemeDef("ocean-blue", "Ocean Blue", "#0EA5E9", "cinematic", "rounded"),
        ThemeDef("royal-purple", "Royal Purple", "#8B5CF6", "black", "rounded"),
        ThemeDef("sunset-orange", "Sunset Orange", "#F97316", "black", "rounded"),
        // Light / Day: deep-blue accent for contrast on the light
        // background (gold would wash out on near-white).
        ThemeDef("light", "Light", "#1D4ED8", "light", "rounded")
    )

    /**
     * Pre-v1.4.2 theme ids (renamed in v1.4.2) resolve to their nearest
     * new theme, so a stored themeId or an old backup / phone request
     * never points at nothing: "neon-blue" -> Neon, "neon-gold" ->
     * Luxury Gold, "midnight" -> Royal Purple, "pure-black" -> Ocean
     * Blue (closest: bright cyan-blue on black).
     */
    private val LEGACY_IDS = mapOf(
        "neon-blue" to "neon",
        "neon-gold" to "luxury-gold",
        "midnight" to "royal-purple",
        "pure-black" to "ocean-blue"
    )

    fun byId(id: String): ThemeDef? =
        BUILTIN.firstOrNull { it.id == id }
            ?: LEGACY_IDS[id]?.let { alias -> BUILTIN.firstOrNull { it.id == alias } }

    /** Apply a theme: glow + background + icon shape, live + persisted. */
    fun apply(prefs: Prefs, id: String): Boolean {
        val theme = byId(id) ?: return false
        prefs.themeId = theme.id
        prefs.accentColor = Color.parseColor(theme.glow)
        prefs.wallpaperLevel = theme.background
        prefs.iconShape = theme.iconShape
        return true
    }

    /** GET /api/themes payload. */
    fun toJsonArray(): JSONArray {
        val arr = JSONArray()
        for (t in BUILTIN) {
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("glow", t.glow)
                    .put("background", t.background)
                    .put("iconShape", t.iconShape)
            )
        }
        return arr
    }
}
