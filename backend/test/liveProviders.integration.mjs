import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { loadConfig } from '../src/config.mjs';
import { createSypherCloudServer } from '../src/server.mjs';
import { apiJson, collectSseEvents } from './helpers.mjs';

const PROVIDERS = [
  {
    name: 'openai',
    envKey: 'OPENAI_API_KEY',
    preferredModels: ['gpt-4o-mini', 'gpt-4.1-mini', 'gpt-4o'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_OPENAI',
  },
  {
    name: 'anthropic',
    envKey: 'ANTHROPIC_API_KEY',
    preferredModels: ['claude-3-5-haiku-latest', 'claude-3-5-haiku-20241022', 'claude-sonnet-4-20250514'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_ANTHROPIC',
  },
  {
    name: 'gemini',
    envKey: 'GEMINI_API_KEY',
    preferredModels: ['gemini-2.5-flash', 'gemini-2.0-flash', 'gemini-1.5-flash'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_GEMINI',
  },
];

function selectBoundedTestModel(models, provider) {
  const override = (process.env[provider.overrideModelEnv] ?? '').trim();
  if (override) {
    const exact = models.find((m) => m.id === override);
    if (exact) return exact;
  }
  for (const candidate of provider.preferredModels) {
    const found = models.find((m) => m.id === candidate || m.id.startsWith(`${candidate}-`));
    if (found) return found;
  }
  return models[0] ?? null;
}

for (const provider of PROVIDERS) {
  test(`real provider integration: ${provider.name}`, async (t) => {
    const apiKey = (process.env[provider.envKey] ?? '').trim();
    if (!apiKey) {
      console.log(`[sypher-live-test] ${provider.name}: BLOCKED (missing ${provider.envKey})`);
      t.skip(`BLOCKED: missing ${provider.envKey}`);
      return;
    }

    const overrides = {
      accessTokenSecret: crypto.randomBytes(48).toString('base64url'),
      sqlitePath: ':memory:',
      port: 0,
      host: '127.0.0.1',
      anthropicApiKey: provider.name === 'anthropic' ? apiKey : '',
      geminiApiKey: provider.name === 'gemini' ? apiKey : '',
      openaiApiKey: provider.name === 'openai' ? apiKey : '',
    };
    const config = loadConfig({ NODE_ENV: 'test', SQLITE_PATH: ':memory:' }, overrides);
    const app = await createSypherCloudServer(config);
    const addr = await app.listen(0, '127.0.0.1');
    const baseUrl = `http://127.0.0.1:${addr.port}`;

    try {
      // 1. Health & database connectivity
      const health = await apiJson(baseUrl, '/health');
      assert.equal(health.status, 200);
      assert.equal(health.json.database.ok, true);
      assert.deepEqual(health.json.configuredProviders, [provider.name]);

      // 2. Guest model discovery (only configured provider exposed)
      const guest = await apiJson(baseUrl, '/v1/auth/guest', { method: 'POST', body: {} });
      assert.equal(guest.status, 201);
      const guestToken = guest.json.accessToken;

      const modelsRes = await apiJson(baseUrl, '/v1/models?refresh=true', { token: guestToken });
      assert.equal(modelsRes.status, 200);
      assert.equal(modelsRes.json.status, 'ready');
      assert.ok(modelsRes.json.models.length > 0, `Expected non-empty model list for ${provider.name}`);
      assert.ok(modelsRes.json.models.every((m) => m.provider === provider.name));

      const chosen = selectBoundedTestModel(modelsRes.json.models, provider);
      assert.ok(chosen, `No selectable chat model returned for ${provider.name}`);

      // 3. Real bounded Guest streaming response + quota accounting
      const guestStreamRes = await fetch(`${baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${guestToken}`,
        },
        body: JSON.stringify({
          modelId: chosen.id,
          messages: [{ role: 'user', content: 'Reply with the single word OK.' }],
        }),
      });
      assert.equal(guestStreamRes.status, 200);
      const guestEvents = await collectSseEvents(guestStreamRes);
      const guestErr = guestEvents.find((e) => e.event === 'error');
      assert.equal(guestErr, undefined, `Unexpected error event: ${JSON.stringify(guestErr)}`);
      const guestText = guestEvents
        .filter((e) => e.event === 'delta')
        .map((e) => e.data.text)
        .join('')
        .trim();
      assert.ok(guestText.length > 0, `Expected non-empty live streaming delta for ${provider.name}`);
      const guestDone = guestEvents.find((e) => e.event === 'done');
      assert.ok(guestDone, 'Expected terminal done event');
      assert.ok(guestDone.data.quota.requestsUsedToday >= 1);
      assert.ok(guestDone.data.quota.tokensUsedToday > 0);

      // 4. Signed-In persistence & strict user isolation
      const userA = await apiJson(baseUrl, '/v1/auth/register', {
        method: 'POST',
        body: {
          username: `live_${provider.name}_a`,
          password: 'LiveTestPassword!123',
        },
      });
      const userB = await apiJson(baseUrl, '/v1/auth/register', {
        method: 'POST',
        body: {
          username: `live_${provider.name}_b`,
          password: 'LiveTestPassword!123',
        },
      });
      assert.equal(userA.status, 201);
      assert.equal(userB.status, 201);

      const conv = await apiJson(baseUrl, '/v1/conversations', {
        method: 'POST',
        token: userA.json.accessToken,
        body: { title: `Live ${provider.name}`, activeModelId: chosen.id },
      });
      assert.equal(conv.status, 201);
      const convId = conv.json.conversation.id;

      const userStreamRes = await fetch(`${baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${userA.json.accessToken}`,
        },
        body: JSON.stringify({
          modelId: chosen.id,
          conversationId: convId,
          userMessageId: 'live-u-1',
          assistantMessageId: 'live-a-1',
          messages: [{ role: 'user', content: 'Say OK.' }],
        }),
      });
      assert.equal(userStreamRes.status, 200);
      const userEvents = await collectSseEvents(userStreamRes);
      assert.ok(userEvents.some((e) => e.event === 'done'));

      const saved = await apiJson(baseUrl, `/v1/conversations/${convId}/messages`, {
        token: userA.json.accessToken,
      });
      assert.equal(saved.status, 200);
      assert.equal(saved.json.messages.length, 2);

      // User B cannot access User A's live conversation
      const isolated = await apiJson(baseUrl, `/v1/conversations/${convId}/messages`, {
        token: userB.json.accessToken,
      });
      assert.equal(isolated.status, 404);

      console.log(`[sypher-live-test] ${provider.name}: PASS (model=${chosen.id})`);
    } finally {
      await app.close();
    }
  });
}
