import net from 'node:net';
import { verifyAccessToken } from './crypto/tokens.mjs';
import { normalizeClientIp } from './security/rateLimiter.mjs';
import { sanitizeMessage } from './security/sanitize.mjs';
import { ValidationError } from './security/validation.mjs';

export class HttpError extends Error {
  constructor(status, code, message, extra = {}) {
    super(message);
    this.status = status;
    this.code = code;
    this.extra = extra;
  }
}

export function setSecurityHeaders(res, config = null, req = null) {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Cross-Origin-Resource-Policy', 'same-site');
  res.setHeader('Content-Security-Policy', "default-src 'none'; frame-ancestors 'none'");
  if (config?.nodeEnv === 'production') {
    res.setHeader('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
  }
  const origin = typeof req?.headers?.origin === 'string' ? req.headers.origin.trim() : '';
  if (origin && config?.corsAllowedOrigins instanceof Set && config.corsAllowedOrigins.has(origin)) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
  }
}

export function sendJson(res, status, payload, headers = {}) {
  setSecurityHeaders(res);
  for (const [k, v] of Object.entries(headers)) {
    res.setHeader(k, v);
  }
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

export function sendError(res, err, knownSecrets = []) {
  if (err instanceof ValidationError) {
    return sendJson(res, err.status, {
      error: {
        code: err.code,
        message: sanitizeMessage(err.message, knownSecrets),
      },
    });
  }
  if (err instanceof HttpError) {
    const headers = err.extra?.retryAfterSeconds
      ? { 'Retry-After': String(err.extra.retryAfterSeconds) }
      : {};
    return sendJson(
      res,
      err.status,
      {
        error: {
          code: err.code,
          message: sanitizeMessage(err.message, knownSecrets),
          ...(err.extra ?? {}),
        },
      },
      headers,
    );
  }
  return sendJson(res, 500, {
    error: {
      code: 'INTERNAL_ERROR',
      message: 'An unexpected server error occurred.',
    },
  });
}

export async function readJsonBody(req, maxBytes) {
  const declaredLen = req.headers['content-length'];
  if (declaredLen !== undefined) {
    const parsed = Number.parseInt(String(declaredLen), 10);
    if (Number.isFinite(parsed) && parsed > maxBytes) {
      throw new HttpError(413, 'PAYLOAD_TOO_LARGE', `Request body exceeds ${maxBytes} bytes.`);
    }
  }

  let totalBytes = 0;
  const chunks = [];
  for await (const chunk of req) {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    totalBytes += buf.length;
    if (totalBytes > maxBytes) {
      throw new HttpError(413, 'PAYLOAD_TOO_LARGE', `Request body exceeds ${maxBytes} bytes.`);
    }
    chunks.push(buf);
  }

  if (totalBytes === 0) {
    return {};
  }

  const raw = Buffer.concat(chunks).toString('utf8');
  try {
    return JSON.parse(raw);
  } catch {
    throw new HttpError(400, 'INVALID_JSON', 'Request body must be valid JSON.');
  }
}

export function getClientIp(req, config) {
  if (config.trustProxy) {
    const forwarded = req.headers['x-forwarded-for'];
    if (typeof forwarded === 'string' && forwarded.trim()) {
      const entries = forwarded
        .split(',')
        .map((part) => part.trim())
        .filter(Boolean);
      if (entries.length > 0) {
        // Reverse proxies append the connecting client at the right end of X-Forwarded-For;
        // selecting from the right by trustProxyHops prevents arbitrary left-side header spoofing.
        const hops = Math.max(1, config.trustProxyHops ?? 1);
        const targetIdx = Math.max(0, entries.length - hops);
        const candidate = entries[targetIdx];
        if (candidate && net.isIP(candidate) !== 0) {
          return normalizeClientIp(candidate);
        }
      }
    }
  }
  return normalizeClientIp(req.socket?.remoteAddress ?? 'unknown');
}

export async function requireAuth(req, store, config, { allowGuest = true } = {}) {
  const authHeader = req.headers.authorization;
  if (typeof authHeader !== 'string' || !authHeader.startsWith('Bearer ')) {
    throw new HttpError(401, 'UNAUTHORIZED', 'Missing Bearer access token.');
  }

  const token = authHeader.slice('Bearer '.length).trim();
  const verification = verifyAccessToken(token, config.accessTokenSecret);
  if (!verification.valid) {
    throw new HttpError(401, verification.reason, 'Access token is invalid or expired.');
  }

  const claims = verification.claims;
  const session = await store.getSessionById(claims.sid);
  const now = Date.now();
  const isRevoked =
    !session ||
    session.revokedAt !== null ||
    (session.subjectType === 'guest' && session.guestRevokedAt !== null);
  if (isRevoked) {
    throw new HttpError(401, 'SESSION_REVOKED', 'Session has expired or been signed out.');
  }

  const isExpired =
    session.expiresAt <= now ||
    (session.subjectType === 'guest' &&
      session.guestExpiresAt !== null &&
      session.guestExpiresAt <= now);
  if (isExpired) {
    throw new HttpError(401, 'SESSION_EXPIRED', 'Session has expired or been signed out.');
  }

  const expectedSub =
    session.subjectType === 'user' ? session.userId : `guest:${session.guestId}`;
  if (session.subjectType !== claims.typ || claims.sub !== expectedSub) {
    throw new HttpError(401, 'INVALID_SESSION', 'Session subject mismatch.');
  }

  if (!allowGuest && session.subjectType !== 'user') {
    throw new HttpError(403, 'GUEST_NOT_ALLOWED', 'Sign in to access saved account conversations.');
  }

  return {
    sessionId: session.id,
    refreshFamilyId: session.refreshFamilyId,
    subjectType: session.subjectType,
    userId: session.userId,
    guestId: session.guestId,
    username: session.username,
    guestNetworkSignalHash: session.guestNetworkSignalHash ?? null,
    subjectKey: session.subjectType === 'user' ? `user:${session.userId}` : `guest:${session.guestId}`,
  };
}

export async function buildQuotaPayload(store, config, auth) {
  const dayUtc = new Date().toISOString().slice(0, 10);
  const usage = await store.getDailyUsage({
    subjectKey: auth.subjectKey,
    dayUtc,
  });
  const isUser = auth.subjectType === 'user';
  return {
    dayUtc,
    requestsUsedToday: usage.requestsCount,
    requestsLimitToday: isUser ? config.quotas.userDailyRequests : config.quotas.guestDailyRequests,
    tokensUsedToday: usage.tokensCount + (usage.reservedTokensCount ?? 0),
    tokensLimitToday: isUser ? config.quotas.userDailyTokens : config.quotas.guestDailyTokens,
    rpmLimit: isUser ? config.quotas.userRpm : config.quotas.guestRpm,
  };
}
