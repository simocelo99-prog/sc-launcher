# SC Launcher – Premium Edition (v1.4.0)

Custom Android TV launcher for the Sharp 4T 65" Google TV — and for
Android TV / TV boxes in general (API 21+, Leanback and non-Leanback).
Black × blue Neon × gold identity (own design — not a Google TV copy),
D-pad/remote only, no ads, no internet needed for the launcher itself,
fast and light for low-end Android TV. Completely free, SC branding
throughout.

- `tv/` — the native Kotlin TV app (package `com.sc.launcher`, minSdk 21,
  targetSdk 34, version 1.4.0 code 15). See `tv/README.md` for the build.
- The phone companion app implements the client side of the protocol
  below; both apps must implement it exactly as written here.

## Home screen (v1.3 redesign)

Full-screen photo wallpaper (the user's photo or the built-in level),
nothing translucent over it except a subtle dark gradient scrim across
the bottom ~25% so tile labels stay readable on any wallpaper, light or
dark. Minimal top bar: a compact "Setting" pill top-left (opens
the sidebar overlay; Settings is an item inside it) and live clock + date + real weather (Open-Meteo, Cairo, refreshed every 2 h) top-right. ONE
wide bottom dock row of small tiles = ALL visible apps on a
translucent dark-navy strip, in the user's custom order (favorites
are ★-marked but no longer jump to the front; first run is favorites
first, then the rest alphabetically). The dock scrolls
horizontally; the wallpaper stays fully visible above the strip. No
hero banner, no persistent sidebar, no persistent bottom hints bar, no
other rows.

The sidebar is an OVERLAY now: OK on the Setting pill opens it; Right returns to the dock (last
content focus); Back closes it. The sidebar column scrolls (v1.3.4), so
every item — including Close All, Quick Control and the weather card —
is reachable on a 1080p screen. The overlay panel is opaque dark navy
— the wallpaper never bleeds through it. It holds the same items as
before: SC logo header, Home / IPTV / Apps / Favorites / Quick Control
/ Prayer Times / Settings, weather widget. In Kids Mode it shows only Home + "Exit
Kids Mode" (and the top-bar Setting pill is hidden too).

Rehoused, not removed: Recent row (recently used apps, most recent
first, max 8) now sits at the TOP of AppsActivity, above the full app
grid; Installed Apps live in AppsActivity; Dynamic Wallpapers live in
Settings > Theme Store / Personalization; Quick Control lives in the
sidebar overlay; Manage Apps is reachable from the tile long-press
menu and from Settings > Manage Apps.

## Remote navigation (Phase 1 — locked model, v1.1 layout)

- **Up / Down:** move between SECTIONS — top bar (Setting pill) ↔
  dock (all apps). The dock column is kept when moving between them.
- **Left / Right:** move between tiles INSIDE the dock.
- **OK:** open the focused app. **Back:** go back; when the sidebar
  overlay is open, Back closes it first. **Home:** return to the home
  screen (the remote's Home key goes to the default launcher, which is
  this app; the on-screen Home item focuses the dock's first tile).
- **Long-press OK** on an app opens its options menu (favorite / hide /
  reorder / uninstall / lock / set default). The **MENU key mirrors
  long-press** exactly, for remotes without long-press.
- **Sidebar overlay:** OK on the Setting pill opens it (focus goes to the last-used nav item); Left
  from the dock's first tile does NOT open it — it does nothing (except in Kids Mode, where the
  Setting pill is hidden and Left from the first tile is the only way to reach "Exit Kids Mode");
  Right from the sidebar returns to the dock (to the last content focus);
  Up/Down inside the sidebar move between its nav items. In Kids Mode
  the sidebar shows only Home + "Exit Kids Mode".
- **Neon focus frame:** every focused element shows a clear, visible
  glowing frame — tiles via the `tile_bg` selector + `FocusHelper`
  (accent-coloured border, scale-up unless Performance Mode is on),
  sidebar items via the `nav_item_bg` selector (blue pill), the
  Setting pill via `FocusHelper`.
- **Focus restore (treated as a bug if lost):** the launcher records
  the focused element (section + position + package) on every focus
  change and again in `onPause` / before launching. On resume it
  restores focus EXACTLY on that element. If the element is gone
  (uninstalled / hidden), it falls back to the same package in the
  dock, then the same position, then the dock's first tile, then the
  Setting pill — never a crash, never a focus-less screen. First
  launch focuses the dock's first tile. The same save/restore applies
  to the full app grid (`AppsActivity`). Row rebuilds (phone-driven
  changes, app install/remove) also re-restore focus.
- **Phone remote = physical remote:** keys arriving over the LAN
  protocol (`POST /api/key`) are re-dispatched as real key events
  through the same `dispatchKeyEvent` path, so the phone honours
  exactly the same mapping. No phone-side change was needed.

## Auto-start on boot (Phase 1)

The launcher starts when the TV turns on, by definition of being the
default home app: `MainActivity` declares `ACTION_MAIN` +
`CATEGORY_HOME` + `CATEGORY_DEFAULT` + `CATEGORY_LEANBACK_LAUNCHER` +
`CATEGORY_LAUNCHER` (see `tv/app/src/main/AndroidManifest.xml`), so
once the user picks SC Launcher as the home app, the system launches
it at boot and on every Home press. Both Leanback and non-Leanback
intent categories are declared, so it works on Google TV and on
plain TV boxes. Additionally, `BootReceiver` (exported receiver for
`BOOT_COMPLETED`, permission `RECEIVE_BOOT_COMPLETED`) starts the
phone-control foreground service right after boot, so the phone can
reach the TV even before the home UI opens; this is best-effort —
Android 12+ may defer a foreground-service start from a boot
receiver, in which case the service starts a moment later when the
home UI opens (`MainActivity.onCreate` starts it too).
**Verification status (honest): no device or emulator is available in
this environment, so boot behaviour could NOT be observed live.** What
was verified instead: the manifest intent-filter and receiver
declarations (present and well-formed), the `RECEIVE_BOOT_COMPLETED`
permission, the `BOOT_COMPLETED` → `startForegroundService` path
with its try/catch fallback, and that `MainActivity` starts the same
service in `onCreate`. The on-device check still to do: reboot the TV
and confirm SC Launcher appears as the home screen and the phone can
reach it immediately.

## App management (v1)

- **Favorites:** the dock shows ALL visible apps, in the user's custom
  order (favorites are ★-marked but no longer jump to the front).
  Defaults (if installed): IPTV, YouTube, Netflix, Prime Video. Any
  app can be added to / removed from favorites; persists in
  SharedPreferences.
- **Hide:** any app can be hidden. Hidden apps disappear from home rows
  and the app grid; they stay visible in Settings > Manage Apps with an
  unhide option.
- **Reorder by remote:** long-press OK on ANY tile (or the MENU
  key) opens the Neon context menu; "Move" enters move mode — D-pad
  left/right moves the tile anywhere in the full dock order, OK confirms,
  Back cancels. "Move left" / "Move right" shift it one step at once,
  no move mode. The same two one-step moves are in the Apps grid menu.
  Order persists in the stored full app order. (v1.3.4: move used to be
  favorites-only — the user asked for it on every app. Moving never
  stars the app; favorites stay a separate ★ badge.)
- **Uninstall:** context menu "Uninstall" first calls
  `PackageInstaller.uninstall()` with a status receiver (v1.3.7): the
  system shows its own small confirmation dialog (started from the
  `STATUS_PENDING_USER_ACTION` intent) and reports success / cancel /
  failure with a toast. If NO status callback arrives within ~20 s
  (the dialog never appeared on the Sharp Google TV), the launcher
  falls back once to the app's system Settings page, where Uninstall /
  Disable always works, and toasts what happened. Cancel never opens
  Settings. The launcher refreshes afterwards (PACKAGE_REMOVED
  receiver + refresh on resume).
- **Default apps:** per-action defaults in SharedPreferences — "default
  IPTV player" and "default video app". The IPTV tile uses the stored
  default if set and installed, else any known IPTV player, else a toast
  hint. Context menu offers "Set as default IPTV player" / "Set as
  default video app"; Settings > Default apps lists both slots with a
  chooser and a clear option.

Context menu (long-press OK on any app tile, Neon-styled, fully
D-pad navigable): Add to / Remove from favorites · Hide app · Move ·
Uninstall · Set as default IPTV player · Set as default video app
(default entries shown only where sensible).

## Device Info Center

Settings > Device Info. All values are LIVE, read from Android when the
screen opens (and on resume / refresh) — never hardcoded or estimated.
If a value cannot be read it shows "unavailable", never a fake number.

- Storage used / free / total — `StatFs` on `Environment.getDataDirectory()`
- RAM used / available — `ActivityManager.MemoryInfo` (`availMem`/`totalMem`)
- Internet: connected or not — `ConnectivityManager` active network;
  Wi-Fi network name (SSID) via `WifiManager` (on Android 10+ the SSID
  needs location permission — if unavailable it shows "Connected (Wi-Fi)"
  with no name rather than failing or showing a fake name)
- Android version — `Build.VERSION.RELEASE` + API level
- Device — `Build.MODEL`, `Build.BRAND`, `Build.MANUFACTURER`

## Home button, remote-only, personalization

- **Home:** the app registers `CATEGORY_HOME` + `CATEGORY_LEANBACK_LAUNCHER`
  + `CATEGORY_LAUNCHER`, so when it is the default home the remote's Home
  key brings up the launcher (system behavior for the default launcher).
  Honest note: `KEYCODE_HOME` cannot be intercepted by a regular app — the
  guarantee is correct default-home registration plus the on-screen Home
  action (sidebar Home scrolls to top and clears any open screen).
- **Remote only:** every control, dialog and setting is fully operable
  with D-pad + OK + Back. Every interactive view is focusable with a
  visible glowing focus frame; dialogs open with a sensible default
  focus; no swipe-only or touch-only gestures; every long-press action is
  also reachable via the MENU key; the transparency slider steps with
  D-pad left/right.
- **Personalization** (Settings): glow colour (neon swatches), icon size
  (small / medium / large), icon shape (rounded / square / circle), icon
  style (Neon glow / Flat — Neon = glowing 4dp focus stroke + bright fill
  + scale-up, Flat = 2dp solid focus stroke, no scale-up, no bright fill),
  font size (small / medium / large), clock shape
  (digital / analog), background (neon / cinematic / black / custom),
  menu transparency (0–100%, D-pad slider). All persist in
  SharedPreferences and apply live on the home screen. NOTE (v1.1):
  section order is VESTIGIAL on the home screen — the home is a single
  all-apps dock now, so the stored order is ignored there. The setting
  is kept (and still carried by GET/POST /api/personalization and by
  backup) so the phone companion keeps working unchanged; the reorder
  UI in Settings was removed because it would change nothing. Menu
  transparency no longer fades the sidebar (the overlay panel is opaque
  by design); it now drives the dim backdrop behind the overlay.
- **Language** (Settings, first section): System default / العربية /
  English. Applies immediately (activity recreates); Arabic gets full RTL
  mirroring (manifest `supportsRtl="true"`, all layouts use start/end).
  The choice is stored in SharedPreferences (`language`, default
  `"system"`) — the same key the phone protocol's personalization
  does NOT carry (language is a per-device TV setting, not synced from
  the phone). The home screen also re-checks the language on resume, so
  switching in Settings updates the home screen when you go back.
- **Switch launcher** (Settings): opens the system Home settings
  (`Settings.ACTION_HOME_SETTINGS`), falling back to a HOME-intent
  chooser, then to a hint (system Settings > Apps > Default apps >
  Home app). The app never sets itself as default silently.

## Kids Mode

Settings > Kids Mode. When ON, home shows ONLY the apps the parent
marked as suitable. Everything else is hidden — Settings, Device Info,
Personalization, pairing, Manage Apps. Sidebar shows only Home plus an
"Exit Kids Mode" lock tile. Parent picks allowed apps in Settings >
Kids Mode (D-pad checklist). Exiting requires a PIN (D-pad numeric
entry screen); default PIN is `0000` until changed in Settings > Kids
Mode > Change PIN (requires the current PIN). The PIN is stored in
SharedPreferences — a parental lock, not high-security storage.

## Performance Mode

Settings > Performance Mode (toggle, persists, applies live). When ON:
no focus-scale animations, flat borders instead
of glow, static background only (no dynamic wallpaper animation),
smaller icon cache and downscaled wallpaper bitmap.

## Launch speed (locked)

Animations are cosmetic only and never slow app launching. Pressing OK
on an app fires the launch intent IMMEDIATELY on that key press; no
entrance animation gates the intent and no animation holds the UI thread.

## In-app self-update (v1.2)

The TV app updates itself from GitHub releases — no sideloading, no
re-pairing. Settings > App updates shows the installed version, a
"Check for updates now" action, and an automatic-check toggle
(default ON); when ON, MainActivity checks once per launch, a few
seconds after the home UI is up, so the check never delays the home
screen. A manual check reports the outcome with a short toast
(up to date / check failed); an automatic check stays silent unless an
update exists.

- **Source (fixed contract, shared with the phone app and the release
  workflow):** `GET https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest`
  (public repo, no auth). Release tag `v<versionName>`; the release body
  carries a machine-readable `versionCode: <code>` line (the TV app's
  code) plus a `remoteVersionCode: <code>` line (the phone app's own
  code, v1.3.5) plus human release notes. Stable asset names per
  release: the TV app downloads `SC-Launcher-TV.apk` (via its
  `browser_download_url`), the phone app downloads
  `SC-Launcher-Remote.apk`.
- **Newer-version rule:** the `versionCode` from the release body wins
  when present, otherwise the tag semver is compared with the installed
  versionName. (The phone app compares only `remoteVersionCode` with
  its own code, and offers no update when the line is absent — the
  TV's `versionCode` is never the phone's version.)
- **Delta updates (v1.3.5):** when the release also carries a patch
  (`SC-Launcher-TV-<from>-to-<to>.patch` plus `SC-Launcher-TV-patch.json`
  metadata), the TV downloads the small patch instead of the whole
  APK, rebuilds the new APK from the installed one (bsdiff via
  jbsdiff — pure JVM, no NDK), verifies its SHA-256 against the
  metadata, and installs it the same way. Any delta failure falls
  back silently to the full-APK download.
- **Update notifications (v1.3.6):** the phone app posts a system notification when its own update is available (periodic WorkManager check every 6 h, `POST_NOTIFICATIONS` on Android 13+, one notification per version; tapping it opens the update dialog), and the TV shows a gold "Update available" pill in the home top bar (driven by the launch auto-check plus a 30-min re-check while home is visible; tapping it opens the update dialog). Both respect the auto-check toggle and Kids Mode suppression.
- **Uninstall via PackageInstaller (v1.3.7):** "Uninstall" first tries `PackageInstaller.uninstall()` with a status receiver, so the system's own small confirmation dialog appears instead of jumping straight to Settings; the Settings page stays only as a ~20 s timeout fallback (no status callback at all), and cancelling never opens Settings.
- **Prompt:** a compact Neon-styled dialog with the new version number and short,
  plain-language "What's new" bullets (the release workflow writes them clean;
  the app also strips any markdown / commit hash / asset list as a safety net),
  Update / Later buttons, fully D-pad navigable with
  "Update" focused by default. Download shows a visible progress bar
  (the APK goes to the app cache dir); Back cancels it.
- **Install:** via FileProvider + `ACTION_VIEW`
  (`application/vnd.android.package-archive`). If "Install unknown
  apps" is not granted yet (API 26+), a Neon dialog explains the
  one-time step and opens system settings
  (`ACTION_MANAGE_UNKNOWN_APP_SOURCES`); coming back re-checks and
  starts the install automatically.
- **Honest limit (shown in the dialog, not hidden):** on stock Android
  the app CANNOT install silently — the system installer always asks the
  user to confirm Install once, and "Install unknown apps" must be
  granted once. No root, no silent install.
- **Failure behaviour:** no network / non-200 / malformed JSON / missing
  TV asset = "no update" (never a crash, never a dialog on its own).

---

## Phone protocol (TV = server, phone = client)

TV runs an embedded HTTP server on LAN port **4567** (raw ServerSocket,
minimal HTTP/1.1 parsing, no external dependencies). JSON bodies.
UDP discovery broadcast on port **4568** every 2 s:

```json
{"type":"sc-launcher","name":"SC Launcher","port":4567}
```

Phone also supports manual IP entry. After pairing, clients must send
header `X-SC-Token` with the stored token on every call except
`/api/pair` and `/api/ping`.

### What's new in v1.4.0

- **TV features (TV v1.4.0, phone v1.2.5):** sleep timer (30/60/90 min,
  screen off via Device Admin); next-prayer countdown + Hijri date on
  home (same Aladhan data, no new API call); app search (D-pad friendly,
  system TV keyboard); Bluetooth quick-connect in Quick Control (paired
  audio devices, real A2DP state); storage cleaner (real per-app cache
  sizes, own-cache clear, App info page per app); picture mode (opens
  system picture settings — no public API can set it directly);
  quick-switch between the last two apps (Quick Control row + double
  Home); adhan alert at prayer time (banner + cached adhan audio,
  separate alert/sound toggles, no alert in Kids Mode); elegant idle
  screen (clock, dates, weather, next prayer over wallpaper); auto
  game mode (Performance Mode on game launch, restored on return home,
  prompt to open picture settings); 3-day weather forecast (Open-Meteo
  daily high/low); cast photos and videos from the phone (new Cast tab,
  fullscreen viewer on the TV); built-in internet speed test in Device
  Info (real Cloudflare-measured download + upload).

### What's new in v1.3.9

- **Phone cleanup (phone v1.2.4, TV unchanged):** the header pills
  (Language / About / Updates) moved into a Settings gear menu, so the
  app title is no longer crushed, and "Not connected to a TV" is shown
  only once — in the top connection card — instead of three times at
  once. The Connect button is now the single connect action.

### What's new in v1.3.8

- **Luxury phone redesign:** deep black + gold + blue-neon remote and
  Apps screens (circular D-pad with glowing gold OK, dark cards, gold
  tab indicator, real app icons in the Apps list), new recolored SC
  logo as the phone app icon (TV icon unchanged). About shows
  Developer: Mostafa Mahmoud + Contact: SC.downloder@gmail.com.
- **Power button:** turns the screen off via Device Admin
  (`lockNow()`, one-time activation in TV Settings) and wakes the TV
  back up with the phone's IR blaster (Sharp power codes, point the
  phone at the TV; says so plainly if the phone has no IR emitter).
- **HDMI / source switching** from the phone (`/api/inputs`), plus
  the full physical-remote key set: number pad, media keys, channel
  up/down, 4 color buttons, MENU / GUIDE / INFO / EXIT, YouTube +
  Netflix quick-launch.
- **Real weather** (Open-Meteo, Cairo, refreshed every 2 h, cached
  offline — never a hardcoded temperature) with a real condition icon.
- **Prayer Times** sidebar item (Aladhan, method 5 Cairo, fetched
  once a day, cached offline) with the next prayer highlighted;
  names follow the launcher language (Arabic / English).
- **Uninstall fix carried from v1.3.7.1:** the confirmation dialog
  now appears (mutable status PendingIntent) and the Settings-page
  fallback starts from the application context.

### Pairing

`POST /api/pair` `{"code":"1234"}` — 4-digit code shown on the TV
pairing screen (Settings > Phone pairing), regenerated on demand.
On success: `{"token":"<random 32-hex>"}` (stored on the TV in
SharedPreferences). Wrong code: `403 {"ok":false,"error":"wrong_code"}`.

### Remote control

`POST /api/key` `{"key":"up"|"down"|"left"|"right"|"ok"|"back"|"home"|"vol_up"|"vol_down"|"mute"}` —
the server dispatches the equivalent D-pad/key action inside the app;
volume keys adjust `AudioManager` `STREAM_MUSIC`. Responds `{"ok":true}`.

Extended keys (v1.3.8) — same `POST /api/key`, same dispatch path
(the phone keys are re-dispatched as synthetic key events inside the
foreground launcher activity, exactly like the physical remote):
`"0"`–`"9"`, `"play_pause"`, `"mute"`, `"channel_up"`, `"channel_down"`,
`"red"`, `"green"`, `"yellow"`, `"blue"`, `"menu"`, `"guide"`, `"info"`,
`"exit"`, `"rewind"`, `"fast_forward"`, `"stop"`. Media keys
(`play_pause`, `rewind`, `fast_forward`, `stop`, and `mute` while
something is playing) are tried against the system's active media
session FIRST (`AudioManager.dispatchMediaKeyEvent`) — that is the
only path that reaches the app actually playing while the launcher
sits in the background; if that dispatch throws, the key falls back
to the normal synthetic-key path. `mute` with nothing playing keeps
its old behaviour (direct volume toggle), so mute on the home screen
still works. Digits reach the PIN screen too: while `KidsPinActivity`
is foreground it registers itself as the remote listener, so phone
number-pad digits type the PIN (arrows move between grid cells, OK
clicks the focused cell, Back cancels). Honest limit: keys other than
the media keys only ever reach the launcher's own screens — a regular
app cannot inject keys into a foreground third-party app.

### Inputs (v1.3.8)

- `GET /api/inputs` → `[{"id":"...","label":"HDMI 1"}, ...]` — TV
  inputs switchable via a passthrough URI, from
  `TvInputManager.getTvInputList()` filtered to passthrough inputs.
  Empty array when the TV exposes no inputs to third-party apps.
- `POST /api/inputs/switch` `{"inputId":"..."}` → `{"ok":true}` or
  `{"ok":false,"error":"..."}` — fires `ACTION_VIEW` with
  `TvContract.buildChannelUriForPassthroughInput(inputId)`.

### Power (v1.3.8, device admin)

- `GET /api/power/admin` → `{"active":true|false}` — whether the SC
  Launcher device admin is active (force-lock policy only).
- `POST /api/power/off` → `{"ok":true}` when the screen was locked
  via `DevicePolicyManager.lockNow()`; `{"ok":false,"error":
  "admin_inactive"}` when the admin was never enabled; any other
  failure carries the exception message. The user enables the admin
  once in TV Settings > Power (system activation screen) and disables
  it from the same place — Android blocks uninstall while an admin is
  active.

### Apps

- `GET /api/apps` → `[{"package":..,"label":..,"order":n,"hidden":bool,"favorite":bool,"locked":bool}]`
- `GET /api/apps/icon?package=<pkg>` (v1.3.8) → the app's launcher
  icon as PNG bytes (`Content-Type: image/png`, icons cached on the
  TV); `404 {"ok":false,"error":"not_found"}` when the package is
  unknown or has no icon. Icons are deliberately NOT in the
  `/api/apps` list payload — that stays light.
- `POST /api/launch` `{"package":..}` — launch the app on the TV. For a
  PIN-locked app the phone sends `{"package":..,"pin":"0000"}`; without a
  PIN (or with a wrong one) the TV answers
  `{"ok":false,"error":"pin_required"}` / `{"ok":false,"error":"wrong_pin"}`
  and prompts for the PIN on the TV screen.
- `POST /api/apps/lock` `{"package":..,"locked":true|false}` — per-app PIN
  lock, same parent PIN as Kids Mode (default `0000`).
- `POST /api/apps/order` `{"order":["pkg1","pkg2",...]}` — reorder home rows.
- `POST /api/apps/hidden` `{"package":..,"hidden":true|false}`
- `POST /api/apps/favorite` `{"package":..,"favorite":true|false}`
- `POST /api/apps/uninstall` `{"package":..}` → runs the TV's
  `PackageInstaller.uninstall()` flow (system confirmation dialog,
  ~20 s Settings fallback if no status callback arrives), responds
  `{"ok":true}` once the flow is started (the system confirm happens
  on the TV screen).

### Defaults

- `GET /api/defaults` → `{"iptv":"pkg"|null,"video":"pkg"|null}`
- `POST /api/defaults` `{"action":"iptv"|"video","package":..}`

### Wallpaper & theme

- `POST /api/wallpaper` `{"level":"neon"|"cinematic"|"black"}` or
  `{"image":"<base64 jpeg>"}` — image max ~2 MB, downscaled to
  1920×1080 before applying, saved to internal storage.
- `POST /api/theme` `{"accent":"#RRGGBB"}` — sets the accent/glow colour.

### Cast (photos & videos from the phone, v1.4.0)

- `POST /api/cast` `{"type":"photo","data":"<base64 jpeg>","name":"..."}` —
  one photo, shown fullscreen in the cast viewer. Base64 max ~3 MB
  (same cap as wallpaper); the TV re-encodes to JPEG 85 at most
  1920×1080 before saving. Answers `{"ok":true,"count":n}` — the
  number of items in the current cast session.
- `POST /api/cast/begin` `{"type":"video","name":"..."}` → starts a
  chunked video upload, answers `{"ok":true,"id":"<uuid>"}`.
- `POST /api/cast/chunk` `{"id":"...","index":n,"data":"<base64>"}` —
  one ~512 KB chunk; chunks must arrive in order (a wrong index
  answers `400 {"ok":false,"error":"bad_index"}` and the phone
  aborts). A video that would pass 256 MB is refused the same way.
- `POST /api/cast/end` `{"id":"..."}` — finishes the upload; the
  video joins the session and the viewer opens on it.
- `POST /api/cast/cancel` `{"id":"..."}` — drops one upload in
  progress (temp file deleted); the session is untouched.
- `POST /api/cast/clear` — ends the session: the viewer exits and
  all cast files are deleted.
- The viewer opens on top of whatever is showing and Back returns to
  it; Left/Right (Up/Down too) walk the session, OK pauses a video.
  The session holds at most 20 items — casting past that drops the
  oldest. Cast files live under internal storage `cast/` and are
  deleted when the viewer is dismissed; stale files are pruned when
  the server starts.

### Personalization

- `GET /api/personalization` →
  `{"glow":"#RRGGBB","iconSize":"small"|"medium"|"large","sectionOrder":["hero","quick","apps","wallpapers"],"clock":"digital"|"analog","background":"neon"|"cinematic"|"black"|"custom","menuTransparency":85,"iconShape":"rounded"|"square"|"circle","fontSize":"small"|"medium"|"large","iconStyle":"neon"|"flat"}`
- `POST /api/personalization` — partial fields as above; applies
  immediately, persists, responds `{"ok":true}`. `iconStyle` is validated
  to `"neon"|"flat"` only (unknown values ignored); the phone companion
  already reads/sends it under the same field name. NOTE (v1.1):
  `sectionOrder` is still stored and returned, but the home screen is a
  single all-apps dock now and ignores it.
- `GET /api/themes` → `[{"id","name","glow","background","iconShape"}, ...]`
  — bundled themes plus the user's own wallpapers sent from the phone.
- `POST /api/themes/apply` `{"themeId":"neon-blue"}` → `{"ok":true}` —
  applies the theme live.
- `GET /api/backup` → the TV's full settings as one JSON document
  (settings, favorites, hidden apps, order, wallpaper choice, PIN, Kids
  allowed apps, locked apps, personalization, themes).
- `POST /api/backup/restore` — the whole backup JSON as the request body;
  restores everything, responds `{"ok":true}`.
- The glow colour here is the same accent as `POST /api/theme` — one
  source of truth (`accent_color` in SharedPreferences); `/api/theme`
  works as an alias for setting it.

### Modes & Kids

- `GET /api/modes` → `{"kids":false,"performance":false}`
- `POST /api/modes` `{"kids":true}` / `{"performance":true|false}` —
  turning Kids Mode OFF requires the PIN:
  `{"kids":false,"pin":"0000"}`; wrong PIN →
  `403 {"ok":false,"error":"wrong_pin"}`. Turning Kids Mode ON needs no PIN.
- `GET /api/kids/apps` → `{"allowed":["pkg",...]}`
- `POST /api/kids/apps` `{"allowed":["pkg1","pkg2",...]}`
- `POST /api/kids/pin` `{"current":"0000","new":"1234"}` →
  `{"ok":true}` or `403 {"ok":false,"error":"wrong_pin"}`.

### Ping & device info

`GET /api/ping` → `{"ok":true,"name":"SC Launcher","version":"1.4.0"}`.

`GET /api/device-info` →
`{"model","androidVersion","ipAddress","storageTotalBytes","storageFreeBytes","ramTotalBytes","ramAvailableBytes","internetConnected"}`
— all real Android data only (`Build.MODEL` / `Build.VERSION.RELEASE`,
live LAN IPv4, `StatFs` bytes, `MemoryInfo` bytes, `ConnectivityManager`
connected state). A value that cannot be read is `null`, never a fake
number.

Unauthenticated (missing/wrong token) calls: `401 {"ok":false,"error":"unauthorized"}`.
Unknown routes: `404 {"ok":false,"error":"not_found"}`.

## Quick Control Center

Sidebar-overlay entry "Quick Control" (v1.1: the home card is gone). Wi-Fi (real status; toggle
attempted via `WifiManager` — on Android 10+ a regular app cannot
toggle Wi-Fi, so if the state does not change the UI says so and opens
system Wi-Fi settings instead of faking it), volume (`AudioManager`
`STREAM_MUSIC`, D-pad slider + mute — works), brightness (current
value read live; changeable only if the user grants WRITE_SETTINGS,
otherwise the real value + shortcuts, never a fake slider), and a
shortcut to system display settings. All D-pad navigable.

## SC Screensaver

Cinematic idle screen: big clock + date over the current wallpaper
(built-in wallpapers rotate every 30 s; a custom phone-sent wallpaper
stays put). ANY remote keypress exits it. Idle timeout configurable in
Settings > Screensaver (1 / 2 / 5 / 10 / 15 minutes + off; default 5).
The idle timer runs only while the launcher is in the foreground, so
it never fights the system's own screensaver.

## SC Theme Store

Settings > Theme Store — LOCAL gallery only: bundled themes (Neon
Blue, Neon Gold, Midnight, Pure Black — each = glow colour +
background + icon shape) plus the user's own wallpaper received from
the phone. No server, no downloads. Applying a theme updates
glow/background/icon shape live and persists.

## Per-app PIN lock

Any app can be locked with the parent PIN (same PIN as Kids Mode,
default `0000`, changeable in Settings > Kids Mode). Lock/Unlock from
the tile context menu (home rows, app grid) and Settings > Manage
Apps; locked apps show a 🔒 badge. Launching a locked app opens the
D-pad PIN entry screen first; a correct PIN launches it.

## Recent row, Favorites fast access, font size, backup

- **Recent row (v1.1: at the TOP of AppsActivity, above the full grid):**
  recently used apps, most recent first, max 8.
  The launch time is recorded on EVERY launch, including launches
  triggered from the phone via `/api/launch`.
- **Favorites fast access:** sidebar-overlay "Favorites" entry focuses
  the dock's first tile.
- **Font size:** Personalization offers small / medium / large;
  applies to launcher UI text, persists, applies live.
- **Backup & restore:** Settings > Backup & restore exports ONE JSON
  file with ALL launcher state (settings, favorites, hidden apps,
  order, wallpaper choice, PIN, Kids allowed apps, locked apps,
  personalization, themes) to the app's external files dir and shows
  the path; import restores everything from that file. The pairing
  token is deliberately NOT included. **The backup file contains the
  parent PIN — keep it private.**

## Architecture (FAST, STABLE, EXTENSIBLE)

- **Layering:** the data/settings layer (`Prefs` — every persisted
  setting, single source of truth; `AppRepository` — installed apps,
  favorites/hidden/order/locked/recent, launch; `Themes`;
  `BackupManager`) is separate from the UI layer (`MainActivity`,
  `AppsActivity`, `SettingsActivity`, `QuickControlActivity`,
  `ScreensaverActivity`, `KidsPinActivity`, `DeviceInfoActivity`) and
  from the transport layer (`LauncherServer`, `LauncherServerService`,
  `ServerHub`, `RemoteBus`). New features add a Prefs field + a UI
  screen + (if phone-visible) a server route — they do not rewrite
  the home screen. `FocusHelper` / `NeonMenu` / `WallpaperView` are
  shared UI helpers.
- **Versioned settings storage:** `Prefs` stores `settings_version`
  (currently **1**). `migrateIfNeeded()` runs on construction: a fresh
  install / pre-versioned v1 store is stamped version 1 with no
  migration; a future update bumps `SETTINGS_VERSION` and adds a
  per-version step (e.g. `if (stored < 2) { /* rename key */ }`)
  before stamping the new version.
- **Compatibility:** minSdk **21** (Android 5.0), targetSdk 34.
  No Google-TV-only features: no Leanback library dependency (the UI
  is plain Views + RecyclerViews, no Leanback fragments), the manifest
  declares `android.software.leanback` as `required="false"`, and both
  `CATEGORY_LEANBACK_LAUNCHER` and `CATEGORY_LAUNCHER` home intents
  are declared. Every API above 21 is runtime-guarded
  (`RECEIVER_NOT_EXPORTED` registration, `activeNetwork` /
  `Settings.System.canWrite` fall back to their pre-Marshmallow
  equivalents, `startForegroundService` / notification channels
  behind SDK checks). All sizes are dp/sp; home content scrolls
  vertically and rows scroll horizontally, so 720p / 1080p / 4K and
  different densities are handled by scaling, not fixed pixels.
- **No crashes on missing apps/permissions:** every touch of another
  app or a permission has a graceful fallback — missing IPTV player →
  toast; unreadable SSID → "Connected (Wi-Fi)" with no name; missing
  wallpaper file → black background; corrupt backup file → toast,
  nothing restored; refused brightness write → toast; refused early
  service start at boot → starts with the home UI; uninstalled /
  hidden focused app → focus fallback (see above). No heavy assets:
  all art is programmatic (`WallpaperView`, `SkylineView`,
  `AnalogClockView`); the Leanback library was removed to keep the
  APK small.
- **Phase scope:** v1 covers Phase 1 (Core Launcher), Phase 2
  (Premium Design) and Phase 3 (Smart Features). **NOT built (Phase
  4): User Profiles and Voice Search** — explicitly out of scope for
  v1. Kids Mode and Screensaver stay in v1 as ordered.

## Build

See `tv/README.md`. CI (`.github/workflows/build-apk.yml` for the TV app,
`.github/workflows/build-phone-apk.yml` for the phone app) builds signed
**release** APKs (v1.4.0 code 15, phone v1.2.5 code 8) with AGP 8.13.0 / Gradle 8.14.3 /
JDK 21 (same proven setup as SC Fast View), signed with the fixed
SC Launcher release key (alias `sclauncher`, stored as GitHub secrets;
backup under `~/workspace/sc-launcher-keystore/`).

## Releases

In-app updates come through the app itself, from GitHub Releases —
never from a side-loaded file. The scheme is fixed; both apps code
against it, so do not change it without changing the apps too.

- **Repo:** https://github.com/simocelo99-prog/sc-launcher
- **Tag format:** `v<versionName>` — e.g. `v1.1.0`, `v1.2.0`. The tag
  points at the commit that built that version.
- **Stable asset names (never change):**
  - `SC-Launcher-TV.apk` — TV launcher
  - `SC-Launcher-Remote.apk` — phone companion / remote
  The file name never carries a version number, so the apps can always
  fetch the same URL for the latest release.
- **Release body — machine-readable lines:** every release body
  contains a line `versionCode: <code>` (the TV app's code, from
  `tv/app/build.gradle`) and a line `remoteVersionCode: <code>`
  (the phone app's code, from `phone/app/build.gradle`), plus human
  release notes. The `versionCode` is what the TV app compares and
  `remoteVersionCode` is what the phone app compares — the tag /
  `versionName` is display-only.
- **How the apps check for updates:** the launcher asks the GitHub
  Releases API for the latest release
  (`GET https://api.github.com/repos/simocelo99-prog/sc-launcher/releases/latest`),
  reads the `versionCode:` line (TV) or the `remoteVersionCode:` line
  (phone) from the release body, and compares it with its own
  installed `versionCode`. If the release code is higher,
  it downloads the matching stable asset and hands it to the system
  installer. Stock Android always asks the user to confirm Install
  once in the system installer, and "Install unknown apps" must be
  granted once — there is no silent install.
- **Release workflow:** `.github/workflows/release.yml` runs on a tag
  push matching `v*` (or manually via `workflow_dispatch` with the tag
  as input; the tag must already exist). It rebuilds BOTH signed
  release APKs from the tagged commit with the same setup and secrets
  as the normal build workflows (JDK 21, `SC_KEYSTORE_B64` /
  `SC_KEYSTORE_PASSWORD` / `SC_KEY_ALIAS` / `SC_KEY_PASSWORD`, same
  signer-fingerprint check), verifies the tag matches the
  `versionName` in `tv/app/build.gradle`, then creates (or updates)
  the GitHub Release for the tag with the two assets under the stable
  names, the delta patch + metadata when the patch step succeeds, and
  a body containing the `versionCode:` and `remoteVersionCode:` lines. Creating a
  release pushes no commit or tag, and the normal build workflows
  trigger on pushes to `main` only, so a release never triggers
  another build in a loop.
- **Releasing a new version:** bump `versionCode` (+1) and
  `versionName` in `tv/app/build.gradle` (and the phone's
  `phone/app/build.gradle` when the companion changes), push to
  `main`, wait for CI to go green, then create and push the tag
  `v<versionName>` pointing at that commit — the release workflow
  does the rest. Current release:
  [v1.4.0](https://github.com/simocelo99-prog/sc-launcher/releases/tag/v1.4.0)
  (TV `versionCode: 15`, phone `remoteVersionCode: 8` — sleep timer,
  prayer countdown + Hijri date, app search, Bluetooth quick-connect,
  storage cleaner, picture mode, quick-switch, adhan alerts, idle
  screen, auto game mode, 3-day forecast, phone-to-TV cast, speed
  test).
