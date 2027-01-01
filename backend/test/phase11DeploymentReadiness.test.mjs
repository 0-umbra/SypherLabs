import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { apiJson, startTestCloudServer } from './helpers.mjs';
import { collectKnownSecrets, sanitizeMessage } from '../src/security/sanitize.mjs';
import { looksLikePaidOrBlockedModelId } from '../src/upstream/billingGuard.mjs';
import { verifyDeployedGateway } from '../scripts/verifyLiveDeployment.mjs';

const execFileAsync = promisify(execFile);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const VERIFY_SCRIPT_PATH = path.resolve(__dirname, '../scripts/verifyLiveDeployment.mjs');

async function startSwitchableMockUpstream() {
  const state = { failDiscovery: false };
  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    for await (const _chunk of req) {
      // drain body
    }

    if (req.method === 'GET' && url.pathname === '/openrouter/api/v1/key') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ data: { free_model_daily_requests: { used: 0, limit: 50, remaining: 50 } } }));
      return;
    }
    if (req.method === 'GET' && url.pathname === '/openrouter/api/v1/models') {
      if (state.failDiscovery) {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'OpenRouter outage' } }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          data: [
            {
              id: 'openai/gpt-oss-120b:free',
              name: 'GPT-OSS 120B (free)',
              context_length: 131072,
              pricing: { prompt: '0', completion: '0', request: '0' },
              architecture: { output_modalities: ['text'] },
            },
          ],
        }),
      );
      return;
    }
    if (req.method === 'GET' && url.pathname === '/groq/openai/v1/models') {
      if (state.failDiscovery) {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'Groq outage' } }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ data: [{ id: 'openai/gpt-oss-120b', owned_by: 'OpenAI', active: true }] }));
      return;
    }
    if (
      req.method === 'POST' &&
      (url.pathname === '/openrouter/api/v1/chat/completions' ||
        url.pathname === '/groq/openai/v1/chat/completions')
    ) {
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      res.write(
        `data: ${JSON.stringify({ choices: [{ delta: { content: 'OK' }, finish_reason: null }] })}\n\n`,
      );
      res.write(
        `data: ${JSON.stringify({
          choices: [{ delta: {}, finish_reason: 'stop' }],
          usage: { prompt_tokens: 6, completion_tokens: 2, total_tokens: 8 },
        })}\n\n`,
      );
      res.write('data: [DONE]\n\n');
      res.end();
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  return {
    baseUrl: `http://127.0.0.1:${addr.port}`,
    state,
    async close() {
      server.closeAllConnections?.();
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

async function startCustomMockGateway({
  mode = 'healthy',
  onLogout = null,
  onDeleteConversation = null,
} = {}) {
  const issuedTokens = [];
  const state = {
    guestLoggedOut: false,
    userALoggedOut: false,
    userBLoggedOut: false,
    convDeleted: false,
    logoutCount: 0,
  };
  let heartbeatTimer = null;

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    let bodyText = '';
    for await (const chunk of req) {
      bodyText += chunk.toString();
    }

    if (req.method === 'GET' && (url.pathname === '/health' || url.pathname === '/ready')) {
      if (mode === 'health_timeout') {
        return; // Hold open until aborted by verifier requestTimeoutMs
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          status: 'ok',
          billingMode: 'FREE_ONLY',
          storageDriver: 'sqlite',
          database: { ok: true },
          inferenceReady: mode !== 'cooldown_ready_false',
          configuredProviders: ['openrouter'],
        }),
      );
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/auth/guest') {
      const tok = 'eyJguestTokenHeader.eyJguestPayloadPart.sigGuestSecretToken99';
      const rt = 'sypher_rt_guest_refresh_secret_123456';
      issuedTokens.push(tok, rt);
      res.writeHead(201, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ mode: 'guest', accessToken: tok, refreshToken: rt }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/auth/login') {
      const parsed = JSON.parse(bodyText || '{}');
      const isA = parsed.username === 'probe_a';
      const tok = isA
        ? 'eyJuserATokenHeader.eyJuserAPayloadPart.sigUserASecretToken11'
        : 'eyJuserBTokenHeader.eyJuserBPayloadPart.sigUserBSecretToken22';
      const rt = isA ? 'sypher_rt_user_a_refresh_123456' : 'sypher_rt_user_b_refresh_123456';
      issuedTokens.push(tok, rt);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ mode: 'user', accessToken: tok, refreshToken: rt }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/auth/logout') {
      state.logoutCount += 1;
      const authHeader = req.headers.authorization ?? '';
      if (onLogout) {
        const override = onLogout(authHeader, bodyText);
        if (override) {
          res.writeHead(override.status, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify(override.body));
          return;
        }
      }
      if (authHeader.includes('sigGuestSecretToken99')) state.guestLoggedOut = true;
      if (authHeader.includes('sigUserASecretToken11')) state.userALoggedOut = true;
      if (authHeader.includes('sigUserBSecretToken22')) state.userBLoggedOut = true;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ revoked: true }));
      return;
    }

    if (req.method === 'GET' && url.pathname === '/v1/auth/session') {
      const authHeader = req.headers.authorization ?? '';
      const revoked =
        (authHeader.includes('sigGuestSecretToken99') && state.guestLoggedOut) ||
        (authHeader.includes('sigUserASecretToken11') && state.userALoggedOut) ||
        (authHeader.includes('sigUserBSecretToken22') && state.userBLoggedOut);
      res.writeHead(revoked ? 401 : 200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(revoked ? { error: { code: 'UNAUTHORIZED' } } : { mode: 'guest' }));
      return;
    }

    if (req.method === 'GET' && url.pathname.startsWith('/v1/models')) {
      if (mode === 'readiness_mismatch' || mode === 'cooldown_ready_false') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            status: 'error',
            billingMode: 'FREE_ONLY',
            configuredProviders: ['openrouter'],
            models: [],
            warnings: ['Upstream provider unreachable'],
          }),
        );
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          status: 'ready',
          billingMode: 'FREE_ONLY',
          configuredProviders: ['openrouter'],
          models: [
            {
              id: 'openai/gpt-oss-120b:free',
              sourceId: 'openrouter',
              billingTier: 'free',
              availabilityState: 'available',
            },
          ],
        }),
      );
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/conversations') {
      const authHeader = req.headers.authorization ?? '';
      if (authHeader.includes('sigGuestSecretToken99')) {
        res.writeHead(403, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { code: 'GUEST_NOT_ALLOWED', message: 'Forbidden' } }));
        return;
      }
      res.writeHead(201, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ conversation: { id: 'conv-probe-1', title: 'Probe' } }));
      return;
    }

    if (req.method === 'GET' && url.pathname === '/v1/conversations/conv-probe-1/messages') {
      const authHeader = req.headers.authorization ?? '';
      if (authHeader.includes('sigUserBSecretToken22')) {
        res.writeHead(404, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { code: 'CONVERSATION_NOT_FOUND' } }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          messages: [
            { id: 'm1', role: 'user', content: 'hi' },
            { id: 'm2', role: 'assistant', content: 'OK' },
          ],
        }),
      );
      return;
    }

    if (req.method === 'DELETE' && url.pathname === '/v1/conversations/conv-probe-1') {
      if (onDeleteConversation) {
        const override = onDeleteConversation(req.headers.authorization ?? '');
        if (override) {
          res.writeHead(override.status, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify(override.body));
          return;
        }
      }
      state.convDeleted = true;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ deleted: true }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/chat/stream') {
      const authHeader = req.headers.authorization ?? '';
      const parsed = JSON.parse(bodyText || '{}');
      if (parsed.modelId === 'openai/gpt-4o') {
        res.writeHead(403, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { code: 'BILLING_GUARD_BLOCKED', message: 'Paid blocked' } }));
        return;
      }
      if (parsed.conversationId && authHeader.includes('sigUserBSecretToken22')) {
        res.writeHead(404, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { code: 'CONVERSATION_NOT_FOUND' } }));
        return;
      }

      if (mode === 'sse_idle_stall') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: start\ndata: {"sourceId":"openrouter"}\n\n');
        return; // Keep connection stalled indefinitely until idle timeout aborts it
      }
      if (mode === 'sse_total_deadline') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: start\ndata: {"sourceId":"openrouter"}\n\n');
        heartbeatTimer = setInterval(() => {
          if (!res.writableEnded && !res.destroyed) {
            res.write(': keepalive\n\n');
          }
        }, 35);
        return;
      }
      if (mode === 'sse_oversized') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write(`event: delta\ndata: ${JSON.stringify({ text: 'A'.repeat(2048) })}\n\n`);
        res.end();
        return;
      }
      if (mode === 'sse_malformed_json') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: delta\ndata: {not-valid-json\n\n');
        res.end();
        return;
      }
      if (mode === 'sse_incomplete_missing_done') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: delta\ndata: {"text":"partial"}\n\n');
        res.end();
        return;
      }
      if (mode === 'sse_truncated_frame') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: delta\ndata: {"text":"partial"');
        res.end();
        return;
      }

      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      res.write('event: delta\ndata: {"text":"OK"}\n\n');
      res.write(
        'event: done\ndata: {"sourceId":"openrouter","billingTier":"free","quota":{"requestsUsedToday":1}}\n\n',
      );
      res.end();
      return;
    }

    res.writeHead(404);
    res.end();
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  return {
    baseUrl: `http://127.0.0.1:${addr.port}`,
    state,
    issuedTokens,
    async close() {
      if (heartbeatTimer) clearInterval(heartbeatTimer);
      server.closeAllConnections?.();
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

function assertNoSecretsInRun(logs, result, forbiddenSecrets) {
  const serialized = `${logs.join('\n')}\n${JSON.stringify(result)}`;
  for (const secret of forbiddenSecrets) {
    assert.equal(serialized.includes(secret), false, `Secret leaked into verifier output: ${secret}`);
  }
  assert.equal(/sypher_rt_[^\s"[]+/i.test(serialized), false, 'Refresh token leaked into verifier output');
  assert.equal(/eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/.test(serialized), false, 'JWT leaked into output');
}

test('Phase 11 Audit Fix 1: paid model detection catches slash-prefixed paid models during outages without blocking free gpt-oss variants', async () => {
  assert.equal(looksLikePaidOrBlockedModelId('openai/gpt-4o'), true);
  assert.equal(looksLikePaidOrBlockedModelId('anthropic/claude-sonnet-4'), true);
  assert.equal(looksLikePaidOrBlockedModelId('openai::gpt-4o-mini'), true);
  assert.equal(looksLikePaidOrBlockedModelId('openrouter/auto:free'), true);
  assert.equal(looksLikePaidOrBlockedModelId('openai/gpt-oss-120b:thinking'), true);
  assert.equal(looksLikePaidOrBlockedModelId('openai/gpt-oss-120b:free'), false);
  assert.equal(looksLikePaidOrBlockedModelId('openai/gpt-oss-120b'), false);

  const upstream = await startSwitchableMockUpstream();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-phase11-audit1',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk-phase11-audit1',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
  });
  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const tok = guest.json.accessToken;

    upstream.state.failDiscovery = true;
    for (const paidId of ['openai/gpt-4o', 'anthropic/claude-3.5-sonnet', 'openai/gpt-oss-120b:thinking']) {
      const res = await apiJson(srv.baseUrl, '/v1/chat/stream', {
        method: 'POST',
        token: tok,
        body: { modelId: paidId, messages: [{ role: 'user', content: 'hi' }] },
      });
      assert.equal(res.status, 403, `Expected 403 BILLING_GUARD_BLOCKED for ${paidId}`);
      assert.equal(res.json.error.code, 'BILLING_GUARD_BLOCKED');
    }

    for (const freeId of ['openai/gpt-oss-120b:free', 'openai/gpt-oss-120b']) {
      const res = await apiJson(srv.baseUrl, '/v1/chat/stream', {
        method: 'POST',
        token: tok,
        body: { modelId: freeId, messages: [{ role: 'user', content: 'hi' }] },
      });
      assert.equal(res.status, 503, `Expected 503 UPSTREAM_UNAVAILABLE for ${freeId}`);
      assert.equal(res.json.error.code, 'UPSTREAM_UNAVAILABLE');
    }
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('Phase 11 Audit Fix 2: sanitizeMessage redacts PostgreSQL credentials and /health + /ready report inferenceReady accurately', async () => {
  const sanitized = sanitizeMessage(
    'Failed connecting to postgresql://sypher_admin:SuperSecretPass99!@db.example.com:5432/prod',
  );
  assert.equal(sanitized.includes('SuperSecretPass99'), false);
  assert.equal(sanitized.includes('[REDACTED]'), true);
  const dbSecrets = collectKnownSecrets({
    databaseUrl: 'postgresql://sypher_admin:DbOnlySecret99!@db.example.com:5432/prod',
  });
  assert.equal(dbSecrets.includes('DbOnlySecret99!'), true);
  assert.equal(sanitizeMessage('password auth failed: DbOnlySecret99!', dbSecrets).includes('DbOnlySecret99!'), false);

  const unconfigured = await startTestCloudServer({ nodeEnv: 'production' });
  try {
    const h = await apiJson(unconfigured.baseUrl, '/health');
    assert.equal(h.status, 200);
    assert.equal(h.json.database.ok, true);
    assert.equal(h.json.inferenceReady, false);
  } finally {
    await unconfigured.close();
  }

  const upstream = await startSwitchableMockUpstream();
  const configured = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-phase11-health',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
  });
  try {
    const hReady = await apiJson(configured.baseUrl, '/ready');
    assert.equal(hReady.status, 200);
    assert.equal(hReady.json.inferenceReady, true);

    await configured.app.cooldownRegistry.recordUpstreamFailure({
      sourceId: 'openrouter',
      upstreamModelId: 'openai/gpt-oss-120b:free',
      status: 429,
      code: 'UPSTREAM_RATE_LIMITED',
    });
    const hCooling = await apiJson(configured.baseUrl, '/ready');
    assert.equal(hCooling.status, 200);
    assert.equal(hCooling.json.database.ok, true);
    assert.equal(hCooling.json.inferenceReady, false);
  } finally {
    await configured.close();
    await upstream.close();
  }
});

test('Phase 11 E2E verification harness reports BLOCKED by default for registered checks, avoids creating users, revokes guest session, and succeeds with pre-provisioned login or explicit opt-in', async () => {
  // 1. CLI exits 0 and prints BLOCKED when SYPHER_CLOUD_URL is unset
  const { stdout } = await execFileAsync('node', [VERIFY_SCRIPT_PATH], {
    env: { ...process.env, SYPHER_CLOUD_URL: '' },
  });
  assert.match(stdout, /BLOCKED: SYPHER_CLOUD_URL is not set/);

  // 2. Rejects remote cleartext http:// URL
  await assert.rejects(
    () => verifyDeployedGateway({ baseUrl: 'http://cloud.sypherlabs.example', allowHttpLocal: false }),
    /must use https:\/\//,
  );

  // 3. Unconfigured gateway reports BLOCKED_NO_PROVIDERS and keeps database vs inference distinct
  const emptySrv = await startTestCloudServer();
  try {
    const emptyResult = await verifyDeployedGateway({
      baseUrl: emptySrv.baseUrl,
      allowHttpLocal: true,
      log: () => {},
    });
    assert.equal(emptyResult.status, 'BLOCKED_NO_PROVIDERS');
    assert.equal(emptyResult.readiness.databaseOk, true);
    assert.equal(emptyResult.readiness.inferenceReady, false);
    assert.equal(emptyResult.readiness.realUpstreamVerified, false);
  } finally {
    await emptySrv.close();
  }

  // 4. Configured local gateway: default mode avoids creating permanent accounts, revokes guest session, and distinguishes PARTIAL_PASS
  const upstream = await startSwitchableMockUpstream();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-phase11-verify',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    authIpRpm: 100,
    guestRpm: 50,
    userRpm: 50,
  });
  try {
    const defaultLogs = [];
    const defaultResult = await verifyDeployedGateway({
      baseUrl: srv.baseUrl,
      allowHttpLocal: true,
      log: (m) => defaultLogs.push(m),
    });
    assert.equal(defaultResult.status, 'PARTIAL_PASS');
    assert.equal(defaultResult.cleanup.ok, true);
    assert.equal(defaultResult.cleanup.guestRevoked, true);
    assert.equal(defaultResult.cleanup.guestRevocationVerified, true);
    assert.equal(defaultResult.readiness.databaseOk, true);
    assert.equal(defaultResult.readiness.inferenceReady, true);
    assert.equal(defaultResult.readiness.realUpstreamVerified, true);
    assert.deepEqual(
      defaultResult.results.map((r) => [r.id, r.status]),
      [
        ['A_HEALTH_READINESS', 'PASS'],
        ['B_MODEL_DISCOVERY', 'PASS'],
        ['C_GUEST_STREAM_AND_GUARDS', 'PASS'],
        ['D_E_F_REGISTERED_PERSISTED_STREAM', 'BLOCKED'],
        ['G_ISOLATION_AND_REVOCATION', 'BLOCKED'],
        ['CLEANUP_AND_GUEST_REVOCATION', 'PASS'],
      ],
    );
    const userCountDefault = srv.app.store.db.prepare('SELECT COUNT(*) AS cnt FROM users').get().cnt;
    assert.equal(userCountDefault, 0, 'Default run must not create any permanent user rows');
    assertNoSecretsInRun(defaultLogs, defaultResult, []);

    // 5. Pre-provisioned operator test accounts authenticate via /v1/auth/login without creating extra accounts or leaving conversations
    const passA = 'PreProvPassA!9876';
    const passB = 'PreProvPassB!5432';
    const regA = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'operator_probe_a', password: passA },
    });
    const regB = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'operator_probe_b', password: passB },
    });
    assert.equal(regA.status, 201);
    assert.equal(regB.status, 201);

    const loginLogs = [];
    const loginResult = await verifyDeployedGateway({
      baseUrl: srv.baseUrl,
      allowHttpLocal: true,
      userA: { username: 'operator_probe_a', password: passA },
      userB: { username: 'operator_probe_b', password: passB },
      log: (m) => loginLogs.push(m),
    });
    assert.equal(loginResult.status, 'PASS');
    assert.equal(loginResult.counts.blocked, 0);
    assert.equal(loginResult.counts.failed, 0);
    assert.equal(loginResult.cleanup.ok, true);
    assert.equal(loginResult.cleanup.conversationsDeleted, 1);
    assert.equal(loginResult.cleanup.guestRevoked, true);
    assert.equal(loginResult.cleanup.guestRevocationVerified, true);
    assert.deepEqual(
      loginResult.results.map((r) => [r.id, r.status]),
      [
        ['A_HEALTH_READINESS', 'PASS'],
        ['B_MODEL_DISCOVERY', 'PASS'],
        ['C_GUEST_STREAM_AND_GUARDS', 'PASS'],
        ['D_E_F_REGISTERED_PERSISTED_STREAM', 'PASS'],
        ['G_ISOLATION_AND_REVOCATION', 'PASS'],
        ['CLEANUP_AND_GUEST_REVOCATION', 'PASS'],
      ],
    );
    const usersAfterPreProv = srv.app.store.db.prepare('SELECT COUNT(*) AS cnt FROM users').get().cnt;
    const convsAfterPreProv = srv.app.store.db.prepare('SELECT COUNT(*) AS cnt FROM conversations').get().cnt;
    assert.equal(usersAfterPreProv, 2, 'Pre-provisioned login flow must not create extra users');
    assert.equal(convsAfterPreProv, 0, 'Probe conversation must be deleted after verification');
    assertNoSecretsInRun(loginLogs, loginResult, [passA, passB, regA.json.accessToken, regB.json.accessToken]);

    // 6. Explicit allowEphemeralRegister=true opt-in runs A-G when pre-provisioned credentials are omitted
    const optInResult = await verifyDeployedGateway({
      baseUrl: srv.baseUrl,
      allowHttpLocal: true,
      allowEphemeralRegister: true,
      log: () => {},
    });
    assert.equal(optInResult.status, 'PASS');
    assert.equal(optInResult.cleanup.conversationsDeleted, 1);
    assert.equal(srv.app.store.db.prepare('SELECT COUNT(*) AS cnt FROM users').get().cnt, 4);
    assert.equal(srv.app.store.db.prepare('SELECT COUNT(*) AS cnt FROM conversations').get().cnt, 0);
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('Phase 11 E2E verification bounded execution handles timeouts, stalled/oversized/malformed/incomplete SSE, readiness mismatches, cleanup failures, and secret redaction', async () => {
  // A. Request timeout on /health fails cleanly without hanging
  const timeoutSrv = await startCustomMockGateway({ mode: 'health_timeout' });
  try {
    const res = await verifyDeployedGateway({
      baseUrl: timeoutSrv.baseUrl,
      allowHttpLocal: true,
      requestTimeoutMs: 80,
      log: () => {},
    });
    assert.equal(res.status, 'FAIL');
    assert.equal(res.results[0].id, 'A_HEALTH_READINESS');
    assert.equal(res.results[0].status, 'FAIL');
    assert.match(res.results[0].detail, /timed out/i);
  } finally {
    await timeoutSrv.close();
  }

  // B. Readiness mismatch (inferenceReady=true while /v1/models fails) fails Check B AND revokes guest session
  const mismatchSrv = await startCustomMockGateway({ mode: 'readiness_mismatch' });
  try {
    const res = await verifyDeployedGateway({
      baseUrl: mismatchSrv.baseUrl,
      allowHttpLocal: true,
      log: () => {},
    });
    assert.equal(res.status, 'FAIL');
    assert.equal(res.results.find((r) => r.id === 'B_MODEL_DISCOVERY')?.status, 'FAIL');
    assert.match(res.results.find((r) => r.id === 'B_MODEL_DISCOVERY')?.detail, /Readiness mismatch/i);
    assert.equal(res.readiness.realUpstreamVerified, false);
    assert.equal(mismatchSrv.state.guestLoggedOut, true);
    assert.equal(res.cleanup.guestRevocationVerified, true);
  } finally {
    await mismatchSrv.close();
  }

  // C. Consistent cooldown (inferenceReady=false + 0 available models) -> BLOCKED_NO_MODELS & revokes guest
  const cooldownSrv = await startCustomMockGateway({ mode: 'cooldown_ready_false' });
  try {
    const res = await verifyDeployedGateway({
      baseUrl: cooldownSrv.baseUrl,
      allowHttpLocal: true,
      log: () => {},
    });
    assert.equal(res.status, 'BLOCKED_NO_MODELS');
    assert.equal(res.readiness.databaseOk, true);
    assert.equal(res.readiness.inferenceReady, false);
    assert.equal(res.readiness.realUpstreamVerified, false);
    assert.equal(res.results.find((r) => r.id === 'B_MODEL_DISCOVERY')?.status, 'BLOCKED');
    assert.equal(cooldownSrv.state.guestLoggedOut, true);
  } finally {
    await cooldownSrv.close();
  }

  // D. Stalled SSE, total deadline, oversized SSE, malformed JSON, incomplete stream, truncated frame all fail safely + revoke guest
  for (const [mode, expectedRegex, extraOpts] of [
    ['sse_idle_stall', /stalled/i, { sseIdleTimeoutMs: 80, sseTotalTimeoutMs: 2_000 }],
    ['sse_total_deadline', /total deadline/i, { sseIdleTimeoutMs: 2_000, sseTotalTimeoutMs: 120 }],
    ['sse_oversized', /maximum size/i, { maxSseBytes: 256 }],
    ['sse_malformed_json', /Malformed JSON/i, {}],
    ['sse_incomplete_missing_done', /without a terminal 'done'/i, {}],
    ['sse_truncated_frame', /Incomplete SSE frame/i, {}],
  ]) {
    const mock = await startCustomMockGateway({ mode });
    try {
      const logs = [];
      const res = await verifyDeployedGateway({
        baseUrl: mock.baseUrl,
        allowHttpLocal: true,
        ...extraOpts,
        log: (m) => logs.push(m),
      });
      assert.equal(res.status, 'FAIL', `Expected FAIL for mode=${mode}`);
      const checkC = res.results.find((r) => r.id === 'C_GUEST_STREAM_AND_GUARDS');
      assert.equal(checkC?.status, 'FAIL');
      assert.match(checkC?.detail ?? '', expectedRegex);
      assert.equal(mock.state.guestLoggedOut, true, `Guest session must be revoked after ${mode}`);
      assert.equal(res.cleanup.ok, true);
      assertNoSecretsInRun(logs, res, mock.issuedTokens);
    } finally {
      await mock.close();
    }
  }

  // E. Cleanup failure is never swallowed silently AND never leaks secrets/passwords in logs
  const leakPassA = 'LeakyPasswordA!777';
  const leakPassB = 'LeakyPasswordB!666';
  const cleanupFailMock = await startCustomMockGateway({
    mode: 'healthy',
    onDeleteConversation: () => ({
      status: 500,
      body: { error: { code: 'DELETE_FAILED', leaked: leakPassA } },
    }),
    onLogout: (auth) =>
      auth.includes('sigGuestSecretToken99')
        ? { status: 500, body: { error: { code: 'LOGOUT_FAILED', token: auth } } }
        : null,
  });
  try {
    const logs = [];
    const res = await verifyDeployedGateway({
      baseUrl: cleanupFailMock.baseUrl,
      allowHttpLocal: true,
      userA: { username: 'probe_a', password: leakPassA },
      userB: { username: 'probe_b', password: leakPassB },
      log: (m) => logs.push(m),
    });
    assert.equal(res.status, 'FAIL');
    assert.equal(res.cleanup.ok, false);
    assert.equal(res.cleanup.errors.length, 2);
    assert.equal(res.results.find((r) => r.id === 'CLEANUP_AND_GUEST_REVOCATION')?.status, 'FAIL');
    assertNoSecretsInRun(logs, res, [leakPassA, leakPassB, ...cleanupFailMock.issuedTokens]);
  } finally {
    await cleanupFailMock.close();
  }
});
