import { sanitizeMessage } from '../security/sanitize.mjs';
import { assertDispatchEligible, BillingGuardError } from './billingGuard.mjs';

export class UpstreamGatewayError extends Error {
  constructor(code, message, { status = null, retryable = false, headers = null, limitSource = null } = {}) {
    super(message);
    this.name = 'UpstreamGatewayError';
    this.code = code;
    this.status = status;
    this.retryable = retryable;
    this.headers = headers;
    this.limitSource = limitSource;
  }
}

async function* iterateSseFrames(body, abortSignal) {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let eventName = null;
  let dataLines = [];

  try {
    while (true) {
      if (abortSignal?.aborted) {
        break;
      }
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });

      while (true) {
        const nlIdx = buffer.indexOf('\n');
        if (nlIdx === -1) break;
        let line = buffer.slice(0, nlIdx);
        buffer = buffer.slice(nlIdx + 1);
        if (line.endsWith('\r')) {
          line = line.slice(0, -1);
        }

        if (line === '') {
          if (dataLines.length > 0 || eventName !== null) {
            yield { event: eventName, data: dataLines.join('\n') };
            eventName = null;
            dataLines = [];
          }
          continue;
        }
        if (line.startsWith(':')) continue;

        const colonIdx = line.indexOf(':');
        const field = colonIdx === -1 ? line : line.slice(0, colonIdx);
        let valuePart = colonIdx === -1 ? '' : line.slice(colonIdx + 1);
        if (valuePart.startsWith(' ')) valuePart = valuePart.slice(1);

        if (field === 'event') {
          eventName = valuePart;
        } else if (field === 'data') {
          dataLines.push(valuePart);
        }
      }
    }

    buffer += decoder.decode();
    if (buffer.trim()) {
      for (const rawLine of buffer.split(/\r?\n/)) {
        const line = rawLine.trim();
        if (!line || line.startsWith(':')) continue;
        if (line.startsWith('data:')) {
          dataLines.push(line.slice(5).trimStart());
        }
      }
    }
    if (dataLines.length > 0 || eventName !== null) {
      yield { event: eventName, data: dataLines.join('\n') };
    }
  } finally {
    try {
      await reader.cancel();
    } catch {
      // Ignore reader cancel cleanup errors
    }
  }
}

async function* readSseFramesSafely(streamCtx, clientSignal, knownSecrets) {
  try {
    yield* iterateSseFrames(streamCtx.response.body, streamCtx.signal);
  } catch (err) {
    if (err instanceof UpstreamGatewayError) throw err;
    if (clientSignal?.aborted) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client aborted stream.', {
        retryable: false,
      });
    }
    const timedOutType = streamCtx.getTimedOutType();
    if (timedOutType) {
      throw new UpstreamGatewayError(timedOutType, 'Upstream stream timed out.', {
        retryable: true,
        headers: streamCtx.response.headers,
      });
    }
    throw new UpstreamGatewayError(
      'UPSTREAM_NETWORK_ERROR',
      sanitizeMessage(err?.message ?? 'Upstream stream connection failed.', knownSecrets),
      {
        retryable: true,
        headers: streamCtx.response.headers,
      },
    );
  }
}

function mapHttpStatusToError(status, rawBody, knownSecrets, headers = null) {
  let extracted = '';
  let limitSource = null;
  let parsedJson = null;

  try {
    parsedJson = JSON.parse(rawBody);
    extracted =
      parsedJson?.error?.message ??
      parsedJson?.errors?.[0]?.message ??
      parsedJson?.message ??
      '';
    limitSource =
      parsedJson?.error?.metadata?.limit_source ??
      parsedJson?.limit_source ??
      null;
  } catch {
    extracted = rawBody;
  }
  const clean = sanitizeMessage(extracted || `Upstream returned HTTP ${status}.`, knownSecrets);

  if (status === 401 || status === 403) {
    return new UpstreamGatewayError('UPSTREAM_AUTH_ERROR', clean, {
      status,
      retryable: false,
      headers,
      limitSource,
    });
  }
  if (status === 402) {
    return new UpstreamGatewayError('UPSTREAM_BILLING_REQUIRED', clean, {
      status,
      retryable: false,
      headers,
      limitSource,
    });
  }
  if (status === 429) {
    return new UpstreamGatewayError('UPSTREAM_RATE_LIMITED', clean, {
      status,
      retryable: true,
      headers,
      limitSource,
    });
  }
  if (status >= 500) {
    return new UpstreamGatewayError('UPSTREAM_UNAVAILABLE', clean, {
      status,
      retryable: true,
      headers,
      limitSource,
    });
  }
  return new UpstreamGatewayError('UPSTREAM_REJECTED', clean, {
    status,
    retryable: false,
    headers,
    limitSource,
  });
}

function combineSystemDirective(messages, systemDirective) {
  const systemParts = [];
  if (systemDirective && systemDirective.trim()) {
    systemParts.push(systemDirective.trim());
  }
  const conversationMessages = [];
  for (const msg of messages) {
    if (msg.role === 'system') {
      if (msg.content?.trim()) systemParts.push(msg.content.trim());
    } else {
      conversationMessages.push(msg);
    }
  }
  return {
    systemPrompt: systemParts.length > 0 ? systemParts.join('\n\n') : null,
    conversationMessages,
  };
}

function buildOpenAiMessages(messages, systemDirective) {
  const { systemPrompt, conversationMessages } = combineSystemDirective(messages, systemDirective);
  const out = [];
  if (systemPrompt) {
    out.push({ role: 'system', content: systemPrompt });
  }
  for (const m of conversationMessages) {
    out.push({ role: m.role, content: m.content });
  }
  return out;
}

async function fetchUpstreamStream({ url, headers, body, config, clientSignal, knownSecrets }) {
  const combinedController = new AbortController();
  let timedOutType = null;

  const onClientAbort = () => combinedController.abort();
  if (clientSignal) {
    if (clientSignal.aborted) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client aborted stream.', { retryable: false });
    }
    clientSignal.addEventListener('abort', onClientAbort, { once: true });
  }

  const firstByteTimer = setTimeout(() => {
    timedOutType = 'UPSTREAM_TIMEOUT';
    combinedController.abort();
  }, config.limits.upstreamFirstByteTimeoutMs);

  const totalTimer = setTimeout(() => {
    timedOutType = 'UPSTREAM_STREAM_TIMEOUT';
    combinedController.abort();
  }, config.limits.upstreamStreamTimeoutMs);

  let response;
  try {
    response = await fetch(url, {
      method: 'POST',
      headers,
      body: JSON.stringify(body),
      signal: combinedController.signal,
      redirect: 'manual',
    });
    if (response.status >= 300 && response.status < 400) {
      clearTimeout(firstByteTimer);
      clearTimeout(totalTimer);
      if (clientSignal) clientSignal.removeEventListener('abort', onClientAbort);
      throw new UpstreamGatewayError('UPSTREAM_REDIRECT_BLOCKED', 'Upstream HTTP redirect rejected.', {
        retryable: false,
      });
    }
  } catch (err) {
    if (err instanceof UpstreamGatewayError) throw err;
    clearTimeout(firstByteTimer);
    clearTimeout(totalTimer);
    if (clientSignal) clientSignal.removeEventListener('abort', onClientAbort);

    if (clientSignal?.aborted) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client aborted stream.', { retryable: false });
    }
    if (timedOutType) {
      throw new UpstreamGatewayError(timedOutType, 'Upstream provider timed out before responding.', {
        retryable: true,
      });
    }
    if (err?.cause?.code === 'ERR_FETCH_REDIRECT' || String(err?.message).includes('redirect')) {
      throw new UpstreamGatewayError('UPSTREAM_REDIRECT_BLOCKED', 'Upstream HTTP redirect rejected.', {
        retryable: false,
      });
    }
    throw new UpstreamGatewayError(
      'UPSTREAM_NETWORK_ERROR',
      sanitizeMessage(err?.message ?? 'Upstream connection failed.', knownSecrets),
      { retryable: true },
    );
  }

  clearTimeout(firstByteTimer);

  if (!response.ok) {
    clearTimeout(totalTimer);
    if (clientSignal) clientSignal.removeEventListener('abort', onClientAbort);
    const errBody = await response.text().catch(() => '');
    throw mapHttpStatusToError(response.status, errBody, knownSecrets, response.headers);
  }

  if (!response.body) {
    clearTimeout(totalTimer);
    if (clientSignal) clientSignal.removeEventListener('abort', onClientAbort);
    throw new UpstreamGatewayError('UPSTREAM_EMPTY_BODY', 'Upstream returned an empty stream body.', {
      retryable: true,
      headers: response.headers,
    });
  }

  return {
    response,
    cleanup() {
      clearTimeout(totalTimer);
      if (clientSignal) clientSignal.removeEventListener('abort', onClientAbort);
    },
    getTimedOutType: () => timedOutType,
    signal: combinedController.signal,
  };
}

async function streamAnthropicChat({ cfg, modelId, messages, systemDirective, config, clientSignal, knownSecrets, onReady, onDelta }) {
  const { systemPrompt, conversationMessages } = combineSystemDirective(messages, systemDirective);
  const body = {
    model: modelId,
    max_tokens: 4096,
    stream: true,
    messages: conversationMessages.map((m) => ({
      role: m.role === 'assistant' ? 'assistant' : 'user',
      content: m.content,
    })),
  };
  if (systemPrompt) {
    body.system = systemPrompt;
  }

  const streamCtx = await fetchUpstreamStream({
    url: `${cfg.baseUrl}/v1/messages`,
    headers: {
      'Content-Type': 'application/json',
      'x-api-key': cfg.apiKey,
      'anthropic-version': '2023-06-01',
    },
    body,
    config,
    clientSignal,
    knownSecrets,
  });

  let inputTokens = null;
  let outputTokens = null;
  let finishReason = null;
  let readyNotified = false;
  let emittedText = false;

  const ensureReady = () => {
    if (!readyNotified) {
      readyNotified = true;
      onReady?.(streamCtx.response.headers);
    }
  };

  try {
    for await (const frame of readSseFramesSafely(streamCtx, clientSignal, knownSecrets)) {
      if (!frame.data || frame.data === '[DONE]') continue;
      let parsed;
      try {
        parsed = JSON.parse(frame.data);
      } catch {
        continue;
      }

      const type = parsed?.type ?? frame.event;
      if (type === 'message_start') {
        ensureReady();
        const u = parsed?.message?.usage;
        if (u) {
          const base = Number.isFinite(u.input_tokens) ? u.input_tokens : 0;
          const cacheCreate = Number.isFinite(u.cache_creation_input_tokens)
            ? u.cache_creation_input_tokens
            : 0;
          const cacheRead = Number.isFinite(u.cache_read_input_tokens) ? u.cache_read_input_tokens : 0;
          if (
            Number.isFinite(u.input_tokens) ||
            Number.isFinite(u.cache_creation_input_tokens) ||
            Number.isFinite(u.cache_read_input_tokens)
          ) {
            inputTokens = base + cacheCreate + cacheRead;
          }
        }
      } else if (type === 'content_block_delta') {
        const text = parsed?.delta?.text;
        if (typeof text === 'string' && text.length > 0) {
          ensureReady();
          emittedText = true;
          onDelta(text);
        }
      } else if (type === 'message_delta') {
        if (parsed?.delta?.stop_reason) finishReason = parsed.delta.stop_reason;
        const u = parsed?.usage;
        if (typeof u?.output_tokens === 'number') outputTokens = u.output_tokens;
      } else if (type === 'error') {
        const msg = parsed?.error?.message ?? 'Anthropic streaming error.';
        throw new UpstreamGatewayError('UPSTREAM_STREAM_ERROR', sanitizeMessage(msg, knownSecrets), {
          retryable: true,
          headers: streamCtx.response.headers,
        });
      }
    }

    if (clientSignal?.aborted) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client aborted stream.', { retryable: false });
    }
    if (streamCtx.getTimedOutType()) {
      throw new UpstreamGatewayError(streamCtx.getTimedOutType(), 'Upstream stream timed out.', {
        retryable: true,
      });
    }
    if (!emittedText) {
      throw new UpstreamGatewayError(
        'UPSTREAM_EMPTY_RESPONSE',
        'Upstream provider completed without returning any assistant text.',
        { status: 502, retryable: true, headers: streamCtx.response.headers },
      );
    }

    ensureReady();
    return {
      finishReason: finishReason ?? 'stop',
      headers: streamCtx.response.headers,
      usage:
        inputTokens !== null || outputTokens !== null
          ? {
              inputTokens,
              outputTokens,
              totalTokens:
                inputTokens !== null || outputTokens !== null
                  ? (inputTokens ?? 0) + (outputTokens ?? 0)
                  : null,
            }
          : null,
    };
  } finally {
    streamCtx.cleanup();
  }
}

async function streamGeminiChat({ cfg, modelId, messages, systemDirective, config, clientSignal, knownSecrets, onReady, onDelta }) {
  const { systemPrompt, conversationMessages } = combineSystemDirective(messages, systemDirective);
  const isGemma = modelId.toLowerCase().startsWith('gemma-');

  const contents = conversationMessages.map((m) => ({
    role: m.role === 'assistant' ? 'model' : 'user',
    parts: [{ text: m.content }],
  }));

  if (systemPrompt && isGemma) {
    const firstUserIdx = contents.findIndex((c) => c.role === 'user');
    if (firstUserIdx !== -1) {
      const firstText = contents[firstUserIdx].parts[0]?.text ?? '';
      contents[firstUserIdx] = {
        role: 'user',
        parts: [{ text: `${systemPrompt}\n\n${firstText}` }],
      };
    } else {
      contents.unshift({ role: 'user', parts: [{ text: systemPrompt }] });
    }
  }

  const body = { contents };
  if (systemPrompt && !isGemma) {
    body.systemInstruction = { parts: [{ text: systemPrompt }] };
  }

  const url = `${cfg.baseUrl}/v1beta/models/${encodeURIComponent(modelId)}:streamGenerateContent?alt=sse`;
  const streamCtx = await fetchUpstreamStream({
    url,
    headers: {
      'Content-Type': 'application/json',
      'x-goog-api-key': cfg.apiKey,
    },
    body,
    config,
    clientSignal,
    knownSecrets,
  });

  let usage = null;
  let finishReason = null;
  let readyNotified = false;
  let emittedText = false;

  const ensureReady = () => {
    if (!readyNotified) {
      readyNotified = true;
      onReady?.(streamCtx.response.headers);
    }
  };

  try {
    for await (const frame of readSseFramesSafely(streamCtx, clientSignal, knownSecrets)) {
      if (!frame.data || frame.data === '[DONE]') continue;
      let parsed;
      try {
        parsed = JSON.parse(frame.data);
      } catch {
        continue;
      }

      if (parsed?.error) {
        const status = Number.isInteger(parsed.error.code) ? parsed.error.code : null;
        if (status === 429) {
          throw new UpstreamGatewayError(
            'UPSTREAM_RATE_LIMITED',
            sanitizeMessage(parsed.error.message ?? 'Gemini rate limit exceeded.', knownSecrets),
            { status: 429, retryable: true, headers: streamCtx.response.headers },
          );
        }
        throw new UpstreamGatewayError(
          'UPSTREAM_STREAM_ERROR',
          sanitizeMessage(parsed.error.message ?? 'Gemini stream error.', knownSecrets),
          { status, retryable: true, headers: streamCtx.response.headers },
        );
      }

      const candidate = parsed?.candidates?.[0];
      if (candidate?.finishReason) {
        finishReason = candidate.finishReason;
      }
      if (candidate?.finishReason === 'SAFETY' && !candidate?.content?.parts?.length) {
        throw new UpstreamGatewayError('UPSTREAM_CONTENT_BLOCKED', 'Response blocked by Gemini safety policy.', {
          retryable: false,
          headers: streamCtx.response.headers,
        });
      }

      const parts = candidate?.content?.parts;
      if (Array.isArray(parts)) {
        for (const part of parts) {
          if (typeof part?.text === 'string' && part.text.length > 0) {
            ensureReady();
            emittedText = true;
            onDelta(part.text);
          }
        }
      }

      const um = parsed?.usageMetadata;
      if (um) {
        const inputTokens = typeof um.promptTokenCount === 'number' ? um.promptTokenCount : null;
        const outputTokens = typeof um.candidatesTokenCount === 'number' ? um.candidatesTokenCount : null;
        const totalTokens = typeof um.totalTokenCount === 'number' ? um.totalTokenCount : null;
        if (inputTokens !== null || outputTokens !== null || totalTokens !== null) {
          usage = { inputTokens, outputTokens, totalTokens };
        }
      }
    }

    if (clientSignal?.aborted) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client aborted stream.', { retryable: false });
    }
    if (streamCtx.getTimedOutType()) {
      throw new UpstreamGatewayError(streamCtx.getTimedOutType(), 'Upstream stream timed out.', {
        retryable: true,
      });
    }
    if (!emittedText) {
      throw new UpstreamGatewayError(
        'UPSTREAM_EMPTY_RESPONSE',
        'Upstream provider completed without returning any assistant text.',
        { status: 502, retryable: true, headers: streamCtx.response.headers },
      );
    }

    ensureReady();
    return {
      finishReason: finishReason ?? 'stop',
      headers: streamCtx.response.headers,
      usage,
    };
  } finally {
    streamCtx.cleanup();
  }
}

async function streamOpenAiCompatibleChat({
  sourceId,
  url,
  extraHeaders = {},
  apiKey,
  modelId,
  messages,
  systemDirective,
  includeStreamUsage = true,
  config,
  clientSignal,
  knownSecrets,
  onReady,
  onDelta,
}) {
  const body = {
    model: modelId,
    stream: true,
    messages: buildOpenAiMessages(messages, systemDirective),
  };
  if (includeStreamUsage) {
    body.stream_options = { include_usage: true };
  }

  const streamCtx = await fetchUpstreamStream({
    url,
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${apiKey}`,
      ...extraHeaders,
    },
    body,
    config,
    clientSignal,
    knownSecrets,
  });

  let usage = null;
  let finishReason = null;
  let readyNotified = false;
  let emittedText = false;

  const ensureReady = () => {
    if (!readyNotified) {
      readyNotified = true;
      onReady?.(streamCtx.response.headers);
    }
  };

  try {
    for await (const frame of readSseFramesSafely(streamCtx, clientSignal, knownSecrets)) {
      if (!frame.data || frame.data === '[DONE]') continue;
      let parsed;
      try {
        parsed = JSON.parse(frame.data);
      } catch {
        continue;
      }

      if (parsed?.error) {
        const errCode = Number.isInteger(parsed.error.code) ? parsed.error.code : null;
        const limitSource = parsed.error.metadata?.limit_source ?? null;
        const msg = sanitizeMessage(parsed.error.message ?? `${sourceId} stream error.`, knownSecrets);
        if (errCode === 402) {
          throw new UpstreamGatewayError('UPSTREAM_BILLING_REQUIRED', msg, {
            status: 402,
            retryable: false,
            headers: streamCtx.response.headers,
            limitSource,
          });
        }
        if (errCode === 429) {
          throw new UpstreamGatewayError('UPSTREAM_RATE_LIMITED', msg, {
            status: 429,
            retryable: true,
            headers: streamCtx.response.headers,
            limitSource,
          });
        }
        throw new UpstreamGatewayError('UPSTREAM_STREAM_ERROR', msg, {
          status: errCode,
          retryable: true,
          headers: streamCtx.response.headers,
          limitSource,
        });
      }

      const choice = parsed?.choices?.[0];
      if (choice?.finish_reason) {
        finishReason = choice.finish_reason;
      }
      const deltaText = choice?.delta?.content;
      if (typeof deltaText === 'string' && deltaText.length > 0) {
        ensureReady();
        emittedText = true;
        onDelta(deltaText);
      }

      const rawUsage = parsed?.usage ?? parsed?.x_groq?.usage;
      if (rawUsage) {
        const inputTokens = typeof rawUsage.prompt_tokens === 'number' ? rawUsage.prompt_tokens : null;
        const outputTokens =
          typeof rawUsage.completion_tokens === 'number' ? rawUsage.completion_tokens : null;
        const totalTokens = typeof rawUsage.total_tokens === 'number' ? rawUsage.total_tokens : null;
        if (inputTokens !== null || outputTokens !== null || totalTokens !== null) {
          usage = { inputTokens, outputTokens, totalTokens };
        }
      }
    }

    if (clientSignal?.aborted) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client aborted stream.', { retryable: false });
    }
    if (streamCtx.getTimedOutType()) {
      throw new UpstreamGatewayError(streamCtx.getTimedOutType(), 'Upstream stream timed out.', {
        retryable: true,
      });
    }
    if (!emittedText) {
      throw new UpstreamGatewayError(
        'UPSTREAM_EMPTY_RESPONSE',
        'Upstream provider completed without returning any assistant text.',
        { status: 502, retryable: true, headers: streamCtx.response.headers },
      );
    }

    ensureReady();
    return {
      finishReason: finishReason ?? 'stop',
      headers: streamCtx.response.headers,
      usage,
    };
  } finally {
    streamCtx.cleanup();
  }
}

export async function streamUpstreamChat({
  candidate,
  provider,
  modelId,
  messages,
  systemDirective,
  config,
  clientSignal,
  knownSecrets,
  onReady,
  onDelta,
}) {
  const effectiveCandidate = candidate ?? {
    id: modelId,
    upstreamModelId: modelId,
    sourceId: provider,
    provider,
  };

  // Revalidate immediately before every upstream dispatch (fail closed)
  try {
    assertDispatchEligible(effectiveCandidate, config, {
      plugins: null,
      fallbackModels: null,
    });
  } catch (err) {
    if (err instanceof BillingGuardError) {
      throw new UpstreamGatewayError(err.code, err.message, { status: err.status, retryable: false });
    }
    throw err;
  }

  const sourceId = effectiveCandidate.sourceId;
  const upstreamModelId = effectiveCandidate.upstreamModelId ?? effectiveCandidate.id;

  if (sourceId === 'anthropic') {
    const cfg = config.upstream.anthropic;
    return streamAnthropicChat({
      cfg,
      modelId: upstreamModelId,
      messages,
      systemDirective,
      config,
      clientSignal,
      knownSecrets,
      onReady,
      onDelta,
    });
  }

  if (sourceId === 'gemini') {
    const cfg = config.upstream.gemini;
    return streamGeminiChat({
      cfg,
      modelId: upstreamModelId,
      messages,
      systemDirective,
      config,
      clientSignal,
      knownSecrets,
      onReady,
      onDelta,
    });
  }

  if (sourceId === 'openai') {
    const cfg = config.upstream.openai;
    return streamOpenAiCompatibleChat({
      sourceId,
      url: `${cfg.baseUrl}/chat/completions`,
      apiKey: cfg.apiKey,
      modelId: upstreamModelId,
      messages,
      systemDirective,
      includeStreamUsage: true,
      config,
      clientSignal,
      knownSecrets,
      onReady,
      onDelta,
    });
  }

  if (sourceId === 'openrouter') {
    const cfg = config.upstream.openrouter;
    return streamOpenAiCompatibleChat({
      sourceId,
      url: `${cfg.baseUrl}/chat/completions`,
      extraHeaders: {
        'HTTP-Referer': cfg.appUrl ?? 'https://sypherlabs.local',
        'X-Title': cfg.appTitle ?? 'Sypher Labs',
      },
      apiKey: cfg.apiKey,
      modelId: upstreamModelId,
      messages,
      systemDirective,
      includeStreamUsage: true,
      config,
      clientSignal,
      knownSecrets,
      onReady,
      onDelta,
    });
  }

  if (sourceId === 'groq') {
    const cfg = config.upstream.groq;
    return streamOpenAiCompatibleChat({
      sourceId,
      url: `${cfg.baseUrl}/chat/completions`,
      apiKey: cfg.apiKey,
      modelId: upstreamModelId,
      messages,
      systemDirective,
      includeStreamUsage: true,
      config,
      clientSignal,
      knownSecrets,
      onReady,
      onDelta,
    });
  }

  if (sourceId === 'cloudflare') {
    const cfg = config.upstream.cloudflare;
    return streamOpenAiCompatibleChat({
      sourceId,
      url: `${cfg.baseUrl}/accounts/${encodeURIComponent(cfg.accountId)}/ai/v1/chat/completions`,
      apiKey: cfg.apiToken,
      modelId: upstreamModelId,
      messages,
      systemDirective,
      includeStreamUsage: false,
      config,
      clientSignal,
      knownSecrets,
      onReady,
      onDelta,
    });
  }

  throw new UpstreamGatewayError('UNKNOWN_PROVIDER', `Unsupported provider '${sourceId}'.`, {
    retryable: false,
  });
}
