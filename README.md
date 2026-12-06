# ARVAIR

![ARVAIR logo](arvair_logo.svg)

ARVAIR is a fork of [Organic Maps](https://organicmaps.app) that streams a
live, turn-by-turn navigation view to aftermarket WiFi Direct motorcycle
dashboards (the kind of display found on some RIEJU models and similar
hardware) — mirroring the phone's map onto the bike's built-in screen over
WiFi Direct, entirely offline (no cloud service, no account, no data
collection beyond what Organic Maps itself already does for offline maps).

Built out of one rider's own project fixing/extending their RIEJU Aventura
Rally 307's factory dashboard.

## Support

ARVAIR is free and open-source, and will stay that way — donations are never
required to use it. If you find it useful and want to support the time spent
building, testing, and maintaining it:
[Donate via Liberapay](https://liberapay.com/hygy).

## Download

Prebuilt APKs are published on the Releases pages — no build required, just
download and install the `arm64-v8a` APK (the right one for almost every
modern Android phone):

- **GitHub:** [github.com/HyGy/arvair/releases](https://github.com/HyGy/arvair/releases)
  (latest: [`v2026.12.01`](https://github.com/HyGy/arvair/releases/latest))
- **Codeberg (main repository):**
  [codeberg.org/hygy/arvair/releases](https://codeberg.org/hygy/arvair/releases)

Both releases carry the same APK file (same SHA-256).

## Disclaimer

This is a hobby project, not a certified navigation or safety product.
**Don't rely on it for critical navigation or route decisions — plan and set
your route before you ride, and keep your eyes on the road.** Use at your own
risk; provided "as is", with no warranty of any kind (see `LICENSE`).

This project is not affiliated with, endorsed by, or sponsored by RIEJU, any
dashboard hardware manufacturer, or the Organic Maps Project. See
`NOTICE.md` for the full attribution and interoperability disclaimer.

## Status

Personal project, works reliably on the author's own hardware (Motorola Edge
60 Pro phone + RIEJU Aventura Rally 307 dashboard). Not tested on other
phone/dashboard combinations — issues and pull requests welcome.

## Screenshots

<p>
  <img src="screenshots/01-map-menu-button.png" alt="Main map screen, with the menu button highlighted" width="260">
  <img src="screenshots/02-main-menu.png" alt="Main menu, with the ARVAIR entry highlighted" width="260">
  <img src="screenshots/03-connect-screen.png" alt="ARVAIR connect/settings screen" width="260">
</p>

Open the app's main menu (bottom right on the map screen) and tap **ARVAIR –
Connect to motorcycle display** to get to the pairing/connection screen shown
above (sensitive connection details blurred out).

## Features on top of upstream Organic Maps

- WiFi Direct pairing with the dashboard via QR code scan, with automatic
  background rediscovery and reconnection.
- Live map mirroring to the dashboard (hardware or software H.264 encoding,
  auto-selected per device).
- A small on-dashboard HUD (speed, altitude, turn-by-turn arrow/distance)
  shown while the map isn't the active view.
- A 2D/3D perspective toggle for the dashboard's map view, independent of
  whether an actual turn-by-turn route is active (useful when following a
  loaded GPX track visually, e.g. off-road, without a calculated route).
- Foreground-service based streaming that survives screen-off/backgrounding
  and briefly-dropped connections without a full reconnect.
- One-tap "Overview" / "Navigation" zoom presets for the dashboard's map,
  with both zoom levels adjustable in the ARVAIR settings.
- Adjustable text size (100–200%) for the dashboard only — map labels and
  HUD texts — without changing the phone's own map. Applied live, with A−/A+
  buttons on the phone's "connected" screen (no reconnect needed).
- Back on the phone's "connected" screen brings the map back to the phone
  (the dashboard switches to the HUD) instead of leaving the app.
- The upstream Organic Maps version the build is based on is shown on the
  About screen and written to the connection log.
- Built-in update check (once a day, never while streaming, can be switched
  off): reads `update.json` from this repo on Codeberg, falling back to the
  GitHub mirror, verifies the APK's SHA-256 and signing certificate, then
  installs it. Releases are prepared with `tools/make-update-json.sh`.

## This repository's contents

This repo contains only ARVAIR's own additions/modifications on top of
Organic Maps — **not** a full copy of the upstream source tree. See
`NOTICE.md` for why, and the licensing/attribution details.

- `overlay/` — new files that don't exist upstream (the whole streaming
  layer, icons, new resources).
- `modified-files.patch` — a unified diff of every upstream file this
  project touches.

**Upstream base:** Organic Maps release `2026.11.11-39-android`
(commit `5c0c5ec0a706b9bea17b4d5b0b40e7b60f916a13`). The same value is kept in
`overlay/android/arvair-upstream-base.txt`.
- `LICENSE`, `NOTICE.md` — licensing and attribution.

## Building it yourself

```bash
# 1. Clone upstream Organic Maps at the release this fork is based on:
git clone --branch 2026.11.11-39-android --recurse-submodules --shallow-submodules \
    https://github.com/organicmaps/organicmaps.git
cd organicmaps
# (no ./configure.sh any more - Boost now comes in as the boost_headers submodule)

# 2. Apply this repo's overlay on top:
git apply /path/to/arvair/modified-files.patch
cp -r /path/to/arvair/overlay/* .

# 3. Build (Android, f-droid flavor, arm64 only - add -PsplitApk instead of
#    -Parm64 for per-ABI APKs of all architectures):
cd android
./gradlew assembleFdroidRelease -Parm64
```

You'll need your own release-signing keystore for a release build (see
Android's own documentation on `signingConfigs` / `secure.properties` in
`android/app/build.gradle`) — this repo does not include or require any
specific signing key.

## Why a separate `app.arvair` application ID?

So this app can be installed side-by-side with the real, official Organic
Maps app, and to keep this project clearly, unambiguously separate from the
Organic Maps Project's own official builds and Play Store listing — see the
comment next to `appId` in `android/build.gradle` for the exact reasoning.

## License

Apache License 2.0 — see `LICENSE` and `NOTICE.md`.
