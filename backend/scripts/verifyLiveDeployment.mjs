#!/usr/bin/env node
import crypto from 'node:crypto';
import { pathToFileURL } from 'node:url';

const DEFAULT_REQUEST_TIMEOUT_MS = 15_000;
const DEFAULT_SSE_IDLE_TIMEOUT_MS = 20_000;
const DEFAULT_SSE_TOTAL_TIMEOUT_MS = 60_000;
const DEFAULT_MAX_JSON_BYTES = 1_048_576;
const DEFAULT_MAX_SSE_BYTES = 1_048_576;
const DEFAULT_MAX_SSE_BUFFER_BYTES = 262_144;
const DEFAULT_MAX_SSE_EVENTS = 2_000;

const STRUCTURED_SSE_EVENTS = new Set(['start', 'delta', 'usage', 'done', 'error']);

class VerifyTimeoutError extends Error {
  constructor(message) {
    super(message);
    this.name = 'VerifyTimeoutError';
  }
}

class VerifyCheckError extends Error {
  constructor(message) {
    super(message);
    this.name = 'VerifyCheckError';
  }
}

function parsePositiveInt(raw, fallback) {
  if (raw === undefined || raw === null || String(raw).trim() === '') return fallback;
  const parsed = Number.parseInt(String(raw), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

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

function createRedactor() {
  const secrets = new Set();

  function addSecret(value) {
    if (typeof value === 'string' && value.length >= 4) {
      secrets.add(value);
    }
  }

  function redact(input) {
    let text = typeof input === 'string' ? input : String(input ?? '');
    if (!text) return '';
    const ordered = [...secrets].sort((a, b) => b.length - a.length);
    for (const secret of ordered) {
      if (text.includes(secret)) {
        text = text.split(secret).join('[REDACTED]');
      }
    }
    return text
      .replace(/Bearer\s+[A-Za-z0-9._~+/=-]{6,}/gi, 'Bearer [REDACTED]')
      .replace(/sypher_rt_[A-Za-z0-9_-]{4,}/gi, '[REDACTED]')
      .replace(/eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}/g, '[REDACTED]')
      .replace(/("(?:password|accessToken|refreshToken)"\s*:\s*)"[^"]*"/gi, '$1"[REDACTED]"');
  }

  return { addSecret, redact };
}

function resolveUserCredentials(explicit, prefix) {
  const username =
    explicit?.username !== undefined
      ? String(explicit.username).trim()
      : (process.env[`SYPHER_TEST_USER_${prefix}_USERNAME`] ?? '').trim();
  const password =
    explicit?.password !== undefined
      ? String(explicit.password)
      : (process.env[`SYPHER_TEST_USER_${prefix}_PASSWORD`] ?? '');

  if ((username && !password) || (!username && password)) {
    throw new VerifyCheckError(
      `Incomplete credentials for pre-provisioned test user ${prefix}: both username and password must be supplied.`,
    );
  }
  return username && password ? { username, password } : null;
}

async function readBoundedText(res, { maxBytes, timeoutMs, controller, redact }) {
  if (!res.body) {
    return '';
  }
  const reader = res.body.getReader();
  const chunks = [];
  let totalBytes = 0;
  let timer = null;

  const cancelQuietly = async () => {
    try {
      await reader.cancel();
    } catch {
      // Ignore cancellation errors
    }
  };

  try {
    const deadlinePromise = new Promise((_, reject) => {
      timer = setTimeout(() => {
        const timeoutErr = new VerifyTimeoutError(`Response body read timed out after ${timeoutMs}ms.`);
        controller.abort(timeoutErr);
        reject(timeoutErr);
      }, timeoutMs);
    });

    while (true) {
      const { value, done } = await Promise.race([reader.read(), deadlinePromise]);
      if (done) break;
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await cancelQuietly();
        throw new VerifyCheckError(`Response body exceeded maximum allowed size of ${maxBytes} bytes.`);
      }
      chunks.push(value);
    }

    const decoder = new TextDecoder();
    return chunks.map((chunk) => decoder.decode(chunk, { stream: true })).join('') + decoder.decode();
  } catch (err) {
    await cancelQuietly();
    throw new VerifyCheckError(redact(err?.message ?? 'Failed reading HTTP response body.'));
  } finally {
    if (timer) clearTimeout(timer);
  }
}

async function requestJson(
  baseUrl,
  pathname,
  { method = 'GET', token = null, body = undefined, timeoutMs = DEFAULT_REQUEST_TIMEOUT_MS, maxJsonBytes = DEFAULT_MAX_JSON_BYTES, redact = (v) => v } = {},
) {
  const controller = new AbortController();
  const startedAt = Date.now();
  let headerTimer = null;

  const headers = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';

  try {
    const fetchPromise = fetch(`${baseUrl}${pathname}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
      redirect: 'manual',
      signal: controller.signal,
    });
    const timeoutPromise = new Promise((_, reject) => {
      headerTimer = setTimeout(() => {
        const err = new VerifyTimeoutError(`${method} ${pathname} timed out after ${timeoutMs}ms.`);
        controller.abort(err);
        reject(err);
      }, timeoutMs);
    });

    const res = await Promise.race([fetchPromise, timeoutPromise]);
    clearTimeout(headerTimer);
    headerTimer = null;

    const remainingMs = Math.max(250, timeoutMs - (Date.now() - startedAt));
    const text = await readBoundedText(res, {
      maxBytes: maxJsonBytes,
      timeoutMs: remainingMs,
      controller,
      redact,
    });

    let json = null;
    if (text.trim()) {
      try {
        json = JSON.parse(text);
      } catch {
        json = null;
      }
    }
    return { status: res.status, headers: res.headers, json, text };
  } catch (err) {
    if (err instanceof VerifyTimeoutError || err instanceof VerifyCheckError) {
      throw err;
    }
    throw new VerifyCheckError(redact(`${method} ${pathname} request failed: ${err?.message ?? 'unknown error'}`));
  } finally {
    if (headerTimer) clearTimeout(headerTimer);
  }
}

function parseSseChunk(chunk, redact) {
  let event = 'message';
  const dataLines = [];
  for (const rawLine of chunk.split('\n')) {
    if (!rawLine || rawLine.startsWith(':')) continue;
    if (rawLine.startsWith('event:')) {
      event = rawLine.slice(6).trim();
    } else if (rawLine.startsWith('data:')) {
      dataLines.push(rawLine.slice(5).trimStart());
    } else if (/^(?:id|retry):/.test(rawLine)) {
      continue;
    } else {
      throw new VerifyCheckError(redact(`Malformed SSE line outside valid SSE fields.`));
    }
  }

  if (dataLines.length === 0) {
    return null;
  }

  const raw = dataLines.join('\n');
  if (raw === '[DONE]') {
    return { event: 'raw_done_sentinel', data: raw };
  }

  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    throw new VerifyCheckError(redact(`Malformed JSON in SSE '${event}' event.`));
  }

  if (STRUCTURED_SSE_EVENTS.has(event)) {
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new VerifyCheckError(redact(`Malformed SSE '${event}' payload: expected JSON object.`));
    }
    if (event === 'delta' && typeof parsed.text !== 'string') {
      throw new VerifyCheckError("Malformed SSE 'delta' payload: expected string 'text'.");
    }
  }

  return { event, data: parsed };
}

async function requestBoundedSse(
  baseUrl,
  pathname,
  {
    token,
    body,
    requestTimeoutMs,
    sseIdleTimeoutMs,
    sseTotalTimeoutMs,
    maxSseBytes,
    maxSseBufferBytes,
    maxSseEvents,
    redact,
  },
) {
  const controller = new AbortController();
  const streamStartedAt = Date.now();
  let headerTimer = null;

  try {
    const fetchPromise = fetch(`${baseUrl}${pathname}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify(body),
      redirect: 'manual',
      signal: controller.signal,
    });
    const headerTimeoutPromise = new Promise((_, reject) => {
      headerTimer = setTimeout(() => {
        const err = new VerifyTimeoutError(`POST ${pathname} header timed out after ${requestTimeoutMs}ms.`);
        controller.abort(err);
        reject(err);
      }, requestTimeoutMs);
    });

    const res = await Promise.race([fetchPromise, headerTimeoutPromise]);
    clearTimeout(headerTimer);
    headerTimer = null;

    if (res.status !== 200) {
      const errText = await readBoundedText(res, {
        maxBytes: 65_536,
        timeoutMs: Math.min(requestTimeoutMs, 5_000),
        controller,
        redact,
      }).catch(() => '');
      let errCode = '';
      try {
        const parsedErr = errText ? JSON.parse(errText) : null;
        errCode = parsedErr?.error?.code ? ` (${parsedErr.error.code})` : '';
      } catch {
        errCode = '';
      }
      throw new VerifyCheckError(redact(`POST ${pathname} failed with HTTP ${res.status}${errCode}.`));
    }

    const contentType = (res.headers.get('content-type') ?? '').toLowerCase();
    if (!contentType.includes('text/event-stream')) {
      controller.abort();
      throw new VerifyCheckError(`POST ${pathname} returned unexpected Content-Type '${contentType || 'missing'}'.`);
    }
    if (!res.body) {
      throw new VerifyCheckError(`POST ${pathname} returned an empty SSE response body.`);
    }

    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let totalBytes = 0;
    const events = [];

    try {
      while (true) {
        const elapsedMs = Date.now() - streamStartedAt;
        const remainingTotalMs = sseTotalTimeoutMs - elapsedMs;
        if (remainingTotalMs <= 0) {
          throw new VerifyTimeoutError(`SSE stream exceeded total deadline of ${sseTotalTimeoutMs}ms.`);
        }
        const waitMs = Math.min(sseIdleTimeoutMs, remainingTotalMs);
        let readTimer = null;
        const readTimeoutPromise = new Promise((_, reject) => {
          readTimer = setTimeout(() => {
            const reason =
              waitMs === remainingTotalMs && remainingTotalMs < sseIdleTimeoutMs
                ? `SSE stream exceeded total deadline of ${sseTotalTimeoutMs}ms.`
                : `SSE stream stalled (no chunk received within ${sseIdleTimeoutMs}ms).`;
            const err = new VerifyTimeoutError(reason);
            controller.abort(err);
            reject(err);
          }, waitMs);
        });

        let chunkResult;
        try {
          chunkResult = await Promise.race([reader.read(), readTimeoutPromise]);
        } finally {
          if (readTimer) clearTimeout(readTimer);
        }

        const { value, done } = chunkResult;
        if (done) break;

        totalBytes += value.byteLength;
        if (totalBytes > maxSseBytes) {
          throw new VerifyCheckError(`SSE stream exceeded maximum size of ${maxSseBytes} bytes.`);
        }

        buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');
        if (buffer.length > maxSseBufferBytes) {
          throw new VerifyCheckError(
            `SSE frame buffer exceeded maximum size of ${maxSseBufferBytes} bytes without frame delimiter.`,
          );
        }

        while (true) {
          const idx = buffer.indexOf('\n\n');
          if (idx === -1) break;
          const rawChunk = buffer.slice(0, idx);
          buffer = buffer.slice(idx + 2);
          if (!rawChunk.trim()) continue;
          const parsedEvent = parseSseChunk(rawChunk, redact);
          if (parsedEvent) {
            events.push(parsedEvent);
            if (events.length > maxSseEvents) {
              throw new VerifyCheckError(`SSE stream exceeded maximum event count of ${maxSseEvents}.`);
            }
          }
        }
      }

      buffer += decoder.decode().replace(/\r\n/g, '\n');
      const trailingMeaningful = buffer
        .split('\n')
        .some((line) => line.trim() !== '' && !line.trim().startsWith(':'));
      if (trailingMeaningful) {
        throw new VerifyCheckError('Incomplete SSE frame: stream ended mid-frame without terminating delimiter.');
      }

      return events;
    } finally {
      try {
        await reader.cancel();
      } catch {
        // Ignore reader cancel errors
      }
      controller.abort();
    }
  } catch (err) {
    controller.abort();
    if (err instanceof VerifyTimeoutError || err instanceof VerifyCheckError) {
      throw err;
    }
    throw new VerifyCheckError(redact(`SSE request failed: ${err?.message ?? 'unknown error'}`));
  } finally {
    if (headerTimer) clearTimeout(headerTimer);
  }
}

function assertStreamSucceeded(events, label, redact) {
  const errEvent = events.find((e) => e.event === 'error');
  if (errEvent) {
    const code = errEvent.data?.code ?? 'UPSTREAM_ERROR';
    const msg = errEvent.data?.message ?? 'Stream returned error event.';
    throw new VerifyCheckError(redact(`${label} returned SSE error (${code}): ${msg}`));
  }
  const doneEvent = events.find((e) => e.event === 'done');
  if (!doneEvent) {
    throw new VerifyCheckError(`${label} ended cleanly at TCP level without a terminal 'done' SSE event.`);
  }
  const text = events
    .filter((e) => e.event === 'delta')
    .map((e) => e.data.text)
    .join('')
    .trim();
  if (!text) {
    throw new VerifyCheckError(`${label} emitted zero assistant text deltas.`);
  }
  return { text, doneEvent };
}

export async function verifyDeployedGateway({
  baseUrl,
  allowHttpLocal = false,
  preferredModel = (process.env.SYPHER_LIVE_VERIFY_MODEL ?? '').trim(),
  userA: explicitUserA = undefined,
  userB: explicitUserB = undefined,
  allowEphemeralRegister = process.env.SYPHER_ALLOW_EPHEMERAL_REGISTER === 'true',
  requestTimeoutMs = parsePositiveInt(process.env.SYPHER_VERIFY_REQUEST_TIMEOUT_MS, DEFAULT_REQUEST_TIMEOUT_MS),
  sseIdleTimeoutMs = parsePositiveInt(process.env.SYPHER_VERIFY_SSE_IDLE_TIMEOUT_MS, DEFAULT_SSE_IDLE_TIMEOUT_MS),
  sseTotalTimeoutMs = parsePositiveInt(process.env.SYPHER_VERIFY_SSE_TOTAL_TIMEOUT_MS, DEFAULT_SSE_TOTAL_TIMEOUT_MS),
  maxJsonBytes = parsePositiveInt(process.env.SYPHER_VERIFY_MAX_JSON_BYTES, DEFAULT_MAX_JSON_BYTES),
  maxSseBytes = parsePositiveInt(process.env.SYPHER_VERIFY_MAX_SSE_BYTES, DEFAULT_MAX_SSE_BYTES),
  maxSseBufferBytes = parsePositiveInt(process.env.SYPHER_VERIFY_MAX_SSE_BUFFER_BYTES, DEFAULT_MAX_SSE_BUFFER_BYTES),
  maxSseEvents = parsePositiveInt(process.env.SYPHER_VERIFY_MAX_SSE_EVENTS, DEFAULT_MAX_SSE_EVENTS),
  log = (msg) => console.log(msg),
} = {}) {
  const target = validateTargetUrl(baseUrl, { allowHttpLocal });
  const { addSecret, redact } = createRedactor();
  const safeLog = (msg) => log(redact(msg));

  const results = [];
  const record = (id, status, detail) => {
    const cleanDetail = redact(detail);
    results.push({ id, status, detail: cleanDetail });
    safeLog(`[sypher-verify] ${id}: ${status} — ${cleanDetail}`);
  };

  let resolvedUserACreds = null;
  let resolvedUserBCreds = null;
  try {
    resolvedUserACreds = resolveUserCredentials(explicitUserA, 'A');
    resolvedUserBCreds = resolveUserCredentials(explicitUserB, 'B');
    if (resolvedUserACreds) addSecret(resolvedUserACreds.password);
    if (resolvedUserBCreds) addSecret(resolvedUserBCreds.password);
  } catch (err) {
    record('CONFIG', 'FAIL', err.message);
    return {
      target,
      status: 'FAIL',
      results,
      readiness: { databaseOk: false, inferenceReady: false, configuredProviders: [], realUpstreamVerified: false },
      cleanup: { ok: true, guestRevoked: false, conversationsDeleted: 0, userSessionsRevoked: 0, errors: [] },
    };
  }

  const reqOpts = { timeoutMs: requestTimeoutMs, maxJsonBytes, redact };
  const sseOpts = {
    requestTimeoutMs,
    sseIdleTimeoutMs,
    sseTotalTimeoutMs,
    maxSseBytes,
    maxSseBufferBytes,
    maxSseEvents,
    redact,
  };

  const readiness = {
    databaseOk: false,
    inferenceReady: false,
    configuredProviders: [],
    realUpstreamVerified: false,
  };

  const cleanupState = {
    guestToken: null,
    guestRevoked: false,
    guestRevocationVerified: false,
    activeUsers: [], // { label, token, revoked }
    conversations: [], // { convId, token, deleted }
  };

  let blockedStatus = null;
  let cleanupPromise = null;

  async function runCleanup() {
    if (cleanupPromise) return cleanupPromise;
    cleanupPromise = (async () => {
      const errors = [];
      let conversationsDeleted = 0;
      let userSessionsRevoked = 0;

      for (const entry of cleanupState.conversations) {
        if (entry.deleted) continue;
        try {
          const delRes = await requestJson(target, `/v1/conversations/${encodeURIComponent(entry.convId)}`, {
            method: 'DELETE',
            token: entry.token,
            ...reqOpts,
          });
          if (delRes.status === 200 || delRes.status === 404) {
            entry.deleted = true;
            if (delRes.status === 200) conversationsDeleted += 1;
          } else {
            errors.push(redact(`Failed deleting probe conversation: HTTP ${delRes.status}.`));
          }
        } catch (err) {
          errors.push(redact(`Failed deleting probe conversation: ${err.message}`));
        }
      }

      for (const sess of cleanupState.activeUsers) {
        if (sess.revoked) continue;
        try {
          const outRes = await requestJson(target, '/v1/auth/logout', {
            method: 'POST',
            token: sess.token,
            body: {},
            ...reqOpts,
          });
          if (outRes.status === 200 || outRes.status === 401) {
            sess.revoked = true;
            if (outRes.status === 200) {
              userSessionsRevoked += 1;
              const checkSession = await requestJson(target, '/v1/auth/session', {
                token: sess.token,
                ...reqOpts,
              });
              if (checkSession.status !== 401) {
                errors.push(redact(`${sess.label} session still accepted after logout: HTTP ${checkSession.status}.`));
              }
            }
          } else {
            errors.push(redact(`Failed revoking ${sess.label} session: HTTP ${outRes.status}.`));
          }
        } catch (err) {
          errors.push(redact(`Failed revoking ${sess.label} session: ${err.message}`));
        }
      }

      if (cleanupState.guestToken) {
        try {
          const guestLogout = await requestJson(target, '/v1/auth/logout', {
            method: 'POST',
            token: cleanupState.guestToken,
            body: {},
            ...reqOpts,
          });
          if (guestLogout.status === 200) {
            cleanupState.guestRevoked = true;
            const postGuest = await requestJson(target, '/v1/auth/session', {
              token: cleanupState.guestToken,
              ...reqOpts,
            });
            if (postGuest.status === 401) {
              cleanupState.guestRevocationVerified = true;
            } else {
              errors.push(redact(`Guest session still accepted after logout: HTTP ${postGuest.status}.`));
            }
          } else {
            errors.push(redact(`Guest session logout returned HTTP ${guestLogout.status}.`));
          }
        } catch (err) {
          errors.push(redact(`Guest session cleanup failed: ${err.message}`));
        }
      }

      const summary = {
        ok: errors.length === 0,
        guestRevoked: cleanupState.guestRevoked,
        guestRevocationVerified: cleanupState.guestRevocationVerified,
        conversationsDeleted,
        userSessionsRevoked,
        errors,
      };

      if (
        cleanupState.guestToken ||
        cleanupState.conversations.length > 0 ||
        cleanupState.activeUsers.length > 0
      ) {
        if (summary.ok) {
          record(
            'CLEANUP_AND_GUEST_REVOCATION',
            'PASS',
            `guestRevoked=${summary.guestRevoked} (verified401=${summary.guestRevocationVerified}), conversationsDeleted=${conversationsDeleted}, userSessionsRevoked=${userSessionsRevoked}`,
          );
        } else {
          record('CLEANUP_AND_GUEST_REVOCATION', 'FAIL', summary.errors.join(' | '));
        }
      }

      return summary;
    })();
    return cleanupPromise;
  }

  async function finalizeResult() {
    const cleanup = await runCleanup();
    const checksPassed = results.filter((r) => r.status === 'PASS').length;
    const checksBlocked = results.filter((r) => r.status === 'BLOCKED').length;
    const checksFailed = results.filter((r) => r.status === 'FAIL').length;

    let status;
    if (checksFailed > 0 || !cleanup.ok) {
      status = 'FAIL';
    } else if (blockedStatus) {
      status = blockedStatus;
    } else if (checksBlocked > 0) {
      status = 'PARTIAL_PASS';
    } else {
      status = 'PASS';
    }

    return {
      target,
      status,
      readiness,
      counts: { passed: checksPassed, blocked: checksBlocked, failed: checksFailed },
      results,
      cleanup,
    };
  }

  try {
    // A. Health & Readiness (strictly separate database readiness vs inference availability)
    let healthJson = null;
    try {
      const health = await requestJson(target, '/health', reqOpts);
      if (health.status !== 200) {
        throw new VerifyCheckError(`Expected /health HTTP 200, got ${health.status}.`);
      }
      if (health.json?.status !== 'ok') {
        throw new VerifyCheckError(`Expected /health status='ok', got '${health.json?.status}'.`);
      }
      if (health.json?.database?.ok !== true) {
        throw new VerifyCheckError('Expected /health database.ok=true.');
      }
      if (typeof health.json?.inferenceReady !== 'boolean') {
        throw new VerifyCheckError('Expected boolean inferenceReady field on /health.');
      }

      const ready = await requestJson(target, '/ready', reqOpts);
      if (ready.status !== 200 || ready.json?.status !== 'ok' || ready.json?.database?.ok !== true) {
        throw new VerifyCheckError(`Expected /ready healthy HTTP 200, got ${ready.status}.`);
      }
      if (typeof ready.json?.inferenceReady !== 'boolean') {
        throw new VerifyCheckError('Expected boolean inferenceReady field on /ready.');
      }
      if (ready.json.inferenceReady !== health.json.inferenceReady) {
        throw new VerifyCheckError(
          `Inconsistent inferenceReady between /health (${health.json.inferenceReady}) and /ready (${ready.json.inferenceReady}).`,
        );
      }

      healthJson = health.json;
      readiness.databaseOk = true;
      readiness.inferenceReady = health.json.inferenceReady;
      readiness.configuredProviders = Array.isArray(health.json.configuredProviders)
        ? [...health.json.configuredProviders]
        : [];

      const inferenceSummary = !readiness.configuredProviders.length
        ? 'inferenceReady=false (no upstream providers configured)'
        : readiness.inferenceReady
          ? 'inferenceReady=true (config/cooldown check only; real provider response not yet verified)'
          : 'inferenceReady=false (configured providers currently in cooldown/unavailable)';

      record(
        'A_HEALTH_READINESS',
        'PASS',
        `databaseOk=true, ${inferenceSummary}, billingMode=${health.json.billingMode}, driver=${health.json.storageDriver}, providers=${
          readiness.configuredProviders.join(',') || 'none'
        }`,
      );
    } catch (err) {
      record('A_HEALTH_READINESS', 'FAIL', err.message);
      return await finalizeResult();
    }

    if (readiness.configuredProviders.length === 0) {
      if (readiness.inferenceReady) {
        record(
          'B_MODEL_DISCOVERY',
          'FAIL',
          'Readiness inconsistency: configuredProviders is empty yet inferenceReady=true.',
        );
      } else {
        blockedStatus = 'BLOCKED_NO_PROVIDERS';
        record(
          'B_MODEL_DISCOVERY',
          'BLOCKED',
          'Database is healthy (databaseOk=true), but configuredProviders is empty and inferenceReady=false.',
        );
      }
      return await finalizeResult();
    }

    // Issue guest session for Checks B & C (revoked in finally!)
    let guestToken = null;
    let chosen = null;
    try {
      const guest = await requestJson(target, '/v1/auth/guest', {
        method: 'POST',
        body: {},
        ...reqOpts,
      });
      if (guest.status !== 201 || !guest.json?.accessToken) {
        throw new VerifyCheckError(`Guest auth failed with HTTP ${guest.status}.`);
      }
      guestToken = guest.json.accessToken;
      addSecret(guestToken);
      addSecret(guest.json.refreshToken);
      cleanupState.guestToken = guestToken;

      const modelsRes = await requestJson(target, '/v1/models?refresh=true', {
        token: guestToken,
        ...reqOpts,
      });
      if (modelsRes.status !== 200 || !modelsRes.json) {
        throw new VerifyCheckError(`/v1/models failed with HTTP ${modelsRes.status}.`);
      }

      const models = Array.isArray(modelsRes.json.models) ? modelsRes.json.models : [];
      const availableModels = models.filter((m) => m.availabilityState === 'available');

      // Consistency check between /health inferenceReady and live /v1/models discovery
      if (healthJson.inferenceReady && (modelsRes.json.status === 'error' || availableModels.length === 0)) {
        throw new VerifyCheckError(
          `Readiness mismatch: /health reported inferenceReady=true, but /v1/models?refresh=true returned status=${modelsRes.json.status} with ${availableModels.length} available models (total=${models.length}).`,
        );
      }
      if (!healthJson.inferenceReady && modelsRes.json.status === 'ready' && availableModels.length > 0) {
        throw new VerifyCheckError(
          `Readiness mismatch: /health reported inferenceReady=false while /v1/models?refresh=true returned ${availableModels.length} available models.`,
        );
      }

      if (models.length === 0 || availableModels.length === 0) {
        blockedStatus = 'BLOCKED_NO_MODELS';
        record(
          'B_MODEL_DISCOVERY',
          'BLOCKED',
          `Consistent with inferenceReady=${healthJson.inferenceReady}: /v1/models returned status=${modelsRes.json.status} with 0 available models.`,
        );
        return await finalizeResult();
      }

      if (healthJson.billingMode === 'FREE_ONLY' && !models.every((m) => m.billingTier === 'free')) {
        throw new VerifyCheckError('FREE_ONLY gateway exposed a non-free model in /v1/models.');
      }

      chosen =
        (preferredModel ? availableModels.find((m) => m.id === preferredModel) : null) ??
        availableModels[0];

      record(
        'B_MODEL_DISCOVERY',
        'PASS',
        `inferenceReady=${healthJson.inferenceReady} consistent with discovery: status=${modelsRes.json.status}, models=${models.length}, selected=${chosen.id}`,
      );
    } catch (err) {
      record('B_MODEL_DISCOVERY', 'FAIL', err.message);
      return await finalizeResult();
    }

    // C. Guest billing safeguards + bounded real FREE_ONLY chat stream
    try {
      const guestConvBlocked = await requestJson(target, '/v1/conversations', {
        method: 'POST',
        token: guestToken,
        body: { title: 'Blocked Guest Chat' },
        ...reqOpts,
      });
      if (guestConvBlocked.status !== 403 || guestConvBlocked.json?.error?.code !== 'GUEST_NOT_ALLOWED') {
        throw new VerifyCheckError(
          `Expected 403 GUEST_NOT_ALLOWED for guest /v1/conversations, got HTTP ${guestConvBlocked.status}.`,
        );
      }

      if (healthJson.billingMode === 'FREE_ONLY') {
        const paidBlocked = await requestJson(target, '/v1/chat/stream', {
          method: 'POST',
          token: guestToken,
          body: { modelId: 'openai/gpt-4o', messages: [{ role: 'user', content: 'ping' }] },
          ...reqOpts,
        });
        if (paidBlocked.status !== 403 || paidBlocked.json?.error?.code !== 'BILLING_GUARD_BLOCKED') {
          throw new VerifyCheckError(
            `Expected 403 BILLING_GUARD_BLOCKED for paid model openai/gpt-4o, got HTTP ${paidBlocked.status}.`,
          );
        }
      }

      const guestEvents = await requestBoundedSse(target, '/v1/chat/stream', {
        token: guestToken,
        body: {
          modelId: chosen.id,
          messages: [{ role: 'user', content: 'Reply with the single word OK.' }],
        },
        ...sseOpts,
      });
      const { doneEvent } = assertStreamSucceeded(guestEvents, 'Guest stream', redact);
      readiness.realUpstreamVerified = true;
      record(
        'C_GUEST_STREAM_AND_GUARDS',
        'PASS',
        `source=${doneEvent.data.sourceId}, billingTier=${doneEvent.data.billingTier}, usedToday=${doneEvent.data.quota?.requestsUsedToday}`,
      );
    } catch (err) {
      record('C_GUEST_STREAM_AND_GUARDS', 'FAIL', err.message);
      return await finalizeResult();
    }

    // D, E, F, G. Registered-user persistence & cross-user isolation
    // Default behavior: require pre-provisioned test credentials via env vars / options (POST /v1/auth/login)
    // Never create permanent test users unless allowEphemeralRegister=true is explicitly opted in.
    const canRunUserA = Boolean(resolvedUserACreds) || allowEphemeralRegister;
    const canRunUserB = Boolean(resolvedUserBCreds) || allowEphemeralRegister;

    if (!canRunUserA) {
      record(
        'D_E_F_REGISTERED_PERSISTED_STREAM',
        'BLOCKED',
        'Skipped to avoid creating permanent accounts: supply pre-provisioned SYPHER_TEST_USER_A_* / SYPHER_TEST_USER_B_* login credentials or explicitly set allowEphemeralRegister=true.',
      );
      record(
        'G_ISOLATION_AND_REVOCATION',
        'BLOCKED',
        'Skipped because pre-provisioned registered test accounts are not configured and ephemeral registration is disabled by default.',
      );
      return await finalizeResult();
    }

    let userASession = null;
    let convId = null;
    let usedEphemeralA = false;
    try {
      if (resolvedUserACreds) {
        const loginA = await requestJson(target, '/v1/auth/login', {
          method: 'POST',
          body: { username: resolvedUserACreds.username, password: resolvedUserACreds.password },
          ...reqOpts,
        });
        if (loginA.status !== 200 || !loginA.json?.accessToken) {
          throw new VerifyCheckError(`Pre-provisioned User A login failed with HTTP ${loginA.status}.`);
        }
        userASession = { label: 'UserA', token: loginA.json.accessToken, revoked: false };
      } else {
        usedEphemeralA = true;
        const suffix = crypto.randomBytes(6).toString('hex');
        const ephPass = `ProbeA!${crypto.randomBytes(12).toString('hex')}`;
        addSecret(ephPass);
        const regA = await requestJson(target, '/v1/auth/register', {
          method: 'POST',
          body: { username: `probe_a_${suffix}`, password: ephPass },
          ...reqOpts,
        });
        if (regA.status !== 201 || !regA.json?.accessToken) {
          throw new VerifyCheckError(`Opt-in ephemeral User A register failed with HTTP ${regA.status}.`);
        }
        userASession = { label: 'UserA', token: regA.json.accessToken, revoked: false };
      }
      addSecret(userASession.token);
      cleanupState.activeUsers.push(userASession);

      const convCreate = await requestJson(target, '/v1/conversations', {
        method: 'POST',
        token: userASession.token,
        body: { title: 'Phase 11 Probe Conversation', activeModelId: chosen.id },
        ...reqOpts,
      });
      if (convCreate.status !== 201 || !convCreate.json?.conversation?.id) {
        throw new VerifyCheckError(`POST /v1/conversations failed with HTTP ${convCreate.status}.`);
      }
      convId = convCreate.json.conversation.id;
      cleanupState.conversations.push({ convId, token: userASession.token, deleted: false });

      const userEvents = await requestBoundedSse(target, '/v1/chat/stream', {
        token: userASession.token,
        body: {
          modelId: chosen.id,
          conversationId: convId,
          userMessageId: crypto.randomUUID(),
          assistantMessageId: crypto.randomUUID(),
          messages: [{ role: 'user', content: 'Reply with the single word OK.' }],
        },
        ...sseOpts,
      });
      assertStreamSucceeded(userEvents, 'Registered user stream', redact);
      readiness.realUpstreamVerified = true;

      const persisted = await requestJson(target, `/v1/conversations/${encodeURIComponent(convId)}/messages`, {
        token: userASession.token,
        ...reqOpts,
      });
      if (persisted.status !== 200 || !Array.isArray(persisted.json?.messages) || persisted.json.messages.length !== 2) {
        throw new VerifyCheckError(
          `Expected 2 persisted messages after streamed turn, got HTTP ${persisted.status} with count=${persisted.json?.messages?.length ?? 'null'}.`,
        );
      }

      const authNote = usedEphemeralA
        ? 'opt-in ephemeral registration (note: user account persists because no public delete-account route exists; probe conversation deleted)'
        : 'pre-provisioned login';
      record(
        'D_E_F_REGISTERED_PERSISTED_STREAM',
        'PASS',
        `${authNote}; persistedMessages=${persisted.json.messages.length}, model=${chosen.id}`,
      );
    } catch (err) {
      record('D_E_F_REGISTERED_PERSISTED_STREAM', 'FAIL', err.message);
      return await finalizeResult();
    }

    if (!canRunUserB) {
      record(
        'G_ISOLATION_AND_REVOCATION',
        'BLOCKED',
        'Skipped User B cross-user isolation check: SYPHER_TEST_USER_B_* credentials not supplied and allowEphemeralRegister is false.',
      );
      return await finalizeResult();
    }

    try {
      let userBSession = null;
      if (resolvedUserBCreds) {
        const loginB = await requestJson(target, '/v1/auth/login', {
          method: 'POST',
          body: { username: resolvedUserBCreds.username, password: resolvedUserBCreds.password },
          ...reqOpts,
        });
        if (loginB.status !== 200 || !loginB.json?.accessToken) {
          throw new VerifyCheckError(`Pre-provisioned User B login failed with HTTP ${loginB.status}.`);
        }
        userBSession = { label: 'UserB', token: loginB.json.accessToken, revoked: false };
      } else {
        const suffix = crypto.randomBytes(6).toString('hex');
        const ephPassB = `ProbeB!${crypto.randomBytes(12).toString('hex')}`;
        addSecret(ephPassB);
        const regB = await requestJson(target, '/v1/auth/register', {
          method: 'POST',
          body: { username: `probe_b_${suffix}`, password: ephPassB },
          ...reqOpts,
        });
        if (regB.status !== 201 || !regB.json?.accessToken) {
          throw new VerifyCheckError(`Opt-in ephemeral User B register failed with HTTP ${regB.status}.`);
        }
        userBSession = { label: 'UserB', token: regB.json.accessToken, revoked: false };
      }
      addSecret(userBSession.token);
      cleanupState.activeUsers.push(userBSession);

      const bobRead = await requestJson(target, `/v1/conversations/${encodeURIComponent(convId)}/messages`, {
        token: userBSession.token,
        ...reqOpts,
      });
      if (bobRead.status !== 404) {
        throw new VerifyCheckError(`Expected 404 for cross-user conversation read, got HTTP ${bobRead.status}.`);
      }

      const bobStreamHijack = await requestJson(target, '/v1/chat/stream', {
        method: 'POST',
        token: userBSession.token,
        body: { modelId: chosen.id, conversationId: convId, messages: [{ role: 'user', content: 'hijack' }] },
        ...reqOpts,
      });
      if (bobStreamHijack.status !== 404) {
        throw new VerifyCheckError(`Expected 404 for cross-user stream hijack, got HTTP ${bobStreamHijack.status}.`);
      }

      const logoutB = await requestJson(target, '/v1/auth/logout', {
        method: 'POST',
        token: userBSession.token,
        body: {},
        ...reqOpts,
      });
      if (logoutB.status !== 200) {
        throw new VerifyCheckError(`User B logout failed with HTTP ${logoutB.status}.`);
      }
      userBSession.revoked = true;

      const postLogoutB = await requestJson(target, '/v1/auth/session', {
        token: userBSession.token,
        ...reqOpts,
      });
      if (postLogoutB.status !== 401) {
        throw new VerifyCheckError(`Expected 401 after User B logout, got HTTP ${postLogoutB.status}.`);
      }

      record('G_ISOLATION_AND_REVOCATION', 'PASS', 'Cross-user reads/streams returned 404; User B logout revoked session (401).');
    } catch (err) {
      record('G_ISOLATION_AND_REVOCATION', 'FAIL', err.message);
    }

    return await finalizeResult();
  } finally {
    // Cleanup guarantee: delete created probe conversations, logout user sessions, and revoke guest session
    // Executed on every path (success, blocked, or failure).
    await runCleanup();
  }
}

const isCli = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (isCli) {
  const args = new Set(process.argv.slice(2));
  const targetUrl = (process.env.SYPHER_CLOUD_URL ?? '').trim();
  if (!targetUrl) {
    console.log(
      '[sypher-verify] BLOCKED: SYPHER_CLOUD_URL is not set. Export SYPHER_CLOUD_URL=https://your-gateway.example.com and rerun.',
    );
    process.exit(args.has('--require-live') || args.has('--require-all') ? 1 : 0);
  }
  try {
    const summary = await verifyDeployedGateway({
      baseUrl: targetUrl,
      allowHttpLocal: args.has('--allow-http-local'),
      allowEphemeralRegister:
        args.has('--allow-ephemeral-register') || process.env.SYPHER_ALLOW_EPHEMERAL_REGISTER === 'true',
    });
    console.log(
      `[sypher-verify] SUMMARY: status=${summary.status} passed=${summary.counts.passed} blocked=${summary.counts.blocked} failed=${summary.counts.failed} databaseOk=${summary.readiness.databaseOk} inferenceReady=${summary.readiness.inferenceReady} realUpstreamVerified=${summary.readiness.realUpstreamVerified}`,
    );
    if (summary.status === 'FAIL') {
      process.exit(1);
    }
    if ((args.has('--require-live') && (summary.status === 'BLOCKED_NO_PROVIDERS' || summary.status === 'BLOCKED_NO_MODELS')) ||
        (args.has('--require-all') && summary.status !== 'PASS')) {
      process.exit(1);
    }
  } catch (err) {
    const cliRedactor = createRedactor();
    cliRedactor.addSecret(process.env.SYPHER_TEST_USER_A_PASSWORD ?? '');
    cliRedactor.addSecret(process.env.SYPHER_TEST_USER_B_PASSWORD ?? '');
    console.error(`[sypher-verify] FAIL: ${cliRedactor.redact(err?.message ?? 'Unexpected verification failure.')}`);
    process.exit(1);
  }
}
