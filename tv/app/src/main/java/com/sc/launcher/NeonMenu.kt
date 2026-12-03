package com.sc.launcher

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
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
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val titleView = TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 24f
            setPadding(8, 0, 8, 20)
        }
        container.addView(titleView)

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setView(container)
            .create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.card_bg)

        var first: TextView? = null
        for (entry in entries) {
            val row = TextView(context).apply {
                text = entry.label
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
            row.setOnClickListener { dialog.dismiss(); entry.onPick() }
            container.addView(row)
            if (first == null) first = row
        }
        dialog.setOnShowListener { first?.requestFocus() }
        dialog.show()
    }
}
