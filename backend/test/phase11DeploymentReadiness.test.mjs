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

    // Trigger discovery outage across all providers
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

    // Free models honestly report 503 UPSTREAM_UNAVAILABLE during total outage (not 403)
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

  // Unconfigured server: /health ok=true, inferenceReady=false
  const unconfigured = await startTestCloudServer({ nodeEnv: 'production' });
  try {
    const h = await apiJson(unconfigured.baseUrl, '/health');
    assert.equal(h.status, 200);
    assert.equal(h.json.database.ok, true);
    assert.equal(h.json.inferenceReady, false);
  } finally {
    await unconfigured.close();
  }

  // Configured server: inferenceReady=true while available, false when sole source is in cooldown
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

test('Phase 11 E2E verification harness reports BLOCKED when unconfigured, rejects cleartext remote URLs, and verifies live local gateway Checks A-G', async () => {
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

  // 3. Unconfigured gateway reports BLOCKED_NO_PROVIDERS
  const emptySrv = await startTestCloudServer();
  try {
    const emptyResult = await verifyDeployedGateway({
      baseUrl: emptySrv.baseUrl,
      allowHttpLocal: true,
      log: () => {},
    });
    assert.equal(emptyResult.status, 'BLOCKED_NO_PROVIDERS');
  } finally {
    await emptySrv.close();
  }

  // 4. Configured local FREE_ONLY gateway passes Checks A-G end-to-end
  const upstream = await startSwitchableMockUpstream();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-phase11-verify',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    authIpRpm: 100,
    guestRpm: 50,
    userRpm: 50,
  });
  try {
    const result = await verifyDeployedGateway({
      baseUrl: srv.baseUrl,
      allowHttpLocal: true,
      log: () => {},
    });
    assert.equal(result.status, 'PASS');
    assert.deepEqual(
      result.results.map((r) => [r.id, r.status]),
      [
        ['A_HEALTH_READINESS', 'PASS'],
        ['B_MODEL_DISCOVERY', 'PASS'],
        ['C_GUEST_STREAM_AND_GUARDS', 'PASS'],
        ['D_E_F_REGISTERED_PERSISTED_STREAM', 'PASS'],
        ['G_ISOLATION_AND_REVOCATION', 'PASS'],
      ],
    );
  } finally {
    await srv.close();
    await upstream.close();
  }
});
