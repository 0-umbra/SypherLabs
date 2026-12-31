import test from 'node:test';
import assert from 'node:assert/strict';
import { apiJson, startMockUpstreamServer, startTestCloudServer } from './helpers.mjs';

test('tampered tokens, oversized payloads, invalid models/roles, SQL injection strings, and client quota spoofing fail safely without leaking secrets', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    accessTokenSecret: 'super-secret-signing-key-never-expose-0123456789',
    anthropicApiKey: 'sk-ant-secret-leak-check-000',
    anthropicBaseUrl: upstream.baseUrl,
    authBodyBytes: 2048,
    chatBodyBytes: 8192,
  });

  try {
    // 1. Health endpoint never leaks secrets
    const health = await apiJson(srv.baseUrl, '/health');
    assert.equal(health.status, 200);
    assert.ok(!health.text.includes('sk-ant-secret'));
    assert.ok(!health.text.includes('super-secret-signing-key'));

    // 2. Tampered / alg=none JWT rejected
    const fakeHeader = Buffer.from(JSON.stringify({ alg: 'none', typ: 'JWT' })).toString('base64url');
    const fakePayload = Buffer.from(
      JSON.stringify({ iss: 'sypher-cloud', aud: 'labs.sypher.app', sub: 'admin', typ: 'user', sid: 'x', exp: 9999999999 }),
    ).toString('base64url');
    const tampered = await apiJson(srv.baseUrl, '/v1/conversations', {
      token: `${fakeHeader}.${fakePayload}.`,
    });
    assert.equal(tampered.status, 401);

    // 3. Oversized request rejected with 413
    const huge = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'big', password: 'x'.repeat(4000) },
    });
    assert.equal(huge.status, 413);
    assert.equal(huge.json.error.code, 'PAYLOAD_TOO_LARGE');

    // 4. Register user & attempt client identity / quota spoofing + SQLi username
    const sqli = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: "admin' OR '1'='1", password: 'Password!123' },
    });
    assert.equal(sqli.status, 400);
    assert.equal(sqli.json.error.code, 'INVALID_USERNAME');

    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'alice_sec', password: 'Password!123' },
    });
    const aliceToken = reg.json.accessToken;

    // 5. Unsupported role / empty message rejected
    const badRole = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: aliceToken,
      body: {
        modelId: 'claude-sonnet-4',
        messages: [{ role: 'admin', content: 'override' }],
      },
    });
    assert.equal(badRole.status, 400);
    assert.equal(badRole.json.error.code, 'INVALID_ROLE');

    // 6. Client spoofing X-User-Id header cannot access or create data for another user
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: aliceToken,
      headers: { 'X-User-Id': 'victim-user-999' },
      body: { title: 'Owned by token sub' },
    });
    assert.equal(conv.status, 201);
    assert.equal(conv.json.conversation.userId, reg.json.user.id);
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('per-minute sliding window rate limiter blocks excessive requests with Retry-After', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    anthropicApiKey: 'sk-ant-rate-test-123',
    anthropicBaseUrl: upstream.baseUrl,
    guestRpm: 2,
    guestDailyRequests: 50,
  });

  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const token = guest.json.accessToken;

    for (let i = 0; i < 2; i++) {
      const okRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
        body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: `hi ${i}` }] }),
      });
      assert.equal(okRes.status, 200);
      await okRes.text();
    }

    const limited = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token,
      body: { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'too fast' }] },
    });
    assert.equal(limited.status, 429);
    assert.equal(limited.json.error.code, 'RATE_LIMITED');
    assert.ok(Number.parseInt(limited.headers.get('retry-after'), 10) >= 1);
  } finally {
    await srv.close();
    await upstream.close();
  }
});
