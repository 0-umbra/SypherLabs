import { collectKnownSecrets, sanitizeMessage } from '../security/sanitize.mjs';

export class UpstreamGatewayError extends Error {
  constructor(code, message, httpStatus = 502, retryable = false) {
    super(message);
    this.code = code;
    this.httpStatus = httpStatus;
    this.retryable = retryable;
  }
}

async function* parseSseStream(readableStream) {
  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  let eventName = null;
  let dataLines = [];

  const flush = () => {
    if (dataLines.length === 0) {
      eventName = null;
      return null;
    }
    const frame = {
      event: eventName ?? 'message',
      data: dataLines.join('\n'),
    };
    eventName = null;
    dataLines = [];
    return frame;
  };

  for await (const chunk of readableStream) {
    buffer += decoder.decode(chunk, { stream: true });
    let idx;
    while ((idx = buffer.indexOf('\n')) !== -1) {
      let line = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 1);
      if (line.endsWith('\r')) line = line.slice(0, -1);

      if (line === '') {
        const frame = flush();
        if (frame) yield frame;
        continue;
      }
      if (line.startsWith(':')) continue;
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim();
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
  }

  const tail = buffer + decoder.decode();
  if (tail.trim()) {
    for (const rawLine of tail.split(/\r?\n/)) {
      if (rawLine.startsWith('data:')) {
        dataLines.push(rawLine.slice(5).trimStart());
      }
    }
  }
  const lastFrame = flush();
  if (lastFrame) yield lastFrame;
}

function mapUpstreamStatusError(status, rawBody, knownSecrets) {
  const cleaned = sanitizeMessage(rawBody, knownSecrets, 200);
  if (status === 401 || status === 403) {
    return new UpstreamGatewayError(
      'UPSTREAM_AUTH_ERROR',
      'Upstream AI provider rejected server gateway credentials.',
      502,
      false,
    );
  }
  if (status === 429) {
    return new UpstreamGatewayError(
      'UPSTREAM_RATE_LIMITED',
      'Upstream AI provider rate limit reached. Please retry shortly.',
      503,
      true,
    );
  }
  if (status >= 500) {
    return new UpstreamGatewayError(
      'UPSTREAM_UNAVAILABLE',
      `Upstream AI provider temporarily unavailable (HTTP ${status}).`,
      503,
      true,
    );
  }
  return new UpstreamGatewayError(
    'UPSTREAM_REJECTED',
    `Upstream AI provider rejected request: ${cleaned}`,
    502,
    false,
  );
}

export async function* streamUpstreamChat({
  provider,
  modelId,
  messages,
  systemDirective,
  config,
  abortSignal,
}) {
  const knownSecrets = collectKnownSecrets(config);
  const controller = new AbortController();

  const onParentAbort = () => controller.abort(abortSignal?.reason);
  if (abortSignal) {
    if (abortSignal.aborted) {
      controller.abort(abortSignal.reason);
    } else {
      abortSignal.addEventListener('abort', onParentAbort, { once: true });
    }
  }

  let receivedFirstByte = false;
  const firstByteTimer = setTimeout(() => {
    if (!receivedFirstByte) {
      controller.abort(new UpstreamGatewayError('UPSTREAM_TIMEOUT', 'Upstream model timed out before responding.', 504, true));
    }
  }, config.limits.upstreamFirstByteTimeoutMs);

  const streamTimer = setTimeout(() => {
    controller.abort(new UpstreamGatewayError('UPSTREAM_TIMEOUT', 'Upstream stream exceeded maximum duration.', 504, true));
  }, config.limits.upstreamStreamTimeoutMs);

  try {
    let response;
    if (provider === 'anthropic') {
      const cfg = config.upstream.anthropic;
      const systemChunks = [];
      if (systemDirective) systemChunks.push(systemDirective);
      const filteredMessages = [];
      for (const m of messages) {
        if (m.role === 'system') {
          systemChunks.push(m.content);
        } else {
          filteredMessages.push({
            role: m.role === 'assistant' ? 'assistant' : 'user',
            content: m.content,
          });
        }
      }
      const payload = {
        model: modelId,
        max_tokens: 4096,
        stream: true,
        messages: filteredMessages,
        ...(systemChunks.length > 0 ? { system: systemChunks.join('\n\n') } : {}),
      };
      response = await fetch(`${cfg.baseUrl}/v1/messages`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream',
          'x-api-key': cfg.apiKey,
          'anthropic-version': '2023-06-01',
        },
        body: JSON.stringify(payload),
        redirect: 'manual',
        signal: controller.signal,
      });
    } else if (provider === 'gemini') {
      const cfg = config.upstream.gemini;
      const systemChunks = [];
      if (systemDirective) systemChunks.push(systemDirective);
      const contents = [];
      for (const m of messages) {
        if (m.role === 'system') {
          systemChunks.push(m.content);
        } else {
          contents.push({
            role: m.role === 'assistant' ? 'model' : 'user',
            parts: [{ text: m.content }],
          });
        }
      }
      const supportsSystemInstruction = !modelId.toLowerCase().startsWith('gemma-');
      if (!supportsSystemInstruction && systemChunks.length > 0 && contents.length > 0) {
        const prefix = systemChunks.join('\n\n');
        const firstUserIdx = contents.findIndex((c) => c.role === 'user');
        const targetIdx = firstUserIdx >= 0 ? firstUserIdx : 0;
        const original = contents[targetIdx].parts[0].text;
        contents[targetIdx] = {
          ...contents[targetIdx],
          parts: [{ text: `${prefix}\n\n${original}` }],
        };
      }
      const payload = {
        contents,
        ...(supportsSystemInstruction && systemChunks.length > 0
          ? { systemInstruction: { parts: [{ text: systemChunks.join('\n\n') }] } }
          : {}),
      };
      response = await fetch(
        `${cfg.baseUrl}/v1beta/models/${encodeURIComponent(modelId)}:streamGenerateContent?alt=sse`,
        {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
            'x-goog-api-key': cfg.apiKey,
          },
          body: JSON.stringify(payload),
          redirect: 'manual',
          signal: controller.signal,
        },
      );
    } else if (provider === 'openai') {
      const cfg = config.upstream.openai;
      const openAiMessages = [];
      if (systemDirective) {
        openAiMessages.push({ role: 'system', content: systemDirective });
      }
      for (const m of messages) {
        openAiMessages.push({ role: m.role, content: m.content });
      }
      const payload = {
        model: modelId,
        stream: true,
        stream_options: { include_usage: true },
        messages: openAiMessages,
      };
      response = await fetch(`${cfg.baseUrl.replace(/\/+$/, '')}/chat/completions`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream',
          Authorization: `Bearer ${cfg.apiKey}`,
        },
        body: JSON.stringify(payload),
        redirect: 'manual',
        signal: controller.signal,
      });
    } else {
      throw new UpstreamGatewayError('UNSUPPORTED_PROVIDER', 'Unsupported upstream provider.', 400, false);
    }

    receivedFirstByte = true;
    clearTimeout(firstByteTimer);

    if (response.status >= 300 && response.status < 400) {
      throw new UpstreamGatewayError('UPSTREAM_REDIRECT_BLOCKED', 'Upstream redirect blocked.', 502, false);
    }
    if (!response.ok) {
      const errBody = await response.text();
      throw mapUpstreamStatusError(response.status, errBody, knownSecrets);
    }
    if (!response.body) {
      throw new UpstreamGatewayError('MALFORMED_RESPONSE', 'Empty stream from upstream provider.', 502, true);
    }

    let inputTokens = null;
    let outputTokens = null;
    let totalTokens = null;
    let finishReason = 'stop';
    let emittedAnyDelta = false;
    let geminiBlockReason = null;

    for await (const frame of parseSseStream(response.body)) {
      if (frame.data === '[DONE]') break;
      let parsed;
      try {
        parsed = JSON.parse(frame.data);
      } catch {
        continue;
      }

      if (provider === 'anthropic') {
        if (parsed?.type === 'error' || frame.event === 'error') {
          const msg = sanitizeMessage(parsed?.error?.message ?? 'Upstream error.', knownSecrets);
          throw new UpstreamGatewayError('UPSTREAM_STREAM_ERROR', msg, 502, true);
        }
        if (parsed?.type === 'message_start' && parsed?.message?.usage) {
          const u = parsed.message.usage;
          const baseIn = Number.isFinite(u.input_tokens) ? u.input_tokens : 0;
          const cacheCreate = Number.isFinite(u.cache_creation_input_tokens) ? u.cache_creation_input_tokens : 0;
          const cacheRead = Number.isFinite(u.cache_read_input_tokens) ? u.cache_read_input_tokens : 0;
          if (Number.isFinite(u.input_tokens) || cacheCreate > 0 || cacheRead > 0) {
            inputTokens = baseIn + cacheCreate + cacheRead;
          }
        } else if (parsed?.type === 'content_block_delta' && typeof parsed?.delta?.text === 'string') {
          emittedAnyDelta = true;
          yield { type: 'delta', text: parsed.delta.text };
        } else if (parsed?.type === 'message_delta') {
          if (typeof parsed?.delta?.stop_reason === 'string') {
            finishReason = parsed.delta.stop_reason;
          }
          if (Number.isFinite(parsed?.usage?.output_tokens)) {
            outputTokens = parsed.usage.output_tokens;
          }
        }
      } else if (provider === 'gemini') {
        if (parsed?.error) {
          const msg = sanitizeMessage(parsed.error.message ?? 'Upstream error.', knownSecrets);
          throw new UpstreamGatewayError('UPSTREAM_STREAM_ERROR', msg, 502, true);
        }
        if (typeof parsed?.promptFeedback?.blockReason === 'string' && parsed.promptFeedback.blockReason) {
          geminiBlockReason = parsed.promptFeedback.blockReason;
        }
        const candidates = Array.isArray(parsed?.candidates) ? parsed.candidates : [];
        const first = candidates[0];
        const parts = Array.isArray(first?.content?.parts) ? first.content.parts : [];
        for (const part of parts) {
          if (typeof part?.text === 'string' && part.text.length > 0) {
            emittedAnyDelta = true;
            yield { type: 'delta', text: part.text };
          }
        }
        if (typeof first?.finishReason === 'string') {
          finishReason = first.finishReason.toLowerCase();
          if ((finishReason === 'safety' || finishReason === 'recitation' || finishReason === 'prohibited_content') && !emittedAnyDelta) {
            geminiBlockReason = first.finishReason;
          }
        }
        if (parsed?.usageMetadata) {
          if (Number.isFinite(parsed.usageMetadata.promptTokenCount)) {
            inputTokens = parsed.usageMetadata.promptTokenCount;
          }
          if (Number.isFinite(parsed.usageMetadata.candidatesTokenCount)) {
            outputTokens = parsed.usageMetadata.candidatesTokenCount;
          }
          if (Number.isFinite(parsed.usageMetadata.totalTokenCount)) {
            totalTokens = parsed.usageMetadata.totalTokenCount;
          }
        }
      } else if (provider === 'openai') {
        if (parsed?.error) {
          const msg = sanitizeMessage(parsed.error.message ?? 'Upstream error.', knownSecrets);
          throw new UpstreamGatewayError('UPSTREAM_STREAM_ERROR', msg, 502, true);
        }
        const choice = Array.isArray(parsed?.choices) ? parsed.choices[0] : null;
        if (typeof choice?.delta?.content === 'string' && choice.delta.content.length > 0) {
          emittedAnyDelta = true;
          yield { type: 'delta', text: choice.delta.content };
        }
        if (typeof choice?.finish_reason === 'string') {
          finishReason = choice.finish_reason;
        }
        if (parsed?.usage) {
          if (Number.isFinite(parsed.usage.prompt_tokens)) inputTokens = parsed.usage.prompt_tokens;
          if (Number.isFinite(parsed.usage.completion_tokens)) outputTokens = parsed.usage.completion_tokens;
          if (Number.isFinite(parsed.usage.total_tokens)) totalTokens = parsed.usage.total_tokens;
        }
      }
    }

    if (provider === 'gemini' && !emittedAnyDelta && geminiBlockReason) {
      throw new UpstreamGatewayError(
        'UPSTREAM_CONTENT_BLOCKED',
        `Response blocked by Gemini safety policy (${geminiBlockReason}).`,
        502,
        false,
      );
    }

    if (totalTokens == null && (inputTokens != null || outputTokens != null)) {
      totalTokens = (inputTokens ?? 0) + (outputTokens ?? 0);
    }

    if (inputTokens != null || outputTokens != null || totalTokens != null) {
      yield {
        type: 'usage',
        usage: { inputTokens, outputTokens, totalTokens },
      };
    }

    yield {
      type: 'done',
      finishReason,
      usage:
        inputTokens != null || outputTokens != null || totalTokens != null
          ? { inputTokens, outputTokens, totalTokens }
          : null,
    };
  } catch (err) {
    if (err instanceof UpstreamGatewayError) throw err;
    if (controller.signal.aborted) {
      if (controller.signal.reason instanceof UpstreamGatewayError) {
        throw controller.signal.reason;
      }
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Request cancelled.', 499, false);
    }
    throw new UpstreamGatewayError(
      'UPSTREAM_NETWORK_ERROR',
      sanitizeMessage(err?.message ?? 'Upstream network error.', knownSecrets),
      502,
      true,
    );
  } finally {
    clearTimeout(firstByteTimer);
    clearTimeout(streamTimer);
    if (abortSignal) {
      abortSignal.removeEventListener('abort', onParentAbort);
    }
  }
}
