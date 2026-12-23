# PocketFinder — APK Size Report

**Everything in this report is a measurement** taken from a real release build produced in this
repository. No figure here is an estimate or a guess. Command transcript:
[`docs/evidence/apk-measurement.txt`](evidence/apk-measurement.txt) (regenerate with
`pwsh scripts/measure-apk.ps1`).

## 1. Build under test

| Item | Value |
| --- | --- |
| Artifact | `dist/Compass-1.0.8.apk` (copy of `android/app/build/outputs/apk/release/app-release.apk`) |
| Built by | `android/gradlew.ps1` → Gradle 8.13, AGP 8.13.2, Kotlin 2.2.21, JDK 21 (bootstrapped toolchain) |
| Variant | `release`: `isMinifyEnabled = true` (R8), `isShrinkResources = true`, `isDebuggable = false` |
| SDK | `minSdk 26`, `targetSdk 36`, `compileSdk 36` |
| Dependencies | `firebase-messaging:24.1.2`, `play-services-location:21.4.0` (plus their transitive Play Services / Firebase / AndroidX-core artifacts) |
| Firebase config | Real `android/app/google-services.json`: project `pocket-tracker-519ab`, project number `122262418497`, Android app `1:122262418497:android:91e4cc13f10a7fffda02c0`, package `dev.pocketfinder` |
| Backend URL | `PF_BACKEND_URL=https://pocket-tracker-yk2f.onrender.com` (baked into `BuildConfig`, present in `classes.dex`) |
| Command public key | Generated for this build (`PF_COMMAND_PUBKEY_B64` in `android/gradle.properties`); matching private key is `backend/keys/command-signing-key.pem` |
| Signing | **release key** generated for this project (`CN=PocketFinder, O=PocketFinder, C=IN`, `keystore/pocketfinder-release.jks` + `android/keystore.properties`, both gitignored). Certificate SHA-256 `418554bd174de2a1b533962c9583aab93e83b2530966732ce69f7c6b4f67006b`. `apksigner verify` reports v2 scheme verified (`v1`, `v3`, `v3.1`, `v4` false). |
| Version | `versionCode 9`, `versionName 1.0.8` (compass smoothness pass: ~50 Hz game-rate sensors, time-based smoothing, zero-allocation onDraw, cached heading text, dark launch theme; location, FCM and registration code unchanged) |
| APK SHA-256 | `3ca8a1b5f9dcf7c230c276c98cf2765c025c06b401e74ad0b956da784b5950cb` |
| Measurement date | 2026-12-22 (eleventh build, signed with the release key, real Firebase config + Render backend URL; earlier builds: 386,219 B debug placeholder, 386,411 B release placeholder, 386,427 B real-config v1.0.0, 386,415 B v1.0.1 upload fix, 386,559 B v1.0.2 fast-finish tiers, 386,419 B v1.0.3 accuracy-first, 386,507 B v1.0.4 auto-link, 390,967 B v1.0.5 Compass UI, 388,259 B v1.0.6 minimal full-screen UI, 388,279 B v1.0.7 smaller dial) |

## 2. Headline numbers (measured)

| Metric | Bytes | Human |
| --- | --- | --- |
| APK file size (`apkanalyzer apk file-size`, file length) | **388,579** | **379.5 KiB (0.37 MiB)** |
| Estimated download size over the wire (`apkanalyzer apk download-size`) | **274,682** | **268.2 KiB** |
| Sum of ZIP entry compressed sizes | 378,445 | 369.6 KiB |
| Sum of ZIP entry uncompressed sizes | 637,052 | 622.1 KiB |
| ZIP entries | 53 | — |
| DEX files (`apkanalyzer dex list`) | 1 (`classes.dex`) | 455,532 B uncompressed / 217,704 B stored |
| DEX references (`apkanalyzer dex references`) | 3,448 | `classes.dex	3448` |
| Native libraries (`lib/`) | none | 0 B |
| Assets (`assets/`) | none | 0 B |

> `apkanalyzer download-size` is the Android tooling's estimate of the compressed transfer size
> (Play-style delivery); the surrounding file-size numbers are exact byte counts.

## 3. Where the bytes are (ZIP entry breakdown)

| Category | Files | Compressed (B) | Uncompressed (B) | Share of APK |
| --- | ---: | ---: | ---: | ---: |
| `classes.dex` | 1 | 217,704 | 455,532 | 56.0% |
| `resources.arsc` (stored uncompressed) | 1 | 143,772 | 143,772 | 37.0% |
| `res/*` (compiled resources, mostly library drawables/xml) | 32 | 10,261 | 18,184 | 2.6% |
| `other` (protobuf descriptors, `*.properties`, `kotlin-tooling-metadata.json`) | 16 | 3,927 | 7,849 | 1.0% |
| `AndroidManifest.xml` | 1 | 2,680 | 11,612 | 0.7% |
| `META-INF/*` (signature block files) | 2 | 101 | 103 | 0.03% |
| `lib/*`, `assets/*` | 0 | 0 | 0 | 0% |
| **Total entries** | **53** | **378,445** | **637,052** | 100% |

Largest individual entries (compressed bytes): `classes.dex` 217,704 · `resources.arsc` 143,772 ·
`AndroidManifest.xml` 2,680 · `client_analytics.proto` 1,367 · `messaging_event.proto` 1,127 ·
`res/xN.xml` 786 · `res/CN.xml` 706 · `res/ZI.png` 681 · `res/Qr.xml` 656 · `res/a0.xml` 536.

(The 388,579 B file is 10,134 B larger than the 378,445 B sum of entry payloads because of ZIP
headers, the APK Signing Block and alignment padding.)

## 4. What is in the code (from `apkanalyzer dex packages`)

The single `classes.dex` contains the app's own classes (14 Kotlin source files; R8 keeps the
manifest entry points under `dev.pocketfinder.*` and renames/merges the rest — for example
`CompassView` is retained as the obfuscated class `v2` with its `onDraw`/`onSensorChanged`
methods) plus R8-retained classes from:

- `com.google.firebase.*` (messaging, installations, components, datatransport, concurrent, provider, ktx)
- `com.google.android.gms.*` (location, common, auth/signin bits, dynamite)
- `com.google.android.datatransport.*` (pulled transitively by Firebase)
- `androidx.core.*`, `androidx.versionedparcelable.*`, `androidx.lifecycle.*` (pulled transitively;
  **not** used for app UI — the UI is plain framework `View`s) and 3 shim classes in
  `android.support.v4.*`

No `kotlin.*` package, `okhttp3`, `retrofit`, `androidx.appcompat`, `androidx.recyclerview`,
`com.google.android.material`, Compose, WorkManager, Room or coroutines classes are declared in
the retained DEX (no `kotlin.*` package is listed by `apkanalyzer dex packages`).

## 5. Manifest components that come from libraries

The merged manifest (printed with `apkanalyzer manifest print`) adds these library entries that the
app's own manifest does not declare:

- `com.google.firebase.provider.FirebaseInitProvider`
- `com.google.firebase.iid.FirebaseInstanceIdReceiver` and
  `com.google.firebase.messaging.FirebaseMessagingService` / `ComponentDiscoveryService`
- `com.google.android.datatransport.runtime.*` services/receivers, **including
  `JobInfoSchedulerService` and `AlarmManagerSchedulerBroadcastReceiver`** (Firebase's telemetry
  transport, transitively included with `firebase-messaging`)
- `com.google.android.gms.common.api.GoogleApiActivity`
- `androidx.core.app.CoreComponentFactory` as `appComponentFactory`, and the
  `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` permission

None of the app's code schedules a JobScheduler job; there is no `RECEIVE_BOOT_COMPLETED`
permission in the merged manifest, and the app's own components are `SetupActivity`, `FcmService`,
`LocationSessionService` and `RetryReceiver`. The only alarm the app itself ever sets is the single
inexact one-shot retry alarm in `RetryReceiver`.

## 6. Honest interpretation

- **The brief's "5–10 KB APK" target is not achievable** for an app that uses FCM and Google Play
  Services location. Even with R8 full mode, resource shrinking, no AndroidX UI, no Compose, no
  OkHttp and no native code, the transitive Firebase/Play Services code and `resources.arsc`
  dominate. 5–10 KB is smaller than the ZIP + signing overhead of almost any installable APK.
- **Measured result: 388,579 bytes (379.5 KiB).** That is much smaller than a typical
  Firebase + Play Services app (which usually ships multi-MB) because this project uses only two
  library dependencies, no appcompat/material/Compose/OkHttp, and shrinks both code and resources.
  It is still dozens of times above 5–10 KB.
- **Caveats that could move the number slightly:**
  - The release signing key generated for this project was used (certificate bytes and the
    embedded command public key accounted for the +192 bytes versus the first debug-signed build).
  - This build embeds the **real** `google-services.json` and the production backend URL. Compared
    with the earlier placeholder-config release build (386,411 bytes) that added 16 bytes; the
    v1.0.1 signed-upload fix added 4 bytes over v1.0.0 (386,415 B), v1.0.2 fast-finish tiers added
    144 bytes (386,559 B), v1.0.3 reverting them shrank it to 386,419 B, the v1.0.4
    auto-registration changes added 88 bytes (386,507 B), the v1.0.5 Compass UI (custom
    `CompassView` dial, new adaptive compass icon, restyled single screen) added 4,460 bytes
    (390,967 B), v1.0.6 (full-screen dial only, top-right settings button, removed status
    cards/buttons) shrank it by 2,708 bytes to 388,259 B, v1.0.7 (smaller dial radius) added
    20 bytes (388,279 B), and v1.0.8 (smoothness pass + dark launch theme) added 300 bytes
    (388,579 B).
  - Size was measured for one ABI-independent APK with **no** native libraries, so ABI splits do
    not apply. An Android App Bundle would deliver roughly the `download-size` figure plus split
    metadata.
- **Not measured:** install footprint on a device, incremental update size, or startup time.

## 7. Reproduce

```powershell
# 1. Build the release APK (uses bootstrapped toolchain or ANDROID_HOME/JAVA_HOME)
pwsh -File android/gradlew.ps1

# 2. Measure it (prints the report above; -OutFile also saves it)
pwsh -File scripts/measure-apk.ps1 -OutFile docs/evidence/apk-measurement.txt
```

`scripts/measure-apk.ps1` uses `apkanalyzer.bat` and `apksigner.bat` from
`%ANDROID_HOME%` (or `%LOCALAPPDATA%\Temp\opencode\toolchain\sdk` created by
`scripts/bootstrap-toolchain.ps1`).

## 8. PocketFinder Owner app (separate APK, measured)

The optional owner dashboard app (`android/owner`) is a **separate** application (`dev.pocketfinder.owner`,
label `PocketFinder`) and is not part of the Compass agent numbers above. Full transcript:
[`docs/evidence/owner-apk-measurement.txt`](evidence/owner-apk-measurement.txt).

| Metric | Value |
| --- | --- |
| Artifact | `dist/PocketFinder-Owner-1.0.5.apk` (copy of `android/owner/build/outputs/apk/release/owner-release.apk`) |
| Version | `versionCode 6`, `versionName 1.0.5` |
| SDK | `minSdk 26`, `targetSdk 36`, `compileSdk 36` |
| Dependency | none bundled; map page in a platform WebView using Google Maps JavaScript API (platform Views only, no AndroidX UI/Compose/OkHttp/coroutines/Play Services) |
| Backend URL | `BuildConfig.OWNER_BACKEND_URL = https://pocket-tracker-yk2f.onrender.com` |
| Map key | `BuildConfig.MAPS_API_KEY` (supplied project key embedded in DEX; override with `PF_GOOGLE_MAPS_API_KEY`/`-MapsKey`; no manifest meta-data) |
| Signing | Same release key/certificate as Compass (`CN=PocketFinder`, SHA-256 `418554bd…`, SHA-1 `6637dee8…`); v2 verified |
| APK file size | **71,978 bytes (70.3 KiB)** |
| Estimated download size | **66,346 bytes (64.8 KiB)** |
| DEX | 1 (`classes.dex`), 106,620 B uncompressed / 51,610 B stored, 736 references |
| ZIP entries / payloads | 25 entries, 65,219 B compressed / 136,745 B uncompressed |
| Native libraries / assets | none native; 1 asset (`assets/owner_map.html`, 2,774 B compressed / 8,913 B uncompressed) |
| SHA-256 | `d7215ac91d7ed61566bac7df7b22d47f4b9af5bb727d6bf35766f692002833fd` |

Breakdown: DEX 51,610 B (79.1%), `res/*` 6,849 B (10.5%), assets 2,774 B (4.3%),
`resources.arsc` 2,516 B (3.9%), `AndroidManifest.xml` 1,086 B (1.7%), `other` 283 B,
`META-INF/*` 101 B (of 65,219 B compressed payload total). The merged manifest declares only
`INTERNET` and `ACCESS_NETWORK_STATE` permissions and OpenGL ES 2.0 (`glEsVersion 0x00020000`);
it contains no Google Maps API-key meta-data and no `com.google.android.gms` classes. The v1.0.0
build was 374,268 B with osmdroid; v1.0.2 was 582,422 B with the Google Maps SDK for Android;
v1.0.3 switched the map to a platform WebView using the Google Maps JavaScript API and removed
the Play Services/Maps SDK dependency (512,656 B smaller, about 88%). v1.0.4 added the
owner-authenticated device-removal call and confirmation sheet and switched the bundled map
style to light; v1.0.5 removed the style rule that was suppressing POI labels/icons so nearby
shop and place names appear on the light map (71,978 B, +2,212 B over v1.0.3). The app was not
run on a device/emulator; a desktop headless-Chrome smoke test of the packaged map HTML with the
supplied key and the final light style rendered tiles, POI/shop labels and icons, road names,
the pin and accuracy circle, but this section measures the built artifact only.
