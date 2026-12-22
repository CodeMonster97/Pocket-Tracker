# PocketFinder — Benchmarking

This document separates what **was measured here** from what **must be measured on a phone**.
No number below is invented; anything not measured is labelled *not measured* and comes with a
procedure.

## 1. Measured in this repository (no phone required)

| What | Result | Where |
| --- | --- | --- |
| Release APK size | 388,579 bytes (379.5 KiB); download estimate 274,682 bytes; 1 DEX, no native libs | `APK-SIZE-REPORT.md`, transcript `evidence/apk-measurement.txt` |
| Backend correctness | 18/18 tests pass against real PostgreSQL 19 (embedded) + Express over loopback | `BACKEND-TEST-REPORT.md`, transcript `evidence/backend-test-output.txt` |
| Backend loopback latency | signed device req mean 3.40 ms / p95 6.65 ms; JWT list mean 1.43 ms / p95 3.34 ms; location upload mean 6.44 ms / p95 10.28 ms; full find+upload cycle mean 11.58 ms / p95 18.74 ms (100–300 samples, one laptop, fake FCM) | `BACKEND-TEST-REPORT.md` §4, transcript `evidence/backend-benchmark-output.txt` |
| Dashboard production build | `vite build` succeeds: JS 237.40 kB (gzip 74.55 kB), CSS 5.72 kB (gzip 1.82 kB), HTML 0.50 kB | `npm run build` in `dashboard/` |
| Desktop dashboard app | Electron 34.5.8 packaged `win32-x64`: `PocketFinder.exe` 190,557,184 B, folder 285,890,753 B (272.6 MiB), `app.asar` 351,538 B; launched from source and packaged, API bridge reached Render `/healthz` 200 | `docs/DESKTOP.md` |

Reproduce the backend figures with `cd backend; npm run bench` and the APK figures with
`pwsh -File scripts/measure-apk.ps1`.

## 2. NOT measured here: anything on a physical phone

This environment had no Android device and no emulator. The following are **not measured**:
real FCM delivery latency, location time-to-first-fix, on-device battery drain per hour idle or per
lookup, wake-lock/FGS duration, process memory, network bytes, OEM background behaviour. They
depend on the device, modem, GNSS view, network, Android version and OEM skin. Use the procedure
below on your own phone.

## 3. On-device procedure

### 3.1 Prerequisites

- A physical phone with Google Play services, developer options + USB debugging enabled.
- `adb` (Android platform-tools; `scripts/bootstrap-toolchain.ps1` installs it, or use Android
  Studio's).
- The APK built with your backend URL/key and real `google-services.json`, installed and linked.
- Backend running with real FCM credentials; PostgreSQL reachable for timestamp queries.
- Phone unplugged, screen locked, same network conditions for every run. Repeat each measurement
  **at least 3 times** and report median + range, not a single run.

### 3.2 Dormancy check (no lookup in progress)

```powershell
adb shell dumpsys activity services dev.pocketfinder        # expect: no services listed
adb shell dumpsys power | Select-String -Pattern "PocketFinder|pf_|wake"   # expect: no PocketFinder wake lock
adb shell dumpsys jobscheduler | Select-String -Pattern "pocketfinder"     # expect: no app-scheduled jobs
adb shell dumpsys batterystats --charged dev.pocketfinder   # look at "Wake lock", "Foreground services", "Jobs"
```

Expected (from the architecture, to be confirmed by you): no `LocationSessionService`, no
`FcmService` running, no partial wake lock held, no alarm scheduled except a pending registration
retry when registration previously failed.

### 3.3 Idle battery and wakeups (comparative)

Absolute "%/h" from `batterystats` is noisy on many phones; a **comparison** is more trustworthy:

1. Charge to the same level (e.g. 90%) or run on the same fixed battery %, unplugged.
2. Baseline: uninstall Compass (package `dev.pocketfinder`; or use a second identical phone
   without it). Reset stats, lock the phone, leave it untouched for 60 min on the same network:
   ```powershell
   adb shell dumpsys batterystats --reset
   # wait 60 minutes, do not touch the phone
   adb shell dumpsys batterystats --charged > baseline.txt
   ```
3. Install/configure Compass, repeat the exact same 60 min idle period:
   ```powershell
   adb shell dumpsys batterystats --reset
   # wait 60 minutes, untouched
   adb shell dumpsys batterystats --charged dev.pocketfinder > with-app.txt
   ```
4. Compare battery percentage drop and the per-UID lines
   (`adb shell dumpsys batterystats --charged` prints an estimated capacity in mAh; `Uid u0aNNN`
   line shows CPU time; sections `Wake lock`, `Foreground services`, `Jobs`, `Mobile radio` and
   `Sensor` list per-package usage). The app should add negligible CPU time and **zero**
   foreground-service time when no lookup was requested. Google Play services' FCM radio wakeups
   appear under their own UID, not the app's. Note: the compass dial registers orientation sensors
   only while `SetupActivity` is resumed (screen on, app in the foreground); during this locked,
   idle test the sensor time should be zero. If you want to measure the dial itself, keep the app
   open on screen separately and expect sensor activity only for that interval.

`scripts/benchmark-device.ps1 -IdleMinutes 10` automates the reset, wait, and dump portion
(10 minutes by default to keep a test short; use 60 for real numbers).

### 3.4 Lookup latency

The end-to-end latency is bounded by three parts: FCM delivery (`created_at` → device receives),
location acquisition (≤ `PF_ACQUIRE_TIMEOUT_MS`, default 30 s, hard cap 45 s), upload
(`sent_at` → `completed_at`).

1. Start the script and press **Find my phone** when prompted:
   ```powershell
   pwsh -File scripts/benchmark-device.ps1 -IdleMinutes 0
   ```
   The script polls `dumpsys activity services dev.pocketfinder` every 500 ms until
   `LocationSessionService` appears and disappears, reporting service lifetime (upper bound on
   acquisition + upload + teardown) and a `dumpsys meminfo` snapshot at service start.
2. From the database, get the server-side timestamps for the request:
   ```sql
   SELECT id, created_at, completed_at,
          completed_at - created_at AS total,
          request_status, error_code
   FROM location_requests
   WHERE device_id = 'dev_…'
   ORDER BY created_at DESC LIMIT 5;

   SELECT captured_at, received_at, accuracy, provider, is_cached
   FROM device_locations
   WHERE request_id = 'req_…';
   ```
   - `total = completed_at - created_at` is end-to-end server-observed latency (includes FCM
     delivery, acquisition, upload).
   - `received_at - captured_at` (from `device_locations`) is the stored proxy for
     acquisition-to-receipt delay (includes signing and HTTPS round trip). The phone's `sent_at`
     field is accepted by the API but not stored as a column.
3. Record battery % before/after and `dumpsys batterystats --charged dev.pocketfinder` deltas
   around a single lookup to estimate per-lookup energy and wake-lock time. The partial wake lock
   is held only for the acquisition (≤ 60 s by code); `Wake lock` lines in batterystats give the
   actual total.

### 3.5 Memory

```powershell
adb shell dumpsys meminfo dev.pocketfinder
```

- When dormant, the process is usually not running at all (`No process found for: dev.pocketfinder`)
  — that is the expected result, not a failure.
- The benchmark script captures `meminfo` while `LocationSessionService` is alive; record
  `TOTAL PSS` and `Java Heap`/`Native Heap` from that snapshot.

### 3.6 Network bytes (optional)

- The upload body is a small JSON object (coordinates, accuracy, provider, timestamp, optional
  altitude/speed/bearing and battery %) plus four auth headers; the command push carries eight
  short string fields. Neither payload size was measured here. No polling traffic exists on the
  phone.
- To measure exactly, capture HTTPS traffic with mitmproxy on a test device (the app does not pin
  certificates, so a user-installed CA on a debug build works) or read `dumpsys netstats` deltas
  for the app UID across one lookup.
- The dashboard polls `/api/devices/:id/location` every 1 s while a lookup is pending - that is
  browser-to-backend traffic, not phone traffic.

## 4. Reporting template

Copy this table into your own results file (for example `docs/evidence/device-results-<phone>.txt`)
and fill it with measured values only:

```
Device: <manufacturer model> | Android <version> (API <level>) | Build <fingerprint>
Network: <Wi-Fi / LTE / 5G> | Screen: off | Battery start/end: <%> | Runs: 3

Idle (60 min, screen off, untouched)
  Baseline drop: __% | With PocketFinder: __% | Delta: __%
  PocketFinder Wake locks: __ | FGS time: __ s | Jobs (app-scheduled): 0

Lookups (press Find while locked)
  Run 1: service visible __ s | total (completed_at-created_at) __ s | accuracy __ m | provider __
  Run 2: ...
  Run 3: ...
  Errors seen: <none / codes>

Memory during lookup: TOTAL PSS __ MB (Java __ / Native __)
```

## 5. Interpreting results honestly

- A service lifetime much shorter than 30 s is normal: the acquirer stops as soon as a fix with
  accuracy ≤ `PF_TARGET_ACCURACY_M` (default 10 m) and age ≤ 5 s is available.
- `LOCATION_TIMEOUT` after ~30 s indoors is expected behaviour, not a bug: Android was not given a
  usable fix. The dashboard must show it as a failure, never as an old location presented as live.
- An `expired` lookup with no `LocationSessionService` appearing usually means FCM was blocked
  (OEM battery policy, force-stop, airplane mode); see `COMPATIBILITY.md` §2 for the vendor toggle.
- Do not compare battery drop across different networks or starting battery levels; radio and
  screen/always-on-display noise will dominate a < 1% app contribution.
