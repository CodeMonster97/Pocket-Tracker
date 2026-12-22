const { app, BrowserWindow, Menu, ipcMain, shell } = require('electron');
const path = require('node:path');

const DEFAULT_API_BASE = 'https://pocket-tracker-yk2f.onrender.com';
const API_BASE = normalizeApiBase(process.env.PF_API_BASE || DEFAULT_API_BASE);

function normalizeApiBase(value) {
  let url;
  try {
    url = new URL(String(value).trim());
  } catch {
    return DEFAULT_API_BASE;
  }
  const local = url.hostname === 'localhost' || url.hostname === '127.0.0.1';
  if (url.protocol !== 'https:' && !(local && url.protocol === 'http:')) {
    return DEFAULT_API_BASE;
  }
  return url.origin;
}

function apiUrl(pathname) {
  if (typeof pathname !== 'string' || !pathname.startsWith('/') || pathname.startsWith('//')) {
    return null;
  }
  if (/[\s\\\u0000-\u001f]/.test(pathname)) return null;
  let url;
  try {
    url = new URL(pathname, API_BASE);
  } catch {
    return null;
  }
  if (url.origin !== API_BASE) return null;
  if (url.pathname !== '/healthz' && !url.pathname.startsWith('/api/')) return null;
  return url;
}

function sanitizeHeaders(raw) {
  const headers = { Accept: 'application/json' };
  if (!raw || typeof raw !== 'object') return headers;
  if (typeof raw.Authorization === 'string' && raw.Authorization.startsWith('Bearer ')) {
    headers.Authorization = raw.Authorization;
  }
  if (raw['Content-Type'] === 'application/json') {
    headers['Content-Type'] = 'application/json';
  }
  return headers;
}

async function proxyApiRequest(_event, request) {
  const req = request && typeof request === 'object' ? request : {};
  const method = String(req.method || 'GET').toUpperCase();
  if (!['GET', 'POST', 'PUT', 'DELETE'].includes(method)) {
    return { status: 0, ok: false, body: '', networkError: true };
  }
  const url = apiUrl(req.path);
  if (!url) {
    return { status: 400, ok: false, body: JSON.stringify({ error: { code: 'BAD_REQUEST' } }) };
  }
  let body;
  if (req.body !== undefined && req.body !== null) {
    if (typeof req.body !== 'string' || req.body.length > 128 * 1024) {
      return { status: 413, ok: false, body: JSON.stringify({ error: { code: 'BAD_REQUEST' } }) };
    }
    body = req.body;
  }

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 65_000);
  try {
    const res = await fetch(url, {
      method,
      headers: sanitizeHeaders(req.headers),
      body: method === 'GET' ? undefined : body,
      signal: controller.signal,
    });
    const text = await res.text();
    return {
      status: res.status,
      ok: res.ok,
      retryAfter: res.headers.get('retry-after') || '',
      body: text,
    };
  } catch (err) {
    console.error(`API request failed: ${method} ${url.pathname} (${err?.name || 'Error'})`);
    return { status: 0, ok: false, body: '', networkError: true };
  } finally {
    clearTimeout(timer);
  }
}

function createWindow() {
  const win = new BrowserWindow({
    width: 1320,
    height: 880,
    minWidth: 940,
    minHeight: 600,
    show: false,
    backgroundColor: '#f3f5f4',
    title: 'PocketFinder',
    icon: path.join(__dirname, 'build', process.platform === 'win32' ? 'icon.ico' : 'icon.png'),
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webSecurity: true,
    },
  });

  win.once('ready-to-show', () => win.show());

  // Only external http(s) links open in the system browser; the app window
  // never navigates away from the bundled dashboard.
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  win.webContents.on('will-navigate', (event, url) => {
    if (!url.startsWith('file://')) {
      event.preventDefault();
      if (/^https?:\/\//i.test(url)) shell.openExternal(url);
    }
  });

  win.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  return win;
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    const win = BrowserWindow.getAllWindows()[0];
    if (win) {
      if (win.isMinimized()) win.restore();
      win.focus();
    }
  });

  app.whenReady().then(() => {
    app.setAppUserModelId('dev.pocketfinder.desktop');
    ipcMain.handle('pf-api-request', proxyApiRequest);

    const menu = Menu.buildFromTemplate([
      {
        label: 'File',
        submenu: [{ role: 'quit' }],
      },
      {
        label: 'Edit',
        submenu: [
          { role: 'undo' },
          { role: 'redo' },
          { type: 'separator' },
          { role: 'cut' },
          { role: 'copy' },
          { role: 'paste' },
          { role: 'selectAll' },
        ],
      },
      {
        label: 'View',
        submenu: [
          { role: 'reload' },
          { role: 'forceReload' },
          { role: 'toggleDevTools' },
          { type: 'separator' },
          { role: 'resetZoom' },
          { role: 'zoomIn' },
          { role: 'zoomOut' },
          { type: 'separator' },
          { role: 'togglefullscreen' },
        ],
      },
      {
        label: 'Window',
        submenu: [{ role: 'minimize' }, { role: 'close' }],
      },
    ]);
    Menu.setApplicationMenu(menu);

    createWindow();
  });

  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') app.quit();
  });

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
}
