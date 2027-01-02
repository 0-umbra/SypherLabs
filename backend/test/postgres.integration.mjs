import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { PostgresStore } from '../src/db/postgresStore.mjs';
import { loadConfig } from '../src/config.mjs';
import { createSypherCloudServer } from '../src/server.mjs';
import { apiJson, collectSseEvents, startMockUpstreamServer } from './helpers.mjs';

const DATABASE_URL = (process.env.DATABASE_URL ?? '').trim();

function assertLivePostgresConfigured() {
  if (!DATABASE_URL) {
    throw new Error(
      'DATABASE_URL environment variable is required to execute real PostgreSQL integration tests.',
    );
  }
}

async function startPostgresCloudServer(overrides = {}) {
  assertLivePostgresConfigured();
  const secret =
    overrides.accessTokenSecret ??
    'ci-postgres-integration-test-secret-minimum-32-chars-0123456789';
  const config = loadConfig(
    {
      NODE_ENV: 'test',
      DATABASE_URL,
      PORT: '0',
      HOST: '127.0.0.1',
    },
    {
      ...overrides,
      databaseUrl: DATABASE_URL,
      accessTokenSecret: secret,
    },
  );
  const app = await createSypherCloudServer(config);
  const addr = await app.listen(0, '127.0.0.1');
  return {
    app,
    config,
    baseUrl: `http://127.0.0.1:${addr.port}`,
    async close() {
      await app.close();
    },
  };
}

async function resetTestDatabaseTables(store) {
  const pool = await store.ensurePool();
  await pool.query(
    `TRUNCATE TABLE upstream_source_state, quota_reservations, daily_usage_ledger, guest_issuance_ledger, messages, conversations, auth_sessions, guest_sessions, users CASCADE`,
  );
}

test('PostgreSQL migrations and live ping work cleanly, idempotently, and under concurrent boot', async () => {
  assertLivePostgresConfigured();
  const store = new PostgresStore(DATABASE_URL);
  try {
    await Promise.all([store.migrate(), store.migrate()]);
    await store.migrate();
    assert.equal(await store.ping(), true);
    const pool = await store.ensurePool();
    const migRes = await pool.query(
      `SELECT version, name FROM schema_migrations ORDER BY version ASC`,
    );
    assert.deepEqual(
      migRes.rows.map((r) => Number(r.version)),
      [1, 2, 3, 4],
    );
  } finally {
    await store.close();
  }
});

test('PostgreSQL guest issuance ledger enforces atomic limits under concurrent requests', async () => {
  const srv = await startPostgresCloudServer({
    guestIssuanceHourlyLimit: 4,
    guestIssuanceDailyLimit: 8,
    authIpRpm: 200,
    trustProxy: 'true',
    trustProxyHops: 1,
  });

  try {
    await resetTestDatabaseTables(srv.app.store);
    const forwardedIp = '198.51.100.77';

    const responses = await Promise.all(
      Array.from({ length: 12 }, (_, idx) =>
        apiJson(srv.baseUrl, '/v1/auth/guest', {
          method: 'POST',
          headers: { 'X-Forwarded-For': `203.0.113.${idx}, ${forwardedIp}` },
          body: { clientInstallId: `pg-concurrent-install-${idx}-0000` },
        }),
      ),
    );

    const created = responses.filter((r) => r.status === 201);
    const rejected = responses.filter((r) => r.status === 429);
    assert.equal(created.length, 4);
    assert.equal(rejected.length, 8);
    for (const r of rejected) {
      assert.equal(r.json.error.code, 'GUEST_ISSUANCE_LIMIT_EXCEEDED');
    }

    // Verify zero raw IP persisted in guest_sessions
    const pool = await srv.app.store.ensurePool();
    const rows = await pool.query(`SELECT network_signal_hash FROM guest_sessions`);
    assert.equal(rows.rows.length, 4);
    for (const row of rows.rows) {
      assert.match(row.network_signal_hash, /^[0-9a-f]{64}$/);
      assert.ok(!row.network_signal_hash.includes(forwardedIp));
    }
  } finally {
    await resetTestDatabaseTables(srv.app.store);
    await srv.close();
  }
});

test('PostgreSQL concurrent request & token reservations enforce guest session and aggregate network caps with zero leaks or deadlocks', async () => {
  assertLivePostgresConfigured();
  const upstream = await startMockUpstreamServer();
  const srv = await startPostgresCloudServer({
    billingMode: 'ALLOW_PAID',
    anthropicApiKey: 'sk-ant-pg-test-123456',
    anthropicBaseUrl: upstream.baseUrl,
    guestIssuanceHourlyLimit: 20,
    guestIssuanceDailyLimit: 20,
    guestDailyRequests: 10,
    guestDailyTokens: 320,
    guestNetworkDailyRequests: 10,
    guestNetworkDailyTokens: 450,
    guestReservationOutputTokens: 120,
    interruptedOutputBufferTokens: 35,
    guestRpm: 200,
    guestNetworkRpm: 200,
    authIpRpm: 200,
    trustProxy: 'true',
    trustProxyHops: 1,
  });

  try {
    await resetTestDatabaseTables(srv.app.store);
    const networkIp = '2001:db8:cafe:1234::5';

    // Mint 3 guests from the same IPv6 /64
    const guests = await Promise.all(
      [1, 2, 3].map((i) =>
        apiJson(srv.baseUrl, '/v1/auth/guest', {
          method: 'POST',
          headers: { 'X-Forwarded-For': `2001:db8:cafe:1234::${i}00` },
          body: {},
        }),
      ),
    );
    for (const g of guests) assert.equal(g.status, 201);

    // Hold admitted streams open via barrier:
    // Each stream reserves ~132 tokens; network cap 450 permits strictly 3 simultaneous reservations (396 <= 450).
    let openCount = 0;
    let resolveBarrierWait;
    const threeAdmitted = new Promise((r) => {
      resolveBarrierWait = r;
    });
    const gateResolvers = [];
    upstream.state.streamBarrier = () => {
      openCount += 1;
      if (openCount === 3 && resolveBarrierWait) resolveBarrierWait();
      return new Promise((r) => gateResolvers.push(r));
    };

    const requests = [];
    for (let gIdx = 0; gIdx < 3; gIdx++) {
      for (let m = 0; m < 2; m++) {
        requests.push(
          fetch(`${srv.baseUrl}/v1/chat/stream`, {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              Authorization: `Bearer ${guests[gIdx].json.accessToken}`,
              'X-Forwarded-For': networkIp,
            },
            body: JSON.stringify({
              modelId: 'claude-sonnet-4',
              messages: [{ role: 'user', content: `pg ${gIdx}-${m}` }],
            }),
          }).then(async (res) => ({ status: res.status, body: await res.text() })),
        );
      }
    }

    await threeAdmitted;
    await new Promise((r) => setTimeout(r, 80));

    // Only 3 upstream calls admitted; all other 3 blocked by session/network reservation limits
    assert.equal(upstream.state.anthropicRequests.length, 3);
    const pool = await srv.app.store.ensurePool();
    const midResRows = await pool.query(
      `SELECT id, status, reserved_tokens FROM quota_reservations WHERE status = 'RESERVED'`,
    );
    assert.equal(midResRows.rows.length, 3);

    for (const r of gateResolvers) r();
    upstream.state.streamBarrier = null;
    const outcomes = await Promise.all(requests);
    assert.equal(outcomes.filter((o) => o.status === 200).length, 3);
    assert.equal(outcomes.filter((o) => o.status === 429).length, 3);

    // After completion, every reservation is FINALIZED and reserved_tokens on daily_usage_ledger equals 0
    const remainingReserved = await pool.query(
      `SELECT COUNT(*) AS cnt FROM quota_reservations WHERE status = 'RESERVED'`,
    );
    assert.equal(Number(remainingReserved.rows[0].cnt), 0);

    const dayUtc = new Date().toISOString().slice(0, 10);
    let sessionSum = 0;
    for (const g of guests) {
      const u = await srv.app.store.getDailyUsage({
        subjectKey: `guest:${g.json.guestId}`,
        dayUtc,
      });
      assert.equal(u.reservedTokensCount, 0);
      sessionSum += u.tokensCount;
    }
    assert.equal(sessionSum, 90); // 3 streams * 30 actual tokens each

    const netLedgerRes = await pool.query(
      `SELECT requests_count, tokens_count, reserved_tokens FROM daily_usage_ledger WHERE subject_key LIKE 'guest_net:%' AND day_utc = $1`,
      [dayUtc],
    );
    assert.equal(netLedgerRes.rows.length, 1);
    assert.equal(Number(netLedgerRes.rows[0].requests_count), 3);
    assert.equal(Number(netLedgerRes.rows[0].tokens_count), 90);
    assert.equal(Number(netLedgerRes.rows[0].reserved_tokens), 0);

    // Auth failure refund + idempotent double finalize in PostgreSQL
    upstream.state.nextErrorStatus = 401;
    const failRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${guests[0].json.accessToken}`,
        'X-Forwarded-For': networkIp,
      },
      body: JSON.stringify({ modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'auth err pg' }] }),
    });
    const failEvents = await collectSseEvents(failRes);
    assert.equal(failEvents.find((e) => e.event === 'error').data.code, 'UPSTREAM_AUTH_ERROR');
    const afterRefund = await pool.query(
      `SELECT requests_count, tokens_count, reserved_tokens FROM daily_usage_ledger WHERE subject_key LIKE 'guest_net:%' AND day_utc = $1`,
      [dayUtc],
    );
    assert.equal(Number(afterRefund.rows[0].requests_count), 3); // refunded cleanly
    assert.equal(Number(afterRefund.rows[0].tokens_count), 90);
    assert.equal(Number(afterRefund.rows[0].reserved_tokens), 0);
  } finally {
    await resetTestDatabaseTables(srv.app.store);
    await srv.close();
    await upstream.close();
  }
});

test('PostgreSQL refresh rotation enforces guest TTL, expiry, logout, and replay revocation', async () => {
  const srv = await startPostgresCloudServer({
    userRefreshTtlSeconds: 2_592_000,
    guestRefreshTtlSeconds: 180,
  });
  try {
    await resetTestDatabaseTables(srv.app.store);

    const g = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(g.status, 201);

    const before = Date.now();
    const rot = await apiJson(srv.baseUrl, '/v1/auth/refresh', {
      method: 'POST',
      body: { refreshToken: g.json.refreshToken },
    });
    const after = Date.now();
    assert.equal(rot.status, 200);
    assert.equal(rot.json.mode, 'guest');

    const sessRow = await srv.app.store.getSessionById(rot.json.sessionId);
    assert.equal(sessRow.expiresAt, rot.json.refreshExpiresAtEpochMs);
    assert.equal(sessRow.guestExpiresAt, rot.json.refreshExpiresAtEpochMs);
    assert.ok(sessRow.expiresAt >= before + 180_000 && sessRow.expiresAt <= after + 180_000);

    // Replay old guest refresh token -> family revoked across auth_sessions and guest_sessions
    const replay = await apiJson(srv.baseUrl, '/v1/auth/refresh', {
      method: 'POST',
      body: { refreshToken: g.json.refreshToken },
    });
    assert.equal(replay.status, 401);
    assert.equal(replay.json.error.code, 'SESSION_REVOKED');
    const afterReplay = await srv.app.store.getSessionById(rot.json.sessionId);
    assert.ok(afterReplay.revokedAt !== null);
    assert.ok(afterReplay.guestRevokedAt !== null);

    // Expired guest session rejected with SESSION_EXPIRED
    const g2 = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const pool = await srv.app.store.ensurePool();
    await pool.query(`UPDATE auth_sessions SET expires_at = $1 WHERE id = $2`, [
      Date.now() - 1000,
      g2.json.sessionId,
    ]);
    await pool.query(`UPDATE guest_sessions SET expires_at = $1 WHERE id = $2`, [
      Date.now() - 1000,
      g2.json.guestId,
    ]);
    const expSession = await apiJson(srv.baseUrl, '/v1/auth/session', {
      token: g2.json.accessToken,
    });
    assert.equal(expSession.status, 401);
    assert.equal(expSession.json.error.code, 'SESSION_EXPIRED');

    // User registration + login + logout revocation
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'pg_user_iso', password: 'StrongPgPassword!99' },
    });
    assert.equal(reg.status, 201);
    const logout = await apiJson(srv.baseUrl, '/v1/auth/logout', {
      method: 'POST',
      token: reg.json.accessToken,
    });
    assert.equal(logout.status, 200);
    const checkUserAfterLogout = await apiJson(srv.baseUrl, '/v1/auth/session', {
      token: reg.json.accessToken,
    });
    assert.equal(checkUserAfterLogout.status, 401);
    assert.equal(checkUserAfterLogout.json.error.code, 'SESSION_REVOKED');
  } finally {
    await resetTestDatabaseTables(srv.app.store);
    await srv.close();
  }
});

test('PostgreSQL transaction rollback, deterministic multi-row locking (no deadlocks), stale recovery, and user isolation', async () => {
  assertLivePostgresConfigured();
  const store = new PostgresStore(DATABASE_URL);
  try {
    await store.migrate();
    await resetTestDatabaseTables(store);

    // 1. Transaction rollback leaves zero partial state
    const rollbackUserId = crypto.randomUUID();
    await assert.rejects(
      () =>
        store.withTransaction(async (client) => {
          await client.query(
            `INSERT INTO users (id, username, username_lower, password_hash, created_at)
             VALUES ($1, 'rollback_user', 'rollback_user', 'scrypt$hash', $2)`,
            [rollbackUserId, Date.now()],
          );
          throw new Error('Intentional mid-transaction abort');
        }),
      /Intentional mid-transaction abort/,
    );
    assert.equal(await store.findUserById(rollbackUserId), null);

    // 2. High-concurrency cross-subject reservation + finalization stress (no Postgres 40P01 deadlocks)
    const dayUtc = new Date().toISOString().slice(0, 10);
    const netKey = 'guest_net:stress_net_1';
    const guestA = 'guest:stress_a';
    const guestB = 'guest:stress_b';
    const now = Date.now();

    const stressTasks = Array.from({ length: 24 }, async (_, idx) => {
      const id = `stress-res-${idx}`;
      // Deliberately interleave guestA and guestB sharing netKey
      const primary = idx % 2 === 0 ? guestA : guestB;
      const rsv = await store.reserveStreamQuota({
        reservationId: id,
        primarySubjectKey: primary,
        secondarySubjectKey: netKey,
        dayUtc,
        requestLimit: 50,
        tokenLimit: 1000,
        secondaryRequestLimit: 50,
        secondaryTokenLimit: 1000,
        reservedTokens: 25,
        now,
      });
      if (!rsv.allowed) return 0;

      // Also test concurrent settlement race on the same reservation: strictly one succeeds
      const [fin1, fin2] = await Promise.all([
        store.finalizeStreamQuota({
          reservationId: id,
          actualTokens: 10,
          outcomeReason: 'COMPLETED',
          refundRequest: false,
          now: now + 5,
        }),
        store.finalizeStreamQuota({
          reservationId: id,
          actualTokens: 10,
          outcomeReason: 'DUPLICATE_FINALIZE',
          refundRequest: false,
          now: now + 6,
        }),
      ]);
      const settledCount = [fin1, fin2].filter((f) => f.finalized).length;
      assert.equal(settledCount, 1);
      return 10;
    });

    const settledAmounts = await Promise.all(stressTasks);
    const expectedTokens = settledAmounts.reduce((a, b) => a + b, 0);
    assert.equal(expectedTokens, 240);

    // Deterministic double-refund / duplicate-finalize test after refund
    const refundRaceId = 'pg-double-refund-1';
    const rr = await store.reserveStreamQuota({
      reservationId: refundRaceId,
      primarySubjectKey: guestA,
      secondarySubjectKey: netKey,
      dayUtc,
      requestLimit: 50,
      tokenLimit: 1000,
      secondaryRequestLimit: 50,
      secondaryTokenLimit: 1000,
      reservedTokens: 40,
      now,
    });
    assert.equal(rr.allowed, true);
    const rf1 = await store.finalizeStreamQuota({
      reservationId: refundRaceId,
      actualTokens: 0,
      outcomeReason: 'UPSTREAM_AUTH_ERROR',
      refundRequest: true,
      now: now + 10,
    });
    const rf2 = await store.finalizeStreamQuota({
      reservationId: refundRaceId,
      actualTokens: 500,
      outcomeReason: 'DUPLICATE_AFTER_REFUND',
      refundRequest: true,
      now: now + 11,
    });
    assert.equal(rf1.finalized, true);
    assert.equal(rf1.status, 'REFUNDED');
    assert.equal(rf2.finalized, false);
    assert.equal(rf2.alreadySettled, true);

    const netUsage = await store.getDailyUsage({ subjectKey: netKey, dayUtc });
    assert.equal(netUsage.requestsCount, 24);
    assert.equal(netUsage.tokensCount, 240);
    assert.equal(netUsage.reservedTokensCount, 0);

    // 3. Stale orphaned reservation recovery
    const orphanId = 'pg-orphan-res-1';
    const orphanRsv = await store.reserveStreamQuota({
      reservationId: orphanId,
      primarySubjectKey: guestA,
      secondarySubjectKey: netKey,
      dayUtc,
      requestLimit: 50,
      tokenLimit: 1000,
      secondaryRequestLimit: 50,
      secondaryTokenLimit: 1000,
      reservedTokens: 50,
      now: now - 600_000,
    });
    assert.equal(orphanRsv.allowed, true);
    const rec = await store.reconcileStaleReservations({
      staleBeforeMs: now - 300_000,
      now: now + 1000,
    });
    assert.equal(rec.reconciledCount, 1);
    const orphanRow = await store.getQuotaReservation(orphanId);
    assert.equal(orphanRow.status, 'FINALIZED');
    assert.equal(orphanRow.outcomeReason, 'ORPHANED_STALE_RESERVATION');
    assert.equal(orphanRow.actualTokens, 50);

    // 4. User isolation & idempotent import verification on live PostgreSQL
    await store.createUser({ id: 'pg-u1', username: 'pg_alice', passwordHash: 'scrypt$x', now });
    await store.createUser({ id: 'pg-u2', username: 'pg_bob', passwordHash: 'scrypt$x', now });
    const imp1 = await store.importConversation({
      userId: 'pg-u1',
      importBatchId: 'pg-batch-1',
      title: 'Postgres Transfer',
      activeModelId: 'claude-sonnet-4',
      messages: [
        {
          clientMessageId: 'm1',
          role: 'user',
          content: 'Hello Postgres',
          status: 'COMPLETED',
          statusLabel: 'You',
          modelId: 'claude-sonnet-4',
          providerId: 'sypher-cloud',
          errorDetail: null,
          retryable: false,
          inputTokens: null,
          outputTokens: null,
          totalTokens: null,
          createdAt: now,
        },
      ],
      now,
    });
    assert.equal(imp1.deduplicated, false);
    const impDup = await store.importConversation({
      userId: 'pg-u1',
      importBatchId: 'pg-batch-1',
      title: 'Postgres Transfer',
      activeModelId: 'claude-sonnet-4',
      messages: [
        {
          clientMessageId: 'm1',
          role: 'user',
          content: 'Hello Postgres',
          status: 'COMPLETED',
          statusLabel: 'You',
          modelId: 'claude-sonnet-4',
          providerId: 'sypher-cloud',
          errorDetail: null,
          retryable: false,
          inputTokens: null,
          outputTokens: null,
          totalTokens: null,
          createdAt: now,
        },
      ],
      now,
    });
    assert.equal(impDup.deduplicated, true);
    assert.equal(await store.getConversationForUser({ conversationId: imp1.conversation.id, userId: 'pg-u2' }), null);
  } finally {
    await resetTestDatabaseTables(store);
    await store.close();
  }
});

test('PostgreSQL FREE_ONLY failover persists upstream_source_state cooldowns across restarts and preserves single reservation', async () => {
  assertLivePostgresConfigured();
  const upstream = await startMockUpstreamServer();
  const srvFree = await startPostgresCloudServer({
    billingMode: 'FREE_ONLY',
    openrouterApiKey: 'sk-or-pg-test-123456',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk_pg_test_123456',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    guestRpm: 100,
    guestNetworkRpm: 100,
  });

  try {
    await resetTestDatabaseTables(srvFree.app.store);
    const guestFree = await apiJson(srvFree.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(guestFree.status, 201);

    // Inject 429 on OpenRouter with Retry-After -> failover to Groq using a single reservation
    upstream.state.nextOpenRouterBehavior = {
      status: 429,
      headers: { 'Retry-After': '45' },
    };
    const failoverRes = await fetch(`${srvFree.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${guestFree.json.accessToken}`,
      },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'pg free failover' }],
      }),
    });
    assert.equal(failoverRes.status, 200);
    const failoverEvents = await collectSseEvents(failoverRes);
    const doneEv = failoverEvents.find((e) => e.event === 'done');
    assert.equal(doneEv.data.sourceId, 'groq');
    assert.equal(doneEv.data.fallbackUsed, true);
    assert.equal(doneEv.data.quota.requestsUsedToday, 1);

    // Verify quota_reservations recorded FREE tier and UNKNOWN is not used for live free rows
    const pool = await srvFree.app.store.ensurePool();
    const resRows = await pool.query(`SELECT billing_tier, billing_mode, source_id FROM quota_reservations`);
    assert.equal(resRows.rows.length, 1);
    assert.equal(resRows.rows[0].billing_tier, 'FREE');
    assert.equal(resRows.rows[0].billing_mode, 'FREE_ONLY');
    assert.equal(resRows.rows[0].source_id, 'groq');

    // Restart Postgres server -> persisted cooldown must route straight to Groq without calling OpenRouter
    const openRouterHitsBeforeRestart = upstream.state.openRouterRequests.length;
    await srvFree.close();

    const srvFreeRestarted = await startPostgresCloudServer({
      billingMode: 'FREE_ONLY',
      openrouterApiKey: 'sk-or-pg-test-123456',
      openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
      groqApiKey: 'gsk_pg_test_123456',
      groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
      groqFreePlanConfirmed: true,
      groqFreeModels: 'openai/gpt-oss-120b',
      guestRpm: 100,
      guestNetworkRpm: 100,
    });
    try {
      const resAfterRestart = await fetch(`${srvFreeRestarted.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${guestFree.json.accessToken}`,
        },
        body: JSON.stringify({
          modelId: 'openai/gpt-oss-120b:free',
          messages: [{ role: 'user', content: 'pg cooldown persisted' }],
        }),
      });
      assert.equal(resAfterRestart.status, 200);
      const ev2 = await collectSseEvents(resAfterRestart);
      assert.equal(ev2.find((e) => e.event === 'done').data.sourceId, 'groq');
      assert.equal(upstream.state.openRouterRequests.length, openRouterHitsBeforeRestart);

      // Verify concurrent 429 cannot downgrade BILLING_BLOCKED in PostgreSQL and syncFromStore reflects DB writes
      const pgNow = Date.now();
      await srvFreeRestarted.app.store.upsertSourceCooldown({
        scopeKey: 'source:openrouter',
        sourceId: 'openrouter',
        availabilityState: 'BILLING_BLOCKED',
        cooldownUntilEpochMs: pgNow + 86_400_000,
        cooldownReason: 'UPSTREAM_402_PAYMENT_REQUIRED',
        billingBlocked: true,
        lastHttpStatus: 402,
        updatedAt: pgNow,
      });
      await srvFreeRestarted.app.store.upsertSourceCooldown({
        scopeKey: 'source:openrouter',
        sourceId: 'openrouter',
        availabilityState: 'COOLDOWN',
        cooldownUntilEpochMs: pgNow + 30_000,
        cooldownReason: 'UPSTREAM_429_RATE_LIMITED',
        billingBlocked: false,
        lastHttpStatus: 429,
        updatedAt: pgNow + 5,
      });
      const healthPg = await apiJson(srvFreeRestarted.baseUrl, '/health');
      assert.equal(
        healthPg.json.sources.find((s) => s.sourceId === 'openrouter').availabilityState,
        'billing_blocked',
      );

      // Verify v0.5.0 Android message sync preserves server source_id & billing_tier in PostgreSQL
      const pgUser = await apiJson(srvFreeRestarted.baseUrl, '/v1/auth/register', {
        method: 'POST',
        body: { username: 'pg_android_sync', password: 'StrongPassword!123' },
      });
      const pgTok = pgUser.json.accessToken;
      const pgConv = await apiJson(srvFreeRestarted.baseUrl, '/v1/conversations', {
        method: 'POST',
        token: pgTok,
        body: { title: 'PG Sync', activeModelId: 'openai/gpt-oss-120b:free' },
      });
      const pgConvId = pgConv.json.conversation.id;
      const pgStream = await fetch(`${srvFreeRestarted.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${pgTok}` },
        body: JSON.stringify({
          modelId: 'openai/gpt-oss-120b:free',
          conversationId: pgConvId,
          userMessageId: 'pg-u-1',
          assistantMessageId: 'pg-a-1',
          messages: [{ role: 'user', content: 'pg sync test' }],
        }),
      });
      assert.equal(pgStream.status, 200);
      await collectSseEvents(pgStream);

      const pgSync = await apiJson(srvFreeRestarted.baseUrl, `/v1/conversations/${pgConvId}/messages`, {
        method: 'POST',
        token: pgTok,
        body: {
          activeModelId: 'openai/gpt-oss-120b',
          messages: [
            {
              id: 'pg-a-1',
              role: 'assistant',
              content: 'Groq reply',
              status: 'COMPLETED',
              statusLabel: 'openai/gpt-oss-120b · Completed',
              modelId: 'openai/gpt-oss-120b',
              providerId: 'sypher-cloud',
              retryable: false,
              timestampEpochMs: Date.now(),
            },
          ],
        },
      });
      assert.equal(pgSync.status, 200);
      const syncedPgMsg = pgSync.json.messages.find((m) => m.id === 'pg-a-1');
      assert.equal(syncedPgMsg.sourceId, 'groq');
      assert.equal(syncedPgMsg.billingTier, 'FREE');

      // Verify upsertMessages in PostgreSQL updates role on conflict when retrying an error turn
      await apiJson(srvFreeRestarted.baseUrl, `/v1/conversations/${pgConvId}/messages`, {
        method: 'POST',
        token: pgTok,
        body: {
          messages: [
            {
              id: 'pg-retry-1',
              role: 'error',
              content: 'Initial failure',
              status: 'FAILED',
              retryable: true,
              timestampEpochMs: Date.now(),
            },
          ],
        },
      });
      const pgRetried = await apiJson(srvFreeRestarted.baseUrl, `/v1/conversations/${pgConvId}/messages`, {
        method: 'POST',
        token: pgTok,
        body: {
          activeModelId: 'openai/gpt-oss-120b',
          messages: [
            {
              id: 'pg-retry-1',
              role: 'assistant',
              content: 'Succeeded on retry',
              status: 'COMPLETED',
              retryable: false,
              timestampEpochMs: Date.now() + 10,
            },
          ],
        },
      });
      assert.equal(pgRetried.status, 200);
      const retriedPgMsg = pgRetried.json.messages.find((m) => m.id === 'pg-retry-1');
      assert.equal(retriedPgMsg.role, 'assistant');
      assert.equal(retriedPgMsg.status, 'COMPLETED');
    } finally {
      await resetTestDatabaseTables(srvFreeRestarted.app.store);
      await srvFreeRestarted.close();
    }
  } finally {
    await upstream.close();
  }
});

test('PostgreSQL Phase 10 multi-user concurrent FREE_ONLY streaming enforces strict per-user isolation and restart persistence', async () => {
  assertLivePostgresConfigured();
  const upstream = await startMockUpstreamServer();
  const secret = 'pg-phase10-multi-user-secret-minimum-32-chars-0123456789';
  let srv = await startPostgresCloudServer({
    billingMode: 'FREE_ONLY',
    accessTokenSecret: secret,
    openrouterApiKey: 'sk-or-pg-multi-123456',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    userDailyRequests: 1,
    userRpm: 100,
    authIpRpm: 100,
  });

  try {
    await resetTestDatabaseTables(srv.app.store);
    const alice = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'pg_multi_alice', password: 'StrongPgAlicePassword!123' },
    });
    const bob = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'pg_multi_bob', password: 'StrongPgBobPassword!123' },
    });
    assert.equal(alice.status, 201);
    assert.equal(bob.status, 201);

    const aliceConv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: alice.json.accessToken,
      body: { title: 'PG Alice Thread', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    const bobConv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: bob.json.accessToken,
      body: { title: 'PG Bob Thread', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    const aliceConvId = aliceConv.json.conversation.id;
    const bobConvId = bobConv.json.conversation.id;

    // Concurrent streaming into separate user conversations
    let arrived = 0;
    let releaseBarrier;
    const bothAtBarrier = new Promise((resolve) => {
      releaseBarrier = resolve;
    });
    const waiters = [];
    upstream.state.streamBarrier = () => {
      arrived += 1;
      if (arrived === 2) releaseBarrier();
      return new Promise((r) => waiters.push(r));
    };

    const pAlice = fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${alice.json.accessToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        conversationId: aliceConvId,
        userMessageId: 'pg-ma-u1',
        assistantMessageId: 'pg-ma-a1',
        messages: [{ role: 'user', content: 'Alice PG turn 1' }],
      }),
    }).then((r) => collectSseEvents(r));

    const pBob = fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${bob.json.accessToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        conversationId: bobConvId,
        userMessageId: 'pg-mb-u1',
        assistantMessageId: 'pg-mb-a1',
        messages: [{ role: 'user', content: 'Bob PG turn 1' }],
      }),
    }).then((r) => collectSseEvents(r));

    await bothAtBarrier;
    for (const r of waiters) r();
    upstream.state.streamBarrier = null;
    const [evAlice, evBob] = await Promise.all([pAlice, pBob]);
    assert.equal(evAlice.find((e) => e.event === 'done').data.quota.requestsUsedToday, 1);
    assert.equal(evBob.find((e) => e.event === 'done').data.quota.requestsUsedToday, 1);

    // Exhausted Alice cannot overwrite or attach to Bob's conversation; Bob cannot read Alice's
    const crossRead = await apiJson(srv.baseUrl, `/v1/conversations/${aliceConvId}/messages`, {
      token: bob.json.accessToken,
    });
    assert.equal(crossRead.status, 404);

    // Restart against the same PostgreSQL DB and verify persisted isolation & quotas
    await srv.close();
    srv = await startPostgresCloudServer({
      billingMode: 'FREE_ONLY',
      accessTokenSecret: secret,
      openrouterApiKey: 'sk-or-pg-multi-123456',
      openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
      userDailyRequests: 1,
    });

    const aliceLogin = await apiJson(srv.baseUrl, '/v1/auth/login', {
      method: 'POST',
      body: { username: 'pg_multi_alice', password: 'StrongPgAlicePassword!123' },
    });
    assert.equal(aliceLogin.status, 200);
    assert.equal(aliceLogin.json.quota.requestsUsedToday, 1);
    const aliceMsgs = await apiJson(srv.baseUrl, `/v1/conversations/${aliceConvId}/messages`, {
      token: aliceLogin.json.accessToken,
    });
    assert.equal(aliceMsgs.status, 200);
    assert.equal(aliceMsgs.json.messages.length, 2);
    assert.equal(aliceMsgs.json.messages[0].content, 'Alice PG turn 1');

    const aliceOver = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: aliceLogin.json.accessToken,
      body: {
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'Over PG user quota' }],
      },
    });
    assert.equal(aliceOver.status, 429);
    assert.equal(aliceOver.json.error.code, 'DAILY_REQUEST_QUOTA_EXCEEDED');
  } finally {
    await resetTestDatabaseTables(srv.app.store);
    await srv.close();
    await upstream.close();
  }
});

test('PostgreSQL effective Pool TLS fails closed without cleartext fallback when require/verify-full runs against a non-TLS PostgreSQL server', async () => {
  assertLivePostgresConfigured();
  const parsed = new URL(DATABASE_URL);
  const host = parsed.hostname.toLowerCase();
  if (host !== '127.0.0.1' && host !== 'localhost' && host !== '::1') {
    return;
  }

  for (const mode of ['require', 'verify-full']) {
    const strictStore = new PostgresStore(`${DATABASE_URL}${DATABASE_URL.includes('?') ? '&' : '?'}sslmode=disable`, {
      sslMode: mode,
    });
    try {
      const pool = await strictStore.ensurePool();
      const client = new pool.Client(pool.options);
      assert.deepEqual(client.connectionParameters.ssl, { rejectUnauthorized: true });
      assert.deepEqual(client.ssl, { rejectUnauthorized: true });
      assert.deepEqual(client.connection.ssl, { rejectUnauthorized: true });
      await assert.rejects(() => pool.query('SELECT 1'), /does not support SSL/i);
    } finally {
      await strictStore.close();
    }
  }
});
