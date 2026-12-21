import fs from 'node:fs';

function bool(value, fallback = false) {
  if (value === undefined || value === '') return fallback;
  return String(value).toLowerCase() === 'true';
}

function num(value, fallback, { min = -Infinity, max = Infinity } = {}) {
  const n = value === undefined || value === '' ? fallback : Number(value);
  if (!Number.isFinite(n) || n < min || n > max) {
    throw new Error(`Invalid numeric configuration value: ${value} (expected ${min}..${max})`);
  }
  return n;
}

function readCommandKey(env) {
  if (env.COMMAND_SIGNING_KEY) return env.COMMAND_SIGNING_KEY.replace(/\\n/g, '\n');
  if (env.COMMAND_KEY_FILE) return fs.readFileSync(env.COMMAND_KEY_FILE, 'utf8');
  return null;
}

function readServiceAccount(env) {
  if (env.FCM_SERVICE_ACCOUNT_JSON) return JSON.parse(env.FCM_SERVICE_ACCOUNT_JSON);
  if (env.FCM_SERVICE_ACCOUNT_FILE && fs.existsSync(env.FCM_SERVICE_ACCOUNT_FILE)) {
    return JSON.parse(fs.readFileSync(env.FCM_SERVICE_ACCOUNT_FILE, 'utf8'));
  }
  return null;
}

/**
 * Loads and validates configuration. Throws on missing security-critical values
 * so the server never starts in an insecure default state.
 */
export function loadConfig(env = process.env) {
  const commandKeyPem = readCommandKey(env);
  if (!commandKeyPem) throw new Error('COMMAND_KEY_FILE or COMMAND_SIGNING_KEY is required');
  if (!env.JWT_SECRET || env.JWT_SECRET.length < 24) {
    throw new Error('JWT_SECRET must be set to at least 24 characters');
  }
  if (!env.DATABASE_URL) throw new Error('DATABASE_URL is required');

  return Object.freeze({
    port: num(env.PORT, 8080, { min: 1, max: 65535 }),
    trustProxy: bool(env.TRUST_PROXY, false),
    databaseUrl: env.DATABASE_URL,
    jwtSecret: env.JWT_SECRET,
    jwtTtlSeconds: num(env.JWT_TTL_SECONDS, 43200, { min: 300, max: 7 * 86400 }),
    commandKeyPem,
    fcmServiceAccount: readServiceAccount(env),
    registrationSecret: env.REGISTRATION_SECRET || '',
    autoClaimSingleOwner: bool(env.AUTO_CLAIM_SINGLE_OWNER, false),
    ownerEmail: (env.OWNER_EMAIL || '').trim().toLowerCase(),
    requestTtlSeconds: num(env.REQUEST_TTL_SECONDS, 60, { min: 15, max: 300 }),
    requestGraceSeconds: num(env.REQUEST_GRACE_SECONDS, 120, { min: 0, max: 600 }),
    locationHistoryLimit: num(env.LOCATION_HISTORY_LIMIT, 10, { min: 1, max: 100 }),
    findPerMinute: num(env.FIND_RATE_LIMIT_PER_MINUTE, 6, { min: 1, max: 60 }),
    dashboardDist: env.DASHBOARD_DIST || '',
    corsOrigin: env.CORS_ORIGIN || '',
    rateLimitsEnabled: bool(env.RATE_LIMITS_ENABLED, true),
  });
}
