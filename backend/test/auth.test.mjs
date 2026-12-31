import test from 'node:test';
import assert from 'node:assert/strict';
import { apiJson, startTestCloudServer } from './helpers.mjs';
import { loadConfig } from '../src/config.mjs';

test('production startup refuses missing or weak SYPHER_ACCESS_TOKEN_SECRET', () => {
  assert.throws(
    () => loadConfig({ NODE_ENV: 'production' }),
    /SYPHER_ACCESS_TOKEN_SECRET is required in production/,
  );
  assert.throws(
    () => loadConfig({ NODE_ENV: 'production', SYPHER_ACCESS_TOKEN_SECRET: 'too-short' }),
    /at least 32 characters/,
  );
});

test('guest session issuance works without shared key and blocks saved-chat endpoints', async () => {
  const srv = await startTestCloudServer();
  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      body: { clientInstallId: 'install-uuid-123456' },
    });
    assert.equal(guest.status, 201);
    assert.equal(guest.json.mode, 'guest');
    assert.ok(guest.json.accessToken);
    assert.ok(guest.json.refreshToken.startsWith('sypher_rt_'));
    assert.equal(guest.json.quota.requestsLimitToday, srv.config.quotas.guestDailyRequests);

    // Guest can inspect session & models
    const sessionRes = await apiJson(srv.baseUrl, '/v1/auth/session', {
      token: guest.json.accessToken,
    });
    assert.equal(sessionRes.status, 200);
    assert.equal(sessionRes.json.mode, 'guest');

    // Guest is strictly blocked from saved account conversations
    const listRes = await apiJson(srv.baseUrl, '/v1/conversations', {
      token: guest.json.accessToken,
    });
    assert.equal(listRes.status, 403);
    assert.equal(listRes.json.error.code, 'GUEST_NOT_ALLOWED');

    const createRes = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: guest.json.accessToken,
      body: { title: 'Should fail' },
    });
    assert.equal(createRes.status, 403);
  } finally {
    await srv.close();
  }
});

test('user registration hashes password with scrypt, enforces uniqueness, rotates refresh tokens, and detects replay', async () => {
  const srv = await startTestCloudServer();
  try {
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'alice_dev', password: 'StrongPassword!99' },
    });
    assert.equal(reg.status, 201);
    assert.equal(reg.json.mode, 'user');
    assert.equal(reg.json.user.username, 'alice_dev');

    // Verify password is never stored in plaintext in SQLite
    const dbUser = await srv.app.store.findUserByUsername('ALICE_DEV');
    assert.ok(dbUser);
    assert.ok(dbUser.passwordHash.startsWith('scrypt$16384$'));
    assert.ok(!dbUser.passwordHash.includes('StrongPassword!99'));

    // Case-insensitive duplicate rejection
    const dup = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'Alice_Dev', password: 'AnotherPassword!99' },
    });
    assert.equal(dup.status, 409);
    assert.equal(dup.json.error.code, 'USERNAME_TAKEN');

    // Login wrong vs right password
    const badLogin = await apiJson(srv.baseUrl, '/v1/auth/login', {
      method: 'POST',
      body: { username: 'alice_dev', password: 'WrongPassword123' },
    });
    assert.equal(badLogin.status, 401);

    const goodLogin = await apiJson(srv.baseUrl, '/v1/auth/login', {
      method: 'POST',
      body: { username: 'alice_dev', password: 'StrongPassword!99' },
    });
    assert.equal(goodLogin.status, 200);
    const rt1 = goodLogin.json.refreshToken;
    const at1 = goodLogin.json.accessToken;

    // Refresh rotation returns brand-new access + refresh tokens
    const refreshed = await apiJson(srv.baseUrl, '/v1/auth/refresh', {
      method: 'POST',
      body: { refreshToken: rt1 },
    });
    assert.equal(refreshed.status, 200);
    assert.notEqual(refreshed.json.refreshToken, rt1);
    assert.notEqual(refreshed.json.accessToken, at1);

    // Replaying old refresh token rt1 triggers family-wide revocation
    const replay = await apiJson(srv.baseUrl, '/v1/auth/refresh', {
      method: 'POST',
      body: { refreshToken: rt1 },
    });
    assert.equal(replay.status, 401);
    assert.equal(replay.json.error.code, 'SESSION_REVOKED');

    // The descendant access token from refreshed session is now also revoked!
    const afterReplay = await apiJson(srv.baseUrl, '/v1/auth/session', {
      token: refreshed.json.accessToken,
    });
    assert.equal(afterReplay.status, 401);
    assert.equal(afterReplay.json.error.code, 'SESSION_REVOKED');
  } finally {
    await srv.close();
  }
});

test('logout immediately revokes both refresh token and remaining access token lifetime', async () => {
  const srv = await startTestCloudServer();
  try {
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'bob_sec', password: 'SecurePassword!42' },
    });
    assert.equal(reg.status, 201);
    const { accessToken, refreshToken } = reg.json;

    const logout = await apiJson(srv.baseUrl, '/v1/auth/logout', {
      method: 'POST',
      token: accessToken,
    });
    assert.equal(logout.status, 200);
    assert.equal(logout.json.revoked, true);

    const checkSession = await apiJson(srv.baseUrl, '/v1/auth/session', {
      token: accessToken,
    });
    assert.equal(checkSession.status, 401);
    assert.equal(checkSession.json.error.code, 'SESSION_REVOKED');

    const checkRefresh = await apiJson(srv.baseUrl, '/v1/auth/refresh', {
      method: 'POST',
      body: { refreshToken },
    });
    assert.equal(checkRefresh.status, 401);
  } finally {
    await srv.close();
  }
});
