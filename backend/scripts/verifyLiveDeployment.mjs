#!/usr/bin/env node
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { pathToFileURL } from 'node:url';

function validateTargetUrl(rawUrl, { allowHttpLocal = false } = {}) {
  const trimmed = String(rawUrl ?? '').trim().replace(/\/+$/, '');
  if (!trimmed) {
    throw new Error('SYPHER_CLOUD_URL is empty.');
  }
  const parsed = new URL(trimmed);
  if (parsed.username || parsed.password || parsed.search || parsed.hash) {
    throw new Error('SYPHER_CLOUD_URL must be a clean base origin without credentials, query, or fragment.');
  }
  const host = parsed.hostname.toLowerCase();
  const isLoopback = host === '127.0.0.1' || host === 'localhost' || host === '::1';
  if (parsed.protocol !== 'https:' && !(allowHttpLocal && parsed.protocol === 'http:' && isLoopback)) {
    throw new Error('SYPHER_CLOUD_URL must use https:// (cleartext http:// is permitted only for local loopback tests).');
  }
  return trimmed;
}

async function requestJson(baseUrl, pathname, { method = 'GET', token = null, body = undefined } = {}) {
  const headers = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(`${baseUrl}${pathname}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
    redirect: 'manual',
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = null;
  }
  return { status: res.status, headers: res.headers, json, text };
}

async function collectSse(res) {
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  const events = [];
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    while (true) {
      const idx = buffer.indexOf('\n\n');
      if (idx === -1) break;
      const chunk = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 2);
      let event = 'message';
      const dataLines = [];
      for (const rawLine of chunk.split(/\r?\n/)) {
        if (!rawLine || rawLine.startsWith(':')) continue;
        if (rawLine.startsWith('event:')) event = rawLine.slice(6).trim();
        else if (rawLine.startsWith('data:')) dataLines.push(rawLine.slice(5).trimStart());
      }
      if (dataLines.length > 0) {
        const raw = dataLines.join('\n');
        let parsed = raw;
        try {
          parsed = JSON.parse(raw);
        } catch {
          parsed = raw;
        }
        events.push({ event, data: parsed });
      }
    }
  }
  return events;
}

export async function verifyDeployedGateway({
  baseUrl,
  allowHttpLocal = false,
  preferredModel = (process.env.SYPHER_LIVE_VERIFY_MODEL ?? '').trim(),
  log = (msg) => console.log(msg),
} = {}) {
  const target = validateTargetUrl(baseUrl, { allowHttpLocal });
  const results = [];
  const record = (id, status, detail) => {
    results.push({ id, status, detail });
    log(`[sypher-verify] ${id}: ${status} — ${detail}`);
  };

  // A. Health & Readiness
  const health = await requestJson(target, '/health');
  assert.equal(health.status, 200, `Expected /health HTTP 200, got ${health.status}`);
  assert.equal(health.json?.status, 'ok', `Expected /health status=ok, got ${health.json?.status}`);
  assert.equal(health.json?.database?.ok, true, 'Expected /health database.ok=true');

  const ready = await requestJson(target, '/ready');
  assert.equal(ready.status, 200, `Expected /ready HTTP 200, got ${ready.status}`);
  assert.equal(ready.json?.status, 'ok', 'Expected /ready status=ok');
  record(
    'A_HEALTH_READINESS',
    'PASS',
    `billingMode=${health.json.billingMode}, driver=${health.json.storageDriver}, providers=${
      (health.json.configuredProviders ?? []).join(',') || 'none'
    }`,
  );

  if (!Array.isArray(health.json.configuredProviders) || health.json.configuredProviders.length === 0) {
    record(
      'B_MODEL_DISCOVERY',
      'BLOCKED',
      'Gateway is reachable and DB-healthy, but configuredProviders is empty. Configure at least one FREE_ONLY provider key on the server.',
    );
    return { target, status: 'BLOCKED_NO_PROVIDERS', results };
  }

  // B. Real provider model discovery (Guest session)
  const guest = await requestJson(target, '/v1/auth/guest', { method: 'POST', body: {} });
  assert.equal(guest.status, 201, `Guest auth failed with HTTP ${guest.status}`);
  const guestToken = guest.json.accessToken;

  const modelsRes = await requestJson(target, '/v1/models?refresh=true', { token: guestToken });
  assert.equal(modelsRes.status, 200, `/v1/models failed with HTTP ${modelsRes.status}`);
  if (!Array.isArray(modelsRes.json?.models) || modelsRes.json.models.length === 0) {
    record(
      'B_MODEL_DISCOVERY',
      'BLOCKED',
      `/v1/models returned status=${modelsRes.json?.status} with 0 eligible models.`,
    );
    return { target, status: 'BLOCKED_NO_MODELS', results };
  }

  if (health.json.billingMode === 'FREE_ONLY') {
    assert.ok(
      modelsRes.json.models.every((m) => m.billingTier === 'free'),
      'FREE_ONLY gateway exposed a non-free model!',
    );
  }

  const chosen =
    (preferredModel ? modelsRes.json.models.find((m) => m.id === preferredModel) : null) ??
    modelsRes.json.models.find((m) => m.availabilityState === 'available') ??
    modelsRes.json.models[0];
  record(
    'B_MODEL_DISCOVERY',
    'PASS',
    `status=${modelsRes.json.status}, models=${modelsRes.json.models.length}, selected=${chosen.id}`,
  );

  // C. Guest billing safeguards + real FREE_ONLY chat stream
  const guestConvBlocked = await requestJson(target, '/v1/conversations', {
    method: 'POST',
    token: guestToken,
    body: { title: 'Blocked Guest Chat' },
  });
  assert.equal(guestConvBlocked.status, 403);
  assert.equal(guestConvBlocked.json?.error?.code, 'GUEST_NOT_ALLOWED');

  if (health.json.billingMode === 'FREE_ONLY') {
    const paidBlocked = await requestJson(target, '/v1/chat/stream', {
      method: 'POST',
      token: guestToken,
      body: { modelId: 'openai/gpt-4o', messages: [{ role: 'user', content: 'ping' }] },
    });
    assert.equal(paidBlocked.status, 403);
    assert.equal(paidBlocked.json?.error?.code, 'BILLING_GUARD_BLOCKED');
  }

  const guestChatRes = await fetch(`${target}/v1/chat/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${guestToken}` },
    body: JSON.stringify({
      modelId: chosen.id,
      messages: [{ role: 'user', content: 'Reply with the single word OK.' }],
    }),
  });
  assert.equal(guestChatRes.status, 200, `Guest /v1/chat/stream failed with HTTP ${guestChatRes.status}`);
  const guestEvents = await collectSse(guestChatRes);
  const guestErr = guestEvents.find((e) => e.event === 'error');
  assert.equal(guestErr, undefined, `Guest stream returned error: ${JSON.stringify(guestErr)}`);
  const guestText = guestEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join('').trim();
  assert.ok(guestText.length > 0, 'Guest stream produced empty assistant text');
  const guestDone = guestEvents.find((e) => e.event === 'done');
  assert.ok(guestDone, 'Guest stream missing terminal done event');
  record(
    'C_GUEST_STREAM_AND_GUARDS',
    'PASS',
    `source=${guestDone.data.sourceId}, billingTier=${guestDone.data.billingTier}, usedToday=${guestDone.data.quota?.requestsUsedToday}`,
  );

  // D, E, F, G. Registered-user auth, real streamed response, DB persistence & retrieval, cross-user isolation
  const suffix = crypto.randomBytes(6).toString('hex');
  const userAPass = `ProbeA!${crypto.randomBytes(12).toString('hex')}`;
  const userBPass = `ProbeB!${crypto.randomBytes(12).toString('hex')}`;
  const userA = await requestJson(target, '/v1/auth/register', {
    method: 'POST',
    body: { username: `probe_a_${suffix}`, password: userAPass },
  });
  const userB = await requestJson(target, '/v1/auth/register', {
    method: 'POST',
    body: { username: `probe_b_${suffix}`, password: userBPass },
  });
  assert.equal(userA.status, 201);
  assert.equal(userB.status, 201);

  const convCreate = await requestJson(target, '/v1/conversations', {
    method: 'POST',
    token: userA.json.accessToken,
    body: { title: 'Phase 11 Probe Conversation', activeModelId: chosen.id },
  });
  assert.equal(convCreate.status, 201);
  const convId = convCreate.json.conversation.id;

  const userMsgId = crypto.randomUUID();
  const assistantMsgId = crypto.randomUUID();
  const userChatRes = await fetch(`${target}/v1/chat/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${userA.json.accessToken}` },
    body: JSON.stringify({
      modelId: chosen.id,
      conversationId: convId,
      userMessageId: userMsgId,
      assistantMessageId: assistantMsgId,
      messages: [{ role: 'user', content: 'Reply with the single word OK.' }],
    }),
  });
  assert.equal(userChatRes.status, 200);
  const userEvents = await collectSse(userChatRes);
  const userErr = userEvents.find((e) => e.event === 'error');
  assert.equal(userErr, undefined, `User stream returned error: ${JSON.stringify(userErr)}`);
  const userText = userEvents.filter((e) => e.event === 'delta').map((e) => e.data.text).join('').trim();
  assert.ok(userText.length > 0, 'Registered user stream produced empty text');

  const persisted = await requestJson(target, `/v1/conversations/${convId}/messages`, {
    token: userA.json.accessToken,
  });
  assert.equal(persisted.status, 200);
  assert.equal(persisted.json.messages.length, 2);
  record(
    'D_E_F_REGISTERED_PERSISTED_STREAM',
    'PASS',
    `persistedMessages=${persisted.json.messages.length}, model=${chosen.id}`,
  );

  // User B cross-user isolation + logout session revocation
  const bobRead = await requestJson(target, `/v1/conversations/${convId}/messages`, {
    token: userB.json.accessToken,
  });
  assert.equal(bobRead.status, 404);
  const bobStreamHijack = await requestJson(target, '/v1/chat/stream', {
    method: 'POST',
    token: userB.json.accessToken,
    body: { modelId: chosen.id, conversationId: convId, messages: [{ role: 'user', content: 'hijack' }] },
  });
  assert.equal(bobStreamHijack.status, 404);

  const logoutB = await requestJson(target, '/v1/auth/logout', {
    method: 'POST',
    token: userB.json.accessToken,
    body: {},
  });
  assert.equal(logoutB.status, 200);
  const postLogoutB = await requestJson(target, '/v1/auth/session', {
    token: userB.json.accessToken,
  });
  assert.equal(postLogoutB.status, 401);

  await requestJson(target, `/v1/conversations/${convId}`, {
    method: 'DELETE',
    token: userA.json.accessToken,
  });
  await requestJson(target, '/v1/auth/logout', {
    method: 'POST',
    token: userA.json.accessToken,
    body: {},
  });
  record('G_ISOLATION_AND_REVOCATION', 'PASS', 'Cross-user reads/streams returned 404; logout revoked sessions (401).');

  return { target, status: 'PASS', results };
}

const isCli = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (isCli) {
  const args = new Set(process.argv.slice(2));
  const targetUrl = (process.env.SYPHER_CLOUD_URL ?? '').trim();
  if (!targetUrl) {
    console.log(
      '[sypher-verify] BLOCKED: SYPHER_CLOUD_URL is not set. Export SYPHER_CLOUD_URL=https://your-gateway.example.com and rerun.',
    );
    process.exit(args.has('--require-live') ? 1 : 0);
  }
  const summary = await verifyDeployedGateway({
    baseUrl: targetUrl,
    allowHttpLocal: args.has('--allow-http-local'),
  });
  if (summary.status !== 'PASS') {
    process.exit(args.has('--require-live') ? 1 : 0);
  }
}
