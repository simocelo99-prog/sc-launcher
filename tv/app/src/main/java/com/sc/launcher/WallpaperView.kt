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
 * "black" (plain black — lightest), "light" (day sky: dark slate at
 * the TOP fading to a light mist at the bottom — the top stays dark
 * so the white top-bar clock/date and the white activity titles
 * keep full contrast; the dock tiles, sidebar and dialogs are dark
 * surfaces anyway, so they read on any level), "custom" (phone-sent
 * JPEG from internal storage, downscaled to 1920x1080 on receipt).
 *
 * Performance Mode forces the static level: no animated star twinkle.
 * The view never animates on its own; twinkle is a one-shot redraw driven
 * by a slow handler in MainActivity, disabled entirely in Performance Mode.
 *
 * PERFORMANCE (v1.3.2):
 * - The static scene (gradient + arcs + moon + mountains) is pre-rendered
 *   into a bitmap ONCE per size / level / accent and blitted in onDraw;
 *   only the 90 twinkling stars are drawn per frame. No LinearGradient or
 *   Path is allocated per draw any more.
 * - A custom wallpaper is decoded ONCE (full resolution, inSampleSize=1)
 *   on a background thread and cached for the process lifetime (shared
 *   across all WallpaperView instances); it is re-decoded only when the
 *   file itself changes (mtime). Setting the same level/accent twice is a
 *   no-op — the bitmap is never dropped on a resume.
 */
class WallpaperView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var level: String = "neon"
        set(v) {
            if (field == v) return // resume re-sets the same level: keep the bitmaps
            field = v
            staticBitmap?.recycle(); staticBitmap = null
            invalidate()
        }
    var accent: Int = Color.parseColor("#1E90FF")
        set(v) {
            if (field == v) return
            field = v
            staticBitmap?.recycle(); staticBitmap = null
            invalidate()
        }
    /** Performance Mode: static only, no twinkle, downscaled bitmap. */
    var staticOnly: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            staticBitmap?.recycle(); staticBitmap = null
            invalidate()
        }

    private var twinklePhase: Float = 0f
    /** Pre-rendered static scene for the current size/level/accent. */
    private var staticBitmap: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stars = List(90) { Random.nextFloat() to Random.nextFloat() }

    fun setTwinkle(phase: Float) {
        if (staticOnly) return
        twinklePhase = phase
        invalidate()
    }

    /**
     * Synchronous full-resolution decode of the phone-sent wallpaper
     * (kept for callers that need the bitmap right now; the view itself
     * uses [ensureCustomImageLoaded] so the main thread never decodes).
     */
    fun loadCustomImage(): Boolean {
        val file = File(context.filesDir, "wallpaper_custom.jpg")
        if (!file.exists()) return false
        return try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = 1
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (bmp != null) {
                synchronized(customLock) {
                    sharedCustomBitmap = bmp
                    sharedCustomFileTime = file.lastModified()
                }
                true
            } else false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Make sure the custom wallpaper is decoded — once per file version,
     * on a background thread. Cheap no-op when the cached bitmap is
     * already up to date; posts an invalidate when a decode finishes.
     */
    fun ensureCustomImageLoaded() {
        val file = File(context.filesDir, "wallpaper_custom.jpg")
        if (!file.exists()) return
        val mtime = file.lastModified()
        if (sharedCustomBitmap != null && sharedCustomFileTime == mtime) return
        synchronized(customLock) {
            if (sharedCustomLoading) return
            if (sharedCustomBitmap != null && sharedCustomFileTime == mtime) return
            sharedCustomLoading = true
        }
        Thread {
            val bmp = try {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = 1
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } catch (e: Exception) {
                null
            }
            synchronized(customLock) {
                if (bmp != null) {
                    // The old bitmap is dropped, not recycled: another
                    // WallpaperView may be mid-draw with it on the UI
                    // thread; its pixels are GC'd normally.
                    sharedCustomBitmap = bmp
                    sharedCustomFileTime = mtime
                }
                sharedCustomLoading = false
            }
            postInvalidate()
        }.apply { isDaemon = true; start() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        staticBitmap?.recycle(); staticBitmap = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        staticBitmap?.recycle(); staticBitmap = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        when (level) {
            "black" -> canvas.drawColor(Color.BLACK)
            "custom" -> {
                ensureCustomImageLoaded()
                val bmp = sharedCustomBitmap
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, Rect(0, 0, width, height), paint)
                } else canvas.drawColor(Color.BLACK)
            }
            "cinematic" -> {
                val bmp = staticScene()
                if (bmp != null) canvas.drawBitmap(bmp, 0f, 0f, null)
                else if (width > 0 && height > 0) drawCinematicStatic(canvas, w, h)
            }
            "light" -> {
                val bmp = staticScene()
                if (bmp != null) canvas.drawBitmap(bmp, 0f, 0f, null)
                else if (width > 0 && height > 0) drawLightStatic(canvas, w, h)
            }
            else -> { // neon
                val bmp = staticScene()
                if (bmp != null) canvas.drawBitmap(bmp, 0f, 0f, null)
                else if (width > 0 && height > 0) drawNeonStatic(canvas, w, h)
                if (!staticOnly) drawStars(canvas, w, h)
            }
        }
    }

    /**
     * The pre-rendered static scene for the current size/level/accent
     * (gradient + arcs + moon + mountains; stars too when staticOnly,
     * since they never change then). Null when the view has no size yet.
     */
    private fun staticScene(): Bitmap? {
        staticBitmap?.let { return it }
        if (width <= 0 || height <= 0) return null
        if (level != "neon" && level != "cinematic" && level != "light") return null
        val bmp = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        } catch (e: Exception) {
            return null
        }
        val c = Canvas(bmp)
        val w = width.toFloat(); val h = height.toFloat()
        when (level) {
            "neon" -> {
                drawNeonStatic(c, w, h)
                if (staticOnly) drawStars(c, w, h)
            }
            "cinematic" -> drawCinematicStatic(c, w, h)
            "light" -> drawLightStatic(c, w, h)
        }
        staticBitmap = bmp
        return bmp
    }

    /** Neon gradient + arcs (no stars — those twinkle per frame). */
    private fun drawNeonStatic(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF04081A.toInt(), 0xFF0A1738.toInt(), 0xFF131B4D.toInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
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

    /** The 90 stars — the only thing drawn per frame (neon, animated). */
    private fun drawStars(canvas: Canvas, w: Float, h: Float) {
        for ((sx, sy) in stars) {
            val a = if (staticOnly) 140
            else (110 + 90 * sin(twinklePhase + sx * 20f)).toInt().coerceIn(40, 220)
            paint.color = Color.argb(a, 255, 255, 255)
            canvas.drawCircle(sx * w, sy * h, 1.6f, paint)
        }
    }

    /** Cinematic gradient + moon + mountain silhouettes (fully static). */
    private fun drawCinematicStatic(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF1B1035.toInt(), 0xFF4A1D6B.toInt(), 0xFF0A0A1A.toInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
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

    /**
     * Day-sky gradient (v1.4.2 "Light" theme): dark slate at the TOP
     * fading to a light mist at the bottom. The top band stays dark
     * so the white top-bar clock/date/weather and the white activity
     * titles keep full contrast; the bottom is genuinely light, so
     * the screen reads as a day theme. One soft accent arc (low
     * alpha) echoes the Neon identity. Fully static — no stars
     * (white stars would be invisible on a light sky).
     */
    private fun drawLightStatic(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF2E3D5C.toInt(), 0xFF8AA0BE.toInt(), 0xFFE9EEF5.toInt()),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        // Soft accent arc, top-right (same motif as the Neon arcs).
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 7f
        paint.color = accent
        paint.alpha = 60
        canvas.drawArc(w * 0.55f, -h * 0.55f, w * 1.35f, h * 0.45f, 20f, 150f, false, paint)
        paint.style = Paint.Style.FILL
        paint.alpha = 255
    }

    companion object {
        /** Process-wide decoded custom wallpaper (shared by all views). */
        @Volatile
        private var sharedCustomBitmap: Bitmap? = null
        /** mtime of the file [sharedCustomBitmap] was decoded from. */
        @Volatile
        private var sharedCustomFileTime: Long = -1L
        @Volatile
        private var sharedCustomLoading = false
        private val customLock = Any()
    }
}
