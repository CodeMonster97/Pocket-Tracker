export class HttpError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

export function fail(res, status, code, message) {
  return res.status(status).json({ error: { code, message } });
}

export function parseBody(res, schema, data) {
  const parsed = schema.safeParse(data ?? {});
  if (parsed.success) return parsed.data;
  const issue = parsed.error.issues[0];
  const where = issue.path?.length ? `${issue.path.join('.')}: ` : '';
  fail(res, 400, 'BAD_REQUEST', `${where}${issue.message}`);
  return null;
}

/** Parses an ISO-8601 timestamp; returns epoch ms or null. */
export function parseIso(value) {
  if (typeof value !== 'string') return null;
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?(Z|[+-]\d{2}:\d{2})$/.test(value)) return null;
  const ms = Date.parse(value);
  return Number.isFinite(ms) ? ms : null;
}
