import jwt from 'jsonwebtoken';
import { fail } from '../http.js';

export const JWT_ISSUER = 'pocketfinder';
export const JWT_AUDIENCE = 'pocketfinder-dashboard';

export function issueToken(config, user) {
  return jwt.sign({ email: user.email }, config.jwtSecret, {
    algorithm: 'HS256',
    subject: user.id,
    issuer: JWT_ISSUER,
    audience: JWT_AUDIENCE,
    expiresIn: config.jwtTtlSeconds,
  });
}

export function requireUser({ config }) {
  return function requireUserMiddleware(req, res, next) {
    const header = req.get('authorization') || '';
    if (!header.startsWith('Bearer ')) {
      return fail(res, 401, 'UNAUTHORIZED', 'Login required');
    }
    try {
      const payload = jwt.verify(header.slice(7).trim(), config.jwtSecret, {
        algorithms: ['HS256'],
        issuer: JWT_ISSUER,
        audience: JWT_AUDIENCE,
      });
      if (typeof payload !== 'object' || !payload.sub) throw new Error('bad token');
      req.user = { id: payload.sub, email: payload.email };
      return next();
    } catch {
      return fail(res, 401, 'UNAUTHORIZED', 'Invalid or expired session');
    }
  };
}
