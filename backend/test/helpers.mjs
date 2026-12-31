import http from 'node:http';
import crypto from 'node:crypto';
import { loadConfig } from '../src/config.mjs';
import { createSypherCloudServer } from '../src/server.mjs';

export async function startMockUpstreamServer() {
  const state = {
    anthropicRequests: [],
    geminiRequests: [],
    openAiRequests: [],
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
  };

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
        // Simulates upstream connection drop / error mid-stream without provider usage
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
