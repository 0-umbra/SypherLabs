import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { loadConfig } from '../src/config.mjs';
import { collectKnownSecrets, sanitizeMessage } from '../src/security/sanitize.mjs';
import {
  assertDispatchEligible,
  BillingGuardError,
  evaluateSourceModelEligibility,
  validateOpenRouterFreeModel,
} from '../src/upstream/billingGuard.mjs';
import {
  parseDurationToMs,
  parseRetryAfterMs,
  SourceCooldownRegistry,
} from '../src/upstream/sourceCooldownRegistry.mjs';
import { apiJson, collectSseEvents, startMockUpstreamServer, startTestCloudServer } from './helpers.mjs';

test('SYPHER_BILLING_MODE defaults to FREE_ONLY and blocks OpenAI and Anthropic even when credentials exist', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    // billingMode deliberately omitted to verify FREE_ONLY default
    anthropicApiKey: 'sk-ant-blocked-in-free-only-123456',
    anthropicBaseUrl: upstream.baseUrl,
    openaiApiKey: 'sk-proj-blocked-in-free-only-123456',
    openaiBaseUrl: `${upstream.baseUrl}/v1/openai`,
    openrouterApiKey: 'sk-or-v1-test-openrouter-key-123456',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
  });

  try {
    assert.equal(srv.config.billingMode, 'FREE_ONLY');

    const health = await apiJson(srv.baseUrl, '/health');
    assert.equal(health.status, 200);
    assert.equal(health.json.billingMode, 'FREE_ONLY');
    assert.deepEqual(health.json.configuredProviders, ['openrouter']);
    assert.ok(!health.text.includes('sk-ant-blocked'));
    assert.ok(!health.text.includes('sk-proj-blocked'));

    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const token = guest.json.accessToken;

    const models = await apiJson(srv.baseUrl, '/v1/models', { token });
    assert.equal(models.status, 200);
    assert.equal(models.json.billingMode, 'FREE_ONLY');
    assert.deepEqual(models.json.configuredProviders, ['openrouter']);
    assert.ok(!models.json.models.some((m) => m.provider === 'openai' || m.provider === 'anthropic'));

    // Explicit attempts to dispatch to OpenAI or Anthropic fail closed with 403 BILLING_GUARD_BLOCKED
    for (const payload of [
      { modelId: 'gpt-4o-mini', messages: [{ role: 'user', content: 'hi' }] },
      { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'hi' }] },
      { modelId: 'openai/gpt-oss-120b:free', sourceId: 'openai', messages: [{ role: 'user', content: 'hi' }] },
    ]) {
      const blocked = await apiJson(srv.baseUrl, '/v1/chat/stream', {
        method: 'POST',
        token,
        body: payload,
      });
      assert.equal(blocked.status, 403);
      assert.equal(blocked.json.error.code, 'BILLING_GUARD_BLOCKED');
    }
    assert.equal(upstream.state.anthropicRequests.length, 0);
    assert.equal(upstream.state.openAiRequests.length, 0);

    // Server with ONLY OpenAI/Anthropic keys in FREE_ONLY blocks all shared-gateway inference
    const paidOnlyBlocked = await startTestCloudServer({
      anthropicApiKey: 'sk-ant-only-paid-123',
      anthropicBaseUrl: upstream.baseUrl,
      openaiApiKey: 'sk-openai-only-paid-123',
      openaiBaseUrl: `${upstream.baseUrl}/v1/openai`,
    });
    try {
      const g2 = await apiJson(paidOnlyBlocked.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
      const res = await apiJson(paidOnlyBlocked.baseUrl, '/v1/chat/stream', {
        method: 'POST',
        token: g2.json.accessToken,
        body: { modelId: 'claude-sonnet-4', messages: [{ role: 'user', content: 'hi' }] },
      });
      assert.equal(res.status, 403);
      assert.equal(res.json.error.code, 'BILLING_GUARD_BLOCKED');
    } finally {
      await paidOnlyBlocked.close();
    }
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('OpenRouter billingGuard allows only exact verified zero-price free variants and fails closed on paid, dynamic routers, unknown pricing, and add-ons', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-strict-test-999999',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
  });

  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const token = guest.json.accessToken;

    const models = await apiJson(srv.baseUrl, '/v1/models', { token });
    assert.equal(models.status, 200);
    assert.deepEqual(
      models.json.models.map((m) => m.id),
      [
        'openai/gpt-oss-120b:free',
        'meta-llama/llama-3.3-70b-instruct:free',
        'openrouter/free',
      ],
    );
    assert.ok(models.json.models.every((m) => m.billingTier === 'free' && m.billingConfidence === 'verified_zero_price'));

    // Every unsafe OpenRouter variant is blocked with 403 BILLING_GUARD_BLOCKED before any chat call
    for (const unsafeId of [
      'openai/gpt-4o',
      'openrouter/auto',
      'openai/gpt-oss-120b:free:online',
      'cohere/rerank-addon:free',
      'mystery/missing-pricing:free',
      'vision/image-gen-only:free',
    ]) {
      const res = await apiJson(srv.baseUrl, '/v1/chat/stream', {
        method: 'POST',
        token,
        body: { modelId: unsafeId, messages: [{ role: 'user', content: 'test' }] },
      });
      assert.equal(res.status, 403, `Expected 403 BILLING_GUARD_BLOCKED for ${unsafeId}`);
      assert.equal(res.json.error.code, 'BILLING_GUARD_BLOCKED');
    }
    assert.equal(upstream.state.openRouterRequests.length, 0);

    // Valid :free stream omits plugins and paid server-side fallback model arrays
    const okRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        plugins: [{ id: 'web' }], // ignored/never forwarded
        models: ['openai/gpt-4o'], // ignored/never forwarded
        messages: [{ role: 'user', content: 'hello free router' }],
      }),
    });
    assert.equal(okRes.status, 200);
    const events = await collectSseEvents(okRes);
    assert.ok(events.some((e) => e.event === 'done'));
    const dispatchedBody = upstream.state.openRouterRequests[0].body;
    assert.equal(dispatchedBody.model, 'openai/gpt-oss-120b:free');
    assert.equal(dispatchedBody.plugins, undefined);
    assert.equal(dispatchedBody.models, undefined);

    // Direct unit checks for pricing edge cases + forged candidate revalidation
    const cfg = srv.config;
    assert.equal(validateOpenRouterFreeModel({ id: 'x/y:free', pricing: { prompt: '0', completion: '0' } }, cfg.upstream.openrouter).eligible, true);
    assert.equal(
      validateOpenRouterFreeModel(
        {
          id: 'x/y:free',
          pricing: {
            prompt: '0.0',
            completion: 0,
            request: null,
            image: null,
            web_search: undefined,
            internal_reasoning: null,
            input_cache_read: null,
          },
        },
        cfg.upstream.openrouter,
      ).eligible,
      true,
    );
    assert.equal(validateOpenRouterFreeModel({ id: ':free', pricing: { prompt: '0', completion: '0' } }, cfg.upstream.openrouter).eligible, false);
    assert.equal(validateOpenRouterFreeModel({ id: 'openrouter/auto:free', pricing: { prompt: '0', completion: '0' } }, cfg.upstream.openrouter).eligible, false);
    assert.equal(validateOpenRouterFreeModel({ id: 'x/y:free', pricing: { prompt: '-1', completion: '0' } }, cfg.upstream.openrouter).eligible, false);
    assert.equal(validateOpenRouterFreeModel({ id: 'x/y:free', pricing: { prompt: '0', completion: '0', internal_reasoning: '0.001' } }, cfg.upstream.openrouter).eligible, false);
    assert.equal(validateOpenRouterFreeModel({ id: 'x/y:free', pricing: { prompt: '0' } }, cfg.upstream.openrouter).eligible, false);
    assert.throws(
      () => assertDispatchEligible({ id: 'x/y:free', upstreamModelId: 'x/y:free', sourceId: 'openrouter' }, cfg),
      BillingGuardError,
    );
    assert.throws(
      () =>
        assertDispatchEligible(
          {
            id: 'openai/gpt-oss-120b:free',
            upstreamModelId: 'openai/gpt-oss-120b:free',
            sourceId: 'openrouter',
            _rawDiscovery: { id: 'openai/gpt-oss-120b:free', pricing: { prompt: '0', completion: '0' } },
          },
          cfg,
          { fallbackModels: ['openai/gpt-4o'] },
        ),
      BillingGuardError,
    );
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('Groq, Gemini, and Cloudflare enforce operator assertions and allowlists while NIM/unknown sources remain rejected', async () => {
  const upstream = await startMockUpstreamServer();

  // 1. Credentials present WITHOUT operator confirmations or allowlists -> all disabled in FREE_ONLY
  const unconfirmed = await startTestCloudServer({
    groqApiKey: 'gsk_unconfirmed_key_123456',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    geminiApiKey: 'AIzaUnconfirmedKey123456',
    geminiBaseUrl: upstream.baseUrl,
    cloudflareAccountId: 'cf-acct-12345678',
    cloudflareApiToken: 'cf-token-unverified-123456',
    cloudflareBaseUrl: `${upstream.baseUrl}/cloudflare/client/v4`,
    cloudflareFreeModels: '@cf/meta/llama-3.1-8b-instruct',
    // freePlanConfirmed / billingDisabledConfirmed / overageProtected omitted (default false)
  });

  try {
    const g = await apiJson(unconfirmed.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const models = await apiJson(unconfirmed.baseUrl, '/v1/models', { token: g.json.accessToken });
    assert.equal(models.status, 200);
    assert.deepEqual(models.json.configuredProviders, []);
    assert.equal(models.json.models.length, 0);
    assert.ok(models.json.warnings.some((w) => w.includes('groq:')));
    assert.ok(models.json.warnings.some((w) => w.includes('gemini:')));
    assert.ok(models.json.warnings.some((w) => w.includes('cloudflare:')));
  } finally {
    await unconfirmed.close();
  }

  // 2. Partial Cloudflare (confirmed Free plan WITHOUT overage protection) STILL disabled!
  const cfNoOverage = loadConfig(
    { NODE_ENV: 'test', SQLITE_PATH: ':memory:' },
    {
      cloudflareAccountId: 'cf-acct-12345678',
      cloudflareApiToken: 'cf-token-no-overage-123456',
      cloudflareFreePlanConfirmed: true,
      cloudflareOverageProtected: false,
      cloudflareFreeModels: '@cf/meta/llama-3.1-8b-instruct',
    },
  );
  assert.equal(cfNoOverage.upstream.cloudflare, null);

  // 3. Full confirmations + explicit allowlists expose ONLY allowlisted free models & reject NVIDIA NIM
  const confirmed = await startTestCloudServer({
    groqApiKey: 'gsk_confirmed_key_123456',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    geminiApiKey: 'AIzaConfirmedKey123456',
    geminiBaseUrl: upstream.baseUrl,
    geminiBillingDisabledConfirmed: true,
    geminiFreeModels: 'gemini-2.5-flash',
    cloudflareAccountId: 'cf-acct-12345678',
    cloudflareApiToken: 'cf-token-verified-123456',
    cloudflareBaseUrl: `${upstream.baseUrl}/cloudflare/client/v4`,
    cloudflareFreePlanConfirmed: true,
    cloudflareOverageProtected: true,
    cloudflareFreeModels: '@cf/meta/llama-3.1-8b-instruct,@cf/paid/restricted-model',
  });

  try {
    upstream.state.includeGeminiPro = true;
    const g = await apiJson(confirmed.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const models = await apiJson(confirmed.baseUrl, '/v1/models', { token: g.json.accessToken });
    assert.equal(models.status, 200);
    assert.deepEqual(
      models.json.models.map((m) => `${m.sourceId}:${m.id}`),
      [
        'groq:openai/gpt-oss-120b',
        'gemini:gemini-2.5-flash',
        'cloudflare:@cf/meta/llama-3.1-8b-instruct',
      ],
    );
    for (const m of models.json.models) {
      assert.equal(m.billingTier, 'free');
      assert.equal(m.billingConfidence, 'operator_asserted_free');
      assert.match(m.billingAssertionNote, /Operator asserted/i);
    }

    // Non-allowlisted Groq/Gemini & paid_only Cloudflare models are rejected
    const blockedGroq = await apiJson(confirmed.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: g.json.accessToken,
      body: { modelId: 'llama-3.3-70b-versatile', messages: [{ role: 'user', content: 'hi' }] },
    });
    assert.equal(blockedGroq.status, 403);
    assert.equal(blockedGroq.json.error.code, 'BILLING_GUARD_BLOCKED');

    const blockedCf = await apiJson(confirmed.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: g.json.accessToken,
      body: { modelId: '@cf/paid/restricted-model', messages: [{ role: 'user', content: 'hi' }] },
    });
    assert.equal(blockedCf.status, 403);
    assert.equal(blockedCf.json.error.code, 'BILLING_GUARD_BLOCKED');

    // NVIDIA NIM / unknown providers never eligible in FREE_ONLY
    const nimCheck = evaluateSourceModelEligibility({
      sourceId: 'nvidia',
      upstreamModelId: 'meta/llama-3.3-70b-instruct',
      config: confirmed.config,
    });
    assert.equal(nimCheck.eligible, false);
    assert.equal(nimCheck.reason, 'UNKNOWN_OR_UNVERIFIED_SOURCE');
  } finally {
    await confirmed.close();
    await upstream.close();
  }
});

test('pre-output failover switches to verified free fallback with single quota reservation, preserves metadata, and never switches mid-stream', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-failover-test-123',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk_failover_test_123',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    openaiApiKey: 'sk-proj-sneaky-paid-key-123',
    openaiBaseUrl: `${upstream.baseUrl}/v1/openai`,
    // Even if a fallback group lists openai, FREE_ONLY billingGuard MUST strip/forbid it
    fallbackGroups: 'openrouter::openai/gpt-oss-120b:free|openai::gpt-4o-mini|groq::openai/gpt-oss-120b',
    guestRpm: 100,
    userRpm: 100,
    guestDailyRequests: 20,
    guestDailyTokens: 5000,
  });

  try {
    const user = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'failover_user', password: 'StrongPassword!123' },
    });
    const token = user.json.accessToken;
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token,
      body: { title: 'Failover Chat', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    const convId = conv.json.conversation.id;

    // 1. Pre-delta SSE 429 on OpenRouter (shared pool) fails over to Groq with ONE reservation & ONE settlement
    upstream.state.nextOpenRouterBehavior = {
      sseErrorBeforeDelta: {
        code: 429,
        message: 'Upstream pool saturated',
        limitSource: 'upstream_provider_shared_pool',
      },
    };
    const res1 = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        conversationId: convId,
        userMessageId: 'fo-u-1',
        assistantMessageId: 'fo-a-1',
        messages: [{ role: 'user', content: 'Fail over safely' }],
      }),
    });
    assert.equal(res1.status, 200);
    const ev1 = await collectSseEvents(res1);
    const start1 = ev1.find((e) => e.event === 'start');
    const done1 = ev1.find((e) => e.event === 'done');
    assert.equal(ev1.filter((e) => e.event === 'start').length, 1);
    assert.equal(start1.data.sourceId, 'groq');
    assert.equal(start1.data.modelId, 'openai/gpt-oss-120b');
    assert.equal(start1.data.fallbackUsed, true);
    assert.equal(start1.data.billingTier, 'free');
    assert.equal(done1.data.sourceId, 'groq');
    assert.equal(done1.data.quota.requestsUsedToday, 1); // single reservation!
    assert.equal(upstream.state.openAiRequests.length, 0); // openai NEVER called!

    const resRows = srv.app.store.db.prepare('SELECT * FROM quota_reservations').all();
    assert.equal(resRows.length, 1);
    assert.equal(resRows[0].status, 'FINALIZED');
    assert.equal(resRows[0].source_id, 'groq');
    assert.equal(resRows[0].resolved_model_id, 'openai/gpt-oss-120b');
    assert.equal(resRows[0].billing_tier, 'FREE');
    assert.equal(resRows[0].billing_mode, 'FREE_ONLY');

    // Attached message persisted actual winning source & FREE billing tier
    const saved = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, { token });
    assert.equal(saved.json.messages[1].sourceId, 'groq');
    assert.equal(saved.json.messages[1].billingTier, 'FREE');
    assert.equal(saved.json.messages[1].modelId, 'openai/gpt-oss-120b');

    // Because OpenRouter limit_source was model-scoped (upstream_provider_shared_pool),
    // ANOTHER OpenRouter :free model MUST still be available!
    const modelsAfterPoolLimit = await apiJson(srv.baseUrl, '/v1/models', { token });
    const ossOr = modelsAfterPoolLimit.json.models.find((m) => m.id === 'openai/gpt-oss-120b:free');
    const llamaOr = modelsAfterPoolLimit.json.models.find((m) => m.id === 'meta-llama/llama-3.3-70b-instruct:free');
    assert.equal(ossOr.availabilityState, 'cooldown');
    assert.equal(llamaOr.availabilityState, 'available');

    // 2. Post-delta error NEVER switches models mid-stream!
    const groqHitsBefore = upstream.state.groqRequests.length;
    upstream.state.nextOpenRouterBehavior = {
      sseErrorAfterDelta: { code: 503, message: 'Mid-stream drop' },
    };
    const resMid = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'meta-llama/llama-3.3-70b-instruct:free',
        messages: [{ role: 'user', content: 'Do not switch mid-stream' }],
      }),
    });
    const evMid = await collectSseEvents(resMid);
    assert.equal(evMid.filter((e) => e.event === 'start').length, 1);
    assert.equal(evMid.find((e) => e.event === 'start').data.sourceId, 'openrouter');
    assert.equal(evMid.find((e) => e.event === 'delta').data.text, 'OpenRouter partial ');
    assert.equal(evMid.find((e) => e.event === 'error').data.sourceId, 'openrouter');
    assert.equal(upstream.state.groqRequests.length, groqHitsBefore); // NEVER switched post-delta!

    // 3. allowFallback=false prevents failover on 429
    await srv.app.store.clearSourceCooldown({ scopeKey: 'model:openrouter::openai/gpt-oss-120b:free' });
    await srv.app.cooldownRegistry.loadFromStore();
    upstream.state.nextOpenRouterBehavior = { status: 429, headers: { 'Retry-After': '20' } };
    const noFallbackRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        allowFallback: false,
        messages: [{ role: 'user', content: 'No fallback please' }],
      }),
    });
    const noFallbackEvents = await collectSseEvents(noFallbackRes);
    const errEv = noFallbackEvents.find((e) => e.event === 'error');
    assert.equal(errEv.data.code, 'UPSTREAM_RATE_LIMITED');
    assert.equal(errEv.data.retryAfterSeconds, 20);
    assert.equal(upstream.state.groqRequests.length, groqHitsBefore);

    // 4. Upstream first-byte timeout triggers pre-output failover cleanly
    await srv.app.store.clearSourceCooldown({ scopeKey: 'source:openrouter' });
    await srv.app.cooldownRegistry.loadFromStore();
    const srvTimeout = await startTestCloudServer({
      openrouterApiKey: 'sk-or-v1-timeout-test-123',
      openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
      groqApiKey: 'gsk_timeout_test_123',
      groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
      groqFreePlanConfirmed: true,
      groqFreeModels: 'openai/gpt-oss-120b',
      upstreamFirstByteTimeoutMs: 70,
      guestRpm: 100,
    });
    try {
      const gt = await apiJson(srvTimeout.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
      upstream.state.nextOpenRouterBehavior = { firstByteDelayMs: 220 };
      const toRes = await fetch(`${srvTimeout.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${gt.json.accessToken}` },
        body: JSON.stringify({
          modelId: 'openai/gpt-oss-120b:free',
          messages: [{ role: 'user', content: 'timeout failover' }],
        }),
      });
      assert.equal(toRes.status, 200);
      const toEvents = await collectSseEvents(toRes);
      assert.equal(toEvents.find((e) => e.event === 'done').data.sourceId, 'groq');
      assert.equal(toEvents.find((e) => e.event === 'done').data.fallbackUsed, true);
      assert.equal(toEvents.find((e) => e.event === 'done').data.quota.requestsUsedToday, 1);
    } finally {
      await srvTimeout.close();
    }
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('source cooldowns, HTTP 402 billing blocks, and daily exhaustion persist across restarts without extra quota charges', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-cooldown-restart-'));
  const sqlitePath = path.join(dir, 'cooldowns.sqlite');
  const secret = 'cooldown-restart-test-secret-minimum-32-chars-001';
  const upstream = await startMockUpstreamServer();

  try {
    // Verify duration and Retry-After parsers
    assert.equal(parseDurationToMs('2m59.56s'), 179_560);
    assert.equal(parseDurationToMs('1h30s'), 3_630_000);
    assert.equal(parseRetryAfterMs('42', 1000), 42_000);

    let srv = await startTestCloudServer({
      sqlitePath,
      accessTokenSecret: secret,
      openrouterApiKey: 'sk-or-v1-persist-test-123',
      openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
      groqApiKey: 'gsk_persist_test_123',
      groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
      groqFreePlanConfirmed: true,
      groqFreeModels: 'openai/gpt-oss-120b,openai/gpt-oss-20b',
      guestRpm: 100,
    });

    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const guestToken = guest.json.accessToken;

    // 1. HTTP 402 on OpenRouter permanently marks billing_blocked & fails over to Groq
    upstream.state.nextOpenRouterBehavior = { status: 402 };
    const res402 = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guestToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'trigger 402 failover' }],
      }),
    });
    const ev402 = await collectSseEvents(res402);
    assert.equal(ev402.find((e) => e.event === 'done').data.sourceId, 'groq');

    // 2. Groq returns 200 with x-ratelimit-remaining-requests: 0 -> proactively persists DAILY_EXHAUSTED
    upstream.state.nextGroqBehavior = {
      headers: {
        'x-ratelimit-remaining-requests': '0',
        'x-ratelimit-reset-requests': '10m',
      },
    };
    const resGroqExhaust = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guestToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-20b',
        messages: [{ role: 'user', content: 'exhaust groq rpd' }],
      }),
    });
    assert.equal(resGroqExhaust.status, 200);
    await collectSseEvents(resGroqExhaust);

    const openRouterCallsBeforeRestart = upstream.state.openRouterRequests.length;
    const groqCallsBeforeRestart = upstream.state.groqRequests.length;
    await srv.close();

    // 3. Restart server against the SAME SQLite file
    srv = await startTestCloudServer({
      sqlitePath,
      accessTokenSecret: secret,
      openrouterApiKey: 'sk-or-v1-persist-test-123',
      openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
      groqApiKey: 'gsk_persist_test_123',
      groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
      groqFreePlanConfirmed: true,
      groqFreeModels: 'openai/gpt-oss-120b,openai/gpt-oss-20b',
      guestRpm: 100,
    });
    try {
      const modelsAfterRestart = await apiJson(srv.baseUrl, '/v1/models', { token: guestToken });
      const orSrc = modelsAfterRestart.json.sources.find((s) => s.sourceId === 'openrouter');
      const groqSrc = modelsAfterRestart.json.sources.find((s) => s.sourceId === 'groq');
      assert.equal(orSrc.availabilityState, 'billing_blocked');
      assert.equal(groqSrc.availabilityState, 'daily_exhausted');

      // Upfront rejection returns 429 + Retry-After WITHOUT calling upstream or consuming quota!
      const quotaBefore = (await apiJson(srv.baseUrl, '/v1/models', { token: guestToken })).json.quota.requestsUsedToday;
      const blockedChat = await apiJson(srv.baseUrl, '/v1/chat/stream', {
        method: 'POST',
        token: guestToken,
        body: {
          modelId: 'openai/gpt-oss-20b',
          messages: [{ role: 'user', content: 'should fail upfront' }],
        },
      });
      assert.equal(blockedChat.status, 429);
      assert.equal(blockedChat.json.error.code, 'ALL_FREE_SOURCES_COOLDOWN');
      assert.ok(Number.parseInt(blockedChat.headers.get('retry-after'), 10) >= 1);

      const quotaAfter = (await apiJson(srv.baseUrl, '/v1/models', { token: guestToken })).json.quota.requestsUsedToday;
      assert.equal(quotaAfter, quotaBefore);
      assert.equal(upstream.state.openRouterRequests.length, openRouterCallsBeforeRestart);
      assert.equal(upstream.state.groqRequests.length, groqCallsBeforeRestart);

      // Verify OpenRouter /key daily exhaustion probe marks openrouter daily_exhausted cleanly
      await srv.app.store.clearSourceCooldown({ scopeKey: 'source:openrouter' });
      await srv.app.cooldownRegistry.loadFromStore();
      upstream.state.openRouterDailyRemaining = 0;
      const probedCatalog = await apiJson(srv.baseUrl, '/v1/models?refresh=true', { token: guestToken });
      const orAfterProbe = probedCatalog.json.sources.find((s) => s.sourceId === 'openrouter');
      assert.equal(orAfterProbe.availabilityState, 'daily_exhausted');
      assert.equal(orAfterProbe.dailyRemainingHint, 0);
    } finally {
      await srv.close();
    }
  } finally {
    await upstream.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('secret redaction scrubs OpenRouter, Groq, Gemini, Cloudflare, and blocked paid provider keys from errors and diagnostics', async () => {
  const cfg = loadConfig(
    { NODE_ENV: 'test', SQLITE_PATH: ':memory:' },
    {
      accessTokenSecret: 'secret-signing-key-minimum-32-chars-999999',
      anthropicApiKey: 'sk-ant-api03-secret-abc',
      openaiApiKey: 'sk-proj-secret-def',
      openrouterApiKey: 'sk-or-v1-secret-ghi',
      groqApiKey: 'gsk_secret_jklmnop',
      geminiApiKey: 'AIzaSySecretGemini123456',
      geminiBillingDisabledConfirmed: true,
      geminiFreeModels: 'gemini-2.5-flash',
      groqFreePlanConfirmed: true,
      groqFreeModels: 'openai/gpt-oss-120b',
      cloudflareAccountId: 'cf-acct-12345678',
      cloudflareApiToken: 'cf_custom_token_value_123',
      cloudflareFreePlanConfirmed: true,
      cloudflareOverageProtected: true,
      cloudflareFreeModels: '@cf/meta/llama-3.1-8b-instruct',
    },
  );
  const secrets = collectKnownSecrets(cfg);
  assert.ok(secrets.includes('sk-ant-api03-secret-abc'));
  assert.ok(secrets.includes('sk-proj-secret-def'));
  assert.ok(secrets.includes('sk-or-v1-secret-ghi'));
  assert.ok(secrets.includes('gsk_secret_jklmnop'));
  assert.ok(secrets.includes('AIzaSySecretGemini123456'));
  assert.ok(secrets.includes('cf_custom_token_value_123'));

  const leaked =
    'Bad auth Bearer sk-or-v1-unlisted-99999 gsk_unlisted_99999 AIzaSyUnlistedKey99999 nvapi-unlisted9999 cf_custom_token_value_123';
  const cleaned = sanitizeMessage(leaked, secrets);
  assert.ok(!cleaned.includes('sk-or-v1'));
  assert.ok(!cleaned.includes('gsk_'));
  assert.ok(!cleaned.includes('AIzaSy'));
  assert.ok(!cleaned.includes('nvapi-'));
  assert.ok(!cleaned.includes('cf_custom_token_value_123'));
});

test('multi-instance cooldown sync and concurrent monotonic state prevent downgrades and stale-success wipeout', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-multi-inst-'));
  const sqlitePath = path.join(dir, 'shared.sqlite');
  const secret = 'multi-instance-cooldown-test-secret-minimum-32-chars';
  const upstream = await startMockUpstreamServer();

  const opts = {
    sqlitePath,
    accessTokenSecret: secret,
    openrouterApiKey: 'sk-or-v1-multi-123456',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk_multi_123456',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    guestRpm: 100,
    guestNetworkRpm: 100,
  };

  let srvA;
  let srvB;
  try {
    srvA = await startTestCloudServer(opts);
    srvB = await startTestCloudServer(opts);

    // Warm catalog on srvB BEFORE OpenRouter fails on srvA
    const guestB = await apiJson(srvB.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const initialModelsB = await apiJson(srvB.baseUrl, '/v1/models', { token: guestB.json.accessToken });
    assert.equal(
      initialModelsB.json.sources.find((s) => s.sourceId === 'openrouter').availabilityState,
      'available',
    );

    // Instance A hits HTTP 402 (BILLING_BLOCKED) on OpenRouter -> fails over to Groq
    const guestA = await apiJson(srvA.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    upstream.state.nextOpenRouterBehavior = { status: 402 };
    const chatA = await fetch(`${srvA.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guestA.json.accessToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'instance A 402' }],
      }),
    });
    assert.equal(chatA.status, 200);
    const evA = await collectSseEvents(chatA);
    assert.equal(evA.find((e) => e.event === 'done').data.sourceId, 'groq');

    // WITHOUT restarting srvB, srvB /health, /v1/models, and /v1/chat/stream must observe BILLING_BLOCKED
    const orCallsBeforeB = upstream.state.openRouterRequests.length;
    const healthB = await apiJson(srvB.baseUrl, '/health');
    assert.equal(
      healthB.json.sources.find((s) => s.sourceId === 'openrouter').availabilityState,
      'billing_blocked',
    );

    const modelsB = await apiJson(srvB.baseUrl, '/v1/models', { token: guestB.json.accessToken });
    assert.equal(
      modelsB.json.sources.find((s) => s.sourceId === 'openrouter').availabilityState,
      'billing_blocked',
    );

    const chatB = await fetch(`${srvB.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guestB.json.accessToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'instance B skips openrouter' }],
      }),
    });
    assert.equal(chatB.status, 200);
    const evB = await collectSseEvents(chatB);
    assert.equal(evB.find((e) => e.event === 'done').data.sourceId, 'groq');
    assert.equal(upstream.state.openRouterRequests.length, orCallsBeforeB);

    // Concurrent store updates: 429 COOLDOWN must NEVER downgrade BILLING_BLOCKED
    const now = Date.now();
    await srvA.app.store.upsertSourceCooldown({
      scopeKey: 'source:openrouter',
      sourceId: 'openrouter',
      availabilityState: 'COOLDOWN',
      cooldownUntilEpochMs: now + 30_000,
      cooldownReason: 'UPSTREAM_429_RATE_LIMITED',
      billingBlocked: false,
      lastHttpStatus: 429,
      updatedAt: now + 5,
    });
    const afterConcurrent429 = (await srvA.app.store.getAllSourceCooldowns({ now })).find(
      (r) => r.scopeKey === 'source:openrouter',
    );
    assert.equal(afterConcurrent429.availabilityState, 'BILLING_BLOCKED');
    assert.equal(afterConcurrent429.billingBlocked, true);
    assert.equal(afterConcurrent429.cooldownReason, 'UPSTREAM_402_PAYMENT_REQUIRED');

    // Longer COOLDOWN must NOT be shortened by a concurrent shorter COOLDOWN
    await srvA.app.store.upsertSourceCooldown({
      scopeKey: 'source:groq',
      sourceId: 'groq',
      availabilityState: 'COOLDOWN',
      cooldownUntilEpochMs: now + 180_000,
      cooldownReason: 'LONG_COOLDOWN',
      billingBlocked: false,
      lastHttpStatus: 429,
      updatedAt: now,
    });
    await srvA.app.store.upsertSourceCooldown({
      scopeKey: 'source:groq',
      sourceId: 'groq',
      availabilityState: 'COOLDOWN',
      cooldownUntilEpochMs: now + 15_000,
      cooldownReason: 'SHORT_COOLDOWN',
      billingBlocked: false,
      lastHttpStatus: 503,
      updatedAt: now + 10,
    });
    const groqRow = (await srvA.app.store.getAllSourceCooldowns({ now })).find(
      (r) => r.scopeKey === 'source:groq',
    );
    assert.equal(groqRow.cooldownUntilEpochMs, now + 180_000);
    assert.equal(groqRow.cooldownReason, 'LONG_COOLDOWN');

    // Stale in-flight recordSuccess (even in the SAME ms!) must NOT wipe a concurrent model COOLDOWN
    let clock = 5_000_000;
    const reg = new SourceCooldownRegistry({
      store: srvA.app.store,
      config: srvA.config,
      nowFn: () => clock,
    });
    const startedAt = clock;
    const startEpoch = reg.getScopeEpoch('openrouter', 'x/y:free');
    await reg.recordUpstreamFailure({
      sourceId: 'openrouter',
      upstreamModelId: 'x/y:free',
      status: 429,
      code: 'UPSTREAM_RATE_LIMITED',
      limitSource: 'upstream_provider_shared_pool',
    });
    assert.equal(reg.isAvailable({ sourceId: 'openrouter', upstreamModelId: 'x/y:free' }), false);

    // Req 1 finishes in the SAME ms with its earlier epoch -> must preserve the concurrent COOLDOWN!
    await reg.recordSuccess({
      sourceId: 'openrouter',
      upstreamModelId: 'x/y:free',
      startedAt,
      expectedScopeEpoch: startEpoch,
    });
    assert.equal(reg.isAvailable({ sourceId: 'openrouter', upstreamModelId: 'x/y:free' }), false);

    // Positive OpenRouter /key probe must NOT clear source COOLDOWN (only DAILY_EXHAUSTED)
    await reg._persistState({
      scopeKey: 'source:openrouter_probe_test',
      sourceId: 'openrouter',
      availabilityState: 'COOLDOWN',
      cooldownUntilEpochMs: clock + 60_000,
      cooldownReason: 'UPSTREAM_429_RATE_LIMITED',
      billingBlocked: false,
      lastHttpStatus: 429,
    });
    const savedCooldown = await srvA.app.store.upsertSourceCooldown({
      scopeKey: 'source:openrouter',
      sourceId: 'openrouter',
      availabilityState: 'AVAILABLE',
      updatedAt: clock + 20,
      expectedPrevState: 'DAILY_EXHAUSTED',
    });
    assert.equal(savedCooldown.availabilityState, 'BILLING_BLOCKED');
  } finally {
    await srvA?.close();
    await srvB?.close();
    await upstream.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('v0.5.0 Android message sync preserves server sourceId and billingTier attribution', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-sync-test-123',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk_sync_test_123',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    guestRpm: 100,
  });

  try {
    const user = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'android_sync_user', password: 'StrongPassword!123' },
    });
    const token = user.json.accessToken;
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token,
      body: { title: 'Android Sync Test', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    const convId = conv.json.conversation.id;

    // Stream failover resolves to groq / FREE
    upstream.state.nextOpenRouterBehavior = { status: 429 };
    const streamRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        conversationId: convId,
        userMessageId: 'sync-u-1',
        assistantMessageId: 'sync-a-1',
        messages: [{ role: 'user', content: 'sync attribution check' }],
      }),
    });
    assert.equal(streamRes.status, 200);
    await collectSseEvents(streamRes);

    // Simulate v0.5.0 Android SypherWorkspaceCoordinator.finalizeStreamMessage calling POST /messages without sourceId/billingTier
    const syncRes = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, {
      method: 'POST',
      token,
      body: {
        activeModelId: 'openai/gpt-oss-120b',
        messages: [
          {
            id: 'sync-u-1',
            role: 'user',
            content: 'sync attribution check',
            status: 'COMPLETED',
            statusLabel: 'You',
            timestampEpochMs: Date.now() - 100,
          },
          {
            id: 'sync-a-1',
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
    assert.equal(syncRes.status, 200);
    const assistantMsg = syncRes.json.messages.find((m) => m.id === 'sync-a-1');
    assert.equal(assistantMsg.sourceId, 'groq');
    assert.equal(assistantMsg.billingTier, 'FREE');
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('mid-stream stream timeout and pre-delta TCP socket drop classify into cooldowns, failover, and zero-token settlement', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-stream-drop-123',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk_stream_drop_123',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    upstreamFirstByteTimeoutMs: 500,
    upstreamStreamTimeoutMs: 80,
    guestRpm: 100,
    guestDailyTokens: 5000,
  });

  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const token = guest.json.accessToken;

    // 1. Pre-delta stall AFTER headers/keepalive triggers UPSTREAM_STREAM_TIMEOUT -> OpenRouter cooldown + failover to Groq
    upstream.state.nextOpenRouterBehavior = { stallMidStreamAfterHeadMs: 250 };
    const timeoutRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'stream stall timeout' }],
      }),
    });
    assert.equal(timeoutRes.status, 200);
    const timeoutEvents = await collectSseEvents(timeoutRes);
    const timeoutDone = timeoutEvents.find((e) => e.event === 'done');
    assert.equal(timeoutDone.data.sourceId, 'groq');
    assert.equal(timeoutDone.data.fallbackUsed, true);
    assert.equal(
      srv.app.cooldownRegistry.getCandidateStatus({
        sourceId: 'openrouter',
        upstreamModelId: 'openai/gpt-oss-120b:free',
      }).cooldownReason,
      'UPSTREAM_STREAM_TIMEOUT',
    );

    // 2. Pre-delta TCP socket drop classifies as UPSTREAM_NETWORK_ERROR, fails over cleanly, and charges 0 tokens on allowFallback=false
    await srv.app.store.clearSourceCooldown({ scopeKey: 'model:openrouter::openai/gpt-oss-120b:free' });
    await srv.app.cooldownRegistry.loadFromStore();

    const tokensBefore = (await apiJson(srv.baseUrl, '/v1/models', { token })).json.quota.tokensUsedToday;
    upstream.state.nextOpenRouterBehavior = { dropSocketBeforeDelta: true };
    const dropNoFallback = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        allowFallback: false,
        messages: [{ role: 'user', content: 'socket drop no fallback' }],
      }),
    });
    assert.equal(dropNoFallback.status, 200);
    const dropEvents = await collectSseEvents(dropNoFallback);
    const dropErr = dropEvents.find((e) => e.event === 'error');
    assert.equal(dropErr.data.code, 'UPSTREAM_NETWORK_ERROR');
    assert.equal(
      srv.app.cooldownRegistry.getCandidateStatus({
        sourceId: 'openrouter',
        upstreamModelId: 'openai/gpt-oss-120b:free',
      }).cooldownReason,
      'UPSTREAM_NETWORK_ERROR',
    );
    const tokensAfter = (await apiJson(srv.baseUrl, '/v1/models', { token })).json.quota.tokensUsedToday;
    assert.equal(tokensAfter, tokensBefore); // Pre-output network failure settled 0 tokens!
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('Phase 9: zero-delta upstream SSE completion triggers failover and fails closed with UPSTREAM_EMPTY_RESPONSE', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    sqlitePath: ':memory:',
    openrouterApiKey: 'sk-or-v1-empty-check-123',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk_empty_check_123',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    freeFallbackGroups: 'openrouter::openai/gpt-oss-120b:free|groq::openai/gpt-oss-120b',
    guestRpm: 100,
    guestDailyTokens: 5000,
  });

  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const token = guest.json.accessToken;

    // 1. OpenRouter completes [DONE] with zero deltas -> fails over automatically to Groq
    upstream.state.nextOpenRouterBehavior = { emptyStreamDone: true };
    const failoverRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'empty primary triggers fallback' }],
      }),
    });
    assert.equal(failoverRes.status, 200);
    const failoverEvents = await collectSseEvents(failoverRes);
    const failoverDone = failoverEvents.find((e) => e.event === 'done');
    assert.ok(failoverDone, 'Expected failover completion after empty primary stream');
    assert.equal(failoverDone.data.sourceId, 'groq');
    assert.equal(failoverDone.data.fallbackUsed, true);
    assert.equal(
      srv.app.cooldownRegistry.getCandidateStatus({
        sourceId: 'openrouter',
        upstreamModelId: 'openai/gpt-oss-120b:free',
      }).cooldownReason,
      'UPSTREAM_EMPTY_RESPONSE',
    );

    // 2. When allowFallback=false and OpenRouter returns zero deltas, server emits UPSTREAM_EMPTY_RESPONSE,
    //    charges 0 tokens, and never inserts a phantom empty COMPLETED assistant row.
    await srv.app.store.clearSourceCooldown({ scopeKey: 'model:openrouter::openai/gpt-oss-120b:free' });
    await srv.app.cooldownRegistry.loadFromStore();

    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'empty_guard_user', password: 'StrongPassword!99' },
    });
    const userTok = reg.json.accessToken;
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: userTok,
      body: { title: 'Empty Check' },
    });
    const convId = conv.json.conversation.id;

    const tokensBefore = (await apiJson(srv.baseUrl, '/v1/models', { token: userTok })).json.quota.tokensUsedToday;
    upstream.state.nextOpenRouterBehavior = { emptyStreamDone: true };
    const emptyNoFallbackRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${userTok}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        allowFallback: false,
        conversationId: convId,
        userMessageId: 'u-empty-1',
        assistantMessageId: 'a-empty-1',
        messages: [{ role: 'user', content: 'should error on empty stream' }],
      }),
    });
    assert.equal(emptyNoFallbackRes.status, 200);
    const emptyEvents = await collectSseEvents(emptyNoFallbackRes);
    const errEvent = emptyEvents.find((e) => e.event === 'error');
    assert.ok(errEvent, 'Expected error event on zero-delta completion');
    assert.equal(errEvent.data.code, 'UPSTREAM_EMPTY_RESPONSE');
    assert.equal(errEvent.data.retryable, true);
    assert.equal(emptyEvents.some((e) => e.event === 'done'), false);

    const tokensAfter = (await apiJson(srv.baseUrl, '/v1/models', { token: userTok })).json.quota.tokensUsedToday;
    assert.equal(tokensAfter, tokensBefore);

    const persistedMsgs = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, { token: userTok });
    assert.equal(persistedMsgs.json.messages.length, 0);
  } finally {
    await srv.close();
    await upstream.close();
  }
});
