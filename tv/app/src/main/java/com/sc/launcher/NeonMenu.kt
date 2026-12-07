package com.sc.launcher

import android.app.AlertDialog
import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Neon context menu — the long-press-OK menu on any app tile.
 *
 * REMOTE-ONLY RULE: every entry is a focusable view with the glowing focus
 * frame, the dialog opens with the first entry focused, and D-pad + OK +
 * Back fully operate it. No touch-only or swipe-only interaction exists.
 * The same menu is also reachable without long-press: the MENU key on the
 * remote opens it for the focused tile (see MainActivity/AppsActivity),
 * because some remotes have no long-press.
 */
object NeonMenu {

    data class Entry(val label: String, val onPick: () -> Unit)

    fun show(context: Context, title: String, entries: List<Entry>) {
        if (entries.isEmpty()) return
        // v1.4.19: menu-open chime (also suppresses the move tick
        // from the dialog's own first-entry focus, so opening is
        // one chime, not two).
        ToneSounds.play(context, ToneSounds.Action.MENU)
        // v1.4.10 (item 9): the dialog is a menu surface — its
        // window takes the chosen bar color (or keeps card_bg when
        // unset) and its text flips to dark on a light pick. The
        // neon focus frame on the entries stays visible either way.
        val barColor = Prefs(context).barColor
        val textColor = Colors.menuTextColor(barColor)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val titleView = TextView(context).apply {
            text = title
            setTextColor(textColor)
            textSize = 24f
            setPadding(8, 0, 8, 20)
        }
        container.addView(titleView)

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setView(container)
            .create()
        val barBg = Colors.menuSurfaceBackground(context, barColor, 24f)
        if (barBg != null) dialog.window?.setBackgroundDrawable(barBg)
        else dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)

        var first: TextView? = null
        // v1.4.19: closing the menu with Back plays the back blip
        // (menu close). Picking an entry dismisses too, but that
        // already played the select blip on the OK key — so only
        // sound when the dismiss was NOT a pick.
        var picked = false
        for (entry in entries) {
            val row = TextView(context).apply {
                text = entry.label
                setTextColor(textColor)
                textSize = 20f
                setPadding(24, 18, 24, 18)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            // Same bar-colored row treatment as the Settings rows, so
            // the entry fill matches the dialog window instead of
            // snapping back to dark navy on focus change.
            Colors.attachMenuRow(row, barColor, 12f)
            row.setOnClickListener { picked = true; dialog.dismiss(); entry.onPick() }
            container.addView(row)
            if (first == null) first = row
        }
        dialog.setOnDismissListener { if (!picked) ToneSounds.play(context, ToneSounds.Action.BACK) }
        dialog.setOnShowListener { first?.requestFocus() }
        dialog.show()
    }
}
