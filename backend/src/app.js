import express from 'express';
import helmet from 'helmet';
import fs from 'node:fs';
import path from 'node:path';
import { fail } from './http.js';
import { HttpError } from './http.js';
import { authRouter } from './routes/auth.js';
import { deviceApiRouter } from './routes/deviceApi.js';
import { ownerApiRouter } from './routes/ownerApi.js';
import { deviceAuth } from './middleware/deviceAuth.js';

/**
 * Builds the Express application. Dependencies are injected so tests can use a
 * real PostgreSQL database and a fake FCM transport with a frozen clock.
 */
export function createApp({ config, db, fcm, now = () => Date.now() }) {
  const app = express();
  app.disable('x-powered-by');
  if (config.trustProxy) app.set('trust proxy', 1);

  app.use(helmet({ contentSecurityPolicy: false, crossOriginResourcePolicy: false }));

  if (config.corsOrigin) {
    app.use((req, res, next) => {
      res.setHeader('Access-Control-Allow-Origin', config.corsOrigin);
      res.setHeader('Vary', 'Origin');
      res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type');
      res.setHeader('Access-Control-Allow-Methods', 'GET, POST, PUT, OPTIONS');
      if (req.method === 'OPTIONS') return res.sendStatus(204);
      return next();
    });
  }

  // Raw body bytes are preserved for device signature verification.
  app.use(
    express.json({
      limit: '16kb',
      verify: (req, res, buf) => {
        req.rawBody = buf;
      },
    })
  );

  app.get('/healthz', async (req, res) => {
    await db.query('SELECT 1');
    res.json({ ok: true, fcm: fcm.enabled ? 'configured' : 'not_configured' });
  });

  app.use('/api/auth', authRouter({ config, db, now }));
  const deviceAuthMiddleware = deviceAuth({ db, now });
  app.use('/api/devices', deviceApiRouter({ config, db, now, deviceAuth: deviceAuthMiddleware }));
  app.use('/api/devices', ownerApiRouter({ config, db, now, fcm }));

  // Serve the built dashboard when present (same-origin deployment).
  if (config.dashboardDist) {
    const dist = path.resolve(config.dashboardDist);
    const indexHtml = path.join(dist, 'index.html');
    if (fs.existsSync(indexHtml)) {
      app.use(express.static(dist, { index: 'index.html', maxAge: '1h' }));
      app.use((req, res, next) => {
        if (req.method !== 'GET' || req.path.startsWith('/api/') || req.path === '/healthz') return next();
        return res.sendFile(indexHtml);
      });
    }
  }

  app.use((req, res) => fail(res, 404, 'NOT_FOUND', 'No such endpoint'));

  // eslint-disable-next-line no-unused-vars
  app.use((err, req, res, next) => {
    if (res.headersSent) return next(err);
    if (err && err.type === 'entity.parse.failed') {
      return fail(res, 400, 'BAD_REQUEST', 'Invalid JSON body');
    }
    if (err && err.type === 'entity.too.large') {
      return fail(res, 413, 'PAYLOAD_TOO_LARGE', 'Request body is too large');
    }
    if (err instanceof HttpError) {
      return fail(res, err.status, err.code, err.message);
    }
    // Never log request bodies or credentials.
    console.error('[pocketfinder] unhandled error:', err?.message || err);
    return fail(res, 500, 'INTERNAL', 'Internal server error');
  });

  return app;
}
