package com.sc.launcher

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

/**
 * Neon focus handling (remote-only UI).
 *
 * - Focused view gets a glowing accent-coloured border (or a flat border
 *   in Performance Mode) plus a small scale-up — UNLESS Performance Mode
 *   is on, in which case there is NO scale animation at all.
 * - Icon style ([iconStyle], Phase 2): "neon" = the current look (4dp
 *   accent stroke on focus, focused fill 0xFF1A2E6B, 1.06 scale-up unless
 *   Performance Mode); "flat" = flat tile style (2dp solid accent stroke
 *   on focus, NO scale-up, focused background stays the base colour —
 *   no bright fill). Unfocused state is unchanged in both styles, and
 *   the radius logic ([iconShape]) is exactly the same either way.
 * - The scale animation is cosmetic only and never gates a click/launch:
 *   launch intents fire immediately from the click handler, independent
 *   of any animation.
 *
 * PERFORMANCE (v1.3.2): the focused/unfocused backgrounds are built ONCE
 * per view in [attach] (not on every focus change — the old code
 * allocated a new GradientDrawable per focus move) and the listener only
 * swaps between the two prebuilt drawables. The scale animation is
 * shortened to 60 ms. [attach] must run again when the appearance inputs
 * change (icon shape / style / accent) — adapters do that by recreating
 * their holders, and MainActivity re-attaches the Setting pill in
 * applyPersonalization().
 */
object FocusHelper {
    var performanceMode: Boolean = false
    var accent: Int = Color.parseColor("#1E90FF")
    /** Tile corner shape: "rounded" | "square" | "circle" (from Prefs/themes). */
    var iconShape: String = "rounded"
    /** Tile icon style: "neon" | "flat" (from Prefs). */
    var iconStyle: String = "neon"

    /** Attach the glowing focus frame to any focusable tile/view.
     *  [forceRounded] pins the corners to [baseRadiusDp] even when
     *  the user's icon shape is "circle" — the Apps / Hidden grids
     *  use this (v1.4.9 grid fix) so every tile stays a rounded
     *  rectangle like the home dock, instead of mixing circles and
     *  rounded tiles as focus moves through the grid. */
    fun attach(view: View, baseRadiusDp: Float = 20f, forceRounded: Boolean = false) {
        val density = view.resources.displayMetrics.density
        val radius = if (forceRounded) baseRadiusDp * density else when (iconShape) {
            "square" -> 4f * density
            "circle" -> 100f * density // pill/circle corners on the tile
            else -> baseRadiusDp * density
        }
        // Flat style: focused background stays the base colour.
        val flat = iconStyle == "flat"
        // One pair per view, built once here: the focus listener only
        // swaps between them, allocating nothing per focus change. (A
        // Drawable must not be shared across views — each view owns its
        // pair, so bounds/callbacks stay per-view.)
        val focusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(if (flat) 0xFF101F4A.toInt() else 0xFF1A2E6B.toInt())
            setStroke(((if (flat) 2 else 4) * density).toInt(), accent)
        }
        val unfocusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(0xFF101F4A.toInt())
            setStroke((1 * density).toInt(), 0xFF1E2F5E.toInt())
        }
        view.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
            v.background = if (focused) focusedBg else unfocusedBg
            // Flat style: no scale-up at all (same as Performance Mode).
            if (!performanceMode && !flat) {
                v.animate().scaleX(if (focused) 1.06f else 1f)
                    .scaleY(if (focused) 1.06f else 1f)
                    .setDuration(60).start()
            } else {
                v.scaleX = 1f; v.scaleY = 1f
            }
        }
    }
}
