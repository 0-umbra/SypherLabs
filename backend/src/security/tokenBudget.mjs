const PRE_OUTPUT_ZERO_TOKEN_ERRORS = new Set([
  'UPSTREAM_RATE_LIMITED',
  'UPSTREAM_BILLING_REQUIRED',
  'BILLING_GUARD_BLOCKED',
  'UPSTREAM_UNAVAILABLE',
  'UPSTREAM_REJECTED',
  'UPSTREAM_REDIRECT_BLOCKED',
  'UPSTREAM_NETWORK_ERROR',
  'UPSTREAM_EMPTY_RESPONSE',
]);

export function estimateInputTokens(messages, systemDirective = null) {
  let totalChars = typeof systemDirective === 'string' ? systemDirective.length : 0;
  let count = systemDirective ? 1 : 0;
  if (Array.isArray(messages)) {
    for (const msg of messages) {
      count += 1;
      totalChars += typeof msg?.role === 'string' ? msg.role.length : 0;
      totalChars += typeof msg?.content === 'string' ? msg.content.length : 0;
    }
  }
  return Math.max(8, Math.ceil(totalChars / 3) + count * 8);
}

export function computeStreamTokenReservation({
  messages,
  systemDirective = null,
  config,
  isUser,
}) {
  const estimatedInputTokens = estimateInputTokens(messages, systemDirective);
  const outputReserve = isUser
    ? config.quotas.userReservationOutputTokens
    : config.quotas.guestReservationOutputTokens;
  const rawBudget = estimatedInputTokens + outputReserve;
  const enforcedCap = isUser
    ? config.quotas.userDailyTokens
    : Math.min(config.quotas.guestDailyTokens, config.quotas.guestNetworkDailyTokens);

  // Never clamp below estimatedInputTokens so oversized prompts cannot slip past remaining quota.
  const reservedTokens = Math.max(
    estimatedInputTokens,
    Math.min(rawBudget, Math.max(0, enforcedCap)),
  );

  return {
    estimatedInputTokens,
    reservedTokens,
  };
}

export function computeStreamTokenSettlement({
  completed = false,
  err = null,
  emittedDelta = false,
  assistantCharsEmitted = 0,
  usageSummary = null,
  estimatedInputTokens = 8,
  reservedTokens = 0,
  interruptedOutputBufferTokens = 128,
}) {
  const errCode = typeof err?.code === 'string' ? err.code : null;

  // 1. Server credential rejection or billing guard block before any AI work -> refund request + release all reserved tokens
  if (
    !completed &&
    !emittedDelta &&
    !usageSummary &&
    (errCode === 'UPSTREAM_AUTH_ERROR' || errCode === 'BILLING_GUARD_BLOCKED')
  ) {
    return {
      actualTokens: 0,
      refundRequest: true,
      outcomeReason: errCode,
    };
  }

  // 2. Normal completion: trust provider-reported usage; fall back conservatively only if missing
  if (completed) {
    if (usageSummary) {
      const hasTotal = Number.isFinite(usageSummary.totalTokens);
      const hasParts =
        Number.isFinite(usageSummary.inputTokens) || Number.isFinite(usageSummary.outputTokens);
      if (hasTotal || hasParts) {
        const reported = hasTotal
          ? usageSummary.totalTokens
          : (usageSummary.inputTokens ?? 0) + (usageSummary.outputTokens ?? 0);
        return {
          actualTokens: Math.max(0, Math.trunc(reported)),
          refundRequest: false,
          outcomeReason: 'COMPLETED',
        };
      }
    }
    const estimatedCompleted =
      estimatedInputTokens + Math.max(1, Math.ceil(assistantCharsEmitted / 3));
    return {
      actualTokens: Math.max(1, estimatedCompleted),
      refundRequest: false,
      outcomeReason: 'COMPLETED_ESTIMATED',
    };
  }

  // 3. Upstream HTTP rejection or connection error before any output or usage arrived
  if (!emittedDelta && !usageSummary && errCode && PRE_OUTPUT_ZERO_TOKEN_ERRORS.has(errCode)) {
    return {
      actualTokens: 0,
      refundRequest: false,
      outcomeReason: errCode,
    };
  }

  // 4. Interrupted, cancelled, timed-out, or errored mid-stream:
  // Use provider total if already emitted; otherwise apply conservative accounting policy
  // so potentially consumed prompt/partial output tokens are not silently released for free.
  if (usageSummary && Number.isFinite(usageSummary.totalTokens)) {
    return {
      actualTokens: Math.max(0, Math.trunc(usageSummary.totalTokens)),
      refundRequest: false,
      outcomeReason: errCode ?? 'INTERRUPTED',
    };
  }

  const inputBase =
    usageSummary && Number.isFinite(usageSummary.inputTokens)
      ? Math.max(0, Math.trunc(usageSummary.inputTokens))
      : estimatedInputTokens;

  let outputEstimate = 0;
  if (usageSummary && Number.isFinite(usageSummary.outputTokens)) {
    outputEstimate = Math.max(0, Math.trunc(usageSummary.outputTokens));
  } else if (emittedDelta) {
    outputEstimate =
      Math.max(1, Math.ceil(assistantCharsEmitted / 3)) + Math.max(0, interruptedOutputBufferTokens);
  }

  const conservativeActual = Math.min(Math.max(0, reservedTokens), inputBase + outputEstimate);
  return {
    actualTokens: conservativeActual,
    refundRequest: false,
    outcomeReason: errCode ?? 'CLIENT_INTERRUPTED',
  };
}
