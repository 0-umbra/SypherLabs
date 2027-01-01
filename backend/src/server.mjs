import http from 'node:http';
import { createStore } from './db/createStore.mjs';
import { HttpError, sendError, sendJson, setSecurityHeaders } from './httpHelpers.mjs';
import {
  handleGuestAuth,
  handleLogin,
  handleLogout,
  handleRefresh,
  handleRegister,
  handleSessionInfo,
} from './routes/auth.mjs';
import { handleChatStream } from './routes/chat.mjs';
import {
  handleCreateConversation,
  handleDeleteConversation,
  handleGetConversationMessages,
  handleImportConversation,
  handleListConversations,
  handleRenameConversation,
  handleUpsertConversationMessages,
} from './routes/conversations.mjs';
import { handleHealth } from './routes/health.mjs';
import { handleModels } from './routes/models.mjs';
import { SlidingWindowRateLimiter } from './security/rateLimiter.mjs';
import { collectKnownSecrets, sanitizeMessage } from './security/sanitize.mjs';
import { ValidationError } from './security/validation.mjs';
import { ProviderCatalogService } from './upstream/providerCatalog.mjs';
import { SourceCooldownRegistry } from './upstream/sourceCooldownRegistry.mjs';

export async function createSypherCloudServer(config, { store: injectedStore } = {}) {
  const store = injectedStore ?? createStore(config);
  await store.migrate();
  if (typeof store.reconcileStaleReservations === 'function') {
    await store.reconcileStaleReservations({
      staleBeforeMs: Date.now() - (config.limits.upstreamStreamTimeoutMs + 60_000),
      now: Date.now(),
    });
  }

  const knownSecrets = collectKnownSecrets(config);
  const sanitizeFn = (raw) => sanitizeMessage(raw, knownSecrets);
  const cooldownRegistry = new SourceCooldownRegistry({ store, config });
  await cooldownRegistry.loadFromStore();

  const rateLimiter = new SlidingWindowRateLimiter();
  const catalogService = new ProviderCatalogService(config, sanitizeFn, cooldownRegistry);

  const ctx = {
    store,
    config,
    rateLimiter,
    catalogService,
    cooldownRegistry,
  };

  const server = http.createServer(async (req, res) => {
    try {
      setSecurityHeaders(res, config, req);
      const method = (req.method ?? 'GET').toUpperCase();
      const url = new URL(req.url ?? '/', 'http://localhost');
      const path = url.pathname;

      if (method === 'OPTIONS') {
        const origin = typeof req.headers.origin === 'string' ? req.headers.origin.trim() : '';
        if (origin && !config.corsAllowedOrigins.has(origin)) {
          return sendJson(res, 403, {
            error: {
              code: 'CORS_ORIGIN_DENIED',
              message: 'Origin is not permitted by CORS policy.',
            },
          });
        }
        const headers = origin
          ? {
              'Access-Control-Allow-Methods': 'GET, POST, PATCH, DELETE, OPTIONS',
              'Access-Control-Allow-Headers': 'Content-Type, Authorization',
              'Access-Control-Max-Age': '600',
            }
          : {};
        for (const [k, v] of Object.entries(headers)) {
          res.setHeader(k, v);
        }
        res.writeHead(204);
        return res.end();
      }

      if (method === 'GET' && (path === '/health' || path === '/ready')) {
        return await handleHealth(req, res, ctx);
      }

      if (method === 'POST' && path === '/v1/auth/guest') {
        return await handleGuestAuth(req, res, ctx);
      }
      if (method === 'POST' && path === '/v1/auth/register') {
        return await handleRegister(req, res, ctx);
      }
      if (method === 'POST' && path === '/v1/auth/login') {
        return await handleLogin(req, res, ctx);
      }
      if (method === 'POST' && path === '/v1/auth/refresh') {
        return await handleRefresh(req, res, ctx);
      }
      if (method === 'POST' && path === '/v1/auth/logout') {
        return await handleLogout(req, res, ctx);
      }
      if (method === 'GET' && path === '/v1/auth/session') {
        return await handleSessionInfo(req, res, ctx);
      }

      if (method === 'GET' && path === '/v1/models') {
        return await handleModels(req, res, { ...ctx, url });
      }
      if (method === 'POST' && path === '/v1/chat/stream') {
        return await handleChatStream(req, res, ctx);
      }

      if (method === 'GET' && path === '/v1/conversations') {
        return await handleListConversations(req, res, { ...ctx, url });
      }
      if (method === 'POST' && path === '/v1/conversations') {
        return await handleCreateConversation(req, res, ctx);
      }
      if (method === 'POST' && path === '/v1/conversations/import') {
        return await handleImportConversation(req, res, ctx);
      }

      const messagesMatch = path.match(/^\/v1\/conversations\/([^/]+)\/messages$/);
      if (messagesMatch) {
        let conversationId;
        try {
          conversationId = decodeURIComponent(messagesMatch[1]);
        } catch {
          throw new HttpError(400, 'INVALID_ID', 'Malformed conversation ID.');
        }
        if (method === 'GET') {
          return await handleGetConversationMessages(req, res, { ...ctx, conversationId, url });
        }
        if (method === 'POST') {
          return await handleUpsertConversationMessages(req, res, { ...ctx, conversationId });
        }
      }

      const convMatch = path.match(/^\/v1\/conversations\/([^/]+)$/);
      if (convMatch) {
        let conversationId;
        try {
          conversationId = decodeURIComponent(convMatch[1]);
        } catch {
          throw new HttpError(400, 'INVALID_ID', 'Malformed conversation ID.');
        }
        if (method === 'PATCH') {
          return await handleRenameConversation(req, res, { ...ctx, conversationId });
        }
        if (method === 'DELETE') {
          return await handleDeleteConversation(req, res, { ...ctx, conversationId });
        }
      }

      return sendJson(res, 404, {
        error: {
          code: 'NOT_FOUND',
          message: 'Endpoint not found.',
        },
      });
    } catch (err) {
      if (!(err instanceof HttpError) && !(err instanceof ValidationError)) {
        console.error('[sypher-cloud] Unhandled request error:', sanitizeFn(err?.message ?? 'unknown'));
      }
      if (!res.headersSent) {
        return sendError(res, err, knownSecrets);
      }
      if (!res.writableEnded) {
        res.end();
      }
    }
  });

  server.requestTimeout = 200_000;
  server.headersTimeout = 30_000;

  return {
    server,
    store,
    catalogService,
    cooldownRegistry,
    async listen(port = config.port, host = config.host) {
      await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(port, host, () => {
          server.removeListener('error', reject);
          resolve();
        });
      });
      const address = server.address();
      return {
        host: typeof address === 'object' && address ? address.address : host,
        port: typeof address === 'object' && address ? address.port : port,
      };
    },
    async close() {
      server.closeAllConnections?.();
      await new Promise((resolve) => server.close(resolve));
      await store.close();
    },
  };
}
