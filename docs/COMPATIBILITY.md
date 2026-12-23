# PocketFinder — Compatibility Matrix & Device Test Procedure

> **Status: NOT TESTED ON PHYSICAL DEVICES OR EMULATORS.** The build environment for this
> repository had no Android device and no emulator. What *was* verified here: the release APK
> compiles against `compileSdk 36` with `minSdk 26`, passes R8, and its merged manifest/DEX were
> inspected (`APK-SIZE-REPORT.md`, `BACKEND-TEST-REPORT.md`). Everything in this document is
> therefore **expected behaviour derived from Android platform rules and the code**, not observed
> results. The last section is a procedure to turn it into measured results.
>
> The Android app is labelled **Compass** (launcher label/icon; package `dev.pocketfinder`).
> “Settings → Compass” below therefore means the app with package `dev.pocketfinder`.

## 1. Android version matrix (API 26 → 36)

"Expected" assumes a Google-certified phone with Google Play services, location permission
granted *Allow all the time*, location turned on, the app opened at least once, and the phone not
force-stopped. Failure codes are what the dashboard would display.

| API | Version | What applies to PocketFinder | Expected behaviour (not yet device-verified) |
| ---: | --- | --- | --- |
| 26 | 8.0 | Background service limits → `startForegroundService()` + `startForeground()` within 5 s | Lookup runs in `LocationSessionService` (type `location` via API 29 branch), notification shown, stops itself. |
| 27 | 8.1 | Same as 26 | Same. |
| 28 | 9 | Cleartext HTTP blocked by default | App only uses HTTPS; `PF_BACKEND_URL` without `https://` shows a `CONFIG` error. |
| 29 | 10 | Runtime `ACCESS_BACKGROUND_LOCATION`; `startForeground(id, notif, FOREGROUND_SERVICE_TYPE_LOCATION)` | If only "while using the app" was granted: screen-off lookup reports `BACKGROUND_PERMISSION_DENIED` without trying to locate. |
| 30 | 11 | Background location must be chosen in Settings ("Allow all the time"); one-time grant insufficient | The top-right settings button opens App info (system settings); until "Allow all the time" is granted, screen-off lookups fail with `BACKGROUND_PERMISSION_DENIED`. |
| 31 | 12 | Background FGS starts restricted; high-priority FCM is an exemption; `ForegroundServiceStartNotAllowedException` possible | Normally the FGS starts. If Android refuses, `FcmService` makes one ≤ 12 s in-process attempt; its outcome is reported (success, or `FGS_BLOCKED` / `LOCATION_TIMEOUT` / `LOCATION_UNAVAILABLE`). |
| 32 | 12L | Same as 31; exact alarms restricted (not used) | Same as 31. Retry alarm uses inexact `AlarmManager.set`. |
| 33 | 13 | Runtime `POST_NOTIFICATIONS`; FGS keeps running if denied, notification hidden from shade | Permission is requested at first run and is optional. Lookups work without it; the user just does not see the transient notification. |
| 34 | 14 | `FOREGROUND_SERVICE_LOCATION` permission; location-typed FGS started from background requires `ACCESS_BACKGROUND_LOCATION`; type must be declared at `startForeground` | Works with background location granted. With only foreground location: `BACKGROUND_PERMISSION_DENIED` (the app checks before starting). |
| 35 | 15 | No new restriction for a short `location`-typed FGS (6 h/24 h quotas apply to `dataSync`/`mediaProcessing`, not here) | Works as 34, assuming no OEM battery policy blocks push wake-ups. |
| 36 | 16 | Target/compile SDK of this build; same background-FGS and location-type rules as 14+ apply | **Must be verified on a device or emulator image with API 36**; expected same as 34/35. |

Additional platform cases:

| Case | Expected result |
| --- | --- |
| Phone has no Google Play services (e.g., recent Huawei/Honor, AOSP builds) | **Unsupported.** FCM cannot issue a token; registration retries and the app never gets a ready token (the 1.0.6+ screen does not show status). There is no alternative push transport by design. |
| User grants only **approximate** location (Android 12+) | `ACCESS_FINE_LOCATION` denied, `ACCESS_COARSE_LOCATION` granted: the app still looks up and reports the coarse fix (~1–3 km accuracy) labelled with its real accuracy; the dashboard shows it as low accuracy/approximate. |
| User denies location entirely | Registration still happens; lookup ends `failed` with `PERMISSION_DENIED`. |
| App was **force-stopped** (Settings → Force stop, or some OEM "clean" actions) | Android delivers no FCM until the user opens the app again. Lookup ends `expired` (no device answer). |
| Phone powered off / no network | Lookup ends `expired`. |
| Phone has no location provider enabled (GPS+Wi-Fi+network all off) | Lookup ends `failed` with `LOCATION_DISABLED` immediately. |
| Indoors with no usable signal | Up to ~30 s acquisition, then best fresh fix if any (≤10 min old, else timeout): `LOCATION_TIMEOUT`. Cached fixes are marked `is_cached` and shown with their real age. |
| Device clock wrong by > 60 s / > 120 s | Command rejected with `CLOCK_SKEW` / signed device requests rejected by the backend with `CLOCK_SKEW`. |
| App data cleared / reinstalled | New `installation_id` and new Keystore key → registers as a new device and, with the default single-owner auto-claim, links to the owner account automatically; the old device entry can be removed from the Owner app's device picker (trash icon → **Remove device**, which calls the owner-scoped `DELETE /api/devices/:id` and deletes its stored locations/requests/nonces). With `AUTO_CLAIM_SINGLE_OWNER=false`, re-claim with the new code. |
| First launch with no network | Registration is queued and retried by a single inexact alarm with exponential backoff (30 s × 2^attempt, cap 6 h, max 8 attempts). Opening the app retries immediately. |
| FCM token rotates while app is dormant | `onNewToken` → `Registrar.onTokenRefreshed` → signed `PUT /api/devices/token`; on failure, retried through the same alarm path. |

## 2. OEM skin matrix (expected, untested)

Aggressive vendor power managers are the main reason a lookup can end `expired` even though the
app is correctly built and permitted. Compass does not request battery-optimisation
exemptions automatically and does not walk through vendor menus; the user can open App info with
the top-right settings button on the compass screen.

| OEM / skin | Known background policy to check | User setting that usually helps |
| --- | --- | --- |
| Google Pixel / stock Android (Motorola, Nothing, Nokia, Sony, …) | Standard Doze/App Standby; high-priority FCM is exempt | None normally required. |
| Samsung (One UI) | "Put unused apps to sleep", "Deep sleeping apps" can suspend background activity and FCM | Battery → Background usage limits → ensure Compass is not in "Sleeping/Deep sleeping apps"; turn off "Put unused apps to sleep" or add to "Never auto sleeping apps". |
| Xiaomi / Redmi / POCO (MIUI, HyperOS) | Autostart disabled for sideloaded apps; battery saver kills background starts | App info → Autostart ON; Battery saver → No restrictions. |
| Oppo / Realme / OnePlus (ColorOS, OxygenOS, Realme UI) | "Allow background activity", "Auto-launch", "Sleep standby optimization" | Enable background activity + auto-launch; disable sleep standby optimisation for Compass. |
| Vivo / iQOO (FuntouchOS / OriginOS) | "High background power consumption" allowlist; autostart | Enable autostart and high background power consumption. |
| Huawei / Honor (EMUI/MagicOS with GMS on older models) | Aggressive "protected apps" management; newer models lack GMS entirely | Protected apps → allow Compass (only on GMS models); without GMS the product cannot work. |
| Android Go devices | Lower RAM; process may be killed more eagerly; FGS limits still apply | Expected to work on 2 GB+ devices; verify (see §4). |

Even with all settings correct, **no vendor guarantees high-priority FCM wake-up on every device**.
The product is honest about this: an unanswered lookup is shown as `expired` with an explanation,
never as a fake or stale location presented as live.

## 3. What was verified in this repository (facts)

| Check | Result | Evidence |
| --- | --- | --- |
| Compiles release with `minSdk 26`, `targetSdk 36`, `compileSdk 36` | Pass | `android/gradlew.ps1` → `BUILD SUCCESSFUL` (see `APK-SIZE-REPORT.md`) |
| R8 + resource shrinking enabled on release | Pass | `android/app/build.gradle.kts`; measured APK 388,579 bytes |
| Merged manifest components and permissions | Inspected | `apkanalyzer manifest print` output summarised in `APK-SIZE-REPORT.md` §5 |
| Backend contract (canonical strings, signatures, expiry, replay, ownership, removal, retention) | Pass (Node-side, simulated device) | `BACKEND-TEST-REPORT.md` (19/19) |
| Dashboard builds | Pass | `npm run build` → `dashboard/dist` |
| Physical device / emulator behaviour, battery, OEM skins | **Not measured** | Procedure below |

## 4. Procedure: per-device compatibility test

Run this for each Android version/OEM you care about (real device preferred; an emulator with a
Google Play system image can cover API 34–36 functionally, not battery). Record actual results in
a copy of the table below; do not fill it from expectations.

**Setup**

1. Backend reachable over HTTPS with real command key + Firebase service account (`BUILD.md`).
2. Install the APK built with that key and a real `google-services.json`.
3. Open the app and grant the first-run location/notification prompt. For background lookups,
   open the top-right settings button → Android app settings → Location → **Allow all the time**.
   The 1.0.6+ screen shows only the compass; registration/token state is verified from the
   backend or the dashboard.
4. In the dashboard, check the phone appears automatically. Only if `AUTO_CLAIM_SINGLE_OWNER=false`
   is set on the backend, claim the device with **Add device** and the claim code (stored in the
   app's private prefs; the minimal 1.0.6+ screen does not display it).

**Cases to run (screen OFF and phone unplugged for the "idle" variants)**

| # | Case | How | Expected (from §1) | Record: outcome / code / time |
| ---: | --- | --- | --- | --- |
| 1 | Foreground lookup | App open, press Find | Location within ~5–30 s, `completed` | |
| 2 | Screen-off lookup right after locking | Lock screen, press Find | Location within ~5–30 s, `completed` | |
| 3 | Idle lookup (30+ min after last use, unplugged) | Leave phone untouched, press Find | `completed`, or `expired` if OEM blocked push | |
| 4 | Doze lookup (screen off, stationary, unplugged 1 h+) | Press Find | `completed` with high-priority FCM; note any delay | |
| 5 | Revoked background location | Settings → Compass → Location → "While using the app" only; app not in foreground; press Find | `failed` / `BACKGROUND_PERMISSION_DENIED` (or `expired` if push didn't arrive) | |
| 6 | Approximate-only location | Grant approximate only; press Find | `completed` with large accuracy, dashboard labels it approximate | |
| 7 | Location services off | Turn Location off; press Find | `failed` / `LOCATION_DISABLED` | |
| 8 | Airplane mode | Enable airplane mode; press Find | `expired` after TTL + grace | |
| 9 | Force stop | Settings → Force stop Compass; press Find | `expired` (no push until app reopened) | |
| 10 | Repeat lookup | Run case 1 three times in a row (≥ 10 s apart) | All `completed`; history limited to `LOCATION_HISTORY_LIMIT` | |
| 11 | Token recovery / reinstall | Clear app data, reopen; repeat case 1 | `completed` (auto-linked by default; re-claim if auto-claim disabled) |
| 12 | Add device while claimed | Not possible via dashboard unless another pending device exists; optional: re-register with rotated key from dev build | With auto-claim on the new key is re-bound to the owner; with auto-claim off the old device becomes unclaimed | |

**Idle battery/wakeup measurement** (needs a physical device; see `BENCHMARKING.md`):

```powershell
pwsh -File scripts/benchmark-device.ps1 -IdleMinutes 10
```

Results template (replace the placeholders with your measurements):

| Device / skin | Android / API | Case 1 | Case 2 | Case 3 | Case 4 | Idle battery (%/h) | Notes |
| --- | --- | --- | --- | --- | --- | --- | --- |
| _e.g. Pixel 7, stock_ | _15 / 35_ | _e.g. completed 8 s_ | | | | | |
| | | | | | | | |
| | | | | | | | |

If a device fails an idle case, try the OEM setting listed in §2 and re-run; if it still fails,
document it as a limitation of that OEM rather than claiming universal support.
