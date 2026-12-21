/** Converts DB rows into API shapes. Never returns public keys, hashes or FCM tokens. */

export function serializeDevice(row) {
  return {
    id: row.id,
    registration_status: row.registration_status,
    claimed: row.user_id != null,
    manufacturer: row.manufacturer,
    model: row.model,
    android_version: row.android_version,
    sdk_int: row.sdk_int,
    app_version: row.app_version,
    permissions: row.permissions,
    push_ready: row.fcm_token != null,
    token_updated_at: row.token_updated_at,
    registered_at: row.registered_at,
    last_seen_at: row.last_seen_at,
    last_command_at: row.last_command_at,
  };
}

export function serializeRequest(row) {
  if (!row) return null;
  return {
    id: row.id,
    status: row.request_status,
    created_at: row.created_at,
    expires_at: row.expires_at,
    completed_at: row.completed_at,
    error: row.error_code
      ? { code: row.error_code, message: row.error_message || '' }
      : null,
  };
}

export function serializeLocation(row, nowMs) {
  if (!row) return null;
  return {
    latitude: row.latitude,
    longitude: row.longitude,
    accuracy: row.accuracy,
    altitude: row.altitude,
    speed: row.speed,
    bearing: row.bearing,
    provider: row.provider,
    is_cached: row.is_cached,
    battery_percentage: row.battery_percentage,
    captured_at: row.captured_at,
    received_at: row.received_at,
    age_seconds: Math.max(0, Math.round((nowMs - new Date(row.captured_at).getTime()) / 1000)),
  };
}
