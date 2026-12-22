# PocketFinder — Android platform analysis (pre-implementation)

This document is the constraint analysis that drove the design. Everything below is
about *what Android actually permits*, not what would be convenient.

## 0. TL;DR of the hard constraints

| Assumption people make | Reality |
| --- | --- |
| "An FCM push can start GPS" | FCM only wakes the app briefly. It grants **no** location permission, no CPU time beyond a short broadcast, and no guarantee the process survives. |
| "A data message always runs my code" | Only if the app is not force-stopped, not restricted by the user, and the OEM has not killed it. Doze defers normal-priority messages. |
| "Background location is a normal permission" | Since Android 10 it is a **separate, user-granted** permission (`ACCESS_BACKGROUND_LOCATION`); on Android 11+ it is granted only from Settings ("Allow all the time"). |
| "I can just start a service" | Since Android 8 background services are restricted; since Android 12 background **foreground** service starts are restricted, with a documented exemption for high-priority FCM. |
| "A 5–10 KB APK with FCM is possible" | No. FCM alone pulls Play Services + Firebase base classes; the practical floor is megabytes, not kilobytes. See `APK-SIZE-REPORT.md`. |

## 1. FCM delivery semantics

- **Message types.** *Notification* messages are rendered by the system when the app is
  backgrounded; the app's code is not guaranteed to run. *Data* messages are delivered to
  `FirebaseMessagingService.onMessageReceived()` — but only if the app process can be
  started. PocketFinder uses **data-only, high-priority** messages because the payload is a
  signed command that must be verified by our code, and because we must not show a user
  notification for a silent lookup.
- **Priority.** `priority: high` is delivered immediately where possible, including during
  Doze, and it is the documented exemption that allows an app in the background to start a
  foreground service on Android 12+. It is intended for genuinely time-sensitive events.
  PocketFinder sends high priority **only** for an explicit user-initiated location request.
  There are no keep-alives, no heartbeats, no periodic pushes.
- **Payload size.** Data payloads are limited to ~4 KB. Our command is ~400 bytes.
- **Doze / App Standby.** High-priority messages wake the device and are exempt from Doze
  deferral, but the app is still subject to network and CPU restrictions after the wake-up.
  App Standby buckets can throttle delivery for rarely used apps; high-priority messages are
  still allowed, but an OEM may add its own throttling.
- **Force-stop.** A force-stopped package is in the *stopped* state: **no FCM is delivered
  until the user launches the app again**. This cannot be worked around without
  device-admin / accessibility abuse, which PocketFinder deliberately does not do.
- **Uninstall** invalidates the token; the backend marks the device unreachable after
  repeated FCM `UNREGISTERED` errors.
- **Token rotation.** `onNewToken()` can fire at any time (app restore, data clear, token
  invalidation). The token is *not* an authentication credential; it is only a routing
  address. Registration must therefore be idempotent and re-runnable.
- **Delivery is at-most-once and not acknowledged.** The backend records "accepted by FCM",
  not "executed". Completion is proven only by the device's signed location response.

## 2. Why an FCM message does not grant location access

1. Location permission is held by the **app**, checked at the moment of the call. A push
   does not elevate it. Without `ACCESS_FINE_LOCATION` the best possible result is a coarse
   (≈1–3 km) cell/Wi-Fi fix; without any location permission there is no fix at all.
2. `ACCESS_BACKGROUND_LOCATION` (Android 10+) is required to obtain location while the app
   has no visible activity. Android 14 additionally **requires** it to start a
   `location`-typed foreground service from the background. If it is denied, a lookup
   triggered while the phone is idle cannot legally produce a fix — the app must report that
   failure instead of pretending.
3. `onMessageReceived()` runs with the app's process in the background; the process can be
   killed at any point after the callback returns. Work started there must be moved into a
   component the OS keeps alive (a foreground service) or it will be lost mid-GPS-fix.
4. The device may be in Doze with the screen off; a fix needs the GNSS chip powered for
   seconds. That requires a bounded wake lock and a foreground service, otherwise the CPU
   can suspend before the fix arrives.

## 3. Background execution rules by API level (minSdk 26 → target 36)

| API | Version | Rule that matters to PocketFinder |
| --- | --- | --- |
| 26 | 8.0 | Background services restricted → use `startForegroundService()` and call `startForeground()` within 5 s. Implicit broadcast limits (we register no implicit receivers). |
| 28 | 9.0 | Cleartext HTTP blocked by default → HTTPS only. |
| 29 | 10 | `ACCESS_BACKGROUND_LOCATION` introduced. `startForeground(id, notification, type)` with `FOREGROUND_SERVICE_TYPE_LOCATION`. |
| 30 | 11 | Background location must be granted from Settings ("Allow all the time"); a one-time "only this time" grant is not enough for remote lookups. |
| 31 | 12 | Background FGS **start restrictions**. Exemptions include a **high-priority FCM message**. `ForegroundServiceStartNotAllowedException` must be caught. Exact alarms restricted (we use inexact `set()` retries only). |
| 33 | 13 | `POST_NOTIFICATIONS` runtime permission. FGS still runs if denied, but the notification is hidden (it remains visible in the Task Manager). Notification permission is therefore *not* a functional requirement. |
| 34 | 14 | `FOREGROUND_SERVICE_LOCATION` permission required; a `location`-typed FGS started from the background requires `ACCESS_BACKGROUND_LOCATION`. `startForeground()` must declare the type. |
| 35 | 15 | Stricter FGS-from-boot rules (we never start at boot) and 6 h/24 h limits for `dataSync`/`mediaProcessing` types. Our FGS is `location`-typed and lives for ≤ 45 s, so no quota applies. |
| 36 | 16 | No change that this design depends on; still subject to the Android 12 FGS-start and Android 14 location-type rules. Must be re-verified on device (see `COMPATIBILITY.md`). |

**Chosen execution path**

```
high-priority data FCM  →  FcmService.onMessageReceived()  (process alive, ~10 s budget)
   ├─ verify signature, device id, timestamps, nonce, replay cache
   ├─ if FINE location granted:
   │     startForegroundService(LocationSessionService)   [Android 12+ exemption applies]
   │        → startForeground(type=location) within 5 s
   │        → acquire fix, bounded 30 s (hard cap 45 s), partial wake lock 60 s
   │        → POST signed location response
   │        → stopForeground + stopSelf  (State C: dormant again)
   └─ else: POST signed failure (PERMISSION_DENIED / …) so the dashboard can explain
```

**Fallbacks that are implemented (not assumed):**
- `ForegroundServiceStartNotAllowedException` (API 31+) → attempt a single bounded
  `getCurrentLocation()` inside the receiver's lifetime, and if that also fails report
  `FGS_BLOCKED`.
- Play Services missing/updating → `LocationManager` GPS/NETWORK provider path.
- Location services disabled → report `LOCATION_DISABLED` immediately, do not wait 30 s.
- No fresh fix within the timeout → return the best fix **flagged as cached** with its true
  timestamp, or `LOCATION_TIMEOUT` if nothing usable exists. Stale data is never labelled
  fresh.

## 4. Permissions actually requested, and why

| Permission | Why | Behaviour if denied |
| --- | --- | --- |
| `ACCESS_FINE_LOCATION` | The entire product: a usable fix. Requested with `ACCESS_COARSE_LOCATION` (Android requires both to be requested together). | Lookup fails with `PERMISSION_DENIED`; app still registers. |
| `ACCESS_BACKGROUND_LOCATION` | Needed to fix while the screen is off / app not visible, and mandatory on Android 14+ for a background-started location FGS. | Foreground-only use still works; remote lookups while idle fail with `BACKGROUND_PERMISSION_DENIED`. UI says so plainly. |
| `POST_NOTIFICATIONS` (33+) | The FGS must show a notification; without it the notification is hidden. | Functionality unaffected; the OS shows it in the Task Manager only. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION` | Required to run the 30 s acquisition session legally. | Build-time only. |
| `INTERNET` | Signed HTTPS calls. | Registration/response fail, retried with backoff. |
| `WAKE_LOCK` | One partial wake lock, ≤ 60 s, only during an acquisition session, so the CPU does not suspend before the fix arrives. | — |

Not requested, deliberately: `RECEIVE_BOOT_COMPLETED`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`,
`SYSTEM_ALERT_WINDOW`, `READ_PHONE_STATE`, `QUERY_ALL_PACKAGES`, `ACCESS_WIFI_STATE`,
`BODY_SENSORS`, device admin, accessibility. No hardware identifiers (IMEI/serial/MAC) are
read; the installation id is a random UUID.

## 5. OEM behaviour (documented, not "fixed" with hacks)

Aggressive OEM power managers can stop FCM wake-ups or kill the app before the fix:

- **Xiaomi/Redmi/POCO (MIUI/HyperOS):** "Autostart" off by default for sideloaded apps;
  battery saver may block background starts.
- **Oppo/Realme/OnePlus (ColorOS/OxygenOS):** "Allow background activity" and "Auto-launch"
  toggles; "Sleep standby optimization".
- **Vivo/iQOO (FuntouchOS/OriginOS):** "High background power consumption" allowlist.
- **Samsung (One UI):** "Put unused apps to sleep" / "Deep sleeping apps" can suspend the app.
- **Stock Android (Pixel, Motorola):** no extra configuration normally required.

Compass does **not** request battery-optimisation exemptions at install time and does
not walk the user through OEM menus. The single top-right settings button opens Android's
App info page (`Settings.ACTION_APPLICATION_DETAILS_SETTINGS`) for Compass, from which
permissions and the OEM's battery / background settings can be reached; the docs below say which
toggle matters on common OEMs. The app never claims "always works".

## 6. Deliberate non-goals (they would break the dormancy requirement)

- No permanent foreground service, no "keep alive" notification.
- No polling, no WebSocket, no MQTT, no heartbeat.
- No `JobScheduler`/`WorkManager` periodic work. (One-time retry alarms with exponential
  backoff are used only after a failed registration/upload.)
- No boot receiver, no `SCREEN_ON`/`USER_PRESENT` receivers, no sensor listeners.
- No analytics, crash reporting, ads, or attribution SDKs.
- No continuous location, no geofencing, no history beyond the last N lookups.

## 7. Size reality

`firebase-messaging` transitively requires Play Services base/cloud-messaging/tasks and
Firebase common/installations. Those libraries are already installed on virtually every
Google-certified device, but they are still packaged in the APK. With R8 full mode, resource
shrinking, no AndroidX UI, no Compose, no OkHttp, no coroutines and no native code, the
pre-implementation expectation was a low single-digit MB release APK. The APK actually built for
this repository measured **388,259 bytes (379.2 KiB)** — better than expected, but still far above
a 5–10 KB target. A 5–10 KB APK is not achievable while using FCM; the honest target is "smallest
practical", and the measured numbers are in `APK-SIZE-REPORT.md` (produced by
`scripts/measure-apk.ps1`, never estimated by hand).
