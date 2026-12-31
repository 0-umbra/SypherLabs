import { collectKnownSecrets, sanitizeMessage } from '../security/sanitize.mjs';

const MAX_DISCOVERY_PAGES = 10;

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
      redirect: 'manual',
      signal: controller.signal,
    });
    const text = await res.text();
    if (res.status >= 300 && res.status < 400) {
      throw new Error(`Upstream provider returned unexpected redirect HTTP ${res.status}`);
    }
    if (!res.ok) {
      throw new Error(`Upstream HTTP ${res.status}: ${text.slice(0, 180)}`);
    }
    return JSON.parse(text);
  } finally {
    clearTimeout(timer);
  }
}

async function discoverAnthropicModels(cfg) {
  const models = [];
  let afterId = null;
  for (let page = 0; page < MAX_DISCOVERY_PAGES; page++) {
    const url = new URL(`${cfg.baseUrl}/v1/models`);
    url.searchParams.set('limit', '100');
    if (afterId) url.searchParams.set('after_id', afterId);

    const json = await fetchJsonWithTimeout(url.toString(), {
      'x-api-key': cfg.apiKey,
      'anthropic-version': '2023-06-01',
    });

    const data = Array.isArray(json?.data) ? json.data : [];
    for (const item of data) {
      if (typeof item?.id === 'string' && item.id.trim()) {
        models.push({
          id: item.id.trim(),
          displayName: (typeof item.display_name === 'string' && item.display_name.trim()) || item.id.trim(),
          provider: 'anthropic',
          ownedBy: 'Anthropic',
          contextWindowTokens: Number.isFinite(item.max_input_tokens) ? item.max_input_tokens : null,
          supportsStreaming: true,
        });
      }
    }
    if (!json?.has_more || !json?.last_id) break;
    afterId = json.last_id;
  }
  return models;
}

async function discoverGeminiModels(cfg) {
  const models = [];
  let pageToken = null;
  for (let page = 0; page < MAX_DISCOVERY_PAGES; page++) {
    const url = new URL(`${cfg.baseUrl}/v1beta/models`);
    url.searchParams.set('pageSize', '100');
    if (pageToken) url.searchParams.set('pageToken', pageToken);

    const json = await fetchJsonWithTimeout(url.toString(), {
      'x-goog-api-key': cfg.apiKey,
    });

    const list = Array.isArray(json?.models) ? json.models : [];
    for (const item of list) {
      const methods = Array.isArray(item?.supportedGenerationMethods)
        ? item.supportedGenerationMethods
        : [];
      if (!methods.includes('generateContent')) continue;
      const rawName = typeof item?.name === 'string' ? item.name.trim() : '';
      const id = rawName.startsWith('models/') ? rawName.slice('models/'.length) : rawName;
      if (!id) continue;
      const lower = id.toLowerCase();
      if (
        lower.includes('embedding') ||
        lower.includes('aqa') ||
        lower.includes('imagen') ||
        lower.includes('image-generation') ||
        lower.includes('-tts') ||
        lower.includes('veo')
      ) {
        continue;
      }
      models.push({
        id,
        displayName: (typeof item.displayName === 'string' && item.displayName.trim()) || id,
        provider: 'gemini',
        ownedBy: 'Google Gemini',
        contextWindowTokens: Number.isFinite(item.inputTokenLimit) ? item.inputTokenLimit : null,
        supportsStreaming: true,
      });
    }
    if (!json?.nextPageToken) break;
    pageToken = json.nextPageToken;
  }
  return models;
}

async function discoverOpenAiModels(cfg) {
  const url = `${cfg.baseUrl.replace(/\/+$/, '')}/models`;
  const json = await fetchJsonWithTimeout(url, {
    Authorization: `Bearer ${cfg.apiKey}`,
  });
  const data = Array.isArray(json?.data) ? json.data : [];
  const models = [];
  for (const item of data) {
    const id = typeof item?.id === 'string' ? item.id.trim() : '';
    if (!id) continue;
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
      continue;
    }
    models.push({
      id,
      displayName: id,
      provider: 'openai',
      ownedBy: (typeof item.owned_by === 'string' && item.owned_by) || 'OpenAI',
      contextWindowTokens: Number.isFinite(item.context_length) ? item.context_length : null,
      supportsStreaming: true,
    });
  }
  return models;
}

export class ProviderCatalogService {
  constructor(config) {
    this.config = config;
    this.knownSecrets = collectKnownSecrets(config);
    this.cached = null;
    this.cachedAt = 0;
    this.inFlight = null;
  }

  configuredProviderNames() {
    const names = [];
    if (this.config.upstream.anthropic) names.push('anthropic');
    if (this.config.upstream.gemini) names.push('gemini');
    if (this.config.upstream.openai) names.push('openai');
    return names;
  }

  async getCatalog({ forceRefresh = false } = {}) {
    const configured = this.configuredProviderNames();
    if (configured.length === 0) {
      return {
        status: 'no_upstream_providers_configured',
        configuredProviders: [],
        models: [],
        warnings: [],
        refreshedAtEpochMs: Date.now(),
      };
    }

    const now = Date.now();
    if (!forceRefresh && this.cached && now - this.cachedAt < this.config.modelCacheTtlMs) {
      return this.cached;
    }

    if (this.inFlight) {
      return this.inFlight;
    }

    this.inFlight = this.refreshCatalog(configured)
      .then((result) => {
        this.cached = result;
        this.cachedAt = Date.now();
        return result;
      })
      .finally(() => {
        this.inFlight = null;
      });

    return this.inFlight;
  }

  async refreshCatalog(configured) {
    const tasks = [];
    if (this.config.upstream.anthropic) {
      tasks.push(
        discoverAnthropicModels(this.config.upstream.anthropic)
          .then((models) => ({ provider: 'anthropic', models }))
          .catch((err) => ({
            provider: 'anthropic',
            error: sanitizeMessage(err?.message, this.knownSecrets),
          })),
      );
    }
    if (this.config.upstream.gemini) {
      tasks.push(
        discoverGeminiModels(this.config.upstream.gemini)
          .then((models) => ({ provider: 'gemini', models }))
          .catch((err) => ({
            provider: 'gemini',
            error: sanitizeMessage(err?.message, this.knownSecrets),
          })),
      );
    }
    if (this.config.upstream.openai) {
      tasks.push(
        discoverOpenAiModels(this.config.upstream.openai)
          .then((models) => ({ provider: 'openai', models }))
          .catch((err) => ({
            provider: 'openai',
            error: sanitizeMessage(err?.message, this.knownSecrets),
          })),
      );
    }

    const settled = await Promise.all(tasks);
    const warnings = [];
    let discovered = [];
    for (const entry of settled) {
      if (entry.error) {
        warnings.push(`${entry.provider}: ${entry.error}`);
      } else {
        discovered.push(...entry.models);
      }
    }

    if (this.config.allowedModels.size > 0) {
      discovered = discovered.filter((model) => this.config.allowedModels.has(model.id));
    }

    // Deduplicate by model id (first configured provider wins deterministically)
    const seen = new Set();
    const deduped = [];
    for (const model of discovered) {
      if (!seen.has(model.id)) {
        seen.add(model.id);
        deduped.push(model);
      }
    }

    const status =
      deduped.length > 0
        ? 'ready'
        : warnings.length > 0
          ? 'upstream_discovery_failed'
          : 'no_models_available';

    return {
      status,
      configuredProviders: configured,
      models: deduped,
      warnings,
      refreshedAtEpochMs: Date.now(),
    };
  }

  async resolveModel(modelId) {
    const catalog = await this.getCatalog();
    return catalog.models.find((item) => item.id === modelId) ?? null;
  }
}
