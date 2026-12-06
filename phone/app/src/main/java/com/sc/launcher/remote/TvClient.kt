package com.sc.launcher.remote

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Data model for one TV, as found by UDP discovery or entered manually.
 * The TV serves HTTP on [port] (default 4567).
 */
data class TvDevice(val host: String, val name: String = "SC Launcher", val port: Int = 4567) {
    val baseUrl: String get() = "http://$host:$port"
    val displayName: String get() = "$name ($host)"
}

/** One installed app on the TV, as returned by GET /api/apps. */
data class AppInfo(
    val packageName: String,
    val label: String,
    var order: Int,
    var hidden: Boolean,
    var favorite: Boolean,
    var locked: Boolean
)

/** One switchable TV input, as returned by GET /api/inputs. */
data class TvInput(val id: String, val label: String)

/** Result of POST /api/power/off. */
enum class PowerOffResult {
    OK, ADMIN_INACTIVE, FAILED
}
enum class LaunchResult {
    OK, PIN_REQUIRED, WRONG_PIN, FAILED
}

/** Result of POST /api/inputs/switch (v1.2.7). */
enum class InputSwitchResult {
    OK, FALLBACK_OSD, FAILED
}

/** Real TV volume, as returned by GET /api/volume (v1.2.7). */
data class VolumeInfo(val volume: Int, val volumeMax: Int, val volumePercent: Int)

/** Per-action defaults remembered by the launcher (GET/POST /api/defaults). */
data class Defaults(val iptv: String?, val video: String?)

/** One theme from GET /api/themes (bundled themes + the user's own wallpapers). */
data class Theme(
    val id: String,
    val name: String,
    val glow: String,
    val background: String,
    val iconShape: String
)

/** Full personalization state, as returned by GET /api/personalization. */
data class Personalization(
    val glow: String,
    val iconSize: String,
    val sectionOrder: List<String>,
    val clock: String,
    val background: String,
    val menuTransparency: Int,
    val iconShape: String,
    val fontSize: String,
    /** Icon style: "neon" (glow treatment) or "flat". Shared field name
     *  with the TV app — do not rename. A TV that does not know this field
     *  yet simply ignores it on POST and omits it on GET (default "neon"). */
    val iconStyle: String
) {
    companion object {
        val DEFAULT_SECTION_ORDER = listOf("hero", "quick", "apps", "wallpapers")
        fun defaults() = Personalization(
            glow = "#38BDF8",
            iconSize = "medium",
            sectionOrder = DEFAULT_SECTION_ORDER,
            clock = "digital",
            background = "neon",
            menuTransparency = 85,
            iconShape = "rounded",
            fontSize = "medium",
            iconStyle = "neon"
        )
    }
}

/** TV hardware / system info, as returned by GET /api/device-info. */
data class DeviceInfo(
    val model: String?,
    val androidVersion: String?,
    val ipAddress: String?,
    val storageTotalBytes: Long,
    val storageFreeBytes: Long,
    val ramTotalBytes: Long,
    val ramAvailableBytes: Long,
    val internetConnected: Boolean
)

/** Kids Mode + Performance Mode state, as returned by GET /api/modes. */
data class Modes(val kids: Boolean, val performance: Boolean)

class TvApiException(message: String) : Exception(message)

/**
 * Minimal HTTP client for the SC Launcher TV protocol.
 * Plain HttpURLConnection only — no external HTTP libraries.
 * Every call has a 5 s connect + read timeout and must run off the UI thread.
 */
class TvClient(private val device: TvDevice, private val token: String?) {

    companion object {
        const val TIMEOUT_MS = 5000
    }

    private fun requestRaw(
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
        rawBody: String? = null
    ): String {
        val url = URL(device.baseUrl + path)
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (token != null) {
                conn.setRequestProperty("X-SC-Token", token)
            }
            // rawBody is for endpoints that take a whole JSON document
            // (backup restore); otherwise the JSONObject body is sent.
            val textBody = rawBody ?: body?.toString()
            if (textBody != null) {
                conn.doOutput = true
                conn.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(textBody) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText) ?: ""
            if (code !in 200..299) {
                throw TvApiException("HTTP $code: $text")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun request(
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
        rawBody: String? = null
    ): JSONObject {
        val text = requestRaw(path, method, body, rawBody)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    /** GET /api/ping — also used as the "is this TV reachable?" check. */
    fun ping(): JSONObject = request("/api/ping")

    /** POST /api/pair {"code":"1234"} -> token. Called WITHOUT a token header. */
    fun pair(code: String): String {
        val body = JSONObject().put("code", code)
        return request("/api/pair", "POST", body).getString("token")
    }

    /** POST /api/key {"key":"up"|"down"|"left"|"right"|"ok"|"back"|"home"|"vol_up"|"vol_down"|"mute"} */
    fun sendKey(key: String): Boolean {
        val body = JSONObject().put("key", key)
        return request("/api/key", "POST", body).optBoolean("ok", true)
    }

    /** GET /api/apps -> [{package, label, order, hidden, favorite, locked}] */
    fun getApps(): List<AppInfo> {
        val text = requestRaw("/api/apps")
        if (text.isBlank()) return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<AppInfo>(arr.length())
        for (i in 0 until arr.length()) {
            // One malformed entry must not drop the whole app list.
            try {
                val o = arr.getJSONObject(i)
                out.add(
                    AppInfo(
                        packageName = o.getString("package"),
                        label = o.optString("label", o.getString("package")),
                        order = o.optInt("order", i),
                        hidden = o.optBoolean("hidden", false),
                        favorite = o.optBoolean("favorite", false),
                        locked = o.optBoolean("locked", false)
                    )
                )
            } catch (e: JSONException) {
                continue
            }
        }
        out.sortBy { it.order }
        return out
    }

    /**
     * POST /api/launch {"package":..} or {"package":..,"pin":"0000"}.
     * A locked app without a PIN (or with a wrong PIN) does NOT launch:
     * the TV answers {"ok":false,"error":"pin_required"} or
     * {"ok":false,"error":"wrong_pin"} — on HTTP 200 or on an error status,
     * both are mapped here so the caller can show the right message.
     */
    fun launchDetailed(packageName: String, pin: String? = null): LaunchResult {
        val body = JSONObject().put("package", packageName)
        if (pin != null) body.put("pin", pin)
        val text = try {
            requestRaw("/api/launch", "POST", body)
        } catch (e: TvApiException) {
            // Error responses still carry the JSON error body in the message.
            val msg = e.message ?: ""
            return when {
                msg.contains("wrong_pin") -> LaunchResult.WRONG_PIN
                msg.contains("pin_required") -> LaunchResult.PIN_REQUIRED
                else -> LaunchResult.FAILED
            }
        }
        if (text.isBlank()) return LaunchResult.FAILED
        val o = JSONObject(text)
        if (o.optBoolean("ok", false)) return LaunchResult.OK
        return when (o.optString("error", "")) {
            "wrong_pin" -> LaunchResult.WRONG_PIN
            "pin_required" -> LaunchResult.PIN_REQUIRED
            else -> LaunchResult.FAILED
        }
    }

    /** POST /api/launch {"package":..} — plain launch, no PIN. */
    fun launch(packageName: String): Boolean {
        return launchDetailed(packageName) == LaunchResult.OK
    }

    /** POST /api/apps/lock {"package":..,"locked":true|false} */
    fun setLocked(packageName: String, locked: Boolean): Boolean {
        val body = JSONObject().put("package", packageName).put("locked", locked)
        return request("/api/apps/lock", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/apps/order {"order":["pkg1","pkg2",...]} */
    fun setOrder(packages: List<String>): Boolean {
        val body = JSONObject().put("order", JSONArray(packages))
        return request("/api/apps/order", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/apps/hidden {"package":..,"hidden":true|false} */
    fun setHidden(packageName: String, hidden: Boolean): Boolean {
        val body = JSONObject().put("package", packageName).put("hidden", hidden)
        return request("/api/apps/hidden", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/apps/favorite {"package":..,"favorite":true|false} */
    fun setFavorite(packageName: String, favorite: Boolean): Boolean {
        val body = JSONObject().put("package", packageName).put("favorite", favorite)
        return request("/api/apps/favorite", "POST", body).optBoolean("ok", true)
    }

    /**
     * POST /api/apps/uninstall {"package":..}.
     * The TV fires the standard ACTION_DELETE intent; the Android system
     * confirmation dialog appears ON THE TV and the user confirms with the remote.
     */
    fun requestUninstall(packageName: String): Boolean {
        val body = JSONObject().put("package", packageName)
        return request("/api/apps/uninstall", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/wallpaper {"level":"neon"|"cinematic"|"black"} */
    fun setWallpaperLevel(level: String): Boolean {
        val body = JSONObject().put("level", level)
        return request("/api/wallpaper", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/wallpaper {"image":"<base64 jpeg>"} */
    fun setWallpaperImage(base64Jpeg: String): Boolean {
        val body = JSONObject().put("image", base64Jpeg)
        return request("/api/wallpaper", "POST", body).optBoolean("ok", true)
    }

    // ------------------------------------------------------------ Cast
    // v1.4.0: show a phone photo / video fullscreen on the TV.
    // Photos go in one POST (same base64 transport as wallpaper);
    // videos go chunked (begin / chunk / end) so a long video never
    // sits whole in memory on either side. Same X-SC-Token auth and
    // same 5 s timeouts as every other call. Throws TvApiException
    // on any non-2xx answer (bad image, bad chunk index, too large).

    /** POST /api/cast {"type":"photo","data":"<base64>","name":"..."} */
    fun castPhoto(base64Jpeg: String, name: String): Boolean {
        val body = JSONObject()
            .put("type", "photo")
            .put("data", base64Jpeg)
            .put("name", name)
        return request("/api/cast", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/cast/begin {"type":"video","name":"..."} -> upload id. */
    fun castVideoBegin(name: String): String {
        val body = JSONObject().put("type", "video").put("name", name)
        return request("/api/cast/begin", "POST", body).getString("id")
    }

    /** POST /api/cast/chunk {"id":..,"index":n,"data":"<base64>"} */
    fun castVideoChunk(id: String, index: Int, base64Chunk: String): Boolean {
        val body = JSONObject()
            .put("id", id)
            .put("index", index)
            .put("data", base64Chunk)
        return request("/api/cast/chunk", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/cast/end {"id":..} — TV shows the video fullscreen. */
    fun castVideoEnd(id: String): Boolean {
        val body = JSONObject().put("id", id)
        return request("/api/cast/end", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/cast/clear — TV exits the viewer, deletes cast files. */
    fun clearCast(): Boolean {
        return request("/api/cast/clear", "POST", JSONObject()).optBoolean("ok", true)
    }

    /** POST /api/cast/cancel {"id":..} — drop one upload in progress. */
    fun cancelCastUpload(id: String): Boolean {
        val body = JSONObject().put("id", id)
        return request("/api/cast/cancel", "POST", body).optBoolean("ok", true)
    }

    /** POST /api/theme {"accent":"#RRGGBB"} */
    fun setAccent(hexColor: String): Boolean {
        val body = JSONObject().put("accent", hexColor)
        return request("/api/theme", "POST", body).optBoolean("ok", true)
    }

    /** GET /api/defaults -> {"iptv":"pkg"|null,"video":"pkg"|null} */
    fun getDefaults(): Defaults {
        val o = request("/api/defaults")
        val iptv = if (o.isNull("iptv")) null else o.optString("iptv")
        val video = if (o.isNull("video")) null else o.optString("video")
        return Defaults(iptv, video)
    }

    /** POST /api/defaults {"action":"iptv"|"video","package":..} */
    fun setDefault(action: String, packageName: String): Boolean {
        val body = JSONObject().put("action", action).put("package", packageName)
        return request("/api/defaults", "POST", body).optBoolean("ok", true)
    }

    /** Clear one default by sending an empty package (TV clears it). */
    fun clearDefault(action: String): Boolean {
        val body = JSONObject().put("action", action).put("package", "")
        return request("/api/defaults", "POST", body).optBoolean("ok", true)
    }

    /**
     * GET /api/device-info -> storage, RAM, internet status, Android version,
     * model and IP of the TV. Throws TvApiException (e.g. HTTP 404) when the
     * TV build does not support this endpoint yet.
     */
    fun getDeviceInfo(): DeviceInfo {
        val o = request("/api/device-info")
        return DeviceInfo(
            model = if (o.isNull("model")) null else o.optString("model"),
            androidVersion = if (o.isNull("androidVersion")) null else o.optString("androidVersion"),
            ipAddress = if (o.isNull("ipAddress")) null else o.optString("ipAddress"),
            storageTotalBytes = o.optLong("storageTotalBytes", 0),
            storageFreeBytes = o.optLong("storageFreeBytes", 0),
            ramTotalBytes = o.optLong("ramTotalBytes", 0),
            ramAvailableBytes = o.optLong("ramAvailableBytes", 0),
            internetConnected = o.optBoolean("internetConnected", false)
        )
    }

    /**
     * GET /api/personalization -> {"glow","iconSize","sectionOrder","clock",
     * "background","menuTransparency","iconShape","fontSize","iconStyle"}.
     * Missing fields fall back to defaults — an older TV that does not send
     * "iconStyle" yet reads as "neon".
     */
    fun getPersonalization(): Personalization {
        val o = request("/api/personalization")
        val order = ArrayList<String>()
        val arr = o.optJSONArray("sectionOrder")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val section = arr.optString(i)
                if (section.isNotBlank()) order.add(section)
            }
        }
        if (order.isEmpty()) order.addAll(Personalization.DEFAULT_SECTION_ORDER)
        return Personalization(
            glow = o.optString("glow", "#38BDF8"),
            iconSize = o.optString("iconSize", "medium"),
            sectionOrder = order,
            clock = o.optString("clock", "digital"),
            background = o.optString("background", "neon"),
            menuTransparency = o.optInt("menuTransparency", 85),
            iconShape = o.optString("iconShape", "rounded"),
            fontSize = o.optString("fontSize", "medium"),
            iconStyle = o.optString("iconStyle", "neon")
        )
    }

    /**
     * POST /api/personalization with only the fields that changed, e.g.
     * {"glow":"#8B5CF6"} or {"sectionOrder":["hero","apps","quick","wallpapers"]}.
     * The glow color is the same accent as POST /api/theme.
     */
    fun updatePersonalization(fields: JSONObject): Boolean {
        return request("/api/personalization", "POST", fields).optBoolean("ok", true)
    }

    // ------------------------------------------------------------ Theme Store

    /**
     * GET /api/themes -> [{"id","name","glow","background","iconShape"}, ...]
     * Bundled themes plus the user's own wallpapers sent from the phone.
     */
    fun getThemes(): List<Theme> {
        val text = requestRaw("/api/themes")
        if (text.isBlank()) return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<Theme>(arr.length())
        for (i in 0 until arr.length()) {
            // One malformed entry must not drop the whole theme list.
            try {
                val o = arr.getJSONObject(i)
                out.add(
                    Theme(
                        id = o.getString("id"),
                        name = o.optString("name", o.getString("id")),
                        glow = o.optString("glow", "#38BDF8"),
                        background = o.optString("background", "neon"),
                        iconShape = o.optString("iconShape", "rounded")
                    )
                )
            } catch (e: JSONException) {
                continue
            }
        }
        return out
    }

    /** POST /api/themes/apply {"themeId":"neon-blue"} — applies live on the TV. */
    fun applyTheme(themeId: String): Boolean {
        val body = JSONObject().put("themeId", themeId)
        return request("/api/themes/apply", "POST", body).optBoolean("ok", true)
    }

    // ------------------------------------------------------------ SC Modes
    // Kids Mode + Performance Mode share one endpoint, GET/POST /api/modes.
    // Turning Kids Mode OFF requires the PIN; a wrong PIN is HTTP 403
    // {"ok":false,"error":"wrong_pin"}. Default PIN is 0000 until changed.

    /** GET /api/modes -> {"kids":bool,"performance":bool} */
    fun getModes(): Modes {
        val o = request("/api/modes")
        return Modes(
            kids = o.optBoolean("kids", false),
            performance = o.optBoolean("performance", false)
        )
    }

    /**
     * POST /api/modes. Pass only the fields being changed:
     * {"kids":true} to turn Kids Mode on,
     * {"kids":false,"pin":"0000"} to turn it off (PIN required),
     * {"performance":true|false} for Performance Mode.
     * Throws TvApiException on HTTP 403 (wrong PIN).
     */
    fun setModes(kids: Boolean? = null, performance: Boolean? = null, pin: String? = null): Boolean {
        val body = JSONObject()
        if (kids != null) body.put("kids", kids)
        if (performance != null) body.put("performance", performance)
        if (pin != null) body.put("pin", pin)
        return request("/api/modes", "POST", body).optBoolean("ok", true)
    }

    /** GET /api/kids/apps -> {"allowed":["pkg",...]} */
    fun getKidsAllowedApps(): List<String> {
        val o = request("/api/kids/apps")
        val arr = o.optJSONArray("allowed") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val pkg = arr.optString(i)
            if (pkg.isNotBlank()) out.add(pkg)
        }
        return out
    }

    /** POST /api/kids/apps {"allowed":["pkg1","pkg2",...]} */
    fun setKidsAllowedApps(allowed: List<String>): Boolean {
        val body = JSONObject().put("allowed", JSONArray(allowed))
        return request("/api/kids/apps", "POST", body).optBoolean("ok", true)
    }

    /**
     * POST /api/kids/pin {"current":"0000","new":"1234"}.
     * Throws TvApiException on HTTP 403 (wrong current PIN).
     */
    fun changeKidsPin(currentPin: String, newPin: String): Boolean {
        val body = JSONObject().put("current", currentPin).put("new", newPin)
        return request("/api/kids/pin", "POST", body).optBoolean("ok", true)
    }

    // ------------------------------------------------------------ Backup
    // GET /api/backup downloads the TV's full settings as one JSON document
    // (settings, favorites, hidden apps, order, wallpaper choice, PIN, Kids
    // allowed apps, locked apps, personalization, themes). POST
    // /api/backup/restore uploads such a document to restore everything.
    // The backup CONTAINS the parent PIN — the phone UI says so plainly.

    /** GET /api/backup -> the full settings JSON as a raw string. */
    fun getBackup(): String {
        return requestRaw("/api/backup")
    }

    /** POST /api/backup/restore with the whole backup JSON as the body. */
    fun restoreBackup(backupJson: String): Boolean {
        return request("/api/backup/restore", "POST", rawBody = backupJson)
            .optBoolean("ok", true)
    }

    // ------------------------------------------------------------ Power
    // v1.3.8: the TV locks its screen via the device admin
    // (DevicePolicyManager.lockNow()). POST /api/power/off answers
    // {"ok":true} when the screen locked, or {"ok":false,"error":
    // "admin_inactive"} when the admin was never enabled on the TV
    // (TV Settings -> Device admin apps). Any other failure is FAILED.

    /** POST /api/power/off — lock the TV screen (Device Admin). */
    fun powerOff(): PowerOffResult {
        val text = try {
            requestRaw("/api/power/off", "POST", JSONObject())
        } catch (e: TvApiException) {
            // Error responses still carry the JSON error body in the message.
            val msg = e.message ?: ""
            return if (msg.contains("admin_inactive")) PowerOffResult.ADMIN_INACTIVE
            else PowerOffResult.FAILED
        }
        if (text.isBlank()) return PowerOffResult.FAILED
        return try {
            val o = JSONObject(text)
            when {
                o.optBoolean("ok", false) -> PowerOffResult.OK
                o.optString("error", "") == "admin_inactive" -> PowerOffResult.ADMIN_INACTIVE
                else -> PowerOffResult.FAILED
            }
        } catch (e: JSONException) {
            PowerOffResult.FAILED
        }
    }

    /**
     * GET /api/power/admin -> {"active":bool} — whether the Device
     * Admin is enabled on the TV. Throws TvApiException (e.g. HTTP
     * 404) when the TV build does not support this endpoint yet.
     */
    fun isPowerAdminActive(): Boolean {
        return request("/api/power/admin").optBoolean("active", false)
    }

    // ------------------------------------------------------------ Inputs
    // v1.3.8: HDMI/source switching. GET /api/inputs lists the TV's
    // passthrough inputs; POST /api/inputs/switch fires ACTION_VIEW
    // on the passthrough URI. A TV that exposes no inputs answers an
    // empty array; a switch the TV cannot do answers {"ok":false}.

    /** GET /api/inputs -> [{"id","label"}, ...] (possibly empty). */
    fun getInputs(): List<TvInput> {
        val text = requestRaw("/api/inputs")
        if (text.isBlank()) return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<TvInput>(arr.length())
        for (i in 0 until arr.length()) {
            // One malformed entry must not drop the whole input list.
            try {
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                out.add(TvInput(id = id, label = o.optString("label", id)))
            } catch (e: JSONException) {
                continue
            }
        }
        return out
    }

    /** POST /api/inputs/switch {"inputId":"..."}.
     *  {"ok":true} -> OK; {"ok":true,"fallback":"tv_input_osd"} -> the TV
     *  opened its own source-picker OSD instead of switching directly,
     *  so the user picks the input on the TV screen; anything else ->
     *  FAILED. A malformed 200 body without "ok" is FAILED (default
     *  false), never a false success. */
    fun switchInput(inputId: String): InputSwitchResult {
        val body = JSONObject().put("inputId", inputId)
        val o = request("/api/inputs/switch", "POST", body)
        if (!o.optBoolean("ok", false)) return InputSwitchResult.FAILED
        return if (o.optString("fallback", "") == "tv_input_osd") {
            InputSwitchResult.FALLBACK_OSD
        } else {
            InputSwitchResult.OK
        }
    }

    // ------------------------------------------------------------ Volume
    // v1.2.7: the TV reports its REAL volume (STREAM_MUSIC) — the phone
    // used to show a session-local estimate that drifted from the TV.

    /**
     * GET /api/volume -> {"ok":true,"volume":v,"volumeMax":m,
     * "volumePercent":p}. Older TV builds have no /api/volume (404):
     * fall back to the same fields on GET /api/ping. Returns null when
     * neither answer carries real volume fields — the caller shows the
     * bar empty with no percentage, never a guessed number.
     */
    fun getVolume(): VolumeInfo? {
        val fromVolume = try {
            volumeFromJson(request("/api/volume"))
        } catch (e: Exception) {
            null
        }
        if (fromVolume != null) return fromVolume
        return try {
            volumeFromJson(ping())
        } catch (e: Exception) {
            null
        }
    }

    private fun volumeFromJson(o: JSONObject): VolumeInfo? {
        if (!o.has("volume") || !o.has("volumeMax")) return null
        val volume = o.optInt("volume", 0)
        val max = o.optInt("volumeMax", 0)
        if (max <= 0) return null
        val percent = if (o.has("volumePercent")) o.optInt("volumePercent", -1) else -1
        val p = if (percent in 0..100) percent
        else (volume * 100 / max).coerceIn(0, 100)
        return VolumeInfo(volume, max, p)
    }

    // ------------------------------------------------------------ App icons
    // v1.3.8: GET /api/apps/icon?package=<pkg> returns the app's
    // launcher icon as raw PNG bytes (Content-Type image/png), the
    // same icon the TV dock shows. 404 when the package is unknown
    // or has no icon — that is null here, never an exception. Must
    // run off the UI thread; callers cache (see AppIconCache).

    /** Raw PNG bytes for one app icon, or null (404 / no icon). */
    fun getAppIcon(packageName: String): ByteArray? {
        val encoded = URLEncoder.encode(packageName, Charsets.UTF_8.name())
        return getBytes("/api/apps/icon?package=$encoded")
    }

    /**
     * Binary GET (icons): reads raw bytes instead of text, so a PNG
     * is never mangled by a charset decode. Non-2xx is null.
     */
    private fun getBytes(path: String): ByteArray? {
        val url = URL(device.baseUrl + path)
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "image/png")
            if (token != null) {
                conn.setRequestProperty("X-SC-Token", token)
            }
            if (conn.responseCode !in 200..299) return null
            return conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            return null
        } finally {
            conn.disconnect()
        }
    }
}
