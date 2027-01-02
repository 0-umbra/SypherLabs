import crypto from 'node:crypto';
import path from 'node:path';
import { buildPgPoolConfig, normalizeTrustedPgInternalHosts } from './db/postgresStore.mjs';

const SAFE_ACCOUNT_ID_REGEX = /^[a-zA-Z0-9_-]{8,64}$/;
const SAFE_SOURCE_ID_REGEX = /^[a-z0-9_-]{1,40}$/;

function intEnv(env, name, fallback, min = 1, max = 1_000_000_000) {
  const raw = env[name];
  if (raw === undefined || raw === '') return fallback;
  const parsed = Number.parseInt(raw, 10);
  if (!Number.isFinite(parsed) || parsed < min || parsed > max) {
    throw new Error(`Invalid integer configuration for ${name}`);
  }
  return parsed;
}

function parseBool(value, fallback = false) {
  if (value === undefined || value === null || value === '') return fallback;
  if (typeof value === 'boolean') return value;
  const normalized = String(value).trim().toLowerCase();
  if (normalized === 'true' || normalized === '1' || normalized === 'yes') return true;
  if (normalized === 'false' || normalized === '0' || normalized === 'no') return false;
  throw new Error(`Invalid boolean configuration value: ${String(value)}`);
}

function parseCsvSet(value) {
  if (!value) return new Set();
  if (value instanceof Set) {
    return new Set([...value].map((item) => String(item).trim()).filter(Boolean));
  }
  if (Array.isArray(value)) {
    return new Set(value.map((item) => String(item).trim()).filter(Boolean));
  }
  return new Set(
    String(value)
      .split(',')
      .map((item) => item.trim())
      .filter(Boolean),
  );
}

function parseFallbackGroups(raw) {
  if (!raw) return [];
  if (Array.isArray(raw)) {
    return raw
      .map((group) =>
        Array.isArray(group)
          ? group
              .map((entry) => {
                if (typeof entry === 'string') return parseFallbackSpec(entry);
                if (entry && typeof entry === 'object' && typeof entry.modelId === 'string') {
                  return {
                    sourceId: entry.sourceId ? String(entry.sourceId).trim() : null,
                    modelId: entry.modelId.trim(),
                  };
                }
                return null;
              })
              .filter(Boolean)
          : [],
      )
      .filter((group) => group.length >= 2);
  }
  return String(raw)
    .split(';')
    .map((groupStr) =>
      groupStr
        .split('|')
        .map((spec) => parseFallbackSpec(spec))
        .filter(Boolean),
    )
    .filter((group) => group.length >= 2);
}

function parseFallbackSpec(rawSpec) {
  const spec = String(rawSpec ?? '').trim();
  if (!spec) return null;
  const sepIdx = spec.indexOf('::');
  if (sepIdx !== -1) {
    const sourceId = spec.slice(0, sepIdx).trim();
    const modelId = spec.slice(sepIdx + 2).trim();
    if (!sourceId || !SAFE_SOURCE_ID_REGEX.test(sourceId) || !modelId) {
      throw new Error(`Invalid fallback candidate specification '${spec}'.`);
    }
    return { sourceId, modelId };
  }
  return { sourceId: null, modelId: spec };
}

function normalizeUrl(raw, fallback) {
  const value = (raw ?? '').trim() || fallback;
  const parsed = new URL(value);
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    throw new Error(`Unsupported URL protocol for upstream provider: ${parsed.protocol}`);
  }
  return value.replace(/\/+$/, '');
}

export function loadConfig(env = process.env, overrides = {}) {
  const nodeEnv = (overrides.nodeEnv ?? env.NODE_ENV ?? 'development').trim();
  const configuredSecret = overrides.accessTokenSecret ?? env.SYPHER_ACCESS_TOKEN_SECRET?.trim() ?? '';

  let accessTokenSecret = configuredSecret;
  let ephemeralSecret = false;

  if (!accessTokenSecret) {
    if (nodeEnv === 'production') {
      throw new Error(
        'SYPHER_ACCESS_TOKEN_SECRET is required in production (>= 32 characters).',
      );
    }
    accessTokenSecret = crypto.randomBytes(48).toString('base64url');
    ephemeralSecret = true;
  } else if (accessTokenSecret.length < 32) {
    throw new Error('SYPHER_ACCESS_TOKEN_SECRET must be at least 32 characters long.');
  }

  const abuseHmacSecret = (overrides.abuseHmacSecret ?? env.SYPHER_ABUSE_HMAC_SECRET ?? '').trim() || null;
  if (abuseHmacSecret && abuseHmacSecret.length < 32) {
    throw new Error('SYPHER_ABUSE_HMAC_SECRET must be at least 32 characters long when set.');
  }

  const billingMode = (overrides.billingMode ?? env.SYPHER_BILLING_MODE ?? 'FREE_ONLY')
    .trim()
    .toUpperCase();
  if (billingMode !== 'FREE_ONLY' && billingMode !== 'ALLOW_PAID') {
    throw new Error(
      `Invalid SYPHER_BILLING_MODE '${billingMode}'. Expected 'FREE_ONLY' or 'ALLOW_PAID'.`,
    );
  }

  const allowedModels = parseCsvSet(overrides.allowedModels ?? env.SYPHER_CLOUD_ALLOWED_MODELS);

  const corsAllowedRaw = overrides.corsAllowedOrigins ?? env.SYPHER_CORS_ALLOWED_ORIGINS ?? '';
  const corsAllowedOrigins = new Set(
    corsAllowedRaw
      .split(',')
      .map((item) => item.trim().replace(/\/+$/, ''))
      .filter((item) => {
        if (!item) return false;
        try {
          const parsed = new URL(item);
          return (parsed.protocol === 'https:' || parsed.protocol === 'http:') && parsed.origin === item;
        } catch {
          return false;
        }
      }),
  );

  const pgSslMode = (overrides.pgSslMode ?? env.SYPHER_PG_SSL_MODE ?? 'auto').trim().toLowerCase();
  if (!['auto', 'disable', 'require', 'verify-full', 'no-verify'].includes(pgSslMode)) {
    throw new Error(
      `Invalid SYPHER_PG_SSL_MODE '${pgSslMode}'. Expected one of: auto, disable, require, verify-full, no-verify.`,
    );
  }
  const pgTrustedInternalHosts = [
    ...normalizeTrustedPgInternalHosts(
      overrides.pgTrustedInternalHosts ?? env.SYPHER_PG_TRUSTED_INTERNAL_HOSTS,
    ),
  ];
  const databaseStatementTimeoutMs =
    overrides.databaseStatementTimeoutMs ??
    intEnv(env, 'SYPHER_DATABASE_STATEMENT_TIMEOUT_MS', 30_000, 1000, 300_000);

  // Upstream credentials (kept in _redactedExtraSecrets even when blocked in FREE_ONLY)
  const anthropicKey = (overrides.anthropicApiKey ?? env.ANTHROPIC_API_KEY ?? '').trim();
  const openaiKey = (overrides.openaiApiKey ?? env.OPENAI_API_KEY ?? '').trim();
  const geminiKey = (overrides.geminiApiKey ?? env.GEMINI_API_KEY ?? '').trim();
  const openrouterKey = (overrides.openrouterApiKey ?? env.OPENROUTER_API_KEY ?? '').trim();
  const groqKey = (overrides.groqApiKey ?? env.GROQ_API_KEY ?? '').trim();
  const cloudflareAccountId = (overrides.cloudflareAccountId ?? env.CLOUDFLARE_ACCOUNT_ID ?? '').trim();
  const cloudflareToken = (overrides.cloudflareApiToken ?? env.CLOUDFLARE_API_TOKEN ?? '').trim();
  const cloudflareGatewayId = (overrides.cloudflareAiGatewayId ?? env.CLOUDFLARE_AI_GATEWAY_ID ?? '').trim() || null;

  if (cloudflareAccountId && !SAFE_ACCOUNT_ID_REGEX.test(cloudflareAccountId)) {
    throw new Error('Invalid CLOUDFLARE_ACCOUNT_ID format.');
  }

  // Operator billing confirmation assertions (NEVER remote proof of billing state)
  const geminiBillingDisabledConfirmed = parseBool(
    overrides.geminiBillingDisabledConfirmed ?? env.SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED,
    false,
  );
  const geminiFreeModels = parseCsvSet(overrides.geminiFreeModels ?? env.SYPHER_GEMINI_FREE_MODELS);

  const groqFreePlanConfirmed = parseBool(
    overrides.groqFreePlanConfirmed ?? env.SYPHER_GROQ_FREE_PLAN_CONFIRMED,
    false,
  );
  const groqFreeModels = parseCsvSet(overrides.groqFreeModels ?? env.SYPHER_GROQ_FREE_MODELS);

  const cloudflareFreePlanConfirmed = parseBool(
    overrides.cloudflareFreePlanConfirmed ?? env.SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED,
    false,
  );
  const cloudflareOverageProtected = parseBool(
    overrides.cloudflareOverageProtected ?? env.SYPHER_CLOUDFLARE_OVERAGE_PROTECTED,
    false,
  );
  const cloudflareAllowPaid = parseBool(
    overrides.cloudflareAllowPaid ?? env.SYPHER_CLOUDFLARE_ALLOW_PAID,
    false,
  );
  const cloudflareFreeModels = parseCsvSet(
    overrides.cloudflareFreeModels ?? env.SYPHER_CLOUDFLARE_FREE_MODELS,
  );

  const openrouterAllowFreeRouter = parseBool(
    overrides.openrouterAllowFreeRouter ?? env.SYPHER_OPENROUTER_ALLOW_FREE_ROUTER,
    true,
  );
  const openrouterProbeKeyLimits = parseBool(
    overrides.openrouterProbeKeyLimits ?? env.SYPHER_OPENROUTER_PROBE_KEY_LIMITS,
    true,
  );
  const openrouterAppUrl =
    (overrides.openrouterAppUrl ?? env.SYPHER_OPENROUTER_APP_URL ?? 'https://sypherlabs.local').trim();
  const openrouterAppTitle =
    (overrides.openrouterAppTitle ?? env.SYPHER_OPENROUTER_APP_TITLE ?? 'Sypher Labs').trim();

  const _redactedExtraSecrets = [
    anthropicKey,
    openaiKey,
    geminiKey,
    openrouterKey,
    groqKey,
    cloudflareToken,
  ].filter(Boolean);

  const blockedSources = [];
  const warnings = [];

  // OpenAI & Anthropic are strictly blocked in FREE_ONLY even when keys exist.
  let anthropicCfg = null;
  if (anthropicKey) {
    if (billingMode === 'FREE_ONLY') {
      blockedSources.push({
        sourceId: 'anthropic',
        reason: 'BLOCKED_IN_FREE_ONLY',
        message: 'anthropic: disabled because SYPHER_BILLING_MODE=FREE_ONLY forbids paid providers.',
      });
      warnings.push('anthropic: disabled while SYPHER_BILLING_MODE=FREE_ONLY');
    } else {
      anthropicCfg = {
        apiKey: anthropicKey,
        baseUrl: normalizeUrl(overrides.anthropicBaseUrl ?? env.ANTHROPIC_BASE_URL, 'https://api.anthropic.com'),
      };
    }
  }

  let openaiCfg = null;
  if (openaiKey) {
    if (billingMode === 'FREE_ONLY') {
      blockedSources.push({
        sourceId: 'openai',
        reason: 'BLOCKED_IN_FREE_ONLY',
        message: 'openai: disabled because SYPHER_BILLING_MODE=FREE_ONLY forbids paid providers.',
      });
      warnings.push('openai: disabled while SYPHER_BILLING_MODE=FREE_ONLY');
    } else {
      openaiCfg = {
        apiKey: openaiKey,
        baseUrl: normalizeUrl(overrides.openaiBaseUrl ?? env.OPENAI_API_URL ?? env.OPENAI_BASE_URL, 'https://api.openai.com/v1'),
      };
    }
  }

  // OpenRouter: allowed in FREE_ONLY only for strict :free / verified zero-pricing models (and openrouter/free if enabled).
  const openrouterCfg = openrouterKey
    ? {
        apiKey: openrouterKey,
        baseUrl: normalizeUrl(
          overrides.openrouterBaseUrl ?? env.OPENROUTER_BASE_URL,
          'https://openrouter.ai/api/v1',
        ),
        allowFreeRouter: openrouterAllowFreeRouter,
        probeKeyLimits: openrouterProbeKeyLimits,
        appUrl: openrouterAppUrl,
        appTitle: openrouterAppTitle,
      }
    : null;

  // Groq: in FREE_ONLY requires BOTH operator assertion (SYPHER_GROQ_FREE_PLAN_CONFIRMED=true) AND non-empty SYPHER_GROQ_FREE_MODELS allowlist.
  let groqCfg = null;
  if (groqKey) {
    if (billingMode === 'FREE_ONLY' && (!groqFreePlanConfirmed || groqFreeModels.size === 0)) {
      blockedSources.push({
        sourceId: 'groq',
        reason: 'GROQ_CONFIRMATION_OR_ALLOWLIST_MISSING',
        message:
          'groq: disabled in FREE_ONLY until SYPHER_GROQ_FREE_PLAN_CONFIRMED=true and SYPHER_GROQ_FREE_MODELS are explicitly configured (operator assertion only).',
      });
      warnings.push(
        'groq: disabled in FREE_ONLY (requires SYPHER_GROQ_FREE_PLAN_CONFIRMED=true and non-empty SYPHER_GROQ_FREE_MODELS)',
      );
    } else {
      groqCfg = {
        apiKey: groqKey,
        baseUrl: normalizeUrl(overrides.groqBaseUrl ?? env.GROQ_BASE_URL, 'https://api.groq.com/openai/v1'),
        freePlanConfirmed: groqFreePlanConfirmed,
        freeAllowedModels: groqFreeModels,
      };
    }
  }

  // Gemini: in FREE_ONLY requires BOTH operator assertion (SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true) AND non-empty SYPHER_GEMINI_FREE_MODELS allowlist.
  let geminiCfg = null;
  if (geminiKey) {
    if (billingMode === 'FREE_ONLY' && (!geminiBillingDisabledConfirmed || geminiFreeModels.size === 0)) {
      blockedSources.push({
        sourceId: 'gemini',
        reason: 'GEMINI_CONFIRMATION_OR_ALLOWLIST_MISSING',
        message:
          'gemini: disabled in FREE_ONLY until SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true and SYPHER_GEMINI_FREE_MODELS are explicitly configured (operator assertion only).',
      });
      warnings.push(
        'gemini: disabled in FREE_ONLY (requires SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true and non-empty SYPHER_GEMINI_FREE_MODELS)',
      );
    } else {
      geminiCfg = {
        apiKey: geminiKey,
        baseUrl: normalizeUrl(
          overrides.geminiBaseUrl ?? env.GEMINI_BASE_URL,
          'https://generativelanguage.googleapis.com',
        ),
        billingDisabledConfirmed: geminiBillingDisabledConfirmed,
        freeAllowedModels: geminiFreeModels,
      };
    }
  }

  // Cloudflare Workers AI: disabled by default until account-level Free-plan status, overage protection, and explicit allowlist are confirmed.
  let cloudflareCfg = null;
  if (cloudflareAccountId || cloudflareToken) {
    const hasCreds = Boolean(cloudflareAccountId && cloudflareToken);
    const hasFreeSafety =
      cloudflareFreePlanConfirmed && cloudflareOverageProtected && cloudflareFreeModels.size > 0;
    const paidOverride = billingMode === 'ALLOW_PAID' && cloudflareAllowPaid;

    if (!hasCreds || (!hasFreeSafety && !paidOverride)) {
      blockedSources.push({
        sourceId: 'cloudflare',
        reason: 'CLOUDFLARE_BILLING_SAFETY_UNVERIFIED',
        message:
          'cloudflare: disabled until CLOUDFLARE_ACCOUNT_ID, CLOUDFLARE_API_TOKEN, SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED=true, SYPHER_CLOUDFLARE_OVERAGE_PROTECTED=true, and SYPHER_CLOUDFLARE_FREE_MODELS are configured.',
      });
      warnings.push(
        'cloudflare: disabled (Free-plan status, overage protection, and explicit SYPHER_CLOUDFLARE_FREE_MODELS required)',
      );
    } else {
      cloudflareCfg = {
        accountId: cloudflareAccountId,
        apiToken: cloudflareToken,
        gatewayId: cloudflareGatewayId,
        baseUrl: normalizeUrl(
          overrides.cloudflareBaseUrl ?? env.CLOUDFLARE_BASE_URL,
          'https://api.cloudflare.com/client/v4',
        ),
        freePlanConfirmed: cloudflareFreePlanConfirmed,
        overageProtected: cloudflareOverageProtected,
        freeAllowedModels: cloudflareFreeModels,
      };
    }
  }

  const databaseUrl = (overrides.databaseUrl ?? env.DATABASE_URL ?? '').trim() || null;
  if (databaseUrl) {
    buildPgPoolConfig(databaseUrl, {
      sslMode: pgSslMode,
      statementTimeoutMs: databaseStatementTimeoutMs,
      nodeEnv,
      trustedInternalHosts: pgTrustedInternalHosts,
    });
  }
  const sqlitePathRaw = (overrides.sqlitePath ?? env.SQLITE_PATH ?? '').trim();
  const sqlitePath = sqlitePathRaw
    ? sqlitePathRaw === ':memory:'
      ? ':memory:'
      : path.resolve(sqlitePathRaw)
    : path.resolve('./data/sypher-cloud.sqlite');

  const guestRpm = overrides.guestRpm ?? intEnv(env, 'SYPHER_GUEST_RPM', 10, 1, 1000);
  const guestDailyRequests =
    overrides.guestDailyRequests ?? intEnv(env, 'SYPHER_GUEST_DAILY_REQUESTS', 25, 1, 100000);
  const guestDailyTokens =
    overrides.guestDailyTokens ?? intEnv(env, 'SYPHER_GUEST_DAILY_TOKENS', 50_000, 100, 100_000_000);

  return {
    nodeEnv,
    host: (overrides.host ?? env.HOST ?? '0.0.0.0').trim(),
    port: overrides.port ?? intEnv(env, 'PORT', 8787, 0, 65535),
    trustProxy: parseBool(overrides.trustProxy ?? env.SYPHER_TRUST_PROXY, false),
    trustProxyHops: overrides.trustProxyHops ?? intEnv(env, 'SYPHER_TRUST_PROXY_HOPS', 1, 1, 10),
    databaseUrl,
    pgSslMode,
    pgTrustedInternalHosts,
    databaseStatementTimeoutMs,
    sqlitePath,
    accessTokenSecret,
    abuseHmacSecret,
    ephemeralSecret,
    corsAllowedOrigins,
    billingMode,
    billingStatus: {
      billingMode,
      blockedSources,
      warnings,
      assertions: {
        groqFreePlanConfirmed,
        geminiBillingDisabledConfirmed,
        cloudflareFreePlanConfirmed,
        cloudflareOverageProtected,
      },
    },
    routing: {
      fallbackGroups: parseFallbackGroups(
        overrides.fallbackGroups ?? env.SYPHER_FREE_FALLBACK_GROUPS,
      ),
      sourceCooldownDefaultSeconds:
        overrides.sourceCooldownDefaultSeconds ??
        intEnv(env, 'SYPHER_SOURCE_COOLDOWN_DEFAULT_SEC', 60, 1, 86400),
      transientErrorCooldownSeconds:
        overrides.transientErrorCooldownSeconds ??
        intEnv(env, 'SYPHER_TRANSIENT_COOLDOWN_SEC', 15, 1, 3600),
      billingBlockedCooldownSeconds:
        overrides.billingBlockedCooldownSeconds ??
        intEnv(env, 'SYPHER_BILLING_BLOCKED_COOLDOWN_SEC', 86_400, 60, 604_800),
    },
    accessTtlSeconds: overrides.accessTtlSeconds ?? intEnv(env, 'SYPHER_ACCESS_TTL_SECONDS', 900, 1, 86400),
    userRefreshTtlSeconds:
      overrides.userRefreshTtlSeconds ?? intEnv(env, 'SYPHER_USER_REFRESH_TTL_SECONDS', 2_592_000, 60, 31_536_000),
    guestRefreshTtlSeconds:
      overrides.guestRefreshTtlSeconds ?? intEnv(env, 'SYPHER_GUEST_REFRESH_TTL_SECONDS', 604_800, 60, 2_592_000),
    modelCacheTtlMs:
      (overrides.modelCacheTtlSeconds ?? intEnv(env, 'SYPHER_MODEL_CACHE_TTL_SECONDS', 60, 1, 3600)) * 1000,
    allowedModels,
    upstream: {
      openrouter: openrouterCfg,
      groq: groqCfg,
      gemini: geminiCfg,
      cloudflare: cloudflareCfg,
      anthropic: anthropicCfg,
      openai: openaiCfg,
    },
    _redactedExtraSecrets,
    quotas: {
      guestRpm,
      guestDailyRequests,
      guestDailyTokens,
      guestIssuanceHourlyLimit:
        overrides.guestIssuanceHourlyLimit ?? intEnv(env, 'SYPHER_GUEST_ISSUANCE_HOURLY_LIMIT', 5, 1, 10000),
      guestIssuanceDailyLimit:
        overrides.guestIssuanceDailyLimit ?? intEnv(env, 'SYPHER_GUEST_ISSUANCE_DAILY_LIMIT', 10, 1, 50000),
      guestNetworkRpm:
        overrides.guestNetworkRpm ??
        intEnv(env, 'SYPHER_GUEST_NETWORK_RPM', Math.max(guestRpm, Math.ceil(guestRpm * 1.5)), 1, 5000),
      guestNetworkDailyRequests:
        overrides.guestNetworkDailyRequests ??
        intEnv(
          env,
          'SYPHER_GUEST_NETWORK_DAILY_REQUESTS',
          Math.max(guestDailyRequests, Math.ceil(guestDailyRequests * 1.6)),
          1,
          500000,
        ),
      guestNetworkDailyTokens:
        overrides.guestNetworkDailyTokens ??
        intEnv(
          env,
          'SYPHER_GUEST_NETWORK_DAILY_TOKENS',
          Math.max(guestDailyTokens, Math.ceil(guestDailyTokens * 1.6)),
          100,
          200_000_000,
        ),
      guestReservationOutputTokens:
        overrides.guestReservationOutputTokens ??
        intEnv(env, 'SYPHER_GUEST_RESERVATION_OUTPUT_TOKENS', 2048, 0, 100_000),
      userReservationOutputTokens:
        overrides.userReservationOutputTokens ??
        intEnv(env, 'SYPHER_USER_RESERVATION_OUTPUT_TOKENS', 2048, 0, 100_000),
      interruptedOutputBufferTokens:
        overrides.interruptedOutputBufferTokens ??
        intEnv(env, 'SYPHER_INTERRUPTED_OUTPUT_BUFFER_TOKENS', 128, 0, 10_000),
      userRpm: overrides.userRpm ?? intEnv(env, 'SYPHER_USER_RPM', 30, 1, 5000),
      userDailyRequests: overrides.userDailyRequests ?? intEnv(env, 'SYPHER_USER_DAILY_REQUESTS', 200, 1, 500000),
      userDailyTokens: overrides.userDailyTokens ?? intEnv(env, 'SYPHER_USER_DAILY_TOKENS', 500_000, 100, 100_000_000),
      authIpRpm: overrides.authIpRpm ?? intEnv(env, 'SYPHER_AUTH_IP_RPM', 20, 1, 5000),
    },
    limits: {
      authBodyBytes: overrides.authBodyBytes ?? 32 * 1024,
      chatBodyBytes: overrides.chatBodyBytes ?? 256 * 1024,
      importBodyBytes: overrides.importBodyBytes ?? 1024 * 1024,
      maxMessagesPerChat: overrides.maxMessagesPerChat ?? 100,
      maxImportMessages: overrides.maxImportMessages ?? 200,
      maxMessageChars: overrides.maxMessageChars ?? 32_000,
      maxTitleChars: overrides.maxTitleChars ?? 120,
      upstreamFirstByteTimeoutMs: overrides.upstreamFirstByteTimeoutMs ?? 45_000,
      upstreamStreamTimeoutMs: overrides.upstreamStreamTimeoutMs ?? 180_000,
    },
  };
}
