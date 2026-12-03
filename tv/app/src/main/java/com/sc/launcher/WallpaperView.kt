package com.sc.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import java.io.File
import kotlin.math.sin
import kotlin.random.Random

/**
 * Programmatic wallpaper — no downloaded images, no bundled bitmaps.
 * Levels: "neon" (blue/purple gradient + neon arcs + stars),
 * "cinematic" (purple dusk gradient + moon + mountain silhouettes),
 * "black" (plain black — lightest), "custom" (phone-sent JPEG from
 * internal storage, downscaled to 1920x1080 on receipt).
 *
 * Performance Mode forces the static level: no animated star twinkle.
 * The view never animates on its own; twinkle is a one-shot redraw driven
 * by a slow handler in MainActivity, disabled entirely in Performance Mode.
 */
class WallpaperView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var level: String = "neon"
        set(v) { field = v; customBitmap = null; invalidate() }
    var accent: Int = Color.parseColor("#1E90FF")
        set(v) { field = v; invalidate() }
    /** Performance Mode: static only, no twinkle, downscaled bitmap. */
    var staticOnly: Boolean = false
        set(v) { field = v; invalidate() }

    private var twinklePhase: Float = 0f
    private var customBitmap: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stars = List(90) { Random.nextFloat() to Random.nextFloat() }

    fun setTwinkle(phase: Float) {
        if (staticOnly) return
        twinklePhase = phase
        invalidate()
    }

    fun loadCustomImage(): Boolean {
        val file = File(context.filesDir, "wallpaper_custom.jpg")
        if (!file.exists()) return false
        return try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = 2 // Performance Mode: smaller icon cache / bitmap
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            customBitmap = BitmapFactory.decodeFile(file.absolutePath, opts)
            customBitmap != null
        } catch (e: Exception) {
            false
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        when (level) {
            "black" -> canvas.drawColor(Color.BLACK)
            "custom" -> {
                val bmp = customBitmap ?: run { loadCustomImage(); customBitmap }
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, Rect(0, 0, width, height), paint)
                } else canvas.drawColor(Color.BLACK)
            }
            "cinematic" -> drawCinematic(canvas, w, h)
            else -> drawNeon(canvas, w, h)
        }
    }

    private fun drawNeon(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF04081A.toInt(), 0xFF0A1738.toInt(), 0xFF131B4D.toInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        // Stars (twinkle only when animated).
        for ((sx, sy) in stars) {
            val a = if (staticOnly) 140
            else (110 + 90 * sin(twinklePhase + sx * 20f)).toInt().coerceIn(40, 220)
            paint.color = Color.argb(a, 255, 255, 255)
            canvas.drawCircle(sx * w, sy * h, 1.6f, paint)
        }
        // Neon arcs, top-right (echoes the mockup's glowing rings).
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 7f
        paint.color = accent
        paint.alpha = 110
        canvas.drawArc(w * 0.55f, -h * 0.55f, w * 1.35f, h * 0.45f, 20f, 150f, false, paint)
        paint.color = Color.parseColor("#8B5CF6")
        paint.alpha = 80
        canvas.drawArc(w * 0.62f, -h * 0.45f, w * 1.28f, h * 0.35f, 30f, 130f, false, paint)
        paint.style = Paint.Style.FILL
        paint.alpha = 255
    }

    private fun drawCinematic(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF1B1035.toInt(), 0xFF4A1D6B.toInt(), 0xFF0A0A1A.toInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        // Moon + glow.
        paint.color = Color.parseColor("#F5D76E")
        canvas.drawCircle(w * 0.78f, h * 0.22f, h * 0.09f, paint)
        paint.color = Color.argb(40, 245, 215, 110)
        canvas.drawCircle(w * 0.78f, h * 0.22f, h * 0.16f, paint)
        // Mountain silhouettes.
        paint.color = 0xFF12082B.toInt()
        val path = android.graphics.Path().apply {
            moveTo(0f, h)
            lineTo(0f, h * 0.72f); lineTo(w * 0.22f, h * 0.45f)
            lineTo(w * 0.45f, h * 0.68f); lineTo(w * 0.68f, h * 0.5f)
            lineTo(w * 0.88f, h * 0.7f); lineTo(w, h * 0.6f)
            lineTo(w, h); close()
        }
        canvas.drawPath(path, paint)
    }
}
