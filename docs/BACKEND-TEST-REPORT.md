# PocketFinder — Backend Test & Micro-benchmark Report

All results below were produced by running the code in this repository on the date shown. Raw
output is stored in [`docs/evidence/backend-test-output.txt`](evidence/backend-test-output.txt)
and [`docs/evidence/backend-benchmark-output.txt`](evidence/backend-benchmark-output.txt).

## 1. Environment

| Item | Value |
| --- | --- |
| Date (UTC) | 2026-12-21 (micro-benchmark); 2026-12-23 (19-test suite re-run after adding the device-removal test) |
| Machine | 11th Gen Intel Core i5-11300H, 8 logical CPUs, 7.8 GiB RAM |
| OS | Windows (NT 10.0.26300), PowerShell 7 (`pwsh`) |
| Node / npm | v24.11.1 / 11.6.2 |
| Database | PostgreSQL 19.0, real server started by the `embedded-postgres@19.0.0-beta.20` devDependency on a loopback port with a throwaway data directory |
| Firebase | **not contacted** — tests inject a fake FCM transport that records messages and can fail on demand |
| Clock | injected into the app (`now`), so expiry/replay/timeout tests are deterministic and fast |

## 2. How to reproduce

```powershell
cd backend
npm install
npm test                      # node --test --test-concurrency=1 test/api.test.js
# or, from the repository root (avoids a Windows PowerShell pipe hang caused by the
# postgres child process inheriting a piped stdout handle):
pwsh -File scripts/run-backend-tests.ps1 -Reporter tap
```

`embedded-postgres` downloads the PostgreSQL binaries on first install. If your network blocks
that, point `backend/test/helpers.js` at any PostgreSQL 13+ instance instead.

## 3. Result: 19 / 19 tests pass

Run of `node --test --test-concurrency=1 --test-reporter=tap test/api.test.js`:

```
1..1
# tests 19
# suites 1
# pass 19
# fail 0
# cancelled 0
# skipped 0
# todo 0
# duration_ms 11390.1253
```

The suite starts the real Express app over loopback HTTP against the real migrated PostgreSQL
schema. The simulated Android device (`DeviceSim` in `test/helpers.js`) generates a real EC P-256
keypair and signs every enrollment proof, request and response using the same canonical strings
(`PFENROLL1`, `PFREQ1`, `PFCMD1`), DER signatures and headers as the Kotlin client.

| # | Test | What it proves |
| --- | --- | --- |
| 1 | reports health without leaking configuration | `/healthz` returns only `{ok, fcm}` |
| 2 | rejects malformed JSON and unknown routes cleanly | 400 `BAD_REQUEST` / 404 `NOT_FOUND` envelopes |
| 3 | guards every sensitive endpoint with authentication | all owner routes (including `DELETE /api/devices/:deviceId`), device routes and `/api/auth/me` return 401 without JWT/device signature |
| 4 | bootstraps the first owner account, then closes open registration | first user can register, second is refused (403), short password rejected (400) |
| 5 | logs in with case-insensitive email and rejects wrong passwords | bcrypt check, timing-equalised unknown-email path, JWT works on `/api/auth/me` |
| 6 | enrolls a device once and rotates the claim code without duplicating it | idempotent registration by `installation_id`, proof-of-possession required, same key reissues a fresh code, different key rotates the key (`key_rotated: true`) |
| 7 | requires the correct claim code and binds the device to one owner | wrong/malformed code rejected; valid code binds device; code single-use; responses never leak FCM token or public key; device sees `claimed: true` |
| 8 | refuses cross-owner access | another account lists zero devices and gets 404 `DEVICE_NOT_FOUND` on delete/find/location/status of a device it does not own; no push is sent |
| 9 | authenticates device requests with ECDSA, rejects replays, and updates tokens | valid signed `PUT /token` works; wrong key → 401; reused nonce → 401; stale timestamp → 401 `CLOCK_SKEW`; body tampering → 401; DB keeps the legitimate token |
| 10 | sends a signed, high-priority, data-only FCM command and rate limits lookups | `POST /find` → 202; FCM payload has no `notification`, `android.priority=high`, `ttl=60000`, `collapseKey=request_id`, exactly 8 string data fields; signature verifies with backend public key and breaks on tamper; concurrent pending lookup → 429 `REQUEST_IN_PROGRESS`; limiter → 429 `RATE_LIMITED`; rejected lookups send no push |
| 11 | records a signed failure report from the device and shows it to the owner | error report marks request `failed` with code/message; `/location` returns it; `/status` contains no coordinates |
| 12 | stores a fresh location, flags cached fixes, and is idempotent on retries | signed `POST /location-response` completes request; all fields persisted; repeat upload returns `{status:'completed', duplicate:true}` and does not insert a second row |
| 13 | rejects late results after the request and grace period expire | upload after `expires_at + grace` → 410 `REQUEST_EXPIRED`; request marked `expired`; older location is not misattributed to the expired request |
| 14 | validates response payloads strictly | `device_id` mismatch → 403; both/neither of location+error → 400; unknown request → 404; latitude 91 → 400; future timestamp → 400; >24 h old timestamp → 400; cached fix accepted, flagged, timestamp preserved, and does not displace a fresher fix as "latest" |
| 15 | retains only the configured number of fixes per device | with `LOCATION_HISTORY_LIMIT=3`, 4 completed lookups leave 3 rows; `/location` returns the newest |
| 16 | handles invalid FCM tokens, marks the device unreachable, and recovers on token update | `messaging/registration-token-not-registered` → 409 `DEVICE_UNREACHABLE`, token cleared, failure count incremented, request failed with `DEVICE_UNREACHABLE`; next find → 409; signed token refresh restores lookups |
| 17 | supports single-owner auto-claim and clears ownership when the device key rotates | with `AUTO_CLAIM_SINGLE_OWNER=true` + `OWNER_EMAIL`, new device is bound immediately with no claim code; a different key for the same `installation_id` loses ownership, gets a new claim code, old key is rejected; re-claim restores access for the new key only |
| 18 | auto-binds new devices to the first account by default when `OWNER_EMAIL` is unset | with `AUTO_CLAIM_SINGLE_OWNER=true` and no `OWNER_EMAIL`, a newly enrolled device is bound to the first account created (`claimed: true`, `registration_status: active`, no claim code), appears in the owner's device list, and passes signed `/api/devices/me` |
| 19 | removes an owned device, its history and its access | owner `DELETE /api/devices/:id` returns `{ok:true, device_id}`; device disappears from the list and location/status/find return 404 `DEVICE_NOT_FOUND`; its signed `/api/devices/me` returns 401; `devices`, `location_requests`, `device_locations` and `device_nonces` rows are all gone; repeat delete returns 404; the same installation can re-enroll as a fresh unclaimed device |

## 4. Backend micro-benchmark (measured, synthetic)

`cd backend && npm run bench` (`bench/micro.js`, same loopback environment as above: one Node
process, embedded PostgreSQL on the same machine, `fetch` over 127.0.0.1, fake FCM, clock advanced
between lookups). 20 warm-up calls precede each measurement; figures are wall-clock per HTTP
request, including client-side ECDSA signing for device requests.

| Scenario | n | mean | p50 | p95 | p99 | max | throughput |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A. Signed device request `GET /api/devices/me` (client ECDSA sign + server verify + nonce insert) | 300 | 3.40 ms | 2.75 ms | 6.65 ms | 10.79 ms | 49.84 ms | 294 req/s |
| B. Owner JWT `GET /api/devices` | 300 | 1.43 ms | 1.14 ms | 3.34 ms | 5.10 ms | 6.35 ms | 697 req/s |
| C. `POST /api/devices/location-response` (transaction: lock request, insert location, complete, prune) | 100 | 6.44 ms | 5.63 ms | 10.28 ms | 13.95 ms | 19.79 ms | 155 req/s |
| D. Full lookup cycle: `POST /:id/find` (sign + fake push + insert) + upload | 100 | 11.58 ms | 10.20 ms | 18.74 ms | 23.42 ms | 23.86 ms | 86 cycles/s |

**Caveats.**
- These are sequential, single-client, loopback numbers on a laptop. They are **not** a capacity
  plan: real lookups are limited by FCM delivery and by the phone (seconds), not by the backend.
- Real FCM network calls, TLS termination, and internet latency are excluded.
- No concurrency/load test was run.

## 5. What was NOT tested here

| Area | Status | How to verify |
| --- | --- | --- |
| Real Firebase Cloud Messaging delivery (high-priority, device asleep) | **Not tested** — no Firebase project/service account in this environment | `docs/FIREBASE-SETUP.md` + `docs/BENCHMARKING.md` |
| Kotlin client against this backend (Keystore key generation, JWS/ECDSA DER interop, HTTP stack) | **Not tested on a device/emulator** — no Android device available. The Node tests verify the same canonical strings and DER P-256 signatures the Kotlin code produces, and the Kotlin code compiled and passed R8, but runtime interop must be confirmed on a phone | Install APK, open app, confirm auto-linked, find |
| TLS / reverse proxy configuration | Not tested | `docs/BUILD.md` |
| Real FCM error variations beyond the three invalid-token codes | Not tested | Logs when running with real credentials |
| `scripts/create-user.js`, `scripts/keygen.js` | `keygen.js` was executed once successfully (key file written, public key printed) and the generated `keys/` directory deleted; `create-user.js` was not executed (same bcrypt/DB calls as the tested register route) | Run as documented in `BUILD.md` |
