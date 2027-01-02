import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';
import { PostgresStore, resolvePgSslOption } from '../src/db/postgresStore.mjs';
import { SqliteStore } from '../src/db/sqliteStore.mjs';
import { normalizeClientIp } from '../src/security/rateLimiter.mjs';
import { apiJson, startMockUpstreamServer, startTestCloudServer } from './helpers.mjs';

test('tampered tokens, oversized payloads, invalid models/roles, SQL injection strings, and client quota spoofing fail safely without leaking secrets', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    billingMode: 'ALLOW_PAID',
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
    billingMode: 'ALLOW_PAID',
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
    billingMode: 'ALLOW_PAID',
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
      billingMode: 'ALLOW_PAID',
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
    billingMode: 'ALLOW_PAID',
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
    legacyDb
      .prepare(`INSERT INTO users (id, username, username_lower, password_hash, created_at) VALUES ('legacy-u', 'legacy_user', 'legacy_user', 'hash', 1000)`)
      .run();
    legacyDb
      .prepare(`INSERT INTO conversations (id, user_id, title, active_model_id, created_at, updated_at) VALUES ('legacy-c', 'legacy-u', 'Legacy Chat', 'claude-sonnet-4', 1000, 1000)`)
      .run();
    legacyDb
      .prepare(
        `INSERT INTO messages (id, conversation_id, user_id, client_message_id, seq, role, content, status, status_label, model_id, provider_id, created_at)
         VALUES ('legacy-m', 'legacy-c', 'legacy-u', 'cm-1', 1, 'assistant', 'Old reply', 'COMPLETED', 'Done', 'claude-sonnet-4', 'sypher-cloud', 1000)`,
      )
      .run();
    const v3Sql = fs.readFileSync(path.resolve(testDir, '../migrations/003_token_reservations_sqlite.sql'), 'utf8');
    legacyDb.exec(v3Sql);
    legacyDb
      .prepare(
        `INSERT INTO quota_reservations (id, primary_subject_key, day_utc, reserved_requests, reserved_tokens, actual_tokens, status, created_at, finalized_at)
         VALUES ('legacy-res', 'user:legacy-u', '2026-12-30', 1, 100, 42, 'FINALIZED', 1000, 1005)`,
      )
      .run();
    legacyDb.close();

    const upgradedStore = new SqliteStore(sqlitePath);
    await upgradedStore.migrate();
    const cols = upgradedStore.db.prepare('PRAGMA table_info(guest_sessions)').all().map((c) => c.name);
    assert.ok(cols.includes('network_signal_hash'));
    const ledgerCols = upgradedStore.db.prepare('PRAGMA table_info(daily_usage_ledger)').all().map((c) => c.name);
    assert.ok(ledgerCols.includes('reserved_tokens'));
    const legacyRow = upgradedStore.db.prepare('SELECT id, network_signal_hash FROM guest_sessions WHERE id = ?').get('legacy-g');
    assert.equal(legacyRow.id, 'legacy-g');
    assert.equal(legacyRow.network_signal_hash, null);

    // Historical attribution MUST stay UNKNOWN (never backfilled as FREE)
    const legacyMsg = upgradedStore.db
      .prepare('SELECT source_id, billing_tier FROM messages WHERE id = ?')
      .get('legacy-m');
    assert.equal(legacyMsg.source_id, null);
    assert.equal(legacyMsg.billing_tier, 'UNKNOWN');

    const legacyRes = await upgradedStore.getQuotaReservation('legacy-res');
    assert.equal(legacyRes.sourceId, null);
    assert.equal(legacyRes.billingTier, 'UNKNOWN');
    assert.equal(legacyRes.billingMode, 'UNKNOWN');

    const migVersions = upgradedStore.db.prepare('SELECT version FROM schema_migrations ORDER BY version ASC').all().map((m) => m.version);
    assert.deepEqual(migVersions, [1, 2, 3, 4]);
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
      if (normalized.includes('FROM conversations WHERE id = $1 AND user_id = $2 FOR UPDATE')) {
        return { rows: [{ id: 'pg-c1' }] };
      }
      if (normalized.includes('COALESCE(MAX(seq), 0) AS max_seq FROM messages')) {
        return { rows: [{ max_seq: 0 }] };
      }
      if (normalized.includes('FROM upstream_source_state WHERE scope_key = $1 FOR UPDATE')) {
        return {
          rows: pgState.sourceState ? [pgState.sourceState] : [],
        };
      }
      if (normalized.startsWith('INSERT INTO upstream_source_state')) {
        pgState.sourceState = {
          scope_key: params[0],
          source_id: params[1],
          model_id: params[2],
          availability_state: params[3],
          cooldown_until_epoch_ms: params[4],
          cooldown_reason: params[5],
          daily_requests_remaining: params[6],
          daily_window_day_utc: params[7],
          billing_blocked: params[8],
          last_http_status: params[9],
          updated_at: params[10],
        };
        return { rows: [], rowCount: 1 };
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
  assert.ok(pgCalls.some((c) => c.sql.includes('CREATE TABLE IF NOT EXISTS quota_reservations')));
  assert.ok(pgCalls.some((c) => c.sql.includes('CREATE TABLE IF NOT EXISTS upstream_source_state')));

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

  // Verify PostgresStore.upsertSourceCooldown locks row FOR UPDATE & never downgrades BILLING_BLOCKED
  const pgNow = 10_000;
  await pgStore.upsertSourceCooldown({
    scopeKey: 'source:openrouter',
    sourceId: 'openrouter',
    availabilityState: 'BILLING_BLOCKED',
    cooldownUntilEpochMs: pgNow + 86_400_000,
    cooldownReason: 'UPSTREAM_402_PAYMENT_REQUIRED',
    billingBlocked: true,
    lastHttpStatus: 402,
    updatedAt: pgNow,
  });
  const pgDowngradeAttempt = await pgStore.upsertSourceCooldown({
    scopeKey: 'source:openrouter',
    sourceId: 'openrouter',
    availabilityState: 'COOLDOWN',
    cooldownUntilEpochMs: pgNow + 60_000,
    cooldownReason: 'UPSTREAM_429_RATE_LIMITED',
    billingBlocked: false,
    lastHttpStatus: 429,
    updatedAt: pgNow + 10,
  });
  assert.equal(pgDowngradeAttempt.availabilityState, 'BILLING_BLOCKED');
  assert.equal(pgDowngradeAttempt.billingBlocked, true);
  assert.ok(pgCalls.some((c) => c.sql.includes('FROM upstream_source_state WHERE scope_key = $1 FOR UPDATE')));

  await pgStore.upsertMessages({
    userId: 'pg-u1',
    conversationId: 'pg-c1',
    activeModelId: 'openai/gpt-oss-120b',
    messages: [
      {
        clientMessageId: 'm1',
        role: 'assistant',
        content: 'ok',
        status: 'COMPLETED',
        statusLabel: 'Done',
        modelId: 'openai/gpt-oss-120b',
        providerId: 'sypher-cloud',
        sourceId: null,
        billingTier: 'UNKNOWN',
        errorDetail: null,
        retryable: false,
        inputTokens: 1,
        outputTokens: 1,
        totalTokens: 2,
        createdAt: pgNow,
      },
    ],
    now: pgNow,
  });
  assert.ok(
    pgCalls.some(
      (c) =>
        c.sql.includes('source_id = COALESCE(EXCLUDED.source_id, messages.source_id)') &&
        c.sql.includes("WHEN EXCLUDED.billing_tier = 'UNKNOWN' THEN messages.billing_tier"),
    ),
  );
  await pgStore.close();
});

test('concurrent token budget reservation blocks excess parallel streams, reconciles lower/higher usage, handles failures/cancellations/timeouts idempotently, and isolates signed-in users', async () => {
  const upstream = await startMockUpstreamServer();
  // Configure tight token budget: prompt (~14 tokens) + 120 output reserve = 134 tokens per stream.
  // With guestDailyTokens = 300, at most 2 streams can be concurrently reserved (268 <= 300; 3rd needs 402 > 300).
  const srv = await startTestCloudServer({
    billingMode: 'ALLOW_PAID',
    anthropicApiKey: 'sk-ant-reserve-test-123',
    anthropicBaseUrl: upstream.baseUrl,
    openaiApiKey: 'sk-openai-reserve-test-123',
    openaiBaseUrl: `${upstream.baseUrl}/v1/openai`,
    guestIssuanceHourlyLimit: 20,
    guestIssuanceDailyLimit: 20,
    guestDailyRequests: 20,
    guestDailyTokens: 300,
    guestNetworkDailyRequests: 20,
    guestNetworkDailyTokens: 360,
    guestReservationOutputTokens: 120,
    interruptedOutputBufferTokens: 40,
    guestRpm: 100,
    guestNetworkRpm: 100,
    authIpRpm: 100,
    upstreamFirstByteTimeoutMs: 120,
  });

  try {
    const g1 = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(g1.status, 201);
    const token1 = g1.json.accessToken;
    const guest1Key = `guest:${g1.json.guestId}`;
    const dayUtc = new Date().toISOString().slice(0, 10);

    // 1. Hold 2 streams open simultaneously while 4 requests arrive concurrently
    let releaseBarrier;
    let entered = 0;
    const resolvers = [];
    const bothOpen = new Promise((resolve) => {
      releaseBarrier = resolve;
    });
    upstream.state.streamBarrier = () => {
      entered += 1;
      if (entered === 2 && releaseBarrier) releaseBarrier();
      return new Promise((r) => resolvers.push(r));
    };

    // Fire 4 concurrent streams (attempting client-supplied token fields that MUST be ignored)
    const inflightPromises = [0, 1, 2, 3].map((i) =>
      fetch(`${srv.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token1}` },
        body: JSON.stringify({
          modelId: 'claude-sonnet-4',
          estimatedTokens: 1, // untrusted client field — server ignores
          usage: { totalTokens: 0 },
          messages: [{ role: 'user', content: `conc ${i}` }],
        }),
      }).then(async (res) => {
        const text = await res.text();
        return { status: res.status, text };
      }),
    );

    await bothOpen;
    // Small tick for the 3rd/4th requests to receive 429 before releasing the 2 open streams
    await new Promise((r) => setTimeout(r, 40));

    // Only 2 upstream requests should be in flight; ledger must show ~264 reserved tokens
    assert.equal(upstream.state.anthropicRequests.length, 2);
    const midUsage = await srv.app.store.getDailyUsage({ subjectKey: guest1Key, dayUtc });
    assert.equal(midUsage.requestsCount, 2);
    assert.ok(midUsage.reservedTokensCount >= 240 && midUsage.reservedTokensCount <= 300);

    // Release both open streams -> each settles to actual provider usage (30 tokens each = 60 total)
    for (const r of resolvers) r();
    upstream.state.streamBarrier = null;
    const results = await Promise.all(inflightPromises);
    assert.equal(results.filter((r) => r.status === 200).length, 2);
    assert.equal(results.filter((r) => r.status === 429).length, 2);

    // Unused reserved tokens are cleanly released (reservedTokensCount === 0, tokensCount === 60)
    const settledUsage = await srv.app.store.getDailyUsage({ subjectKey: guest1Key, dayUtc });
    assert.equal(settledUsage.reservedTokensCount, 0);
    assert.equal(settledUsage.tokensCount, 60);

    // 2. Upstream 401 auth error refunds BOTH request slot AND full token reservation
    upstream.state.nextErrorStatus = 401;
    upstream.state.nextErrorBody = JSON.stringify({ error: { message: 'bad upstream key' } });
    const reqsBeforeAuthErr = settledUsage.requestsCount;
    const authErrRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token1}` },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'auth err' }] }),
    });
    assert.equal(authErrRes.status, 200);
    await authErrRes.text();
    const afterAuthErr = await srv.app.store.getDailyUsage({ subjectKey: guest1Key, dayUtc });
    assert.equal(afterAuthErr.requestsCount, reqsBeforeAuthErr);
    assert.equal(afterAuthErr.reservedTokensCount, 0);
    assert.equal(afterAuthErr.tokensCount, 60);

    // 3. Actual usage exceeding initial reservation reconciles full provider usage cleanly
    upstream.state.nextAnthropicUsage = { inputTokens: 100, outputTokens: 80 }; // 180 > ~132 reserved
    const bigActual = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token1}` },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'big out' }] }),
    });
    assert.equal(bigActual.status, 200);
    await bigActual.text();
    const afterBig = await srv.app.store.getDailyUsage({ subjectKey: guest1Key, dayUtc });
    assert.equal(afterBig.reservedTokensCount, 0);
    assert.equal(afterBig.tokensCount, 240); // 60 + 180

    // 4. Guest 2 on the same network shares aggregate guestNetworkDailyTokens (360 total, 240 already spent -> 120 remaining)
    const g2 = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(g2.status, 201);
    const token2 = g2.json.accessToken;
    const g2Key = `guest:${g2.json.guestId}`;

    // Oversized prompt on Guest 2 (> 120 tokens remaining) rejected upfront BEFORE calling upstream
    const upstreamCountBeforeOversize = upstream.state.anthropicRequests.length;
    const hugePromptRes = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: token2,
      body: { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'a'.repeat(500) }] },
    });
    assert.equal(hugePromptRes.status, 429);
    assert.equal(hugePromptRes.json.error.code, 'GUEST_NETWORK_TOKEN_QUOTA_EXCEEDED');
    assert.equal(upstream.state.anthropicRequests.length, upstreamCountBeforeOversize);

    // Signed-in user on the SAME network remains completely isolated with its own 500k userDailyTokens
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'isolated_account', password: 'StrongPassword!123' },
    });
    assert.equal(reg.status, 201);
    const userChat = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${reg.json.accessToken}` },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'user isolated' }] }),
    });
    assert.equal(userChat.status, 200);
    await userChat.text();

    // 5. Separate server instance testing timeout, cancellation, mid-stream drop without usage, and idempotent double-finalize
    const srvEdge = await startTestCloudServer({
      billingMode: 'ALLOW_PAID',
      anthropicApiKey: 'sk-ant-edge-test-123',
      anthropicBaseUrl: upstream.baseUrl,
      openaiApiKey: 'sk-openai-edge-test-123',
      openaiBaseUrl: `${upstream.baseUrl}/v1/openai`,
      guestDailyRequests: 20,
      guestDailyTokens: 2000,
      guestNetworkDailyTokens: 2000,
      guestReservationOutputTokens: 400,
      interruptedOutputBufferTokens: 45,
      guestRpm: 100,
      guestNetworkRpm: 100,
      authIpRpm: 100,
      upstreamFirstByteTimeoutMs: 80,
    });
    try {
      const gEdge = await apiJson(srvEdge.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
      const edgeTok = gEdge.json.accessToken;
      const edgeKey = `guest:${gEdge.json.guestId}`;

      // 5a. Upstream first-byte timeout charges conservative input estimate & releases output reservation
      upstream.state.nextFirstByteDelayMs = 250;
      const toRes = await fetch(`${srvEdge.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${edgeTok}` },
        body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'timeout check' }] }),
      });
      const toText = await toRes.text();
      assert.ok(toText.includes('UPSTREAM_TIMEOUT'));
      const afterTo = await srvEdge.app.store.getDailyUsage({ subjectKey: edgeKey, dayUtc });
      assert.equal(afterTo.reservedTokensCount, 0);
      assert.ok(afterTo.tokensCount > 0 && afterTo.tokensCount < 50);

      // 5b. Mid-stream OpenAI drop with NO usage applies conservative partial + buffer accounting (not 0)
      const tokensBeforeDrop = afterTo.tokensCount;
      upstream.state.omitNextOpenAiUsage = true;
      const dropRes = await fetch(`${srvEdge.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${edgeTok}` },
        body: JSON.stringify({ modelId: 'gpt-4o-mini', messages: [{ role: 'user', content: 'drop stream' }] }),
      });
      await dropRes.text();
      const afterDrop = await srvEdge.app.store.getDailyUsage({ subjectKey: edgeKey, dayUtc });
      assert.equal(afterDrop.reservedTokensCount, 0);
      // Conservative fallback must charge input + partial output + 45 buffer (strictly > 45 and < 400 reserve)
      const dropDelta = afterDrop.tokensCount - tokensBeforeDrop;
      assert.ok(dropDelta >= 45 && dropDelta < 200, `Expected conservative fallback charge, got ${dropDelta}`);

      // 5c. Direct idempotent finalization & double-refund guard check
      const resId = 'idemp-test-res-1';
      const rsv = await srvEdge.app.store.reserveStreamQuota({
        reservationId: resId,
        primarySubjectKey: edgeKey,
        dayUtc,
        requestLimit: 50,
        tokenLimit: 2000,
        reservedTokens: 300,
        now: Date.now(),
      });
      assert.equal(rsv.allowed, true);
      const beforeFin = await srvEdge.app.store.getDailyUsage({ subjectKey: edgeKey, dayUtc });
      assert.equal(beforeFin.reservedTokensCount, 300);

      const f1 = await srvEdge.app.store.finalizeStreamQuota({
        reservationId: resId,
        actualTokens: 0,
        outcomeReason: 'UPSTREAM_AUTH_ERROR',
        refundRequest: true,
        now: Date.now(),
      });
      const f2 = await srvEdge.app.store.finalizeStreamQuota({
        reservationId: resId,
        actualTokens: 999,
        outcomeReason: 'DUPLICATE_RETRY',
        refundRequest: true,
        now: Date.now(),
      });
      assert.equal(f1.finalized, true);
      assert.equal(f2.finalized, false);
      assert.equal(f2.alreadySettled, true);
      const afterFin = await srvEdge.app.store.getDailyUsage({ subjectKey: edgeKey, dayUtc });
      assert.equal(afterFin.requestsCount, afterDrop.requestsCount);
      assert.equal(afterFin.tokensCount, afterDrop.tokensCount);
      assert.equal(afterFin.reservedTokensCount, 0);

      // 5d. Client mid-stream cancellation settles reservation cleanly with conservative accounting
      upstream.state.slowStreamDelayMs = 1500;
      const cancelAc = new AbortController();
      const cancelRes = await fetch(`${srvEdge.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${edgeTok}` },
        body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'cancel reserve test' }] }),
        signal: cancelAc.signal,
      });
      const rdr = cancelRes.body.getReader();
      await rdr.read();
      cancelAc.abort();
      await rdr.cancel().catch(() => {});
      await new Promise((r) => setTimeout(r, 80));
      upstream.state.slowStreamDelayMs = 0;
      const afterCancel = await srvEdge.app.store.getDailyUsage({ subjectKey: edgeKey, dayUtc });
      assert.equal(afterCancel.reservedTokensCount, 0);
      assert.ok(afterCancel.tokensCount > afterFin.tokensCount);

      // 5e. Orphaned stale reservation recovery helper clears stuck RESERVED rows safely
      await srvEdge.app.store.reserveStreamQuota({
        reservationId: 'orphan-sqlite-1',
        primarySubjectKey: edgeKey,
        dayUtc,
        requestLimit: 50,
        tokenLimit: 2000,
        reservedTokens: 77,
        now: Date.now() - 600_000,
      });
      const recRes = await srvEdge.app.store.reconcileStaleReservations({
        staleBeforeMs: Date.now() - 300_000,
        now: Date.now(),
      });
      assert.equal(recRes.reconciledCount, 1);
      const afterOrphan = await srvEdge.app.store.getDailyUsage({ subjectKey: edgeKey, dayUtc });
      assert.equal(afterOrphan.reservedTokensCount, 0);
      assert.equal(afterOrphan.tokensCount, afterCancel.tokensCount + 77);
    } finally {
      await srvEdge.close();
    }
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('CORS denies unconfigured origins by default, permits explicit allowlist only, emits HSTS/CSP/CORP headers, and resolves PostgreSQL SSL safely', async () => {
  // 1. Default CORS denies arbitrary cross-origin preflight and omits ACAO header
  const srvDefault = await startTestCloudServer({ nodeEnv: 'production' });
  try {
    const deniedPreflight = await fetch(`${srvDefault.baseUrl}/v1/models`, {
      method: 'OPTIONS',
      headers: { Origin: 'https://evil.attacker.example' },
    });
    assert.equal(deniedPreflight.status, 403);
    assert.equal(deniedPreflight.headers.get('access-control-allow-origin'), null);
    assert.equal(deniedPreflight.headers.get('strict-transport-security'), 'max-age=31536000; includeSubDomains');
    assert.equal(deniedPreflight.headers.get('cross-origin-resource-policy'), 'same-site');
    assert.equal(deniedPreflight.headers.get('content-security-policy'), "default-src 'none'; frame-ancestors 'none'");
  } finally {
    await srvDefault.close();
  }

  // 2. Explicit allowlist permits only matching origin
  const srvCors = await startTestCloudServer({
    corsAllowedOrigins: 'https://console.sypherlabs.example',
  });
  try {
    const allowedPreflight = await fetch(`${srvCors.baseUrl}/health`, {
      method: 'OPTIONS',
      headers: { Origin: 'https://console.sypherlabs.example' },
    });
    assert.equal(allowedPreflight.status, 204);
    assert.equal(allowedPreflight.headers.get('access-control-allow-origin'), 'https://console.sypherlabs.example');
    assert.equal(allowedPreflight.headers.get('vary'), 'Origin');

    const otherOrigin = await fetch(`${srvCors.baseUrl}/health`, {
      method: 'GET',
      headers: { Origin: 'https://other.example' },
    });
    assert.equal(otherOrigin.status, 200);
    assert.equal(otherOrigin.headers.get('access-control-allow-origin'), null);
  } finally {
    await srvCors.close();
  }

  // 3. PostgreSQL SSL mode resolution
  assert.equal(resolvePgSslOption('postgresql://u:p@127.0.0.1:5432/db', 'auto'), false);
  assert.equal(resolvePgSslOption('postgresql://u:p@db.host:5432/db', 'disable'), false);
  assert.deepEqual(resolvePgSslOption('postgresql://u:p@db.host:5432/db', 'no-verify'), { rejectUnauthorized: false });
  assert.deepEqual(resolvePgSslOption('postgresql://u:p@db.host:5432/db?sslmode=require', 'auto'), { rejectUnauthorized: true });
  // Ambiguous single-label and .internal hosts are NOT implicitly trusted by default; explicit allowlist required
  assert.deepEqual(resolvePgSslOption('postgresql://u:p@dpg-internal:5432/db', 'auto'), { rejectUnauthorized: true });
  assert.deepEqual(resolvePgSslOption('postgresql://u:p@postgres.internal:5432/db', 'auto'), { rejectUnauthorized: true });
  assert.equal(
    resolvePgSslOption('postgresql://u:p@dpg-internal:5432/db', 'auto', {
      trustedInternalHosts: ['dpg-internal'],
    }),
    undefined,
  );
  assert.equal(
    resolvePgSslOption('postgresql://u:p@postgres.internal:5432/db', 'auto', {
      trustedInternalHosts: ['postgres.internal'],
    }),
    undefined,
  );
  assert.deepEqual(
    resolvePgSslOption('postgresql://u:p@dpg-123.oregon-postgres.render.com:5432/db', 'auto'),
    { rejectUnauthorized: true },
  );
  assert.deepEqual(
    resolvePgSslOption('postgresql://u:p@db.project.supabase.co:5432/postgres', 'auto'),
    { rejectUnauthorized: true },
  );
});
