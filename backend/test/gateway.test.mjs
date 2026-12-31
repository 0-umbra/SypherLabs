import test from 'node:test';
import assert from 'node:assert/strict';
import {
  apiJson,
  collectSseEvents,
  startMockUpstreamServer,
  startTestCloudServer,
} from './helpers.mjs';

test('honest model catalog returns empty list when no upstream keys are configured', async () => {
  const srv = await startTestCloudServer();
  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const models = await apiJson(srv.baseUrl, '/v1/models', { token: guest.json.accessToken });
    assert.equal(models.status, 200);
    assert.equal(models.json.status, 'no_upstream_providers_configured');
    assert.deepEqual(models.json.models, []);

    const chatRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${guest.json.accessToken}`,
      },
      body: JSON.stringify({
        modelId: 'claude-sonnet-4',
        messages: [{ role: 'user', content: 'Hello' }],
      }),
    });
    assert.equal(chatRes.status, 503);
    const err = await chatRes.json();
    assert.equal(err.error.code, 'GATEWAY_NOT_CONFIGURED');
  } finally {
    await srv.close();
  }
});

test('gateway discovers paginated upstream models, enforces allowlist, streams SSE across providers, and persists attached turns', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    anthropicApiKey: 'sk-ant-secret-key-999',
    anthropicBaseUrl: upstream.baseUrl,
    geminiApiKey: 'AIzaSecretGeminiKey999999',
    geminiBaseUrl: upstream.baseUrl,
    openaiApiKey: 'sk-openai-secret-999999',
    openaiBaseUrl: `${upstream.baseUrl}/v1/openai`,
    allowedModels: 'claude-sonnet-4,gemini-2.5-flash,gpt-4o-mini',
  });

  try {
    const user = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'stream_tester', password: 'StreamPassword!123' },
    });
    const token = user.json.accessToken;

    const models = await apiJson(srv.baseUrl, '/v1/models', { token });
    assert.equal(models.status, 200);
    assert.equal(models.json.status, 'ready');
    assert.deepEqual(
      models.json.models.map((m) => m.id),
      ['claude-sonnet-4', 'gemini-2.5-flash', 'gpt-4o-mini'],
    );

    // Disallowed model rejected cleanly
    const disallowed = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token,
      body: {
        modelId: 'claude-haiku-3-5',
        messages: [{ role: 'user', content: 'Hi' }],
      },
    });
    assert.equal(disallowed.status, 400);
    assert.equal(disallowed.json.error.code, 'MODEL_NOT_AVAILABLE');

    // Stream Anthropic into attached conversation
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token,
      body: { title: 'Gateway Stream', activeModelId: 'claude-sonnet-4' },
    });
    const convId = conv.json.conversation.id;

    const streamRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        modelId: 'claude-sonnet-4',
        conversationId: convId,
        userMessageId: 'u-turn-1',
        assistantMessageId: 'a-turn-1',
        messages: [{ role: 'user', content: 'Say hello' }],
      }),
    });
    assert.equal(streamRes.status, 200);
    const events = await collectSseEvents(streamRes);
    const text = events.filter((e) => e.event === 'delta').map((e) => e.data.text).join('');
    assert.equal(text, 'Hello from Claude');
    const done = events.find((e) => e.event === 'done');
    assert.equal(done.data.usage.totalTokens, 30);

    // Server used real upstream key and persisted turn cleanly
    assert.equal(upstream.state.anthropicRequests[0].headers['x-api-key'], 'sk-ant-secret-key-999');
    const persisted = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, { token });
    assert.equal(persisted.json.messages.length, 2);
    assert.equal(persisted.json.messages[1].content, 'Hello from Claude');
    assert.equal(persisted.json.messages[1].totalTokens, 30);

    // Verify Gemini & OpenAI streaming too
    const gemRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'gemini-2.5-flash',
        messages: [{ role: 'user', content: 'Hi Gemini' }],
      }),
    });
    const gemEvents = await collectSseEvents(gemRes);
    assert.equal(gemEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join(''), 'Gemini reply');

    const oaRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'gpt-4o-mini',
        messages: [{ role: 'user', content: 'Hi OpenAI' }],
      }),
    });
    const oaEvents = await collectSseEvents(oaRes);
    assert.equal(oaEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join(''), 'OpenAI reply');
  } finally {
    await srv.close();
    await upstream.close();
  }
});

test('client cancellation aborts upstream SSE request and server enforces quotas, rate limits, and secret redaction', async () => {
  const upstream = await startMockUpstreamServer();
  const srv = await startTestCloudServer({
    anthropicApiKey: 'sk-ant-topsecret-never-leak-123',
    anthropicBaseUrl: upstream.baseUrl,
    guestDailyRequests: 2,
    guestRpm: 5,
  });

  try {
    const guest = await apiJson(srv.baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
    const token = guest.json.accessToken;

    // 1. Test stream cancellation propagation
    upstream.state.slowStreamDelayMs = 2000;
    const ac = new AbortController();
    const res = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'claude-sonnet-4',
        messages: [{ role: 'user', content: 'Stream and cancel' }],
      }),
      signal: ac.signal,
    });
    const reader = res.body.getReader();
    await reader.read(); // read initial event
    ac.abort();
    await reader.cancel().catch(() => {});
    await new Promise((r) => setTimeout(r, 80));
    upstream.state.slowStreamDelayMs = 0;
    assert.ok(upstream.state.abortedStreams >= 1);

    // 2. Test upstream error secret redaction (inject error containing raw key)
    upstream.state.nextErrorStatus = 502;
    upstream.state.nextErrorBody = 'Upstream choked on key sk-ant-topsecret-never-leak-123';
    const errRes = await fetch(`${srv.baseUrl}/v1/chat/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({
        modelId: 'claude-sonnet-4',
        messages: [{ role: 'user', content: 'Trigger upstream error' }],
      }),
    });
    const errEvents = await collectSseEvents(errRes);
    const errEv = errEvents.find((e) => e.event === 'error');
    assert.ok(errEv);
    assert.ok(!JSON.stringify(errEv).includes('sk-ant-topsecret-never-leak-123'));

    // 3. Daily guest quota exhausted on 3rd request (limit=2)
    const overQuota = await apiJson(srv.baseUrl, '/v1/chat/stream', {
      method: 'POST',
      token,
      body: {
        modelId: 'claude-sonnet-4',
        messages: [{ role: 'user', content: 'Over quota' }],
      },
    });
    assert.equal(overQuota.status, 429);
    assert.equal(overQuota.json.error.code, 'DAILY_REQUEST_QUOTA_EXCEEDED');
  } finally {
    await srv.close();
    await upstream.close();
  }
});
