import crypto from 'node:crypto';
import net from 'node:net';

export class SlidingWindowRateLimiter {
  constructor(nowFn = () => Date.now()) {
    this.nowFn = nowFn;
    this.buckets = new Map();
  }

  consume(key, limit, windowMs = 60_000) {
    const now = this.nowFn();
    const cutoff = now - windowMs;
    let timestamps = this.buckets.get(key);
    if (!timestamps) {
      timestamps = [];
      this.buckets.set(key, timestamps);
    }

    while (timestamps.length > 0 && timestamps[0] <= cutoff) {
      timestamps.shift();
    }

    if (timestamps.length >= limit) {
      const oldest = timestamps[0] ?? now;
      const retryAfterSeconds = Math.max(1, Math.ceil((oldest + windowMs - now) / 1000));
      return {
        allowed: false,
        remaining: 0,
        retryAfterSeconds,
      };
    }

    timestamps.push(now);
    // Periodic cleanup if map grows large
    if (this.buckets.size > 10_000) {
      for (const [bucketKey, list] of this.buckets.entries()) {
        if (list.length === 0 || list[list.length - 1] <= cutoff) {
          this.buckets.delete(bucketKey);
        }
      }
    }

    return {
      allowed: true,
      remaining: Math.max(0, limit - timestamps.length),
      retryAfterSeconds: 0,
    };
  }
}

export function utcDayKey(nowMs = Date.now()) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

export function utcHourKey(nowMs = Date.now()) {
  return new Date(nowMs).toISOString().slice(0, 13);
}

export function secondsUntilNextUtcHour(nowMs = Date.now()) {
  const nextHourMs = (Math.floor(nowMs / 3_600_000) + 1) * 3_600_000;
  return Math.max(1, Math.ceil((nextHourMs - nowMs) / 1000));
}

export function secondsUntilNextUtcDay(nowMs = Date.now()) {
  const nextDayMs = (Math.floor(nowMs / 86_400_000) + 1) * 86_400_000;
  return Math.max(1, Math.ceil((nextDayMs - nowMs) / 1000));
}

function parseIpv6Hextets(ipv6) {
  let addr = ipv6;
  const lastColon = addr.lastIndexOf(':');
  if (lastColon !== -1 && addr.slice(lastColon + 1).includes('.')) {
    const v4Part = addr.slice(lastColon + 1);
    if (!net.isIPv4(v4Part)) return null;
    const octets = v4Part.split('.').map((n) => Number.parseInt(n, 10));
    const hi = ((octets[0] << 8) | octets[1]).toString(16);
    const lo = ((octets[2] << 8) | octets[3]).toString(16);
    addr = `${addr.slice(0, lastColon)}:${hi}:${lo}`;
  }

  const dbl = addr.split('::');
  if (dbl.length > 2) return null;
  const head = dbl[0] ? dbl[0].split(':') : [];
  const tail = dbl.length === 2 && dbl[1] ? dbl[1].split(':') : [];
  const missing = 8 - (head.length + tail.length);
  if (dbl.length === 1 && missing !== 0) return null;
  if (dbl.length === 2 && missing < 0) return null;

  const full = [...head, ...Array(Math.max(0, missing)).fill('0'), ...tail];
  if (full.length !== 8) return null;
  return full.map((h) => Number.parseInt(h || '0', 16));
}

export function normalizeClientIp(rawIp) {
  if (typeof rawIp !== 'string') return 'unknown';
  let candidate = rawIp.trim();
  const zoneIdx = candidate.indexOf('%');
  if (zoneIdx !== -1) {
    candidate = candidate.slice(0, zoneIdx);
  }
  if (!candidate) return 'unknown';

  const ipType = net.isIP(candidate);
  if (ipType === 4) {
    return candidate;
  }
  if (ipType === 6) {
    const hextets = parseIpv6Hextets(candidate.toLowerCase());
    if (!hextets) return 'unknown';

    // Unwrap IPv4-mapped IPv6 (::ffff:a.b.c.d) to canonical IPv4
    const isV4Mapped =
      hextets[0] === 0 &&
      hextets[1] === 0 &&
      hextets[2] === 0 &&
      hextets[3] === 0 &&
      hextets[4] === 0 &&
      hextets[5] === 0xffff;
    if (isV4Mapped) {
      return [
        (hextets[6] >> 8) & 0xff,
        hextets[6] & 0xff,
        (hextets[7] >> 8) & 0xff,
        hextets[7] & 0xff,
      ].join('.');
    }

    // Group ephemeral SLAAC/privacy IPv6 addresses under their /64 prefix
    return `${hextets
      .slice(0, 4)
      .map((n) => n.toString(16).padStart(4, '0'))
      .join(':')}::/64`;
  }
  return 'unknown';
}

export function computePrivacyNetworkSignalHash(rawIp, config) {
  const normalized = normalizeClientIp(rawIp);
  const rootSecret = config.abuseHmacSecret || config.accessTokenSecret;
  const derivedKey = crypto
    .createHmac('sha256', rootSecret)
    .update('sypher-cloud:privacy-signal-key:v1', 'utf8')
    .digest();
  return crypto
    .createHmac('sha256', derivedKey)
    .update(`sypher-cloud:guest-net-signal:v1:${normalized}`, 'utf8')
    .digest('hex');
}
