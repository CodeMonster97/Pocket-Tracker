import { Router } from 'express';
import { z } from 'zod';
import { fail, parseBody, parseIso } from '../http.js';
import {
  enrollmentCanonical,
  iso,
  newClaimCode,
  randomId,
  sha256Hex,
  verifyEcdsa,
} from '../crypto.js';
import { ipLimiter } from '../middleware/expressLimit.js';

const CLAIM_TTL_MS = 15 * 60_000;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const B64_RE = /^[A-Za-z0-9+/]+={0,2}$/;
const ISO_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?(Z|[+-]\d{2}:\d{2})$/;
const isoString = z.string().regex(ISO_RE, 'Expected an ISO-8601 timestamp');

const registerSchema = z.object({
  installation_id: z.string().regex(UUID_RE, 'Invalid installation id'),
  public_key: z.string().min(40).max(512).regex(B64_RE, 'Invalid public key'),
  fcm_token: z.string().min(8).max(4096),
  timestamp_ms: z.number().int().nonnegative(),
  enrollment_sig: z.string().min(20).max(256),
  app_version: z.string().max(32).optional().default(''),
  android_version: z.string().max(32).optional().default(''),
  sdk_int: z.number().int().min(21).max(100).optional(),
  manufacturer: z.string().max(64).optional().default(''),
  model: z.string().max(64).optional().default(''),
  permissions: z
    .record(z.string(), z.union([z.boolean(), z.number(), z.string(), z.null()]))
    .optional()
    .default({}),
});

const tokenSchema = z.object({ fcm_token: z.string().min(8).max(4096) });

const locationSchema = z.object({
  latitude: z.number().min(-90).max(90),
  longitude: z.number().min(-180).max(180),
  accuracy: z.number().positive().max(200_000),
  altitude: z.number().finite().min(-1000).max(100_000).nullable().optional(),
  speed: z.number().finite().min(0).max(1000).nullable().optional(),
  bearing: z.number().finite().min(0).max(360).nullable().optional(),
  provider: z.string().min(1).max(32),
  is_cached: z.boolean(),
  timestamp: isoString,
});

const responseSchema = z.object({
  request_id: z.string().regex(/^req_[0-9a-f]{24}$/, 'Invalid request id'),
  device_id: z.string().min(1).max(64),
  sent_at: isoString.optional(),
  battery_percentage: z.number().int().min(0).max(100).nullable().optional(),
  location: locationSchema.nullable().optional(),
  error: z
    .object({ code: z.string().min(1).max(64), message: z.string().max(500) })
    .nullable()
    .optional(),
});

/**
 * Device-facing endpoints. Only /register is unauthenticated, and it requires a
 * proof-of-possession signature from the key being enrolled. Everything else is
 * authenticated by the deviceAuth middleware (ECDSA + nonce).
 */
export function deviceApiRouter({ config, db, now, deviceAuth }) {
  const router = Router();
  const registerLimiter = ipLimiter(config.rateLimitsEnabled, { windowMs: 15 * 60_000, limit: 60 });

  // ---------------------------------------------------------------- enroll
  router.post('/register', registerLimiter, async (req, res) => {
    const body = parseBody(res, registerSchema, req.body);
    if (!body) return;

    const nowMs = now();
    if (Math.abs(nowMs - body.timestamp_ms) > 5 * 60_000) {
      return fail(res, 400, 'CLOCK_SKEW', 'Enrollment timestamp is outside the allowed window');
    }
    const proof = enrollmentCanonical(body.installation_id, body.public_key, body.timestamp_ms);
    if (!verifyEcdsa(body.public_key, proof, body.enrollment_sig)) {
      return fail(res, 400, 'BAD_REQUEST', 'Enrollment proof is invalid');
    }

    // Auto-claim: if OWNER_EMAIL is configured bind that account; otherwise bind
    // the first account created (the owner of a single-owner deployment).
    const owner = !config.autoClaimSingleOwner
      ? null
      : config.ownerEmail
        ? await db.one('SELECT id FROM users WHERE lower(email) = lower($1)', [config.ownerEmail])
        : await db.one('SELECT id FROM users ORDER BY created_at ASC, id ASC LIMIT 1');

    const outcome = await db.tx(async (c) => {
      const existing = (
        await c.query('SELECT * FROM devices WHERE installation_id = $1 FOR UPDATE', [body.installation_id])
      ).rows[0];

      let device;
      let rotatedKey = false;

      if (!existing) {
        const id = randomId('dev_', 12);
        device = (
          await c.query(
            `INSERT INTO devices (id, installation_id, user_id, public_key, fcm_token, token_updated_at,
               manufacturer, model, android_version, sdk_int, app_version, permissions,
               registration_status, registered_at, last_seen_at)
             VALUES ($1,$2,$3,$4,$5,to_timestamp($6/1000.0),$7,$8,$9,$10,$11,$12::jsonb,$13,to_timestamp($6/1000.0),to_timestamp($6/1000.0))
             RETURNING *`,
            [
              id, body.installation_id, owner ? owner.id : null, body.public_key, body.fcm_token, nowMs,
              body.manufacturer, body.model, body.android_version, body.sdk_int ?? null, body.app_version,
              JSON.stringify(body.permissions), owner ? 'active' : 'pending_claim',
            ]
          )
        ).rows[0];
      } else {
        const sameKey = existing.public_key === body.public_key;
        rotatedKey = !sameKey;
        // A different key for the same installation means the old key is gone (or was
        // replaced). Ownership is cleared and must be re-established with a new code.
        device = (
          await c.query(
            `UPDATE devices SET public_key = $2,
               user_id = CASE WHEN $3 THEN $4 ELSE user_id END,
               registration_status = CASE WHEN $3 THEN $5 ELSE registration_status END,
               fcm_token = $6, token_updated_at = to_timestamp($7/1000.0),
               manufacturer = $8, model = $9, android_version = $10, sdk_int = $11, app_version = $12,
               permissions = $13::jsonb, last_seen_at = to_timestamp($7/1000.0), fcm_failure_count = 0,
               claim_code_hash = CASE WHEN $3 THEN NULL ELSE claim_code_hash END,
               claim_code_expires_at = CASE WHEN $3 THEN NULL ELSE claim_code_expires_at END,
               revoked_at = CASE WHEN $3 THEN NULL ELSE revoked_at END
             WHERE id = $1 RETURNING *`,
            [
              existing.id, body.public_key, rotatedKey, owner ? owner.id : null,
              owner ? 'active' : 'pending_claim', body.fcm_token, nowMs, body.manufacturer, body.model,
              body.android_version, body.sdk_int ?? null, body.app_version, JSON.stringify(body.permissions),
            ]
          )
        ).rows[0];
      }

      // Personal single-owner mode binds a pending device on any later registration.
      if (!device.user_id && owner) {
        device = (
          await c.query(
            "UPDATE devices SET user_id = $2, registration_status = 'active', claim_code_hash = NULL, claim_code_expires_at = NULL WHERE id = $1 RETURNING *",
            [device.id, owner.id]
          )
        ).rows[0];
      }

      let claimCode = null;
      let claimExpiresAt = null;
      if (!device.user_id) {
        claimCode = newClaimCode();
        claimExpiresAt = nowMs + CLAIM_TTL_MS;
        await c.query(
          'UPDATE devices SET claim_code_hash = $2, claim_code_expires_at = to_timestamp($3/1000.0) WHERE id = $1',
          [device.id, sha256Hex(claimCode), claimExpiresAt]
        );
      }
      return { device, claimCode, claimExpiresAt, rotatedKey };
    });

    return res.status(200).json({
      device_id: outcome.device.id,
      registration_status: outcome.device.user_id ? 'active' : 'pending_claim',
      claimed: outcome.device.user_id != null,
      claim_code: outcome.claimCode,
      claim_expires_at: outcome.claimExpiresAt ? iso(outcome.claimExpiresAt) : null,
      key_rotated: outcome.rotatedKey,
    });
  });

  // ---------------------------------------------------------- token update
  router.put('/token', deviceAuth, async (req, res) => {
    const body = parseBody(res, tokenSchema, req.body);
    if (!body) return;
    const nowMs = now();
    await db.query(
      `UPDATE devices SET fcm_token = $2, token_updated_at = to_timestamp($3/1000.0),
         last_seen_at = to_timestamp($3/1000.0), fcm_failure_count = 0
       WHERE id = $1`,
      [req.device.id, body.fcm_token, nowMs]
    );
    return res.json({ ok: true });
  });

  // ------------------------------------------------------- own device info
  router.get('/me', deviceAuth, async (req, res) => {
    const nowMs = now();
    const device = await db.one(
      `UPDATE devices SET last_seen_at = to_timestamp($2/1000.0)
       WHERE id = $1 RETURNING id, user_id, registration_status, revoked_at`,
      [req.device.id, nowMs]
    );
    return res.json({
      device_id: device.id,
      claimed: device.user_id != null,
      registration_status: device.registration_status,
    });
  });

  // -------------------------------------------------------- location result
  router.post('/location-response', deviceAuth, async (req, res) => {
    const body = parseBody(res, responseSchema, req.body);
    if (!body) return;
    if (body.device_id !== req.device.id) {
      return fail(res, 403, 'FORBIDDEN', 'Request does not belong to this device');
    }
    const hasLocation = body.location != null;
    const hasError = body.error != null;
    if (hasLocation === hasError) {
      return fail(res, 400, 'BAD_REQUEST', 'Provide exactly one of location or error');
    }

    const nowMs = now();
    let capturedMs = null;
    if (hasLocation) {
      capturedMs = parseIso(body.location.timestamp);
      if (capturedMs == null) return fail(res, 400, 'BAD_REQUEST', 'location.timestamp must be ISO-8601');
      if (capturedMs > nowMs + 5 * 60_000) {
        return fail(res, 400, 'BAD_REQUEST', 'location.timestamp is in the future');
      }
      if (capturedMs < nowMs - 24 * 3600_000) {
        return fail(res, 400, 'BAD_REQUEST', 'Location fix is too old to accept');
      }
    }

    const outcome = await db.tx(async (c) => {
      const rq = (
        await c.query('SELECT * FROM location_requests WHERE id = $1 AND device_id = $2 FOR UPDATE', [
          body.request_id,
          req.device.id,
        ])
      ).rows[0];
      if (!rq) return { status: 404, code: 'REQUEST_NOT_FOUND', message: 'No such request for this device' };

      if (rq.request_status === 'completed' || rq.request_status === 'failed') {
        // Idempotent: a retry after a lost response must not fail or duplicate.
        return { status: 200, payload: { status: rq.request_status, duplicate: true } };
      }
      if (rq.request_status === 'expired') {
        return { status: 410, code: 'REQUEST_EXPIRED', message: 'The request expired before a result arrived' };
      }
      const expiresMs = new Date(rq.expires_at).getTime();
      if (nowMs > expiresMs + config.requestGraceSeconds * 1000) {
        await c.query(
          "UPDATE location_requests SET request_status = 'expired', completed_at = to_timestamp($2/1000.0) WHERE id = $1",
          [rq.id, nowMs]
        );
        return { status: 410, code: 'REQUEST_EXPIRED', message: 'The request expired before a result arrived' };
      }

      await c.query('UPDATE devices SET last_seen_at = to_timestamp($2/1000.0) WHERE id = $1', [
        req.device.id,
        nowMs,
      ]);

      if (hasError) {
        const code = /^[A-Z][A-Z0-9_]{1,47}$/.test(body.error.code) ? body.error.code : 'DEVICE_ERROR';
        const message = String(body.error.message || '').slice(0, 500);
        await c.query(
          `UPDATE location_requests SET request_status = 'failed', completed_at = to_timestamp($2/1000.0),
             error_code = $3, error_message = $4 WHERE id = $1`,
          [rq.id, nowMs, code, message]
        );
        return { status: 200, payload: { status: 'failed', error_code: code } };
      }

      const loc = body.location;
      const inserted = await c.query(
        `INSERT INTO device_locations (device_id, request_id, latitude, longitude, accuracy, altitude, speed,
           bearing, provider, is_cached, battery_percentage, captured_at, received_at)
         VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,to_timestamp($12/1000.0),to_timestamp($13/1000.0))
         RETURNING id`,
        [
          req.device.id, rq.id, loc.latitude, loc.longitude, loc.accuracy,
          loc.altitude ?? null, loc.speed ?? null, loc.bearing ?? null, loc.provider, loc.is_cached,
          body.battery_percentage ?? null, capturedMs, nowMs,
        ]
      );
      await c.query(
        `UPDATE location_requests SET request_status = 'completed', completed_at = to_timestamp($2/1000.0),
           error_code = NULL, error_message = NULL WHERE id = $1`,
        [rq.id, nowMs]
      );

      // Retention: keep only the newest N fixes per device; prune old requests lazily.
      await c.query(
        `DELETE FROM device_locations WHERE device_id = $1 AND id NOT IN (
           SELECT id FROM device_locations WHERE device_id = $1 ORDER BY captured_at DESC, id DESC LIMIT $2
         )`,
        [req.device.id, config.locationHistoryLimit]
      );
      await c.query(
        "DELETE FROM location_requests WHERE device_id = $1 AND created_at < to_timestamp($2/1000.0) - interval '30 days'",
        [req.device.id, nowMs]
      );

      return { status: 200, payload: { status: 'completed', location_id: Number(inserted.rows[0].id) } };
    });

    if (outcome.code) return fail(res, outcome.status, outcome.code, outcome.message);
    return res.status(outcome.status).json(outcome.payload);
  });

  return router;
}
