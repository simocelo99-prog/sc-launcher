package com.sc.launcher

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

/**
 * Neon focus handling (remote-only UI).
 *
 * - Focused view gets a glowing accent-coloured border (or a flat border
 *   in Performance Mode). Focus changes background and border ONLY —
 *   never size or position (v1.4.11): the old 1.06x scale-up grew a
 *   MATCH_PARENT row ~3% past each edge, so the focused row's content
 *   clipped at the screen edge (prayer rows + Settings rows, field
 *   photos 2026-12-07). A focused row's edges are now identical to
 *   its unfocused edges.
 * - Icon style ([iconStyle], Phase 2): "neon" = the current look (4dp
 *   accent stroke on focus, focused fill 0xFF1A2E6B); "flat" = flat tile
 *   style (2dp solid accent stroke on focus, focused background stays
 *   the base colour — no bright fill). Unfocused state is unchanged in
 *   both styles, and the radius logic ([iconShape]) is exactly the
 *   same either way.
 * - The focus frame never gates a click/launch: launch intents fire
 *   immediately from the click handler, independent of focus state.
 *
 * PERFORMANCE (v1.3.2): the focused/unfocused backgrounds are built ONCE
 * per view in [attach] (not on every focus change — the old code
 * allocated a new GradientDrawable per focus move) and the listener only
 * swaps between the two prebuilt drawables. [attach] must run again when
 * the appearance inputs change (icon shape / style / accent) — adapters
 * do that by recreating their holders, and MainActivity re-attaches the
 * Setting pill in applyPersonalization().
 * v1.4.11: the 60 ms scale-up that used to run here is GONE — focus
 * must never resize or move a view (see the class KDoc).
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
            // v1.4.19: focus move blip — one soft tick per real focus
            // move (throttled inside ToneSounds; silent when sounds
            // are off). Focus is the navigation, so this one hook
            // covers the dock, the grids, Settings rows, dialogs and
            // the PIN cells — no per-screen wiring needed.
            if (focused) ToneSounds.play(v.context, ToneSounds.Action.MOVE)
            // v1.4.11: NO scale-up on focus, in any style or mode.
            // The old code animated scaleX/scaleY to 1.06f here, which
            // grew a MATCH_PARENT row ~3% past each edge — the focused
            // row's edges shifted and its content clipped at the screen
            // edge (prayer rows + Settings rows, field 2026-12-07).
            // Focus is background + accent stroke only, so the focused
            // and unfocused edges are identical. The reset below also
            // clears any scale a view picked up from an earlier attach.
            v.scaleX = 1f; v.scaleY = 1f
        }
    }
}
