package com.sc.launcher

import android.content.Context
import android.graphics.Color
import org.json.JSONObject
import java.io.File

/**
 * Backup & restore — ONE JSON file holding ALL launcher state.
 *
 * Exported: settings, favorites, hidden apps, order, wallpaper choice,
 * parent PIN, Kids allowed apps, locked apps, recent apps, personalization
 * (glow, icon size/shape/style, font size, section order, clock, background,
 * menu transparency), themes, defaults, modes, city, screensaver timeout.
 *
 * NOT exported (deliberately): the phone pairing token and pairing code —
 * restoring those onto another TV would silently pair a stranger's phone.
 * The custom wallpaper IMAGE file itself is not in the JSON either (it
 * lives in internal storage as wallpaper_custom.jpg); the wallpaper
 * *choice* ("custom") is exported, so a restore on the same TV keeps
 * working, on a fresh TV it falls back to the built-in levels.
 *
 * WARNING: the backup file contains the parent PIN in plain text — keep
 * the file private (see README).
 */
object BackupManager {

    const val FILE_NAME = "sc-launcher-backup.json"

    fun exportJson(prefs: Prefs): JSONObject {
        val j = JSONObject()
        j.put("format", "sc-launcher-backup")
        j.put("version", 1)
        j.put("accentColor", "#%06X".format(0xFFFFFF and prefs.accentColor))
        j.put("iconSize", prefs.iconSize)
        j.put("iconShape", prefs.iconShape)
        j.put("iconStyle", prefs.iconStyle)
        j.put("fontSize", prefs.fontSize)
        j.put("themeId", prefs.themeId)
        // v1.4.8: bar & menu surface color. DEFAULT (0 = unset) is
        // stored as JSON null — a raw "#000000" would restore as
        // opaque black (0xFF000000), not the v1.4.7 look.
        j.put(
            "barColor",
            if (prefs.barColor == Colors.DEFAULT) JSONObject.NULL
            else "#%06X".format(0xFFFFFF and prefs.barColor)
        )
        j.put("sectionOrder", org.json.JSONArray(prefs.sectionOrder))
        j.put("clockStyle", prefs.clockStyle)
        j.put("wallpaperLevel", prefs.wallpaperLevel)
        j.put("menuTransparency", prefs.menuTransparency)
        j.put("city", prefs.city)
        j.put("appOrder", org.json.JSONArray(prefs.appOrder))
        j.put("hiddenApps", org.json.JSONArray(prefs.hiddenApps.toList()))
        j.put("favoriteApps", org.json.JSONArray(prefs.favoriteApps.toList()))
        j.put("lockedApps", org.json.JSONArray(prefs.lockedApps.toList()))
        j.put("recentApps", org.json.JSONArray(prefs.recentPackages()))
        j.put("defaultIptv", prefs.defaultIptv ?: JSONObject.NULL)
        j.put("defaultVideo", prefs.defaultVideo ?: JSONObject.NULL)
        j.put("kidsMode", prefs.kidsMode)
        j.put("kidsAllowed", org.json.JSONArray(prefs.kidsAllowed.toList()))
        j.put("kidsPin", prefs.kidsPin)
        // v1.4.10 (item 7): the vault PIN is independent of kidsPin —
        // export it next to kidsPin so a restore keeps the vault locked.
        j.put("vaultPin", prefs.vaultPin)
        j.put("performanceMode", prefs.performanceMode)
        j.put("screensaverTimeoutMin", prefs.screensaverTimeoutMin)
        return j
    }

    /** Restore everything from a backup JSON object. Returns false if invalid. */
    fun importJson(prefs: Prefs, j: JSONObject): Boolean {
        return try {
            if (j.optString("format", "") != "sc-launcher-backup") return false
            val glow = j.optString("accentColor", "")
            if (glow.matches(Regex("#[0-9A-Fa-f]{6}"))) {
                prefs.accentColor = Color.parseColor(glow)
            }
            if (j.has("iconSize")) {
                val s = j.optString("iconSize", "")
                if (s in listOf("small", "medium", "large")) prefs.iconSize = s
            }
            if (j.has("iconShape")) {
                val s = j.optString("iconShape", "")
                if (s in listOf("rounded", "square", "circle")) prefs.iconShape = s
            }
            if (j.has("iconStyle")) {
                val s = j.optString("iconStyle", "")
                if (s in listOf("neon", "flat")) prefs.iconStyle = s
            }
            if (j.has("fontSize")) {
                val s = j.optString("fontSize", "")
                if (s in listOf("small", "medium", "large")) prefs.fontSize = s
            }
            if (j.has("themeId")) {
                val t = j.optString("themeId", "")
                if (Themes.byId(t) != null) prefs.themeId = t
            }
            if (j.has("barColor")) {
                if (j.isNull("barColor")) {
                    prefs.barColor = Colors.DEFAULT
                } else {
                    val c = j.optString("barColor", "")
                    if (c.matches(Regex("#[0-9A-Fa-f]{6}"))) {
                        prefs.barColor = Color.parseColor(c)
                    }
                }
            }
            if (j.has("sectionOrder")) {
                val order = jsonStringList(j.optJSONArray("sectionOrder"))
                if (order.toSet() == Prefs.DEFAULT_SECTIONS.toSet()) prefs.sectionOrder = order
            }
            if (j.has("clockStyle")) {
                val c = j.optString("clockStyle", "")
                if (c in listOf("digital", "analog")) prefs.clockStyle = c
            }
            if (j.has("wallpaperLevel")) {
                val b = j.optString("wallpaperLevel", "")
                if (b in listOf("neon", "cinematic", "black", "light", "custom")) prefs.wallpaperLevel = b
            }
            if (j.has("menuTransparency")) prefs.menuTransparency = j.optInt("menuTransparency", prefs.menuTransparency)
            if (j.has("city")) prefs.city = j.optString("city", prefs.city)
            if (j.has("appOrder")) prefs.appOrder = jsonStringList(j.optJSONArray("appOrder"))
            if (j.has("hiddenApps")) prefs.hiddenApps = jsonStringList(j.optJSONArray("hiddenApps")).toSet()
            if (j.has("favoriteApps")) {
                prefs.favoriteApps = jsonStringList(j.optJSONArray("favoriteApps")).toSet()
                // Restoring favorites (even an empty set) is an explicit
                // user choice — mark seeded so loadFavorites() never
                // re-seeds the defaults over it (v1.3.1 fix).
                prefs.favoritesSeeded = true
            }
            if (j.has("lockedApps")) prefs.lockedApps = jsonStringList(j.optJSONArray("lockedApps")).toSet()
            if (j.has("recentApps")) {
                // Re-record in order (oldest first) so the stored order is kept.
                val recents = jsonStringList(j.optJSONArray("recentApps"))
                for (pkg in recents.asReversed()) prefs.recordRecent(pkg)
            }
            if (j.has("defaultIptv")) {
                prefs.defaultIptv = if (j.isNull("defaultIptv")) null else j.optString("defaultIptv", "").ifBlank { null }
            }
            if (j.has("defaultVideo")) {
                prefs.defaultVideo = if (j.isNull("defaultVideo")) null else j.optString("defaultVideo", "").ifBlank { null }
            }
            if (j.has("kidsMode")) prefs.kidsMode = j.optBoolean("kidsMode", false)
            if (j.has("kidsAllowed")) prefs.kidsAllowed = jsonStringList(j.optJSONArray("kidsAllowed")).toSet()
            if (j.has("kidsPin")) {
                val pin = j.optString("kidsPin", "")
                if (pin.matches(Regex("\\d{4}"))) prefs.kidsPin = pin
            }
            // v1.4.10 (item 7): restore the vault PIN next to kidsPin.
            if (j.has("vaultPin")) {
                val pin = j.optString("vaultPin", "")
                if (pin.matches(Regex("\\d{4}"))) prefs.vaultPin = pin
            }
            if (j.has("performanceMode")) prefs.performanceMode = j.optBoolean("performanceMode", false)
            if (j.has("screensaverTimeoutMin")) prefs.screensaverTimeoutMin = j.optInt("screensaverTimeoutMin", prefs.screensaverTimeoutMin)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun jsonStringList(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
    }

    /** Export file in the app's external files dir (no permission needed). */
    fun exportFile(context: Context): File =
        File(context.getExternalFilesDir(null), FILE_NAME)

    fun exportToFile(context: Context, prefs: Prefs): File? {
        return try {
            val file = exportFile(context)
            file.writeText(exportJson(prefs).toString(2))
            file
        } catch (e: Exception) {
            null
        }
    }

    /** Import from the file written by [exportToFile] (same path). */
    fun importFromFile(context: Context, prefs: Prefs): Boolean {
        return try {
            val file = exportFile(context)
            if (!file.exists()) return false
            importJson(prefs, JSONObject(file.readText()))
        } catch (e: Exception) {
            false
        }
    }
}
