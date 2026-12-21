import { Router } from 'express';
import { randomUUID } from 'node:crypto';
import bcrypt from 'bcryptjs';
import { z } from 'zod';
import { fail, parseBody } from '../http.js';
import { safeEqual } from '../crypto.js';
import { issueToken, requireUser } from '../middleware/auth.js';
import { ipLimiter } from '../middleware/expressLimit.js';
import { serializeDevice } from '../serialize.js';

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
// Precomputed hash used to equalize timing when the email does not exist.
const DUMMY_HASH = bcrypt.hashSync('pocketfinder-dummy-password', 11);

const registerSchema = z.object({
  email: z.string().trim().max(254).regex(EMAIL_RE, 'Enter a valid email address'),
  password: z.string().min(10, 'Password must be at least 10 characters').max(200),
  registration_secret: z.string().max(512).optional().default(''),
});

const loginSchema = z.object({
  email: z.string().trim().max(254).regex(EMAIL_RE, 'Enter a valid email address'),
  password: z.string().min(1).max(200),
});

export function authRouter({ config, db }) {
  const router = Router();
  const loginLimiter = ipLimiter(config.rateLimitsEnabled, { windowMs: 15 * 60_000, limit: 20 });
  const registerLimiter = ipLimiter(config.rateLimitsEnabled, { windowMs: 15 * 60_000, limit: 10 });
  const user = requireUser({ config });

  router.post('/register', registerLimiter, async (req, res) => {
    const body = parseBody(res, registerSchema, req.body);
    if (!body) return;

    if (config.registrationSecret) {
      if (!safeEqual(body.registration_secret, config.registrationSecret)) {
        return fail(res, 403, 'FORBIDDEN', 'Registration secret is invalid');
      }
    } else {
      const count = await db.one('SELECT count(*)::int AS n FROM users');
      if (count.n > 0) {
        return fail(res, 403, 'FORBIDDEN', 'Registration is closed');
      }
    }

    const id = randomUUID();
    const email = body.email.toLowerCase();
    const hash = await bcrypt.hash(body.password, 11);
    try {
      await db.query('INSERT INTO users (id, email, password_hash) VALUES ($1, $2, $3)', [id, email, hash]);
    } catch (err) {
      if (err && err.code === '23505') {
        return fail(res, 409, 'EMAIL_TAKEN', 'An account with this email already exists');
      }
      throw err;
    }
    return res.status(201).json({ token: issueToken(config, { id, email }), user: { id, email } });
  });

  router.post('/login', loginLimiter, async (req, res) => {
    const body = parseBody(res, loginSchema, req.body);
    if (!body) return;

    const row = await db.one('SELECT id, email, password_hash FROM users WHERE lower(email) = lower($1)', [body.email]);
    const ok = await bcrypt.compare(body.password, row ? row.password_hash : DUMMY_HASH);
    if (!row || !ok) return fail(res, 401, 'UNAUTHORIZED', 'Wrong email or password');
    return res.json({ token: issueToken(config, row), user: { id: row.id, email: row.email } });
  });

  router.get('/me', user, async (req, res) => {
    const account = await db.one('SELECT id, email, created_at FROM users WHERE id = $1', [req.user.id]);
    if (!account) return fail(res, 401, 'UNAUTHORIZED', 'Account no longer exists');
    const devices = await db.query(
      'SELECT * FROM devices WHERE user_id = $1 AND revoked_at IS NULL ORDER BY registered_at DESC',
      [req.user.id]
    );
    return res.json({
      user: { id: account.id, email: account.email, created_at: account.created_at },
      devices: devices.rows.map(serializeDevice),
    });
  });

  return router;
}
