// Human-readable explanations for every error code the backend or the phone can emit.
const MESSAGES = {
  PERMISSION_DENIED: 'Location permission is not granted on the phone. Open Compass there and allow precise location.',
  BACKGROUND_PERMISSION_DENIED:
    'The phone only allows location "while using the app". Open Compass → Open Android settings → Permissions → Location → Allow all the time.',
  LOCATION_DISABLED: 'Location services are turned off on the phone. Turn on Location in Android settings.',
  LOCATION_TIMEOUT: 'The phone could not get a fresh fix in time. It may be indoors, underground, or without signal. Try again.',
  LOCATION_UNAVAILABLE: 'The phone has no usable location provider right now. Check that Location is on and try again.',
  APPROXIMATE_ONLY: 'Only approximate location was available, so the position may be far off.',
  FGS_BLOCKED:
    'Android blocked the background lookup (battery restrictions or manufacturer policy). Open Compass on the phone, or allow background activity for it.',
  COMMAND_REJECTED: 'The phone rejected the command signature. Check that the app was built with the backend’s command public key.',
  COMMAND_EXPIRED: 'The command reached the phone after it had already expired.',
  COMMAND_REPLAY: 'The phone ignored a replayed command.',
  CLOCK_SKEW: 'The phone’s clock is too far from the server’s clock. Fix the time on the phone and try again.',
  DEVICE_UNREACHABLE:
    'The phone did not receive the push. Open Compass on the phone once to refresh its push connection, and check battery restrictions.',
  DEVICE_REVOKED: 'This device’s key is no longer accepted. Open Compass on the phone to register again.',
  DEVICE_NOT_REGISTERED: 'The phone is not registered yet. Open Compass on the phone.',
  PUSH_FAILED: 'The push service did not accept the message. Try again in a moment.',
  REQUEST_EXPIRED:
    'The phone did not answer in time. It may be offline, powered off, in deep sleep, force-stopped, or restricted by battery settings.',
  REQUEST_NOT_FOUND: 'That lookup request no longer exists on the server.',
  RATE_LIMITED: 'Too many lookups in a short time. Wait a moment and try again.',
  REQUEST_IN_PROGRESS: 'A lookup is already running for this phone.',
  CLAIM_INVALID: 'That code is not valid or has expired. Open Compass on the phone to get a fresh code.',
  FORBIDDEN: 'You do not have access to that device.',
  UNAUTHORIZED: 'Your session has expired. Sign in again.',
  BAD_REQUEST: 'The request was not valid.',
  INTERNAL: 'The server hit an unexpected error. Try again.',
  NETWORK: 'Cannot reach the server. Check your connection and try again.',
  UPSTREAM_UNAVAILABLE: 'Cannot reach the backend right now. Check your connection and try again.',
};

export function explain(code, fallback) {
  if (code && MESSAGES[code]) return MESSAGES[code];
  return fallback || 'Something went wrong. Try again.';
}

export function accuracyLabel(accuracy) {
  if (!Number.isFinite(accuracy)) return { label: 'Unknown accuracy', level: 'poor' };
  if (accuracy <= 20) return { label: `±${Math.round(accuracy)} m · precise`, level: 'good' };
  if (accuracy <= 100) return { label: `±${Math.round(accuracy)} m · usable`, level: 'ok' };
  if (accuracy <= 1000) return { label: `±${Math.round(accuracy)} m · low accuracy`, level: 'poor' };
  return { label: `±${Math.round(accuracy / 1000)} km · approximate (coarse)`, level: 'poor' };
}

export function formatAge(seconds) {
  if (!Number.isFinite(seconds)) return '';
  const s = Math.max(0, Math.round(seconds));
  if (s < 5) return 'just now';
  if (s < 60) return `${s} s ago`;
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min ago`;
  return `${Math.floor(s / 86400)} d ago`;
}
