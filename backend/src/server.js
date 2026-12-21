import 'dotenv/config';
import { loadConfig } from './config.js';
import { createDb } from './db.js';
import { createFcm } from './services/fcm.js';
import { createApp } from './app.js';

const config = loadConfig(process.env);
const db = createDb(config.databaseUrl);
const fcm = createFcm(config);

const app = createApp({ config, db, fcm });
const server = app.listen(config.port, () => {
  console.log(`[pocketfinder] backend listening on :${config.port}`);
  console.log(`[pocketfinder] FCM: ${fcm.enabled ? 'configured' : 'NOT configured (lookups will fail until keys/firebase-service-account.json exists)'}`);
  console.log(`[pocketfinder] registration: ${config.registrationSecret ? 'requires REGISTRATION_SECRET' : 'bootstrap (first user only)'}`);
});

async function shutdown(signal) {
  console.log(`[pocketfinder] ${signal} received, shutting down`);
  server.close(async () => {
    try {
      await db.close();
    } finally {
      process.exit(0);
    }
  });
  setTimeout(() => process.exit(1), 8000).unref();
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
