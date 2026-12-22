# PocketFinder — Firebase & Google Maps setup

PocketFinder uses Firebase for exactly one thing: delivering **high-priority, data-only FCM
messages** to wake the phone. It does **not** use Firebase Auth, Realtime Database, Firestore,
Analytics or Crashlytics. The dashboard optionally uses the Google Maps JavaScript API.

`android/app/google-services.json` in this working copy is the real Firebase config for project
`pocket-tracker-519ab` (Android app `dev.pocketfinder`). If you start from a fresh clone without it
(or the placeholder version), replace it with your own project's file and rebuild; the app
compiles with either, but FCM cannot obtain a token until the config matches your Firebase project.

## 1. Firebase project and Android app

1. Go to <https://console.firebase.google.com> → **Add project** (Analytics optional; you can
   disable it).
2. In the project, **Add app → Android**:
   - Android package name: `dev.pocketfinder` (must match `applicationId` in
     `android/app/build.gradle.kts` unless you change both).
   - Debug signing certificate SHA-1 (optional for FCM, needed if you later add Google Sign-In or
     other Google APIs): get it with
     `keytool -list -v -keystore %USERPROFILE%\.android\debug.keystore -alias androiddebugkey -storepass android -keypass android`
     or from Android Studio's Gradle **signingReport** task. Add your release keystore SHA-1 too.
3. Download `google-services.json` and save it to `android/app/google-services.json`
   (overwrite whatever is there).
4. **Cloud Messaging API (V1)** must be enabled. New Firebase projects enable it automatically;
   if the console shows it disabled under *Project settings → Cloud Messaging*, enable it (this
   links the FCM v1 API in the Google Cloud project).
5. Do not add `firebase-auth`, `firebase-firestore`, `firebase-analytics` etc. to Gradle. The
   backend uses the Admin SDK only for `messaging().send()`.

### Restricting the Android API key

`google-services.json` contains an Android API key. Firebase restricts it to Android apps with
your package name and SHA-1 fingerprints (set under *Project settings → Your apps* and in Google
Cloud Console → *APIs & Services → Credentials → Android key*). Restrict or rotate it if it has
been shared. The key is not a backend secret, but an unrestricted key can be abused against other
Google APIs enabled on the project. Keep only the *Firebase Cloud Messaging API* enabled.

## 2. Backend service account (keep secret)

1. Firebase Console → ⚙ **Project settings → Service accounts → Generate new private key**.
2. Save the JSON file as `backend/keys/firebase-service-account.json`.
   - `backend/.gitignore` ignores `keys/`, `*.pem` and `.env`; never commit it.
   - Alternatives: set `FCM_SERVICE_ACCOUNT_FILE=/path/to.json` or put the JSON on one line in
     `FCM_SERVICE_ACCOUNT_JSON`.
   - On a server, restrict file permissions (`chmod 600`), or use a Workload Identity / metadata
     credential in production by adapting `backend/src/services/fcm.js`.
3. The service account needs the **Firebase Cloud Messaging API** permission; the default
   *Firebase Admin SDK Administrator Service Agent* role includes it.
4. Without this file the backend still starts; `/healthz` reports `fcm: "not_configured"` and
   every `Find my phone` attempt returns `502 PUSH_FAILED` instead of crashing.

The service account can push messages to tokens in your project, but it **cannot** forge a valid
command: commands are ECDSA-signed with the backend's separate command-signing key
(`npm run keygen`), and devices reject anything else.

## 3. Verify FCM delivery end-to-end

You cannot use the Firebase console's "Send test message" composer to test Compass, because
the console sends a notification message without the required ECDSA `sig` field — the phone
ignores it. Use the real path:

1. Backend configured with service account, command key and `PF_COMMAND_PUBKEY_B64` in the APK
   (`BUILD.md`).
2. Phone online with Google Play services, app opened once → registration and token refresh
   happen automatically in the background (the 1.0.6+ screen shows only the compass). On a
   single-owner backend the phone is already listed under Devices; manual claim mode would need
   the code from device prefs, since the minimal screen no longer displays it.
3. Open the dashboard (and link the phone with its code only if the backend has
   `AUTO_CLAIM_SINGLE_OWNER=false`), then press **Find my phone** while the phone screen is off.
4. Expected: the phone shows a low-importance notification while it acquires a fix (up to ~30 s),
   uploads, and the dashboard shows the location with accuracy and age. The request in the
   database goes `pending → completed` (or `failed` with an error code such as `LOCATION_TIMEOUT`).

Troubleshooting quick reference:

| Symptom | Likely cause |
| --- | --- |
| Request fails with `DEVICE_UNREACHABLE` and dashboard shows "Push not ready" | The FCM token was cleared after an invalid-token error. Open Compass on the phone to refresh it. |
| Lookup ends `expired` with no device response | Phone offline / powered off / Airplane mode, FCM restricted by OEM battery management, app force-stopped, or `PF_COMMAND_PUBKEY_B64` doesn't match the backend's `keys/command-signing-key.pem`. |
| Request ends `failed` with `COMMAND_REJECTED` | Public key mismatch between the APK and backend key. Rebuild the APK with the value printed by `npm run keygen` or the current public key. |
| `CLOCK_SKEW` | Phone clock differs from server clock by more than 60 s (command) or 120 s (device request). Enable automatic time on the phone/server. |
| `FGS_BLOCKED` / `BACKGROUND_PERMISSION_DENIED` | Android denied the foreground service start or the app lacks "Allow all the time" background location (Android 10+), or a vendor battery policy killed background work. See `COMPATIBILITY.md`. |
| `LOCATION_TIMEOUT` | Indoor/no-signal environment; no fresh fix with ≤10 m accuracy reached in time and no acceptable recent fix was available. |
| `PERMISSION_DENIED` after app update/reinstall | Location permission not granted; open Compass on the phone and follow the prompt. |

## 4. Google Maps (dashboard only, optional)

1. In Google Cloud Console create (or reuse) a project and enable **Maps JavaScript API**.
   Billing must be enabled for Maps Platform, even within the free monthly tier.
2. Create an API key restricted to **HTTP referrers** of your dashboard host (e.g.
   `https://pocketfinder.example.com/*`, `http://localhost:5173/*` for local dev) and to
   **Maps JavaScript API** only.
3. Put it in `dashboard/.env`:

   ```
   VITE_GOOGLE_MAPS_API_KEY=AIza...
   ```

   and rebuild the dashboard (`npm run build`). Restrict by referrer, not by IP; the key is visible
   in the browser by design.
4. Without a key the dashboard shows the coordinates with links to Google Maps / OpenStreetMap
   instead of an embedded map. No other feature depends on Maps.

## 5. Checklist

- [ ] `android/app/google-services.json` replaced with real project file (package `dev.pocketfinder`)
- [ ] Android API key restricted to `dev.pocketfinder` + signing SHA-1s; only FCM API enabled
- [ ] `backend/keys/firebase-service-account.json` created, permissions locked, not committed
- [ ] `backend/keys/command-signing-key.pem` generated with `npm run keygen` (or rotated)
- [ ] `PF_COMMAND_PUBKEY_B64` in `android/gradle.properties` (or `~/.gradle/gradle.properties`)
      matches the backend key; APK rebuilt afterwards
- [ ] `PF_BACKEND_URL` in the APK points to your HTTPS backend (no trailing slash needed)
- [ ] `JWT_SECRET` (≥ 24 random chars) and either `REGISTRATION_SECRET` or closed registration
- [ ] Optional: `VITE_GOOGLE_MAPS_API_KEY` in `dashboard/.env`, restricted by referrer
- [ ] End-to-end lookup verified with the phone screen off
