import { sha256Hex, verifyEcdsa, requestCanonical } from '../crypto.js';
import { fail } from '../http.js';

const TS_RE = /^\d{1,16}$/;
const NONCE_RE = /^[A-Za-z0-9_-]{16,64}$/;

/**
 * Authenticates an Android device by its AndroidKeyStore-held EC key.
 *
 * Required headers: X-PF-Device, X-PF-Timestamp (ms), X-PF-Nonce, X-PF-Signature.
 * The signature covers the exact method, path and raw body bytes, so nothing in
 * the request can be altered or replayed.
 */
export function deviceAuth({ db, now }) {
  let counter = 0;

  return async function deviceAuthMiddleware(req, res, next) {
    try {
      const deviceId = req.get('x-pf-device');
      const ts = req.get('x-pf-timestamp');
      const nonce = req.get('x-pf-nonce');
      const sig = req.get('x-pf-signature');

      if (!deviceId || !ts || !nonce || !sig) {
        return fail(res, 401, 'UNAUTHORIZED', 'Device signature required');
      }
      if (!TS_RE.test(ts) || Math.abs(now() - Number(ts)) > 120_000) {
        return fail(res, 401, 'CLOCK_SKEW', 'Request timestamp outside the allowed window');
      }
      if (!NONCE_RE.test(nonce)) {
        return fail(res, 400, 'BAD_REQUEST', 'Invalid nonce');
      }

      const device = await db.one(
        'SELECT id, public_key, user_id, registration_status, revoked_at FROM devices WHERE id = $1',
        [deviceId]
      );
      if (!device || device.revoked_at) {
        return fail(res, 401, 'UNAUTHORIZED', 'Unknown device');
      }

      const raw = req.rawBody && req.rawBody.length ? req.rawBody : Buffer.alloc(0);
      // originalUrl is the full public path (req.path would be relative to the router mount).
      const path = req.originalUrl.split('?')[0];
      const canonical = requestCanonical({
        method: req.method,
        path,
        deviceId,
        timestamp: ts,
        nonce,
        bodySha256Hex: sha256Hex(raw),
      });
      if (!verifyEcdsa(device.public_key, canonical, sig)) {
        return fail(res, 401, 'UNAUTHORIZED', 'Invalid device signature');
      }

      const inserted = await db.query(
        `INSERT INTO device_nonces (device_id, nonce, seen_at)
         VALUES ($1, $2, to_timestamp($3 / 1000.0))
         ON CONFLICT DO NOTHING`,
        [deviceId, nonce, now()]
      );
      if (inserted.rowCount === 0) {
        return fail(res, 401, 'UNAUTHORIZED', 'Replayed request');
      }

      counter += 1;
      if (counter % 200 === 0) {
        db.query(
          "DELETE FROM device_nonces WHERE seen_at < to_timestamp($1 / 1000.0) - interval '15 minutes'",
          [now()]
        ).catch(() => {});
      }

      req.device = device;
      return next();
    } catch (err) {
      return next(err);
    }
  };
}
