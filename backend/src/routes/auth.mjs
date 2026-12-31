import crypto from 'node:crypto';
import { hashPassword, verifyPassword } from '../crypto/password.mjs';
import {
  generateOpaqueRefreshToken,
  hashOpaqueToken,
  signAccessToken,
} from '../crypto/tokens.mjs';
import {
  buildQuotaPayload,
  getClientIp,
  HttpError,
  readJsonBody,
  requireAuth,
  sendJson,
} from '../httpHelpers.mjs';
import {
  computePrivacyNetworkSignalHash,
  secondsUntilNextUtcDay,
  secondsUntilNextUtcHour,
  utcDayKey,
  utcHourKey,
} from '../security/rateLimiter.mjs';
import { validateInstallId, validatePassword, validateUsername } from '../security/validation.mjs';

function enforceAuthIpRateLimit(req, rateLimiter, config) {
  const ip = getClientIp(req, config);
  const check = rateLimiter.consume(`auth_ip:${ip}`, config.quotas.authIpRpm, 60_000);
  if (!check.allowed) {
    throw new HttpError(
      429,
      'RATE_LIMITED',
      'Too many authentication attempts. Please wait a moment and try again.',
      { retryAfterSeconds: check.retryAfterSeconds },
    );
  }
}

export async function handleGuestAuth(req, res, { store, config, rateLimiter }) {
  enforceAuthIpRateLimit(req, rateLimiter, config);
  const body = await readJsonBody(req, config.limits.authBodyBytes);
  // clientInstallId is treated purely as unverified optional metadata — never device proof or a quota boundary.
  const installId = validateInstallId(body?.clientInstallId);

  const now = Date.now();
  const clientIp = getClientIp(req, config);
  const networkSignalHash = computePrivacyNetworkSignalHash(clientIp, config);

  const guestId = crypto.randomUUID();
  const sessionId = crypto.randomUUID();
  const refreshFamilyId = crypto.randomUUID();
  const refreshToken = generateOpaqueRefreshToken();
  const refreshTokenHash = hashOpaqueToken(refreshToken);
  const installIdHash = installId
    ? hashOpaqueToken(installId)
    : hashOpaqueToken(crypto.randomBytes(16).toString('hex'));

  const sessionExpiresAt = now + config.guestRefreshTtlSeconds * 1000;
  const issued = await store.issueGuestSessionWithLimits({
    guestId,
    installIdHash,
    networkSignalHash,
    sessionId,
    refreshTokenHash,
    refreshFamilyId,
    guestExpiresAt: sessionExpiresAt,
    sessionExpiresAt,
    hourKey: utcHourKey(now),
    dayKey: utcDayKey(now),
    hourlyLimit: config.quotas.guestIssuanceHourlyLimit,
    dailyLimit: config.quotas.guestIssuanceDailyLimit,
    now,
  });

  if (!issued.allowed) {
    const retryAfterSeconds =
      issued.window === 'hour' ? secondsUntilNextUtcHour(now) : secondsUntilNextUtcDay(now);
    throw new HttpError(
      429,
      issued.reason,
      issued.window === 'hour'
        ? 'Guest session creation limit reached for this network. Sign in for full access or try again shortly.'
        : 'Daily guest session creation limit reached for this network. Sign in or retry after 00:00 UTC.',
      { retryAfterSeconds },
    );
  }

  const access = signAccessToken({
    subject: `guest:${guestId}`,
    subjectType: 'guest',
    sessionId,
    secret: config.accessTokenSecret,
    ttlSeconds: config.accessTtlSeconds,
  });

  const quota = await buildQuotaPayload(store, config, {
    subjectType: 'guest',
    subjectKey: `guest:${guestId}`,
  });

  return sendJson(res, 201, {
    mode: 'guest',
    sessionId,
    guestId,
    accessToken: access.token,
    accessExpiresAtEpochMs: access.expiresAtEpochMs,
    refreshToken,
    refreshExpiresAtEpochMs: sessionExpiresAt,
    quota,
  });
}

export async function handleRegister(req, res, { store, config, rateLimiter }) {
  enforceAuthIpRateLimit(req, rateLimiter, config);
  const body = await readJsonBody(req, config.limits.authBodyBytes);
  const username = validateUsername(body?.username);
  const password = validatePassword(body?.password);

  const passwordHash = await hashPassword(password);
  const userId = crypto.randomUUID();
  const now = Date.now();

  const created = await store.createUser({
    id: userId,
    username,
    passwordHash,
    now,
  });
  if (created.conflict) {
    throw new HttpError(409, 'USERNAME_TAKEN', 'That username is already registered.');
  }

  const sessionId = crypto.randomUUID();
  const refreshFamilyId = crypto.randomUUID();
  const refreshToken = generateOpaqueRefreshToken();
  const expiresAt = now + config.userRefreshTtlSeconds * 1000;

  await store.createUserSession({
    userId,
    sessionId,
    refreshTokenHash: hashOpaqueToken(refreshToken),
    refreshFamilyId,
    expiresAt,
    now,
  });

  const access = signAccessToken({
    subject: userId,
    subjectType: 'user',
    sessionId,
    username,
    secret: config.accessTokenSecret,
    ttlSeconds: config.accessTtlSeconds,
  });

  const quota = await buildQuotaPayload(store, config, {
    subjectType: 'user',
    subjectKey: `user:${userId}`,
  });

  return sendJson(res, 201, {
    mode: 'user',
    user: { id: userId, username },
    sessionId,
    accessToken: access.token,
    accessExpiresAtEpochMs: access.expiresAtEpochMs,
    refreshToken,
    refreshExpiresAtEpochMs: expiresAt,
    quota,
  });
}

export async function handleLogin(req, res, { store, config, rateLimiter }) {
  enforceAuthIpRateLimit(req, rateLimiter, config);
  const body = await readJsonBody(req, config.limits.authBodyBytes);
  const username = validateUsername(body?.username);
  const password = validatePassword(body?.password);

  const user = await store.findUserByUsername(username);
  const valid = await verifyPassword(password, user?.passwordHash ?? null);
  if (!user || !valid) {
    throw new HttpError(401, 'INVALID_CREDENTIALS', 'Invalid username or password.');
  }

  const now = Date.now();
  const sessionId = crypto.randomUUID();
  const refreshFamilyId = crypto.randomUUID();
  const refreshToken = generateOpaqueRefreshToken();
  const expiresAt = now + config.userRefreshTtlSeconds * 1000;

  await store.createUserSession({
    userId: user.id,
    sessionId,
    refreshTokenHash: hashOpaqueToken(refreshToken),
    refreshFamilyId,
    expiresAt,
    now,
  });

  const access = signAccessToken({
    subject: user.id,
    subjectType: 'user',
    sessionId,
    username: user.username,
    secret: config.accessTokenSecret,
    ttlSeconds: config.accessTtlSeconds,
  });

  const quota = await buildQuotaPayload(store, config, {
    subjectType: 'user',
    subjectKey: `user:${user.id}`,
  });

  return sendJson(res, 200, {
    mode: 'user',
    user: { id: user.id, username: user.username },
    sessionId,
    accessToken: access.token,
    accessExpiresAtEpochMs: access.expiresAtEpochMs,
    refreshToken,
    refreshExpiresAtEpochMs: expiresAt,
    quota,
  });
}

export async function handleRefresh(req, res, { store, config, rateLimiter }) {
  enforceAuthIpRateLimit(req, rateLimiter, config);
  const body = await readJsonBody(req, config.limits.authBodyBytes);
  const refreshToken = typeof body?.refreshToken === 'string' ? body.refreshToken.trim() : '';
  if (!refreshToken || refreshToken.length > 256) {
    throw new HttpError(401, 'INVALID_REFRESH_TOKEN', 'Valid refreshToken is required.');
  }

  const now = Date.now();
  const nextSessionId = crypto.randomUUID();
  const nextRefreshToken = generateOpaqueRefreshToken();
  const userExpiresAt = now + config.userRefreshTtlSeconds * 1000;
  const guestExpiresAt = now + config.guestRefreshTtlSeconds * 1000;

  const rotated = await store.rotateRefreshSession({
    refreshTokenHash: hashOpaqueToken(refreshToken),
    nextSessionId,
    nextRefreshTokenHash: hashOpaqueToken(nextRefreshToken),
    userExpiresAt,
    guestExpiresAt,
    now,
  });

  if (rotated.outcome === 'REUSE_REVOKED') {
    throw new HttpError(401, 'SESSION_REVOKED', 'Refresh token reuse detected. Session revoked.');
  }
  if (rotated.outcome === 'EXPIRED') {
    throw new HttpError(401, 'SESSION_EXPIRED', 'Session expired. Please sign in again.');
  }
  if (rotated.outcome !== 'ROTATED') {
    throw new HttpError(401, 'INVALID_REFRESH_TOKEN', 'Session is invalid or revoked.');
  }

  const sess = rotated.session;
  const refreshExpiresAt = sess.expiresAt;

  const access = signAccessToken({
    subject: sess.subjectType === 'user' ? sess.userId : `guest:${sess.guestId}`,
    subjectType: sess.subjectType,
    sessionId: sess.id,
    username: sess.username,
    secret: config.accessTokenSecret,
    ttlSeconds: config.accessTtlSeconds,
  });

  const subjectKey =
    sess.subjectType === 'user' ? `user:${sess.userId}` : `guest:${sess.guestId}`;
  const quota = await buildQuotaPayload(store, config, {
    subjectType: sess.subjectType,
    subjectKey,
  });

  return sendJson(res, 200, {
    mode: sess.subjectType,
    user: sess.subjectType === 'user' ? { id: sess.userId, username: sess.username } : null,
    guestId: sess.guestId,
    sessionId: sess.id,
    accessToken: access.token,
    accessExpiresAtEpochMs: access.expiresAtEpochMs,
    refreshToken: nextRefreshToken,
    refreshExpiresAtEpochMs: refreshExpiresAt,
    quota,
  });
}

export async function handleLogout(req, res, { store, config }) {
  const auth = await requireAuth(req, store, config, { allowGuest: true });
  await store.revokeSessionFamily(auth.refreshFamilyId, Date.now());
  return sendJson(res, 200, { revoked: true });
}

export async function handleSessionInfo(req, res, { store, config }) {
  const auth = await requireAuth(req, store, config, { allowGuest: true });
  const quota = await buildQuotaPayload(store, config, auth);
  return sendJson(res, 200, {
    mode: auth.subjectType,
    sessionId: auth.sessionId,
    user: auth.subjectType === 'user' ? { id: auth.userId, username: auth.username } : null,
    guestId: auth.guestId,
    quota,
  });
}
