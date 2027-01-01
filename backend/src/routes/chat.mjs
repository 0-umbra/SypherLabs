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
import { assertDispatchEligible, BillingGuardError } from '../upstream/billingGuard.mjs';
import { streamUpstreamChat, UpstreamGatewayError } from '../upstream/providerRouter.mjs';
import { parseRetryAfterMs } from '../upstream/sourceCooldownRegistry.mjs';

function writeSseEvent(res, event, data) {
  if (res.writableEnded || res.destroyed) return;
  res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
}

function toDbBillingTier(billingTier) {
  if (billingTier === 'free') return 'FREE';
  if (billingTier === 'paid') return 'PAID';
  return 'UNKNOWN';
}

export async function handleChatStream(
  req,
  res,
  { store, config, rateLimiter, catalogService, cooldownRegistry = null },
) {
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

  if (cooldownRegistry && typeof cooldownRegistry.syncFromStore === 'function') {
    await cooldownRegistry.syncFromStore();
  }

  // Verify model belongs to genuinely configured & billing-eligible server sources
  const catalog = await catalogService.getCatalog();
  if (catalog.configuredProviders.length === 0) {
    if ((config.billingStatus?.blockedSources?.length ?? 0) > 0) {
      throw new HttpError(
        403,
        'BILLING_GUARD_BLOCKED',
        'All configured upstream providers are blocked under SYPHER_BILLING_MODE=FREE_ONLY.',
      );
    }
    throw new HttpError(
      503,
      'GATEWAY_NOT_CONFIGURED',
      'Sypher Cloud has no upstream AI providers configured on this server.',
    );
  }

  const resolution = catalogService.resolveCandidatesForRequest({
    catalog,
    modelId: input.modelId,
    sourceId: input.sourceId,
    allowFallback: input.allowFallback,
  });

  if (resolution.outcome === 'NOT_FOUND') {
    if (catalog.status === 'error' && (catalog._internalModels?.length ?? 0) === 0) {
      throw new HttpError(
        503,
        'UPSTREAM_UNAVAILABLE',
        'Configured upstream AI providers are currently unreachable. Please try again shortly.',
      );
    }
    throw new HttpError(400, 'MODEL_NOT_AVAILABLE', resolution.reason);
  }
  if (resolution.outcome === 'BILLING_BLOCKED') {
    throw new HttpError(403, 'BILLING_GUARD_BLOCKED', resolution.reason);
  }
  if (resolution.outcome === 'ALL_COOLDOWN') {
    throw new HttpError(
      429,
      'ALL_FREE_SOURCES_COOLDOWN',
      'All eligible free providers for this model are temporarily cooling down. Please retry shortly.',
      { retryAfterSeconds: resolution.retryAfterSeconds },
    );
  }
  if (resolution.outcome === 'ALL_BILLING_BLOCKED') {
    throw new HttpError(
      503,
      'UPSTREAM_BILLING_REQUIRED',
      'All eligible upstream sources for this model are blocked by upstream billing errors.',
      { retryAfterSeconds: resolution.retryAfterSeconds },
    );
  }

  const initialCandidate = resolution.candidates[0];
  let fallbackUsed =
    initialCandidate.id !== resolution.primary.id ||
    initialCandidate.sourceId !== resolution.primary.sourceId;

  // Atomically reserve request slot + conservative token budget ONCE per request BEFORE streaming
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
    sourceId: initialCandidate.sourceId,
    resolvedModelId: initialCandidate.id,
    billingTier: toDbBillingTier(initialCandidate.billingTier),
    billingMode: config.billingMode,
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
      streamAbort.abort(
        new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected.', {
          status: 499,
          retryable: false,
        }),
      );
    }
  };
  req.on('aborted', onDisconnect);
  res.on('close', onDisconnect);

  let activeCandidate = initialCandidate;
  let assistantBuffer = '';
  let usageSummary = null;
  let emittedDelta = false;
  let streamStartedForClient = false;
  let finalized = false;
  let settlementStarted = false;

  const ensureClientStarted = (candidate, usedFallback) => {
    if (streamStartedForClient) return;
    streamStartedForClient = true;
    activeCandidate = candidate;
    fallbackUsed = usedFallback;
    writeSseEvent(res, 'start', {
      requestId,
      modelId: candidate.id,
      upstreamModelId: candidate.upstreamModelId,
      provider: candidate.provider,
      sourceId: candidate.sourceId,
      billingTier: candidate.billingTier,
      fallbackUsed: usedFallback,
    });
  };

  const settleReservation = async ({ completed = false, err = null, resolvedCandidate = activeCandidate } = {}) => {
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
      sourceId: resolvedCandidate?.sourceId ?? null,
      resolvedModelId: resolvedCandidate?.id ?? null,
      billingTier: resolvedCandidate ? toDbBillingTier(resolvedCandidate.billingTier) : null,
      now: Date.now(),
    });
  };

  try {
    if (clientClosed) {
      throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected before stream start.', {
        status: 499,
        retryable: false,
      });
    }

    setSecurityHeaders(res, config, req);
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-store, no-transform',
      Connection: 'keep-alive',
      'X-Accel-Buffering': 'no',
    });

    let lastAttemptError = null;

    for (let attemptIdx = 0; attemptIdx < resolution.candidates.length; attemptIdx += 1) {
      if (clientClosed) {
        throw new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected.', {
          status: 499,
          retryable: false,
        });
      }

      const candidate = resolution.candidates[attemptIdx];
      const attemptFallbackUsed =
        attemptIdx > 0 ||
        candidate.id !== resolution.primary.id ||
        candidate.sourceId !== resolution.primary.sourceId;

      if (attemptIdx > 0 && cooldownRegistry && typeof cooldownRegistry.syncFromStore === 'function') {
        await cooldownRegistry.syncFromStore();
      }

      if (cooldownRegistry && !cooldownRegistry.isAvailable(candidate)) {
        lastAttemptError = new UpstreamGatewayError(
          'UPSTREAM_RATE_LIMITED',
          `Source '${candidate.sourceId}' entered cooldown before dispatch.`,
          { status: 429, retryable: true },
        );
        continue;
      }

      try {
        assertDispatchEligible(candidate, config, { plugins: null, fallbackModels: null });
      } catch (guardErr) {
        lastAttemptError =
          guardErr instanceof BillingGuardError
            ? new UpstreamGatewayError(guardErr.code, guardErr.message, {
                status: guardErr.status,
                retryable: false,
              })
            : guardErr;
        if (attemptIdx + 1 < resolution.candidates.length && input.allowFallback !== false) {
          continue;
        }
        throw lastAttemptError;
      }

      activeCandidate = candidate;
      fallbackUsed = attemptFallbackUsed;
      const attemptStartedAt = Date.now();
      const attemptScopeEpoch =
        typeof cooldownRegistry?.getScopeEpoch === 'function'
          ? cooldownRegistry.getScopeEpoch(candidate.sourceId, candidate.upstreamModelId)
          : null;

      try {
        const result = await streamUpstreamChat({
          candidate,
          messages: input.messages,
          systemDirective: input.systemDirective,
          config,
          clientSignal: streamAbort.signal,
          knownSecrets,
          onDelta(text) {
            if (clientClosed) return;
            ensureClientStarted(candidate, attemptFallbackUsed);
            emittedDelta = true;
            assistantBuffer += text;
            writeSseEvent(res, 'delta', { text });
          },
        });

        if (clientClosed) {
          break;
        }

        ensureClientStarted(candidate, attemptFallbackUsed);
        finalized = true;
        usageSummary = result.usage ?? usageSummary;

        if (usageSummary) {
          writeSseEvent(res, 'usage', usageSummary);
        }

        if (cooldownRegistry) {
          await cooldownRegistry.recordSuccess({
            sourceId: candidate.sourceId,
            upstreamModelId: candidate.upstreamModelId,
            headers: result.headers ?? null,
            startedAt: attemptStartedAt,
            expectedScopeEpoch: attemptScopeEpoch,
          });
        }

        await settleReservation({ completed: true, resolvedCandidate: candidate });

        await persistTurnIfAttached({
          store,
          auth,
          input,
          resolvedModel: candidate,
          assistantBuffer,
          status: 'COMPLETED',
          statusLabel: `${candidate.id} · Completed`,
          usageSummary,
          errorDetail: null,
        });

        const quota = await buildQuotaPayload(store, config, auth);
        writeSseEvent(res, 'done', {
          requestId,
          modelId: candidate.id,
          upstreamModelId: candidate.upstreamModelId,
          provider: candidate.provider,
          sourceId: candidate.sourceId,
          billingTier: candidate.billingTier,
          fallbackUsed: attemptFallbackUsed,
          finishReason: result.finishReason,
          usage: usageSummary,
          quota,
        });
        break;
      } catch (attemptErr) {
        lastAttemptError = attemptErr;

        if (
          (attemptErr instanceof UpstreamGatewayError && attemptErr.code === 'CLIENT_CANCELLED') ||
          clientClosed
        ) {
          throw attemptErr;
        }

        if (
          cooldownRegistry &&
          attemptErr instanceof UpstreamGatewayError &&
          attemptErr.code !== 'BILLING_GUARD_BLOCKED'
        ) {
          await cooldownRegistry.recordUpstreamFailure({
            sourceId: candidate.sourceId,
            upstreamModelId: candidate.upstreamModelId,
            status: attemptErr.status ?? null,
            code: attemptErr.code ?? null,
            headers: attemptErr.headers ?? null,
            limitSource: attemptErr.limitSource ?? null,
          });
        }

        // Strict pre-output failover invariant: NEVER switch models once any user-visible output or start frame was emitted
        if (emittedDelta || streamStartedForClient || usageSummary) {
          throw attemptErr;
        }

        if (input.allowFallback !== false && attemptIdx + 1 < resolution.candidates.length) {
          continue;
        }

        throw attemptErr;
      }
    }

    if (!finalized && !clientClosed) {
      throw (
        lastAttemptError ??
        new UpstreamGatewayError(
          'ALL_FREE_SOURCES_COOLDOWN',
          'All eligible free sources are currently unavailable.',
          { status: 429, retryable: true },
        )
      );
    }

    if (clientClosed && !finalized) {
      await settleReservation({
        completed: false,
        err: new UpstreamGatewayError('CLIENT_CANCELLED', 'Client disconnected.', {
          status: 499,
          retryable: false,
        }),
        resolvedCandidate: activeCandidate,
      });
      await persistTurnIfAttached({
        store,
        auth,
        input,
        resolvedModel: activeCandidate,
        assistantBuffer,
        status: 'CANCELLED',
        statusLabel: `${activeCandidate.id} · Cancelled`,
        usageSummary,
        errorDetail: 'Cancelled mid-stream.',
      });
    } else if (!finalized && !settlementStarted) {
      await settleReservation({ completed: false, resolvedCandidate: activeCandidate });
    }
  } catch (err) {
    try {
      await settleReservation({ completed: false, err, resolvedCandidate: activeCandidate });
    } catch {
      // Best-effort settlement on unexpected storage error; stale reaper settles orphaned rows
    }

    if (err instanceof UpstreamGatewayError && err.code === 'CLIENT_CANCELLED') {
      await persistTurnIfAttached({
        store,
        auth,
        input,
        resolvedModel: activeCandidate,
        assistantBuffer,
        status: 'CANCELLED',
        statusLabel: `${activeCandidate.id} · Cancelled`,
        usageSummary,
        errorDetail: 'Cancelled mid-stream.',
      });
    } else {
      const code = err instanceof UpstreamGatewayError ? err.code : 'STREAM_ERROR';
      const retryable = err instanceof UpstreamGatewayError ? err.retryable : true;
      const safeMsg = sanitizeMessage(err?.message ?? 'Upstream streaming error.', knownSecrets);
      const retryMs = err?.headers ? parseRetryAfterMs(err.headers.get?.('retry-after')) : null;
      const retryAfterSeconds = retryMs ? Math.max(1, Math.ceil(retryMs / 1000)) : null;

      if (!clientClosed) {
        writeSseEvent(res, 'error', {
          requestId,
          code,
          message: safeMsg,
          retryable,
          ...(retryAfterSeconds != null ? { retryAfterSeconds } : {}),
          modelId: activeCandidate.id,
          sourceId: activeCandidate.sourceId,
          billingTier: activeCandidate.billingTier,
        });
      }
    }
  } finally {
    if (!settlementStarted) {
      try {
        await settleReservation({ completed: false, resolvedCandidate: activeCandidate });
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
  const billingTier = toDbBillingTier(resolvedModel?.billingTier);
  const sourceId = resolvedModel?.sourceId ?? null;

  const toSave = [
    {
      clientMessageId: input.userMessageId,
      role: 'user',
      content: lastUserMsg.content,
      status: 'COMPLETED',
      statusLabel: 'You',
      modelId: resolvedModel.id,
      providerId: 'sypher-cloud',
      sourceId,
      billingTier,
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
      sourceId,
      billingTier,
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
