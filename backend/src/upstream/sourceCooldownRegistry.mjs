function readHeader(headers, name) {
  if (!headers) return null;
  if (typeof headers.get === 'function') {
    return headers.get(name);
  }
  const target = name.toLowerCase();
  for (const [k, v] of Object.entries(headers)) {
    if (k.toLowerCase() === target && v !== undefined && v !== null) {
      return Array.isArray(v) ? v[0] : String(v);
    }
  }
  return null;
}

export function parseRetryAfterMs(rawValue, nowMs = Date.now()) {
  if (rawValue === undefined || rawValue === null) return null;
  const trimmed = String(rawValue).trim();
  if (!trimmed) return null;

  if (/^\d+(?:\.\d+)?$/.test(trimmed)) {
    const secs = Number(trimmed);
    if (Number.isFinite(secs) && secs >= 0) {
      return Math.max(1000, Math.ceil(secs * 1000));
    }
    return null;
  }

  const parsedDate = Date.parse(trimmed);
  if (Number.isFinite(parsedDate)) {
    const delta = parsedDate - nowMs;
    return delta > 0 ? Math.max(1000, Math.ceil(delta)) : 1000;
  }
  return null;
}

export function parseDurationToMs(rawValue) {
  if (rawValue === undefined || rawValue === null) return null;
  const trimmed = String(rawValue).trim();
  if (!trimmed) return null;

  const tokenRegex = /(\d+(?:\.\d+)?)(ms|s|m|h|d)/gi;
  let totalMs = 0;
  let matchedChars = 0;
  let match;
  while ((match = tokenRegex.exec(trimmed)) !== null) {
    const num = Number(match[1]);
    const unit = match[2].toLowerCase();
    if (!Number.isFinite(num) || num < 0) return null;
    matchedChars += match[0].length;
    if (unit === 'ms') totalMs += num;
    else if (unit === 's') totalMs += num * 1000;
    else if (unit === 'm') totalMs += num * 60_000;
    else if (unit === 'h') totalMs += num * 3_600_000;
    else if (unit === 'd') totalMs += num * 86_400_000;
  }

  if (matchedChars !== trimmed.replace(/\s+/g, '').length || totalMs <= 0) {
    return null;
  }
  return Math.max(1000, Math.ceil(totalMs));
}

export function parseEpochResetMs(rawValue, nowMs = Date.now()) {
  if (rawValue === undefined || rawValue === null) return null;
  const trimmed = String(rawValue).trim();
  if (!/^\d+(?:\.\d+)?$/.test(trimmed)) return null;
  const num = Number(trimmed);
  if (!Number.isFinite(num) || num <= 0) return null;
  const epochMs = num > 1e12 ? num : num * 1000;
  const delta = epochMs - nowMs;
  return delta > 0 ? Math.max(1000, Math.ceil(delta)) : null;
}

export function nextUtcMidnightEpochMs(nowMs = Date.now()) {
  return (Math.floor(nowMs / 86_400_000) + 1) * 86_400_000;
}

export function utcDayString(nowMs = Date.now()) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

const STATE_PRIORITY = {
  AVAILABLE: 0,
  COOLDOWN: 1,
  DAILY_EXHAUSTED: 2,
  BILLING_BLOCKED: 3,
};

export class SourceCooldownRegistry {
  constructor({ store = null, config, nowFn = () => Date.now() }) {
    this.store = store;
    this.config = config;
    this.nowFn = nowFn;
    this.states = new Map();
    this.dailyHints = new Map();
    this.transientStreak = new Map();
  }

  static sourceScopeKey(sourceId) {
    return `source:${sourceId}`;
  }

  static modelScopeKey(sourceId, upstreamModelId) {
    return `model:${sourceId}::${upstreamModelId}`;
  }

  async loadFromStore() {
    if (!this.store || typeof this.store.getAllSourceCooldowns !== 'function') {
      return;
    }
    const now = this.nowFn();
    const rows = await this.store.getAllSourceCooldowns({ now });
    this.states.clear();
    this.dailyHints.clear();
    for (const row of rows) {
      if (this._isRowActive(row, now)) {
        this.states.set(row.scopeKey, row);
      }
      if (Number.isFinite(row.dailyRequestsRemaining)) {
        this.dailyHints.set(row.sourceId, {
          remaining: row.dailyRequestsRemaining,
          dayUtc: row.dailyWindowDayUtc ?? utcDayString(now),
        });
      }
    }
  }

  _isRowActive(row, now) {
    if (!row) return false;
    if (row.availabilityState === 'AVAILABLE') return false;
    if (row.billingBlocked) {
      return !row.cooldownUntilEpochMs || row.cooldownUntilEpochMs > now;
    }
    return Number.isFinite(row.cooldownUntilEpochMs) && row.cooldownUntilEpochMs > now;
  }

  async _persistState(entry) {
    const now = this.nowFn();
    const row = {
      scopeKey: entry.scopeKey,
      sourceId: entry.sourceId,
      modelId: entry.modelId ?? null,
      availabilityState: entry.availabilityState,
      cooldownUntilEpochMs: entry.cooldownUntilEpochMs ?? null,
      cooldownReason: entry.cooldownReason ?? null,
      dailyRequestsRemaining: entry.dailyRequestsRemaining ?? null,
      dailyWindowDayUtc: entry.dailyWindowDayUtc ?? utcDayString(now),
      billingBlocked: Boolean(entry.billingBlocked),
      lastHttpStatus: entry.lastHttpStatus ?? null,
      updatedAt: now,
    };

    if (row.availabilityState === 'AVAILABLE' && !row.billingBlocked) {
      this.states.delete(row.scopeKey);
    } else {
      this.states.set(row.scopeKey, row);
    }

    if (Number.isFinite(row.dailyRequestsRemaining)) {
      this.dailyHints.set(row.sourceId, {
        remaining: row.dailyRequestsRemaining,
        dayUtc: row.dailyWindowDayUtc,
      });
    }

    if (this.store && typeof this.store.upsertSourceCooldown === 'function') {
      await this.store.upsertSourceCooldown(row);
    }
    return row;
  }

  getCandidateStatus({ sourceId, upstreamModelId }, now = this.nowFn()) {
    const sourceRow = this.states.get(SourceCooldownRegistry.sourceScopeKey(sourceId));
    const modelRow = upstreamModelId
      ? this.states.get(SourceCooldownRegistry.modelScopeKey(sourceId, upstreamModelId))
      : null;

    const active = [];
    if (sourceRow && this._isRowActive(sourceRow, now)) {
      active.push(sourceRow);
    } else if (sourceRow) {
      this.states.delete(sourceRow.scopeKey);
    }

    if (modelRow && this._isRowActive(modelRow, now)) {
      active.push(modelRow);
    } else if (modelRow) {
      this.states.delete(modelRow.scopeKey);
    }

    if (active.length === 0) {
      const hint = this.dailyHints.get(sourceId);
      return {
        available: true,
        availabilityState: 'available',
        cooldownUntilEpochMs: null,
        cooldownReason: null,
        dailyRemainingHint: hint && hint.dayUtc === utcDayString(now) ? hint.remaining : null,
      };
    }

    active.sort((a, b) => {
      const prioDiff = (STATE_PRIORITY[b.availabilityState] ?? 0) - (STATE_PRIORITY[a.availabilityState] ?? 0);
      if (prioDiff !== 0) return prioDiff;
      return (b.cooldownUntilEpochMs ?? 0) - (a.cooldownUntilEpochMs ?? 0);
    });

    const top = active[0];
    const hint = this.dailyHints.get(sourceId);
    return {
      available: false,
      availabilityState: top.availabilityState.toLowerCase(),
      cooldownUntilEpochMs: top.cooldownUntilEpochMs ?? null,
      cooldownReason: top.cooldownReason ?? null,
      dailyRemainingHint: hint && hint.dayUtc === utcDayString(now) ? hint.remaining : top.dailyRequestsRemaining ?? null,
    };
  }

  isAvailable(candidate, now = this.nowFn()) {
    return this.getCandidateStatus(candidate, now).available;
  }

  getSourceSummary(sourceId, now = this.nowFn()) {
    const status = this.getCandidateStatus({ sourceId, upstreamModelId: null }, now);
    return {
      sourceId,
      availabilityState: status.availabilityState,
      cooldownUntilEpochMs: status.cooldownUntilEpochMs,
      cooldownReason: status.cooldownReason,
      dailyRemainingHint: status.dailyRemainingHint,
    };
  }

  async recordOpenRouterKeyProbe({ remainingDailyFreeRequests }, now = this.nowFn()) {
    if (!Number.isFinite(remainingDailyFreeRequests)) return;
    const rem = Math.max(0, Math.trunc(remainingDailyFreeRequests));
    const dayUtc = utcDayString(now);
    this.dailyHints.set('openrouter', { remaining: rem, dayUtc });

    const scopeKey = SourceCooldownRegistry.sourceScopeKey('openrouter');
    if (rem <= 0) {
      await this._persistState({
        scopeKey,
        sourceId: 'openrouter',
        availabilityState: 'DAILY_EXHAUSTED',
        cooldownUntilEpochMs: nextUtcMidnightEpochMs(now),
        cooldownReason: 'OPENROUTER_DAILY_FREE_LIMIT_REACHED',
        dailyRequestsRemaining: 0,
        dailyWindowDayUtc: dayUtc,
        billingBlocked: false,
        lastHttpStatus: 200,
      });
    } else {
      const existing = this.states.get(scopeKey);
      if (existing && existing.availabilityState === 'DAILY_EXHAUSTED') {
        await this._persistState({
          scopeKey,
          sourceId: 'openrouter',
          availabilityState: 'AVAILABLE',
          cooldownUntilEpochMs: null,
          cooldownReason: null,
          dailyRequestsRemaining: rem,
          dailyWindowDayUtc: dayUtc,
          billingBlocked: false,
          lastHttpStatus: 200,
        });
      }
    }
  }

  async recordSuccess({ sourceId, upstreamModelId = null, headers = null }, now = this.nowFn()) {
    const remainingRequestsRaw = readHeader(headers, 'x-ratelimit-remaining-requests');
    const resetRequestsRaw = readHeader(headers, 'x-ratelimit-reset-requests');
    const parsedRemaining =
      remainingRequestsRaw !== null && /^\d+$/.test(remainingRequestsRaw.trim())
        ? Number.parseInt(remainingRequestsRaw.trim(), 10)
        : null;

    if (parsedRemaining !== null) {
      this.dailyHints.set(sourceId, {
        remaining: parsedRemaining,
        dayUtc: utcDayString(now),
      });
    }

    if (parsedRemaining === 0) {
      const resetMs =
        parseDurationToMs(resetRequestsRaw) ??
        parseRetryAfterMs(readHeader(headers, 'retry-after'), now) ??
        Math.max(60_000, nextUtcMidnightEpochMs(now) - now);
      await this._persistState({
        scopeKey: SourceCooldownRegistry.sourceScopeKey(sourceId),
        sourceId,
        availabilityState: 'DAILY_EXHAUSTED',
        cooldownUntilEpochMs: now + Math.min(resetMs, 86_400_000),
        cooldownReason: 'PROVIDER_DAILY_REQUEST_LIMIT_EXHAUSTED',
        dailyRequestsRemaining: 0,
        dailyWindowDayUtc: utcDayString(now),
        billingBlocked: false,
        lastHttpStatus: 200,
      });
      return;
    }

    // Clear transient model cooldown & streak after a successful response
    if (upstreamModelId) {
      const mKey = SourceCooldownRegistry.modelScopeKey(sourceId, upstreamModelId);
      this.transientStreak.delete(mKey);
      this.transientStreak.delete(SourceCooldownRegistry.sourceScopeKey(sourceId));
      if (this.states.has(mKey)) {
        await this._persistState({
          scopeKey: mKey,
          sourceId,
          modelId: upstreamModelId,
          availabilityState: 'AVAILABLE',
          cooldownUntilEpochMs: null,
          cooldownReason: null,
          dailyRequestsRemaining: parsedRemaining,
          billingBlocked: false,
          lastHttpStatus: 200,
        });
      }
    }
  }

  async recordUpstreamFailure(
    { sourceId, upstreamModelId = null, status = null, code = null, headers = null, limitSource = null },
    now = this.nowFn(),
  ) {
    const defaultCooldownMs = (this.config?.routing?.sourceCooldownDefaultSeconds ?? 60) * 1000;
    const transientCooldownMs = (this.config?.routing?.transientErrorCooldownSeconds ?? 15) * 1000;
    const billingCooldownMs = (this.config?.routing?.billingBlockedCooldownSeconds ?? 86_400) * 1000;

    const retryAfterMs = parseRetryAfterMs(readHeader(headers, 'retry-after'), now);
    const resetEpochMs = parseEpochResetMs(readHeader(headers, 'x-ratelimit-reset'), now);
    const resetReqDurationMs = parseDurationToMs(readHeader(headers, 'x-ratelimit-reset-requests'));
    const resetTokDurationMs = parseDurationToMs(readHeader(headers, 'x-ratelimit-reset-tokens'));

    const remainingRequestsRaw = readHeader(headers, 'x-ratelimit-remaining-requests');
    const parsedRemaining =
      remainingRequestsRaw !== null && /^\d+$/.test(remainingRequestsRaw.trim())
        ? Number.parseInt(remainingRequestsRaw.trim(), 10)
        : null;

    if (status === 402 || code === 'UPSTREAM_BILLING_REQUIRED') {
      return this._persistState({
        scopeKey: SourceCooldownRegistry.sourceScopeKey(sourceId),
        sourceId,
        availabilityState: 'BILLING_BLOCKED',
        cooldownUntilEpochMs: now + billingCooldownMs,
        cooldownReason: 'UPSTREAM_402_PAYMENT_REQUIRED',
        dailyRequestsRemaining: parsedRemaining,
        billingBlocked: true,
        lastHttpStatus: status ?? 402,
      });
    }

    if (status === 429 || code === 'UPSTREAM_RATE_LIMITED') {
      const normalizedLimitSource = typeof limitSource === 'string' ? limitSource.toLowerCase() : '';
      const isModelScopedPool =
        Boolean(upstreamModelId) &&
        (normalizedLimitSource === 'upstream_provider_shared_pool' ||
          normalizedLimitSource.includes('upstream'));
      const isDaily =
        parsedRemaining === 0 ||
        normalizedLimitSource.includes('daily') ||
        normalizedLimitSource.includes('free_model_daily');

      const delayMs = Math.min(
        86_400_000,
        retryAfterMs ??
          resetEpochMs ??
          (isDaily ? resetReqDurationMs ?? Math.max(60_000, nextUtcMidnightEpochMs(now) - now) : null) ??
          resetTokDurationMs ??
          resetReqDurationMs ??
          defaultCooldownMs,
      );

      if (isModelScopedPool) {
        return this._persistState({
          scopeKey: SourceCooldownRegistry.modelScopeKey(sourceId, upstreamModelId),
          sourceId,
          modelId: upstreamModelId,
          availabilityState: 'COOLDOWN',
          cooldownUntilEpochMs: now + delayMs,
          cooldownReason: 'UPSTREAM_MODEL_POOL_RATE_LIMITED',
          dailyRequestsRemaining: parsedRemaining,
          billingBlocked: false,
          lastHttpStatus: 429,
        });
      }

      return this._persistState({
        scopeKey: SourceCooldownRegistry.sourceScopeKey(sourceId),
        sourceId,
        availabilityState: isDaily ? 'DAILY_EXHAUSTED' : 'COOLDOWN',
        cooldownUntilEpochMs: now + delayMs,
        cooldownReason: isDaily ? 'PROVIDER_DAILY_LIMIT_EXCEEDED' : 'PROVIDER_RATE_LIMITED',
        dailyRequestsRemaining: isDaily ? 0 : parsedRemaining,
        billingBlocked: false,
        lastHttpStatus: 429,
      });
    }

    if (status === 401 || status === 403 || code === 'UPSTREAM_AUTH_ERROR') {
      if ((this.config?.billingMode ?? 'FREE_ONLY') !== 'FREE_ONLY') {
        return null;
      }
      return this._persistState({
        scopeKey: SourceCooldownRegistry.sourceScopeKey(sourceId),
        sourceId,
        availabilityState: 'COOLDOWN',
        cooldownUntilEpochMs: now + Math.max(60_000, defaultCooldownMs),
        cooldownReason: 'UPSTREAM_AUTH_ERROR',
        dailyRequestsRemaining: parsedRemaining,
        billingBlocked: false,
        lastHttpStatus: status ?? 401,
      });
    }

    // Transient 5xx / timeout / network errors cool down the specific model (or source if unknown)
    const scopeKey = upstreamModelId
      ? SourceCooldownRegistry.modelScopeKey(sourceId, upstreamModelId)
      : SourceCooldownRegistry.sourceScopeKey(sourceId);
    const streak = (this.transientStreak.get(scopeKey) ?? 0) + 1;
    this.transientStreak.set(scopeKey, streak);

    const threshold = (this.config?.billingMode ?? 'FREE_ONLY') === 'FREE_ONLY' ? 1 : 2;
    if (streak < threshold) {
      return null;
    }

    return this._persistState({
      scopeKey,
      sourceId,
      modelId: upstreamModelId ?? null,
      availabilityState: 'COOLDOWN',
      cooldownUntilEpochMs: now + Math.min(3_600_000, retryAfterMs ?? transientCooldownMs),
      cooldownReason: code ?? (status ? `UPSTREAM_HTTP_${status}` : 'UPSTREAM_TRANSIENT_FAILURE'),
      dailyRequestsRemaining: parsedRemaining,
      billingBlocked: false,
      lastHttpStatus: status ?? null,
    });
  }
}
