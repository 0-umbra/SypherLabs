import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { apiJson, collectSseEvents, startMockUpstreamServer, startTestCloudServer } from './helpers.mjs';

async function startTaggedFreeUpstreamServer() {
  const state = {
    failDiscovery: false,
    failOpenRouterChatStatus: null,
    concurrentInFlight: 0,
    maxConcurrentObserved: 0,
    barrierPromise: null,
    barrierRelease: null,
    expectedBarrierCount: 0,
    barrierArrived: 0,
    openRouterChatCount: 0,
    groqChatCount: 0,
  };

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const bodyText = Buffer.concat(chunks).toString('utf8');
    let bodyJson = null;
    try {
      bodyJson = bodyText ? JSON.parse(bodyText) : null;
    } catch {
      bodyJson = null;
    }

    if (req.method === 'GET' && url.pathname === '/openrouter/api/v1/key') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          data: {
            limit: null,
            limit_remaining: null,
            free_model_daily_requests: { used: 1, limit: 50, remaining: 49 },
          },
        }),
      );
      return;
    }

    if (req.method === 'GET' && url.pathname === '/openrouter/api/v1/models') {
      if (state.failDiscovery) {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'OpenRouter discovery temporarily unavailable' } }));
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
            {
              id: 'openai/gpt-4o',
              name: 'GPT-4o (Paid)',
              context_length: 128000,
              pricing: { prompt: '0.0000025', completion: '0.00001' },
            },
          ],
        }),
      );
      return;
    }

    if (req.method === 'GET' && url.pathname === '/groq/openai/v1/models') {
      if (state.failDiscovery) {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'Groq discovery unavailable' } }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          data: [{ id: 'openai/gpt-oss-120b', owned_by: 'OpenAI', context_window: 131072, active: true }],
        }),
      );
      return;
    }

    if (
      req.method === 'POST' &&
      (url.pathname === '/openrouter/api/v1/chat/completions' ||
        url.pathname === '/groq/openai/v1/chat/completions')
    ) {
      const isOpenRouter = url.pathname.startsWith('/openrouter');
      if (isOpenRouter) state.openRouterChatCount += 1;
      else state.groqChatCount += 1;

      if (isOpenRouter && state.failOpenRouterChatStatus) {
        const status = state.failOpenRouterChatStatus;
        state.failOpenRouterChatStatus = null;
        res.writeHead(status, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: `OpenRouter upstream outage (${status})` } }));
        return;
      }

      const lastUser = [...(bodyJson?.messages ?? [])].reverse().find((m) => m.role === 'user')?.content ?? '';
      state.concurrentInFlight += 1;
      state.maxConcurrentObserved = Math.max(state.maxConcurrentObserved, state.concurrentInFlight);

      if (state.expectedBarrierCount > 0 && state.barrierPromise) {
        state.barrierArrived += 1;
        if (state.barrierArrived >= state.expectedBarrierCount && state.barrierRelease) {
          state.barrierRelease();
        }
        await state.barrierPromise;
      }

      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      res.write(
        `data: ${JSON.stringify({
          choices: [{ delta: { content: `ACK[${isOpenRouter ? 'openrouter' : 'groq'}]: ${lastUser}` }, finish_reason: null }],
        })}\n\n`,
      );
      res.write(
        `data: ${JSON.stringify({
          choices: [{ delta: {}, finish_reason: 'stop' }],
          usage: { prompt_tokens: 10, completion_tokens: 8, total_tokens: 18 },
        })}\n\n`,
      );
      res.write('data: [DONE]\n\n');
      res.end();
      state.concurrentInFlight -= 1;
      return;
    }

    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Not found' }));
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

test('Phase 10 Check 1: backend boots safely in production FREE_ONLY with zero provider keys and reports /health and /ready accurately', async () => {
  const srv = await startTestCloudServer({
    nodeEnv: 'production',
    // billingMode defaults to FREE_ONLY; no upstream credentials configured
  });

  try {
    assert.equal(srv.config.billingMode, 'FREE_ONLY');

    for (const endpoint of ['/health', '/ready']) {
      const res = await apiJson(srv.baseUrl, endpoint);
      assert.equal(res.status, 200);
      assert.equal(res.json.status, 'ok');
      assert.equal(res.json.billingMode, 'FREE_ONLY');
      assert.equal(res.json.database.ok, true);
      assert.deepEqual(res.json.configuredProviders, []);
      assert.equal(res.headers.get('strict-transport-security'), 'max-age=31536000; includeSubDomains');
    }

    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(guest.status, 201);

    const models = await apiJson(srv.baseUrl, '/v1/models', { token: guest.json.accessToken });
    assert.equal(models.status, 200);
    assert.equal(models.json.status, 'no_upstream_providers_configured');
    assert.deepEqual(models.json.models, []);

    const chat = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: guest.json.accessToken,
      body: { modelId: 'openrouter/free', messages: [{ role: 'user', content: 'Hello' }] },
    });
    assert.equal(chat.status, 503);
    assert.equal(chat.json.error.code, 'GATEWAY_NOT_CONFIGURED');

    // Simulated DB failure marks both /health and /ready as 503 degraded
    const origPing = srv.app.store.ping.bind(srv.app.store);
    srv.app.store.ping = async () => false;
    for (const endpoint of ['/health', '/ready']) {
      const degraded = await apiJson(srv.baseUrl, endpoint);
      assert.equal(degraded.status, 503);
      assert.equal(degraded.json.status, 'degraded');
      assert.equal(degraded.json.database.ok, false);
    }
    srv.app.store.ping = origPing;
  } finally {
    await srv.close();
  }
});

test('Phase 10 Checks 2-5: guest/registered isolation, concurrent multi-user streaming, per-user quotas, rate limits, and session expiry', async () => {
  const upstream = await startTaggedFreeUpstreamServer();
  const srv = await startTestCloudServer({
    openrouterApiKey: 'sk-or-v1-phase10-isolation-test',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk-phase10-isolation-test',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    guestDailyRequests: 1,
    guestRpm: 10,
    userDailyRequests: 2,
    userRpm: 10,
    authIpRpm: 100,
  });

  try {
    // Check 2: Guest message succeeds strictly on verified FREE_ONLY route & guest cannot access saved chats
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    assert.equal(guest.status, 201);
    const guestToken = guest.json.accessToken;

    const guestBlockedConv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: guestToken,
      body: { title: 'Forbidden for guest' },
    });
    assert.equal(guestBlockedConv.status, 403);
    assert.equal(guestBlockedConv.json.error.code, 'GUEST_NOT_ALLOWED');

    const guestPaidAttempt = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: guestToken,
      body: { modelId: 'openai/gpt-4o', messages: [{ role: 'user', content: 'Paid blocked' }] },
    });
    assert.equal(guestPaidAttempt.status, 403);
    assert.equal(guestPaidAttempt.json.error.code, 'BILLING_GUARD_BLOCKED');

    const guestStream = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guestToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'GUEST_MSG_1' }],
      }),
    });
    assert.equal(guestStream.status, 200);
    const guestEvents = await collectSseEvents(guestStream);
    assert.equal(
      guestEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join(''),
      'ACK[openrouter]: GUEST_MSG_1',
    );
    assert.equal(guestEvents.find((e) => e.event === 'done').data.billingTier, 'free');

    // Check 5 (Guest exhaustion): 2nd guest request exceeds guestDailyRequests=1 cleanly without impacting registered users
    const guestOverQuota = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: guestToken,
      body: {
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'GUEST_MSG_2_BLOCKED' }],
      },
    });
    assert.equal(guestOverQuota.status, 429);
    assert.equal(guestOverQuota.json.error.code, 'DAILY_REQUEST_QUOTA_EXCEEDED');

    // Check 3 & 4: Two independent registered users (Alice & Bob) stream concurrently into isolated saved conversations
    const alice = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'alice_p10', password: 'StrongAlicePassword!123' },
    });
    const bob = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'bob_p10', password: 'StrongBobPassword!123' },
    });
    assert.equal(alice.status, 201);
    assert.equal(bob.status, 201);

    const aliceConv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: alice.json.accessToken,
      body: { title: 'Alice Private Thread', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    const bobConv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: bob.json.accessToken,
      body: { title: 'Bob Private Thread', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    const aliceConvId = aliceConv.json.conversation.id;
    const bobConvId = bobConv.json.conversation.id;

    // Cross-user conversation attach attempt on chat stream fails with 404 BEFORE upstream call
    const crossAttach = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: bob.json.accessToken,
      body: {
        modelId: 'openai/gpt-oss-120b:free',
        conversationId: aliceConvId,
        messages: [{ role: 'user', content: 'Hijack attempt' }],
      },
    });
    assert.equal(crossAttach.status, 404);
    assert.equal(crossAttach.json.error.code, 'CONVERSATION_NOT_FOUND');

    // Synchronize Alice and Bob's concurrent upstream requests at the mock barrier
    upstream.state.expectedBarrierCount = 2;
    upstream.state.barrierArrived = 0;
    upstream.state.barrierPromise = new Promise((resolve) => {
      upstream.state.barrierRelease = resolve;
    });

    const [aliceRes, bobRes] = await Promise.all([
      fetch(`${srv.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${alice.json.accessToken}` },
        body: JSON.stringify({
          modelId: 'openai/gpt-oss-120b:free',
          conversationId: aliceConvId,
          userMessageId: 'alice-u1',
          assistantMessageId: 'alice-a1',
          messages: [{ role: 'user', content: 'ALICE_SECRET_PROMPT' }],
        }),
      }).then((r) => collectSseEvents(r)),
      fetch(`${srv.baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${bob.json.accessToken}` },
        body: JSON.stringify({
          modelId: 'openai/gpt-oss-120b:free',
          conversationId: bobConvId,
          userMessageId: 'bob-u1',
          assistantMessageId: 'bob-a1',
          messages: [{ role: 'user', content: 'BOB_SECRET_PROMPT' }],
        }),
      }).then((r) => collectSseEvents(r)),
    ]);

    assert.equal(upstream.state.maxConcurrentObserved, 2);
    const aliceText = aliceRes.filter((e) => e.event === 'delta').map((e) => e.data.text).join('');
    const bobText = bobRes.filter((e) => e.event === 'delta').map((e) => e.data.text).join('');
    assert.equal(aliceText, 'ACK[openrouter]: ALICE_SECRET_PROMPT');
    assert.equal(bobText, 'ACK[openrouter]: BOB_SECRET_PROMPT');

    // Verify strict DB isolation: Alice never sees Bob's data and Bob never sees Alice's data
    const aliceMsgs = await apiJson(srv.baseUrl, `/v1/conversations/${aliceConvId}/messages`, {
      token: alice.json.accessToken,
    });
    const bobMsgs = await apiJson(srv.baseUrl, `/v1/conversations/${bobConvId}/messages`, {
      token: bob.json.accessToken,
    });
    assert.equal(aliceMsgs.json.messages.length, 2);
    assert.equal(aliceMsgs.json.messages[1].content, 'ACK[openrouter]: ALICE_SECRET_PROMPT');
    assert.equal(bobMsgs.json.messages.length, 2);
    assert.equal(bobMsgs.json.messages[1].content, 'ACK[openrouter]: BOB_SECRET_PROMPT');

    const bobReadsAlice = await apiJson(srv.baseUrl, `/v1/conversations/${aliceConvId}/messages`, {
      token: bob.json.accessToken,
    });
    assert.equal(bobReadsAlice.status, 404);

    // Check 5 (Per-user isolation on quota exhaustion): exhaust Alice's userDailyRequests=2; Bob still succeeds!
    const aliceSecond = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${alice.json.accessToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'ALICE_TURN_2' }],
      }),
    });
    assert.equal(aliceSecond.status, 200);
    await collectSseEvents(aliceSecond);

    const aliceExhausted = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token: alice.json.accessToken,
      body: {
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'ALICE_TURN_3_BLOCKED' }],
      },
    });
    assert.equal(aliceExhausted.status, 429);
    assert.equal(aliceExhausted.json.error.code, 'DAILY_REQUEST_QUOTA_EXCEEDED');

    // Bob's independent quota still permits Bob's 2nd request
    const bobSecond = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${bob.json.accessToken}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        messages: [{ role: 'user', content: 'BOB_TURN_2_OK' }],
      }),
    });
    assert.equal(bobSecond.status, 200);
    const bobSecondEvents = await collectSseEvents(bobSecond);
    assert.equal(
      bobSecondEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join(''),
      'ACK[openrouter]: BOB_TURN_2_OK',
    );

    // Session expiry check on Bob's session
    srv.app.store.db
      .prepare('UPDATE auth_sessions SET expires_at = ? WHERE id = ?')
      .run(Date.now() - 1000, bob.json.sessionId);
    const expiredCheck = await apiJson(srv.baseUrl, '/v1/auth/session', {
      token: bob.json.accessToken,
    });
    assert.equal(expiredCheck.status, 401);
    assert.equal(expiredCheck.json.error.code, 'SESSION_EXPIRED');
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('Phase 10 Checks 6 & 7: provider unavailability does not poison catalog cache, pre-output failover recovers, and SQLite state persists across restarts', async () => {
  const upstream = await startTaggedFreeUpstreamServer();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-phase10-persist-'));
  const sqlitePath = path.join(dir, 'phase10.sqlite');
  const secret = 'phase10-persistence-secret-at-least-32-characters-long';

  let convId;
  let srv = await startTestCloudServer({
    sqlitePath,
    accessTokenSecret: secret,
    modelCacheTtlMs: 60_000,
    openrouterApiKey: 'sk-or-v1-phase10-persist-test',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk-phase10-persist-test',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
    userRpm: 50,
  });

  try {
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'phase10_persist', password: 'PersistPassword!123' },
    });
    const token = reg.json.accessToken;

    // 1. All configured providers fail discovery -> /v1/models returns status=error (NOT cached) and chat returns 503 UPSTREAM_UNAVAILABLE
    upstream.state.failDiscovery = true;
    const errCatalog = await apiJson(srv.baseUrl, '/v1/models', { token });
    assert.equal(errCatalog.status, 200);
    assert.equal(errCatalog.json.status, 'error');
    assert.deepEqual(errCatalog.json.models, []);

    const chatOutage = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token,
      body: { modelId: 'openai/gpt-oss-120b:free', messages: [{ role: 'user', content: 'during outage' }] },
    });
    assert.equal(chatOutage.status, 503);
    assert.equal(chatOutage.json.error.code, 'UPSTREAM_UNAVAILABLE');

    // Paid models still return 403 BILLING_GUARD_BLOCKED even during upstream outage
    const paidDuringOutage = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token,
      body: { modelId: 'gpt-4o', messages: [{ role: 'user', content: 'paid during outage' }] },
    });
    assert.equal(paidDuringOutage.status, 403);
    assert.equal(paidDuringOutage.json.error.code, 'BILLING_GUARD_BLOCKED');

    // 2. Upstream recovers immediately WITHOUT forceRefresh -> next /v1/models & chat succeed cleanly
    upstream.state.failDiscovery = false;
    const recoveredCatalog = await apiJson(srv.baseUrl, '/v1/models', { token });
    assert.equal(recoveredCatalog.status, 200);
    assert.equal(recoveredCatalog.json.status, 'ready');
    assert.ok(recoveredCatalog.json.models.length >= 2);

    // 3. OpenRouter 503 before output seamlessly fails over to verified free Groq and persists to DB
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token,
      body: { title: 'Durable Failover Thread', activeModelId: 'openai/gpt-oss-120b:free' },
    });
    convId = conv.json.conversation.id;

    upstream.state.failOpenRouterChatStatus = 503;
    const failoverRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'openai/gpt-oss-120b:free',
        conversationId: convId,
        userMessageId: 'p10-u1',
        assistantMessageId: 'p10-a1',
        messages: [{ role: 'user', content: 'Recover via Groq' }],
      }),
    });
    assert.equal(failoverRes.status, 200);
    const failoverEvents = await collectSseEvents(failoverRes);
    const done = failoverEvents.find((e) => e.event === 'done');
    assert.equal(done.data.sourceId, 'groq');
    assert.equal(done.data.fallbackUsed, true);
    assert.equal(
      failoverEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join(''),
      'ACK[groq]: Recover via Groq',
    );
  } finally {
    await srv.close();
  }

  // 4. Restart server against same SQLite DB -> persisted conversation, messages, and quota usage survive
  srv = await startTestCloudServer({
    sqlitePath,
    accessTokenSecret: secret,
    openrouterApiKey: 'sk-or-v1-phase10-persist-test',
    openrouterBaseUrl: `${upstream.baseUrl}/openrouter/api/v1`,
    groqApiKey: 'gsk-phase10-persist-test',
    groqBaseUrl: `${upstream.baseUrl}/groq/openai/v1`,
    groqFreePlanConfirmed: true,
    groqFreeModels: 'openai/gpt-oss-120b',
  });
  try {
    const login = await apiJson(srv.baseUrl, '/v1/auth/login', {
      method: 'POST',
      body: { username: 'phase10_persist', password: 'PersistPassword!123' },
    });
    assert.equal(login.status, 200);
    assert.equal(login.json.quota.requestsUsedToday, 1);

    const msgs = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, {
      token: login.json.accessToken,
    });
    assert.equal(msgs.status, 200);
    assert.equal(msgs.json.messages.length, 2);
    assert.equal(msgs.json.messages[1].content, 'ACK[groq]: Recover via Groq');
    assert.equal(msgs.json.messages[1].sourceId, 'groq');
    assert.equal(msgs.json.messages[1].billingTier, 'FREE');
  } finally {
    await srv.close();
    await upstream.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('Phase 10 Cloudflare Workers AI FREE_ONLY streaming works cleanly with operator confirmations & allowlist', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    cloudflareAccountId: 'cf-acct-phase10-1234',
    cloudflareApiToken: 'cf-tok-phase10-secret-1234',
    cloudflareBaseUrl: `${upstream.baseUrl}/cloudflare/client/v4`,
    cloudflareFreePlanConfirmed: true,
    cloudflareOverageProtected: true,
    cloudflareFreeModels: '@cf/meta/llama-3.1-8b-instruct',
  });
  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const res = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guest.json.accessToken}` },
      body: JSON.stringify({
        modelId: '@cf/meta/llama-3.1-8b-instruct',
        messages: [{ role: 'user', content: 'Hello Cloudflare' }],
      }),
    });
    assert.equal(res.status, 200);
    const events = await collectSseEvents(res);
    assert.equal(events.filter((e) => e.event === 'delta').map((e) => e.data.text).join(''), 'Cloudflare reply');
    assert.equal(events.find((e) => e.event === 'done').data.sourceId, 'cloudflare');
    assert.equal(events.find((e) => e.event === 'done').data.billingTier, 'free');
  } finally {
    await srv.close();
    await upstream.close();
  }
});
