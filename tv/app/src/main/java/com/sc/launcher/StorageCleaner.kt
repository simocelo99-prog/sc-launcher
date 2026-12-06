package com.sc.launcher

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import java.io.File

/**
 * Storage cleaner (v1.4.0) — REAL numbers only, no estimates, no fakes.
 *
 * HONESTY RULES (the whole point of this file):
 *  - This launcher can clear ONLY its own cache, by deleting its own
 *    cache directories. Android gives NO API for a normal app to clear
 *    another app's cache (deleteApplicationCacheFiles needs a system
 *    permission this launcher does not hold), so this file NEVER reports
 *    a "cleaned X MB" figure for other apps.
 *  - Per-app cache / total sizes come from [StorageStatsManager], which
 *    needs PACKAGE_USAGE_STATS — granted by the user in system Settings
 *    ("Usage access"), never by a runtime permission dialog. Until it
 *    is granted, per-app sizes are honestly UNAVAILABLE, not guessed:
 *    [hasUsageAccess] gates every measurement, and the UI says so.
 *  - Every number shown is a real measurement taken at load time.
 *    Sizes that could not be read are shown as "unavailable", never 0.
 *
 * Own-cache clearing preserves a downloaded update: the in-app updater
 * stores its APK (and delta patch files) in cacheDir, so those files
 * are skipped — otherwise "clear cache" would silently destroy a
 * pending update. The before/after numbers are measured around the
 * delete, so the "freed" figure is exactly what was removed.
 */
object StorageCleaner {

    /** One app's real storage numbers. [measured] is false when the
     *  size could not be read (no usage access, or the query threw) —
     *  the caller must show "unavailable", never the 0 bytes. */
    data class AppStorage(
        val packageName: String,
        val label: String,
        val cacheBytes: Long,
        val totalBytes: Long,
        val measured: Boolean
    )

    /** Result of clearing the launcher's own cache — both ends measured,
     *  so [freedBytes] is exactly what was deleted, nothing estimated. */
    data class ClearResult(
        val beforeBytes: Long,
        val afterBytes: Long,
        val freedBytes: Long
    )

    // ---- Usage access (PACKAGE_USAGE_STATS) ----

    /** True when the user has granted usage access in system Settings.
     *  AppOpsManager exists since API 19; OPSTR_GET_USAGE_STATS too. */
    fun hasUsageAccess(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            ) == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    /** Intent for the system "Usage access" settings page, where the
     *  user grants the access above. May not exist on every TV — the
     *  caller must catch ActivityNotFoundException. */
    fun usageAccessIntent(): Intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

    // ---- Per-app sizes (StorageStatsManager, API 26+) ----

    /** True when per-app sizes can be measured at all on this device. */
    fun perAppMeasurable(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasUsageAccess(context)

    /**
     * Real cache + total size for each app, largest cache first.
     * Unmeasured apps sort last with measured=false.
     *
     * MUST run off the main thread: one StorageStatsManager query per
     * app, each of which can hit disk. Returns an empty list below
     * API 26 or without usage access — the caller checks
     * [perAppMeasurable] first and explains why instead.
     */
    fun measureApps(context: Context, apps: List<AppInfo>): List<AppStorage> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        if (!hasUsageAccess(context)) return emptyList()
        val storageManager =
            context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val statsManager =
            context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        val uuid = try {
            storageManager.getUuidForPath(Environment.getDataDirectory())
        } catch (e: Exception) {
            return apps.map { AppStorage(it.packageName, it.label, 0, 0, false) }
        }
        val userHandle = Process.myUserHandle()
        return apps.map { app ->
            try {
                val stats = statsManager.queryStatsForPackage(uuid, app.packageName, userHandle)
                AppStorage(
                    packageName = app.packageName,
                    label = app.label,
                    cacheBytes = stats.cacheBytes,
                    totalBytes = stats.appBytes + stats.dataBytes + stats.cacheBytes,
                    measured = true
                )
            } catch (e: Exception) {
                // Uninstalled mid-scan, or the query failed: honestly
                // unmeasured — never report 0 as a real size.
                AppStorage(app.packageName, app.label, 0, 0, false)
            }
        }.sortedWith(
            compareByDescending<AppStorage> { it.measured }
                .thenByDescending { it.cacheBytes }
                .thenBy { it.label.lowercase() }
        )
    }

    // ---- The launcher's own cache ----

    /** Files the updater keeps in cacheDir — never deleted by the
     *  cache clear, or a pending update would be destroyed. */
    private fun isProtectedUpdateFile(file: File): Boolean =
        file.name == UpdateChecker.TV_ASSET_NAME || file.name.endsWith(".patch")

    /** The launcher's own cache directories (all of them are ours to
     *  delete). externalCacheDir can be null when no external storage
     *  is mounted. */
    private fun ownCacheDirs(context: Context): List<File> = listOfNotNull(
        context.cacheDir,
        context.codeCacheDir,
        context.externalCacheDir
    )

    /** Recursive size of a file/dir, in bytes. Unreadable entries count
     *  as 0 rather than failing the whole measurement. */
    private fun dirSize(file: File): Long {
        return try {
            if (file.isFile) return file.length()
            file.listFiles()?.sumOf { dirSize(it) } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    /** The launcher's own total cache size, in bytes — measured now. */
    fun ownCacheBytes(context: Context): Long =
        ownCacheDirs(context).sumOf { dirSize(it) }

    /**
     * Delete the launcher's own cache (everything except a pending
     * update file — see [isProtectedUpdateFile]) and return the real
     * before / after sizes. The directories themselves are kept, only
     * their contents are deleted.
     */
    fun clearOwnCache(context: Context): ClearResult {
        val before = ownCacheBytes(context)
        for (dir in ownCacheDirs(context)) {
            try {
                dir.listFiles()?.forEach { child ->
                    if (!isProtectedUpdateFile(child)) {
                        try {
                            child.deleteRecursively()
                        } catch (e: Exception) {
                        }
                    }
                }
            } catch (e: Exception) {
            }
        }
        val after = ownCacheBytes(context)
        return ClearResult(before, after, (before - after).coerceAtLeast(0))
    }

    // ---- Formatting ----

    /** Sizes are shown in MB with one decimal, as specified — the same
     *  "%.1f" style DeviceInfoActivity uses for its GB figures. */
    fun formatMb(bytes: Long): String =
        "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
