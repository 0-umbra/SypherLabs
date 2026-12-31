import crypto from 'node:crypto';
import {
  buildQuotaPayload,
  getClientIp,
  HttpError,
  readJsonBody,
  requireAuth,
  setSecurityHeaders,
} from '../httpHelpers.mjs';
import {
  computePrivacyNetworkSignalHash,
  secondsUntilNextUtcDay,
  utcDayKey,
} from '../security/rateLimiter.mjs';
import { collectKnownSecrets, sanitizeMessage } from '../security/sanitize.mjs';
import {
  computeStreamTokenReservation,
  computeStreamTokenSettlement,
} from '../security/tokenBudget.mjs';
import { validateChatStreamBody } from '../security/validation.mjs';
import { streamUpstreamChat, UpstreamGatewayError } from '../upstream/providerRouter.mjs';

function writeSseEvent(res, event, data) {
  if (res.writableEnded || res.destroyed) return;
  res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
}

export async function handleChatStream(req, res, { store, config, rateLimiter, catalogService }) {
  const auth = await requireAuth(req, store, config, { allowGuest: true });
  const body = await readJsonBody(req, config.limits.chatBodyBytes);
  const input = validateChatStreamBody(body, config.limits);

  // If targeting a saved conversation, enforce signed-in ownership BEFORE calling upstream
  if (input.conversationId) {
    if (auth.subjectType !== 'user') {
      throw new HttpError(
        403,
        'GUEST_NOT_ALLOWED',
        'Guest sessions cannot attach to saved account conversations.',
      );
    }
    const conv = await store.getConversationForUser({
      conversationId: input.conversationId,
      userId: auth.userId,
    });
    if (!conv) {
      throw new HttpError(404, 'CONVERSATION_NOT_FOUND', 'Conversation not found.');
    }
  }

  // Enforce server-side per-minute rate limit keyed by authenticated subject,
  // plus aggregate server-side network burst limits for guest sessions
  const isUser = auth.subjectType === 'user';
  const networkSignalHash = isUser
    ? null
    : computePrivacyNetworkSignalHash(getClientIp(req, config), config);
  const networkSubjectKey = networkSignalHash ? `guest_net:${networkSignalHash}` : null;

  const rpmLimit = isUser ? config.quotas.userRpm : config.quotas.guestRpm;
  const rpmCheck = rateLimiter.consume(`chat_rpm:${auth.subjectKey}`, rpmLimit, 60_000);
  if (!rpmCheck.allowed) {
    throw new HttpError(
      429,
      'RATE_LIMITED',
      'Too many requests in a short period. Please wait before sending another prompt.',
      { retryAfterSeconds: rpmCheck.retryAfterSeconds },
    );
  }
  if (networkSubjectKey) {
    const netRpmCheck = rateLimiter.consume(
      `chat_rpm:${networkSubjectKey}`,
      config.quotas.guestNetworkRpm,
      60_000,
    );
    if (!netRpmCheck.allowed) {
      throw new HttpError(
        429,
        'RATE_LIMITED',
        'Too many guest requests from this network. Sign in or wait briefly before retrying.',
        { retryAfterSeconds: netRpmCheck.retryAfterSeconds },
      );
    }
  }

  // Verify model belongs to genuinely configured & enabled server providers
  const catalog = await catalogService.getCatalog();
  if (catalog.configuredProviders.length === 0) {
    throw new HttpError(
      503,
      'GATEWAY_NOT_CONFIGURED',
      'Sypher Cloud has no upstream AI providers configured on this server.',
    );
  }
  const resolvedModel = catalog.models.find((m) => m.id === input.modelId);
  if (!resolvedModel) {
    throw new HttpError(
      400,
      'MODEL_NOT_AVAILABLE',
      `Model '${input.modelId}' is not enabled or available on this Sypher Cloud gateway.`,
    );
  }

  // Atomically reserve request slot + conservative token budget BEFORE streaming
  // (dual-keyed for guests across guest:<id> and guest_net:<hmac>).
  const requestId = crypto.randomUUID();
  const now = Date.now();
  const dayUtc = utcDayKey(now);
  const { estimatedInputTokens, reservedTokens } = computeStreamTokenReservation({
    messages: input.messages,
    systemDirective: input.systemDirective,
    config,
    isUser,
  });

  const reservation = await store.reserveStreamQuota({
    reservationId: requestId,
    primarySubjectKey: auth.subjectKey,
    secondarySubjectKey: networkSubjectKey,
    dayUtc,
    requestLimit: isUser ? config.quotas.userDailyRequests : config.quotas.guestDailyRequests,
    tokenLimit: isUser ? config.quotas.userDailyTokens : config.quotas.guestDailyTokens,
    secondaryRequestLimit: networkSubjectKey ? config.quotas.guestNetworkDailyRequests : null,
    secondaryTokenLimit: networkSubjectKey ? config.quotas.guestNetworkDailyTokens : null,
    reservedTokens,
    now,
  });

  if (!reservation.allowed) {
    const retryAfterSeconds = secondsUntilNextUtcDay(now);
    const message = isUser
      ? 'Daily account usage limit reached. Quota resets at 00:00 UTC.'
      : reservation.scope === 'network'
        ? 'Aggregate daily guest usage limit reached for this network. Sign in or retry after 00:00 UTC.'
        : 'Daily guest usage limit reached. Sign in or retry after 00:00 UTC.';
    throw new HttpError(429, reservation.reason, message, { retryAfterSeconds });
  }

  const knownSecrets = collectKnownSecrets(config);
  const streamAbort = new AbortController();

  let clientClosed = Boolean(req.aborted || res.destroyed);
  const onDisconnect = () => {
    if (!res.writableEnded) {
      clientClosed = true;
      streamAbort.abort(new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected.', 499, false));
    }
  };
  req.on('aborted', onDisconnect);
  res.on('close', onDisconnect);

  let assistantBuffer = '';
  let usageSummary = null;
  let emittedDelta = false;
  let finalized = false;
  let settlementStarted = false;

  const settleReservation = async ({ completed = false, err = null } = {}) => {
    if (settlementStarted) return;
    settlementStarted = true;
    const settlement = computeStreamTokenSettlement({
      completed,
      err,
      emittedDelta,
      assistantCharsEmitted: assistantBuffer.length,
      usageSummary,
      estimatedInputTokens,
      reservedTokens: reservation.reservedTokens,
      interruptedOutputBufferTokens: config.quotas.interruptedOutputBufferTokens,
    });
    await store.finalizeStreamQuota({
      reservationId: requestId,
      actualTokens: settlement.actualTokens,
      outcomeReason: settlement.outcomeReason,
      refundRequest: settlement.refundRequest,
      now: Date.now(),
    });
  };

  try {
    if (clientClosed) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected before stream start.', 499, false);
    }

    setSecurityHeaders(res, config, req);
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-store, no-transform',
      Connection: 'keep-alive',
      'X-Accel-Buffering': 'no',
    });

    writeSseEvent(res, 'start', {
      requestId,
      modelId: resolvedModel.id,
      provider: resolvedModel.provider,
    });

    for await (const event of streamUpstreamChat({
      provider: resolvedModel.provider,
      modelId: resolvedModel.id,
      messages: input.messages,
      systemDirective: input.systemDirective,
      config,
      abortSignal: streamAbort.signal,
    })) {
      if (clientClosed) break;

      if (event.type === 'delta') {
        emittedDelta = true;
        assistantBuffer += event.text;
        writeSseEvent(res, 'delta', { text: event.text });
      } else if (event.type === 'usage') {
        usageSummary = event.usage;
        writeSseEvent(res, 'usage', event.usage);
      } else if (event.type === 'done') {
        finalized = true;
        usageSummary = event.usage ?? usageSummary;

        await settleReservation({ completed: true });

        await persistTurnIfAttached({
          store,
          auth,
          input,
          resolvedModel,
          assistantBuffer,
          status: 'COMPLETED',
          statusLabel: `${resolvedModel.id} · Completed`,
          usageSummary,
          errorDetail: null,
        });

        const quota = await buildQuotaPayload(store, config, auth);
        writeSseEvent(res, 'done', {
          requestId,
          finishReason: event.finishReason,
          usage: usageSummary,
          quota,
        });
      }
    }

    if (clientClosed && !finalized) {
      await settleReservation({
        completed: false,
        err: new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected.', 499, false),
      });
      await persistTurnIfAttached({
        store,
        auth,
        input,
        resolvedModel,
        assistantBuffer,
        status: 'CANCELLED',
        statusLabel: `${resolvedModel.id} · Cancelled`,
        usageSummary,
        errorDetail: 'Cancelled mid-stream.',
      });
    } else if (!finalized && !settlementStarted) {
      await settleReservation({ completed: false });
    }
  } catch (err) {
    try {
      await settleReservation({ completed: false, err });
    } catch {
      // Best-effort settlement on unexpected storage error; stale reaper settles orphaned rows
    }

    if (err instanceof UpstreamGatewayError && err.code === 'CLIENT_CANCELLED') {
      await persistTurnIfAttached({
        store,
        auth,
        input,
        resolvedModel,
        assistantBuffer,
        status: 'CANCELLED',
        statusLabel: `${resolvedModel.id} · Cancelled`,
        usageSummary,
        errorDetail: 'Cancelled mid-stream.',
      });
    } else {
      const code = err instanceof UpstreamGatewayError ? err.code : 'STREAM_ERROR';
      const retryable = err instanceof UpstreamGatewayError ? err.retryable : true;
      const safeMsg = sanitizeMessage(err?.message ?? 'Upstream streaming error.', knownSecrets);

      if (!clientClosed) {
        writeSseEvent(res, 'error', {
          requestId,
          code,
          message: safeMsg,
          retryable,
        });
      }
    }
  } finally {
    if (!settlementStarted) {
      try {
        await settleReservation({ completed: false });
      } catch {
        // Ignore best-effort cleanup failure
      }
    }
    req.off('aborted', onDisconnect);
    res.off('close', onDisconnect);
    if (!res.writableEnded) {
      res.end();
    }
  }
}

async function persistTurnIfAttached({
  store,
  auth,
  input,
  resolvedModel,
  assistantBuffer,
  status,
  statusLabel,
  usageSummary,
  errorDetail,
}) {
  if (!input.conversationId || auth.subjectType !== 'user') return;
  if (!input.userMessageId || !input.assistantMessageId) return;

  const lastUserMsg = [...input.messages].reverse().find((m) => m.role === 'user');
  if (!lastUserMsg) return;

  const now = Date.now();
  const toSave = [
    {
      clientMessageId: input.userMessageId,
      role: 'user',
      content: lastUserMsg.content,
      status: 'COMPLETED',
      statusLabel: 'You',
      modelId: resolvedModel.id,
      providerId: 'sypher-cloud',
      errorDetail: null,
      retryable: false,
      inputTokens: null,
      outputTokens: null,
      totalTokens: null,
      createdAt: now - 1,
    },
  ];

  if (assistantBuffer.length > 0 || status !== 'COMPLETED') {
    toSave.push({
      clientMessageId: input.assistantMessageId,
      role: 'assistant',
      content: assistantBuffer,
      status,
      statusLabel,
      modelId: resolvedModel.id,
      providerId: 'sypher-cloud',
      errorDetail,
      retryable: status !== 'COMPLETED',
      inputTokens: usageSummary?.inputTokens ?? null,
      outputTokens: usageSummary?.outputTokens ?? null,
      totalTokens: usageSummary?.totalTokens ?? null,
      createdAt: now,
    });
  }

  try {
    await store.upsertMessages({
      conversationId: input.conversationId,
      userId: auth.userId,
      messages: toSave,
      activeModelId: resolvedModel.id,
      now,
    });
  } catch {
    // Non-fatal; client also performs idempotent sync on saved conversations
  }
}
