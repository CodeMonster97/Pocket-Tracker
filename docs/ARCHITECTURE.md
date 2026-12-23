# PocketFinder — Architecture

PocketFinder is a system with three core parts: a minimal Android agent (**Compass**) that sleeps
until asked, a Node/Express backend that owns policy and crypto, and a React dashboard (plus an
optional native Android **PocketFinder Owner** app) that the owner uses to ask. This document is the
contract between them; the Android platform constraints behind the agent are in
`ANDROID-LIMITATIONS.md`.

```
┌──────────────────┐   HTTPS (JWT)    ┌──────────────────────┐   HTTPS (device ECDSA)   ┌────────────────────┐
│  React dashboard │ ───────────────► │  Express + Postgres  │ ◄─────────────────────── │  Android agent     │
│  (Google Maps)   │ ◄─────────────── │  Firebase Admin SDK  │                          │  Keystore P-256    │
└──────────────────┘   location JSON  └──────────┬───────────┘                          └─────────┬──────────┘
                                                 │ FCM data msg (high priority, signed)             │
                                                 └─────────────────────────────────────────────────►┘
                                                                                (wakes app, no payload secrets)
```

## 1. Trust model

| Actor | Holds | Can do |
| --- | --- | --- |
| Owner (browser or owner app) | account password → short-lived JWT | list own devices, claim a device, remove an owned device, request a lookup, read latest location |
| Backend | DB, FCM service account, **command-signing private key** | sign commands, deliver pushes, verify device signatures, enforce ownership/expiry/rate limits |
| Android agent | **non-exportable EC P-256 private key in Android Keystore** | verify signed commands, produce signed responses; cannot request lookups |
| Firebase | routing only | deliver opaque payloads |

Key points:

- The FCM token is a routing address, **not** a credential. It appears in no auth check.
- The backend's command-signing key never leaves the server. The corresponding **public**
  key is pinned in the APK at build time (`COMMAND_PUBKEY_B64`). Compromising the APK
  reveals only a public key.
- The device authenticates with ECDSA over a canonical string, so no long-lived bearer
  secret exists on the phone. The private key is generated inside Android Keystore and is
  not exportable (`setUserAuthenticationRequired(false)`, `PURPOSE_SIGN`).
- A push payload contains no secret; it contains a request id, timestamps, a nonce and a
  signature. Replaying it is useless: the device remembers recently executed request ids.

## 2. Canonical strings and signatures

All strings are UTF-8, joined with `\n`, **no trailing newline**. Signatures are ECDSA
P-256 / SHA-256, DER-encoded, base64url (no padding). JSON bodies are hashed over the exact
bytes sent.

**Command (backend → device), verified in `CommandVerifier`:**

```
PFCMD1
{command}
{request_id}
{device_id}
{issued_at}          ISO-8601 UTC, millisecond precision
{expires_at}         ISO-8601 UTC, millisecond precision
{nonce}              base64url, 16 random bytes
```

Device checks, in order: version field, `device_id` matches itself, `command == FIND_DEVICE`,
clock within `[issued_at − 60 s, expires_at]`, `expires_at − issued_at ≤ 300 s`, signature
valid against the pinned public key, `request_id` not in the replay cache. Any failure →
signed `COMMAND_REJECTED` report, no location acquisition.

**Device request (device → backend), verified in `middleware/deviceAuth.js`:**

```
PFREQ1
{METHOD}
{PATH}               e.g. /api/devices/location-response
{device_id}
{timestamp_ms}
{nonce}
{sha256_hex(raw_body)}      hex of SHA-256 over the exact request body ("" for GET)
```

Headers: `X-PF-Device`, `X-PF-Timestamp`, `X-PF-Nonce`, `X-PF-Signature`. The backend
requires ±120 s clock skew, a nonce it has never seen (10-minute replay table), and a known
device whose stored public key verifies the signature. Unsigned or stale requests are 401.

**Enrollment proof-of-possession:**

```
PFENROLL1
{installation_id}
{public_key_b64}      SPKI DER, base64
{timestamp_ms}
```

This proves the caller owns the private key it is enrolling. TLS protects transport; the
proof prevents junk/rotated-key confusion.

## 3. Lifecycle (State A → B → C)

**State A — Dormant.** No service, no receiver registered at runtime, no timer, no socket,
no location listener. The only live thing is the FCM registration held by Play Services.
Process may be dead for days.

**State B — Active (bounded).**

1. FCM high-priority data message → `FcmService.onMessageReceived()`.
2. Verify command (§2). Reject early on replay/expiry.
3. If `ACCESS_FINE_LOCATION` is missing → signed failure report, stop.
4. Start `LocationSessionService` (`foregroundServiceType="location"`), which calls
   `startForeground()` immediately with a silent, low-importance notification.
5. Acquire: Fused Location Provider if present, else `LocationManager`. Accuracy-first strategy:
   fresh fix beats cached; the first fresh fix ≤ 10 m (`PF_TARGET_ACCURACY_M`) ends the session
   immediately; otherwise it keeps listening until the 30 s timeout (configurable, max 45 s) to
   return the most accurate fresh fix, falling back to the best cached fix ≤ 10 min only if no
   fresh fix arrived. Coarse early-exit tiers were removed in v1.0.3. Partial wake lock 60 s;
   battery level read from the sticky battery broadcast. Fixes older than 30 s are labelled
   cached, never fresh.

**State C — Completed.** Remove location updates, release wake lock, upload signed result
(or a signed error), `stopForeground(STOP_FOREGROUND_REMOVE)`, `stopSelf()`. Nothing is left
running. Failed uploads are queued (max 3) and retried by a single inexact alarm with
exponential backoff (30 s → 1 m → 2 m → … cap 6 h, max 8 attempts).

## 4. Backend API

All JSON. `Authorization: Bearer <jwt>` for owner routes; `X-PF-*` signature for device
routes. Errors are `{ error: { code, message } }` with stable machine codes.

| Method | Path | Auth | Purpose |
| --- | --- | --- | --- |
| POST | `/api/auth/register` | bootstrap secret (optional) | create the owner account |
| POST | `/api/auth/login` | password | issue JWT (12 h) |
| GET | `/api/auth/me` | JWT | account + devices |
| POST | `/api/devices/register` | enrollment PoP | idempotent enroll; auto-links to the owner (returns a claim code only when auto-claim is off) |
| PUT | `/api/devices/token` | device signature | update FCM token |
| GET | `/api/devices/me` | device signature | device's own view (`device_id`, `claimed`, `registration_status`) |
| POST | `/api/devices/claim` | JWT | bind device to owner with the 8-char code |
| GET | `/api/devices` | JWT | list owned devices |
| DELETE | `/api/devices/:deviceId` | JWT + ownership | remove an owned device and its history |
| POST | `/api/devices/:deviceId/find` | JWT + ownership | create request, sign + push command |
| POST | `/api/devices/location-response` | device signature | store location or error, complete request |
| GET | `/api/devices/:deviceId/location` | JWT + ownership | latest location + request status |
| GET | `/api/devices/:deviceId/status` | JWT + ownership | device/request status, no coordinates |
| GET | `/healthz` | none | liveness |

**Device removal.** `DELETE /api/devices/:deviceId` requires the owner JWT and deletes only a row
matching `id = $1 AND user_id = $2 AND revoked_at IS NULL`, returning `{ok: true, device_id}`. A
missing, revoked, or another owner's device returns 404 `DEVICE_NOT_FOUND` (no existence leak),
and repeating the delete also returns 404. The delete is a hard delete; foreign keys cascade to
`location_requests`, `device_locations` and `device_nonces`, so stored history is erased and
signed requests from that device fail authentication. The phone is not contacted or wiped; if it
opens Compass again it re-enrolls as a fresh device (and with default single-owner auto-claim is
linked to the owner again under a new device id).

**Find flow.** Validate ownership → per-device rate limit (default 6/min) → reject if a
pending request already exists (`REQUEST_IN_PROGRESS`) → insert `location_requests`
(`pending`, `expires_at = now + 60 s`) → sign command → `send()` with `priority: high`,
`ttl: 60 s`, data-only, `collapse_key` = request id → return
`{request_id, expires_at, delivery}`. While a request is `pending`, another find for the
same device is refused with 429 `REQUEST_IN_PROGRESS` (per-device limiter default
6/min). The dashboard (web or owner app) polls `/location` every 1 s **only while the lookup it
started is `pending`**, and stops as soon as the request is `completed`, `failed` or `expired`
(bounded at `expires_at` + the 120 s grace + margin). That polling lives in the owner client,
never on the phone.

**Response flow.** Verify device signature → request exists, belongs to this device, is
`pending` → reject if `now > expires_at + 120 s` (`REQUEST_EXPIRED`) → insert
`device_locations` → mark request `completed` or `failed` with `error_code`. A device error
report marks the request `failed` and is returned to the dashboard verbatim. A retry after a
lost response (request already `completed`/`failed`) returns 200
`{status, duplicate: true}` without inserting a second location. Retention and the 30-day
request prune run in the same transaction as a successful insert.

## 5. Database (PostgreSQL)

`migrations/001_init.sql` is the source of truth. Summary:

- `users` — email (case-insensitive unique), bcrypt hash, `created_at`.
- `devices` — `installation_id` unique, `public_key` (SPKI b64), `fcm_token`,
  `token_updated_at`, hardware/OS metadata, `permissions` jsonb, `claim_code_hash` +
  expiry, `user_id` (null until claimed), `registration_status`
  (`pending_claim` | `active` | `revoked`), `last_seen_at`, `last_command_at`,
  `fcm_failure_count`.
- `location_requests` — prefixed id (`req_…`), `device_id`, status
  (`pending` | `completed` | `failed` | `expired`), `created_at`, `expires_at`,
  `completed_at`, `error_code`, `error_message`, `fcm_message_id`.
- `device_locations` — one row per completed lookup: coordinates, accuracy, provider,
  `is_cached`, optional altitude/speed/bearing, battery %, `captured_at`, `received_at`.
- `device_nonces` — `(device_id, nonce)` PK, `seen_at`; used rows older than 15 min are
  pruned opportunistically by `deviceAuth`.

Indexes: `devices(installation_id)`, `devices(user_id)`, `devices(fcm_token)`,
`location_requests(device_id, created_at desc)`, `device_locations(device_id, captured_at desc)`,
partial index on pending requests for expiry sweeps.

**Retention.** Only the last `LOCATION_HISTORY_LIMIT` (default 10) locations per device are
kept; older rows are deleted in the same transaction as the insert. Requests older than 30
days are pruned by a lazy sweep on write (no cron required). No breadcrumb trail, no
background history.

## 6. Android module map

```
app/src/main/java/dev/pocketfinder/
  PfConfig.kt            build-time config + tunables, no secrets
  Prefs.kt               SharedPreferences (ids, status, replay cache, pending uploads)
  DeviceKeys.kt          AndroidKeyStore EC P-256 keypair, signing, SPKI export
  Backend.kt             HttpURLConnection client, signed headers, JSON, error mapping
  Registrar.kt           idempotent enroll / token update / claim state / backoff retry
  RetryReceiver.kt       one-shot alarm handler (registration + queued uploads)
  FcmService.kt          onMessageReceived / onNewToken
  CommandVerifier.kt     canonical string + pinned ECDSA verify + replay cache
  LocationSessionService.kt  foreground service, 30 s bounded acquisition, upload, stop
  LocationAcquirer.kt    FLP primary, LocationManager fallback, best-fix selection
  Reporter.kt            builds signed success/failure payloads
  SetupActivity.kt       full-screen compass activity: top-right settings button (opens Android app settings), first-run permission prompt, auto-registration; no status/claim/result UI
  CompassView.kt         full-screen responsive magnetic compass dial (rotation vector / accel+mag, resumed UI only; never location)
```

No XML layouts, no AndroidX UI libraries, no Material, no Compose, no OkHttp, no
coroutines, no WorkManager, no native libraries. (AndroidX `core`/`annotation`/`lifecycle`
classes arrive transitively through `firebase-messaging` and `play-services-location`; they
are not used for app UI.) R8 full mode + resource shrinking are on for release.

The launcher label is **Compass**; the application id stays `dev.pocketfinder`. The app's whole UI
is `CompassView` centred on the screen, scaled from `min(width, height)` with a radius of 36% of
that side (72% diameter) so the dial stays circular, proportional and smaller than the screen in
portrait, landscape and on tablets; the only overlay is a 48 dp settings button in
the top-right (offset by system-bar/cutout insets) that opens
`Settings.ACTION_APPLICATION_DETAILS_SETTINGS` for the app. `CompassView` registers orientation
sensors from `SetupActivity.onResume` and unregisters in `onPause`, so it reads motion sensors only
while the screen is visible. `CompassView` samples at `SENSOR_DELAY_GAME` (~50 Hz, falling back to
`SENSOR_DELAY_UI` if refused), smooths with time-based exponential filters (45 ms azimuth,
90 ms accelerometer/magnetometer low-pass) so the feel does not depend on sensor rate, and reuses
preallocated `Path`/`RectF` objects plus a cached formatted heading (rebuilt only when the whole
degree changes) so `onDraw` creates no paths, rects or text strings unless the heading degree
changes. The app
theme (`AppTheme`, `res/values/styles.xml`) uses `#07101D` as window background to avoid a white
flash at launch. It is independent of the lookup path: `LocationSessionService`,
`LocationAcquirer`, `FcmService`, `Registrar` and `Reporter` do not reference it.

### Owner app module (`android/owner`, package `dev.pocketfinder.owner`)

A second, independent Android application — **PocketFinder Owner** (label `PocketFinder`) — is an
optional owner-side client. It does not share the agent's process, keys, FCM registration or
location code, and no owner credentials are placed in the agent APK.

```
owner/src/main/java/dev/pocketfinder/owner/
  OwnerActivity.kt   single-activity UI: auth screen + map-first dashboard, bottom panel,
                     device/add/settings/remove-device sheets, lifecycle hooks, back handling
  Net.kt             ApiClient on one background thread (HttpURLConnection + JSONObject, HTTPS
                     only), models for devices / requests / locations
  Theme.kt           dark palette, rounded/ripple helpers, GlowBackgroundView, PulseView,
                     brandBadge, avatarView, MaxHeightScrollView
  Errors.kt          error-code → human explanation map, ISO time/age formatting, 1 Hz Ticker
```

- **Rendering:** framework Views only (no Compose, no AndroidX UI, no OkHttp, no coroutines) and a
  platform `WebView` that loads the bundled `assets/owner_map.html` page using the **Google Maps
  JavaScript API** with the supplied key and light JSON style (`res/raw/map_style.json`, keeping
  nearby POI/shop labels and icons visible); the app's own overlay chrome stays dark. Marker
  and accuracy circle are Google Maps JS overlays driven from `OwnerActivity` with
  `evaluateJavascript`; the key is embedded in `BuildConfig.MAPS_API_KEY`, not a manifest
  meta-data entry. The WebView loads only the bundled map page, disables file/content access and
  mixed content, and blocks navigation away; no Google Play services or Play Services maps
  dependency is required. Top/bottom overlay insets are sent to the page: the map container ends
  above the bottom panel and the focused marker is shifted for the top bar.
  `usesCleartextTraffic="false"` and an `https://` URL check in `ApiClient` enforce HTTPS.
- **State:** `DeviceView` (device + latest request + latest location) mirrors
  `GET /api/devices/:id/location`. Marker and accuracy circle are drawn only when the latest
  request is `completed` and a location exists, and are hidden while a lookup is pending/failed.
  Freshness is recomputed from `captured_at` and `is_cached`; cached positions or positions from an
  older request are explicitly labelled. No location is fabricated or carried over as live.
- **Removal:** the device picker has a trash control per row; it opens a confirmation sheet
  (`Sheet.REMOVE`) and on confirm calls `DELETE /api/devices/:deviceId` through `ApiClient`.
  Success closes the sheet, removes the row locally, stops polling and clears the marker/selection
  if that device was selected (falling back to the next device or the empty state), refreshes
  the list from the server, and shows the backend error inline on failure; 401 returns to sign-in.
- **Polling:** only while a find request is `pending`, every 1 s with up to 10 transient
  network/5xx retries, generation-guarded against stale responses; stops on final status, 401
  (session expired), or at `expires_at` + grace + margin (then reloads authoritative state).
- **Session:** JWT + email in app-private `SharedPreferences("owner_session")`; a 401 clears it and
  shows the sign-in screen. Passwords are never stored.
- **Configuration:** `PF_BACKEND_URL` → `BuildConfig.OWNER_BACKEND_URL` (default
  `https://pocket-tracker-yk2f.onrender.com`); release signing reuses `android/keystore.properties`
  when present. `PF_GOOGLE_MAPS_API_KEY` (Gradle property or environment variable) →
  `BuildConfig.MAPS_API_KEY` (defaults to the supplied project key; also overridable with
  `-MapsKey`/`-PPF_GOOGLE_MAPS_API_KEY`). It must be allowed for the **Maps JavaScript API** (the
  same API as the dashboard); if API or HTTP-referrer restrictions are added to the key, verify
  they permit the WebView map page. It does not use `google-services.json` or
  `PF_COMMAND_PUBKEY_B64`.

## 7. Configuration knobs

Android (`gradle.properties` → `BuildConfig`): `PF_BACKEND_URL`, `PF_COMMAND_PUBKEY_B64`,
`PF_ACQUIRE_TIMEOUT_MS` (30000), `PF_TARGET_ACCURACY_M` (10), `PF_MAX_FIX_AGE_MS` (600000).
Overrides belong in `~/.gradle/gradle.properties`, never in the repo.

Backend (`.env`, see `backend/.env.example`): `PORT`, `TRUST_PROXY`, `DATABASE_URL`,
`JWT_SECRET`, `JWT_TTL_SECONDS` (43200), `COMMAND_KEY_FILE`, `COMMAND_SIGNING_KEY` or
`COMMAND_SIGNING_KEY_B64` (PKCS#8 PEM; default file `./keys/command-signing-key.pem`),
`FCM_SERVICE_ACCOUNT_FILE` (default `./keys/firebase-service-account.json`) or
`FCM_SERVICE_ACCOUNT_JSON`, `REGISTRATION_SECRET`, `AUTO_CLAIM_SINGLE_OWNER` (default `true`;
`OWNER_EMAIL` optional, otherwise the first account created is used), `OWNER_EMAIL`, `REQUEST_TTL_SECONDS` (60), `REQUEST_GRACE_SECONDS` (120),
`LOCATION_HISTORY_LIMIT` (10), `FIND_RATE_LIMIT_PER_MINUTE` (6), `DASHBOARD_DIST`,
`CORS_ORIGIN`, `RATE_LIMITS_ENABLED`.

Dashboard (`dashboard/.env`): `VITE_GOOGLE_MAPS_API_KEY` (optional; without it the
dashboard shows coordinates and map links instead of an embedded map).

Owner app (`android/owner/build.gradle.kts`): `PF_BACKEND_URL` → `BuildConfig` (default
`https://pocket-tracker-yk2f.onrender.com`, must be HTTPS), and `PF_GOOGLE_MAPS_API_KEY` →
`BuildConfig.MAPS_API_KEY` (Maps JavaScript API key for the WebView map page; defaults to the
project key supplied for this build, override with `-MapsKey`/`PF_GOOGLE_MAPS_API_KEY`). The light
basemap is rendered by Google Maps in a platform WebView while the app's own controls stay dark;
the device needs Android System WebView and internet, and the Cloud project needs the Maps
JavaScript API enabled for that key (not Google Play services).

## 8. Error codes (shared vocabulary)

- **Reported by the phone** (stored as `location_requests.error_code`, shown by dashboard):
  `PERMISSION_DENIED`, `BACKGROUND_PERMISSION_DENIED`, `LOCATION_DISABLED`,
  `LOCATION_TIMEOUT`, `LOCATION_UNAVAILABLE`, `FGS_BLOCKED`, `COMMAND_REJECTED`,
  `COMMAND_EXPIRED`, `COMMAND_REPLAY`, `CLOCK_SKEW`. The backend sanitises unknown codes
  to `DEVICE_ERROR`.
- **Emitted by the backend**: `BAD_REQUEST`, `UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`,
  `EMAIL_TAKEN`, `CLAIM_INVALID`, `DEVICE_NOT_FOUND`, `DEVICE_UNREACHABLE`, `PUSH_FAILED`,
  `REQUEST_NOT_FOUND`, `REQUEST_EXPIRED`, `REQUEST_IN_PROGRESS`, `RATE_LIMITED`,
  `PAYLOAD_TOO_LARGE`, `INTERNAL`, and `CLOCK_SKEW` (device request timestamp).
- **Local to the app/browser**: `NETWORK`, `CONFIG` (backend URL not HTTPS), `NOT_REGISTERED`.

The dashboard maps these to human sentences (`dashboard/src/errors.js`); the phone never
invents a coordinate it does not have.
