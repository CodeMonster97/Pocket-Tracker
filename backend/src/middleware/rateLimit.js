/**
 * Tiny in-memory sliding-window limiter for per-device "find" requests.
 * Deliberately not durable: losing counters on restart is harmless, and a
 * restart is not a normal way to get more lookups.
 */
export function createRateLimiter({ windowMs, limit, now }) {
  const hits = new Map();

  return function check(key) {
    const t = now();
    let list = hits.get(key);
    if (!list) {
      list = [];
      hits.set(key, list);
    }
    while (list.length && list[0] <= t - windowMs) list.shift();

    if (list.length >= limit) {
      return {
        allowed: false,
        retryAfterSeconds: Math.max(1, Math.ceil((list[0] + windowMs - t) / 1000)),
      };
    }
    list.push(t);

    if (hits.size > 5000) {
      for (const [k, v] of hits) {
        if (!v.length || v[v.length - 1] <= t - windowMs) hits.delete(k);
      }
    }
    return { allowed: true, retryAfterSeconds: 0 };
  };
}
