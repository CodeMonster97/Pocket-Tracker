import { Router } from 'express';
import { randomBytes } from 'node:crypto';
import { z } from 'zod';
import { fail, parseBody } from '../http.js';
import {
  CLAIM_CODE_RE,
  iso,
  randomId,
  sha256Hex,
  signCommand,
} from '../crypto.js';
import { ipLimiter } from '../middleware/expressLimit.js';
import { requireUser as requireUserMiddleware } from '../middleware/auth.js';
import { createRateLimiter } from '../middleware/rateLimit.js';
import { serializeDevice, serializeLocation, serializeRequest } from '../serialize.js';

const claimSchema = z.object({ claim_code: z.string().max(32) });

const INVALID_TOKEN_ERRORS = new Set([
  'messaging/registration-token-not-registered',
  'messaging/invalid-registration-token',
  'messaging/invalid-argument',
]);

function isInvalidTokenError(code) {
  return INVALID_TOKEN_ERRORS.has(code);
}

/** Dashboard/owner-facing endpoints. Every route requires a JWT and device ownership. */
export function ownerApiRouter({ config, db, now, fcm }) {
  const router = Router();
  const requireUser = requireUserMiddleware({ config });
  const findLimiter = createRateLimiter({
    windowMs: 60_000,
    limit: config.findPerMinute,
    now,
  });
  const claimLimiter = ipLimiter(config.rateLimitsEnabled, { windowMs: 15 * 60_000, limit: 30 });

  async function ownedDevice(userId, deviceId) {
    return db.one('SELECT * FROM devices WHERE id = $1 AND user_id = $2 AND revoked_at IS NULL', [
      deviceId,
      userId,
    ]);
  }

  async function expirePending(deviceId, nowMs) {
    await db.query(
      `UPDATE location_requests SET request_status = 'expired', completed_at = to_timestamp($2/1000.0)
       WHERE device_id = $1 AND request_status = 'pending' AND expires_at < to_timestamp($2/1000.0)`,
      [deviceId, nowMs]
    );
  }

  // -------------------------------------------------------- claim a device
  router.post('/claim', claimLimiter, requireUser, async (req, res) => {
    const body = parseBody(res, claimSchema, req.body);
    if (!body) return;
    const code = body.claim_code.trim().toUpperCase();
    if (!CLAIM_CODE_RE.test(code)) {
      return fail(res, 400, 'BAD_REQUEST', 'Enter the 8-character code shown on the phone');
    }
    const nowMs = now();
    const hash = sha256Hex(code);

    const device = await db.one(
      `UPDATE devices SET user_id = $1, registration_status = 'active', claim_code_hash = NULL,
         claim_code_expires_at = NULL
       WHERE claim_code_hash = $2 AND claim_code_expires_at > to_timestamp($3/1000.0)
         AND user_id IS NULL AND revoked_at IS NULL
       RETURNING *`,
      [req.user.id, hash, nowMs]
    );

    if (!device) {
      // Distinguish "expired/unknown" from "already claimed" only when it helps the user:
      // a claimed device no longer stores a code hash, so both are simply invalid here.
      return fail(res, 404, 'CLAIM_INVALID', 'That code is not valid or has expired. Open PocketFinder on the phone to get a fresh code.');
    }
    return res.json({ device: serializeDevice(device) });
  });

  // ------------------------------------------------------------ list devices
  router.get('/', requireUser, async (req, res) => {
    const rows = await db.query(
      'SELECT * FROM devices WHERE user_id = $1 AND revoked_at IS NULL ORDER BY registered_at DESC',
      [req.user.id]
    );
    return res.json({ devices: rows.rows.map(serializeDevice) });
  });

  // ---------------------------------------------------------- remove device
  router.delete('/:deviceId', requireUser, async (req, res) => {
    // Cascades to location_requests, device_locations and device_nonces.
    const removed = await db.one(
      'DELETE FROM devices WHERE id = $1 AND user_id = $2 AND revoked_at IS NULL RETURNING id',
      [req.params.deviceId, req.user.id]
    );
    if (!removed) return fail(res, 404, 'DEVICE_NOT_FOUND', 'No such device');
    return res.json({ ok: true, device_id: removed.id });
  });

  // ------------------------------------------------------------ request find
  router.post('/:deviceId/find', requireUser, async (req, res) => {
    const device = await ownedDevice(req.user.id, req.params.deviceId);
    if (!device) return fail(res, 404, 'DEVICE_NOT_FOUND', 'No such device');
    if (!device.fcm_token) {
      return fail(res, 409, 'DEVICE_UNREACHABLE', 'This phone has no push token yet. Open PocketFinder on the phone once.');
    }

    const nowMs = now();
    const limit = findLimiter(device.id);
    if (!limit.allowed) {
      res.setHeader('Retry-After', String(limit.retryAfterSeconds));
      return fail(res, 429, 'RATE_LIMITED', `Too many lookups. Try again in ${limit.retryAfterSeconds}s.`);
    }

    await expirePending(device.id, nowMs);
    const pending = await db.one(
      "SELECT id, expires_at FROM location_requests WHERE device_id = $1 AND request_status = 'pending' ORDER BY created_at DESC LIMIT 1",
      [device.id]
    );
    if (pending) {
      const retry = Math.max(1, Math.ceil((new Date(pending.expires_at).getTime() - nowMs) / 1000));
      res.setHeader('Retry-After', String(retry));
      return fail(res, 429, 'REQUEST_IN_PROGRESS', 'A lookup is already in progress for this phone');
    }

    const requestId = randomId('req_', 12);
    const issuedAtMs = nowMs;
    const expiresAtMs = nowMs + config.requestTtlSeconds * 1000;
    const issuedAt = iso(issuedAtMs);
    const expiresAt = iso(expiresAtMs);
    const nonce = randomBytes(16).toString('base64url');
    const sig = signCommand(config.commandKeyPem, {
      command: 'FIND_DEVICE',
      requestId,
      deviceId: device.id,
      issuedAt,
      expiresAt,
      nonce,
    });

    await db.query(
      `INSERT INTO location_requests (id, device_id, user_id, request_status, created_at, expires_at)
       VALUES ($1, $2, $3, 'pending', to_timestamp($4/1000.0), to_timestamp($5/1000.0))`,
      [requestId, device.id, req.user.id, issuedAtMs, expiresAtMs]
    );

    let messageId = null;
    try {
      messageId = await fcm.send({
        token: device.fcm_token,
        data: {
          v: '1',
          command: 'FIND_DEVICE',
          request_id: requestId,
          device_id: device.id,
          issued_at: issuedAt,
          expires_at: expiresAt,
          nonce,
          sig,
        },
        android: {
          priority: 'high',
          ttl: config.requestTtlSeconds * 1000,
          collapseKey: requestId,
        },
      });
    } catch (err) {
      const code = err?.code || err?.errorInfo?.code || 'messaging/unknown-error';
      if (isInvalidTokenError(code)) {
        await db.query(
          'UPDATE devices SET fcm_token = NULL, fcm_failure_count = fcm_failure_count + 1 WHERE id = $1',
          [device.id]
        );
        await db.query(
          `UPDATE location_requests SET request_status = 'failed', completed_at = to_timestamp($2/1000.0),
             error_code = 'DEVICE_UNREACHABLE', error_message = $3 WHERE id = $1`,
          [requestId, now(), 'The push token is no longer valid. Open PocketFinder on the phone once.']
        );
        return fail(res, 409, 'DEVICE_UNREACHABLE', 'The phone must open PocketFinder once to refresh its push token.');
      }

      await db.query(
        `UPDATE location_requests SET request_status = 'failed', completed_at = to_timestamp($2/1000.0),
           error_code = 'PUSH_FAILED', error_message = $3 WHERE id = $1`,
        [requestId, now(), 'Push delivery failed']
      );
      console.error('[pocketfinder] FCM send failed:', code);
      return fail(res, 502, 'PUSH_FAILED', 'Push delivery failed. Try again.');
    }

    await db.query('UPDATE location_requests SET fcm_message_id = $2 WHERE id = $1', [requestId, messageId]);
    await db.query('UPDATE devices SET last_command_at = to_timestamp($2/1000.0) WHERE id = $1', [
      device.id,
      nowMs,
    ]);

    return res.status(202).json({
      request_id: requestId,
      device_id: device.id,
      status: 'pending',
      issued_at: issuedAt,
      expires_at: expiresAt,
      expires_in_seconds: config.requestTtlSeconds,
      delivery: 'accepted_by_fcm',
    });
  });

  // ---------------------------------------------------- latest location + request
  router.get('/:deviceId/location', requireUser, async (req, res) => {
    const device = await ownedDevice(req.user.id, req.params.deviceId);
    if (!device) return fail(res, 404, 'DEVICE_NOT_FOUND', 'No such device');

    const nowMs = now();
    await expirePending(device.id, nowMs);

    const request = await db.one(
      'SELECT * FROM location_requests WHERE device_id = $1 ORDER BY created_at DESC LIMIT 1',
      [device.id]
    );
    const locationRow = await db.one(
      'SELECT * FROM device_locations WHERE device_id = $1 ORDER BY captured_at DESC, id DESC LIMIT 1',
      [device.id]
    );

    return res.json({
      device: serializeDevice(device),
      request: serializeRequest(request),
      location: locationRow
        ? { ...serializeLocation(locationRow, nowMs), request_id: locationRow.request_id }
        : null,
    });
  });

  // --------------------------------------------------------- status (no coordinates)
  router.get('/:deviceId/status', requireUser, async (req, res) => {
    const device = await ownedDevice(req.user.id, req.params.deviceId);
    if (!device) return fail(res, 404, 'DEVICE_NOT_FOUND', 'No such device');

    const nowMs = now();
    await expirePending(device.id, nowMs);
    const request = await db.one(
      'SELECT * FROM location_requests WHERE device_id = $1 ORDER BY created_at DESC LIMIT 1',
      [device.id]
    );

    return res.json({
      device: serializeDevice(device),
      latest_request: serializeRequest(request),
    });
  });

  return router;
}
