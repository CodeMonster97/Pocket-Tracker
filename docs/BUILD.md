# PocketFinder — Build & Run Guide

Parts, in dependency order:

1. **Backend** (Node.js + PostgreSQL + Firebase Admin) — issues JWTs, signs FCM commands, stores locations.
2. **Android agent** (Kotlin, minSdk 26 / target 36) — the **Compass** phone app; built with Gradle; must be built *after* the backend key exists.
3. **Dashboard** (React + Vite + Google Maps) — static site served by the backend or separately.
4. **PocketFinder Owner app** (Kotlin, `android/owner`, minSdk 26 / target 36) — optional native Android owner dashboard using the same API; built from the same Gradle project.

Commands below are shown for Windows PowerShell (`pwsh`); Linux/macOS equivalents are the same
except where noted.

---

## 0. Quick path (Windows, no toolchain installed)

```powershell
# 1. Backend deps and keys
cd backend
npm install
Copy-Item .env.example .env            # then edit .env (see §1)
npm run keygen                         # writes keys/command-signing-key.pem, prints PF_COMMAND_PUBKEY_B64 + a JWT_SECRET
npm run migrate
npm start                              # http://localhost:8080

# 2. Toolchain (JDK 21 + Android SDK 36 + Gradle 8.13) into %LOCALAPPDATA%\Temp\opencode\toolchain
cd ..
pwsh -File scripts/bootstrap-toolchain.ps1

# 3. Configure Android build (values can live in ~/.gradle/gradle.properties instead of the repo)
#    android/gradle.properties or %USERPROFILE%\.gradle\gradle.properties:
#      PF_BACKEND_URL=https://your-backend.example.com
#      PF_COMMAND_PUBKEY_B64=<public key printed by keygen>
#    and replace android/app/google-services.json with your Firebase file (docs/FIREBASE-SETUP.md)

# 4. Build release APK (runs `gradle wrapper` then `gradle :app:assembleRelease` with the bootstrapped toolchain)
pwsh -File android/gradlew.ps1
# -> android/app/build/outputs/apk/release/app-release.apk
# Optional owner dashboard app (same backend URL + signing config):
pwsh -File android/gradlew.ps1 -Module owner
# -> android/owner/build/outputs/apk/release/owner-release.apk

# 5. Dashboard
cd dashboard
npm install
"VITE_GOOGLE_MAPS_API_KEY=..." | Set-Content .env   # optional
npm run build                          # -> dashboard/dist, served by backend if DASHBOARD_DIST=../dashboard/dist
```

---

## 1. Backend

**Requirements:** Node.js ≥ 20 (verified with v24.11.1), PostgreSQL ≥ 13 (verified against
PostgreSQL 19.0). No Docker required.

```powershell
cd backend
npm install
Copy-Item .env.example .env
```

Edit `.env` (full commented template in `backend/.env.example`):

| Variable | Required | Meaning |
| --- | --- | --- |
| `DATABASE_URL` | yes | `postgres://user:pass@host:5432/db` |
| `JWT_SECRET` | yes | ≥ 24 chars; `keygen` prints a random one; `node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))"` |
| `COMMAND_KEY_FILE` | one of | Path to PKCS#8 PEM command-signing key (default `./keys/command-signing-key.pem`) |
| `COMMAND_SIGNING_KEY` | one of | Inline PEM with literal `\n` newlines (alternative to the file) |
| `COMMAND_SIGNING_KEY_B64` | one of | Base64 of the whole PEM file — most paste-safe for Render (printed by `npm run render-env`) |
| `FCM_SERVICE_ACCOUNT_FILE` | for real pushes | Path to Firebase service account JSON (default `./keys/firebase-service-account.json`). Without it the server runs, `/healthz` says `fcm: not_configured`, finds return `PUSH_FAILED`. |
| `FCM_SERVICE_ACCOUNT_JSON` | alternative | Inline service account JSON |
| `PORT` | no | Default `8080` |
| `TRUST_PROXY` | behind proxy | `true` when Caddy/Nginx terminates TLS in front of Express (also makes rate limiting use `X-Forwarded-For`) |
| `JWT_TTL_SECONDS` | no | Default `43200` (12 h), range 300–604800 |
| `REGISTRATION_SECRET` | recommended | If set, `POST /api/auth/register` requires it. If empty, only the **first** account can register. |
| `AUTO_CLAIM_SINGLE_OWNER` / `OWNER_EMAIL` | no | Personal mode, **default `true`**: newly registered devices are bound to the owner account automatically (the first account created, or `OWNER_EMAIL` if set). Set `false` for the manual 8-character claim code. Read the risk note in `SECURITY.md` §4. |
| `REQUEST_TTL_SECONDS` | no | Command/request validity, default `60` (15–300) |
| `REQUEST_GRACE_SECONDS` | no | Extra upload window after expiry, default `120` |
| `LOCATION_HISTORY_LIMIT` | no | Rows kept per device, default `10` |
| `FIND_RATE_LIMIT_PER_MINUTE` | no | Per-device lookup limit, default `6` |
| `RATE_LIMITS_ENABLED` | no | Default `true`; set `false` only for tests |
| `DASHBOARD_DIST` | no | Path to built dashboard, e.g. `../dashboard/dist`; Express then serves it with SPA fallback |
| `CORS_ORIGIN` | dev only | e.g. `http://localhost:5173` if the dashboard is served from a different origin |

### Generate the signing key

```powershell
npm run keygen            # add --force to rotate an existing key
```

Writes `backend/keys/command-signing-key.pem` (gitignored) and prints:

```
PF_COMMAND_PUBKEY_B64=<SPKI DER base64 public key>
JWT_SECRET=<random secret>
```

Put `PF_COMMAND_PUBKEY_B64` into `android/gradle.properties` (or `~/.gradle/gradle.properties`) and
rebuild the APK. Rotating the key invalidates every installed APK until it is rebuilt with the new
public key.

### Database

Create an empty database, then:

```powershell
npm run migrate
```

`scripts/migrate.js` creates `schema_migrations`, then applies every unapplied
`migrations/*.sql` file in its own transaction. It is safe to re-run. The schema is
`migrations/001_init.sql` (tables `users`, `devices`, `location_requests`, `device_locations`,
`device_nonces`).

### Run

```powershell
npm start            # node src/server.js
npm run dev          # node --watch src/server.js
```

- `GET /healthz` → `{"ok":true,"fcm":"configured"|"not_configured"}`.
- Put the backend behind HTTPS (Caddy, Nginx, a cloud load balancer, …). The Android app refuses
  plain `http://` URLs. Set `TRUST_PROXY=true` and make sure the proxy sets `X-Forwarded-For`.
- Example Caddyfile:

  ```
  pocketfinder.example.com {
      reverse_proxy 127.0.0.1:8080
  }
  ```

### First owner account

Either use the dashboard's **Create owner account** tab while zero users exist (or with
`REGISTRATION_SECRET`), or create it from the CLI:

```powershell
npm run create-user -- owner@example.com "a long unique passphrase"
```

(`create-user` creates the account or updates its password if the email already exists.)

### Deploying to Render (or any host without local files)

Key files (`backend/keys/*`, `backend/.env`) are gitignored, so they do not exist on Render.
The server reads the same secrets from environment variables instead:

| Render variable | Value |
| --- | --- |
| `COMMAND_SIGNING_KEY_B64` | Base64 of `backend/keys/command-signing-key.pem` (printed by `npm run render-env`; must be the key whose public half is baked into the APK). `COMMAND_SIGNING_KEY` with literal `\n` escapes also works, but breaks easily when pasted by hand. |
| `FCM_SERVICE_ACCOUNT_JSON` | The Firebase service account JSON on one line |
| `JWT_SECRET` | Same value as local `backend/.env` (or a new random 48+ char string) |
| `DATABASE_URL` | PostgreSQL URL reachable from Render (e.g. Supabase **Session pooler** URL with `?sslmode=require&uselibpqcompat=true`) |
| `TRUST_PROXY` | `true` — Render terminates TLS and sets `X-Forwarded-For`; without it express-rate-limit logs `ERR_ERL_UNEXPECTED_X_FORWARDED_FOR` and keys on the proxy IP |
| `COMMAND_SIGNING_KEY`, `COMMAND_KEY_FILE`, `FCM_SERVICE_ACCOUNT_FILE` | Remove these; they are either stale file paths or the fragile one-line PEM form |

`npm run render-env` in `backend/` prints the first two values, formatted for copy-paste
(output contains private keys — do not paste it into chat or commits). Render injects `PORT`
itself; leave it unset.

Then create the schema once against the Render database from your machine, using the database's
**External Database URL** (append `?sslmode=require` if it is not already present):

```powershell
cd backend
$env:DATABASE_URL = "postgresql://...external.../dbname?sslmode=require"
npm run migrate
```

Set the service's Root Directory to `backend` (Build: `npm install`, Start: `npm start`). After the
first successful deploy, open `https://<service>.onrender.com/healthz` — it should report
`ok: true` and `fcm: configured`. That URL is the backend URL to put into
`android/gradle.properties` as `PF_BACKEND_URL` (the app requires HTTPS).

**Using Supabase PostgreSQL from Render.** Supabase's direct host (`db.<ref>.supabase.co`) is
IPv6-only and is unreachable from Render, and Supabase requires TLS. Use the Supabase **Session
pooler** connection string instead (host `aws-0-<region>.pooler.supabase.com`, port `5432`, user
`postgres.<project-ref>`) and make sure the URL ends with
`?sslmode=require&uselibpqcompat=true` (the flag is needed because `pg` 8.x otherwise treats
`sslmode=require` as certificate-verifying `verify-full`, which rejects Supabase's pooler CA).
Use the same URL for `DATABASE_URL` on Render and for running `npm run migrate` locally.

### Tests and benchmark

```powershell
npm test                                    # 19 tests against a throwaway embedded PostgreSQL
npm run bench                               # loopback micro-benchmark (prints to stdout)
# From repo root, if piping `npm test` hangs in PowerShell:
pwsh -File scripts/run-backend-tests.ps1 -Reporter tap
```

The test/benchmark use the devDependencies `embedded-postgres` (downloads real PostgreSQL
binaries on first run); the production server (`npm start`) does **not** use it.

---

## 2. Android agent

**Requirements:**

- JDK 17 or 21. The bootstrapped toolchain provides JDK 21 at
  `%LOCALAPPDATA%\Temp\opencode\toolchain\jdk`. A newer system Java (e.g. Java 25) may not be
  compatible with Gradle 8.13 / AGP 8.13.2 — point `JAVA_HOME` at JDK 17/21.
- Android SDK with `platforms;android-36`, `build-tools;36.0.0`, `platform-tools` and
  `cmdline-tools`. `scripts/bootstrap-toolchain.ps1` downloads all of these plus Gradle 8.13 into
  `%LOCALAPPDATA%\Temp\opencode\toolchain` (`jdk`, `sdk`, `gradle-8.13`). Android Studio's SDK
  Manager works too: set `ANDROID_HOME` and `JAVA_HOME`.
- Internet access on first build (Gradle resolves AGP 8.13.2, Kotlin 2.2.21, google-services
  4.4.4, `firebase-messaging:24.1.2`, `play-services-location:21.4.0`).

### Configuration (`gradle.properties`)

`android/gradle.properties` holds non-secret defaults; put your values in
`%USERPROFILE%\.gradle\gradle.properties` (or pass `-P`) so they are not committed:

```properties
PF_BACKEND_URL=https://pocketfinder.example.com
PF_COMMAND_PUBKEY_B64=<public key from npm run keygen>
# Optional tunables (defaults shown):
# PF_ACQUIRE_TIMEOUT_MS=30000      # bounded to 5000..45000
# PF_TARGET_ACCURACY_M=10          # bounded to 3..200
# PF_MAX_FIX_AGE_MS=600000         # bounded to 30000..3600000 (10 min fallback cache)
```

These become `BuildConfig` fields. There are no secrets in the APK: the command public key is
public, and the backend URL is just a URL. `PF_BACKEND_URL` must be `https://`.

### Firebase config file

`android/app/google-services.json` is the real config for the `pocket-tracker-519ab` project in
this working copy. For your own Firebase project, replace it with your file (package
`dev.pocketfinder`) before expecting pushes to work — see `FIREBASE-SETUP.md`.

### Release signing

Without a release keystore the release build is signed with the debug key (installable for
testing; **not** distributable). To sign properly, create `android/keystore.properties` (gitignored
by convention — keep it out of version control):

```properties
storeFile=../keystore/pocketfinder-release.jks
storePassword=...
keyAlias=pocketfinder
keyPassword=...
```

```powershell
keytool -genkeypair -v -keystore keystore\pocketfinder-release.jks -alias pocketfinder `
  -keyalg RSA -keysize 4096 -validity 10000
```

When `keystore.properties` exists, `assembleRelease` uses it. Keep the keystore backed up: you
need the same key to ship updates.

### Build

```powershell
# Wrapper script: uses bootstrapped toolchain when present, otherwise ANDROID_HOME/JAVA_HOME + gradle on PATH
pwsh -File android\gradlew.ps1

# Or directly (with JAVA_HOME and ANDROID_HOME set):
cd android
.\gradlew.bat assembleRelease
```

Output: `android\app\build\outputs\apk\release\app-release.apk`.

Install on a USB-connected phone (USB debugging enabled):

```powershell
adb install -r android\app\build\outputs\apk\release\app-release.apk
```

`android/gradlew.ps1` runs `gradle wrapper --gradle-version 8.13` and then
`gradle :app:assembleRelease` (or `:owner:assembleRelease` with `-Module owner`) using
`%LOCALAPPDATA%\Temp\opencode\toolchain\gradle-8.13\bin\gradle.bat`.
The standard wrapper files (`gradlew`, `gradlew.bat`, `gradle/wrapper/*`) are also committed and
download Gradle 8.13 themselves if you have internet access.

Build notes:

- Build with `android.useAndroidX=true` (already set): Firebase and Play Services pull AndroidX
  classes transitively even though the app's own UI uses framework views only.
- R8 minification and resource shrinking are enabled for `release`. `proguard-rules.pro` adds
  repackaging/optimisation, log-stripping, and `-dontwarn` rules for optional annotations; app
  components are kept through the manifest and Firebase/Play Services' own consumer rules.
- `lint.checkReleaseBuilds = false` is set so release assembly does not run lint; run
  `.\gradlew.bat lint` separately if you want lint results.
- Measured size and contents: `APK-SIZE-REPORT.md` (`pwsh -File scripts/measure-apk.ps1`).

### Phone setup after install

1. Open **Compass**. The app immediately registers itself (before any permission prompt). The
   compass dial on the screen uses motion sensors only while the app is visible; it is not part of
   the location path and stops in `onPause`.
   On a single-owner backend (the default) it is linked to the owner account in the same step —
   nothing to enter in the dashboard, just sign in and the phone appears under Devices.
2. Approve location (the one-time first-run prompt asks for precise/approximate location and,
   on Android 13+, notifications). For lookups while the screen is off, open the top-right
   settings button → Android's app settings → **Location → Allow all the time** (required).
   Notifications are optional; the app still runs its foreground service without them.
3. If the backend has `AUTO_CLAIM_SINGLE_OWNER=false`, the app still registers and stores the
   8-character **claim code** (15-minute validity, reissued each time it registers while
   unclaimed), but the minimal 1.0.6+ screen no longer displays it. Manual claim mode therefore
   needs the code read from the device's app-private prefs; the default single-owner auto-link
   mode needs no code.
4. Done. The app is now dormant — no service, no timers, no location listeners until **Find my
   phone** is pressed.

---

## 3. Dashboard

**Requirements:** Node.js ≥ 20.

```powershell
cd dashboard
npm install
Copy-Item .env.example .env      # optionally set VITE_GOOGLE_MAPS_API_KEY
npm run dev                      # http://localhost:5173, proxies /api and /healthz to http://localhost:8080
npm run build                    # production files in dashboard/dist
npm run preview                  # serve dist locally (no API proxy; see below)
```

Production options:

- **Same origin (recommended):** set `DASHBOARD_DIST=../dashboard/dist` in `backend/.env` and
  restart the backend. Express serves the built files and falls back to `index.html` for
  non-API GET routes; `/api/*` stays on the same origin, so no CORS is involved.
- **Separate static host:** serve `dashboard/dist` from any HTTPS static host and reverse-proxy
  `/api/*` to the backend on the same origin (or set `CORS_ORIGIN=https://dashboard.example.com`
  in `.env`; only one origin is supported).

Dashboard `.env`:

| Variable | Meaning |
| --- | --- |
| `VITE_GOOGLE_MAPS_API_KEY` | Google Maps JavaScript API key, restricted by HTTP referrer. Optional: without it the dashboard shows coordinates + map links. |

Notes:

- Sessions (JWT) are stored in browser `localStorage`; sign out removes it. 401 responses sign the
  user out automatically.
- Polling: after pressing **Find my phone**, the dashboard polls `/api/devices/:id/location` every
  1 s **only while that lookup is `pending`**, and stops when it completes, fails, expires, or
  ~130 s after `expires_at`. It never polls when idle.
- The map shows latitude/longitude as reported with a marker and accuracy circle; freshness is
  computed from `captured_at`, and cached fixes are labelled as cached with their real age.

---

## 3b. PocketFinder Owner app (`android/owner`)

The owner app is a separate installable Android app: package `dev.pocketfinder.owner`, launcher
label `PocketFinder`, version 1.0.5 (versionCode 6). It is a map-first owner dashboard with a
light map and dark overlay chrome that mirrors the web dashboard against the same backend
(`/api/auth/login`, `/api/auth/register`, `/api/auth/me`, `/api/devices`, `/api/devices/:id/find`,
`/api/devices/:id/location`, `/api/devices/:id/status`, `DELETE /api/devices/:id`,
`/api/devices/claim`, `/healthz`).

- **UI:** platform framework Views only (no Compose, no AndroidX UI); the map is a platform
  `WebView` (`android/owner/src/main/assets/owner_map.html`) that loads the **Google Maps
  JavaScript API** with the supplied key and a bundled light JSON style
  (`src/main/res/raw/map_style.json`) that keeps nearby POI/shop labels and icons visible. Marker
  and accuracy circle are Google Maps JS overlays. It
  needs Android System WebView and internet access, not Google Play services, and no longer
  depends on `play-services-maps` or the Maps SDK for Android. The dark overlay UI has an auth
  screen (Sign in / Create account tabs, optional registration secret), floating device pill,
  bottom panel (no device / ready / locating with elapsed time / result / failure), recenter
  button, and bottom sheets for the device picker (row tap selects, trash control opens a
  remove-device confirmation), manual claim code and settings (account, refresh, backend health,
  add device, sign out).
- **Google Maps configuration:** `android/owner/build.gradle.kts` bakes the key into
  `BuildConfig.MAPS_API_KEY` (not the manifest; the APK has no `com.google.android.geo.API_KEY`
  meta-data) and passes it to the map page after it loads. It defaults to the supplied key and
  accepts an override via `-PPF_GOOGLE_MAPS_API_KEY=…`, the `PF_GOOGLE_MAPS_API_KEY`
  environment variable, or `gradlew.ps1 -MapsKey …`. A client key is not a secret. This uses
  the same **Maps JavaScript API** as the web dashboard; in Google Cloud:
  1. Keep **Maps JavaScript API** enabled on the project (with billing in good standing).
  2. If the key has API restrictions, allow **Maps JavaScript API**; a key restricted only to
     **Maps SDK for Android** will not authorize this map.
  3. If the key has HTTP-referrer restrictions, verify that the WebView origin is allowed or use
     a separate browser key. Package/SHA-1 Android restrictions belong to the Maps SDK for
     Android and are not used by this JavaScript API path.
  4. Rebuild/reinstall with a new key if you change it.
- **Configuration:** `PF_BACKEND_URL` (same Gradle property as Compass; default
  `https://pocket-tracker-yk2f.onrender.com`) is baked into `BuildConfig.OWNER_BACKEND_URL`. HTTPS
  is required: cleartext traffic is disabled, the WebView disallows mixed content, disables file
  and content access, and blocks top-level navigation away from the map page.
  `android/keystore.properties` is reused when present; otherwise the release build falls back to
  the debug key. `google-services.json` is not used by this module.
- **Session:** the JWT and email are kept in app-private `SharedPreferences("owner_session")`
  (no password stored). A 401 clears the session and returns to the sign-in screen.
- **Behaviour:** after sign-in it lists devices; selecting a device shows its latest stored
  location (if any) with a Fresh/Cached tag based on `captured_at`/`is_cached`, accuracy, age,
  battery, provider and coordinates. **Find my phone** starts a lookup and polls `/location` every
  1 s only while the request is `pending`, retrying transient network/5xx errors up to 10 times,
  and stops on completion/failure/expiry. Old coordinates are hidden while a lookup is waiting or
  after a failure; cached or older-request positions are clearly labelled as such. Manual claim
  codes use the same 8-character format (`A-HJ-NP-Z2-9`). **Remove device** (trash icon on a
  device-picker row) opens a confirmation sheet explaining that the phone is unlinked and its
  stored locations and lookup history are deleted; confirming calls `DELETE /api/devices/:id`,
  stops polling and clears the map/selection if that device was selected (falling back to the
  next device), refreshes the device list, and shows the backend error inline on failure. The
  backend route requires the owner JWT, matches only `user_id = req.user.id AND revoked_at IS NULL`
  (otherwise 404 `DEVICE_NOT_FOUND`), hard-deletes the device row, and relies on `ON DELETE
  CASCADE` to remove its `location_requests`, `device_locations` and `device_nonces`. A removed
  or reinstalled phone can enroll again as a new device; the removal is server-side only.
- **Build:**
  ```powershell
  pwsh -File android\gradlew.ps1 -Module owner
  # with a different Maps JavaScript API key:
  pwsh -File android\gradlew.ps1 -Module owner -MapsKey "<your-maps-js-key>"
  # or: cd android; .\gradlew.bat :owner:assembleRelease
  adb install -r android\owner\build\outputs\apk\release\owner-release.apk
  ```
  Output: `android\owner\build\outputs\apk\release\owner-release.apk`; packaged copy
  `dist\PocketFinder-Owner-1.0.5.apk`. R8 minification and resource shrinking are enabled.
  Measured release APK: **71,978 bytes** (download estimate 66,346 bytes), SHA-256
  `d7215ac91d7ed61566bac7df7b22d47f4b9af5bb727d6bf35766f692002833fd`; transcript in
  `docs/evidence/owner-apk-measurement.txt`.
- **Not verified:** the owner app has not been run on a physical device or emulator (none was
  available during this build), so its screens, Android WebView map, keyboard/inset behaviour,
  auth flow, claim flow, find/poll flow and remove-device flow are compile- and review-verified
  only. The backend removal route is covered by integration tests. A desktop headless-Chrome
  smoke test of the packaged `owner_map.html` with the supplied key and final light style
  rendered map tiles, nearby POI/shop labels and icons, road names, the pin and accuracy circle
  at London; the base Google Maps JS loader also returned HTTP 200. Geocoding still returned `REQUEST_DENIED` (billing not enabled on the project)
  and Static Maps returned HTTP 403 (API not activated), so those unrelated web services remain
  unavailable. None of this is proof of on-device Android WebView rendering. No FinderHub
  screenshots were supplied; the design is inspired by finder-app conventions, not copied from
  FinderHub assets.

---

## 4. End-to-end smoke test

1. Backend reachable over HTTPS with real command key + Firebase service account.
2. APK built with the matching `PF_COMMAND_PUBKEY_B64`, `PF_BACKEND_URL` and real
   `google-services.json`; installed on a phone with Google Play services.
3. Open the app once; it registers itself, links to the single owner account automatically and
   asks for location permission (approve precise + "all the time"). With
   `AUTO_CLAIM_SINGLE_OWNER=false`, enter the code shown on the phone under **Add device** instead.
4. Sign in to the dashboard; the phone appears under Devices.
5. Turn the phone screen off, put it down, press **Find my phone**. Expect a location within
   ~5–30 s (or an explained error code such as `LOCATION_TIMEOUT`, `BACKGROUND_PERMISSION_DENIED`,
   `FGS_BLOCKED`, `REQUEST_EXPIRED`).
6. Press **Find my phone** again — it should work; the phone stays dormant in between.

7. (Optional owner app) Install `owner-release.apk` on a device with Android System WebView and
   internet, sign in with the same owner account, confirm the light Google map renders, tap
   **Find my phone**, and confirm the marker/accuracy circle and fresh-timestamp result appear;
   check **Add device with code**, **Sign out** in Settings, and removing a device from the device
   picker (confirmation sheet, list refresh, selected device falls back to the next one). Confirm
   nearby shop/place labels are visible on the light map.

If something fails, use the table in `FIREBASE-SETUP.md` §3 and the device notes in
`COMPATIBILITY.md`.
