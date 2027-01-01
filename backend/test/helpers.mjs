import http from 'node:http';
import crypto from 'node:crypto';
import { loadConfig } from '../src/config.mjs';
import { createSypherCloudServer } from '../src/server.mjs';

export async function startMockUpstreamServer() {
  const state = {
    anthropicRequests: [],
    geminiRequests: [],
    openAiRequests: [],
    openRouterRequests: [],
    groqRequests: [],
    cloudflareRequests: [],
    openRouterKeyProbes: 0,
    abortedStreams: 0,
    nextErrorStatus: null,
    nextErrorBody: null,
    slowStreamDelayMs: 0,
    nextFirstByteDelayMs: 0,
    nextAnthropicUsage: null,
    nextMidStreamError: false,
    omitNextOpenAiUsage: false,
    nextGeminiSafetyBlock: false,
    streamBarrier: null, // optional () => Promise<void>
    openRouterDailyRemaining: 50,
    openRouterModelsOverride: null,
    includeGeminiPro: false,
    nextOpenRouterBehavior: null, // { status, headers, body, sseErrorBeforeDelta, sseErrorAfterDelta, firstByteDelayMs }
    nextGroqBehavior: null,
    nextGeminiBehavior: null,
    nextCloudflareBehavior: null,
  };

  async function handleOpenAiCompatStream(req, res, bodyJson, requestLog, label, behaviorKey) {
    requestLog.push({ headers: req.headers, body: bodyJson });
    const behavior = state[behaviorKey];
    if (behavior) {
      state[behaviorKey] = null;
      if (behavior.firstByteDelayMs > 0) {
        await new Promise((r) => setTimeout(r, behavior.firstByteDelayMs));
        if (req.aborted || res.destroyed) return;
      }
      if (behavior.dropSocketBeforeDelta) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          ...(behavior.headers ?? {}),
        });
        res.write(': keepalive\n\n');
        await new Promise((r) => setTimeout(r, 15));
        res.socket?.destroy();
        return;
      }
      if (behavior.stallMidStreamAfterHeadMs > 0) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          ...(behavior.headers ?? {}),
        });
        res.write(': keepalive\n\n');
        await new Promise((r) => setTimeout(r, behavior.stallMidStreamAfterHeadMs));
        if (!res.destroyed && !res.writableEnded) {
          res.end();
        }
        return;
      }
      if (behavior.status) {
        res.writeHead(behavior.status, {
          'Content-Type': 'application/json',
          ...(behavior.headers ?? {}),
        });
        res.end(
          typeof behavior.body === 'string'
            ? behavior.body
            : JSON.stringify(
                behavior.body ?? {
                  error: {
                    message: `${label} error HTTP ${behavior.status}`,
                    ...(behavior.limitSource
                      ? { metadata: { limit_source: behavior.limitSource } }
                      : {}),
                  },
                },
              ),
        );
        return;
      }
      if (behavior.emptyStreamDone) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          ...(behavior.headers ?? {}),
        });
        res.write(
          `data: ${JSON.stringify({
            choices: [{ delta: {}, finish_reason: 'stop' }],
          })}\n\n`,
        );
        res.write('data: [DONE]\n\n');
        res.end();
        return;
      }
      if (behavior.sseErrorBeforeDelta) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          ...(behavior.headers ?? {}),
        });
        res.write(
          `data: ${JSON.stringify({
            error: {
              message: behavior.sseErrorBeforeDelta.message ?? `${label} pre-delta SSE error`,
              code: behavior.sseErrorBeforeDelta.code ?? 429,
              ...(behavior.sseErrorBeforeDelta.limitSource
                ? { metadata: { limit_source: behavior.sseErrorBeforeDelta.limitSource } }
                : {}),
            },
          })}\n\n`,
        );
        res.end();
        return;
      }
      if (behavior.sseErrorAfterDelta) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          ...(behavior.headers ?? {}),
        });
        res.write(
          `data: ${JSON.stringify({
            choices: [{ delta: { content: `${label} partial ` }, finish_reason: null }],
          })}\n\n`,
        );
        res.write(
          `data: ${JSON.stringify({
            error: {
              message: behavior.sseErrorAfterDelta.message ?? `${label} mid-stream SSE error`,
              code: behavior.sseErrorAfterDelta.code ?? 503,
            },
          })}\n\n`,
        );
        res.end();
        return;
      }
    }

    res.writeHead(200, {
      'Content-Type': 'text/event-stream',
      ...(behavior?.headers ?? {}),
    });
    let closed = false;
    res.on('close', () => {
      if (!res.writableEnded) {
        closed = true;
        state.abortedStreams += 1;
      }
    });
    res.write(
      `data: ${JSON.stringify({
        choices: [{ delta: { content: `${label} ` }, finish_reason: null }],
      })}\n\n`,
    );
    if (typeof state.streamBarrier === 'function') {
      await state.streamBarrier();
    }
    if (state.slowStreamDelayMs > 0) {
      await new Promise((r) => setTimeout(r, state.slowStreamDelayMs));
    }
    if (closed) return;

    res.write(
      `data: ${JSON.stringify({
        choices: [{ delta: { content: 'reply' }, finish_reason: null }],
      })}\n\n`,
    );
    res.write(
      `data: ${JSON.stringify({
        choices: [{ delta: {}, finish_reason: 'stop' }],
        usage: { prompt_tokens: 11, completion_tokens: 6, total_tokens: 17 },
      })}\n\n`,
    );
    res.write('data: [DONE]\n\n');
    res.end();
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const bodyText = Buffer.concat(chunks).toString('utf8');
    let bodyJson = null;
    try {
      bodyJson = bodyText ? JSON.parse(bodyText) : null;
    } catch {
      bodyJson = null;
    }

    if (state.nextErrorStatus) {
      const status = state.nextErrorStatus;
      const errBody = state.nextErrorBody ?? JSON.stringify({ error: { message: 'Injected upstream failure' } });
      state.nextErrorStatus = null;
      state.nextErrorBody = null;
      res.writeHead(status, { 'Content-Type': 'application/json' });
      res.end(errBody);
      return;
    }

    // OpenRouter endpoints
    if (req.method === 'GET' && url.pathname === '/openrouter/api/v1/key') {
      state.openRouterKeyProbes += 1;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          data: {
            limit: null,
            limit_remaining: null,
            free_model_daily_requests: {
              used: Math.max(0, 50 - state.openRouterDailyRemaining),
              limit: 50,
              remaining: state.openRouterDailyRemaining,
            },
          },
        }),
      );
      return;
    }

    if (req.method === 'GET' && url.pathname === '/openrouter/api/v1/models') {
      const defaultModels = [
        {
          id: 'openai/gpt-oss-120b:free',
          name: 'GPT-OSS 120B (free)',
          context_length: 131072,
          pricing: { prompt: '0', completion: '0', request: '0', image: '0' },
          architecture: { output_modalities: ['text'] },
        },
        {
          id: 'meta-llama/llama-3.3-70b-instruct:free',
          name: 'Llama 3.3 70B Instruct (free)',
          context_length: 131072,
          pricing: { prompt: '0', completion: '0', request: '0' },
          architecture: { output_modalities: ['text'] },
        },
        {
          id: 'openrouter/free',
          name: 'Free Models Router',
          context_length: 128000,
          pricing: { prompt: '0', completion: '0' },
          architecture: { output_modalities: ['text'] },
        },
        {
          id: 'openrouter/auto',
          name: 'Auto Router (Dynamic Paid)',
          context_length: 200000,
          pricing: { prompt: '-1', completion: '-1' },
        },
        {
          id: 'openai/gpt-4o',
          name: 'GPT-4o (Paid)',
          context_length: 128000,
          pricing: { prompt: '0.0000025', completion: '0.00001' },
        },
        {
          id: 'openai/gpt-oss-120b:free:online',
          name: 'GPT-OSS Online Addon',
          context_length: 131072,
          pricing: { prompt: '0', completion: '0', web_search: '0.004' },
        },
        {
          id: 'cohere/rerank-addon:free',
          name: 'Non-zero Request Fee Model',
          context_length: 32768,
          pricing: { prompt: '0', completion: '0', request: '0.002' },
        },
        {
          id: 'mystery/missing-pricing:free',
          name: 'Missing Pricing Model',
          context_length: 32768,
        },
        {
          id: 'vision/image-gen-only:free',
          name: 'Image Only Model',
          context_length: 4096,
          pricing: { prompt: '0', completion: '0' },
          architecture: { output_modalities: ['image'] },
        },
      ];
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ data: state.openRouterModelsOverride ?? defaultModels }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/openrouter/api/v1/chat/completions') {
      await handleOpenAiCompatStream(
        req,
        res,
        bodyJson,
        state.openRouterRequests,
        'OpenRouter',
        'nextOpenRouterBehavior',
      );
      return;
    }

    // Groq endpoints
    if (req.method === 'GET' && url.pathname === '/groq/openai/v1/models') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          data: [
            { id: 'openai/gpt-oss-120b', owned_by: 'OpenAI', context_window: 131072, active: true },
            { id: 'openai/gpt-oss-20b', owned_by: 'OpenAI', context_window: 131072, active: true },
            { id: 'llama-3.3-70b-versatile', owned_by: 'Meta', context_window: 131072, active: true },
            { id: 'whisper-large-v3', owned_by: 'OpenAI', context_window: 0, active: true },
          ],
        }),
      );
      return;
    }

    if (req.method === 'POST' && url.pathname === '/groq/openai/v1/chat/completions') {
      await handleOpenAiCompatStream(
        req,
        res,
        bodyJson,
        state.groqRequests,
        'Groq',
        'nextGroqBehavior',
      );
      return;
    }

    // Cloudflare Workers AI endpoints
    const cfSearchMatch = url.pathname.match(/^\/cloudflare\/client\/v4\/accounts\/([^/]+)\/ai\/models\/search$/);
    if (req.method === 'GET' && cfSearchMatch) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          success: true,
          result: [
            {
              name: '@cf/meta/llama-3.1-8b-instruct',
              properties: [{ property_id: 'context_length', value: 8192 }],
            },
            {
              name: '@cf/openai/gpt-oss-120b',
              properties: [{ property_id: 'context_length', value: 131072 }],
            },
            {
              name: '@cf/paid/restricted-model',
              paid_only: true,
            },
          ],
        }),
      );
      return;
    }

    const cfChatMatch = url.pathname.match(/^\/cloudflare\/client\/v4\/accounts\/([^/]+)\/ai\/v1\/chat\/completions$/);
    if (req.method === 'POST' && cfChatMatch) {
      await handleOpenAiCompatStream(
        req,
        res,
        bodyJson,
        state.cloudflareRequests,
        'Cloudflare',
        'nextCloudflareBehavior',
      );
      return;
    }

    // Anthropic endpoints
    if (req.method === 'GET' && url.pathname === '/v1/models') {
      const afterId = url.searchParams.get('after_id');
      if (!afterId) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            data: [{ id: 'claude-sonnet-4', display_name: 'Claude Sonnet 4', max_input_tokens: 200000 }],
            has_more: true,
            last_id: 'claude-sonnet-4',
          }),
        );
      } else {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            data: [{ id: 'claude-haiku-3-5', display_name: 'Claude Haiku 3.5', max_input_tokens: 200000 }],
            has_more: false,
          }),
        );
      }
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/messages') {
      state.anthropicRequests.push({ headers: req.headers, body: bodyJson });

      if (state.nextFirstByteDelayMs > 0) {
        const delay = state.nextFirstByteDelayMs;
        state.nextFirstByteDelayMs = 0;
        await new Promise((r) => setTimeout(r, delay));
        if (req.aborted || res.destroyed) return;
      }

      if (state.nextErrorStatus) {
        const status = state.nextErrorStatus;
        const errBody = state.nextErrorBody ?? JSON.stringify({ error: { message: 'Injected upstream failure' } });
        state.nextErrorStatus = null;
        state.nextErrorBody = null;
        res.writeHead(status, { 'Content-Type': 'application/json' });
        res.end(errBody);
        return;
      }

      res.writeHead(200, { 'Content-Type': 'text/event-stream' });

      let closed = false;
      res.on('close', () => {
        if (!res.writableEnded) {
          closed = true;
          state.abortedStreams += 1;
        }
      });

      const writeFrame = (event, data) => {
        if (!closed && !res.writableEnded) {
          res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
        }
      };

      const usageCfg = state.nextAnthropicUsage;
      state.nextAnthropicUsage = null;
      const inTok = usageCfg?.inputTokens ?? 18;
      const outTok = usageCfg?.outputTokens ?? 12;
      const cacheCreate = usageCfg?.cacheCreationTokens ?? 0;
      const cacheRead = usageCfg?.cacheReadTokens ?? 0;

      writeFrame('message_start', {
        type: 'message_start',
        message: {
          usage: {
            input_tokens: inTok,
            ...(cacheCreate > 0 ? { cache_creation_input_tokens: cacheCreate } : {}),
            ...(cacheRead > 0 ? { cache_read_input_tokens: cacheRead } : {}),
          },
        },
      });
      writeFrame('content_block_delta', { type: 'content_block_delta', delta: { text: 'Hello ' } });

      if (typeof state.streamBarrier === 'function') {
        await state.streamBarrier();
      }
      if (state.slowStreamDelayMs > 0) {
        await new Promise((r) => setTimeout(r, state.slowStreamDelayMs));
      }
      if (closed) return;

      if (state.nextMidStreamError) {
        state.nextMidStreamError = false;
        writeFrame('error', { type: 'error', error: { message: 'Injected mid-stream failure' } });
        if (!res.writableEnded) res.end();
        return;
      }

      writeFrame('content_block_delta', { type: 'content_block_delta', delta: { text: 'from Claude' } });
      writeFrame('message_delta', {
        type: 'message_delta',
        delta: { stop_reason: 'end_turn' },
        usage: { output_tokens: outTok },
      });
      writeFrame('message_stop', { type: 'message_stop' });
      if (!res.writableEnded) res.end();
      return;
    }

    // Gemini endpoints
    if (req.method === 'GET' && url.pathname === '/v1beta/models') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          models: [
            {
              name: 'models/gemini-2.5-flash',
              displayName: 'Gemini 2.5 Flash',
              supportedGenerationMethods: ['generateContent'],
              inputTokenLimit: 1000000,
            },
            ...(state.includeGeminiPro
              ? [
                  {
                    name: 'models/gemini-2.5-pro',
                    displayName: 'Gemini 2.5 Pro',
                    supportedGenerationMethods: ['generateContent'],
                    inputTokenLimit: 1000000,
                  },
                ]
              : []),
            {
              name: 'models/gemini-2.0-flash-exp-image-generation',
              displayName: 'Gemini Image Gen',
              supportedGenerationMethods: ['generateContent'],
            },
            {
              name: 'models/gemini-2.5-flash-preview-tts',
              displayName: 'Gemini 2.5 Flash TTS',
              supportedGenerationMethods: ['generateContent'],
            },
            {
              name: 'models/text-embedding-004',
              displayName: 'Embedding',
              supportedGenerationMethods: ['embedContent'],
            },
          ],
        }),
      );
      return;
    }

    if (req.method === 'POST' && url.pathname.startsWith('/v1beta/models/') && url.pathname.endsWith(':streamGenerateContent')) {
      state.geminiRequests.push({ headers: req.headers, body: bodyJson });
      const gemBehavior = state.nextGeminiBehavior;
      if (gemBehavior) {
        state.nextGeminiBehavior = null;
        if (gemBehavior.status) {
          res.writeHead(gemBehavior.status, {
            'Content-Type': 'application/json',
            ...(gemBehavior.headers ?? {}),
          });
          res.end(JSON.stringify(gemBehavior.body ?? { error: { message: `Gemini error HTTP ${gemBehavior.status}` } }));
          return;
        }
      }
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      const block = state.nextGeminiSafetyBlock;
      state.nextGeminiSafetyBlock = false;
      if (block) {
        res.write(
          `data: ${JSON.stringify({
            promptFeedback: { blockReason: 'SAFETY' },
            candidates: [{ finishReason: 'SAFETY', content: { parts: [] } }],
            usageMetadata: { promptTokenCount: 12, totalTokenCount: 12 },
          })}\n\n`,
        );
        res.end();
        return;
      }
      res.write(
        `data: ${JSON.stringify({
          candidates: [{ content: { parts: [{ text: 'Gemini reply' }] }, finishReason: 'STOP' }],
          usageMetadata: { promptTokenCount: 10, candidatesTokenCount: 7, totalTokenCount: 17 },
        })}\n\n`,
      );
      res.end();
      return;
    }

    // OpenAI-compatible endpoints
    if (req.method === 'GET' && url.pathname === '/v1/openai/models') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          data: [
            { id: 'gpt-4o-mini', owned_by: 'openai' },
            { id: 'gpt-image-1', owned_by: 'openai' },
            { id: 'gpt-4o-realtime-preview', owned_by: 'openai' },
            { id: 'gpt-3.5-turbo-instruct', owned_by: 'openai' },
            { id: 'o3-pro', owned_by: 'openai' },
            { id: 'o3-deep-research', owned_by: 'openai' },
            { id: 'codex-mini-latest', owned_by: 'openai' },
            { id: 'computer-use-preview', owned_by: 'openai' },
            { id: 'text-embedding-3-small', owned_by: 'openai' },
          ],
        }),
      );
      return;
    }

    if (req.method === 'POST' && url.pathname === '/v1/openai/chat/completions') {
      state.openAiRequests.push({ headers: req.headers, body: bodyJson });
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      let closed = false;
      res.on('close', () => {
        if (!res.writableEnded) {
          closed = true;
          state.abortedStreams += 1;
        }
      });
      res.write(
        `data: ${JSON.stringify({
          choices: [{ delta: { content: 'OpenAI ' }, finish_reason: null }],
        })}\n\n`,
      );
      if (typeof state.streamBarrier === 'function') {
        await state.streamBarrier();
      }
      if (state.slowStreamDelayMs > 0) {
        await new Promise((r) => setTimeout(r, state.slowStreamDelayMs));
      }
      if (closed) return;

      const omitUsage = state.omitNextOpenAiUsage;
      state.omitNextOpenAiUsage = false;
      if (omitUsage) {
        res.write(`data: ${JSON.stringify({ error: { message: 'Mid-stream drop without usage' } })}\n\n`);
        if (!res.writableEnded) res.end();
        return;
      }

      res.write(
        `data: ${JSON.stringify({
          choices: [{ delta: { content: 'reply' }, finish_reason: null }],
        })}\n\n`,
      );
      res.write(
        `data: ${JSON.stringify({
          choices: [{ delta: {}, finish_reason: 'stop' }],
          usage: { prompt_tokens: 9, completion_tokens: 5, total_tokens: 14 },
        })}\n\n`,
      );
      res.write('data: [DONE]\n\n');
      res.end();
      return;
    }

    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Not found in mock upstream' }));
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  const baseUrl = `http://127.0.0.1:${addr.port}`;

  return {
    baseUrl,
    state,
    async close() {
      server.closeAllConnections?.();
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

export async function startTestCloudServer(overrides = {}) {
  const secret = overrides.accessTokenSecret ?? crypto.randomBytes(48).toString('base64url');
  const config = loadConfig(
    {
      NODE_ENV: 'test',
      SQLITE_PATH: overrides.sqlitePath ?? ':memory:',
      PORT: '0',
      HOST: '127.0.0.1',
    },
    {
      ...overrides,
      accessTokenSecret: secret,
    },
  );
  const app = await createSypherCloudServer(config);
  const addr = await app.listen(0, '127.0.0.1');
  return {
    app,
    config,
    baseUrl: `http://127.0.0.1:${addr.port}`,
    async close() {
      await app.close();
    },
  };
}

export async function apiJson(baseUrl, path, { method = 'GET', token = null, body = null, headers = {} } = {}) {
  const reqHeaders = {
    Accept: 'application/json',
    ...headers,
  };
  if (token) reqHeaders.Authorization = `Bearer ${token}`;
  if (body !== null && !reqHeaders['Content-Type']) {
    reqHeaders['Content-Type'] = 'application/json';
  }
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers: reqHeaders,
    body: body !== null ? (typeof body === 'string' ? body : JSON.stringify(body)) : undefined,
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = null;
  }
  return { status: res.status, headers: res.headers, text, json };
}

export async function collectSseEvents(res) {
  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  const events = [];
  for await (const chunk of res.body) {
    buffer += decoder.decode(chunk, { stream: true });
    let idx;
    while ((idx = buffer.indexOf('\n\n')) !== -1) {
      const rawFrame = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 2);
      let event = 'message';
      let data = '';
      for (const line of rawFrame.split('\n')) {
        if (line.startsWith('event:')) event = line.slice(6).trim();
        if (line.startsWith('data:')) data += line.slice(5).trim();
      }
      events.push({ event, data: data ? JSON.parse(data) : null });
    }
  }
  return events;
}
