// Synthetic loopback micro-benchmark for the PocketFinder backend.
//   npm run bench
// Starts a throwaway real PostgreSQL (embedded-postgres, devDependency), runs the
// Express app on 127.0.0.1 with a fake FCM transport, and times three request
// classes. This measures local backend overhead only: one process, loopback
// HTTP, same machine for DB and API. It is NOT a production capacity estimate.
import os from 'node:os';
import { loadConfig } from '../src/config.js';
import { createApp } from '../src/app.js';
import { DeviceSim, fakeFcm, httpJson, startTestDb } from '../test/helpers.js';

const N_SIGNED = 300;
const N_JWT = 300;
const N_LOOKUPS = 100;

function stats(samplesMs) {
  const s = [...samplesMs].sort((a, b) => a - b);
  const pick = (p) => s[Math.min(s.length - 1, Math.max(0, Math.ceil(p * s.length) - 1))];
  const sum = s.reduce((a, b) => a + b, 0);
  return {
    count: s.length,
    mean: sum / s.length,
    p50: pick(0.5),
    p95: pick(0.95),
    p99: pick(0.99),
    max: s[s.length - 1],
    rps: (s.length / sum) * 1000,
  };
}

async function time(fn) {
  const t0 = process.hrtime.bigint();
  const out = await fn();
  const ms = Number(process.hrtime.bigint() - t0) / 1e6;
  return { ms, out };
}

const fmt = (s) =>
  `${s.count} req | mean ${s.mean.toFixed(2)} ms | p50 ${s.p50.toFixed(2)} ms | p95 ${s.p95.toFixed(2)} ms | p99 ${s.p99.toFixed(2)} ms | max ${s.max.toFixed(2)} ms | ${s.rps.toFixed(0)} req/s`;

const pgdb = await startTestDb(55434);
let server;
try {
  const { generateKeyPairSync } = await import('node:crypto');
  const cmd = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const config = loadConfig({
    DATABASE_URL: pgdb.url,
    JWT_SECRET: 'bench-jwt-secret-0123456789-abcdefghijklmnop',
    COMMAND_SIGNING_KEY: cmd.privateKey.export({ type: 'pkcs8', format: 'pem' }),
    RATE_LIMITS_ENABLED: 'false',
    FIND_RATE_LIMIT_PER_MINUTE: '60',
    REQUEST_TTL_SECONDS: '60',
  });

  const clk = { t: Date.now() };
  const now = () => clk.t;
  const fcm = fakeFcm();
  const app = createApp({ config, db: pgdb.db, fcm, now });
  server = await new Promise((resolve) => {
    const s = app.listen(0, '127.0.0.1', () => resolve(s));
  });
  const base = `http://127.0.0.1:${server.address().port}`;

  const pgVersion = (await pgdb.db.one('SELECT version() AS v')).v.split(' on ')[0];

  // Seed: owner + one enrolled, claimed device.
  const owner = await httpJson(base, 'POST', '/api/auth/register', {
    body: { email: 'bench@example.com', password: 'benchmark password 123' },
  });
  const token = owner.json.token;
  const sim = new DeviceSim(base, now);
  const reg = await sim.register({ fcmToken: 'bench-fcm-token' });
  await httpJson(base, 'POST', '/api/devices/claim', {
    token,
    body: { claim_code: reg.json.claim_code },
  });
  const deviceId = sim.deviceId;

  // Warm-up (JIT, pooled DB connection).
  for (let i = 0; i < 20; i += 1) {
    await sim.signed('GET', '/api/devices/me');
    await httpJson(base, 'GET', '/api/devices', { token });
  }

  // A: device-authenticated request (client ECDSA sign + server ECDSA verify + nonce insert).
  const signedSamples = [];
  for (let i = 0; i < N_SIGNED; i += 1) {
    const { ms, out } = await time(() => sim.signed('GET', '/api/devices/me'));
    if (out.status !== 200) throw new Error(`signed request failed: ${out.status} ${out.text}`);
    signedSamples.push(ms);
  }

  // B: owner JWT request (JWT verify + ownership-scoped query).
  const jwtSamples = [];
  for (let i = 0; i < N_JWT; i += 1) {
    const { ms, out } = await time(() => httpJson(base, 'GET', '/api/devices', { token }));
    if (out.status !== 200) throw new Error(`jwt request failed: ${out.status} ${out.text}`);
    jwtSamples.push(ms);
  }

  // C: full lookup round trip = POST find (JWT, ownership, sign, push, insert request)
  //    + POST location-response (device ECDSA, tx: insert location, complete, retention prune).
  //    Device signing time is included because DeviceSim signs like the phone does.
  const lookupSamples = [];
  const cycleSamples = [];
  for (let i = 0; i < N_LOOKUPS; i += 1) {
    clk.t += 61_000;
    const cycleStart = process.hrtime.bigint();
    const find = await httpJson(base, 'POST', `/api/devices/${deviceId}/find`, { token });
    if (find.status !== 202) throw new Error(`find failed: ${find.status} ${find.text}`);
    const requestId = find.json.request_id;
    const location = {
      latitude: 19.07609,
      longitude: 72.877426,
      accuracy: 8.5,
      provider: 'fused',
      is_cached: false,
      timestamp: new Date(clk.t).toISOString(),
    };
    const { ms, out } = await time(() => sim.respond(requestId, { location, battery: 70 }));
    if (out.status !== 200) throw new Error(`response failed: ${out.status} ${out.text}`);
    cycleSamples.push(Number(process.hrtime.bigint() - cycleStart) / 1e6);
    lookupSamples.push(ms);
  }

  console.log('PocketFinder backend micro-benchmark (loopback, synthetic)');
  console.log(`Date: ${new Date().toISOString()}`);
  console.log(`Node: ${process.version} | OS: ${os.type()} ${os.release()} ${os.arch()} | CPU: ${os.cpus()[0]?.model} (${os.cpus().length} logical) | RAM: ${(os.totalmem() / 1024 ** 3).toFixed(1)} GiB`);
  console.log(`Database: ${pgVersion} (embedded-postgres, same machine)`);
  console.log('Transport: global fetch (undici) over 127.0.0.1; single backend process; fake FCM (no network).');
  console.log('');
  console.log(`A. Signed device request  GET /api/devices/me          : ${fmt(stats(signedSamples))}`);
  console.log(`B. Owner JWT request      GET /api/devices             : ${fmt(stats(jwtSamples))}`);
  console.log('C. Location upload leg    POST /api/devices/location-response (device ECDSA + tx): ' + fmt(stats(lookupSamples)));
  console.log('D. Full lookup cycle      POST /find + POST /location-response (fake FCM, no network): ' + fmt(stats(cycleSamples)));
} finally {
  if (server) {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
  }
  await pgdb.stop();
}
