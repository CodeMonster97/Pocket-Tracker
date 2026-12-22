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
  let res;
  try {
    res = await fetch(path, {
      method,
      headers: {
        Accept: 'application/json',
        ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new ApiError(0, 'NETWORK', 'Cannot reach the server.');
  }

  let data = null;
  try {
    data = await res.json();
  } catch {
    data = null;
  }

  if (!res.ok) {
    const retryAfter = Number(res.headers.get('retry-after') || 0);
    throw new ApiError(res.status, data?.error?.code, data?.error?.message, retryAfter);
  }
  return data;
}
