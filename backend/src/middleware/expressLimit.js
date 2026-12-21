import { rateLimit } from 'express-rate-limit';
import { fail } from '../http.js';

/** IP-based limiter for low-volume auth/enrollment endpoints. Disabled in tests. */
export function ipLimiter(enabled, { windowMs, limit }) {
  if (!enabled) return (req, res, next) => next();
  return rateLimit({
    windowMs,
    limit,
    standardHeaders: 'draft-7',
    legacyHeaders: false,
    handler: (req, res) => fail(res, 429, 'RATE_LIMITED', 'Too many requests; try again later'),
  });
}
