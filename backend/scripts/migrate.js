import 'dotenv/config';
import { createDb } from '../src/db.js';
import { runMigrations } from '../src/migrate.js';

if (!process.env.DATABASE_URL) {
  console.error('DATABASE_URL is required');
  process.exit(1);
}

const db = createDb(process.env.DATABASE_URL);
try {
  const applied = await runMigrations(db);
  console.log(applied.length ? `Applied: ${applied.join(', ')}` : 'Database is already up to date.');
} finally {
  await db.close();
}
