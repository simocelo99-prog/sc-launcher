# SC Launcher – Premium Edition — TV app build

Native Kotlin, package `com.sc.launcher`, version 1.3.7.1 (code 13),
minSdk 21 (Android 5.0) — runs on Google TV (Leanback) and on
non-Leanback TV boxes, 720p / 1080p / 4K. Completely free, SC branding.

## Local build

Requires Android SDK 34 + JDK 17+:

```bash
cd tv
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Install on the Sharp 4T 65" Google TV

Sideload the APK (e.g. via "Send files to TV" or `adb install`), then
choose SC Launcher when the system asks for the home app, or set it in
system Settings > Apps > Default apps > Home app. Settings inside the
launcher has a "Switch launcher" action to go back at any time.

## Layout

- `app/src/main/java/com/sc/launcher/`
  - `MainActivity.kt` — home screen v1.3 (full-screen wallpaper, top
    bar with compact Setting pill + clock/weather, ONE wide bottom dock
    of small tiles showing ALL visible apps on a translucent strip,
    opaque sidebar overlay, no hero banner), move mode, context menu,
    Kids Mode UI, phone-remote dispatch, **remote navigation model
    (Up/Down = top bar ↔ dock, Left/Right = dock tiles, Left from the
    first tile = sidebar overlay, Back closes it) + exact focus
    save/restore on return from an app**
  - `AppsActivity.kt` — full app grid with the Recent row on top
    (+ focus save/restore)
  - `SettingsActivity.kt` — wallpaper, personalization, Theme Store,
    Quick Control, screensaver, manage apps, defaults, pairing, city,
    Kids Mode, Performance Mode, backup & restore, Device Info, About,
    switch launcher, **App updates (v1.2: in-app self-update — manual
    check + automatic-check toggle)**
  - `UpdateChecker.kt` (v1.2) — GitHub releases/latest check
    (HttpURLConnection + org.json, no new dependencies), versionCode /
    semver newer-version rule, APK download with progress
  - `UpdateDialog.kt` (v1.2) — Neon update prompt (version + release
    notes + honest no-silent-install limit), visible download progress,
    FileProvider install, one-time "Install unknown apps" flow
  - `QuickControlActivity.kt` — Wi-Fi / volume / brightness / screen
    settings (real controls only; the rest is status + system shortcuts)
  - `ScreensaverActivity.kt` — big clock + date over the wallpaper,
    exits on any key
  - `Themes.kt` — bundled themes (Neon Blue / Neon Gold / Midnight /
    Pure Black) + apply logic
  - `BackupManager.kt` — one-JSON export/import of all launcher state
  - `BootReceiver.kt` — starts the phone-control service on
    `BOOT_COMPLETED` (best effort; home UI starts it too)
  - `DeviceInfoActivity.kt` — live storage / RAM / internet / Android /
    device values (real Android APIs only)
  - `KidsPinActivity.kt` — D-pad numeric PIN entry (Kids Mode exit /
    change + per-app unlock)
  - `LauncherServer.kt` — embedded HTTP server (port 4567) + UDP
    discovery (port 4568); implements the protocol in the repo README
  - `LauncherServerService.kt` — foreground service keeping the server alive
  - `ServerHub.kt` — single shared server instance
  - `AppRepository.kt` — installed apps, favorites/hidden/order/locked/
    recent, launch, uninstall, defaults
  - `Prefs.kt` — all persisted settings (single source of truth) +
    versioned storage (`settings_version`, currently 1, with
    `migrateIfNeeded()`)
  - `WallpaperView.kt`, `SkylineView.kt`, `AnalogClockView.kt` —
    programmatic art (no image assets)
  - `FocusHelper.kt` — Neon focus frame (+ Performance Mode flat mode,
    icon shape)
  - `NeonMenu.kt` — D-pad-navigable context menu
  - `RemoteBus.kt` — phone key dispatch + volume handling
- `app/src/main/res/` — layouts, drawables (vector SC logo with gold
  accent), colors (black × blue Neon × gold), strings, themes.
