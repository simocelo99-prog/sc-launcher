package com.sc.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import java.util.Calendar
import kotlin.math.cos
import kotlin.math.sin

/** Analog clock face (Personalization > Clock shape = "analog"). */
class AnalogClockView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var accent: Int = Color.parseColor("#1E90FF")

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f; val cy = height / 2f
        val r = (minOf(width, height) / 2f) - 8f
        // Face.
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#0A1738")
        canvas.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 6f
        paint.color = accent
        canvas.drawCircle(cx, cy, r, paint)
        // Gold hour ticks.
        paint.color = Color.parseColor("#D4AF37")
        paint.strokeWidth = 5f
        for (i in 0 until 12) {
            val a = Math.toRadians((i * 30).toDouble())
            val x1 = cx + (r - 16) * sin(a).toFloat()
            val y1 = cy - (r - 16) * cos(a).toFloat()
            val x2 = cx + (r - 4) * sin(a).toFloat()
            val y2 = cy - (r - 4) * cos(a).toFloat()
            canvas.drawLine(x1, y1, x2, y2, paint)
        }
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR) + cal.get(Calendar.MINUTE) / 60f
        val min = cal.get(Calendar.MINUTE) + cal.get(Calendar.SECOND) / 60f
        // Hands.
        paint.style = Paint.Style.STROKE
        paint.color = Color.WHITE
        paint.strokeWidth = 9f
        drawHand(canvas, cx, cy, r * 0.5f, hour * 30f)
        paint.strokeWidth = 6f
        drawHand(canvas, cx, cy, r * 0.75f, min * 6f)
        paint.color = Color.parseColor("#D4AF37")
        paint.strokeWidth = 3f
        drawHand(canvas, cx, cy, r * 0.85f, cal.get(Calendar.SECOND) * 6f)
        // Centre dot.
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#D4AF37")
        canvas.drawCircle(cx, cy, 8f, paint)
    }

    private fun drawHand(canvas: Canvas, cx: Float, cy: Float, len: Float, deg: Float) {
        val a = Math.toRadians(deg.toDouble())
        canvas.drawLine(cx, cy, cx + len * sin(a).toFloat(), cy - len * cos(a).toFloat(), paint)
    }
}
