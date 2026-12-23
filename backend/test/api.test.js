import { after, before, describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { generateKeyPairSync, randomBytes, randomUUID } from 'node:crypto';
import bcrypt from 'bcryptjs';
import { loadConfig } from '../src/config.js';
import { createApp } from '../src/app.js';
import { CLAIM_CODE_RE } from '../src/crypto.js';
import { DeviceSim, fakeFcm, httpJson, startTestDb, verifyCommandSignature } from './helpers.js';

describe('PocketFinder backend', () => {
  /** @type {Awaited<ReturnType<typeof startTestDb>>} */
  let pgdb;
  let db;
  let config;
  let fcm;
  let server;
  let base;
  let ownerToken;
  let ownerId;
  let otherToken;
  let sim;
  let commandPublicKeyB64;

  const clk = { t: 0 };
  const now = () => clk.t;
  const advance = (ms) => {
    clk.t += ms;
  };
  const fixNow = (overrides = {}) => ({
    latitude: 19.07609,
    longitude: 72.877426,
    accuracy: 8.5,
    provider: 'fused',
    is_cached: false,
    timestamp: new Date(clk.t).toISOString(),
    ...overrides,
  });

  async function listen(app) {
    return new Promise((resolve) => {
      const s = app.listen(0, '127.0.0.1', () => resolve(s));
    });
  }

  before(async () => {
    clk.t = Date.now();
    pgdb = await startTestDb(55432);
    db = pgdb.db;
    fcm = fakeFcm();

    const cmdKeys = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
    commandPublicKeyB64 = cmdKeys.publicKey.export({ type: 'spki', format: 'der' }).toString('base64');
    const pem = cmdKeys.privateKey.export({ type: 'pkcs8', format: 'pem' });

    config = loadConfig({
      DATABASE_URL: pgdb.url,
      JWT_SECRET: 'test-jwt-secret-0123456789-abcdefghijklmnop',
      COMMAND_SIGNING_KEY: pem,
      RATE_LIMITS_ENABLED: 'false',
      AUTO_CLAIM_SINGLE_OWNER: 'false',
      LOCATION_HISTORY_LIMIT: '3',
      REQUEST_TTL_SECONDS: '60',
      REQUEST_GRACE_SECONDS: '120',
      FIND_RATE_LIMIT_PER_MINUTE: '6',
    });

    const app = createApp({ config, db, fcm, now });
    server = await listen(app);
    base = `http://127.0.0.1:${server.address().port}`;
  });

  after(async () => {
    await new Promise((resolve) => server.close(resolve));
    await pgdb.stop();
  });

  it('reports health without leaking configuration', async () => {
    const r = await httpJson(base, 'GET', '/healthz');
    assert.equal(r.status, 200);
    assert.deepEqual(r.json, { ok: true, fcm: 'configured' });
  });

  it('rejects malformed JSON and unknown routes cleanly', async () => {
    const bad = await httpJson(base, 'POST', '/api/auth/login', { rawBody: '{not json' });
    assert.equal(bad.status, 400);
    assert.equal(bad.json.error.code, 'BAD_REQUEST');

    const missing = await httpJson(base, 'GET', '/api/nope');
    assert.equal(missing.status, 404);
    assert.equal(missing.json.error.code, 'NOT_FOUND');
  });

  it('guards every sensitive endpoint with authentication', async () => {
    for (const [method, path] of [
      ['GET', '/api/devices'],
      ['GET', '/api/auth/me'],
      ['POST', '/api/devices/claim'],
      ['DELETE', '/api/devices/dev_000000000000000000000000'],
      ['POST', '/api/devices/dev_000000000000000000000000/find'],
      ['GET', '/api/devices/dev_000000000000000000000000/location'],
      ['GET', '/api/devices/dev_000000000000000000000000/status'],
    ]) {
      const r = await httpJson(base, method, path);
      assert.equal(r.status, 401, `${method} ${path}`);
      assert.equal(r.json.error.code, 'UNAUTHORIZED');
    }

    const garbage = await httpJson(base, 'GET', '/api/devices', { token: 'not-a-jwt' });
    assert.equal(garbage.status, 401);

    const unsignedDevice = await httpJson(base, 'PUT', '/api/devices/token', { body: { fcm_token: 'abcdefgh' } });
    assert.equal(unsignedDevice.status, 401);

    const unsignedResponse = await httpJson(base, 'POST', '/api/devices/location-response', { body: {} });
    assert.equal(unsignedResponse.status, 401);
  });

  it('bootstraps the first owner account, then closes open registration', async () => {
    const reg = await httpJson(base, 'POST', '/api/auth/register', {
      body: { email: 'Owner@Example.com', password: 'correct horse battery staple' },
    });
    assert.equal(reg.status, 201);
    assert.equal(reg.json.user.email, 'owner@example.com');
    ownerToken = reg.json.token;
    ownerId = reg.json.user.id;

    const second = await httpJson(base, 'POST', '/api/auth/register', {
      body: { email: 'intruder@example.com', password: 'another long password' },
    });
    assert.equal(second.status, 403);
    assert.equal(second.json.error.code, 'FORBIDDEN');

    const short = await httpJson(base, 'POST', '/api/auth/register', {
      body: { email: 'x@example.com', password: 'short' },
    });
    assert.equal(short.status, 400);
  });

  it('logs in with case-insensitive email and rejects wrong passwords', async () => {
    const wrong = await httpJson(base, 'POST', '/api/auth/login', {
      body: { email: 'owner@example.com', password: 'wrong password here' },
    });
    assert.equal(wrong.status, 401);

    const unknown = await httpJson(base, 'POST', '/api/auth/login', {
      body: { email: 'nobody@example.com', password: 'whatever password' },
    });
    assert.equal(unknown.status, 401);

    const ok = await httpJson(base, 'POST', '/api/auth/login', {
      body: { email: 'OWNER@example.com', password: 'correct horse battery staple' },
    });
    assert.equal(ok.status, 200);
    assert.ok(ok.json.token.length > 40);

    const me = await httpJson(base, 'GET', '/api/auth/me', { token: ok.json.token });
    assert.equal(me.status, 200);
    assert.equal(me.json.user.email, 'owner@example.com');
    assert.deepEqual(me.json.devices, []);
  });

  it('enrolls a device once and rotates the claim code without duplicating it', async () => {
    sim = new DeviceSim(base, now);

    const first = await sim.register({ fcmToken: 'fcm-token-1' });
    assert.equal(first.status, 200);
    assert.match(first.json.device_id, /^dev_[0-9a-f]{24}$/);
    assert.equal(first.json.registration_status, 'pending_claim');
    assert.equal(first.json.claimed, false);
    assert.match(first.json.claim_code, CLAIM_CODE_RE);
    assert.equal(first.json.key_rotated, false);
    const firstCode = first.json.claim_code;

    // Registration is idempotent: same installation + same key => same device, new code.
    const again = await sim.register({ fcmToken: 'fcm-token-2', installationId: sim.installationId });
    assert.equal(again.status, 200);
    assert.equal(again.json.device_id, first.json.device_id);
    assert.notEqual(again.json.claim_code, firstCode);
    assert.equal(again.json.key_rotated, false);

    const count = await db.one('SELECT count(*)::int AS n FROM devices');
    assert.equal(count.n, 1);

    // Enrollment proof must verify against the submitted key.
    const forged = await httpJson(base, 'POST', '/api/devices/register', {
      body: {
        installation_id: sim.installationId,
        public_key: sim.publicKeyB64,
        fcm_token: 'fcm-token-1',
        timestamp_ms: clk.t,
        enrollment_sig: 'A'.repeat(88),
      },
    });
    assert.equal(forged.status, 400);
    assert.equal(forged.json.error.code, 'BAD_REQUEST');

    // A different key on the same installation is a rotation, not a second device.
    const rotated = new DeviceSim(base, now);
    const rot = await rotated.register({ installationId: sim.installationId, fcmToken: 'fcm-rotated' });
    assert.equal(rot.status, 200);
    assert.equal(rot.json.device_id, first.json.device_id);
    assert.equal(rot.json.key_rotated, true);
    // Put the original key back for the rest of the suite.
    const restored = await sim.register({ installationId: sim.installationId, fcmToken: 'fcm-token-2' });
    assert.equal(restored.json.device_id, first.json.device_id);
    assert.equal(restored.json.key_rotated, true);
    sim.lastClaimCode = restored.json.claim_code;
  });

  it('requires the correct claim code and binds the device to one owner', async () => {
    const bad = await httpJson(base, 'POST', '/api/devices/claim', {
      token: ownerToken,
      body: { claim_code: 'ZZZZZZZZ' },
    });
    assert.equal(bad.status, 404);
    assert.equal(bad.json.error.code, 'CLAIM_INVALID');

    const malformed = await httpJson(base, 'POST', '/api/devices/claim', {
      token: ownerToken,
      body: { claim_code: '123' },
    });
    assert.equal(malformed.status, 400);

    const claimed = await httpJson(base, 'POST', '/api/devices/claim', {
      token: ownerToken,
      body: { claim_code: sim.lastClaimCode.toLowerCase() },
    });
    assert.equal(claimed.status, 200);
    assert.equal(claimed.json.device.id, sim.deviceId);
    assert.equal(claimed.json.device.claimed, true);
    assert.equal(claimed.json.device.registration_status, 'active');
    assert.equal(claimed.json.device.push_ready, true);
    assert.equal(JSON.stringify(claimed.json).includes('fcm-token'), false);
    assert.equal(JSON.stringify(claimed.json).includes('public_key'), false);

    // Codes are single-use.
    const reuse = await httpJson(base, 'POST', '/api/devices/claim', {
      token: ownerToken,
      body: { claim_code: sim.lastClaimCode },
    });
    assert.equal(reuse.status, 404);

    // Device sees the same ownership state through its signed endpoint.
    const me = await sim.signed('GET', '/api/devices/me');
    assert.equal(me.status, 200);
    assert.deepEqual(me.json, { device_id: sim.deviceId, claimed: true, registration_status: 'active' });

    const listed = await httpJson(base, 'GET', '/api/devices', { token: ownerToken });
    assert.equal(listed.status, 200);
    assert.equal(listed.json.devices.length, 1);
    assert.equal(listed.json.devices[0].id, sim.deviceId);
  });

  it('refuses cross-owner access', async () => {
    const id = randomUUID();
    const hash = await bcrypt.hash('another long password', 11);
    await db.query('INSERT INTO users (id, email, password_hash) VALUES ($1, $2, $3)', [id, 'other@example.com', hash]);
    const login = await httpJson(base, 'POST', '/api/auth/login', {
      body: { email: 'other@example.com', password: 'another long password' },
    });
    assert.equal(login.status, 200);
    otherToken = login.json.token;

    const list = await httpJson(base, 'GET', '/api/devices', { token: otherToken });
    assert.equal(list.status, 200);
    assert.deepEqual(list.json.devices, []);

    for (const [method, path] of [
      ['DELETE', `/api/devices/${sim.deviceId}`],
      ['POST', `/api/devices/${sim.deviceId}/find`],
      ['GET', `/api/devices/${sim.deviceId}/location`],
      ['GET', `/api/devices/${sim.deviceId}/status`],
    ]) {
      const r = await httpJson(base, method, path, { token: otherToken });
      assert.equal(r.status, 404, `${method} ${path}`);
      assert.equal(r.json.error.code, 'DEVICE_NOT_FOUND');
    }
    assert.equal(fcm.sent.length, 0);
  });

  it('authenticates device requests with ECDSA, rejects replays, and updates tokens', async () => {
    const ok = await sim.signed('PUT', '/api/devices/token', { fcm_token: 'fcm-token-3' });
    assert.equal(ok.status, 200);
    assert.deepEqual(ok.json, { ok: true });

    const attacker = new DeviceSim(base, now);
    attacker.deviceId = sim.deviceId;
    const wrongKey = await attacker.signed('PUT', '/api/devices/token', { fcm_token: 'evil-token-1' });
    assert.equal(wrongKey.status, 401);

    const ts = now();
    const nonce = randomBytes(16).toString('base64url');
    const first = await sim.signed('GET', '/api/devices/me', undefined, { timestamp: ts, nonce });
    assert.equal(first.status, 200);
    const replay = await sim.signed('GET', '/api/devices/me', undefined, { timestamp: ts, nonce });
    assert.equal(replay.status, 401);

    const stale = await sim.signed('GET', '/api/devices/me', undefined, { timestamp: now() - 200_000 });
    assert.equal(stale.status, 401);
    assert.equal(stale.json.error.code, 'CLOCK_SKEW');

    const tampered = await sim.signed('PUT', '/api/devices/token', { fcm_token: 'tampered-token-1' }, {
      timestamp: now(),
      nonce: randomBytes(16).toString('base64url'),
      signBody: JSON.stringify({ fcm_token: 'original-token-1' }),
    });
    assert.equal(tampered.status, 401);

    const row = await db.one('SELECT fcm_token FROM devices WHERE id = $1', [sim.deviceId]);
    assert.equal(row.fcm_token, 'fcm-token-3');
  });

  it('sends a signed, high-priority, data-only FCM command and rate limits lookups', async () => {
    const find = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(find.status, 202);
    assert.match(find.json.request_id, /^req_[0-9a-f]{24}$/);
    assert.equal(find.json.status, 'pending');
    assert.equal(find.json.delivery, 'accepted_by_fcm');
    assert.equal(find.json.expires_in_seconds, 60);
    assert.equal(fcm.sent.length, 1);

    const msg = fcm.sent[0];
    assert.equal(msg.token, 'fcm-token-3');
    assert.equal(msg.notification, undefined);
    assert.equal(msg.android.priority, 'high');
    assert.equal(msg.android.ttl, 60_000);
    assert.equal(msg.android.collapseKey, find.json.request_id);
    assert.deepEqual(Object.keys(msg.data).sort(), [
      'command', 'device_id', 'expires_at', 'issued_at', 'nonce', 'request_id', 'sig', 'v',
    ]);
    assert.equal(msg.data.command, 'FIND_DEVICE');
    assert.equal(msg.data.v, '1');
    assert.equal(msg.data.device_id, sim.deviceId);
    assert.equal(msg.data.request_id, find.json.request_id);
    assert.equal(Date.parse(msg.data.expires_at) - Date.parse(msg.data.issued_at), 60_000);

    // The command is authenticated by the backend's signing key and bound to every field.
    assert.equal(verifyCommandSignature(commandPublicKeyB64, msg.data), true);
    const tampered = { ...msg.data, command: 'FIND_DEVICE', nonce: 'AAAA' + msg.data.nonce.slice(4) };
    assert.equal(verifyCommandSignature(commandPublicKeyB64, tampered), false);

    // While one lookup is pending, further attempts are refused.
    for (let i = 0; i < 5; i += 1) {
      const again = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
      assert.equal(again.status, 429, `attempt ${i + 2}`);
      assert.equal(again.json.error.code, 'REQUEST_IN_PROGRESS');
    }
    const limited = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(limited.status, 429);
    assert.equal(limited.json.error.code, 'RATE_LIMITED');
    assert.ok(Number(limited.headers.get('retry-after')) >= 1);
    assert.equal(fcm.sent.length, 1, 'rejected lookups must not send pushes');

    sim.pendingFind = find.json.request_id;
  });

  it('records a signed failure report from the device and shows it to the owner', async () => {
    const res = await sim.respond(sim.pendingFind, {
      error: { code: 'LOCATION_DISABLED', message: 'Location services are off' },
      battery: 55,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(res.json, { status: 'failed', error_code: 'LOCATION_DISABLED' });

    const loc = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/location`, { token: ownerToken });
    assert.equal(loc.status, 200);
    assert.equal(loc.json.request.id, sim.pendingFind);
    assert.equal(loc.json.request.status, 'failed');
    assert.deepEqual(loc.json.request.error, { code: 'LOCATION_DISABLED', message: 'Location services are off' });
    assert.equal(loc.json.location, null);

    const status = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/status`, { token: ownerToken });
    assert.equal(status.status, 200);
    assert.equal(status.json.device.id, sim.deviceId);
    assert.equal(status.json.latest_request.status, 'failed');
    assert.equal(status.text.includes('latitude'), false, 'status must not expose coordinates');
    assert.equal(status.text.includes('fcm-token'), false);
  });

  it('stores a fresh location, flags cached fixes, and is idempotent on retries', async () => {
    advance(61_000);
    const find = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(find.status, 202);
    const requestId = find.json.request_id;

    const fix = fixNow({ accuracy: 7.5, altitude: 14.2, speed: 0.4, bearing: 181.5 });
    const res = await sim.respond(requestId, { location: fix, battery: 72 });
    assert.equal(res.status, 200);
    assert.equal(res.json.status, 'completed');
    assert.equal(res.json.duplicate, undefined);

    const loc = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/location`, { token: ownerToken });
    assert.equal(loc.status, 200);
    assert.equal(loc.json.request.status, 'completed');
    assert.equal(loc.json.request.id, requestId);
    assert.equal(loc.json.location.request_id, requestId);
    assert.equal(loc.json.location.latitude, fix.latitude);
    assert.equal(loc.json.location.longitude, fix.longitude);
    assert.equal(loc.json.location.accuracy, 7.5);
    assert.equal(loc.json.location.provider, 'fused');
    assert.equal(loc.json.location.is_cached, false);
    assert.equal(loc.json.location.battery_percentage, 72);
    assert.equal(loc.json.location.age_seconds, 0);
    assert.equal(loc.json.location.altitude, 14.2);

    const retry = await sim.respond(requestId, { location: fix });
    assert.equal(retry.status, 200);
    assert.deepEqual(retry.json, { status: 'completed', duplicate: true });
    const rows = await db.one('SELECT count(*)::int AS n FROM device_locations WHERE request_id = $1', [requestId]);
    assert.equal(rows.n, 1, 'a retried upload must not duplicate the location');
    sim.firstSuccessRequestId = requestId;
  });

  it('rejects late results after the request and grace period expire', async () => {
    advance(61_000);
    const find = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(find.status, 202);
    const requestId = find.json.request_id;

    advance(60_000 + 120_000 + 1_000); // past expires_at + grace

    const res = await sim.respond(requestId, { location: fixNow() });
    assert.equal(res.status, 410);
    assert.equal(res.json.error.code, 'REQUEST_EXPIRED');

    const loc = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/location`, { token: ownerToken });
    assert.equal(loc.json.request.id, requestId);
    assert.equal(loc.json.request.status, 'expired');
    assert.equal(loc.json.request.error, null);
    // The last available location is still the earlier successful one; it is not
    // passed off as the result of the expired request.
    assert.equal(loc.json.location.request_id, sim.firstSuccessRequestId);
  });

  it('validates response payloads strictly', async () => {
    advance(61_000);
    const find2 = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(find2.status, 202);
    const rid = find2.json.request_id;

    const mismatch = await sim.signed('POST', '/api/devices/location-response', {
      request_id: rid,
      device_id: 'dev_000000000000000000000000',
      location: fixNow(),
    });
    assert.equal(mismatch.status, 403);
    assert.equal(mismatch.json.error.code, 'FORBIDDEN');

    const both = await sim.respond(rid, { location: fixNow(), error: { code: 'X', message: 'x' } });
    assert.equal(both.status, 400);

    const neither = await sim.signed('POST', '/api/devices/location-response', {
      request_id: rid,
      device_id: sim.deviceId,
    });
    assert.equal(neither.status, 400);

    const unknown = await sim.respond('req_' + '0'.repeat(24), { location: fixNow() });
    assert.equal(unknown.status, 404);
    assert.equal(unknown.json.error.code, 'REQUEST_NOT_FOUND');

    const badLat = await sim.respond(rid, { location: fixNow({ latitude: 91 }) });
    assert.equal(badLat.status, 400);

    const future = await sim.respond(rid, { location: fixNow({ timestamp: new Date(clk.t + 10 * 60_000).toISOString() }) });
    assert.equal(future.status, 400);
    assert.match(future.json.error.message, /future/);

    const tooOld = await sim.respond(rid, { location: fixNow({ timestamp: new Date(clk.t - 25 * 3600_000).toISOString() }) });
    assert.equal(tooOld.status, 400);
    assert.match(tooOld.json.error.message, /too old/);

    // Cached fixes are accepted but flagged, and their real timestamp is preserved.
    const cachedAtMs = clk.t - 2 * 3600_000;
    const cachedAt = new Date(cachedAtMs).toISOString();
    const cached = await sim.respond(rid, {
      location: fixNow({ timestamp: cachedAt, is_cached: true, accuracy: 1500 }),
    });
    assert.equal(cached.status, 200);
    const stored = await db.one('SELECT * FROM device_locations WHERE request_id = $1', [rid]);
    assert.equal(stored.is_cached, true);
    assert.equal(stored.accuracy, 1500);
    assert.equal(new Date(stored.captured_at).getTime(), cachedAtMs);

    // "Latest location" means the freshest captured_at, so the two-hour-old cached
    // fix must not displace the genuinely fresher one from the earlier lookup.
    const loc = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/location`, { token: ownerToken });
    assert.equal(loc.json.request.id, rid);
    assert.equal(loc.json.request.status, 'completed');
    assert.notEqual(loc.json.location.request_id, rid);
    assert.equal(loc.json.location.is_cached, false);
  });

  it('retains only the configured number of fixes per device', async () => {
    for (let i = 0; i < 4; i += 1) {
      advance(61_000);
      const find = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
      assert.equal(find.status, 202);
      const res = await sim.respond(find.json.request_id, {
        location: fixNow({ accuracy: 5 + i, is_cached: false }),
      });
      assert.equal(res.status, 200);
      sim.lastRequestId = find.json.request_id;
    }
    const count = await db.one('SELECT count(*)::int AS n FROM device_locations WHERE device_id = $1', [sim.deviceId]);
    assert.equal(count.n, 3, 'history limit is 3');

    const loc = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/location`, { token: ownerToken });
    assert.equal(loc.json.location.request_id, sim.lastRequestId);
    assert.equal(loc.json.location.accuracy, 8);
    assert.equal(loc.json.request.status, 'completed');
  });

  it('handles invalid FCM tokens, marks the device unreachable, and recovers on token update', async () => {
    advance(61_000);
    fcm.failNext(Object.assign(new Error('Requested entity was not found.'), {
      code: 'messaging/registration-token-not-registered',
    }));
    const failed = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(failed.status, 409);
    assert.equal(failed.json.error.code, 'DEVICE_UNREACHABLE');

    const row = await db.one('SELECT fcm_token, fcm_failure_count FROM devices WHERE id = $1', [sim.deviceId]);
    assert.equal(row.fcm_token, null);
    assert.equal(row.fcm_failure_count, 1);

    const loc = await httpJson(base, 'GET', `/api/devices/${sim.deviceId}/location`, { token: ownerToken });
    assert.equal(loc.json.request.status, 'failed');
    assert.equal(loc.json.request.error.code, 'DEVICE_UNREACHABLE');
    assert.equal(loc.json.device.push_ready, false);

    advance(61_000);
    const noToken = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(noToken.status, 409);
    assert.equal(noToken.json.error.code, 'DEVICE_UNREACHABLE');

    const before = fcm.sent.length;
    const updated = await sim.signed('PUT', '/api/devices/token', { fcm_token: 'fcm-token-9' });
    assert.equal(updated.status, 200);

    advance(61_000);
    const ok = await httpJson(base, 'POST', `/api/devices/${sim.deviceId}/find`, { token: ownerToken });
    assert.equal(ok.status, 202);
    assert.equal(fcm.sent.length, before + 1);
    assert.equal(fcm.sent[before].token, 'fcm-token-9');
  });

  it('supports single-owner auto-claim and clears ownership when the device key rotates', async () => {
    const autoConfig = { ...config, autoClaimSingleOwner: true, ownerEmail: 'owner@example.com' };
    const app2 = createApp({ config: autoConfig, db, fcm, now });
    const server2 = await listen(app2);
    const base2 = `http://127.0.0.1:${server2.address().port}`;
    try {
      const auto = new DeviceSim(base2, now);
      const reg = await auto.register({ fcmToken: 'fcm-auto-1' });
      assert.equal(reg.status, 200);
      assert.equal(reg.json.claimed, true);
      assert.equal(reg.json.registration_status, 'active');
      assert.equal(reg.json.claim_code, null);

      const ownerDevices = await httpJson(base, 'GET', '/api/devices', { token: ownerToken });
      assert.ok(ownerDevices.json.devices.some((d) => d.id === reg.json.device_id));

      // A different key for the same installation must not inherit ownership
      // in normal (non-auto-claim) mode.
      const rotated = new DeviceSim(base, now);
      const rot = await rotated.register({ installationId: sim.installationId, fcmToken: 'fcm-rotated-2' });
      assert.equal(rot.status, 200);
      assert.equal(rot.json.device_id, sim.deviceId);
      assert.equal(rot.json.key_rotated, true);
      assert.equal(rot.json.claimed, false);
      assert.equal(rot.json.registration_status, 'pending_claim');
      assert.match(rot.json.claim_code, CLAIM_CODE_RE);

      const row = await db.one('SELECT user_id, registration_status FROM devices WHERE id = $1', [sim.deviceId]);
      assert.equal(row.user_id, null);
      assert.equal(row.registration_status, 'pending_claim');

      const previousKey = await sim.signed('GET', '/api/devices/me');
      assert.equal(previousKey.status, 401, 'old device key must stop working after rotation');

      const oldOwnerList = await httpJson(base, 'GET', '/api/devices', { token: ownerToken });
      assert.equal(oldOwnerList.json.devices.some((d) => d.id === sim.deviceId), false);

      // Re-claiming with the new code restores access for the new key only.
      const reclaimed = await httpJson(base, 'POST', '/api/devices/claim', {
        token: ownerToken,
        body: { claim_code: rot.json.claim_code },
      });
      assert.equal(reclaimed.status, 200);
      const me = await rotated.signed('GET', '/api/devices/me');
      assert.equal(me.status, 200);
      assert.equal(me.json.claimed, true);
    } finally {
      await new Promise((resolve) => server2.close(resolve));
    }
  });

  it('auto-binds new devices to the first account by default when OWNER_EMAIL is unset', async () => {
    const autoConfig = { ...config, autoClaimSingleOwner: true, ownerEmail: '' };
    const app3 = createApp({ config: autoConfig, db, fcm, now });
    const server3 = await listen(app3);
    const base3 = `http://127.0.0.1:${server3.address().port}`;
    try {
      const fresh = new DeviceSim(base3, now);
      const reg = await fresh.register({ fcmToken: 'fcm-auto-default-1' });
      assert.equal(reg.status, 200);
      assert.equal(reg.json.claimed, true);
      assert.equal(reg.json.registration_status, 'active');
      assert.equal(reg.json.claim_code, null);

      const ownerDevices = await httpJson(base, 'GET', '/api/devices', { token: ownerToken });
      assert.ok(ownerDevices.json.devices.some((d) => d.id === reg.json.device_id));

      const me = await fresh.signed('GET', '/api/devices/me');
      assert.equal(me.status, 200);
      assert.equal(me.json.claimed, true);
    } finally {
      await new Promise((resolve) => server3.close(resolve));
    }
  });

  it('removes an owned device, its history and its access', async () => {
    const extra = new DeviceSim(base, now);
    const reg = await extra.register({ fcmToken: 'fcm-remove-1' });
    assert.equal(reg.status, 200);
    const claimed = await httpJson(base, 'POST', '/api/devices/claim', {
      token: ownerToken,
      body: { claim_code: reg.json.claim_code },
    });
    assert.equal(claimed.status, 200);
    const deviceId = extra.deviceId;

    // Give the device one completed lookup with a stored location.
    const find = await httpJson(base, 'POST', `/api/devices/${deviceId}/find`, { token: ownerToken });
    assert.equal(find.status, 202);
    const responded = await extra.respond(find.json.request_id, { location: fixNow() });
    assert.equal(responded.status, 200);

    const removed = await httpJson(base, 'DELETE', `/api/devices/${deviceId}`, { token: ownerToken });
    assert.equal(removed.status, 200);
    assert.deepEqual(removed.json, { ok: true, device_id: deviceId });

    const list = await httpJson(base, 'GET', '/api/devices', { token: ownerToken });
    assert.equal(list.status, 200);
    assert.equal(list.json.devices.some((d) => d.id === deviceId), false);

    for (const path of [`/api/devices/${deviceId}/location`, `/api/devices/${deviceId}/status`]) {
      const gone = await httpJson(base, 'GET', path, { token: ownerToken });
      assert.equal(gone.status, 404);
      assert.equal(gone.json.error.code, 'DEVICE_NOT_FOUND');
    }
    const goneFind = await httpJson(base, 'POST', `/api/devices/${deviceId}/find`, { token: ownerToken });
    assert.equal(goneFind.status, 404);
    assert.equal(goneFind.json.error.code, 'DEVICE_NOT_FOUND');

    const signed = await extra.signed('GET', '/api/devices/me');
    assert.equal(signed.status, 401);
    assert.equal(signed.json.error.code, 'UNAUTHORIZED');

    for (const [table, column] of [
      ['devices', 'id'],
      ['location_requests', 'device_id'],
      ['device_locations', 'device_id'],
      ['device_nonces', 'device_id'],
    ]) {
      const row = await db.one(`SELECT count(*)::int AS n FROM ${table} WHERE ${column} = $1`, [deviceId]);
      assert.equal(row.n, 0, `${table} rows removed`);
    }

    const again = await httpJson(base, 'DELETE', `/api/devices/${deviceId}`, { token: ownerToken });
    assert.equal(again.status, 404);
    assert.equal(again.json.error.code, 'DEVICE_NOT_FOUND');

    // The same installation can enroll again as a fresh, unclaimed device.
    const reenroll = await extra.register({ installationId: extra.installationId, fcmToken: 'fcm-remove-2' });
    assert.equal(reenroll.status, 200);
    assert.notEqual(reenroll.json.device_id, deviceId);
    assert.equal(reenroll.json.claimed, false);
    assert.equal(reenroll.json.registration_status, 'pending_claim');
  });
});
