package com.sc.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Quick Control redesign (v1.4.20) — shared row kit.
 *
 * The approved mock is drawn at 1920x1080, so every mock pixel is
 * scaled by the real screen width / 1920. That keeps the compact
 * card (~61% of the width), the row heights and the text sizes in
 * the same proportions on any TV.
 *
 * WHY THIS EXISTS: the old panel drew light menu-surface rows
 * (Colors.attachMenuRow, bar color) directly over the live
 * wallpaper, so text garbled against the photo. Every surface here
 * is FULLY OPAQUE solid navy — nothing from the wallpaper can show
 * through a row — and the card sits over a heavily dimmed scrim.
 *
 * - Rows: solid #161E3A fill, 1px edge, 14px corners. Focused row:
 *   gold 2px frame + blue-tinted fill + the v1.4.19 move blip
 *   (same hook as Colors.attachMenuRow / FocusHelper.attach).
 * - Sliders: [QcSlider] draws a real track + blue fill + round
 *   white thumb. NEVER character-block bars (▮▯) — those are gone
 *   from Quick Control entirely in v1.4.20.
 * - Wi-Fi toggle: [QcToggle] draws a real switch (blue ON with
 *   white knob, grey OFF).
 * - Header bolt: [QcBolt] draws the gold lightning tile.
 *
 * Used by QuickControlActivity and by BluetoothQuickConnect.render(),
 * so the Bluetooth section matches the rest of the panel.
 */
object QcRows {

    // ---- palette (all opaque) ----
    val NAVY_TOP = Color.parseColor("#0C1430")
    val NAVY_BOTTOM = Color.parseColor("#0A1128")
    val ROW_FILL = Color.parseColor("#161E3A")
    val ROW_EDGE = Color.parseColor("#1C2540")
    val FOCUS_FILL = Color.parseColor("#113669")
    val GOLD = Color.parseColor("#F5C518")
    val BLUE = Color.parseColor("#1E90FF")
    val SKY = Color.parseColor("#38BDF8")
    val WHITE = Color.WHITE
    val MUTED = Color.parseColor("#9FB0D8")
    val MUTED2 = Color.parseColor("#8A9CC4")
    val LIGHT = Color.parseColor("#C7D3EE")
    val FAINT = Color.parseColor("#6E7FA8")
    val TRACK = Color.parseColor("#3B4159")
    val CHIP_DIM_BG = Color.parseColor("#2A3454")
    val DARK_TEXT = Color.parseColor("#0A1128")

    /** Mock-pixel scale: real screen width / 1920. */
    fun scale(context: Context): Float =
        context.resources.displayMetrics.widthPixels / 1920f

    /** Mock px -> real px. */
    fun px(context: Context, mockPx: Float): Float = mockPx * scale(context)

    /** Mock px -> real px, int. */
    fun pxI(context: Context, mockPx: Float): Int = px(context, mockPx).toInt()

    /** Text size: mock px scaled by screen AND the user's font scale. */
    fun textPx(context: Context, mockPx: Float): Float =
        mockPx * scale(context) * Prefs(context).fontScale()

    private fun strokeI(context: Context, mockPx: Float): Int =
        px(context, mockPx).toInt().coerceAtLeast(1)

    // ---- card + pill backgrounds ----

    /** The centered card: opaque navy gradient, blue Neon border. */
    fun cardBackground(context: Context): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(NAVY_TOP, NAVY_BOTTOM)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = px(context, 28f)
            setStroke(strokeI(context, 2f), Color.argb(140, 30, 144, 255))
        }

    /** The "Back to close" pill: transparent fill, faint outline. */
    fun pillBackground(context: Context): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = px(context, 999f)
            setColor(Color.TRANSPARENT)
            setStroke(strokeI(context, 1f), Color.argb(90, 148, 163, 184))
        }

    // ---- row backgrounds + focus ----

    fun rowBackground(context: Context, focused: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = px(context, 14f)
            if (focused) {
                setColor(FOCUS_FILL)
                setStroke(strokeI(context, 2f), GOLD)
            } else {
                setColor(ROW_FILL)
                setStroke(strokeI(context, 1f), ROW_EDGE)
            }
        }

    /**
     * Gold Neon focus frame for a row, with the move blip on focus
     * gain (same hook as Colors.attachMenuRow, so the row never
     * ticks twice — this is the ONLY focus listener on the row).
     */
    fun attachFocus(row: View) {
        row.background = rowBackground(row.context, false)
        row.onFocusChangeListener = View.OnFocusChangeListener { v, focused ->
            v.background = rowBackground(v.context, focused)
            if (focused) ToneSounds.play(v.context, ToneSounds.Action.MOVE)
        }
    }

    // ---- row builders ----

    /** A focusable horizontal row (56px mock height, 8px gap below). */
    fun row(context: Context): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pxI(context, 20f), 0, pxI(context, 20f), 0)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                pxI(context, 56f)
            ).apply { bottomMargin = pxI(context, 8f) }
            QcRows.attachFocus(this)
        }

    /** A slider row (74px mock height — room for the thumb). */
    fun sliderRow(context: Context): LinearLayout =
        row(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                pxI(context, 74f)
            ).apply { bottomMargin = pxI(context, 8f) }
        }

    /** Row icon glyph (emoji / symbol), 26px, sky blue (gold for brightness). */
    fun icon(context: Context, glyph: String, gold: Boolean = false): TextView =
        TextView(context).apply {
            text = glyph
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px(context, 26f))
            setTextColor(if (gold) GOLD else SKY)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                pxI(context, 28f), ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = pxI(context, 18f) }
        }

    /** Row label, 23px semibold white, one line. */
    fun label(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 23f))
            setTextColor(WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
        }

    /** Secondary text after a label (e.g. the Wi-Fi network name). */
    fun sub(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 18f))
            setTextColor(MUTED)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = pxI(context, 12f) }
        }

    /** Right-side value (e.g. "Off"), 21px semibold light. */
    fun value(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 21f))
            setTextColor(LIGHT)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
        }

    /** Slider value ("16 / 100", "40%"), 24px bold, right-aligned. */
    fun sliderValue(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 24f))
            setTextColor(WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.END
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                pxI(context, 112f), ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = pxI(context, 18f) }
        }

    /** Chevron "›" at the end of a navigation row. */
    fun chevron(context: Context): TextView =
        TextView(context).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px(context, 26f))
            setTextColor(Color.parseColor("#7E90B8"))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = pxI(context, 12f) }
        }

    /** Flexible spacer that pushes everything after it to the right. */
    fun spacer(context: Context): View =
        View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }

    /** State pill: gold bg + dark text when [gold], dim bg + light text otherwise. */
    fun chip(context: Context, text: String, gold: Boolean): TextView =
        TextView(context).apply {
            styleChip(context, this, text, gold)
        }

    fun styleChip(context: Context, chip: TextView, text: String, gold: Boolean) {
        chip.text = text
        chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 17f))
        chip.typeface = android.graphics.Typeface.DEFAULT_BOLD
        chip.setPadding(
            pxI(context, 14f), pxI(context, 6f),
            pxI(context, 14f), pxI(context, 6f)
        )
        chip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = px(context, 999f)
            if (gold) {
                setColor(GOLD)
                chip.setTextColor(DARK_TEXT)
            } else {
                setColor(CHIP_DIM_BG)
                chip.setTextColor(LIGHT)
            }
        }
    }

    /** Gold section label with a divider rule (CONNECTION / SOUND / …). */
    fun sectionLabel(context: Context, text: String): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = pxI(context, 16f)
                bottomMargin = pxI(context, 10f)
            }
            addView(TextView(context).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 14f))
                setTextColor(GOLD)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.21f
            })
            addView(View(context).apply {
                setBackgroundColor(Color.argb(70, 245, 197, 24))
                layoutParams = LinearLayout.LayoutParams(
                    0, pxI(context, 1f), 1f
                ).apply { marginStart = pxI(context, 14f) }
            })
        }

    /** Small hint line under a row (brightness permission / Bluetooth). */
    fun hint(context: Context, text: String, italic: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx(context, 17f))
            setTextColor(MUTED2)
            if (italic) setTypeface(typeface, android.graphics.Typeface.ITALIC)
            setPadding(pxI(context, 8f), pxI(context, 2f), pxI(context, 8f), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = pxI(context, 8f) }
        }
}

/**
 * Real slider: thin track + blue-Neon fill + round white thumb.
 * Drawn with Canvas — no character bars anywhere. [fraction] is 0..1.
 */
class QcSlider(context: Context) : View(context) {

    var fraction: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val s = QcRows.scale(context)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.TRACK
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.SKY
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 56, 189, 248)
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.BLUE
        style = Paint.Style.STROKE
        strokeWidth = 3f * s
    }

    init {
        layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = (18f * s).toInt() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            (32f * s).toInt()
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val thumbR = 14f * s
        val inset = thumbR + 2f * s
        val left = inset
        val right = width - inset
        val cy = height / 2f
        val trackH = 8f * s
        val r = trackH / 2f
        canvas.drawRoundRect(left, cy - r, right, cy + r, r, r, trackPaint)
        val fillW = (right - left) * fraction
        if (fillW > 0f) {
            canvas.drawRoundRect(left, cy - r, left + fillW, cy + r, r, r, fillPaint)
        }
        val tx = left + fillW
        canvas.drawCircle(tx, cy, 20f * s, glowPaint)
        canvas.drawCircle(tx, cy, thumbR, thumbPaint)
        canvas.drawCircle(tx, cy, thumbR, thumbRingPaint)
    }
}

/**
 * Real toggle switch: blue ON with the white knob right, grey OFF
 * with the knob left. [on] is the real state — never faked.
 */
class QcToggle(context: Context) : View(context) {

    var on: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val s = QcRows.scale(context)
    private val onPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.BLUE
        style = Paint.Style.FILL
    }
    private val offPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3A4666")
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 30, 144, 255)
        style = Paint.Style.FILL
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((78f * s).toInt(), (40f * s).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = height / 2f
        if (on) {
            canvas.drawRoundRect(
                -4f * s, -4f * s, width + 4f * s, height + 4f * s,
                r + 4f * s, r + 4f * s, glowPaint
            )
        }
        canvas.drawRoundRect(
            0f, 0f, width.toFloat(), height.toFloat(), r, r,
            if (on) onPaint else offPaint
        )
        val knobR = 16f * s
        val kx = if (on) width - 20f * s else 20f * s
        canvas.drawCircle(kx, height / 2f, knobR, knobPaint)
    }
}

/**
 * Gold lightning tile for the Quick Control header (drawn bolt —
 * a "⚡" glyph would render as emoji and clash with the gold tile).
 * The bolt path is the mock's SVG bolt, scaled into a 52px tile.
 */
class QcBolt(context: Context) : View(context) {

    private val s = QcRows.scale(context)
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.GOLD
        style = Paint.Style.FILL
    }
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = QcRows.DARK_TEXT
        style = Paint.Style.FILL
    }
    private val boltPath = Path().apply {
        // SVG viewBox 24x24: M13 2 L4.5 13.5 H11 L9.5 22 L19 10 H12.5 Z
        val k = 1.25f * s // bolt drawn at 30px inside the 52px tile
        val ox = 11f * s
        val oy = 11f * s
        moveTo(ox + 13f * k, oy + 2f * k)
        lineTo(ox + 4.5f * k, oy + 13.5f * k)
        lineTo(ox + 11f * k, oy + 13.5f * k)
        lineTo(ox + 9.5f * k, oy + 22f * k)
        lineTo(ox + 19f * k, oy + 10f * k)
        lineTo(ox + 12.5f * k, oy + 10f * k)
        close()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (52f * s).toInt()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = 14f * s
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, tilePaint)
        canvas.drawPath(boltPath, boltPaint)
    }
}
