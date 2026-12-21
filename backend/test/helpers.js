import EmbeddedPostgres from 'embedded-postgres';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { generateKeyPairSync, randomBytes, randomUUID, sign as rawSign } from 'node:crypto';
import { createDb } from '../src/db.js';
import { runMigrations } from '../src/migrate.js';
import {
  commandCanonical,
  enrollmentCanonical,
  requestCanonical,
  sha256Hex,
  verifyEcdsa,
} from '../src/crypto.js';

/** Starts a throwaway real PostgreSQL instance with the schema applied. */
export async function startTestDb(port = 55432) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pf-pg-'));
  const pg = new EmbeddedPostgres({
    databaseDir: dir,
    user: 'postgres',
    password: 'postgres',
    port,
    persistent: false,
    initdbFlags: ['--encoding=UTF8', '--locale=C'],
    onLog: () => {},
    onError: () => {},
  });
  await pg.initialise();
  await pg.start();
  const url = `postgres://postgres:postgres@127.0.0.1:${port}/postgres`;
  const db = createDb(url);
  await runMigrations(db);
  return {
    pg,
    db,
    url,
    async stop() {
      await db.close();
      await pg.stop();
      try {
        fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
      } catch {
        /* Windows may keep a handle for a moment; temp dir is disposable */
      }
    },
  };
}

/** Fake FCM transport that records messages and can fail on demand. */
export function fakeFcm() {
  const sent = [];
  let nextError = null;
  return {
    enabled: true,
    sent,
    failNext(err) {
      nextError = err;
    },
    async send(message) {
      if (nextError) {
        const err = nextError;
        nextError = null;
        throw err;
      }
      sent.push(message);
      return `projects/test/messages/${sent.length}`;
    },
  };
}

export async function httpJson(baseUrl, method, urlPath, { token, body, rawBody, headers = {} } = {}) {
  const h = { ...headers };
  if (token) h.Authorization = `Bearer ${token}`;
  let payload;
  if (rawBody !== undefined) {
    payload = rawBody;
    h['Content-Type'] = 'application/json';
  } else if (body !== undefined) {
    payload = JSON.stringify(body);
    h['Content-Type'] = 'application/json';
  }
  const res = await fetch(baseUrl + urlPath, { method, headers: h, body: payload });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = null;
  }
  return { status: res.status, json, text, headers: res.headers };
}

/**
 * Simulates the Android agent: its own EC key, enrollment proof, and signed
 * device requests using the same canonical strings as the Kotlin client.
 */
export class DeviceSim {
  constructor(baseUrl, clock = () => Date.now()) {
    this.baseUrl = baseUrl;
    this.clock = clock;
    this.keys = null;
    this.deviceId = null;
    this.installationId = null;
    this.publicKeyB64 = null;
    this.generateKey();
  }

  generateKey() {
    // Node's built-in EC keypair; the real device keeps the same key in AndroidKeyStore.
    const pair = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
    this.keys = pair;
    this.publicKeyB64 = pair.publicKey.export({ type: 'spki', format: 'der' }).toString('base64');
  }

  async register({ fcmToken = 'fcm-token-1', installationId = randomUUID(), sdkInt = 35 } = {}) {
    this.installationId = installationId;
    const ts = this.clock();
    const canonical = enrollmentCanonical(installationId, this.publicKeyB64, ts);
    const enrollmentSig = rawSign('sha256', Buffer.from(canonical, 'utf8'), {
      key: this.keys.privateKey,
      dsaEncoding: 'der',
    }).toString('base64url');

    const res = await httpJson(this.baseUrl, 'POST', '/api/devices/register', {
      body: {
        installation_id: installationId,
        public_key: this.publicKeyB64,
        fcm_token: fcmToken,
        timestamp_ms: ts,
        enrollment_sig: enrollmentSig,
        app_version: '1.0.0',
        android_version: '15',
        sdk_int: sdkInt,
        manufacturer: 'TestMaker',
        model: 'Sim',
        permissions: { fine: true, coarse: true, background: true, notifications: true },
      },
    });
    if (res.status === 200 && res.json?.device_id) this.deviceId = res.json.device_id;
    this.lastEnroll = res;
    return res;
  }

  async signed(method, urlPath, body, { timestamp, nonce, signBody } = {}) {
    const usingExplicitBody = body !== undefined;
    const raw = usingExplicitBody ? JSON.stringify(body) : '';
    const signedRaw = signBody !== undefined ? signBody : raw;
    const ts = timestamp ?? this.clock();
    const n = nonce ?? randomBytes(16).toString('base64url');
    const canonical = requestCanonical({
      method,
      path: urlPath,
      deviceId: this.deviceId,
      timestamp: ts,
      nonce: n,
      bodySha256Hex: sha256Hex(Buffer.from(signedRaw, 'utf8')),
    });
    const signature = rawSign('sha256', Buffer.from(canonical, 'utf8'), {
      key: this.keys.privateKey,
      dsaEncoding: 'der',
    }).toString('base64url');
    return httpJson(this.baseUrl, method, urlPath, {
      rawBody: usingExplicitBody ? raw : undefined,
      headers: {
        'X-PF-Device': this.deviceId,
        'X-PF-Timestamp': String(ts),
        'X-PF-Nonce': n,
        'X-PF-Signature': signature,
      },
    });
  }

  /** Answers a lookup with a location fix (or an error) using the signed transport. */
  async respond(requestId, { location, error, battery = 72, sentAt } = {}) {
    const body = { request_id: requestId, device_id: this.deviceId };
    if (battery !== null) body.battery_percentage = battery;
    if (sentAt) body.sent_at = sentAt;
    if (location !== undefined) body.location = location;
    if (error !== undefined) body.error = error;
    return this.signed('POST', '/api/devices/location-response', body);
  }
}

export function verifyCommandSignature(publicKeyB64, data) {
  const canonical = commandCanonical({
    command: data.command,
    requestId: data.request_id,
    deviceId: data.device_id,
    issuedAt: data.issued_at,
    expiresAt: data.expires_at,
    nonce: data.nonce,
  });
  return verifyEcdsa(publicKeyB64, canonical, data.sig);
}
