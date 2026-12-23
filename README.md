# PocketFinder

Find your own Android phone when it is misplaced. The phone stays **dormant** — no background
service, no polling, no timers, no location listeners — until you press **Find my phone** in the
dashboard. Only then does a signed, high-priority FCM data message wake the app, which runs one
bounded location session (≤ 45 s hard cap, normally ≤ 30 s), reports a signed result, and goes
back to sleep.

> **Android app name:** the phone app is branded **Compass** (launcher label, icon, notification
> and in-app screen). Its application id stays `dev.pocketfinder` so it installs as an in-place
> update over earlier builds. The backend and web dashboard keep the PocketFinder name.
>
> **Owner mobile app:** `android/owner` is a separate Android app, **PocketFinder Owner**
> (`dev.pocketfinder.owner`, label `PocketFinder`). It is a map-first owner dashboard for
> Android with a light map and dark overlay UI that signs in to the same owner API (sign in /
> create account, device list, find phone, location result, manual add device with claim code,
> remove device, settings and sign out). Its map is a platform WebView running the Google Maps
> JavaScript API with the same key as the web dashboard and a bundled light style, so it needs
> Android System WebView and internet access (not Google Play services). It does not replace or
> modify the Compass agent.

```
React dashboard ──HTTPS/JWT──► Node/Express + PostgreSQL ◄──HTTPS/ECDSA── Android agent
(Google Maps)                 Firebase Admin SDK (FCM)   ──signed FCM data──► (AndroidKeyStore key)
```

## Repository layout

```
android/                 Kotlin apps (minSdk 26, target/compile 36), Gradle 8.13 / AGP 8.13.2
  app/src/main/java/dev/pocketfinder/   Compass agent source (no AndroidX UI, no OkHttp, no coroutines)
  app/src/main/java/dev/pocketfinder/CompassView.kt  magnetic compass dial (motion sensors, UI only)
  owner/src/main/java/dev/pocketfinder/owner/  PocketFinder Owner dashboard app (platform Views + Maps JS WebView)
  gradlew.ps1              release build using bootstrapped toolchain (or ANDROID_HOME); -Module app|owner
backend/                 Node.js ESM backend
  src/                     Express app, config, crypto, routes, middleware, FCM wrapper
  migrations/001_init.sql  PostgreSQL schema
  scripts/                 keygen.js, migrate.js, create-user.js
  test/api.test.js         19 integration tests (real Express + real embedded PostgreSQL)
  bench/micro.js           loopback micro-benchmark
  .env.example             all configuration variables
dashboard/               React + Vite dashboard (Google Maps JS API, optional)
scripts/                 bootstrap-toolchain.ps1, measure-apk.ps1, run-backend-tests.ps1, benchmark-device.ps1
docs/                    architecture, platform analysis, security, setup, build, reports
  evidence/              raw command outputs behind the reports
```

## Documentation index

| Document | Contents |
| --- | --- |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Trust model, canonical signing strings, lifecycle, API contract, DB summary, config knobs, error codes |
| [`docs/ANDROID-LIMITATIONS.md`](docs/ANDROID-LIMITATIONS.md) | Pre-implementation analysis: FCM semantics, why a push does not grant location, API 26–36 rules, chosen execution path, permissions, OEM behaviour, non-goals |
| [`docs/SECURITY.md`](docs/SECURITY.md) | Threat model, crypto design, key management, claim-code risk, rate limits, retention, recommendations and residual risks |
| [`docs/FIREBASE-SETUP.md`](docs/FIREBASE-SETUP.md) | Firebase project, `google-services.json`, service account, Cloud Messaging API, Maps key, end-to-end verification and troubleshooting |
| [`docs/BUILD.md`](docs/BUILD.md) | Build and run the backend, Android app (toolchain, signing, config) and dashboard |
| [`docs/APK-SIZE-REPORT.md`](docs/APK-SIZE-REPORT.md) | **Measured** release APK size, entry breakdown, DEX contents, manifest notes, honest interpretation |
| [`docs/BACKEND-TEST-REPORT.md`](docs/BACKEND-TEST-REPORT.md) | **Measured** test results (19/19) and loopback micro-benchmark, plus what was not tested |
| [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md) | API 26–36 and OEM compatibility matrix (**expected, device testing required**), plus a per-device test procedure |
| [`docs/BENCHMARKING.md`](docs/BENCHMARKING.md) | What is measured vs not measured; on-device battery, wakeup, latency and memory procedure using `adb` + `scripts/benchmark-device.ps1` |

## Quick start

```powershell
# 1. Backend
cd backend
npm install
Copy-Item .env.example .env        # set DATABASE_URL, JWT_SECRET, command key, Firebase service account
npm run keygen                     # writes keys/command-signing-key.pem; prints PF_COMMAND_PUBKEY_B64
npm run migrate
npm start                          # http://localhost:8080  (put behind HTTPS for a real phone)

# 2. Dashboard (dev)
cd ..\dashboard
npm install
Copy-Item .env.example .env        # optional VITE_GOOGLE_MAPS_API_KEY
npm run dev                        # http://localhost:5173 (proxies /api to :8080)
# For production: npm run build, then set DASHBOARD_DIST=../dashboard/dist in backend/.env

# 3. Android APK
#    Put PF_BACKEND_URL + PF_COMMAND_PUBKEY_B64 in %USERPROFILE%\.gradle\gradle.properties,
#    replace android/app/google-services.json (see docs/FIREBASE-SETUP.md), then:
pwsh -File ..\scripts\bootstrap-toolchain.ps1   # first time only: JDK 21 + Android SDK 36 + Gradle 8.13
pwsh -File ..\android\gradlew.ps1
adb install -r ..\android\app\build\outputs\apk\release\app-release.apk

# 4. Owner app (optional; uses the same backend URL and release signing config)
pwsh -File ..\android\gradlew.ps1 -Module owner
adb install -r ..\android\owner\build\outputs\apk\release\owner-release.apk
```

Full details, including release signing and HTTPS reverse proxy: [`docs/BUILD.md`](docs/BUILD.md).

## How it works (short version)

1. **First launch** — opening the app immediately generates a non-exportable EC P-256 key in
   Android Keystore and registers with the backend (`POST /api/devices/register`, proof-of-possession
   signed `PFENROLL1`), before any permission prompt. On a default single-owner backend
   (`AUTO_CLAIM_SINGLE_OWNER=true`, binding the first owner account unless `OWNER_EMAIL` is set) the
   device is linked to the owner automatically with no code step.
2. **Link fallback** — if auto-link is disabled, registration returns an 8-character claim code
   (hash stored server-side, 15-min TTL) and the owner signs in to the dashboard and enters it
   (`POST /api/devices/claim`). The app also asks for location permission (precise, then "Allow all
   the time" for screen-off lookups; notifications optional); registration does not wait for it.
3. **Find** — the dashboard calls `POST /api/devices/:id/find`. The backend rate-limits, signs a
   `FIND_DEVICE` command (`PFCMD1`, ECDSA P-256) and sends a high-priority, data-only FCM message
   with 60 s TTL and no `notification` block.
4. **Wake** — `FcmService` verifies version, device id, command, timestamps, signature (against
   the public key pinned at build time) and the replay cache. Invalid or expired commands cause no
   location work.
5. **Acquire** — permissions, location-enabled and background-location checks run first; failures
   are reported as signed error codes without waiting. Otherwise `LocationSessionService`
   (`foregroundServiceType="location"`) starts, shows a silent low-importance notification,
   acquires via Fused Location Provider (with `LocationManager` fallback and a bounded partial wake
   lock), keeps acquiring until a fresh fix ≤ 10 m arrives or the 30 s timeout ends (no coarse
   early-exit tiers), returns the most accurate fresh fix (or flags a cached one with its
   real timestamp, and stops itself. If Android blocks the FGS start, one short in-process attempt
   is made and `FGS_BLOCKED` is reported if that fails too.
6. **Report** — the result is uploaded as a signed `PFREQ1` request. The backend stores it, marks
   the request complete (idempotent on retries), keeps only the newest `LOCATION_HISTORY_LIMIT`
   locations per device, and the dashboard shows the location with accuracy, age, and whether it
   is fresh or cached. The dashboard polls only while its lookup is pending.

## Status: what is verified vs. not

**Verified in this repository (measured):**

- Release APK builds successfully (Gradle 8.13, AGP 8.13.2, Kotlin 2.2.21, R8 + resource shrink)
  and measures **388,579 bytes (379.5 KiB)**; download estimate **274,682 bytes**; a single
  `classes.dex`; no native libraries ([`APK-SIZE-REPORT.md`](docs/APK-SIZE-REPORT.md)). The
  packaged `dist/Compass-1.0.8.apk` (versionCode 9, SHA-256
  `3ca8a1b5f9dcf7c230c276c98cf2765c025c06b401e74ad0b956da784b5950cb`) is labelled **Compass**,
  built with the real Firebase config for project `pocket-tracker-519ab` (package
  `dev.pocketfinder`) and `PF_BACKEND_URL=https://pocket-tracker-yk2f.onrender.com`.
- The app's entire UI is a responsive magnetic compass dial (`CompassView`, using the
  rotation-vector sensor, or accelerometer + magnetometer as fallback) centred on the screen at
  72% of the shorter screen side, so it leaves clear space around it. The only control is a
  settings button in the top-right corner, which opens Android's app settings page (App info) for
  permission and battery configuration. Registration, auto-link and the one-time first-run
  location prompt still run automatically on open; there are no status cards, claim-code card or
  action buttons. Sensors are registered only between `onResume` and `onPause`; the compass never
  requests location and is not involved in lookups. For smoothness it samples the orientation
  sensors at the game rate (~50 Hz), uses time-based smoothing independent of sensor rate, reuses
  preallocated drawing paths/rects and caches the formatted heading (rebuilt only when the whole
  degree changes), and launches with a dark `AppTheme` window so there is no white flash.
- Backend: **19/19 tests pass** against a real PostgreSQL 19 instance (embedded dev dependency) and
  real HTTP; covers auth, enrollment, auto-claim, manual claim, ownership isolation, ECDSA device
  auth, replay rejection, signed high-priority data-only FCM payloads, rate limiting, expiry/grace,
  idempotent uploads, strict validation, retention, invalid-token handling, key rotation and
  owner-scoped device removal with cascading history/access cleanup
  ([`BACKEND-TEST-REPORT.md`](docs/BACKEND-TEST-REPORT.md)).
- Backend loopback micro-benchmark (single laptop, fake FCM): signed device request mean 3.40 ms,
  owner JWT request mean 1.43 ms, upload mean 6.44 ms, full find+upload cycle mean 11.58 ms
  ([`BACKEND-TEST-REPORT.md`](docs/BACKEND-TEST-REPORT.md) §4).
- Dashboard production build succeeds (JS 237.00 kB / gzip 74.45 kB).
- Owner app release APK builds successfully and measures **71,978 bytes (70.3 KiB)**; download
  estimate **66,346 bytes (64.8 KiB)**; one `classes.dex`, one HTML asset, no native libraries;
  release-signed with the same certificate (`418554bd…`) and v2 signature verified. The packaged
  `dist/PocketFinder-Owner-1.0.5.apk` (package `dev.pocketfinder.owner`, label `PocketFinder`,
  versionCode 6, versionName 1.0.5, SHA-256
  `d7215ac91d7ed61566bac7df7b22d47f4b9af5bb727d6bf35766f692002833fd`) embeds
  `https://pocket-tracker-yk2f.onrender.com` as its backend URL. Measurement transcript:
  [`docs/evidence/owner-apk-measurement.txt`](docs/evidence/owner-apk-measurement.txt). The owner
  app is implemented with platform Views only (no Compose, no AndroidX UI, no OkHttp/coroutines
  — plain `HttpURLConnection` + `JSONObject`) and a platform WebView map page
  (`assets/owner_map.html`) that loads the Google Maps JavaScript API with the supplied web key
  and the bundled light JSON map style (`res/raw/map_style.json`, showing nearby POI/shop labels
  and icons); the Google Maps SDK for Android
  and Play Services dependencies were removed. The web-dashboard behaviours are mirrored in the
  app (auth tabs, device picker, find + poll only while pending with transient retries,
  fresh/cached accuracy-first result display, manual claim code sheet, settings with backend
  health check and sign out), plus device removal: the trash control on a row in the device picker
  opens a confirmation sheet, calls `DELETE /api/devices/:id` (owner JWT, ownership-scoped,
  cascading to requests, locations and nonces), stops polling and clears the marker if the removed
  device was selected, and refreshes the list. No FinderHub screenshots were provided, so the UI
  follows general finder-app conventions (with dark overlay chrome) rather than a pixel copy.

**NOT verified here — requires your hardware/accounts:**

- No physical Android device or emulator was available: **no on-device testing** of Keystore key
  generation, runtime interop with the backend, FCM delivery while asleep, location acquisition
  time, battery drain, memory, OEM battery behaviour, or the PocketFinder Owner app's screens,
  Android WebView map rendering, auth/session flow, claim-code flow, find/poll flow and
  remove-device flow. A desktop headless-Chrome smoke test of the packaged `owner_map.html` with
  the supplied key and final light style rendered tiles, nearby POI/shop labels and icons, road
  names, the pin and the accuracy circle; that is not a substitute for on-device WebView
  verification. Compatibility and device-benchmark documents
  state expectations and provide reproducible procedures
  ([`COMPATIBILITY.md`](docs/COMPATIBILITY.md), [`BENCHMARKING.md`](docs/BENCHMARKING.md)).
- Real Firebase Cloud Messaging has not been exercised end-to-end on a device (no phone or
  emulator was available). The packaged APK embeds the real Firebase config and backend URL, but
  whether FCM delivers while the phone is asleep can only be confirmed on hardware
  ([`FIREBASE-SETUP.md`](docs/FIREBASE-SETUP.md)). It is signed with a release key generated for
  this project (`keystore/pocketfinder-release.jks` + `android/keystore.properties`, both gitignored).
- Real HTTPS/TLS termination and production load were not tested.

## Honest limitations

- **The 5–10 KB APK target is impossible** with FCM + Google Play Services location. The measured
  release APK here is **388,579 bytes** — far smaller than a typical Firebase app because only two
  libraries are used, no AndroidX UI/Material/Compose/OkHttp/coroutines/native code is included,
  and R8 + resource shrinking are on — but still dozens of times above 10 KB. Treat the measured
  379 KB as the result, not a promise for every configuration.
- **FCM does not grant location access.** If the user denies background location, turns off
  location, force-stops the app, or an OEM battery manager blocks the push, the lookup fails
  honestly (`BACKGROUND_PERMISSION_DENIED`, `LOCATION_DISABLED`, `expired`, `FGS_BLOCKED`, …). The
  app never presents a stale coordinate as a live one and never asks for battery-optimization
  exemptions on its own.
- **No Google Play services → no push.** Devices without GMS (recent Huawei/Honor, AOSP) cannot use
  FCM; there is no alternate push transport by design.
- **Owner app map needs Android System WebView, internet and a valid Maps JavaScript API key.**
  The owner app moved from the Google Maps SDK for Android to a platform WebView loading the
  Google Maps JavaScript API, so it no longer depends on Google Play services for its map (the
  device still needs an up-to-date Android System WebView and OpenGL ES 2.0). The Google Cloud
  project must have **Maps JavaScript API** enabled for the key and billing in good standing;
  keys restricted to Maps SDK for Android or blocked by HTTP-referrer rules may not authorize the
  WebView. With the supplied project key, a desktop headless-Chrome test of the packaged map page
  rendered tiles and overlays; the Android WebView path itself has not been tested on hardware.
  Coordinates, accuracy, age and **Open in Maps** remain available in the panel even if tiles
  cannot load. The owner app is now much smaller than Compass (69.7 KB) because it bundles no
  Play Services/Maps SDK libraries.
- **Device removal is server-side only and permanent.** Removing a device in the Owner app deletes
  its server row together with its requests, stored locations and nonces; it does not wipe or
  disable the Compass install on the phone. With the default single-owner auto-claim, a phone whose
  Compass app opens again can re-register as a fresh device and link automatically. Removal in the
  Owner app has not been exercised on a device; the backend endpoint is covered by integration
  tests.
- The merged manifest contains Firebase/Play-Services library components (including a datatransport
  `JobInfoSchedulerService`); PocketFinder's own code never schedules jobs and there is no
  `RECEIVE_BOOT_COMPLETED` permission.
- Security hardening suggestions that are deliberately left to deployment (certificate pinning,
  CSP at reverse proxy, persistent rate limits across multiple backend instances) are listed in
  [`SECURITY.md`](SECURITY.md) §7.

## Tests and measurements

```powershell
pwsh -File scripts/run-backend-tests.ps1          # 19/19, real embedded PostgreSQL (or: cd backend; npm test)
cd backend; npm run bench                         # loopback micro-benchmark
pwsh -File scripts/measure-apk.ps1                # APK size breakdown (needs a built APK)
pwsh -File scripts/benchmark-device.ps1           # on-device battery / service-lifetime procedure (needs a phone)
```
