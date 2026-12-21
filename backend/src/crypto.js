import {
  createHash,
  createPrivateKey,
  createPublicKey,
  randomBytes,
  randomInt,
  sign,
  timingSafeEqual,
  verify,
} from 'node:crypto';

export const sha256Hex = (data) => createHash('sha256').update(data).digest('hex');

export const iso = (ms) => new Date(ms).toISOString();

export function randomId(prefix, bytes = 12) {
  return `${prefix}${randomBytes(bytes).toString('hex')}`;
}

// ---- Canonical strings. These must match the Android implementation byte for byte. ----

export function commandCanonical({ command, requestId, deviceId, issuedAt, expiresAt, nonce }) {
  return ['PFCMD1', command, requestId, deviceId, issuedAt, expiresAt, nonce].join('\n');
}

export function enrollmentCanonical(installationId, publicKeyB64, timestampMs) {
  return ['PFENROLL1', installationId, publicKeyB64, String(timestampMs)].join('\n');
}

export function requestCanonical({ method, path, deviceId, timestamp, nonce, bodySha256Hex }) {
  return ['PFREQ1', method, path, deviceId, String(timestamp), nonce, bodySha256Hex].join('\n');
}

// ---- ECDSA P-256 / SHA-256, DER signatures, base64url on the wire ----

export function signCommand(privateKeyPem, fields) {
  const key = createPrivateKey(privateKeyPem);
  if (key.asymmetricKeyType !== 'ec') throw new Error('Command signing key must be an EC key');
  return sign('sha256', Buffer.from(commandCanonical(fields), 'utf8'), {
    key,
    dsaEncoding: 'der',
  }).toString('base64url');
}

/** publicKeyDerB64 is SPKI DER base64 (what the device exports from AndroidKeyStore). */
export function verifyEcdsa(publicKeyDerB64, data, signatureB64) {
  try {
    if (!/^[A-Za-z0-9+/]+={0,2}$/.test(publicKeyDerB64)) return false;
    const pub = createPublicKey({
      key: Buffer.from(publicKeyDerB64, 'base64'),
      format: 'der',
      type: 'spki',
    });
    const bytes = Buffer.isBuffer(data) ? data : Buffer.from(data, 'utf8');
    return verify(
      'sha256',
      bytes,
      { key: pub, dsaEncoding: 'der' },
      Buffer.from(signatureB64, 'base64url')
    );
  } catch {
    return false;
  }
}

// ---- Claim codes ----

const CLAIM_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'; // no 0/O/1/I
export const CLAIM_CODE_RE = /^[A-HJ-NP-Z2-9]{8}$/;

export function newClaimCode() {
  let out = '';
  for (let i = 0; i < 8; i += 1) out += CLAIM_ALPHABET[randomInt(0, CLAIM_ALPHABET.length)];
  return out;
}

export function safeEqual(a, b) {
  const x = Buffer.from(String(a ?? ''), 'utf8');
  const y = Buffer.from(String(b ?? ''), 'utf8');
  if (x.length !== y.length) return false;
  return timingSafeEqual(x, y);
}
