import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { loadConfig } from '../src/config.mjs';
import { createSypherCloudServer } from '../src/server.mjs';
import { apiJson, collectSseEvents } from './helpers.mjs';

const PROVIDERS = [
  {
    name: 'openrouter',
    envKey: 'OPENROUTER_API_KEY',
    requiresAllowPaid: false,
    preferredModels: ['openrouter/free', 'openai/gpt-oss-120b:free', 'meta-llama/llama-3.3-70b-instruct:free'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_OPENROUTER',
  },
  {
    name: 'groq',
    envKey: 'GROQ_API_KEY',
    requiresAllowPaid: false,
    requiresEnvFlags: ['SYPHER_GROQ_FREE_PLAN_CONFIRMED', 'SYPHER_GROQ_FREE_MODELS'],
    preferredModels: ['openai/gpt-oss-120b', 'openai/gpt-oss-20b'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_GROQ',
  },
  {
    name: 'gemini',
    envKey: 'GEMINI_API_KEY',
    requiresAllowPaid: false,
    requiresEnvFlags: ['SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED', 'SYPHER_GEMINI_FREE_MODELS'],
    preferredModels: ['gemini-2.5-flash'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_GEMINI',
  },
  {
    name: 'cloudflare',
    envKey: 'CLOUDFLARE_API_TOKEN',
    requiresAllowPaid: false,
    requiresEnvFlags: [
      'CLOUDFLARE_ACCOUNT_ID',
      'SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED',
      'SYPHER_CLOUDFLARE_OVERAGE_PROTECTED',
      'SYPHER_CLOUDFLARE_FREE_MODELS',
    ],
    preferredModels: ['@cf/meta/llama-3.1-8b-instruct', '@cf/openai/gpt-oss-120b'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_CLOUDFLARE',
  },
  {
    name: 'openai',
    envKey: 'OPENAI_API_KEY',
    requiresAllowPaid: true,
    preferredModels: ['gpt-4o-mini', 'gpt-4.1-mini', 'gpt-4o'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_OPENAI',
  },
  {
    name: 'anthropic',
    envKey: 'ANTHROPIC_API_KEY',
    requiresAllowPaid: true,
    preferredModels: ['claude-3-5-haiku-latest', 'claude-3-5-haiku-20241022', 'claude-sonnet-4-20250514'],
    overrideModelEnv: 'SYPHER_LIVE_TEST_MODEL_ANTHROPIC',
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

    const billingMode = (process.env.SYPHER_BILLING_MODE ?? 'FREE_ONLY').trim().toUpperCase();
    if (provider.requiresAllowPaid && billingMode !== 'ALLOW_PAID') {
      console.log(
        `[sypher-live-test] ${provider.name}: BLOCKED (SYPHER_BILLING_MODE=${billingMode}; paid providers require explicit ALLOW_PAID)`,
      );
      t.skip(`BLOCKED: ${provider.name} disabled in ${billingMode}`);
      return;
    }

    for (const flag of provider.requiresEnvFlags ?? []) {
      const val = (process.env[flag] ?? '').trim();
      if (!val || (flag.endsWith('_CONFIRMED') && val.toLowerCase() !== 'true') || (flag.endsWith('_PROTECTED') && val.toLowerCase() !== 'true')) {
        console.log(`[sypher-live-test] ${provider.name}: BLOCKED (missing or false ${flag})`);
        t.skip(`BLOCKED: missing or false ${flag}`);
        return;
      }
    }

    const overrides = {
      billingMode: provider.requiresAllowPaid ? 'ALLOW_PAID' : 'FREE_ONLY',
      accessTokenSecret: crypto.randomBytes(48).toString('base64url'),
      sqlitePath: ':memory:',
      port: 0,
      host: '127.0.0.1',
      openrouterApiKey: provider.name === 'openrouter' ? apiKey : '',
      groqApiKey: provider.name === 'groq' ? apiKey : '',
      groqFreePlanConfirmed: provider.name === 'groq' ? process.env.SYPHER_GROQ_FREE_PLAN_CONFIRMED : false,
      groqFreeModels: provider.name === 'groq' ? process.env.SYPHER_GROQ_FREE_MODELS : '',
      anthropicApiKey: provider.name === 'anthropic' ? apiKey : '',
      geminiApiKey: provider.name === 'gemini' ? apiKey : '',
      geminiBillingDisabledConfirmed:
        provider.name === 'gemini' ? process.env.SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED : false,
      geminiFreeModels: provider.name === 'gemini' ? process.env.SYPHER_GEMINI_FREE_MODELS : '',
      cloudflareAccountId: provider.name === 'cloudflare' ? process.env.CLOUDFLARE_ACCOUNT_ID : '',
      cloudflareApiToken: provider.name === 'cloudflare' ? apiKey : '',
      cloudflareFreePlanConfirmed:
        provider.name === 'cloudflare' ? process.env.SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED : false,
      cloudflareOverageProtected:
        provider.name === 'cloudflare' ? process.env.SYPHER_CLOUDFLARE_OVERAGE_PROTECTED : false,
      cloudflareFreeModels: provider.name === 'cloudflare' ? process.env.SYPHER_CLOUDFLARE_FREE_MODELS : '',
      openaiApiKey: provider.name === 'openai' ? apiKey : '',
    };
    const config = loadConfig({ NODE_ENV: 'test', SQLITE_PATH: ':memory:' }, overrides);
    const app = await createSypherCloudServer(config);
    const addr = await app.listen(0, '127.0.0.1');
    const baseUrl = `http://127.0.0.1:${addr.port}`;

    try {
      const health = await apiJson(baseUrl, '/health');
      assert.equal(health.status, 200);
      assert.equal(health.json.database.ok, true);
      assert.deepEqual(health.json.configuredProviders, [provider.name]);

      const ready = await apiJson(baseUrl, '/ready');
      assert.equal(ready.status, 200);
      assert.equal(ready.json.status, 'ok');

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

      // Registered-user persisted chat + cross-user isolation check against live provider
      const alice = await apiJson(baseUrl, '/v1/auth/register', {
        method: 'POST',
        body: { username: `live_alice_${provider.name}`, password: 'LiveTestStrongPassword!123' },
      });
      const bob = await apiJson(baseUrl, '/v1/auth/register', {
        method: 'POST',
        body: { username: `live_bob_${provider.name}`, password: 'LiveTestStrongPassword!456' },
      });
      assert.equal(alice.status, 201);
      assert.equal(bob.status, 201);

      const conv = await apiJson(baseUrl, '/v1/conversations', {
        method: 'POST',
        token: alice.json.accessToken,
        body: { title: `Live ${provider.name}`, activeModelId: chosen.id },
      });
      assert.equal(conv.status, 201);
      const convId = conv.json.conversation.id;

      const userStreamRes = await fetch(`${baseUrl}/v1/chat/stream`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${alice.json.accessToken}`,
        },
        body: JSON.stringify({
          modelId: chosen.id,
          conversationId: convId,
          messages: [{ role: 'user', content: 'Reply with the single word OK.' }],
        }),
      });
      assert.equal(userStreamRes.status, 200);
      const userEvents = await collectSseEvents(userStreamRes);
      const userErr = userEvents.find((e) => e.event === 'error');
      assert.equal(userErr, undefined, `Unexpected registered error event: ${JSON.stringify(userErr)}`);

      const aliceMsgs = await apiJson(baseUrl, `/v1/conversations/${convId}/messages`, {
        token: alice.json.accessToken,
      });
      assert.equal(aliceMsgs.status, 200);
      assert.equal(aliceMsgs.json.messages.length, 2);

      const bobCrossRead = await apiJson(baseUrl, `/v1/conversations/${convId}/messages`, {
        token: bob.json.accessToken,
      });
      assert.equal(bobCrossRead.status, 404);

      console.log(`[sypher-live-test] ${provider.name}: PASS (model=${chosen.id})`);
    } finally {
      await app.close();
    }
  });
}
