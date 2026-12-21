// Prints Render-ready environment variable values for the two secrets that
// are stored as files locally (and therefore missing from a fresh git clone).
//
//   node scripts/render-env.js
//
// Copy the value printed under each heading into the matching Environment
// variable in the Render dashboard. Output contains private keys: do not paste
// it into chat, issues, or commits.
import 'dotenv/config';
import fs from 'node:fs';

function commandKeyValue(env) {
  if (env.COMMAND_SIGNING_KEY) return env.COMMAND_SIGNING_KEY.replace(/\\n/g, '\n');
  const file = env.COMMAND_KEY_FILE || './keys/command-signing-key.pem';
  return fs.readFileSync(file, 'utf8');
}

function serviceAccountValue(env) {
  if (env.FCM_SERVICE_ACCOUNT_JSON) return JSON.stringify(JSON.parse(env.FCM_SERVICE_ACCOUNT_JSON));
  const file = env.FCM_SERVICE_ACCOUNT_FILE;
  if (!file) throw new Error('Neither FCM_SERVICE_ACCOUNT_JSON nor FCM_SERVICE_ACCOUNT_FILE is set in backend/.env');
  return JSON.stringify(JSON.parse(fs.readFileSync(file, 'utf8')));
}

const env = process.env;
const key = commandKeyValue(env);
const account = serviceAccountValue(env);

// Escape newlines as a literal \n so the PEM fits on one line in the Render UI.
const keySingleLine = key.replace(/\r?\n/g, '\\n');

console.log('# Paste each value below into the matching variable in Render -> Environment.');
console.log('# Do not include the heading line itself.\n');
console.log('COMMAND_SIGNING_KEY');
console.log(keySingleLine);
console.log('');
console.log('FCM_SERVICE_ACCOUNT_JSON');
console.log(account);
console.log('');
console.log('# Also required on Render:');
console.log('#   DATABASE_URL   = Render PostgreSQL "Internal Database URL"');
console.log('#   JWT_SECRET     = ' + (env.JWT_SECRET ? 'reuse the value from backend/.env (already set locally)' : 'a random string of 48+ chars'));
console.log('# Remove COMMAND_KEY_FILE and FCM_SERVICE_ACCOUNT_FILE on Render: those files are not deployed.');
