// Generates the backend's ECDSA P-256 command-signing keypair.
//   npm run keygen
// Writes keys/command-signing-key.pem (never commit) and prints the matching
// PUBLIC key for android/gradle.properties (PF_COMMAND_PUBKEY_B64).
import { generateKeyPairSync, randomBytes } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const keysDir = path.join(root, 'keys');
const keyFile = path.join(keysDir, 'command-signing-key.pem');
const force = process.argv.includes('--force');

if (fs.existsSync(keyFile) && !force) {
  console.error(`${keyFile} already exists. Re-run with --force to rotate it (all installed APKs will then reject commands until rebuilt with the new public key).`);
  process.exit(1);
}

fs.mkdirSync(keysDir, { recursive: true, mode: 0o700 });
const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
const pem = privateKey.export({ type: 'pkcs8', format: 'pem' });
fs.writeFileSync(keyFile, pem, { mode: 0o600 });

const spkiB64 = publicKey.export({ type: 'spki', format: 'der' }).toString('base64');

console.log(`Wrote ${keyFile} (mode 600).`);
console.log('\nAdd to android/gradle.properties (or ~/.gradle/gradle.properties):\n');
console.log(`PF_COMMAND_PUBKEY_B64=${spkiB64}`);
console.log('\nAnd a fresh JWT secret for backend/.env:\n');
console.log(`JWT_SECRET=${randomBytes(48).toString('base64url')}`);
