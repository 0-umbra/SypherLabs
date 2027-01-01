const REDACTION_PATTERNS = [
  /Bearer\s+[A-Za-z0-9._~+/=-]{6,}/gi,
  /sypher_rt_[A-Za-z0-9_-]{6,}/gi,
  /eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g,
  /sk-ant-[A-Za-z0-9_-]{6,}/gi,
  /sk-or-(?:v1-)?[A-Za-z0-9_-]{6,}/gi,
  /sk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{8,}/gi,
  /gsk_[A-Za-z0-9_-]{6,}/gi,
  /AIza[0-9A-Za-z_-]{12,}/g,
  /nvapi-[A-Za-z0-9_-]{6,}/gi,
  /\b(?:sk|pk)_[A-Za-z0-9_-]{8,}/g,
  /postgres(?:ql)?:\/\/[^/\s:@]+:[^/\s@]+@/gi,
  /(?:x-api-key|x-goog-api-key|cf-aig-authorization|authorization|api[-_]?key)\s*[:=]\s*[^\s,;]+/gi,
];

export function collectKnownSecrets(config) {
  const list = [];
  if (config?.accessTokenSecret) list.push(config.accessTokenSecret);
  if (config?.abuseHmacSecret) list.push(config.abuseHmacSecret);
  if (config?.upstream?.anthropic?.apiKey) list.push(config.upstream.anthropic.apiKey);
  if (config?.upstream?.gemini?.apiKey) list.push(config.upstream.gemini.apiKey);
  if (config?.upstream?.openai?.apiKey) list.push(config.upstream.openai.apiKey);
  if (config?.upstream?.openrouter?.apiKey) list.push(config.upstream.openrouter.apiKey);
  if (config?.upstream?.groq?.apiKey) list.push(config.upstream.groq.apiKey);
  if (config?.upstream?.cloudflare?.apiToken) list.push(config.upstream.cloudflare.apiToken);
  if (typeof config?.databaseUrl === 'string' && config.databaseUrl.trim()) {
    list.push(config.databaseUrl.trim());
    try {
      const parsedDb = new URL(config.databaseUrl.trim());
      if (parsedDb.password) {
        list.push(parsedDb.password, decodeURIComponent(parsedDb.password));
      }
    } catch {
      // Ignore malformed URL during secret collection
    }
  }
  if (Array.isArray(config?._redactedExtraSecrets)) {
    list.push(...config._redactedExtraSecrets);
  }
  return [...new Set(list)].filter((item) => typeof item === 'string' && item.length >= 6);
}

export function sanitizeMessage(raw, knownSecrets = [], maxLength = 320) {
  if (!raw || typeof raw !== 'string') return 'Unexpected gateway error.';
  let clean = raw
    .replace(/[\u0000-\u001F\u007F]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();

  for (const secret of knownSecrets) {
    if (secret && clean.includes(secret)) {
      clean = clean.split(secret).join('[REDACTED]');
    }
  }
  for (const pattern of REDACTION_PATTERNS) {
    clean = clean.replace(pattern, '[REDACTED]');
  }

  if (clean.length > maxLength) {
    clean = `${clean.slice(0, maxLength - 3)}...`;
  }
  return clean || 'Unexpected gateway error.';
}

export function sanitizeHeaderValue(value) {
  return String(value ?? '').replace(/[\r\n\u0000]/g, '').trim();
}
