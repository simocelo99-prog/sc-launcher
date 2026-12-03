package com.sc.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.random.Random

/**
 * Hero banner art: night-city skyline silhouette with lit windows and a
 * neon arch, drawn programmatically — no image asset (keeps the APK light).
 */
class SkylineView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val buildings = listOf(
        // x, width, height (fractions of view size)
        Triple(0.02f, 0.05f, 0.42f), Triple(0.08f, 0.04f, 0.58f),
        Triple(0.13f, 0.06f, 0.38f), Triple(0.20f, 0.045f, 0.66f),
        Triple(0.25f, 0.05f, 0.48f), Triple(0.31f, 0.04f, 0.60f),
        Triple(0.36f, 0.055f, 0.40f), Triple(0.42f, 0.04f, 0.55f),
        Triple(0.47f, 0.05f, 0.72f), Triple(0.53f, 0.045f, 0.50f),
        Triple(0.58f, 0.06f, 0.62f), Triple(0.65f, 0.04f, 0.44f),
        Triple(0.70f, 0.05f, 0.58f), Triple(0.76f, 0.045f, 0.40f),
        Triple(0.81f, 0.055f, 0.64f), Triple(0.87f, 0.04f, 0.48f),
        Triple(0.92f, 0.05f, 0.56f)
    )
    private val windows = buildings.map { Random(42).nextFloat() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        // Dusk sky.
        val grad = android.graphics.LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF1B2A6B.toInt(), 0xFF3B1D7A.toInt(), 0xFF0A1030.toInt()),
            null, android.graphics.Shader.TileMode.CLAMP
        )
        paint.shader = grad
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        // Neon arch (right side, like the mockup).
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 9f
        paint.color = Color.parseColor("#00D4FF")
        val arch = Path().apply {
            moveTo(w * 0.72f, h)
            quadraticBezierTo(w * 0.86f, h * 0.05f, w * 0.98f, h * 0.55f)
        }
        canvas.drawPath(arch, paint)
        paint.style = Paint.Style.FILL
        // Buildings + lit windows.
        for ((i, b) in buildings.withIndex()) {
            val (fx, fw, fh) = b
            paint.color = 0xFF050A1E.toInt()
            canvas.drawRect(fx * w, h * (1f - fh), (fx + fw) * w, h, paint)
            paint.color = Color.argb(200, 255, 200, 90)
            var wy = h * (1f - fh) + 8f
            while (wy < h - 10f) {
                canvas.drawRect(fx * w + 4f, wy, fx * w + 10f, wy + 6f, paint)
                wy += 18f
            }
            windows[i]
        }
        // Water reflection strip at the bottom.
        paint.color = Color.argb(60, 0, 212, 255)
        canvas.drawRect(0f, h * 0.94f, w, h, paint)
    }
}
