package com.sc.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

/**
 * Bar & menu surface colors (v1.4.8) — SEPARATE from the 8 built-in
 * themes (Themes.kt), which drive the accent / glow / focus frame.
 * This picker recolors TWO surfaces only: the dock strip (app bar)
 * and the sidebar/menu panel. Layout is untouched.
 *
 * DEFAULT (0 = unset) is the v1.4.7 look: the dock keeps its
 * @drawable/dock_strip_bg and the sidebar keeps its #071233 panel,
 * so the out-of-the-box look is pixel-identical to v1.4.7 until the
 * user picks a color. Picking a color replaces both surfaces;
 * picking "Dark Navy" (#0A1A33) gives the dock back exactly (the
 * same solid color the strip uses today) and the sidebar the same
 * navy (1 shade off its #071233).
 *
 * Light colors: the sidebar's own text (logo + nav labels) flips to
 * dark navy so it stays readable (see MainActivity.applyBarColor);
 * dock tiles keep their own dark tile_bg, and the weather card keeps
 * its own dark card_bg, so their white text never needs flipping.
 */
object Colors {

    /** Unset: keep the v1.4.7 XML surfaces. Never a real palette color. */
    const val DEFAULT = 0

    /** The dock strip's current solid color (dock_strip_bg.xml). */
    const val DARK_NAVY = 0xFF0A1A33.toInt()

    /** The sidebar panel's current color (activity_main.xml). */
    const val SIDEBAR_NAVY = 0xFF071233.toInt()

    data class Swatch(val hex: String, val nameRes: Int)

    /**
     * 17 swatches: the 8 theme accent colors (Themes.kt BUILTIN
     * glows) + 8 named colors + the current dark navy. (The spec
     * said 16 but enumerated 17 — 8 + 8 + dark navy — and the navy
     * swatch is what lets the user get the original look back, so
     * all 17 are kept.)
     */
    val PALETTE = listOf(
        // 8 theme accent colors.
        Swatch("#22B8FF", R.string.color_neon),
        Swatch("#D4AF37", R.string.color_luxury_gold),
        Swatch("#E63946", R.string.color_crimson),
        Swatch("#10B981", R.string.color_emerald),
        Swatch("#0EA5E9", R.string.color_ocean_blue),
        Swatch("#8B5CF6", R.string.color_royal_purple),
        Swatch("#F97316", R.string.color_sunset_orange),
        Swatch("#1D4ED8", R.string.color_light),
        // 8 named colors (hexes chosen distinct from the theme accents).
        Swatch("#EF4444", R.string.color_red),
        Swatch("#EC4899", R.string.color_pink),
        Swatch("#FB923C", R.string.color_orange),
        Swatch("#FACC15", R.string.color_yellow),
        Swatch("#84CC16", R.string.color_lime),
        Swatch("#14B8A6", R.string.color_teal),
        Swatch("#06B6D4", R.string.color_cyan),
        Swatch("#FFFFFF", R.string.color_white),
        // The current dark navy, so the original look stays pickable.
        Swatch("#0A1A33", R.string.color_dark_navy)
    )

    /** True when white text on [color] is unreadable (WCAG luminance). */
    fun isLight(color: Int): Boolean {
        fun lin(c: Double) =
            if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        val r = Color.red(color) / 255.0
        val g = Color.green(color) / 255.0
        val b = Color.blue(color) / 255.0
        val lum = 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
        return lum > 0.4
    }

    /**
     * Recolor the two surfaces for [color]. DEFAULT restores the
     * v1.4.7 XML surfaces exactly (dock_strip_bg drawable + #071233
     * sidebar). A picked color: the dock strip gets the color at the
     * strip's usual translucency (alpha 0xCC, so the wallpaper still
     * shows through faintly) with the same 1dp #2A3A6B stroke and
     * 24dp corners as dock_strip_bg; the sidebar panel gets the
     * color opaque, as it is today.
     */
    fun applyBarColor(context: Context, dockStrip: View, sidebarScroll: View, color: Int) {
        if (color == DEFAULT) {
            dockStrip.setBackgroundResource(R.drawable.dock_strip_bg)
            sidebarScroll.setBackgroundColor(SIDEBAR_NAVY)
            return
        }
        val density = context.resources.displayMetrics.density
        dockStrip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(
                Color.argb(0xCC, Color.red(color), Color.green(color), Color.blue(color))
            )
            setStroke((1 * density).toInt(), Color.parseColor("#2A3A6B"))
            cornerRadius = 24 * density
        }
        sidebarScroll.setBackgroundColor(color)
    }
}
