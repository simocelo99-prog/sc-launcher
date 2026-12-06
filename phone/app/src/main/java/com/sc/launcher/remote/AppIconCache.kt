package com.sc.launcher.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.util.Collections

/**
 * Real app icons from the TV (v1.3.8, GET /api/apps/icon).
 *
 * Lazy per visible row, never blocking the list:
 *  - memory LRU (64 bitmaps) -> disk cache (cacheDir/app_icons,
 *    one PNG per package) -> network (TvClient.getAppIcon).
 *  - the row shows a neutral placeholder tile until the real icon
 *    arrives; a failed load (404 = no icon on the TV, or an older
 *    TV without the endpoint) leaves the placeholder and is
 *    remembered for the session, so the list never re-hammers the
 *    TV for a missing icon.
 *  - the ImageView tag guards recycled holders: a bitmap is only
 *    applied when the holder still shows the same package.
 * No approximations, no brand-color letter tiles — a row either
 * shows the TV's real icon or the neutral placeholder.
 */
object AppIconCache {

    private const val MEM_MAX_ENTRIES = 64
    private const val DISK_SUBDIR = "app_icons"

    private val memory = LruCache<String, Bitmap>(MEM_MAX_ENTRIES)

    /** Packages with no icon (404 / fetch failed) — not retried this session. */
    private val missing = Collections.synchronizedSet(HashSet<String>())

    /**
     * Load the icon for [packageName] into [target]: placeholder
     * immediately, real icon when it arrives (memory / disk / TV).
     * Safe to call from onBindViewHolder for every visible row.
     * [centerCrop] fills the view with the bitmap (app rows); false
     * keeps FIT_CENTER so a white-background icon sits inset on the
     * dark tile instead of filling it as a blank white box (Quick
     * Launch, v1.2.8). A failed load always leaves the dark
     * placeholder tile — never a white box.
     */
    fun load(
        context: Context,
        client: TvClient,
        packageName: String,
        target: ImageView,
        centerCrop: Boolean = true
    ) {
        target.tag = packageName
        target.setScaleType(ImageView.ScaleType.FIT_CENTER)
        target.setImageResource(R.drawable.ic_app_placeholder)
        val cached = synchronized(memory) { memory.get(packageName) }
        if (cached != null) {
            target.setImageBitmap(cached)
            target.setScaleType(
                if (centerCrop) ImageView.ScaleType.CENTER_CROP
                else ImageView.ScaleType.FIT_CENTER
            )
            return
        }
        if (missing.contains(packageName)) return
        Thread {
            try {
                val bitmap = loadBitmap(context, client, packageName)
                if (bitmap == null) {
                    missing.add(packageName)
                    return@Thread
                }
                target.post {
                    // Recycled holder? Only apply to the same package.
                    if (target.tag == packageName) {
                        target.setImageBitmap(bitmap)
                        target.setScaleType(
                            if (centerCrop) ImageView.ScaleType.CENTER_CROP
                            else ImageView.ScaleType.FIT_CENTER
                        )
                    }
                }
            } catch (e: Exception) {
                // Stay on the placeholder; a later refresh may retry.
            }
        }.start()
    }

    private fun loadBitmap(context: Context, client: TvClient, pkg: String): Bitmap? {
        val file = diskFile(context, pkg)
        if (file.exists()) {
            val diskBitmap = BitmapFactory.decodeFile(file.absolutePath)
            if (diskBitmap != null) {
                synchronized(memory) { memory.put(pkg, diskBitmap) }
                return diskBitmap
            }
            file.delete() // Corrupt cache entry — refetch below.
        }
        val bytes = client.getAppIcon(pkg) ?: return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        synchronized(memory) { memory.put(pkg, bitmap) }
        try {
            FileOutputStream(file).use { it.write(bytes) }
        } catch (e: Exception) {
            // Disk cache is best-effort; the memory cache still holds it.
        }
        return bitmap
    }

    private fun diskFile(context: Context, pkg: String): File {
        val dir = File(context.cacheDir, DISK_SUBDIR).apply { mkdirs() }
        // Package names are [a-z0-9._] only, so the name is a safe file name.
        return File(dir, "$pkg.png")
    }
}
