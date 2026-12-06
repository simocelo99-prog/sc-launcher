# SC Launcher Remote — phone companion app

Android phone app that controls the **SC Launcher – Premium Edition** TV
app over the same Wi-Fi. LAN only — no cloud, no account, no ads, no
analytics. **Completely free.**

- Package: `com.sc.launcher.remote`
- Version: **1.2.5 (code 8)**
- minSdk 23, targetSdk 34, compileSdk 34
- Plain Views (no Compose), AndroidX appcompat + recyclerview +
  security-crypto only. HTTP via `HttpURLConnection` — no external HTTP libs.

## Identity (LOCKED)

**SC Launcher – Premium Edition.** Completely free, SC branding
throughout. The phone app is branded as such: the launcher label is
**SC Launcher Remote**, the header shows **Premium Edition • Free** in
gold under the app name, and the gear in the header opens Settings
(Language / About / App updates) — About opens a
dialog with the edition, version, and storage version.

Black × blue Neon × gold touches. Own personality — **not** a Google TV
copy: no Google TV styling, layout, or branding anywhere in this app.
The custom SC logo is the vector drawable
`app/src/main/res/drawable/ic_sc_logo.xml` (black tile, blue Neon SC
monogram, gold play triangle + gold dot). **The TV app must use this same
vector verbatim** so both apps carry one locked identity. It is also the
launcher icon (`android:icon="@drawable/ic_sc_logo"`).

## Compatibility

- **minSdk 23 (Android 6.0)** — lowered from 24: nothing in the app
  needs API 24. The floor is API 23 itself, set by two things that both
  need exactly 23: `Context.getColor()` (AppsFragment) and the Keystore
  AES-256-GCM master key used by EncryptedSharedPreferences
  (security-crypto). appcompat 1.7.0, recyclerview 1.3.2 and
  security-crypto 1.0.0 all support 23. No Android 12+ feature is
  required, and no Google-TV-only feature exists on the phone side
  (there is nothing TV-specific here at all — it is a plain phone app
  talking HTTP + UDP on the LAN).
- **Screen sizes / densities:** every screen is a `ScrollView` with
  `match_parent` widths and weight-based rows, so small phones
  (320dp wide), large phones and tablets all fit. The tab bar is a
  `HorizontalScrollView` (all 7 tabs stay reachable). The D-pad is
  3×72dp = 216dp + padding, which fits a 320dp screen. The glow
  swatches on the Style screen share the row width equally (weight 1,
  40dp tall) instead of a fixed pixel size. The one remaining fixed
  size is the Kids-apps `ListView` at 320dp tall inside its ScrollView
  — it scrolls internally and does not break small screens, but it is
  not proportional. No `layout-swXXX` variants are needed at this size.
- **Permissions:** only `INTERNET`, `ACCESS_NETWORK_STATE`,
  `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` (UDP discovery)
  and `VIBRATE` (haptics). No storage/media permission: the gallery
  picker is the system picker (`ActivityResultContracts.GetContent`),
  which grants access to the picked image itself, and backup
  save/restore use the Storage Access Framework.

## Architecture (FAST, STABLE, EXTENSIBLE)

The three layers stay separate — no fragment talks to the network or to
storage directly except through them:

- **Network — `TvClient.kt`:** the whole TV protocol in one place
  (`HttpURLConnection`, 5 s connect + read timeouts, every call off
  the UI thread). Fragments never build a URL or parse a response
  themselves.
- **Storage — `TokenStore.kt`:** pairing tokens per TV + last TV,
  in `EncryptedSharedPreferences` with a plain-private-prefs fallback.
- **UI — `MainActivity.kt` + the 7 fragments:** tabs, dialogs and
  lists only; each fragment owns one screen and calls `makeClient()`.

**In-app self-update (v1.2.0).** The phone app checks for its own
updates from the public GitHub API
(`GET https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest`,
no auth) — the release tag is `v<versionName>` and the body carries a
`remoteVersionCode: <code>` line (the phone app's own code; the TV's
`versionCode:` line is never the phone's version) plus release notes;
the phone downloads the asset named `SC-Launcher-Remote.apk` (the TV
app downloads `SC-Launcher-TV.apk`). A release is newer when its body
`remoteVersionCode` is higher than the installed one. Settings → App
updates shows the current version, a
**Check for updates** action, and an auto-check-on-launch toggle
(default ON, persisted in plain private prefs). A newer version shows
a dialog with the version + release notes and Update / Later buttons;
when an update is available the app also posts a system notification
(periodic background check every 6 h; Android 13+ asks for the
notification permission once; one notification per version) — tapping
it opens the same update dialog.
Update downloads the APK to the app cache dir with a visible progress
bar, then hands it to the system installer via a FileProvider URI
(`REQUEST_INSTALL_PACKAGES` in the manifest,
`res/xml/file_paths.xml`, authority
`<package>.fileprovider`). **Honest limit, shown in the dialog:**
on stock Android the app cannot install silently — the system
installer always asks the user to confirm Install once, and
"Install unknown apps" must be granted once (the app opens the
system screen for it and continues the update when the user comes
back). No root, no silent install. A failed check (no network,
non-200, malformed JSON) shows a short toast, never a crash; a
cancelled/failed download deletes its partial file.

**Versioned phone-side storage (current version: 1).** The stored
state carries a `store_version` key (`TokenStore.STORE_VERSION = 1`).
`MainActivity` calls `TokenStore.migrateIfNeeded()` on every launch
(no-op once current). Migration rules, documented in `TokenStore.kt`:
legacy v1.0.0 installs (no version key) are stamped v1 as-is — their
keys are already v1-shaped, so no token is lost; a store newer than
the build understands is left untouched; future versions add one
migration step per version and bump `STORE_VERSION`. The store is
never wiped on an unknown version. The About dialog shows the stored
version (`Storage vN`).

**No crashes on missing data / permissions (audited).** Every network
call runs off the UI thread with a 5 s timeout and is wrapped in
`try/catch`; a TV that is unreachable, returns a 404 (e.g. no
`/api/device-info` yet — shown as "not supported yet"), or returns
malformed JSON produces a clear status/toast, never a crash. A 401
clears the token and re-prompts for the pairing code. Details:

- `TvClient.getApps()` / `getThemes()`: one malformed entry is
  skipped instead of dropping the whole list; string arrays use
  `optString` + blank filtering.
- Photo send (Wallpaper + Style): the image is decoded **downsampled**
  (`inJustDecodeBounds` + `inSampleSize`) so a tens-of-megapixels
  phone photo never sits at full resolution in memory (OOM before the
  downscale step was the real risk); streams are closed with `.use`;
  a cancelled picker simply does nothing (`uri == null` → return),
  an undecodable image shows "Could not send the photo".
- **Backup import validates before applying anything:** the picked
  file is read bounded (refused over 2 MB), must parse as JSON, and
  must carry the marker `"format":"sc-launcher-backup"` — the same
  marker the TV's own `BackupManager.importJson` requires. A random
  JSON/text/oversized file is rejected with "That file is not a valid
  SC Launcher backup" and nothing is sent to the TV. Export is
  checked the same way before it is handed to the save/share sheet.
  A cancelled save dialog (`uri == null`) is a no-op.
- Manual IP entry is validated (IPv4/hostname characters only) before
  connecting; a bad host shows a toast instead of a doomed connect.
- Background callbacks check `isAdded` before touching the activity,
  and the 401 re-pair dialog is never shown on a finishing activity.
- Known residual (not a crash): a few older background callbacks in
  Apps/Modes/Device still call `requireActivity()` unguarded — if the
  fragment was detached in the meantime that worker thread dies
  silently; the app itself does not crash. The paths touched in this
  pass (backup, photo send, pairing errors) are guarded.

**Small APK:** no heavy assets — the only artwork is the vector SC
logo (`ic_sc_logo.xml`) plus small vector/shape drawables. The only
dependencies are appcompat, recyclerview and security-crypto; no
image, networking, or analytics libraries. The whole `phone/`
source tree is ~304 KB.

## Screens (7 tabs)

| Tab | What it does |
|---|---|
| Remote | D-pad (up/down/left/right + OK), Back, Home, Volume up/down, Mute. Haptic feedback on every press. |
| Apps | Installed apps from the TV. Tap = **launch instantly** (see below). Drag rows to reorder (long-press to drag; up/down buttons as fallback). ★ favorite (shows in the TV Quick Access row), hide/unhide (hidden apps stay listed here, dimmed), lock/unlock per app (🔒 badge; launching a locked app asks for the parent PIN on the phone first), uninstall (TV shows the system confirmation dialog — confirm on the TV with the remote), default IPTV player + default video app pickers. |
| Wallpaper | 3 levels (Dynamic Neon / Cinematic / Pure Black), accent color presets, send a photo as wallpaper (gallery pick, downscaled to max 1920×1080, JPEG ~85, capped at ~2 MB, sent as base64). |
| Device | Device Info Center — the TV's storage, RAM used/available, internet status, Android version, model, IP. Values come only from `GET /api/device-info`; if the TV build has no such endpoint yet, a clear note is shown instead of invented numbers. |
| Style | SC Personalization, all controls, applied live: (a) glow color swatches, (b) icon size small/medium/large, (b2) icon shape rounded/square/circle, (b2b) icon style neon glow / flat, (b3) font size small/medium/large, (c) home section order by drag (hero, Quick Access, Installed Apps, wallpapers), (d) clock digital/analog, (e) background neon/cinematic/black/custom (custom = send-a-photo flow), (f) menu transparency 0–100% slider. Current values are loaded on open (`GET /api/personalization`). **Theme Store section at the top** lists the TV's themes (`GET /api/themes` — bundled themes plus the user's own wallpapers from the phone); tap one to apply it live (`POST /api/themes/apply`). The applied theme is marked (glow + background + icon shape match). |
| Modes | SC Kids Mode + SC Performance Mode. Kids: on/off toggle, allowed-apps checklist, change PIN. Turning Kids Mode OFF requires the PIN (prompted, sent with the request; wrong PIN → 403 → clear "Wrong PIN" error). Default PIN is 0000 until changed. Performance: simple on/off toggle. Current state shown clearly. |
| Backup | Backup &amp; restore: download the TV's full settings as one JSON file (`GET /api/backup`) and save it with the system file picker (e.g. Downloads) or share it via the share sheet; pick a saved backup file to restore everything on the TV (`POST /api/backup/restore`). The screen warns plainly that the backup contains the parent PIN and must be kept private. |

## Language — Arabic + English (v1)

The phone app is bilingual. All user-visible strings live in
`app/src/main/res/values/strings.xml` (English, the fallback) and
`app/src/main/res/values-ar/strings.xml` (Arabic — every string has a
translation with identical format arguments). Settings → **Language**
opens a 3-choice dialog: **System
default / العربية / English**. Picking one persists immediately
(`AppLocale`, plain private prefs — not a secret, so not in the
encrypted TokenStore) and recreates the activity so the whole UI
switches at once; the connection survives because onCreate
re-connects to the last TV from the stored token. RTL is full:
`android:supportsRtl="true"` in the manifest, `start`/`end` attributes
only (no `left`/`right` anywhere), and `AppLocale.wrap()` sets the
layout direction from the locale. Adding a language later is just a
new `res/values-xx/strings.xml` folder plus one dialog entry. Dialog
Cancel/OK use app strings (`R.string.cancel` / `R.string.dialog_ok`),
not `android.R.string.*`, so they follow the app language too.

Tapping an app sends the launch command **immediately** — see
`AppsFragment.onAppTapped()`. The tap handler starts the background
network thread directly: no animation gates the request, no animation
holds the UI thread. Animations, if any, are cosmetic only.

## Connection flow

1. The phone listens for the TV's UDP broadcast on port **4568**
   (`{"type":"sc-launcher","name":"SC Launcher","port":4567}`) and
   connects automatically. Manual IP entry is the fallback.
2. First connection prompts for the 4-digit code shown on the TV
   (Settings > Phone) → `POST /api/pair` → token stored per TV in
   `EncryptedSharedPreferences` (falls back to private SharedPreferences
   if encrypted storage is unavailable).
3. Every later request sends header `X-SC-Token`. A 401 clears the
   token and re-prompts for the code.
4. If the TV's IP changes, the next broadcast re-discovers it; the
   Retry button also re-scans.
5. All network calls time out in 5 s and run off the UI thread.

## Protocol implemented (TV HTTP server on LAN port 4567, JSON)

| Call | Notes |
|---|---|
| `GET /api/ping` → `{"ok":true,"name":"SC Launcher","version":"1.0.0"}` | reachability check |
| `POST /api/pair {"code":"1234"}` → `{"token":"<32-hex>"}` | no token header |
| `POST /api/key {"key":"up"\|"down"\|"left"\|"right"\|"ok"\|"back"\|"home"\|"vol_up"\|"vol_down"\|"mute"}` | |
| `GET /api/apps` → `[{"package","label","order","hidden","favorite","locked"}]` | |
| `POST /api/launch {"package":..}` | sent instantly on tap |
| `POST /api/launch {"package":..,"pin":"0000"}` | locked app: PIN sent with the launch; missing/wrong PIN → `{"ok":false,"error":"pin_required"}` / `{"ok":false,"error":"wrong_pin"}` — phone shows a clear error and notes the TV will also ask for the PIN on screen |
| `POST /api/apps/lock {"package":..,"locked":true\|false}` | per-app PIN lock (same parent PIN as Kids Mode) |
| `POST /api/apps/order {"order":["pkg1",…]}` | |
| `POST /api/apps/hidden {"package":..,"hidden":bool}` | |
| `POST /api/apps/favorite {"package":..,"favorite":bool}` | → TV Quick Access row |
| `POST /api/apps/uninstall {"package":..}` → `{"ok":true}` | TV fires `ACTION_DELETE`; user confirms on the TV |
| `POST /api/defaults {"action":"iptv"\|"video","package":..}` / `GET /api/defaults` → `{"iptv":"pkg"\|null,"video":"pkg"\|null}` | empty package clears |
| `POST /api/wallpaper {"level":"neon"\|"cinematic"\|"black"}` or `{"image":"<base64 jpeg>"}` | |
| `POST /api/theme {"accent":"#RRGGBB"}` | same accent as personalization glow |
| `GET /api/personalization` → `{"glow","iconSize","sectionOrder":["hero","quick","apps","wallpapers"],"clock":"digital"\|"analog","background":"neon"\|"cinematic"\|"black"\|"custom","menuTransparency":85,"iconShape":"rounded"\|"square"\|"circle","fontSize":"small"\|"medium"\|"large","iconStyle":"neon"\|"flat"}` | iconStyle defaults to "neon" when the TV omits it |
| `POST /api/personalization {partial fields}` → `{"ok":true}` | incl. `{"iconStyle":"neon"\|"flat"}` — same field name as the TV app; a TV that does not know it yet ignores the unknown field |
| `GET /api/themes` → `[{"id":"neon-blue","name":"Neon Blue","glow":"#22B8FF","background":"neon","iconShape":"rounded"}, …]` | bundled + user's own wallpapers |
| `POST /api/themes/apply {"themeId":"neon-blue"}` → `{"ok":true}` | applies live |
| `GET /api/backup` → full settings JSON (settings, favorites, hidden apps, order, wallpaper, PIN, Kids allowed apps, locked apps, personalization, themes) | contains the PIN — phone UI warns to keep it private |
| `POST /api/backup/restore` (whole backup JSON as the body) → `{"ok":true}` | restores everything on the TV |
| `GET /api/modes` → `{"kids":bool,"performance":bool}` | |
| `POST /api/modes {"kids":true}` / `{"performance":bool}` / `{"kids":false,"pin":"0000"}` | turning Kids off needs the PIN; wrong PIN → 403 `{"ok":false,"error":"wrong_pin"}` |
| `GET /api/kids/apps` → `{"allowed":["pkg",…]}` / `POST /api/kids/apps {"allowed":[…]}` | |
| `POST /api/kids/pin {"current":"0000","new":"1234"}` → `{"ok":true}` or 403 wrong_pin | |
| `GET /api/device-info` → `{"model","androidVersion","ipAddress","storageTotalBytes","storageFreeBytes","ramTotalBytes","ramAvailableBytes","internetConnected"}` | **phone-side extension** — the TV must implement it (real Android data only); the phone shows a clear "not supported yet" note on HTTP 404 |

## Build

```bash
cd phone
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

CI (`.github/workflows/build-phone-apk.yml` at the repo root) builds the
signed release APK on every push touching `phone/**` and uploads it as an
artifact. The Gradle setup (AGP 8.13.0, Gradle 8.14.3, Kotlin 2.0.21, JDK 21)
is the proven `sc-fast-view` setup. The APK is signed with the fixed
SC Launcher release key (alias `sclauncher`, GitHub secrets — same key as
the TV app, so both apps share one signing identity).

## Project layout

```
phone/
  settings.gradle  build.gradle  gradle.properties  gradlew[.bat]
  gradle/wrapper/gradle-wrapper.properties
  app/build.gradle  app/proguard-rules.pro
  app/src/main/AndroidManifest.xml
  app/src/main/java/com/sc/launcher/remote/
    MainActivity.kt        # tabs, connection status, discovery, pairing,
                           #   language dialog (System / العربية / English),
                           #   in-app self-update dialogs + download (v1.2.0)
    AppLocale.kt           # per-app language persistence + locale wrap
    TvClient.kt            # full protocol client (HttpURLConnection, 5 s timeouts)
    UpdateChecker.kt       # self-update check: GitHub releases/latest,
                           #   versionCode/semver newer-rule, auto-check toggle
    UpdateInstaller.kt     # self-update download (progress, cancel) + install
                           #   via FileProvider, unknown-sources gate
    TokenStore.kt          # per-TV token, EncryptedSharedPreferences,
                           #   versioned store (STORE_VERSION = 1) + migration
    Discovery.kt           # UDP broadcast listener, port 4568
    RemoteFragment.kt      # D-pad remote
    AppsFragment.kt        # apps: instant launch, drag reorder, favorites,
                           #   hide, per-app PIN lock, uninstall, defaults
    WallpaperFragment.kt   # wallpaper levels, accent, send-a-photo
    DeviceFragment.kt      # Device Info Center
    PersonalizationFragment.kt  # Style: Theme Store, glow, icon size/shape/style,
                           #   font size, section order, clock, background,
                           #   transparency
    ModesFragment.kt       # Kids Mode + Performance Mode
    BackupFragment.kt      # backup export (save/share) + import/restore
  app/src/main/res/        # layouts, values, values-ar (Arabic strings),
                           #   drawables (incl. ic_sc_logo.xml),
                           #   xml/file_paths.xml (FileProvider cache paths)
```

## Not verified locally

There is no Android SDK, Java, or Kotlin compiler on this machine, so the
project has **not been compiled** here. Verified instead: XML
well-formedness of every resource file, cross-checks that every
`R.id` / `R.string` / `R.drawable` / `R.color` reference resolves, and a
careful Kotlin review. The CI build is the compile check — fix failures
from its logs.
