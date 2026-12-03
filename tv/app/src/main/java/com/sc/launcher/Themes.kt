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
 */
data class ThemeDef(
    val id: String,
    val name: String,
    /** "#RRGGBB" glow / accent colour. */
    val glow: String,
    /** Wallpaper level: "neon" | "cinematic" | "black" | "custom". */
    val background: String,
    /** "rounded" | "square" | "circle". */
    val iconShape: String
)

object Themes {

    val BUILTIN = listOf(
        ThemeDef("neon-blue", "Neon Blue", "#22B8FF", "neon", "rounded"),
        ThemeDef("neon-gold", "Neon Gold", "#D4AF37", "neon", "rounded"),
        ThemeDef("midnight", "Midnight", "#8B5CF6", "black", "square"),
        ThemeDef("pure-black", "Pure Black", "#00D4FF", "black", "rounded")
    )

    fun byId(id: String): ThemeDef? = BUILTIN.firstOrNull { it.id == id }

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
