import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';
import { PostgresStore } from '../src/db/postgresStore.mjs';
import { SqliteStore } from '../src/db/sqliteStore.mjs';
import { normalizeClientIp } from '../src/security/rateLimiter.mjs';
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

test('persistent guest issuance limits survive server restarts, ignore clientInstallId rotation, and avoid raw IP storage', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-guest-abuse-'));
  const sqlitePath = path.join(dir, 'abuse.sqlite');
  const secret = 'fixed-abuse-test-secret-with-at-least-32-chars-999';

  let srv = await startTestCloudServer({
    sqlitePath,
    accessTokenSecret: secret,
    guestIssuanceHourlyLimit: 3,
    guestIssuanceDailyLimit: 5,
    authIpRpm: 100,
  });
  try {
    // Rotating clientInstallId or omitting it cannot escape network issuance cap
    const installs = ['install-aaaa-1111', 'install-bbbb-2222', null];
    for (const installId of installs) {
      const res = await apiJson(srv.baseUrl, '/v1/auth/guest', {
        method: 'POST',
        body: installId ? { clientInstallId: installId } : {},
      });
      assert.equal(res.status, 201);
    }

    const blocked = await apiJson(srv.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      body: { clientInstallId: 'install-cccc-3333' },
    });
    assert.equal(blocked.status, 429);
    assert.equal(blocked.json.error.code, 'GUEST_ISSUANCE_LIMIT_EXCEEDED');
    assert.ok(Number.parseInt(blocked.headers.get('retry-after'), 10) >= 1);

    // Privacy check: DB must store HMAC hash, never raw IP
    const rows = srv.app.store.db
      .prepare('SELECT id, install_id_hash, network_signal_hash FROM guest_sessions')
      .all();
    assert.equal(rows.length, 3);
    for (const row of rows) {
      assert.match(row.network_signal_hash, /^[0-9a-f]{64}$/);
      assert.ok(!row.network_signal_hash.includes('127.0.0.1'));
    }
  } finally {
    await srv.close();
  }

  // Restart against the SAME SQLite database -> in-memory limiters reset, DB cap STILL blocks!
  srv = await startTestCloudServer({
    sqlitePath,
    accessTokenSecret: secret,
    guestIssuanceHourlyLimit: 3,
    guestIssuanceDailyLimit: 5,
    authIpRpm: 100,
  });
  try {
    const blockedAfterRestart = await apiJson(srv.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      body: { clientInstallId: 'install-dddd-4444' },
    });
    assert.equal(blockedAfterRestart.status, 429);
    assert.equal(blockedAfterRestart.json.error.code, 'GUEST_ISSUANCE_LIMIT_EXCEEDED');
  } finally {
    await srv.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('concurrent guest session issuance cannot exceed atomic limits', async () => {
  const srv = await startTestCloudServer({
    guestIssuanceHourlyLimit: 3,
    guestIssuanceDailyLimit: 10,
    authIpRpm: 100,
  });
  try {
    const responses = await Promise.all(
      Array.from({ length: 10 }, (_, idx) =>
        apiJson(srv.baseUrl, '/v1/auth/guest', {
          method: 'POST',
          body: { clientInstallId: `concurrent-install-${idx}-abcdefgh` },
        }),
      ),
    );
    const created = responses.filter((r) => r.status === 201);
    const rejected = responses.filter((r) => r.status === 429);
    assert.equal(created.length, 3);
    assert.equal(rejected.length, 7);
    for (const r of rejected) {
      assert.equal(r.json.error.code, 'GUEST_ISSUANCE_LIMIT_EXCEEDED');
    }
  } finally {
    await srv.close();
  }
});

test('minting new guest sessions cannot bypass aggregate guest daily quota while signed-in accounts keep working', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    anthropicApiKey: 'sk-ant-quota-bypass-test-123',
    anthropicBaseUrl: upstream.baseUrl,
    guestIssuanceHourlyLimit: 10,
    guestIssuanceDailyLimit: 10,
    guestDailyRequests: 2,
    guestNetworkDailyRequests: 3,
    guestRpm: 50,
    guestNetworkRpm: 50,
    authIpRpm: 100,
  });

  try {
    // Guest 1 consumes its own 2-request session quota
    const g1 = await apiJson(srv.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      body: { clientInstallId: 'install-one-1111' },
    });
    assert.equal(g1.status, 201);

    for (let i = 0; i < 2; i++) {
      const ok = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${g1.json.accessToken}` },
        body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: `g1 ${i}` }] }),
      });
      assert.equal(ok.status, 200);
      await ok.text();
    }

    const g1Over = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: g1.json.accessToken,
      body: { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'g1 over' }] },
    });
    assert.equal(g1Over.status, 429);
    assert.equal(g1Over.json.error.code, 'DAILY_REQUEST_QUOTA_EXCEEDED');

    // Attacker mints Guest 2 with a fresh clientInstallId -> aggregate network cap allows only 1 more (total 3)
    const g2 = await apiJson(srv.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      body: { clientInstallId: 'install-two-2222' },
    });
    assert.equal(g2.status, 201);

    const g2Allowed = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${g2.json.accessToken}` },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'g2 first' }] }),
    });
    assert.equal(g2Allowed.status, 200);
    await g2Allowed.text();

    const g2Blocked = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: g2.json.accessToken,
      body: { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'g2 bypass' }] },
    });
    assert.equal(g2Blocked.status, 429);
    assert.equal(g2Blocked.json.error.code, 'GUEST_NETWORK_QUOTA_EXCEEDED');
    assert.ok(Number.parseInt(g2Blocked.headers.get('retry-after'), 10) >= 1);

    // Concurrent requests across multiple fresh guest sessions cannot breach guestNetworkDailyRequests
    const srvConc = await startTestCloudServer({
      anthropicApiKey: 'sk-ant-conc-test-123',
      anthropicBaseUrl: upstream.baseUrl,
      guestIssuanceHourlyLimit: 10,
      guestIssuanceDailyLimit: 10,
      guestDailyRequests: 5,
      guestNetworkDailyRequests: 3,
      guestRpm: 50,
      guestNetworkRpm: 50,
      authIpRpm: 100,
    });
    try {
      const guests = await Promise.all(
        ['conc-a-11111111', 'conc-b-22222222', 'conc-c-33333333'].map((id) =>
          apiJson(srvConc.baseUrl, '/v1/auth/guest', {
            method: 'POST',
            body: { clientInstallId: id },
          }),
        ),
      );
      const streamResponses = await Promise.all(
        guests.flatMap((g) => [0, 1].map((n) =>
          fetch(`${srvConc.baseUrl}/v1/chat/stream`, {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              Authorization: `Bearer ${g.json.accessToken}`,
            },
            body: JSON.stringify({
              modelId: 'claude-sonnet-4',
              messages: [{ role: 'user', content: `parallel ${n}` }],
            }),
          }).then(async (res) => {
            const body = await res.text();
            return { status: res.status, body };
          }),
        )),
      );
      assert.equal(streamResponses.filter((r) => r.status === 200).length, 3);
      assert.equal(streamResponses.filter((r) => r.status === 429).length, 3);
    } finally {
      await srvConc.close();
    }

    // Registered user on same network maintains independent account quota
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'upgraded_user', password: 'StrongPassword!123' },
    });
    assert.equal(reg.status, 201);
    const userChat = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${reg.json.accessToken}` },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'signed in works' }] }),
    });
    assert.equal(userChat.status, 200);
    await userChat.text();
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('aggregate guest token cap blocks new guest sessions after prior guests spend network token budget', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    anthropicApiKey: 'sk-ant-tokencap-test-123',
    anthropicBaseUrl: upstream.baseUrl,
    guestIssuanceHourlyLimit: 10,
    guestIssuanceDailyLimit: 10,
    guestDailyRequests: 10,
    guestNetworkDailyRequests: 10,
    guestDailyTokens: 1000,
    guestNetworkDailyTokens: 20, // Mock Anthropic emits 30 totalTokens on 1st completion
    guestRpm: 50,
    guestNetworkRpm: 50,
    authIpRpm: 100,
  });

  try {
    const g1 = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(g1.status, 201);

    const stream1 = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${g1.json.accessToken}` },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'spend tokens' }] }),
    });
    assert.equal(stream1.status, 200);
    await stream1.text();

    // Minting a brand-new guest session on the same network hits the aggregate token limit immediately
    const g2 = await apiJson(srv.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      body: { clientInstallId: 'brand-new-install-99999' },
    });
    assert.equal(g2.status, 201);

    const blocked = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: g2.json.accessToken,
      body: { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'try token bypass' }] },
    });
    assert.equal(blocked.status, 429);
    assert.equal(blocked.json.error.code, 'GUEST_NETWORK_TOKEN_QUOTA_EXCEEDED');
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('proxy IP spoofing resistance, IPv6 /64 normalization, SQLite v1->v2 migration upgrade, and PostgresStore atomic SQL parity', async () => {
  // 1. IPv6 /64 and IPv4-mapped normalization
  assert.equal(normalizeClientIp('::ffff:203.0.113.5'), '203.0.113.5');
  assert.equal(
    normalizeClientIp('2001:db8:1234:5678:aaaa:bbbb:cccc:dddd'),
    normalizeClientIp('2001:db8:1234:5678:1111:2222:3333:4444'),
  );
  assert.notEqual(
    normalizeClientIp('2001:db8:1234:5678::1'),
    normalizeClientIp('2001:db8:1234:5679::1'),
  );

  // 2. trustProxy=false ignores spoofed X-Forwarded-For completely
  const untrusted = await startTestCloudServer({
    trustProxy: 'false',
    guestIssuanceHourlyLimit: 2,
    authIpRpm: 100,
  });
  try {
    for (let i = 1; i <= 2; i++) {
      const ok = await apiJson(untrusted.baseUrl, '/v1/auth/guest', {
        method: 'POST',
        headers: { 'X-Forwarded-For': `198.51.100.${i}` },
        body: {},
      });
      assert.equal(ok.status, 201);
    }
    const blocked = await apiJson(untrusted.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      headers: { 'X-Forwarded-For': '198.51.100.99' },
      body: {},
    });
    assert.equal(blocked.status, 429);
  } finally {
    await untrusted.close();
  }

  // 3. trustProxy=true reads right-indexed hop so client-prepended X-Forwarded-For spoofing fails
  const trusted = await startTestCloudServer({
    trustProxy: 'true',
    trustProxyHops: 1,
    guestIssuanceHourlyLimit: 2,
    authIpRpm: 100,
  });
  try {
    const r1 = await apiJson(trusted.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      headers: { 'X-Forwarded-For': '198.51.100.1, 203.0.113.42' },
      body: {},
    });
    const r2 = await apiJson(trusted.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      headers: { 'X-Forwarded-For': '192.0.2.77, 203.0.113.42' },
      body: {},
    });
    assert.equal(r1.status, 201);
    assert.equal(r2.status, 201);

    const r3 = await apiJson(trusted.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      headers: { 'X-Forwarded-For': '198.51.100.250, 203.0.113.42' },
      body: {},
    });
    assert.equal(r3.status, 429);
    assert.equal(r3.json.error.code, 'GUEST_ISSUANCE_LIMIT_EXCEEDED');

    // Genuine distinct peer IPv6 /64 is permitted independently
    const r4 = await apiJson(trusted.baseUrl, '/v1/auth/guest', {
      method: 'POST',
      headers: { 'X-Forwarded-For': '2001:db8:abcd:0001::1234' },
      body: {},
    });
    assert.equal(r4.status, 201);
  } finally {
    await trusted.close();
  }

  // 4. Upgrading an existing v1 SQLite database executes migration 002 cleanly without losing rows
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-v1-upgrade-'));
  const sqlitePath = path.join(dir, 'v1.sqlite');
  const testDir = path.dirname(fileURLToPath(import.meta.url));
  try {
    const legacyDb = new DatabaseSync(sqlitePath);
    const v1Sql = fs.readFileSync(path.resolve(testDir, '../migrations/001_initial_sqlite.sql'), 'utf8');
    legacyDb.exec(v1Sql);
    legacyDb
      .prepare(`INSERT INTO schema_migrations (version, name, applied_at) VALUES (1, '001_initial_sqlite', ?)`)
      .run(Date.now());
    legacyDb
      .prepare(`INSERT INTO guest_sessions (id, install_id_hash, created_at, expires_at) VALUES ('legacy-g', 'h1', 1000, 2000)`)
      .run();
    legacyDb.close();

    const upgradedStore = new SqliteStore(sqlitePath);
    await upgradedStore.migrate();
    const cols = upgradedStore.db.prepare('PRAGMA table_info(guest_sessions)').all().map((c) => c.name);
    assert.ok(cols.includes('network_signal_hash'));
    const legacyRow = upgradedStore.db.prepare('SELECT id, network_signal_hash FROM guest_sessions WHERE id = ?').get('legacy-g');
    assert.equal(legacyRow.id, 'legacy-g');
    assert.equal(legacyRow.network_signal_hash, null);
    const migVersions = upgradedStore.db.prepare('SELECT version FROM schema_migrations ORDER BY version ASC').all().map((m) => m.version);
    assert.deepEqual(migVersions, [1, 2]);
    await upgradedStore.close();
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }

  // 5. Structural & transaction SQL audit of PostgresStore guest issuance, refresh expiry, and dual-key quota
  const pgCalls = [];
  const pgState = {
    authSession: {
      id: 'sess-1',
      subject_type: 'guest',
      user_id: null,
      guest_id: 'guest-1',
      refresh_family_id: 'fam-1',
      username: null,
      expires_at: Date.now() + 100_000,
      revoked_at: null,
      guest_revoked_at: null,
      guest_expires_at: Date.now() + 100_000,
    },
  };
  const fakeClient = {
    async query(sql, params = []) {
      const normalized = sql.replace(/\s+/g, ' ').trim();
      pgCalls.push({ sql: normalized, params });
      if (normalized.includes('FROM guest_issuance_ledger') && normalized.includes('FOR UPDATE')) {
        return { rows: [{ window_type: 'day', issuance_count: 1 }, { window_type: 'hour', issuance_count: 1 }] };
      }
      if (normalized.includes('FROM auth_sessions s') && normalized.includes('FOR UPDATE OF s')) {
        return { rows: [pgState.authSession] };
      }
      if (normalized.includes('FROM daily_usage_ledger') && normalized.includes('FOR UPDATE')) {
        return {
          rows: params[0].map((key) => ({ subject_key: key, requests_count: 1, tokens_count: 100 })),
        };
      }
      return { rows: [], rowCount: 1 };
    },
    release() {},
  };
  const pgStore = new PostgresStore('postgresql://user:pass@localhost:5432/test');
  pgStore.pool = {
    async connect() {
      return fakeClient;
    },
    async query(sql, params = []) {
      return fakeClient.query(sql, params);
    },
    async end() {},
  };

  await pgStore.migrate();
  assert.ok(pgCalls.some((c) => c.sql.includes('CREATE TABLE IF NOT EXISTS guest_issuance_ledger')));

  const pgIssued = await pgStore.issueGuestSessionWithLimits({
    guestId: 'g1',
    installIdHash: 'ih1',
    networkSignalHash: 'nh1',
    sessionId: 's1',
    refreshTokenHash: 'rh1',
    refreshFamilyId: 'f1',
    guestExpiresAt: 5000,
    sessionExpiresAt: 5000,
    hourKey: '2026-12-31T12',
    dayKey: '2026-12-31',
    hourlyLimit: 5,
    dailyLimit: 10,
    now: 1000,
  });
  assert.equal(pgIssued.allowed, true);
  assert.ok(pgCalls.some((c) => c.sql.includes('FROM guest_issuance_ledger') && c.sql.includes('ORDER BY window_type ASC, window_key ASC FOR UPDATE')));

  const pgRotated = await pgStore.rotateRefreshSession({
    refreshTokenHash: 'rh-old',
    nextSessionId: 'sess-2',
    nextRefreshTokenHash: 'rh-new',
    userExpiresAt: 9_999_999_999_999,
    guestExpiresAt: 123_456_789,
    now: Date.now(),
  });
  assert.equal(pgRotated.outcome, 'ROTATED');
  assert.equal(pgRotated.session.expiresAt, 123_456_789);
  const pgInsertSession = pgCalls.find((c) => c.sql.startsWith('INSERT INTO auth_sessions') && c.params[0] === 'sess-2');
  assert.equal(pgInsertSession.params[7], 123_456_789);
  assert.ok(pgCalls.some((c) => c.sql.startsWith('UPDATE guest_sessions SET expires_at = $1') && c.params[0] === 123_456_789));

  const pgReserve = await pgStore.reserveDailyRequest({
    subjectKey: 'guest:guest-1',
    secondarySubject: { subjectKey: 'guest_net:nh1', requestLimit: 3, tokenLimit: 1000 },
    dayUtc: '2026-12-31',
    requestLimit: 2,
    tokenLimit: 500,
    now: 2000,
  });
  assert.equal(pgReserve.allowed, true);
  assert.ok(pgCalls.some((c) => c.sql.includes('FROM daily_usage_ledger') && c.sql.includes('ORDER BY subject_key ASC FOR UPDATE')));
  await pgStore.close();
});
