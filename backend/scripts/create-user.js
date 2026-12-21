// Creates (or updates the password of) a dashboard owner account.
//   node scripts/create-user.js owner@example.com "a long passphrase"
import 'dotenv/config';
import { randomUUID } from 'node:crypto';
import bcrypt from 'bcryptjs';
import { createDb } from '../src/db.js';

const [email, password] = process.argv.slice(2);
if (!email || !password) {
  console.error('Usage: node scripts/create-user.js <email> <password (min 10 chars)>');
  process.exit(1);
}
if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
  console.error('Invalid email address');
  process.exit(1);
}
if (password.length < 10) {
  console.error('Password must be at least 10 characters');
  process.exit(1);
}
if (!process.env.DATABASE_URL) {
  console.error('DATABASE_URL is required');
  process.exit(1);
}

const db = createDb(process.env.DATABASE_URL);
try {
  const hash = await bcrypt.hash(password, 11);
  const existing = await db.one('SELECT id FROM users WHERE lower(email) = lower($1)', [email]);
  if (existing) {
    await db.query('UPDATE users SET password_hash = $2 WHERE id = $1', [existing.id, hash]);
    console.log(`Updated password for ${email} (${existing.id})`);
  } else {
    const id = randomUUID();
    await db.query('INSERT INTO users (id, email, password_hash) VALUES ($1, $2, $3)', [id, email.toLowerCase(), hash]);
    console.log(`Created ${email} (${id})`);
  }
} finally {
  await db.close();
}
