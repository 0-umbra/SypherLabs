import { evaluateSourceModelEligibility } from './billingGuard.mjs';

const SOURCE_ORDER = ['openrouter', 'groq', 'anthropic', 'gemini', 'cloudflare', 'openai'];

const EXCLUDED_GROQ_TOKENS = ['whisper', 'orpheus', 'tts', 'guard', 'safeguard'];

const EXCLUDED_GEMINI_TOKENS = ['embedding', 'aqa', 'imagen', 'image-generation', '-tts', 'veo'];

function normalizeBaseModelFamily(upstreamModelId) {
  let clean = String(upstreamModelId ?? '').trim().toLowerCase();
  if (clean.startsWith('@cf/')) {
    clean = clean.slice(4);
  }
  if (clean.endsWith(':free')) {
    clean = clean.slice(0, -5);
  }
  return clean;
}

function isOpenAiChatModelId(id) {
  const lower = id.toLowerCase();
  if (
    lower.includes('embedding') ||
    lower.includes('whisper') ||
    lower.includes('tts') ||
    lower.includes('dall-e') ||
    lower.includes('gpt-image') ||
    lower.includes('chatgpt-image') ||
    lower.includes('moderation') ||
    lower.includes('realtime') ||
    lower.includes('transcribe') ||
    lower.includes('sora') ||
    lower.includes('audio-preview') ||
    lower.includes('search-api') ||
    lower.includes('deep-research') ||
    lower.includes('computer-use') ||
    lower.startsWith('codex-') ||
    lower.endsWith('-instruct') ||
    lower === 'o1-pro' ||
    lower.startsWith('o1-pro-') ||
    lower === 'o3-pro' ||
    lower.startsWith('o3-pro-') ||
    lower === 'gpt-5-pro' ||
    lower.startsWith('gpt-5-pro-') ||
    lower === 'babbage-002' ||
    lower === 'davinci-002'
  ) {
    return false;
  }
  return true;
}

function isGroqChatModelId(id) {
  const lower = id.toLowerCase();
  return !EXCLUDED_GROQ_TOKENS.some((token) => lower.includes(token));
}

function formatModelDisplayName(id) {
  return id;
}

async function fetchJsonWithTimeout(url, headers, timeoutMs = 15_000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(url, {
      method: 'GET',
      headers: {
        Accept: 'application/json',
        ...headers,
      },
      signal: controller.signal,
      redirect: 'manual',
    });
    const text = await res.text();
    if (res.status >= 300 && res.status < 400) {
      throw new Error(`Upstream provider returned unexpected redirect HTTP ${res.status}`);
    }
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    return { ok: res.ok, status: res.status, json, text };
  } finally {
    clearTimeout(timer);
  }
}

async function fetchOpenRouterModels(cfg, config, cooldownRegistry) {
  const headers = {
    Authorization: `Bearer ${cfg.apiKey}`,
    'HTTP-Referer': cfg.appUrl ?? 'https://sypherlabs.local',
    'X-Title': cfg.appTitle ?? 'Sypher Labs',
  };

  if (cfg.probeKeyLimits !== false && cooldownRegistry) {
    try {
      const keyRes = await fetchJsonWithTimeout(`${cfg.baseUrl}/key`, headers, 8_000);
      if (keyRes.ok && keyRes.json?.data?.free_model_daily_requests) {
        const rem = keyRes.json.data.free_model_daily_requests.remaining;
        if (typeof rem === 'number' && Number.isFinite(rem)) {
          await cooldownRegistry.recordOpenRouterKeyProbe({ remainingDailyFreeRequests: rem });
        }
      }
    } catch {
      // Optional key telemetry probe failure must not break model discovery
    }
  }

  const res = await fetchJsonWithTimeout(`${cfg.baseUrl}/models`, headers);
  if (!res.ok) {
    throw new Error(`OpenRouter discovery failed with HTTP ${res.status}`);
  }

  const items = Array.isArray(res.json?.data) ? res.json.data : [];
  const models = [];
  const rejected = new Map();

  for (const item of items) {
    const id = typeof item?.id === 'string' ? item.id.trim() : '';
    if (!id) continue;

    const check = evaluateSourceModelEligibility({
      sourceId: 'openrouter',
      upstreamModelId: id,
      rawModel: item,
      config,
    });

    if (!check.eligible) {
      rejected.set(id, check);
      continue;
    }

    const contextLength =
      typeof item?.context_length === 'number' && Number.isFinite(item.context_length)
        ? Math.trunc(item.context_length)
        : typeof item?.top_provider?.context_length === 'number' &&
            Number.isFinite(item.top_provider.context_length)
          ? Math.trunc(item.top_provider.context_length)
          : null;

    models.push({
      upstreamModelId: id,
      displayName:
        typeof item?.name === 'string' && item.name.trim() ? item.name.trim() : formatModelDisplayName(id),
      sourceId: 'openrouter',
      provider: 'openrouter',
      ownedBy: 'OpenRouter',
      contextWindowTokens: contextLength,
      supportsStreaming: true,
      billingTier: check.billingTier,
      billingConfidence: check.billingConfidence,
      billingAssertionNote: check.billingAssertionNote,
      _rawDiscovery: item,
    });
  }

  return { models, rejected };
}

async function fetchGroqModels(cfg, config) {
  const res = await fetchJsonWithTimeout(`${cfg.baseUrl}/models`, {
    Authorization: `Bearer ${cfg.apiKey}`,
  });
  if (!res.ok) {
    throw new Error(`Groq discovery failed with HTTP ${res.status}`);
  }

  const items = Array.isArray(res.json?.data) ? res.json.data : [];
  const models = [];
  const rejected = new Map();

  for (const item of items) {
    const id = typeof item?.id === 'string' ? item.id.trim() : '';
    if (!id || item?.active === false || !isGroqChatModelId(id)) continue;

    const check = evaluateSourceModelEligibility({
      sourceId: 'groq',
      upstreamModelId: id,
      rawModel: item,
      config,
    });
    if (!check.eligible) {
      rejected.set(id, check);
      continue;
    }

    models.push({
      upstreamModelId: id,
      displayName: formatModelDisplayName(id),
      sourceId: 'groq',
      provider: 'groq',
      ownedBy: typeof item?.owned_by === 'string' && item.owned_by.trim() ? item.owned_by.trim() : 'Groq',
      contextWindowTokens:
        typeof item?.context_window === 'number' && Number.isFinite(item.context_window)
          ? Math.trunc(item.context_window)
          : null,
      supportsStreaming: true,
      billingTier: check.billingTier,
      billingConfidence: check.billingConfidence,
      billingAssertionNote: check.billingAssertionNote,
      _rawDiscovery: item,
    });
  }

  return { models, rejected };
}

async function fetchCloudflareModels(cfg, config) {
  const headers = {
    Authorization: `Bearer ${cfg.apiToken}`,
  };
  const url = `${cfg.baseUrl}/accounts/${encodeURIComponent(cfg.accountId)}/ai/models/search?task=${encodeURIComponent('Text Generation')}`;
  const res = await fetchJsonWithTimeout(url, headers);
  if (!res.ok || res.json?.success === false) {
    throw new Error(`Cloudflare discovery failed with HTTP ${res.status}`);
  }

  const items = Array.isArray(res.json?.result) ? res.json.result : [];
  const models = [];
  const rejected = new Map();

  for (const item of items) {
    const id = typeof item?.name === 'string' ? item.name.trim() : '';
    if (!id) continue;

    const check = evaluateSourceModelEligibility({
      sourceId: 'cloudflare',
      upstreamModelId: id,
      rawModel: item,
      config,
    });
    if (!check.eligible) {
      rejected.set(id, check);
      continue;
    }

    let contextWindowTokens = null;
    if (Array.isArray(item?.properties)) {
      const ctxProp = item.properties.find(
        (p) => String(p?.property_id ?? '').toLowerCase() === 'context_length' ||
          String(p?.property_id ?? '').toLowerCase() === 'max_input_tokens',
      );
      const parsedCtx = Number(ctxProp?.value);
      if (Number.isFinite(parsedCtx) && parsedCtx > 0) {
        contextWindowTokens = Math.trunc(parsedCtx);
      }
    }

    models.push({
      upstreamModelId: id,
      displayName: formatModelDisplayName(id),
      sourceId: 'cloudflare',
      provider: 'cloudflare',
      ownedBy: 'Cloudflare Workers AI',
      contextWindowTokens,
      supportsStreaming: true,
      billingTier: check.billingTier,
      billingConfidence: check.billingConfidence,
      billingAssertionNote: check.billingAssertionNote,
      _rawDiscovery: item,
    });
  }

  return { models, rejected };
}

async function fetchAnthropicModels(cfg, config) {
  const models = [];
  const rejected = new Map();
  let afterId = null;

  for (let page = 0; page < 10; page += 1) {
    const url = new URL(`${cfg.baseUrl}/v1/models`);
    url.searchParams.set('limit', '100');
    if (afterId) url.searchParams.set('after_id', afterId);

    const res = await fetchJsonWithTimeout(url.toString(), {
      'x-api-key': cfg.apiKey,
      'anthropic-version': '2023-06-01',
    });
    if (!res.ok) {
      throw new Error(`Anthropic discovery failed with HTTP ${res.status}`);
    }

    const items = Array.isArray(res.json?.data) ? res.json.data : [];
    for (const item of items) {
      if (typeof item?.id !== 'string' || !item.id.trim()) continue;
      const id = item.id.trim();
      const check = evaluateSourceModelEligibility({
        sourceId: 'anthropic',
        upstreamModelId: id,
        rawModel: item,
        config,
      });
      if (!check.eligible) {
        rejected.set(id, check);
        continue;
      }
      models.push({
        upstreamModelId: id,
        displayName:
          typeof item.display_name === 'string' && item.display_name.trim()
            ? item.display_name.trim()
            : formatModelDisplayName(id),
        sourceId: 'anthropic',
        provider: 'anthropic',
        ownedBy: 'Anthropic',
        contextWindowTokens: Number.isFinite(item.max_input_tokens) ? item.max_input_tokens : null,
        supportsStreaming: true,
        billingTier: check.billingTier,
        billingConfidence: check.billingConfidence,
        billingAssertionNote: check.billingAssertionNote,
        _rawDiscovery: item,
      });
    }

    if (!res.json?.has_more || !res.json?.last_id) break;
    afterId = res.json.last_id;
  }

  return { models, rejected };
}

async function fetchGeminiModels(cfg, config) {
  const models = [];
  const rejected = new Map();
  let pageToken = null;

  for (let page = 0; page < 10; page += 1) {
    const url = new URL(`${cfg.baseUrl}/v1beta/models`);
    url.searchParams.set('pageSize', '200');
    if (pageToken) url.searchParams.set('pageToken', pageToken);

    const res = await fetchJsonWithTimeout(url.toString(), {
      'x-goog-api-key': cfg.apiKey,
    });
    if (!res.ok) {
      throw new Error(`Gemini discovery failed with HTTP ${res.status}`);
    }

    const items = Array.isArray(res.json?.models) ? res.json.models : [];
    for (const item of items) {
      const methods = Array.isArray(item?.supportedGenerationMethods)
        ? item.supportedGenerationMethods
        : [];
      if (!methods.includes('generateContent')) continue;
      const rawName = typeof item?.name === 'string' ? item.name.trim() : '';
      const id = rawName.startsWith('models/') ? rawName.slice('models/'.length) : rawName;
      if (!id) continue;
      const lower = id.toLowerCase();
      if (EXCLUDED_GEMINI_TOKENS.some((tok) => lower.includes(tok))) continue;

      const check = evaluateSourceModelEligibility({
        sourceId: 'gemini',
        upstreamModelId: id,
        rawModel: item,
        config,
      });
      if (!check.eligible) {
        rejected.set(id, check);
        continue;
      }

      models.push({
        upstreamModelId: id,
        displayName:
          typeof item.displayName === 'string' && item.displayName.trim()
            ? item.displayName.trim()
            : formatModelDisplayName(id),
        sourceId: 'gemini',
        provider: 'gemini',
        ownedBy: 'Google Gemini',
        contextWindowTokens:
          typeof item.inputTokenLimit === 'number' && Number.isFinite(item.inputTokenLimit)
            ? item.inputTokenLimit
            : null,
        supportsStreaming: true,
        billingTier: check.billingTier,
        billingConfidence: check.billingConfidence,
        billingAssertionNote: check.billingAssertionNote,
        _rawDiscovery: item,
      });
    }

    if (!res.json?.nextPageToken) break;
    pageToken = res.json.nextPageToken;
  }

  return { models, rejected };
}

async function fetchOpenAiModels(cfg, config) {
  const res = await fetchJsonWithTimeout(`${cfg.baseUrl}/models`, {
    Authorization: `Bearer ${cfg.apiKey}`,
  });
  if (!res.ok) {
    throw new Error(`OpenAI discovery failed with HTTP ${res.status}`);
  }

  const items = Array.isArray(res.json?.data) ? res.json.data : [];
  const models = [];
  const rejected = new Map();
  for (const item of items) {
    const id = typeof item?.id === 'string' ? item.id.trim() : '';
    if (!id || !isOpenAiChatModelId(id)) continue;

    const check = evaluateSourceModelEligibility({
      sourceId: 'openai',
      upstreamModelId: id,
      rawModel: item,
      config,
    });
    if (!check.eligible) {
      rejected.set(id, check);
      continue;
    }

    models.push({
      upstreamModelId: id,
      displayName: formatModelDisplayName(id),
      sourceId: 'openai',
      provider: 'openai',
      ownedBy: 'OpenAI',
      contextWindowTokens: Number.isFinite(item.context_length) ? item.context_length : null,
      supportsStreaming: true,
      billingTier: check.billingTier,
      billingConfidence: check.billingConfidence,
      billingAssertionNote: check.billingAssertionNote,
      _rawDiscovery: item,
    });
  }
  return { models, rejected };
}

function assignCanonicalIds(rawModels) {
  const counts = new Map();
  for (const m of rawModels) {
    counts.set(m.upstreamModelId, (counts.get(m.upstreamModelId) ?? 0) + 1);
  }
  const seen = new Set();
  const resolved = [];
  for (const m of rawModels) {
    const canonicalId =
      (counts.get(m.upstreamModelId) ?? 0) > 1
        ? `${m.sourceId}::${m.upstreamModelId}`
        : m.upstreamModelId;
    if (seen.has(canonicalId)) continue;
    seen.add(canonicalId);
    resolved.push({
      ...m,
      id: canonicalId,
      familyKey: normalizeBaseModelFamily(m.upstreamModelId),
    });
  }
  return resolved;
}

function sanitizePublicModelDto(model, cooldownRegistry) {
  const status = cooldownRegistry
    ? cooldownRegistry.getCandidateStatus({
        sourceId: model.sourceId,
        upstreamModelId: model.upstreamModelId,
      })
    : {
        available: true,
        availabilityState: 'available',
        cooldownUntilEpochMs: null,
        dailyRemainingHint: null,
      };

  return {
    id: model.id,
    displayName: model.displayName,
    provider: model.provider,
    ownedBy: model.ownedBy,
    contextWindowTokens: model.contextWindowTokens,
    supportsStreaming: model.supportsStreaming,
    sourceId: model.sourceId,
    upstreamModelId: model.upstreamModelId,
    billingTier: model.billingTier,
    billingConfidence: model.billingConfidence,
    billingAssertionNote: model.billingAssertionNote,
    availabilityState: status.availabilityState,
    cooldownUntilEpochMs: status.cooldownUntilEpochMs,
    dailyRemainingHint: status.dailyRemainingHint,
  };
}

export class ProviderCatalogService {
  constructor(config, sanitizeFn = (s) => s, cooldownRegistry = null) {
    this.config = config;
    this.sanitizeFn = sanitizeFn;
    this.cooldownRegistry = cooldownRegistry;
    this.cache = null;
    this.inFlight = null;
  }

  configuredProviderNames() {
    return SOURCE_ORDER.filter((name) => Boolean(this.config.upstream?.[name]));
  }

  invalidate() {
    this.cache = null;
  }

  _buildSourcesStatus(configured) {
    const list = configured.map((sourceId) => {
      const summary = this.cooldownRegistry
        ? this.cooldownRegistry.getSourceSummary(sourceId)
        : {
            sourceId,
            availabilityState: 'available',
            cooldownUntilEpochMs: null,
            cooldownReason: null,
            dailyRemainingHint: null,
          };
      return {
        ...summary,
        enabled: true,
        billingTier:
          this.config.billingMode === 'FREE_ONLY'
            ? 'free'
            : sourceId === 'openrouter'
              ? 'mixed'
              : 'paid',
      };
    });

    for (const blocked of this.config.billingStatus?.blockedSources ?? []) {
      if (!configured.includes(blocked.sourceId)) {
        list.push({
          sourceId: blocked.sourceId,
          enabled: false,
          availabilityState: 'billing_blocked',
          cooldownUntilEpochMs: null,
          cooldownReason: blocked.reason,
          dailyRemainingHint: null,
          billingTier: 'blocked',
        });
      }
    }
    return list;
  }

  async getCatalog({ forceRefresh = false } = {}) {
    const now = Date.now();
    const configured = this.configuredProviderNames();
    const baseWarnings = [...(this.config.billingStatus?.warnings ?? [])];

    if (configured.length === 0) {
      return {
        status: 'no_upstream_providers_configured',
        billingMode: this.config.billingMode,
        configuredProviders: [],
        sources: this._buildSourcesStatus([]),
        models: [],
        _internalModels: [],
        _rejectedModels: new Map(),
        warnings: baseWarnings,
        refreshedAtEpochMs: now,
      };
    }

    if (!forceRefresh && this.cache && now - this.cache.refreshedAtEpochMs < this.config.modelCacheTtlMs) {
      const publicModels = this.cache._internalModels.map((m) =>
        sanitizePublicModelDto(m, this.cooldownRegistry),
      );
      return {
        ...this.cache,
        models: publicModels,
        sources: this._buildSourcesStatus(configured),
      };
    }

    if (this.inFlight) {
      return this.inFlight;
    }

    this.inFlight = this._refreshCatalog(configured, baseWarnings, now).finally(() => {
      this.inFlight = null;
    });
    return this.inFlight;
  }

  async _refreshCatalog(configured, baseWarnings, now) {
    const fetchers = {
      openrouter: () =>
        fetchOpenRouterModels(this.config.upstream.openrouter, this.config, this.cooldownRegistry),
      groq: () => fetchGroqModels(this.config.upstream.groq, this.config),
      gemini: () => fetchGeminiModels(this.config.upstream.gemini, this.config),
      cloudflare: () => fetchCloudflareModels(this.config.upstream.cloudflare, this.config),
      anthropic: () => fetchAnthropicModels(this.config.upstream.anthropic, this.config),
      openai: () => fetchOpenAiModels(this.config.upstream.openai, this.config),
    };

    const settled = await Promise.allSettled(configured.map((name) => fetchers[name]()));
    const rawModels = [];
    const rejectedModels = new Map();
    const warnings = [...baseWarnings];
    let succeededCount = 0;

    settled.forEach((result, idx) => {
      const providerName = configured[idx];
      if (result.status === 'fulfilled') {
        succeededCount += 1;
        rawModels.push(...result.value.models);
        for (const [rejId, reason] of result.value.rejected.entries()) {
          rejectedModels.set(rejId, reason);
          rejectedModels.set(`${providerName}::${rejId}`, reason);
        }
      } else {
        warnings.push(`${providerName}: ${this.sanitizeFn(result.reason?.message ?? 'discovery failed')}`);
      }
    });

    const filteredModels =
      this.config.allowedModels.size > 0
        ? rawModels.filter(
            (m) =>
              this.config.allowedModels.has(m.upstreamModelId) ||
              this.config.allowedModels.has(`${m.sourceId}::${m.upstreamModelId}`),
          )
        : rawModels;

    const internalModels = assignCanonicalIds(filteredModels);
    const status =
      succeededCount === 0
        ? 'error'
        : succeededCount < configured.length
          ? 'degraded'
          : 'ready';

    const cachedSnapshot = {
      status,
      billingMode: this.config.billingMode,
      configuredProviders: configured,
      _internalModels: internalModels,
      _rejectedModels: rejectedModels,
      warnings,
      refreshedAtEpochMs: now,
    };

    // Never cache failed discovery snapshots so transient upstream outages recover immediately on retry
    this.cache = succeededCount > 0 ? cachedSnapshot : null;
    return {
      ...cachedSnapshot,
      models: internalModels.map((m) => sanitizePublicModelDto(m, this.cooldownRegistry)),
      sources: this._buildSourcesStatus(configured),
    };
  }

  resolveCandidatesForRequest({ catalog, modelId, sourceId = null, allowFallback = true }) {
    const internalModels = catalog?._internalModels ?? [];
    const rejectedModels = catalog?._rejectedModels ?? new Map();

    // 1. Primary lookup
    let primary = null;
    if (sourceId) {
      primary =
        internalModels.find(
          (m) => m.sourceId === sourceId && (m.id === modelId || m.upstreamModelId === modelId),
        ) ?? null;
    } else {
      primary =
        internalModels.find((m) => m.id === modelId) ??
        internalModels.find((m) => `${m.sourceId}::${m.upstreamModelId}` === modelId) ??
        null;
    }

    if (!primary) {
      const blockedBySource =
        this.config.billingMode === 'FREE_ONLY' &&
        (sourceId === 'openai' ||
          sourceId === 'anthropic' ||
          this.config.billingStatus?.blockedSources?.some((b) => b.sourceId === sourceId));

      const rejectedEntry =
        (sourceId ? rejectedModels.get(`${sourceId}::${modelId}`) : null) ??
        rejectedModels.get(modelId) ??
        null;

      const looksLikePaidProviderModel =
        this.config.billingMode === 'FREE_ONLY' &&
        (/^(?:gpt-|o1|o3|o4|chatgpt-|claude-)/i.test(modelId) ||
          modelId === 'openrouter/auto' ||
          /:(?:online|nitro|floor|extended)$/i.test(modelId));

      if (blockedBySource || rejectedEntry || looksLikePaidProviderModel) {
        return {
          outcome: 'BILLING_BLOCKED',
          reason:
            rejectedEntry?.detail ??
            `Model '${modelId}' is blocked when SYPHER_BILLING_MODE=FREE_ONLY.`,
          candidates: [],
        };
      }

      return {
        outcome: 'NOT_FOUND',
        reason: `Model '${modelId}' is not available on this gateway.`,
        candidates: [],
      };
    }

    // 2. Collect verified fallback candidates (when allowFallback && no explicit sourceId pin)
    const rawCandidateList = [primary];
    if (allowFallback && !sourceId) {
      const seenKeys = new Set([`${primary.sourceId}::${primary.upstreamModelId}`]);
      const addIfEligible = (candidate) => {
        if (!candidate) return;
        const key = `${candidate.sourceId}::${candidate.upstreamModelId}`;
        if (seenKeys.has(key)) return;
        const check = evaluateSourceModelEligibility({
          sourceId: candidate.sourceId,
          upstreamModelId: candidate.upstreamModelId,
          rawModel: candidate._rawDiscovery ?? null,
          config: this.config,
        });
        if (!check.eligible) return;
        seenKeys.add(key);
        rawCandidateList.push(candidate);
      };

      // 2a. Operator-configured SYPHER_FREE_FALLBACK_GROUPS
      for (const group of this.config.routing?.fallbackGroups ?? []) {
        const matchesPrimary = group.some(
          (spec) =>
            (!spec.sourceId || spec.sourceId === primary.sourceId) &&
            (spec.modelId === primary.id || spec.modelId === primary.upstreamModelId),
        );
        if (!matchesPrimary) continue;
        for (const spec of group) {
          const matched = internalModels.find(
            (m) =>
              (!spec.sourceId || m.sourceId === spec.sourceId) &&
              (m.id === spec.modelId || m.upstreamModelId === spec.modelId),
          );
          addIfEligible(matched);
        }
      }

      // 2b. Identical normalized model family across other sources (e.g. groq openai/gpt-oss-120b <-> openrouter openai/gpt-oss-120b:free)
      for (const candidate of internalModels) {
        if (candidate.familyKey === primary.familyKey && candidate.sourceId !== primary.sourceId) {
          addIfEligible(candidate);
        }
      }
    }

    // 3. Re-verify all candidates through billingGuard and partition by cooldown status
    const eligibleCandidates = rawCandidateList.filter((candidate) => {
      const check = evaluateSourceModelEligibility({
        sourceId: candidate.sourceId,
        upstreamModelId: candidate.upstreamModelId,
        rawModel: candidate._rawDiscovery ?? null,
        config: this.config,
      });
      return check.eligible;
    });

    const available = [];
    const cooledDown = [];
    for (const candidate of eligibleCandidates) {
      const status = this.cooldownRegistry
        ? this.cooldownRegistry.getCandidateStatus({
            sourceId: candidate.sourceId,
            upstreamModelId: candidate.upstreamModelId,
          })
        : { available: true, cooldownUntilEpochMs: null };
      if (status.available) {
        available.push(candidate);
      } else {
        cooledDown.push({ candidate, status });
      }
    }

    if (available.length === 0 && cooledDown.length > 0) {
      const now = Date.now();
      const validUntils = cooledDown
        .map((item) => item.status.cooldownUntilEpochMs)
        .filter((ts) => Number.isFinite(ts) && ts > now);
      const earliestMs = validUntils.length > 0 ? Math.min(...validUntils) : now + 60_000;
      const retryAfterSeconds = Math.max(1, Math.ceil((earliestMs - now) / 1000));
      const allBillingBlocked = cooledDown.every(
        (item) => item.status.availabilityState === 'billing_blocked',
      );
      return {
        outcome: allBillingBlocked ? 'ALL_BILLING_BLOCKED' : 'ALL_COOLDOWN',
        retryAfterSeconds,
        cooledDown,
        candidates: [],
      };
    }

    return {
      outcome: 'READY',
      primary,
      candidates: available,
    };
  }
}
