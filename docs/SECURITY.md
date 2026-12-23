# PocketFinder — Security Notes

This document describes what PocketFinder protects, how, and what it does **not** protect against.
It matches the code in this repository; where a control is operational (deployment/TLS/Play
Console settings) that is stated explicitly.

## 1. Assets

| Asset | Where it lives | Sensitivity |
| --- | --- | --- |
| Last known location + lookup history | PostgreSQL (`device_locations`, `location_requests`) | High — personal location |
| Backend command-signing private key (EC P-256) | Server filesystem (`keys/command-signing-key.pem`) or env; never in the APK | Critical — forges `FIND_DEVICE` commands |
| Device identity private key (EC P-256) | Android Keystore on the phone (non-exportable) | High — impersonates the device |
| Owner password hash (bcrypt cost 11) / JWT secret | PostgreSQL / server env | High |
| FCM service account JSON | Server filesystem (`keys/firebase-service-account.json`) or env | High — can send pushes to any token in the project |
| FCM registration token | Stored in `devices.fcm_token`, delivered only to Firebase | Treated as a **routing address, not a credential** |
| Claim code (8 chars) | Returned only by enrollment/status calls while unclaimed (not displayed by the minimal 1.0.6+ UI; stored in app-private prefs); server stores only SHA-256 hash, 15 min TTL | Medium - links a device to an owner |

Secrets never appear in API responses: `serializeDevice()` omits `public_key`, `fcm_token`,
`claim_code_hash` and `installation_id`. Device endpoints that return errors do not echo request
headers or tokens.

## 2. Threat model

| Attacker | Goal | Mitigation |
| --- | --- | --- |
| Network attacker (passive/active) | read location, inject commands | HTTPS only: the app rejects non-`https://` backend URLs (`CONFIG` error), `android:usesCleartextTraffic="false"`, commands are ECDSA-signed, device requests are ECDSA-signed over method+path+body hash, all secrets travel in headers/body over TLS. No certificate pinning is implemented (see §7). |
| Random internet user | query devices, trigger lookups, claim or remove devices | All owner endpoints require a JWT (`/api/auth/*` issues it). Wrong password → 401. Cross-owner access (including `DELETE /api/devices/:deviceId`) → 404 `DEVICE_NOT_FOUND`. Claiming with a code requires a JWT **and** a valid unexpired claim code. With the default single-owner auto-claim, enrollment itself binds a new device to the owner account (see §4) — IP rate limits on enrollment (60/15 min) limit abuse. Registration is closed after the first owner unless `REGISTRATION_SECRET` is set. |
| Malicious FCM sender / compromised push channel | make phones report location | Commands must carry a valid signature from the backend command key (`CommandVerifier`), match `device_id`, be `FIND_DEVICE`, v1, within `[issued_at − 60 s, expires_at]`, with lifetime ≤ 300 s, and have an unseen `request_id`/`nonce` (replay cache in `Prefs`). Anything else is rejected with **no** location acquisition. FCM payloads contain no secrets. |
| Replay of a captured device request | submit a location twice / forge | `PFREQ1` covers method, path, device id, millisecond timestamp, nonce and SHA-256 of the raw body; timestamp window ±120 s; each `(device_id, nonce)` is inserted once in `device_nonces` (replay → 401). The signed path is the full request path without query string (`req.originalUrl.split('?')[0]`). |
| Replay of a captured push | re-trigger acquisition | `request_id`/`nonce` replay cache on the phone (`Prefs.markSeen`) + command expiry + server marks the request completed so `/location-response` is idempotent rather than creating new rows. |
| Thief / finder of the phone | obtain its location or claim it | The device key is non-exportable; no endpoint lets a device request locations of others. Claim codes are single-use and expire after 15 min; after key rotation ownership is cleared when auto-claim is off. With auto-claim on (default), any newly enrolling device joins the single owner account automatically — see §4 for that trade-off. |
| Malicious app on the same phone | read pending locations / keys | Private key is in Android Keystore; pending uploads and state are in app-private SharedPreferences (no `allowBackup`: `android:allowBackup="false"`). |
| Compromised backend/DB | forge commands, read data | Out of scope to fully prevent. DB compromise reveals stored locations and tokens; signing key is a separate file/env var so DB-only compromise does not yield the command key. |
| Abuse / DoS | spam lookups, fill storage | Per-device lookup rate limit (default 6/min) implemented by `createRateLimiter`, rejection while a lookup is pending (`REQUEST_IN_PROGRESS`), FCM `ttl` = 60 s, per-IP limiter on login (20/15 min), register (10/15 min), device enrollment (60/15 min), claim (30/15 min), location history trimmed to `LOCATION_HISTORY_LIMIT` (10) per device and requests older than 30 days pruned on write. |

## 3. Cryptographic design

| Purpose | Algorithm | Canonical input |
| --- | --- | --- |
| Backend → device command | ECDSA P-256 / SHA-256, ASN.1 DER, base64url | `PFCMD1\n{command}\n{request_id}\n{device_id}\n{issued_at}\n{expires_at}\n{nonce}` |
| Device → backend request | ECDSA P-256 / SHA-256, DER, base64url | `PFREQ1\n{METHOD}\n{PATH}\n{device_id}\n{timestamp_ms}\n{nonce}\n{sha256_hex(raw_body)}` |
| Enrollment proof-of-possession | ECDSA P-256 / SHA-256, DER, base64url | `PFENROLL1\n{installation_id}\n{public_key_b64}\n{timestamp_ms}` |
| Claim code storage | SHA-256 hex of the normalized code | 8 chars from `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` (32 symbols, no 0/O/1/I) → 40 bits of entropy |
| Owner passwords | bcrypt, cost 11 | timing-equalised against a dummy hash for unknown emails |
| Dashboard sessions | JWT HS256, `iss=pocketfinder`, `aud=pocketfinder-dashboard`, `sub=<user id>`, TTL 12 h (`JWT_TTL_SECONDS`) | secret must be ≥ 24 chars, `loadConfig` refuses to start otherwise |

Design choices:

- **P-256 rather than Ed25519** because Android Keystore on API 26–32 cannot be relied on for
  Ed25519; EC P-256 signing is available from API 23 and works with `Signature("SHA256withECDSA")`.
- **No long-lived bearer secret on the phone.** Every device request is freshly signed (nonce +
  timestamp), so exfiltrating app storage does not reveal a reusable credential; the key itself
  cannot be exported from Keystore.
- **The backend signs commands** rather than the phone trusting "a push arrived". FCM credentials
  leaking to a third party would not let them command devices.
- **Key rotation.** Re-registering the same `installation_id` with a different public key replaces
  the key and clears the old key's access immediately (covered by test 17). With auto-claim on
  (default) the device is re-bound to the owner account; with `AUTO_CLAIM_SINGLE_OWNER=false`
  ownership is cleared and a fresh claim code is required.
- **Enrollment is proof-of-possession, not identity.** Anyone can enroll a *new* device. With
  `AUTO_CLAIM_SINGLE_OWNER=false` that only creates an unclaimed row the owner never sees unless
  its claim code is entered. With the default auto-claim on, it is attached to the owner account
  immediately — see the risk note in §4.

## 4. Ownership and claim flow

1. As soon as the app opens (no permission prompt first) it generates the Keystore key and calls
   `POST /api/devices/register`. By default (`AUTO_CLAIM_SINGLE_OWNER=true`) and when an owner
   account exists, the device is created as `active` bound to that owner in the same request — no
   claim code step. The owner account is `OWNER_EMAIL` if set, otherwise the first account created.
2. With `AUTO_CLAIM_SINGLE_OWNER=false` (or before any owner account exists) the device starts as
   `pending_claim` with an 8-char code valid 15 minutes (hash stored, not plaintext). The owner
   signs in to the dashboard and posts the code to `POST /api/devices/claim`; it is matched by hash
   with `claim_code_expires_at > now` and `user_id IS NULL`, then cleared.
3. Only the owner (`devices.user_id = req.user.id`) can list, find, read, or remove that device.
4. The owner can hard-delete an owned device via `DELETE /api/devices/:deviceId` (owner JWT and
   `user_id` scope; unknown, revoked, or another owner's id → 404 `DEVICE_NOT_FOUND`). Foreign
   keys cascade to its `location_requests`, `device_locations` and `device_nonces`, erasing stored
   history and making old device signatures fail. The phone is not contacted or wiped; with
   auto-claim on, opening Compass again re-enrolls it under a new device id.

Operational flags and their risks:

- `REGISTRATION_SECRET` — when set, `POST /api/auth/register` requires it. When unset, only the
  first account can be created and later attempts get 403. **Use a long random secret** if the
  backend is reachable from the internet after the first account exists, or keep registration closed.
- `AUTO_CLAIM_SINGLE_OWNER` (default `true`) + optional `OWNER_EMAIL` — any device that registers
  while this is on is immediately bound to the owner account without a claim code. That is
  zero-touch for a personal setup, but it also means **anyone who can reach
  `POST /api/devices/register` can attach a device (and report fabricated locations) to the owner's
  account**. It cannot read the owner's other devices' locations, but it can pollute the device
  list and inject fake results. Set `AUTO_CLAIM_SINGLE_OWNER=false` to require claim codes; turn it
  off if the backend is shared or you do not control who can reach it.

## 5. Device-side security notes

- `PF_BACKEND_URL` and `PF_COMMAND_PUBKEY_B64` are compile-time `BuildConfig` values. A wrong
  public key makes every command fail with `COMMAND_REJECTED`; there is no runtime key override.
- The release build is minified with R8 and not debuggable; keep it that way.
- `android:exported="true"` is set only on the launcher `SetupActivity` (and implied by Firebase's
  own manifest entries). `FcmService`, `LocationSessionService` and `RetryReceiver` are not
  exported.
- The foreground service notification is intentionally low-importance/silent (`pf_locate`
  channel); it is visible while a lookup is active and disappears when the service stops. Android
  13+ may suppress it if notification permission was denied, but the foreground service itself
  still runs.
- The app logs nothing (no `Log.*` calls containing locations, tokens or request data).
- Pending uploads (max 3, 15-min TTL) hold location JSON in app-private storage until delivered.

## 6. Data retention and privacy

- Only the newest `LOCATION_HISTORY_LIMIT` (default **10**) location rows per device are kept;
  older rows are deleted in the same transaction as a new upload.
- Removing a device deletes its row and all of its requests, stored locations and nonces
  immediately via foreign-key cascade (no tombstone or breadcrumb trail is kept).
- Location requests older than 30 days are deleted lazily on successful upload.
- Request nonces are pruned opportunistically after 15 minutes.
- Nothing is stored on the phone beyond the last result summary (internal prefs; not shown in the
  1.0.6+ UI), the claim code while unclaimed, the replay cache for unexpired commands, and up to
  3 pending uploads.
- Backups are disabled (`allowBackup="false"`), so Android cloud backup does not copy app state.

## 7. Known limitations and recommendations

- **No certificate pinning.** The app trusts the system CA store. Pinning the backend certificate
  would harden against a user-installed/compromised CA but adds operational risk; if you need it,
  add a `network_security_config.xml` limited to your backend host.
- **JWT in `localStorage`.** The dashboard stores the session token in `localStorage`, so any XSS
  on the dashboard origin could read it. The dashboard renders only React-escaped text and loads
  one third-party script (Google Maps), and `helmet` is enabled with `contentSecurityPolicy: false`
  to allow Maps. For internet-facing deployments put the dashboard behind a reverse proxy with a
  strict CSP and consider a short `JWT_TTL_SECONDS`. There is no token revocation list; logging out
  only deletes the browser copy (the JWT stays valid until expiry if stolen).
- **Helmet CSP disabled** in Express for the same reason (Google Maps + Vite-built inline chunks).
  Set CSP at the reverse proxy.
- **Rate limiting is in-memory** (`express-rate-limit` + `createRateLimiter`) except the durable
  device-nonce replay table. With multiple backend instances, per-process limits are per instance.
  Behind a reverse proxy set `TRUST_PROXY=true` so client IPs are read from `X-Forwarded-For`
  correctly, and make sure the proxy overwrites that header.
- **`RATE_LIMITS_ENABLED=false`** exists for tests only; never disable it in production.
- **Open registration / open enrollment DoS.** Even with the IP limiter, an attacker rotating IPs
  can create rows via `/api/auth/register` (only before the first user exists, or with the
  registration secret) or `/api/devices/register` (anyone can enroll a new `installation_id`).
  Unclaimed devices accumulate in the DB and are never listed to any owner; they are only visible
  by ID and cannot affect owned devices. Apply a WAF/firewall or disable public enrollment if this
  matters to you.
- **No multi-factor authentication** on owner accounts; rely on a long unique password.
- **Real FCM delivery is unverified on hardware.** The APK now embeds a real
  `google-services.json` (project `pocket-tracker-519ab`) and
  `PF_BACKEND_URL=https://pocket-tracker-yk2f.onrender.com`, and was built and signature-checked
  successfully. It has not been installed on a physical device/emulator, so registration, token
  retrieval, push wake-up and the Render deployment's database connectivity still need to be
  confirmed on hardware (`FIREBASE-SETUP.md`, `BUILD.md`). The release signing key was generated
  locally and lives in `keystore/pocketfinder-release.jks` (gitignored) — back it up, because
  updates must be signed with the same key. Never commit the keystore, `keystore.properties` or
  the backend keys.
- **Google Maps API key** (`VITE_GOOGLE_MAPS_API_KEY`) is embedded in the dashboard JavaScript by
  design; restrict it in Google Cloud Console to your dashboard HTTP referrers and to the Maps
  JavaScript API only.
- **FCM service account JSON** can send pushes to any device in your Firebase project, but without
  the backend command-signing key those pushes are rejected by the app.
- **Physical device security.** A person holding an unlocked phone can open Compass and see the
  compass dial and the settings button; the minimal 1.0.6+ UI displays no location results, claim
  codes or account details. While the app stays installed with permissions granted, the owner can
  still locate the phone, so lock it and remove the device from the device picker in the
  PocketFinder Owner app if it is lost. Removal is server-side only (it does not wipe or disable
  the Compass install), and with auto-claim on a phone that opens Compass again re-enrolls as a
  fresh device; the web dashboard has no delete control yet.
- **Motion sensors are used only by the foreground compass UI.** `CompassView` reads the
  orientation sensors (`TYPE_ROTATION_VECTOR`, or accelerometer + magnetometer fallback) strictly
  between `SetupActivity.onResume` and `onPause` to rotate the dial. It stores no sensor data and
  has no connection to the location lookup path or background services.
