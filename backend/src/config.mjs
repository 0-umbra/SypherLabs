import crypto from 'node:crypto';
import path from 'node:path';

function intEnv(env, name, fallback, min = 1, max = 1_000_000_000) {
  const raw = env[name];
  if (raw === undefined || raw === '') return fallback;
  const parsed = Number.parseInt(raw, 10);
  if (!Number.isFinite(parsed) || parsed < min || parsed > max) {
    throw new Error(`Invalid integer configuration for ${name}`);
  }
  return parsed;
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

  const allowedModelsRaw = overrides.allowedModels ?? env.SYPHER_CLOUD_ALLOWED_MODELS ?? '';
  const allowedModels = allowedModelsRaw
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean);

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
  const databaseStatementTimeoutMs =
    overrides.databaseStatementTimeoutMs ??
    intEnv(env, 'SYPHER_DATABASE_STATEMENT_TIMEOUT_MS', 30_000, 1000, 300_000);

  const anthropicKey = (overrides.anthropicApiKey ?? env.ANTHROPIC_API_KEY ?? '').trim();
  const geminiKey = (overrides.geminiApiKey ?? env.GEMINI_API_KEY ?? '').trim();
  const openaiKey = (overrides.openaiApiKey ?? env.OPENAI_API_KEY ?? '').trim();

  const databaseUrl = (overrides.databaseUrl ?? env.DATABASE_URL ?? '').trim() || null;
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
    trustProxy: (overrides.trustProxy ?? env.SYPHER_TRUST_PROXY ?? 'false').toLowerCase() === 'true',
    trustProxyHops: overrides.trustProxyHops ?? intEnv(env, 'SYPHER_TRUST_PROXY_HOPS', 1, 1, 10),
    databaseUrl,
    pgSslMode,
    databaseStatementTimeoutMs,
    sqlitePath,
    accessTokenSecret,
    abuseHmacSecret,
    ephemeralSecret,
    corsAllowedOrigins,
    accessTtlSeconds: overrides.accessTtlSeconds ?? intEnv(env, 'SYPHER_ACCESS_TTL_SECONDS', 900, 1, 86400),
    userRefreshTtlSeconds:
      overrides.userRefreshTtlSeconds ?? intEnv(env, 'SYPHER_USER_REFRESH_TTL_SECONDS', 2_592_000, 60, 31_536_000),
    guestRefreshTtlSeconds:
      overrides.guestRefreshTtlSeconds ?? intEnv(env, 'SYPHER_GUEST_REFRESH_TTL_SECONDS', 604_800, 60, 2_592_000),
    modelCacheTtlMs:
      (overrides.modelCacheTtlSeconds ?? intEnv(env, 'SYPHER_MODEL_CACHE_TTL_SECONDS', 60, 1, 3600)) * 1000,
    allowedModels: new Set(allowedModels),
    upstream: {
      anthropic: anthropicKey
        ? {
            apiKey: anthropicKey,
            baseUrl: normalizeUrl(overrides.anthropicBaseUrl ?? env.ANTHROPIC_BASE_URL, 'https://api.anthropic.com'),
          }
        : null,
      gemini: geminiKey
        ? {
            apiKey: geminiKey,
            baseUrl: normalizeUrl(
              overrides.geminiBaseUrl ?? env.GEMINI_BASE_URL,
              'https://generativelanguage.googleapis.com',
            ),
          }
        : null,
      openai: openaiKey
        ? {
            apiKey: openaiKey,
            baseUrl: normalizeUrl(overrides.openaiBaseUrl ?? env.OPENAI_BASE_URL, 'https://api.openai.com/v1'),
          }
        : null,
    },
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
