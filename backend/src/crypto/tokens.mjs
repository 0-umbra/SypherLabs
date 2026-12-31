import crypto from 'node:crypto';

const JWT_ISSUER = 'sypher-cloud';
const JWT_AUDIENCE = 'labs.sypher.app';

function base64UrlEncodeJson(obj) {
  return Buffer.from(JSON.stringify(obj), 'utf8').toString('base64url');
}

export function signAccessToken({ subject, subjectType, sessionId, username, secret, ttlSeconds, nowSeconds }) {
  const iat = nowSeconds ?? Math.floor(Date.now() / 1000);
  const exp = iat + ttlSeconds;
  const header = base64UrlEncodeJson({ alg: 'HS256', typ: 'JWT' });
  const payload = base64UrlEncodeJson({
    iss: JWT_ISSUER,
    aud: JWT_AUDIENCE,
    sub: subject,
    typ: subjectType,
    sid: sessionId,
    usr: username ?? undefined,
    iat,
    exp,
  });
  const signingInput = `${header}.${payload}`;
  const signature = crypto
    .createHmac('sha256', secret)
    .update(signingInput, 'utf8')
    .digest('base64url');
  return {
    token: `${signingInput}.${signature}`,
    expiresAtEpochMs: exp * 1000,
  };
}

export function verifyAccessToken(token, secret, nowSeconds) {
  if (typeof token !== 'string') {
    return { valid: false, reason: 'MISSING_TOKEN' };
  }
  const parts = token.split('.');
  if (parts.length !== 3) {
    return { valid: false, reason: 'MALFORMED_TOKEN' };
  }
  const [headerPart, payloadPart, sigPart] = parts;
  if (!headerPart || !payloadPart || !sigPart) {
    return { valid: false, reason: 'MALFORMED_TOKEN' };
  }

  const signingInput = `${headerPart}.${payloadPart}`;
  const expectedSig = crypto
    .createHmac('sha256', secret)
    .update(signingInput, 'utf8')
    .digest();

  let actualSig;
  try {
    actualSig = Buffer.from(sigPart, 'base64url');
  } catch {
    return { valid: false, reason: 'INVALID_SIGNATURE' };
  }

  if (actualSig.length !== expectedSig.length || !crypto.timingSafeEqual(actualSig, expectedSig)) {
    return { valid: false, reason: 'INVALID_SIGNATURE' };
  }

  let header;
  let payload;
  try {
    header = JSON.parse(Buffer.from(headerPart, 'base64url').toString('utf8'));
    payload = JSON.parse(Buffer.from(payloadPart, 'base64url').toString('utf8'));
  } catch {
    return { valid: false, reason: 'MALFORMED_TOKEN' };
  }

  if (header?.alg !== 'HS256' || header?.typ !== 'JWT') {
    return { valid: false, reason: 'UNSUPPORTED_ALG' };
  }
  if (payload?.iss !== JWT_ISSUER || payload?.aud !== JWT_AUDIENCE) {
    return { valid: false, reason: 'INVALID_CLAIMS' };
  }
  if (typeof payload.sub !== 'string' || typeof payload.sid !== 'string' || (payload.typ !== 'user' && payload.typ !== 'guest')) {
    return { valid: false, reason: 'INVALID_CLAIMS' };
  }
  const now = nowSeconds ?? Math.floor(Date.now() / 1000);
  if (typeof payload.exp !== 'number' || payload.exp <= now) {
    return { valid: false, reason: 'TOKEN_EXPIRED' };
  }

  return { valid: true, claims: payload };
}

export function generateOpaqueRefreshToken() {
  return `sypher_rt_${crypto.randomBytes(32).toString('base64url')}`;
}

export function hashOpaqueToken(token) {
  return crypto.createHash('sha256').update(token, 'utf8').digest('hex');
}
