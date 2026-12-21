# PocketFinder

Find your own Android phone when it is misplaced. The phone stays **dormant** — no background
service, no polling, no timers, no location listeners — until you press **Find my phone** in the
dashboard. Only then does a signed, high-priority FCM data message wake the app, which runs one
bounded location session (≤ 45 s hard cap, normally ≤ 30 s), reports a signed result, and goes
back to sleep.

```
React dashboard ──HTTPS/JWT──► Node/Express + PostgreSQL ◄──HTTPS/ECDSA── Android agent
(Google Maps)                 Firebase Admin SDK (FCM)   ──signed FCM data──► (AndroidKeyStore key)
```

## Repository layout

```
android/                 Kotlin app (minSdk 26, target/compile 36), Gradle 8.13 / AGP 8.13.2
  app/src/main/java/dev/pocketfinder/   agent source (no AndroidX UI, no OkHttp, no coroutines)
  gradlew.ps1              release build using bootstrapped toolchain (or ANDROID_HOME)
backend/                 Node.js ESM backend
  src/                     Express app, config, crypto, routes, middleware, FCM wrapper
  migrations/001_init.sql  PostgreSQL schema
  scripts/                 keygen.js, migrate.js, create-user.js
  test/api.test.js         17 integration tests (real Express + real embedded PostgreSQL)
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
| [`docs/BACKEND-TEST-REPORT.md`](docs/BACKEND-TEST-REPORT.md) | **Measured** test results (17/17) and loopback micro-benchmark, plus what was not tested |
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
```

Full details, including release signing and HTTPS reverse proxy: [`docs/BUILD.md`](docs/BUILD.md).

## How it works (short version)

1. **First launch** — the app asks for location permission (precise, then "Allow all the time" for
   screen-off lookups; notifications optional), generates a non-exportable EC P-256 key in Android
   Keystore, registers with the backend (`POST /api/devices/register`, proof-of-possession signed
   `PFENROLL1`), and shows an 8-character claim code (hash stored server-side, 15-min TTL).
2. **Claim** — the owner signs in to the dashboard and enters the code (`POST /api/devices/claim`).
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
   lock), prefers a fresh fix ≤ 10 m, returns the best fresh fix or flags a cached one with its
   real timestamp, and stops itself. If Android blocks the FGS start, one short in-process attempt
   is made and `FGS_BLOCKED` is reported if that fails too.
6. **Report** — the result is uploaded as a signed `PFREQ1` request. The backend stores it, marks
   the request complete (idempotent on retries), keeps only the newest `LOCATION_HISTORY_LIMIT`
   locations per device, and the dashboard shows the location with accuracy, age, and whether it
   is fresh or cached. The dashboard polls only while its lookup is pending.

## Status: what is verified vs. not

**Verified in this repository (measured):**

- Release APK builds successfully (Gradle 8.13, AGP 8.13.2, Kotlin 2.2.21, R8 + resource shrink)
  and measures **386,427 bytes (377.4 KiB)**; download estimate **272,490 bytes**; a single
  `classes.dex`; no native libraries ([`APK-SIZE-REPORT.md`](docs/APK-SIZE-REPORT.md)). The
  packaged `dist/PocketFinder-1.0.0.apk` (SHA-256
  `d72c2654b90db9512b5fffa06ed5bea86dd1c25722168f40ed7d6b97f29d5a5b`) is built with the real
  Firebase config for project `pocket-tracker-519ab` (package `dev.pocketfinder`) and
  `PF_BACKEND_URL=https://pocket-tracker-yk2f.onrender.com`.
- Backend: **17/17 tests pass** against a real PostgreSQL 19 instance (embedded dev dependency) and
  real HTTP; covers auth, enrollment, claim, ownership isolation, ECDSA device auth, replay
  rejection, signed high-priority data-only FCM payloads, rate limiting, expiry/grace, idempotent
  uploads, strict validation, retention, invalid-token handling and key rotation
  ([`BACKEND-TEST-REPORT.md`](docs/BACKEND-TEST-REPORT.md)).
- Backend loopback micro-benchmark (single laptop, fake FCM): signed device request mean 3.40 ms,
  owner JWT request mean 1.43 ms, upload mean 6.44 ms, full find+upload cycle mean 11.58 ms
  ([`BACKEND-TEST-REPORT.md`](docs/BACKEND-TEST-REPORT.md) §4).
- Dashboard production build succeeds (JS 235.29 kB / gzip 73.76 kB).

**NOT verified here — requires your hardware/accounts:**

- No physical Android device or emulator was available: **no on-device testing** of Keystore key
  generation, runtime interop with the backend, FCM delivery while asleep, location acquisition
  time, battery drain, memory, or OEM battery behaviour. Compatibility and device-benchmark
  documents state expectations and provide reproducible procedures
  ([`COMPATIBILITY.md`](docs/COMPATIBILITY.md), [`BENCHMARKING.md`](docs/BENCHMARKING.md)).
- Real Firebase Cloud Messaging has not been exercised end-to-end on a device (no phone or
  emulator was available). The packaged APK embeds the real Firebase config and backend URL, but
  whether FCM delivers while the phone is asleep can only be confirmed on hardware
  ([`FIREBASE-SETUP.md`](docs/FIREBASE-SETUP.md)). It is signed with a release key generated for
  this project (`keystore/pocketfinder-release.jks` + `android/keystore.properties`, both gitignored).
- Real HTTPS/TLS termination and production load were not tested.

## Honest limitations

- **The 5–10 KB APK target is impossible** with FCM + Google Play Services location. The measured
  release APK here is **386,427 bytes** — far smaller than a typical Firebase app because only two
  libraries are used, no AndroidX UI/Material/Compose/OkHttp/coroutines/native code is included,
  and R8 + resource shrinking are on — but still dozens of times above 10 KB. Treat the measured
  386 KB as the result, not a promise for every configuration.
- **FCM does not grant location access.** If the user denies background location, turns off
  location, force-stops the app, or an OEM battery manager blocks the push, the lookup fails
  honestly (`BACKGROUND_PERMISSION_DENIED`, `LOCATION_DISABLED`, `expired`, `FGS_BLOCKED`, …). The
  app never presents a stale coordinate as a live one and never asks for battery-optimization
  exemptions on its own.
- **No Google Play services → no push.** Devices without GMS (recent Huawei/Honor, AOSP) cannot use
  FCM; there is no alternate push transport by design.
- **No app-level device delete/revoke UI.** A device that is reinstalled with a new installation id
  leaves its old entry until removed directly in the database.
- The merged manifest contains Firebase/Play-Services library components (including a datatransport
  `JobInfoSchedulerService`); PocketFinder's own code never schedules jobs and there is no
  `RECEIVE_BOOT_COMPLETED` permission.
- Security hardening suggestions that are deliberately left to deployment (certificate pinning,
  CSP at reverse proxy, persistent rate limits across multiple backend instances) are listed in
  [`SECURITY.md`](SECURITY.md) §7.

## Tests and measurements

```powershell
pwsh -File scripts/run-backend-tests.ps1          # 17/17, real embedded PostgreSQL (or: cd backend; npm test)
cd backend; npm run bench                         # loopback micro-benchmark
pwsh -File scripts/measure-apk.ps1                # APK size breakdown (needs a built APK)
pwsh -File scripts/benchmark-device.ps1           # on-device battery / service-lifetime procedure (needs a phone)
```
