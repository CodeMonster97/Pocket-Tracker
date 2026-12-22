# PocketFinder Desktop Dashboard

A Windows desktop app wrapping the existing React dashboard in Electron. The dashboard UI and
backend API are unchanged; the desktop shell loads the same built dashboard from disk and proxies
its API calls over HTTPS from Electron's main process.

## What was built (measured)

| Item | Value |
| --- | --- |
| Shell | Electron `34.5.8` (Node in main process; Chromium renderer), packaged with `@electron/packager` |
| Target | `win32-x64` portable folder |
| Built from | `desktop/` + `npm --prefix ../dashboard run build` output staged into `desktop/renderer/` |
| Packaged folder | `desktop/release/PocketFinder-win32-x64/` (copied to `dist/PocketFinder-Desktop-1.0.0-win32-x64/`) |
| Measured folder size | **285,890,753 bytes (272.6 MiB)** on disk |
| `PocketFinder.exe` | **190,557,184 bytes**; SHA-256 `3a6923643577232c1435928a3b068c1a8f1cc3bdfc014dac75768d4861bef5b1` |
| App payload (`resources/app.asar`) | 351,538 bytes (dashboard build + `main.js`, `preload.js`, `package.json`, icons) |
| Dashboard bundle inside | JS 237.40 kB (gzip 74.55 kB), CSS 5.72 kB (gzip 1.82 kB), HTML 0.50 kB |
| Desktop shortcut created | `C:\Users\shyam\Desktop\PocketFinder Dashboard.lnk` → packaged `PocketFinder.exe` |
| Version metadata | ProductName `PocketFinder`, FileVersion/ProductVersion `1.0.0` |

Source `desktop/package.json` version is `1.0.0`; the Android app version is separate (`1.0.8`).

## Verified by running it

The source app (`npm start` / `electron .`) and the packaged `PocketFinder.exe` were launched on
this machine with a temporary Chromium remote-debugging port and checked via the DevTools protocol:

- The window loaded `file://.../renderer/index.html` (in the packaged build,
  `.../resources/app.asar/renderer/index.html`) with title **PocketFinder**.
- The login screen rendered (`PocketFinder`, email/password fields).
- `window.pfDesktop.apiRequest` was present (context-isolated preload bridge).
- A proxied `GET /healthz` through the bridge returned `200 {"ok":true,"fcm":"configured"}` from
  the deployed Render backend `https://pocket-tracker-yk2f.onrender.com` — no CORS change was
  needed on the backend.
- Invalid bridge requests (`https://evil.example/x`, `/api/devices/../../etc`) were rejected with
  `400 BAD_REQUEST`.
- No Electron/PocketFinder processes were left running after the test.

**Not verified:** signing the executable with a code-signing certificate (it is unsigned, so a
copy downloaded from the internet may show a Windows SmartScreen warning), installer creation
(this build is a portable folder, not an MSI/NSIS installer), running on other machines or
non-Windows platforms, and real logins/lookups from the desktop app (the same dashboard code was
already exercised in the browser).

## How it works

- `dashboard/vite.config.js` sets `base: './'` so the built `index.html` references
  `./assets/...` and works when loaded from `file://`.
- `dashboard/src/api.js` checks for the desktop bridge (`window.pfDesktop.apiRequest`) and, when
  present, sends the same `{ method, headers, body }` request through IPC. In a normal browser it
  still uses `fetch` against the Vite proxy / same-origin backend exactly as before.
- `desktop/preload.js` exposes only `pfDesktop.apiRequest` via `contextBridge` (no Node, fs, or
  arbitrary IPC in the renderer).
- `desktop/main.js` handles `pf-api-request`:
  - API base is fixed at build/run start: `PF_API_BASE` env override or
    `https://pocket-tracker-yk2f.onrender.com`. Only `https://` is accepted, except `http://` for
    `localhost`/`127.0.0.1`.
  - Paths must start with `/api/` (or be exactly `/healthz`); the resolved URL must have the same
    origin as the API base. Paths containing `//`, backslashes, whitespace, or control characters
    are rejected; methods are limited to `GET/POST/PUT/DELETE`; request bodies are capped at
    128 KB; upstream calls time out after 65 s; only `Accept`, `Content-Type: application/json`
    and a `Bearer` `Authorization` header are forwarded.
  - `http(s)` links opened with `target="_blank"` (Google Maps / OpenStreetMap fallback links)
    open in the system browser; the app window never navigates away from the bundled dashboard.
- The Electron window uses `contextIsolation: true`, `sandbox: true`, `nodeIntegration: false`,
  `webSecurity: true`, a minimum size of 940×600, and a hidden menu bar (Alt shows File/Edit/View/
  Window menus). A single-instance lock focuses the existing window instead of opening a second
  one.
- The session token is stored in the renderer's `localStorage` inside Electron's user-data
  directory, just like the browser dashboard stores it in browser `localStorage` (not encrypted at
  rest beyond OS account protection).

## Run and build

```powershell
cd desktop
npm install                 # electron 34.5.8 + @electron/packager (dev dependencies)
npm start                   # builds dashboard, stages it, launches the desktop app
npm run package:win         # produces desktop/release/PocketFinder-win32-x64/PocketFinder.exe
```

`npm start` runs `npm --prefix ../dashboard run build` first, so the desktop app always shows the
current dashboard. To point the desktop app at a different backend (for example a local one):

```powershell
$env:PF_API_BASE = 'http://localhost:8080'
npm start
```

The packaged app reads `PF_API_BASE` from the environment when launched from a shell; without it,
it uses the Render URL. `desktop/renderer/`, `desktop/release/` and `desktop/node_modules/` are
gitignored; `desktop/build/icon.png` and `icon.ico` (compass icon generated for this app) are in
the repository.

The existing browser workflow (`cd dashboard; npm run dev`) and the backend-hosted dashboard
(`DASHBOARD_DIST`) are unchanged.
