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

export const COOLDOWN_STATE_PRIORITY = {
  AVAILABLE: 0,
  COOLDOWN: 1,
  DAILY_EXHAUSTED: 2,
  BILLING_BLOCKED: 3,
};

export function mapSourceCooldownRow(row) {
  return {
    scopeKey: row.scope_key,
    sourceId: row.source_id,
    modelId: row.model_id ?? null,
    availabilityState: row.availability_state,
    cooldownUntilEpochMs:
      row.cooldown_until_epoch_ms != null ? Number(row.cooldown_until_epoch_ms) : null,
    cooldownReason: row.cooldown_reason ?? null,
    dailyRequestsRemaining:
      row.daily_requests_remaining != null ? Number(row.daily_requests_remaining) : null,
    dailyWindowDayUtc: row.daily_window_day_utc ?? null,
    billingBlocked: Boolean(row.billing_blocked),
    lastHttpStatus: row.last_http_status != null ? Number(row.last_http_status) : null,
    updatedAt: Number(row.updated_at),
  };
}

export function isSourceCooldownRowActive(row, now) {
  if (!row || row.availabilityState === 'AVAILABLE') return false;
  if (row.billingBlocked || row.availabilityState === 'BILLING_BLOCKED') {
    return !row.cooldownUntilEpochMs || row.cooldownUntilEpochMs > now;
  }
  return Number.isFinite(row.cooldownUntilEpochMs) && row.cooldownUntilEpochMs > now;
}

export function mergeSourceCooldownState(existingMapped, incoming) {
  if (incoming.availabilityState === 'AVAILABLE') {
    if (!existingMapped) {
      return { skipWrite: true, row: null };
    }
    if (existingMapped.billingBlocked || existingMapped.availabilityState === 'BILLING_BLOCKED') {
      return { skipWrite: true, row: existingMapped };
    }
    if (incoming.expectedPrevState && existingMapped.availabilityState !== incoming.expectedPrevState) {
      return { skipWrite: true, row: existingMapped };
    }
    if (incoming.ifUpdatedAtLte != null && existingMapped.updatedAt > incoming.ifUpdatedAtLte) {
      return { skipWrite: true, row: existingMapped };
    }
    return {
      skipWrite: false,
      row: {
        scopeKey: incoming.scopeKey,
        sourceId: incoming.sourceId,
        modelId: incoming.modelId ?? existingMapped.modelId ?? null,
        availabilityState: 'AVAILABLE',
        cooldownUntilEpochMs: null,
        cooldownReason: null,
        dailyRequestsRemaining:
          incoming.dailyRequestsRemaining ?? existingMapped.dailyRequestsRemaining ?? null,
        dailyWindowDayUtc:
          incoming.dailyWindowDayUtc ?? existingMapped.dailyWindowDayUtc ?? null,
        billingBlocked: false,
        lastHttpStatus: incoming.lastHttpStatus ?? 200,
        updatedAt: Math.max(incoming.updatedAt, existingMapped.updatedAt),
      },
    };
  }

  if (!existingMapped || !isSourceCooldownRowActive(existingMapped, incoming.updatedAt)) {
    return {
      skipWrite: false,
      row: {
        scopeKey: incoming.scopeKey,
        sourceId: incoming.sourceId,
        modelId: incoming.modelId ?? null,
        availabilityState: incoming.availabilityState,
        cooldownUntilEpochMs: incoming.cooldownUntilEpochMs ?? null,
        cooldownReason: incoming.cooldownReason ?? null,
        dailyRequestsRemaining: incoming.dailyRequestsRemaining ?? null,
        dailyWindowDayUtc: incoming.dailyWindowDayUtc ?? null,
        billingBlocked: Boolean(incoming.billingBlocked),
        lastHttpStatus: incoming.lastHttpStatus ?? null,
        updatedAt: incoming.updatedAt,
      },
    };
  }

  const existingPrio = COOLDOWN_STATE_PRIORITY[existingMapped.availabilityState] ?? 0;
  const incomingPrio = COOLDOWN_STATE_PRIORITY[incoming.availabilityState] ?? 0;
  const existingUntil = existingMapped.cooldownUntilEpochMs ?? 0;
  const incomingUntil = incoming.cooldownUntilEpochMs ?? 0;

  let mergedUntil;
  if (existingMapped.cooldownUntilEpochMs != null && incoming.cooldownUntilEpochMs != null) {
    mergedUntil = Math.max(existingUntil, incomingUntil);
  } else if (existingPrio > incomingPrio) {
    mergedUntil = existingMapped.cooldownUntilEpochMs ?? null;
  } else {
    mergedUntil = incoming.cooldownUntilEpochMs ?? existingMapped.cooldownUntilEpochMs ?? null;
  }

  let mergedRemaining;
  if (
    existingMapped.dailyWindowDayUtc === incoming.dailyWindowDayUtc &&
    existingMapped.dailyRequestsRemaining != null &&
    incoming.dailyRequestsRemaining != null
  ) {
    mergedRemaining = Math.min(
      existingMapped.dailyRequestsRemaining,
      incoming.dailyRequestsRemaining,
    );
  } else if (incoming.dailyRequestsRemaining != null) {
    mergedRemaining = incoming.dailyRequestsRemaining;
  } else {
    mergedRemaining = existingMapped.dailyRequestsRemaining ?? null;
  }

  let winningState = incoming.availabilityState;
  let winningBillingBlocked = Boolean(incoming.billingBlocked);
  let winningReason = incoming.cooldownReason ?? null;
  let winningStatus = incoming.lastHttpStatus ?? null;

  if (existingPrio > incomingPrio) {
    winningState = existingMapped.availabilityState;
    winningBillingBlocked = existingMapped.billingBlocked;
    winningReason = existingMapped.cooldownReason ?? null;
    winningStatus = existingMapped.lastHttpStatus ?? null;
  } else if (existingPrio === incomingPrio && existingUntil > incomingUntil) {
    winningReason = existingMapped.cooldownReason ?? incoming.cooldownReason ?? null;
    winningStatus = existingMapped.lastHttpStatus ?? incoming.lastHttpStatus ?? null;
  }

  return {
    skipWrite: false,
    row: {
      scopeKey: incoming.scopeKey,
      sourceId: incoming.sourceId,
      modelId: incoming.modelId ?? existingMapped.modelId ?? null,
      availabilityState: winningState,
      cooldownUntilEpochMs: mergedUntil,
      cooldownReason: winningReason,
      dailyRequestsRemaining: mergedRemaining,
      dailyWindowDayUtc: incoming.dailyWindowDayUtc ?? existingMapped.dailyWindowDayUtc ?? null,
      billingBlocked: winningBillingBlocked,
      lastHttpStatus: winningStatus,
      updatedAt: Math.max(incoming.updatedAt, existingMapped.updatedAt),
    },
  };
}

export class SourceCooldownRegistry {
  constructor({ store = null, config, nowFn = () => Date.now() }) {
    this.store = store;
    this.config = config;
    this.nowFn = nowFn;
    this.states = new Map();
    this.dailyHints = new Map();
    this.transientStreak = new Map();
    this._writeEpoch = 0;
    this._epochSeq = 0;
    this._scopeEpochs = new Map();
  }

  static sourceScopeKey(sourceId) {
    return `source:${sourceId}`;
  }

  static modelScopeKey(sourceId, upstreamModelId) {
    return `model:${sourceId}::${upstreamModelId}`;
  }

  getScopeEpoch(sourceId, upstreamModelId = null) {
    const key = upstreamModelId
      ? SourceCooldownRegistry.modelScopeKey(sourceId, upstreamModelId)
      : SourceCooldownRegistry.sourceScopeKey(sourceId);
    return this._scopeEpochs.get(key) ?? 0;
  }

  async loadFromStore() {
    if (!this.store || typeof this.store.getAllSourceCooldowns !== 'function') {
      return;
    }
    let rows;
    let now;
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const startEpoch = this._writeEpoch;
      now = this.nowFn();
      rows = await this.store.getAllSourceCooldowns({ now });
      if (this._writeEpoch === startEpoch) {
        break;
      }
    }

    const today = utcDayString(now);
    const prevStates = this.states;
    this.states = new Map();
    for (const [sourceId, existingHint] of this.dailyHints.entries()) {
      if (existingHint.dayUtc !== today) {
        this.dailyHints.delete(sourceId);
      }
    }

    const dbHints = new Map();
    for (const row of rows) {
      const prevRow = prevStates.get(row.scopeKey);
      if (this._isRowActive(row, now)) {
        this.states.set(row.scopeKey, row);
        if (
          !prevRow ||
          prevRow.updatedAt !== row.updatedAt ||
          prevRow.availabilityState !== row.availabilityState
        ) {
          this._epochSeq += 1;
          this._scopeEpochs.set(row.scopeKey, this._epochSeq);
        }
      }
      if (Number.isFinite(row.dailyRequestsRemaining)) {
        const rowDay = row.dailyWindowDayUtc ?? today;
        if (rowDay === today) {
          const prev = dbHints.get(row.sourceId);
          if (!prev || (row.updatedAt ?? 0) >= prev.updatedAt) {
            dbHints.set(row.sourceId, {
              remaining: row.dailyRequestsRemaining,
              dayUtc: rowDay,
              updatedAt: row.updatedAt ?? 0,
            });
          }
        }
      }
    }

    for (const [sourceId, dbHint] of dbHints.entries()) {
      const localHint = this.dailyHints.get(sourceId);
      if (!localHint || dbHint.updatedAt >= (localHint.updatedAt ?? 0)) {
        this.dailyHints.set(sourceId, dbHint);
      }
    }
  }

  async syncFromStore() {
    return this.loadFromStore();
  }

  _isRowActive(row, now) {
    return isSourceCooldownRowActive(row, now);
  }

  async _persistState(entry) {
    this._writeEpoch += 1;
    this._epochSeq += 1;
    this._scopeEpochs.set(entry.scopeKey, this._epochSeq);
    const now = this.nowFn();
    const incoming = {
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
      expectedPrevState: entry.expectedPrevState ?? null,
      ifUpdatedAtLte: entry.ifUpdatedAtLte ?? null,
    };

    const existingLocal = this.states.get(incoming.scopeKey) ?? null;
    const localMerged = mergeSourceCooldownState(existingLocal, incoming);
    let winningRow = localMerged.row ?? existingLocal;

    if (this.store && typeof this.store.upsertSourceCooldown === 'function') {
      const persisted = await this.store.upsertSourceCooldown(incoming);
      if (persisted !== undefined) {
        winningRow = persisted;
      }
    }

    if (!winningRow || (winningRow.availabilityState === 'AVAILABLE' && !winningRow.billingBlocked)) {
      this.states.delete(incoming.scopeKey);
    } else if (this._isRowActive(winningRow, now)) {
      this.states.set(incoming.scopeKey, winningRow);
    } else {
      this.states.delete(incoming.scopeKey);
    }

    const hintRemaining =
      winningRow && Number.isFinite(winningRow.dailyRequestsRemaining)
        ? winningRow.dailyRequestsRemaining
        : incoming.dailyRequestsRemaining;
    const hintDay = winningRow?.dailyWindowDayUtc ?? incoming.dailyWindowDayUtc;
    if (Number.isFinite(hintRemaining) && hintDay === utcDayString(now)) {
      this.dailyHints.set(incoming.sourceId, {
        remaining: hintRemaining,
        dayUtc: hintDay,
        updatedAt: winningRow?.updatedAt ?? now,
      });
    }

    return winningRow ?? incoming;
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

    const today = utcDayString(now);
    if (active.length === 0) {
      const hint = this.dailyHints.get(sourceId);
      return {
        available: true,
        availabilityState: 'available',
        cooldownUntilEpochMs: null,
        cooldownReason: null,
        dailyRemainingHint: hint && hint.dayUtc === today ? hint.remaining : null,
      };
    }

    active.sort((a, b) => {
      const prioDiff =
        (COOLDOWN_STATE_PRIORITY[b.availabilityState] ?? 0) -
        (COOLDOWN_STATE_PRIORITY[a.availabilityState] ?? 0);
      if (prioDiff !== 0) return prioDiff;
      return (b.cooldownUntilEpochMs ?? 0) - (a.cooldownUntilEpochMs ?? 0);
    });

    const top = active[0];
    const hint = this.dailyHints.get(sourceId);
    const topHint =
      Number.isFinite(top.dailyRequestsRemaining) &&
      (!top.dailyWindowDayUtc || top.dailyWindowDayUtc === today)
        ? top.dailyRequestsRemaining
        : null;
    return {
      available: false,
      availabilityState: top.availabilityState.toLowerCase(),
      cooldownUntilEpochMs: top.cooldownUntilEpochMs ?? null,
      cooldownReason: top.cooldownReason ?? null,
      dailyRemainingHint: hint && hint.dayUtc === today ? hint.remaining : topHint,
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
    this.dailyHints.set('openrouter', { remaining: rem, dayUtc, updatedAt: now });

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
          expectedPrevState: 'DAILY_EXHAUSTED',
        });
      }
    }
  }

  async recordSuccess(
    { sourceId, upstreamModelId = null, headers = null, startedAt = null, expectedScopeEpoch = null },
    now = this.nowFn(),
  ) {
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
        updatedAt: now,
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

    // Clear transient model cooldown & streak only if no newer failure arrived since attempt started
    if (upstreamModelId) {
      const mKey = SourceCooldownRegistry.modelScopeKey(sourceId, upstreamModelId);
      const existingModelState = this.states.get(mKey);
      const cutoff = startedAt ?? now;
      const currentScopeEpoch = this._scopeEpochs.get(mKey) ?? 0;
      const noNewerLocalWrite = expectedScopeEpoch === null || currentScopeEpoch <= expectedScopeEpoch;
      if (!existingModelState || (existingModelState.updatedAt <= cutoff && noNewerLocalWrite)) {
        this.transientStreak.delete(mKey);
        this.transientStreak.delete(SourceCooldownRegistry.sourceScopeKey(sourceId));
      }
      if (
        existingModelState &&
        existingModelState.availabilityState === 'COOLDOWN' &&
        !existingModelState.billingBlocked &&
        existingModelState.updatedAt <= cutoff &&
        noNewerLocalWrite
      ) {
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
          ifUpdatedAtLte: cutoff,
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
