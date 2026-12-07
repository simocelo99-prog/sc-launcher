package com.sc.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

/**
 * Bar & menu surface colors (v1.4.8) — SEPARATE from the 8 built-in
 * themes (Themes.kt), which drive the accent / glow / focus frame.
 * This picker recolors the dock strip (app bar) and the sidebar/menu
 * panel. Layout is untouched.
 *
 * v1.4.10: the chosen color ALSO recolors every menu surface — the
 * Settings panel + option rows, the NeonMenu dialogs, and the
 * sub-screen rows (Quick Control, Device Info, Prayer Times, Storage
 * Cleaner, App Search) and the update dialog. The helpers below
 * ([menuTextColor], [menuMutedTextColor], [menuGoldTextColor],
 * [menuSurfaceBackground], [attachMenuRow]) are the single place
 * that decides how a menu surface looks for a picked color, so every
 * screen stays consistent. Dock tiles keep tile_bg and the weather
 * card keeps card_bg — only menu/surface backgrounds are recolored.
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
 * The same rule applies to every v1.4.10 menu surface: light pick
 * -> dark text ([menuTextColor] / [isLight]).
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
     * 37 swatches (v1.4.11): the v1.4.10 set of 29 (the 8 theme accent
     * colors (Themes.kt BUILTIN glows) + 8 named colors + the current
     * dark navy + 12 modern colors) + 8 soft, muted, eye-comforting
     * colors (v1.4.11). "Deep Crimson" is the classic crimson
     * #DC143C — plain "Crimson" is already the theme crimson
     * #E63946, so the new swatch carries its own name instead of
     * duplicating the label. Every hex is distinct from the other
     * swatches. Backup/restore stores the hex string (see
     * BackupManager), so new colors survive a backup round-trip
     * exactly like the original 17.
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
        Swatch("#0A1A33", R.string.color_dark_navy),
        // 12 modern colors (v1.4.10).
        Swatch("#DC143C", R.string.color_deep_crimson),
        Swatch("#F43F5E", R.string.color_rose),
        Swatch("#FF7F50", R.string.color_coral),
        Swatch("#34D399", R.string.color_mint),
        Swatch("#40E0D0", R.string.color_turquoise),
        Swatch("#6366F1", R.string.color_indigo),
        Swatch("#A855F7", R.string.color_violet),
        Swatch("#C4B5FD", R.string.color_lavender),
        Swatch("#FFDAB9", R.string.color_peach),
        Swatch("#38BDF8", R.string.color_sky),
        Swatch("#D946EF", R.string.color_fuchsia),
        Swatch("#475569", R.string.color_slate),
        // 8 soft, muted, eye-comforting colors (v1.4.11) — Bar & menu
        // picker ONLY. They are NOT added to MODERN_GLOWS, so the
        // glow picker and the themes picker are unchanged.
        Swatch("#9CAF88", R.string.color_soft_sage),
        Swatch("#7C9EB2", R.string.color_dusty_blue),
        Swatch("#D9C5A5", R.string.color_warm_sand),
        Swatch("#B8A9C9", R.string.color_soft_lavender),
        Swatch("#6FA8A0", R.string.color_muted_teal),
        Swatch("#8A817C", R.string.color_warm_gray),
        Swatch("#E8B4A0", R.string.color_soft_peach),
        Swatch("#8A8B6C", R.string.color_olive)
    )

    /**
     * The same 12 modern colors as glow (accent) choices (v1.4.10,
     * item 11) — the Personalization "Lighting / glow color" picker
     * shows these next to its original 6 glows. Names come from the
     * same color_* strings as the bar palette, so one color has one
     * name everywhere. The hex is the data; the label shown is the
     * name only (no "(#…)" suffix — see SettingsActivity).
     */
    val MODERN_GLOWS = listOf(
        Swatch("#DC143C", R.string.color_deep_crimson),
        Swatch("#F43F5E", R.string.color_rose),
        Swatch("#FF7F50", R.string.color_coral),
        Swatch("#34D399", R.string.color_mint),
        Swatch("#40E0D0", R.string.color_turquoise),
        Swatch("#6366F1", R.string.color_indigo),
        Swatch("#A855F7", R.string.color_violet),
        Swatch("#C4B5FD", R.string.color_lavender),
        Swatch("#FFDAB9", R.string.color_peach),
        Swatch("#38BDF8", R.string.color_sky),
        Swatch("#D946EF", R.string.color_fuchsia),
        Swatch("#475569", R.string.color_slate)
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

    // ---- Menu surfaces (v1.4.10, item 9) ----
    // Every menu surface that a picked bar color recolors reads its
    // colors from here, so the Settings panel, the NeonMenu dialogs,
    // the sub-screen rows and the update dialog all match. DEFAULT
    // returns the exact v1.4.9 values (white / #B8C4E0 / gold), so
    // the unset look is pixel-identical to before. Text flips to dark
    // ONLY where it sits on the bar-colored surface — text that sits
    // on the wallpaper keeps its dark-background colors (callers must
    // not apply these to wallpaper text).

    /** Main text on a bar-colored surface: white, or dark navy on a light pick. */
    fun menuTextColor(color: Int): Int =
        if (color == DEFAULT || !isLight(color)) Color.WHITE else 0xFF0A1A33.toInt()

    /** Secondary text on a bar-colored surface: #B8C4E0, or dark slate on a light pick. */
    fun menuMutedTextColor(color: Int): Int =
        if (color == DEFAULT || !isLight(color)) Color.parseColor("#B8C4E0")
        else Color.parseColor("#334155")

    /** Gold accent text on a bar-colored surface: gold, or dark amber on a light pick
     *  (gold on a pale surface is unreadable). */
    fun menuGoldTextColor(color: Int): Int =
        if (color != DEFAULT && isLight(color)) Color.parseColor("#92400E")
        else Color.parseColor("#D4AF37")

    /**
     * A rounded surface background in the bar color, or null when
     * unset (caller keeps its XML drawable then). [radiusDp] matches
     * the surface it replaces: 24dp for panels/cards, 12dp for rows.
     */
    fun menuSurfaceBackground(context: Context, color: Int, radiusDp: Float = 12f): GradientDrawable? {
        if (color == DEFAULT) return null
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusDp * density
        }
    }

    /**
     * The focus frame for a menu row sitting on the chosen bar color.
     * Mirrors [FocusHelper.attach] exactly (same accent stroke, same
     * flat-style rules, NO scale-up — v1.4.11 removed the 60 ms 1.06x
     * scale from both helpers: it grew a MATCH_PARENT row ~3% past
     * each edge, so the focused row's edges shifted and its content
     * clipped at the screen edge) but uses [barColor] as the row's base
     * fill, so the focus listener never snaps the row back to dark navy
     * — [FocusHelper.attach] hardcodes its unfocused fill to 0xFF101F4A,
     * which is why a plain background set on a FocusHelper row is lost
     * the first time focus moves through it. DEFAULT delegates to
     * [FocusHelper.attach] unchanged (the row keeps tile_bg /
     * card_bg until focus moves, exactly as today). The initial
     * background is set at once, so the row is colored even before
     * it ever gains focus.
     */
    fun attachMenuRow(view: View, barColor: Int, baseRadiusDp: Float = 12f) {
        if (barColor == DEFAULT) {
            FocusHelper.attach(view, baseRadiusDp)
            return
        }
        val density = view.resources.displayMetrics.density
        val radius = when (FocusHelper.iconShape) {
            "square" -> 4f * density
            "circle" -> 100f * density
            else -> baseRadiusDp * density
        }
        val flat = FocusHelper.iconStyle == "flat"
        val focusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            // Darkened bar color so the focused row still reads as
            // focused against its unfocused neighbours, plus the
            // neon accent stroke.
            setColor(darken(barColor, 0.82f))
            setStroke(((if (flat) 2 else 4) * density).toInt(), FocusHelper.accent)
        }
        val unfocusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(barColor)
            setStroke((1 * density).toInt(), 0xFF1E2F5E.toInt())
        }
        view.background = unfocusedBg
        view.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
            v.background = if (focused) focusedBg else unfocusedBg
            // v1.4.19: focus move blip — same hook as
            // FocusHelper.attach (this branch is the bar-colored
            // twin; the DEFAULT branch delegates to FocusHelper, so
            // a row never ticks twice).
            if (focused) ToneSounds.play(v.context, ToneSounds.Action.MOVE)
            // v1.4.11: NO scale-up on focus, in any style or mode —
            // same reason as FocusHelper.attach (see there): the old
            // 1.06x scale grew the focused row past the screen edge.
            // Focus is background + accent stroke only; the reset
            // clears any scale left over from an earlier attach.
            v.scaleX = 1f; v.scaleY = 1f
        }
    }

    private fun darken(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
