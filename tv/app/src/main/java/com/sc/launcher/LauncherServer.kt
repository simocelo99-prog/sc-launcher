package com.sc.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/**
 * Embedded LAN server for the phone companion — EXACT protocol contract
 * shared with the phone app (see README.md at the repo root).
 *
 * - Raw ServerSocket, minimal HTTP/1.1 parsing, no external dependencies.
 * - TCP port 4567 (JSON bodies), UDP discovery broadcast on port 4568
 *   every 2 s: {"type":"sc-launcher","name":"SC Launcher","port":4567}.
 * - After pairing, clients must send header X-SC-Token with the stored
 *   token (except /api/pair and /api/ping).
 *
 * All state changes post to the main thread and notify [listener] so the
 * visible UI refreshes live.
 */
class LauncherServer(
    private val context: Context,
    private val prefs: Prefs,
    private val repo: AppRepository
) {
    interface Listener {
        /** Any setting that changes what the home screen shows. */
        fun onDataChanged()
    }

    var listener: Listener? = null
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private var httpThread: Thread? = null
    private var udpThread: Thread? = null

    fun start() {
        if (running) return
        running = true
        // Cast (v1.4.0): a viewer killed with the session (crash /
        // reboot) can leave cast files behind — drop them so the
        // next cast starts clean.
        CastSession.pruneStaleFiles(context)
        httpThread = Thread({ serveHttp() }, "sc-http").apply { isDaemon = true; start() }
        udpThread = Thread({ serveUdp() }, "sc-udp").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { httpThread?.interrupt() } catch (e: Exception) { }
        try { udpThread?.interrupt() } catch (e: Exception) { }
    }

    // ---------------- HTTP ----------------

    private fun serveHttp() {
        try {
            ServerSocket(PORT).use { server ->
                server.soTimeout = 1000
                while (running) {
                    try {
                        val socket = server.accept()
                        Thread({ handle(socket) }, "sc-http-conn").apply { isDaemon = true }.start()
                    } catch (e: java.net.SocketTimeoutException) {
                        // loop again so stop() is honoured
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "HTTP server failed", e)
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.use { s ->
                val rawIn = s.getInputStream()
                // Headers are read byte-wise from the raw stream, NOT
                // through a BufferedReader: a reader buffers up to
                // 8 KB ahead, which would swallow the start of a
                // binary body (POST /api/install-apk) into its char
                // buffer where it could never be recovered. Reading
                // byte-wise stops exactly at the end of the header
                // block, so the body starts at the right byte for
                // both paths below.
                val headerText = readHeaderBlock(rawIn) ?: return
                val headerLines = headerText.split("\r\n", "\n")
                val requestLine = headerLines.firstOrNull() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val rawTarget = parts[1]
                val path = rawTarget.substringBefore("?")
                val query = rawTarget.substringAfter("?", "")
                val headers = mutableMapOf<String, String>()
                var contentLength = 0
                for (line in headerLines.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val name = line.substring(0, idx).trim().lowercase()
                        val value = line.substring(idx + 1).trim()
                        headers[name] = value
                        if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
                    }
                }
                val out = s.getOutputStream()
                // Binary endpoint (v1.4.8): the raw APK body must never
                // pass through a text reader — it would corrupt the
                // bytes, and a whole APK cannot sit in memory anyway.
                // Auth is the same X-SC-Token check as route() below.
                if (method == "POST" && path == "/api/install-apk") {
                    val token = prefs.phoneToken
                    val supplied = headers["x-sc-token"]
                    if (token == null || supplied == null || supplied != token) {
                        writeJson(out, "401 Unauthorized",
                            JSONObject().put("ok", false).put("error", "unauthorized"))
                        return
                    }
                    val (status, payload) = ApkInstaller.installFromStream(
                        context, rawIn, contentLength, headers
                    )
                    writeJson(out, status, payload)
                    return
                }
                val reader = BufferedReader(InputStreamReader(rawIn, Charsets.UTF_8))
                val bodyChars = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(bodyChars, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                val body = String(bodyChars, 0, read)
                val (status, payload) = route(method, path, query, headers, body)
                if (payload is ByteArray) {
                    // Binary response (currently only /api/apps/icon):
                    // raw PNG bytes, Content-Type image/png.
                    val head = "HTTP/1.1 $status\r\nContent-Type: image/png\r\n" +
                        "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.UTF_8))
                    out.write(payload)
                } else {
                    writeJson(out, status, payload)
                }
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "connection failed", e)
        }
    }

    /**
     * Reads the HTTP request line + headers (up to the blank line)
     * byte-wise from [input], so no body byte is ever buffered ahead
     * of the body read. Returns the header block as UTF-8 text, or
     * null when the stream ends or the block passes 16 KB (not a
     * real request).
     */
    private fun readHeaderBlock(input: java.io.InputStream): String? {
        val bytes = ByteArrayOutputStream()
        var tail = 0 // low bits hold the last up-to-4 bytes read
        while (bytes.size() <= 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            bytes.write(b)
            tail = (tail shl 8) or (b and 0xFF)
            // Ends with "\r\n\r\n" or "\n\n": the header block is done.
            if (tail == 0x0D0A0D0A || tail and 0xFFFF == 0x0A0A) {
                return bytes.toString(Charsets.UTF_8.name())
            }
        }
        return null
    }

    /** Writes one JSON response (status line + headers + body). */
    private fun writeJson(out: OutputStream, status: String, payload: Any) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun route(
        method: String, path: String, query: String,
        headers: Map<String, String>, body: String
    ): Pair<String, Any> {
        val needsAuth = path != "/api/pair" && path != "/api/ping"
        if (needsAuth) {
            val token = prefs.phoneToken
            val supplied = headers["x-sc-token"]
            if (token == null || supplied == null || supplied != token) {
                return "401 Unauthorized" to JSONObject().put("ok", false).put("error", "unauthorized")
            }
        }
        return try {
            when {
                method == "GET" && path == "/api/ping" ->
                    "200 OK" to pingJson()

                method == "GET" && path == "/api/themes" -> "200 OK" to Themes.toJsonArray()
                method == "POST" && path == "/api/themes/apply" -> {
                    val ok = Themes.apply(prefs, JSONObject(body).optString("themeId", ""))
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", ok)
                }

                method == "GET" && path == "/api/backup" -> "200 OK" to BackupManager.exportJson(prefs)
                method == "POST" && path == "/api/backup/restore" -> {
                    val ok = BackupManager.importJson(prefs, JSONObject(body))
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", ok)
                }

                method == "GET" && path == "/api/device-info" -> "200 OK" to deviceInfoJson()

                method == "POST" && path == "/api/pair" -> pair(body)

                method == "POST" && path == "/api/key" -> {
                    val key = JSONObject(body).optString("key", "")
                    handleKey(key)
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "GET" && path == "/api/apps" -> "200 OK" to appsJson()

                method == "GET" && path == "/api/apps/icon" -> iconResponse(query)

                method == "GET" && path == "/api/inputs" -> "200 OK" to inputsJson()
                method == "POST" && path == "/api/inputs/switch" -> switchInput(body)

                // v1.4.4: the TV's REAL volume (STREAM_MUSIC — the
                // stream RemoteBus.adjustVolume raises/lowers). The
                // phone's old session-local estimate drifted from the
                // TV (60% vs 21%), so the phone reads this instead.
                method == "GET" && path == "/api/volume" -> "200 OK" to volumeJson()

                method == "GET" && path == "/api/power/admin" ->
                    "200 OK" to JSONObject().put("active", PowerAdmin.isActive(context))
                method == "POST" && path == "/api/power/off" -> powerOff()

                method == "POST" && path == "/api/launch" -> launchApp(body)

                method == "POST" && path == "/api/apps/lock" -> {
                    val j = JSONObject(body)
                    prefs.setLocked(j.optString("package", ""), j.optBoolean("locked", false))
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/apps/order" -> {
                    val arr = JSONObject(body).optJSONArray("order") ?: JSONArray()
                    val order = (0 until arr.length()).map { arr.optString(it) }
                    prefs.appOrder = order
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/apps/hidden" -> {
                    val j = JSONObject(body)
                    prefs.setHidden(j.optString("package", ""), j.optBoolean("hidden", false))
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/apps/favorite" -> {
                    val j = JSONObject(body)
                    prefs.setFavorite(j.optString("package", ""), j.optBoolean("favorite", false))
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/apps/uninstall" -> {
                    val pkg = JSONObject(body).optString("package", "")
                    mainCall { repo.requestUninstall(pkg) }
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "GET" && path == "/api/defaults" -> "200 OK" to defaultsJson()
                method == "POST" && path == "/api/defaults" -> {
                    val j = JSONObject(body)
                    when (j.optString("action", "")) {
                        "iptv" -> prefs.defaultIptv = j.optString("package", "").ifBlank { null }
                        "video" -> prefs.defaultVideo = j.optString("package", "").ifBlank { null }
                    }
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/wallpaper" -> setWallpaper(body)

                // Cast (v1.4.0): fullscreen photos / videos from the
                // phone. Photos arrive in one POST (base64, same
                // ~3 MB cap as wallpaper); videos arrive chunked
                // (begin / chunk / end) so a long video never sits
                // whole in memory on either side. clear ends the
                // session (viewer exits, files deleted).
                // v1.4.8: POST /api/install-apk is NOT routed here —
                // its body is raw APK bytes, so handle() streams it
                // straight to ApkInstaller.installFromStream before
                // any text reader touches it (see handle() above).
                method == "POST" && path == "/api/cast" -> castPhoto(body)
                method == "POST" && path == "/api/cast/begin" -> castBegin(body)
                method == "POST" && path == "/api/cast/chunk" -> castChunk(body)
                method == "POST" && path == "/api/cast/end" -> castEnd(body)
                // Abort one upload in progress (phone gave up / file
                // too large): drops the temp file, session untouched.
                method == "POST" && path == "/api/cast/cancel" -> {
                    CastSession.cancelUpload(JSONObject(body).optString("id", ""))
                    "200 OK" to JSONObject().put("ok", true)
                }
                method == "POST" && path == "/api/cast/clear" -> {
                    CastSession.clear(context)
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/theme" -> {
                    val accent = JSONObject(body).optString("accent", "")
                    if (accent.matches(Regex("#[0-9A-Fa-f]{6}"))) {
                        prefs.accentColor = android.graphics.Color.parseColor(accent)
                        notifyChanged()
                    }
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "GET" && path == "/api/personalization" -> "200 OK" to personalizationJson()
                method == "POST" && path == "/api/personalization" -> {
                    applyPersonalization(JSONObject(body))
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "GET" && path == "/api/modes" -> "200 OK" to modesJson()
                method == "POST" && path == "/api/modes" -> setModes(body)

                method == "GET" && path == "/api/kids/apps" -> "200 OK" to JSONObject()
                    .put("allowed", JSONArray(prefs.kidsAllowed.toList()))
                method == "POST" && path == "/api/kids/apps" -> {
                    val arr = JSONObject(body).optJSONArray("allowed") ?: JSONArray()
                    prefs.kidsAllowed = (0 until arr.length()).map { arr.optString(it) }.toSet()
                    notifyChanged()
                    "200 OK" to JSONObject().put("ok", true)
                }

                method == "POST" && path == "/api/kids/pin" -> {
                    val j = JSONObject(body)
                    if (j.optString("current", "") != prefs.kidsPin) {
                        "403 Forbidden" to JSONObject().put("ok", false).put("error", "wrong_pin")
                    } else {
                        prefs.kidsPin = j.optString("new", "")
                        "200 OK" to JSONObject().put("ok", true)
                    }
                }

                else -> "404 Not Found" to JSONObject().put("ok", false).put("error", "not_found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "route $method $path failed", e)
            "500 Internal Server Error" to JSONObject().put("ok", false).put("error", "server_error")
        }
    }

    /**
     * POST /api/launch {"package":..} with optional {"pin":"1234"}.
     * A PIN-locked app needs the parent PIN: missing PIN -> pin_required,
     * wrong PIN -> wrong_pin. In both cases the PIN prompt is ALSO shown
     * on the TV screen so the parent can unlock it with the remote.
     * A successful launch (here or from the TV) records the Recent row
     * via AppRepository.launch.
     */
    private fun launchApp(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        val pkg = j.optString("package", "")
        if (prefs.isLocked(pkg)) {
            val pin = j.optString("pin", "")
            if (pin.isEmpty()) {
                promptPinOnTv(pkg)
                return "200 OK" to JSONObject().put("ok", false).put("error", "pin_required")
            }
            if (pin != prefs.kidsPin) {
                promptPinOnTv(pkg)
                return "200 OK" to JSONObject().put("ok", false).put("error", "wrong_pin")
            }
        }
        val ok = mainCall { repo.launch(pkg) }
        return "200 OK" to JSONObject().put("ok", ok)
    }

    /** Show the D-pad PIN prompt on the TV for a locked app. */
    private fun promptPinOnTv(pkg: String) {
        main.post {
            val label = repo.loadAll().firstOrNull { it.packageName == pkg }?.label ?: pkg
            val intent = android.content.Intent(context, KidsPinActivity::class.java)
                .putExtra("mode", "unlock")
                .putExtra("package", pkg)
                .putExtra("label", label)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(intent) } catch (e: Exception) { }
        }
    }

    private fun pair(body: String): Pair<String, Any> {
        val code = JSONObject(body).optString("code", "")
        if (code != prefs.pairingCode) {
            return "403 Forbidden" to JSONObject().put("ok", false).put("error", "wrong_code")
        }
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs.phoneToken = token
        return "200 OK" to JSONObject().put("token", token)
    }

    /**
     * GET /api/ping — the phone companion reads this to learn the TV's
     * installed version (v1.4.3: the phone's own update notice needs
     * the REAL version, not a hardcoded string — the old handler
     * always answered "1.4.0" even after updates). "version" stays the
     * versionName string (compat with older phone builds) and
     * "versionCode" is the int versionCode. Never throws: when
     * PackageManager fails, the old hardcoded version string is the
     * fallback (and versionCode is omitted rather than faked).
     */
    private fun pingJson(): JSONObject {
        val j = JSONObject().put("ok", true).put("name", "SC Launcher")
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "1.4.0"
            j.put("version", name)
            // longVersionCode needs API 28+; minSdk is 21, so read the
            // old int versionCode below that (both are the same number
            // in practice — versionCode was never > 2^31 here).
            val code = if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.P
            ) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
            j.put("versionCode", code)
        } catch (e: Exception) {
            Log.e(TAG, "ping version lookup failed", e)
            j.put("version", "1.4.0")
        }
        // v1.4.4: the TV's real volume, same values as GET /api/volume.
        putVolumeFields(j)
        return j
    }

    /**
     * GET /api/volume — the TV's REAL volume from AudioManager
     * STREAM_MUSIC (the stream the volume keys adjust):
     * {"ok": true, "volume": v, "volumeMax": m, "volumePercent": p}.
     * volumePercent is volume*100/volumeMax (0 when volumeMax <= 0).
     * If the AudioManager read fails for any reason the volume fields
     * are OMITTED — never invented or faked (standing rule: every
     * number the TV reports comes from a real Android API).
     */
    private fun volumeJson(): JSONObject {
        val j = JSONObject().put("ok", true)
        putVolumeFields(j)
        return j
    }

    /** Reads STREAM_MUSIC volume/max and puts volume, volumeMax and
     * volumePercent on [j]. On any failure the fields are left off. */
    private fun putVolumeFields(j: JSONObject) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE)
                as android.media.AudioManager
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val vol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            j.put("volume", vol)
            j.put("volumeMax", max)
            j.put("volumePercent", if (max > 0) vol * 100 / max else 0)
        } catch (e: Exception) {
            Log.e(TAG, "volume read failed", e)
        }
    }

    /** GET /api/apps returns a bare JSON array per the contract. */
    private fun appsJson(): JSONArray {
        val arr = JSONArray()
        for (app in repo.loadAll()) {
            arr.put(
                JSONObject()
                    .put("package", app.packageName)
                    .put("label", app.label)
                    .put("order", app.order)
                    .put("hidden", app.hidden)
                    .put("favorite", app.favorite)
                    .put("locked", app.locked)
                    // v1.4.8: "system" — true when the app ships in the
                    // system image (ApplicationInfo.FLAG_SYSTEM). The
                    // phone uses this for exact system-app gating of
                    // its Uninstall button (a future release — the
                    // v1.2.9 phone ignores the field and keeps its
                    // package-name heuristic). A failed lookup answers
                    // false, never an exception: the endpoint must
                    // never crash over one app.
                    .put("system", isSystemApp(app.packageName))
            )
        }
        return arr
    }

    /** True when [pkg] is a system app (ships in the system image).
     *  False on any lookup failure — never throws. */
    private fun isSystemApp(pkg: String): Boolean {
        return try {
            val flags = context.packageManager.getApplicationInfo(pkg, 0).flags
            (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        } catch (e: Exception) {
            false
        }
    }

    /** First value of [name] in a raw URL query string ("a=1&b=2"), or null. */
    private fun queryParam(query: String, name: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == name) {
                val raw = pair.substring(idx + 1)
                return try {
                    java.net.URLDecoder.decode(raw, "UTF-8")
                } catch (e: Exception) {
                    raw
                }
            }
        }
        return null
    }

    /**
     * GET /api/apps/icon?package=<pkg> — the app's launcher icon as
     * PNG bytes (Content-Type image/png, see handle()). Icons are
     * deliberately NOT in the /api/apps list payload — that stays
     * light and the phone fetches icons per app, cached in
     * AppRepository. 404 when the package is unknown or has no icon.
     */
    private fun iconResponse(query: String): Pair<String, Any> {
        val pkg = queryParam(query, "package") ?: ""
        val png = if (pkg.isBlank()) null else repo.appIconPng(pkg)
        return if (png == null) {
            "404 Not Found" to JSONObject().put("ok", false).put("error", "not_found")
        } else {
            "200 OK" to png
        }
    }

    /**
     * GET /api/inputs — TV inputs switchable via a passthrough URI
     * (HDMI inputs on most TVs), from TvInputManager.getTvInputList()
     * filtered to passthrough inputs, label from TvInputInfo.loadLabel.
     * Best-effort: some TVs expose no inputs to third-party apps, in
     * which case this is an empty array — the field test on the Sharp
     * 4T decides whether its inputs switch this way. Never throws.
     */
    private fun inputsJson(): JSONArray {
        val arr = JSONArray()
        try {
            val tim = context.getSystemService(Context.TV_INPUT_SERVICE)
                as android.media.tv.TvInputManager
            for (info in tim.tvInputList) {
                if (!info.isPassthroughInput) continue
                val label = try {
                    // TvInputInfo.loadLabel takes a Context (not a
                    // PackageManager — that is ResolveInfo.loadLabel).
                    info.loadLabel(context)?.toString()
                } catch (e: Exception) {
                    null
                } ?: info.id
                arr.put(JSONObject().put("id", info.id).put("label", label))
            }
        } catch (e: Exception) {
            Log.e(TAG, "inputs list failed", e)
        }
        return arr
    }

    /**
     * POST /api/inputs/switch {"inputId": "..."} — switches the TV to
     * a passthrough input (HDMI 1-2-3) via ACTION_VIEW with
     * TvContract.buildChannelUriForPassthroughInput(inputId), letting
     * the system TV app do the switch.
     *
     * v1.4.4 — the old code fired the intent from the server thread
     * on the bare application context and answered {"ok": true}
     * whenever startActivity() did not throw. On this Sharp Google TV
     * the intent is silently dropped, so the phone reported success
     * and nothing switched. Never claim a switch that did not happen:
     *  1. resolveActivity FIRST (the manifest <queries> entry for the
     *     passthrough VIEW intent makes the handler visible to it —
     *     without it, targetSdk 34 package visibility hides the TV
     *     app and the check would always fail). No handler -> fall
     *     back to the TV's own source-picker OSD: inject
     *     KEYCODE_TV_INPUT (the physical INPUT button's key) through
     *     RemoteBus and answer {"ok": true, "fallback":
     *     "tv_input_osd"} so the phone can tell the user to pick the
     *     input on the TV screen — but only when dispatch() reports
     *     a listener was present (v1.4.5): backgrounded, the key is
     *     dropped and the answer is {"ok": false, "error":
     *     "tv_input_unavailable"} so the phone shows the failure
     *     toast, never the OSD toast for an OSD that never opened.
     *  2. Otherwise fire on the MAIN thread (mainCall) from the
     *     foreground launcher activity when it is resumed
     *     (ServerHub.foregroundActivity). FLAG_ACTIVITY_NEW_TASK
     *     is kept.
     *  3. ok:true means the intent was fired at a resolved handler
     *     (or the OSD fallback ran). v1.4.8: a startActivity throw
     *     no longer answers {"ok": false, "error": "switch_failed"} —
     *     it falls through to the OSD fallback below instead, so the
     *     user still gets a chance to pick the input on the TV.
     * There is no Android API for a third-party app to read back
     * which input the TV is actually on, so a fired intent cannot be
     * verified from here — the field test on the Sharp decides
     * whether the activity-context fire actually switches.
     *
     * v1.4.8 — two changes, after SOURCE was still reported dead on
     * home AND in Live TV:
     *  A. FOREGROUND-FIRST (in-Live-TV case): step 2's "application
     *     context only when the launcher is backgrounded" is GONE —
     *     that fire is silently dropped on this Sharp AND is a
     *     background activity start, which API 29+ blocks (a
     *     foreground service is not exempt). When a handler exists
     *     but the launcher is backgrounded, bringLauncherToFront()
     *     brings MainActivity forward first and waits (bounded, on
     *     the server thread) for it to resume, then the intent is
     *     fired from the resumed activity exactly as on home. If the
     *     bring-forward is blocked or times out, the intent is NOT
     *     fired from the application context — instead the OSD
     *     fallback runs, which (no listener) answers
     *     tv_input_unavailable. The bring-forward is only attempted
     *     when a handler exists: with no handler there is no
     *     passthrough to fire, and yanking the user out of Live TV
     *     just to attempt the OSD key would be worse than the
     *     honest failure toast.
     *  B. Every response now carries "handler": the resolved TV-app
     *     package, or null when no TV app handles the passthrough
     *     intent on this TV (the phone ignores unknown fields — it
     *     reads only "ok" and "fallback"). This is the field-test
     *     diagnostic: handler null + nothing switching means this
     *     Sharp's TV app does not implement the AOSP passthrough
     *     VIEW contract at all, and no fire from any context can
     *     switch inputs on it; handler present + ok:true + nothing
     *     switching means the fire itself is being dropped.
     *  URI note (checked against AOSP TvContract, API 30):
     *  buildChannelUriForPassthroughInput uses Uri.Builder
     *  .appendPath, which percent-encodes the inputId, so an id
     *  containing '/' does NOT produce a malformed multi-segment
     *  URI — no Uri.encode fix is needed here.
     *  OSD HONEST LIMIT (unchanged, still unproven): the OSD
     *  fallback injects a SYNTHETIC KEYCODE_TV_INPUT into the
     *  launcher's own window; only the physical INPUT button's key
     *  travels the system input pipeline the firmware intercepts,
     *  so the picker may never open even when the answer claims
     *  tv_input_osd. The field test decides; if it never opens,
     *  the OSD fallback should be retired, not re-worded.
     */
    private fun switchInput(body: String): Pair<String, Any> {
        val inputId = try {
            JSONObject(body).optString("inputId", "")
        } catch (e: Exception) {
            ""
        }
        if (inputId.isBlank()) {
            return "200 OK" to JSONObject().put("ok", false).put("error", "missing_input_id")
        }
        val uri = android.media.tv.TvContract.buildChannelUriForPassthroughInput(inputId)
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val handler = try {
            if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.TIRAMISU
            ) {
                context.packageManager.resolveActivity(
                    intent,
                    android.content.pm.PackageManager.ResolveInfoFlags.of(
                        android.content.pm.PackageManager.MATCH_DEFAULT_ONLY.toLong()
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveActivity(
                    intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "input resolve failed", e)
            null
        }
        if (handler == null) {
            Log.w(TAG, "no handler for passthrough input $inputId — opening TV input picker OSD")
            // v1.4.5: dispatch() drops the key when the launcher is
            // backgrounded (no foreground window for the synthetic
            // KEYCODE_TV_INPUT to reach), so only claim the OSD
            // fallback when it actually had a listener; otherwise
            // answer ok:false so the phone shows the failure toast,
            // not the "pick on the TV" toast.
            return if (RemoteBus.dispatch("tv_input")) {
                "200 OK" to JSONObject().put("ok", true).put("fallback", "tv_input_osd")
                    .put("handler", JSONObject.NULL)
            } else {
                "200 OK" to JSONObject().put("ok", false).put("error", "tv_input_unavailable")
                    .put("handler", JSONObject.NULL)
            }
        }
        // v1.4.8: the resolved handler package, for the field test
        // (see the KDoc above — the phone ignores this field).
        val handlerPkg: Any = try {
            handler.activityInfo?.packageName
        } catch (e: Exception) {
            null
        } ?: JSONObject.NULL
        // v1.4.8 FOREGROUND-FIRST: a handler exists but the launcher
        // is backgrounded (user in Live TV) — bring it forward first
        // so the intent can be fired from a resumed activity. The
        // wait runs on this server thread, never inside mainCall:
        // the main thread must stay free to run onResume, or the
        // wait would deadlock. If the bring-forward is blocked or
        // times out, the fire below is skipped (see there) and the
        // OSD fallback answers instead — never the old
        // application-context fire, which this Sharp drops silently.
        if (ServerHub.foregroundActivity == null) {
            bringLauncherToFront()
        }
        val fired = mainCall {
            try {
                val activity = ServerHub.foregroundActivity
                if (activity != null && !activity.isFinishing) {
                    activity.startActivity(intent)
                    true
                } else {
                    // v1.4.8: NO application-context fire any more.
                    // On this Sharp it is silently dropped (v1.4.4),
                    // and on API 29+ it is a background activity
                    // start, which the system blocks. Answering
                    // ok:true for it was the old lie; the OSD
                    // fallback below answers honestly instead.
                    Log.w(TAG, "no foreground activity for input switch — not firing from app context")
                    false
                }
            } catch (e: Exception) {
                Log.e(TAG, "input switch failed", e)
                false
            }
        }
        return if (fired) {
            "200 OK" to JSONObject().put("ok", true).put("handler", handlerPkg)
        } else {
            // v1.4.8: the passthrough could not be fired from a
            // foreground activity (bring-to-front blocked/timed out,
            // or the fire threw). Last resort is the TV's own
            // source-picker OSD — same answer shape as the
            // no-handler case above.
            if (RemoteBus.dispatch("tv_input")) {
                "200 OK" to JSONObject().put("ok", true).put("fallback", "tv_input_osd")
                    .put("handler", handlerPkg)
            } else {
                "200 OK" to JSONObject().put("ok", false).put("error", "tv_input_unavailable")
                    .put("handler", handlerPkg)
            }
        }
    }

    /**
     * v1.4.8 SOURCE (foreground-first, see switchInput): bring the
     * launcher's MainActivity to the foreground so the passthrough
     * intent can be fired from a resumed activity. Starts
     * MainActivity with FLAG_ACTIVITY_NEW_TASK (singleTask brings
     * the existing task forward, or creates it) and polls
     * ServerHub.foregroundActivity — set in MainActivity.onResume —
     * for up to 2 s. Runs on the SERVER thread: the main thread must
     * stay free to run onResume, or the wait would deadlock. The
     * phone's HTTP timeout is 5 s, so the 2 s poll cannot time the
     * request out. Returns true when the launcher is foreground.
     *
     * HONEST LIMIT: on API 29+ a background activity start is
     * banned and a foreground service is NOT exempt (this app has
     * no SYSTEM_ALERT_WINDOW either), so the start is silently
     * dropped unless an exemption applies (e.g. the launcher task
     * sitting on the Recents screen). A false return here is
     * therefore expected on this TV — switchInput then falls back
     * to the OSD path instead of lying about a switch.
     *
     * NOTE: the bring-forward intent lands in MainActivity
     * .onNewIntent, which today counts EVERY new intent as a Home
     * press for its double-press quick-switch (900 ms window) — a
     * companion fix there should only count real Home intents, so
     * a SOURCE press can never be misread as a second Home press.
     */
    private fun bringLauncherToFront(): Boolean {
        try {
            context.startActivity(
                android.content.Intent(context, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "bring launcher to front failed", e)
            return false
        }
        val deadline = android.os.SystemClock.uptimeMillis() + 2000L
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            val activity = ServerHub.foregroundActivity
            if (activity != null && !activity.isFinishing) return true
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        Log.w(TAG, "launcher did not come to foreground for input switch (BAL blocked?)")
        return false
    }

    /**
     * POST /api/power/off — lock the TV screen via the device admin.
     * {"ok": true} when lockNow() ran; {"ok": false, "error":
     * "admin_inactive"} when the admin was never enabled in Settings
     * > Power; any other failure carries the exception message.
     */
    private fun powerOff(): Pair<String, Any> {
        val error = PowerAdmin.tryLock(context)
        return if (error == null) {
            "200 OK" to JSONObject().put("ok", true)
        } else {
            "200 OK" to JSONObject().put("ok", false).put("error", error)
        }
    }

    private fun defaultsJson(): JSONObject = JSONObject()
        .put("iptv", prefs.defaultIptv ?: JSONObject.NULL)
        .put("video", prefs.defaultVideo ?: JSONObject.NULL)

    /**
     * GET /api/device-info — real Android data only (firm constraint):
     * Build fields, StatFs, MemoryInfo, ConnectivityManager, and the live
     * LAN IP. Any value that cannot be read is null, never a fake number.
     */
    private fun deviceInfoJson(): JSONObject {
        val j = JSONObject()
        j.put("model", android.os.Build.MODEL ?: JSONObject.NULL)
        j.put("androidVersion", android.os.Build.VERSION.RELEASE ?: JSONObject.NULL)
        j.put("ipAddress", lanIpAddress() ?: JSONObject.NULL)
        try {
            val fs = android.os.StatFs(android.os.Environment.getDataDirectory().absolutePath)
            j.put("storageTotalBytes", fs.blockSizeLong * fs.blockCountLong)
            j.put("storageFreeBytes", fs.blockSizeLong * fs.availableBlocksLong)
        } catch (e: Exception) {
            j.put("storageTotalBytes", JSONObject.NULL)
            j.put("storageFreeBytes", JSONObject.NULL)
        }
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            j.put("ramTotalBytes", mi.totalMem)
            j.put("ramAvailableBytes", mi.availMem)
        } catch (e: Exception) {
            j.put("ramTotalBytes", JSONObject.NULL)
            j.put("ramAvailableBytes", JSONObject.NULL)
        }
        j.put("internetConnected", isInternetConnected())
        return j
    }

    /** First non-loopback IPv4 address of the TV on the LAN, or null. */
    private fun lanIpAddress(): String? {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun isInternetConnected(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            // activeNetwork needs API 23+; on API 21/22 use activeNetworkInfo.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun personalizationJson(): JSONObject = JSONObject()
        .put("glow", "#%06X".format(0xFFFFFF and prefs.accentColor))
        .put("iconSize", prefs.iconSize)
        .put("iconShape", prefs.iconShape)
        .put("iconStyle", prefs.iconStyle)
        .put("fontSize", prefs.fontSize)
        .put("sectionOrder", JSONArray(prefs.sectionOrder))
        .put("clock", prefs.clockStyle)
        .put("background", prefs.wallpaperLevel)
        .put("menuTransparency", prefs.menuTransparency)

    private fun applyPersonalization(j: JSONObject) {
        if (j.has("glow")) {
            val glow = j.optString("glow", "")
            if (glow.matches(Regex("#[0-9A-Fa-f]{6}"))) {
                prefs.accentColor = android.graphics.Color.parseColor(glow)
            }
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
        if (j.has("sectionOrder")) {
            val arr = j.optJSONArray("sectionOrder") ?: JSONArray()
            val order = (0 until arr.length()).map { arr.optString(it) }
            if (order.toSet() == Prefs.DEFAULT_SECTIONS.toSet()) prefs.sectionOrder = order
        }
        if (j.has("clock")) {
            val c = j.optString("clock", "")
            if (c in listOf("digital", "analog")) prefs.clockStyle = c
        }
        if (j.has("background")) {
            val b = j.optString("background", "")
            if (b in listOf("neon", "cinematic", "black", "light", "custom")) prefs.wallpaperLevel = b
        }
        if (j.has("menuTransparency")) {
            prefs.menuTransparency = j.optInt("menuTransparency", prefs.menuTransparency)
        }
        notifyChanged()
    }

    private fun modesJson(): JSONObject = JSONObject()
        .put("kids", prefs.kidsMode)
        .put("performance", prefs.performanceMode)

    private fun setModes(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        if (j.has("performance")) {
            prefs.performanceMode = j.optBoolean("performance", false)
        }
        if (j.has("kids")) {
            val wantKids = j.optBoolean("kids", false)
            if (!wantKids && prefs.kidsMode) {
                // Turning Kids Mode OFF requires the PIN.
                if (j.optString("pin", "") != prefs.kidsPin) {
                    return "403 Forbidden" to JSONObject().put("ok", false).put("error", "wrong_pin")
                }
            }
            prefs.kidsMode = wantKids
        }
        notifyChanged()
        return "200 OK" to JSONObject().put("ok", true)
    }

    private fun setWallpaper(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        if (j.has("image")) {
            val b64 = j.optString("image", "")
            if (b64.length > 3_000_000) {
                return "413 Payload Too Large" to JSONObject().put("ok", false).put("error", "image_too_large")
            }
            return try {
                val raw = Base64.decode(b64, Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                    ?: return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_image")
                // Downscale to 1920x1080 before saving.
                val scaled = Bitmap.createScaledBitmap(bmp, 1920, 1080, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                FileOutputStream(File(context.filesDir, "wallpaper_custom.jpg")).use {
                    it.write(out.toByteArray())
                }
                if (scaled != bmp) bmp.recycle()
                scaled.recycle()
                prefs.wallpaperLevel = "custom"
                notifyChanged()
                "200 OK" to JSONObject().put("ok", true)
            } catch (e: Exception) {
                "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_image")
            }
        }
        val level = j.optString("level", "")
        if (level in listOf("neon", "cinematic", "black", "light")) {
            prefs.wallpaperLevel = level
            notifyChanged()
            return "200 OK" to JSONObject().put("ok", true)
        }
        return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_level")
    }

    /**
     * POST /api/cast {"type":"photo","data":"<base64 jpeg/png>",
     * "name":"..."} — one photo, shown fullscreen in the cast
     * viewer. The phone downscales to at most 1920x1080 first (same
     * path as wallpaper); the TV re-encodes to JPEG 85 at most
     * 1920x1080 before saving, so a cast never stores a huge file.
     * 400 when the image does not decode, 413 over the ~3 MB cap.
     */
    private fun castPhoto(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        if (j.optString("type", "") != CastSession.TYPE_PHOTO) {
            return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_type")
        }
        val b64 = j.optString("data", "")
        if (b64.length > CastSession.MAX_PHOTO_CHARS) {
            return "413 Payload Too Large" to JSONObject().put("ok", false).put("error", "image_too_large")
        }
        return try {
            val raw = Base64.decode(b64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                ?: return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_image")
            val scale = minOf(
                1920f / bmp.width,
                1080f / bmp.height,
                1.0f
            )
            val scaled = if (scale < 1.0f) {
                Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                )
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            if (scaled != bmp) bmp.recycle()
            scaled.recycle()
            val count = CastSession.addPhoto(context, out.toByteArray(), j.optString("name", ""))
            if (count < 0) {
                "500 Internal Server Error" to JSONObject().put("ok", false).put("error", "save_failed")
            } else {
                "200 OK" to JSONObject().put("ok", true).put("count", count)
            }
        } catch (e: Exception) {
            "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_image")
        }
    }

    /**
     * POST /api/cast/begin {"type":"video","name":"..."} — starts a
     * chunked video upload, returns {"ok":true,"id":"<uuid>"}.
     */
    private fun castBegin(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        if (j.optString("type", "") != CastSession.TYPE_VIDEO) {
            return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_type")
        }
        val id = CastSession.beginUpload(context, j.optString("name", ""))
        return "200 OK" to JSONObject().put("ok", true).put("id", id)
    }

    /**
     * POST /api/cast/chunk {"id":"...","index":n,"data":"<base64>"} —
     * one ~512 KB chunk of the video. Chunks must arrive in order
     * (index == next expected); a wrong index answers 400 bad_index
     * and the phone aborts the upload. 413 when the video would pass
     * 256 MB.
     */
    private fun castChunk(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        val id = j.optString("id", "")
        val index = j.optInt("index", -1)
        val b64 = j.optString("data", "")
        if (id.isBlank() || index < 0) {
            return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_request")
        }
        if (b64.length > CastSession.MAX_CHUNK_CHARS) {
            return "413 Payload Too Large" to JSONObject().put("ok", false).put("error", "chunk_too_large")
        }
        return try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val next = CastSession.appendChunk(id, index, bytes)
            if (next < 0) {
                "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_index")
            } else {
                "200 OK" to JSONObject().put("ok", true).put("next", next)
            }
        } catch (e: Exception) {
            "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_chunk")
        }
    }

    /**
     * POST /api/cast/end {"id":"..."} — finishes a video upload:
     * the temp file becomes a cast item and the viewer opens on it.
     * 400 when the id is unknown or the upload is empty.
     */
    private fun castEnd(body: String): Pair<String, Any> {
        val j = JSONObject(body)
        val id = j.optString("id", "")
        if (id.isBlank()) {
            return "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_request")
        }
        val count = CastSession.endUpload(context, id, j.optString("name", ""))
        return if (count < 0) {
            "400 Bad Request" to JSONObject().put("ok", false).put("error", "bad_upload")
        } else {
            "200 OK" to JSONObject().put("ok", true).put("count", count)
        }
    }

    private fun handleKey(key: String) {
        when (key) {
            "vol_up", "vol_down" -> RemoteBus.adjustVolume(context, key)
            // Media keys (v1.3.8): try the system media session FIRST —
            // that is the only path that reaches the app actually
            // playing while the launcher sits in the background (the
            // synthetic-key path only reaches the launcher's own
            // window). Fall back to the normal key path when the
            // dispatch throws. Mute keeps its old volume toggle as
            // the fallback AND as the primary when nothing is playing:
            // dispatchMediaKeyEvent silently no-ops with no active
            // session, and mute on the home screen must keep working.
            "mute" -> {
                if (RemoteBus.isMusicActive(context)) {
                    if (!RemoteBus.dispatchMediaKey(context, key)) {
                        RemoteBus.adjustVolume(context, key)
                    }
                } else {
                    RemoteBus.adjustVolume(context, key)
                }
            }
            "play_pause", "rewind", "fast_forward", "stop" -> {
                if (!RemoteBus.dispatchMediaKey(context, key)) RemoteBus.dispatch(key)
            }
            "home" -> RemoteBus.dispatchHome()
            // v1.4.4: SOURCE fallback key (see switchInput) — also
            // sendable directly via POST /api/key {"key":"tv_input"}.
            "tv_input" -> RemoteBus.dispatch(key)
            "up", "down", "left", "right", "ok", "back",
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "channel_up", "channel_down",
            "red", "green", "yellow", "blue",
            "menu", "guide", "info", "exit" -> RemoteBus.dispatch(key)
            else -> { /* unknown key: ignore */ }
        }
    }

    /** Run [block] on the main thread and wait for its result. */
    private fun <T> mainCall(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: T? = null
        var done = false
        main.post { result = block(); synchronized(this) { done = true; (this as Object).notifyAll() } }
        synchronized(this) {
            while (!done) (this as Object).wait(5000)
        }
        // Main thread never answered (should not happen while the service
        // runs): run on this thread instead — startActivity with
        // FLAG_ACTIVITY_NEW_TASK is safe off the main thread.
        if (!done) return block()
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun notifyChanged() {
        main.post { listener?.onDataChanged() }
    }

    // ---------------- UDP discovery ----------------

    private fun serveUdp() {
        try {
            val socket = DatagramSocket()
            socket.broadcast = true
            val payload = JSONObject()
                .put("type", "sc-launcher")
                .put("name", "SC Launcher")
                .put("port", PORT)
                .toString().toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(
                payload, payload.size,
                InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT
            )
            while (running) {
                try { socket.send(packet) } catch (e: Exception) { Log.e(TAG, "udp send failed", e) }
                Thread.sleep(2000)
            }
            socket.close()
        } catch (e: InterruptedException) {
            // stopped
        } catch (e: Exception) {
            Log.e(TAG, "UDP discovery failed", e)
        }
    }

    companion object {
        const val TAG = "SCLauncherServer"
        const val PORT = 4567
        const val DISCOVERY_PORT = 4568
    }
}
