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
 */
object FocusHelper {
    var performanceMode: Boolean = false
    var accent: Int = Color.parseColor("#1E90FF")
    /** Tile corner shape: "rounded" | "square" | "circle" (from Prefs/themes). */
    var iconShape: String = "rounded"
    /** Tile icon style: "neon" | "flat" (from Prefs). */
    var iconStyle: String = "neon"

    /** Attach the glowing focus frame to any focusable tile/view. */
    fun attach(view: View, baseRadiusDp: Float = 20f) {
        val density = view.resources.displayMetrics.density
        val radius = when (iconShape) {
            "square" -> 4f * density
            "circle" -> 100f * density // pill/circle corners on the tile
            else -> baseRadiusDp * density
        }
        view.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
            val flat = iconStyle == "flat"
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                // Flat style: focused background stays the base colour.
                setColor(if (focused && !flat) 0xFF1A2E6B.toInt() else 0xFF101F4A.toInt())
                setStroke(
                    // Flat style: 2dp solid accent stroke on focus (neon: 4dp).
                    if (focused) ((if (flat) 2 else 4) * density).toInt() else (1 * density).toInt(),
                    if (focused) accent else 0xFF1E2F5E.toInt()
                )
            }
            v.background = bg
            // Flat style: no scale-up at all (same as Performance Mode).
            if (!performanceMode && !flat) {
                v.animate().scaleX(if (focused) 1.06f else 1f)
                    .scaleY(if (focused) 1.06f else 1f)
                    .setDuration(120).start()
            } else {
                v.scaleX = 1f; v.scaleY = 1f
            }
        }
    }
}
