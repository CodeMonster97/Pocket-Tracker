// Tiny fetch wrapper. Tokens live in localStorage; no third-party SDKs.
const STORAGE_KEY = 'pf.session';

export class ApiError extends Error {
  constructor(status, code, message, retryAfterSeconds = 0) {
    super(message || code || 'Request failed');
    this.status = status;
    this.code = code || 'NETWORK';
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

export function loadSession() {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

export function saveSession(session) {
  if (session) localStorage.setItem(STORAGE_KEY, JSON.stringify(session));
  else localStorage.removeItem(STORAGE_KEY);
}

export async function api(path, { method = 'GET', body, token } = {}) {
  const headers = {
    Accept: 'application/json',
    ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    ...(token ? { Authorization: `Bearer ${token}` } : {}),
  };
  const payload = body !== undefined ? JSON.stringify(body) : undefined;

  let status;
  let ok;
  let retryAfter = 0;
  let data = null;

  // Desktop shell (Electron): requests go through the main process over HTTPS.
  // That avoids browser CORS restrictions from a file:// page and keeps the
  // dashboard code identical to the browser version.
  const desktop = typeof window !== 'undefined' ? window.pfDesktop : undefined;
  if (desktop && typeof desktop.apiRequest === 'function') {
    let result;
    try {
      result = await desktop.apiRequest({ path, method, headers, body: payload });
    } catch {
      throw new ApiError(0, 'NETWORK', 'Cannot reach the server.');
    }
    if (!result || result.networkError) {
      throw new ApiError(0, 'NETWORK', 'Cannot reach the server.');
    }
    status = result.status;
    ok = Boolean(result.ok);
    retryAfter = Number(result.retryAfter || 0);
    try {
      data = result.body ? JSON.parse(result.body) : null;
    } catch {
      data = null;
    }
  } else {
    let res;
    try {
      res = await fetch(path, {
        method,
        headers,
        body: payload,
      });
    } catch {
      throw new ApiError(0, 'NETWORK', 'Cannot reach the server.');
    }
    status = res.status;
    ok = res.ok;
    retryAfter = Number(res.headers.get('retry-after') || 0);
    try {
      data = await res.json();
    } catch {
      data = null;
    }
  }

  if (!ok) {
    throw new ApiError(status, data?.error?.code, data?.error?.message, retryAfter);
  }
  return data;
}
