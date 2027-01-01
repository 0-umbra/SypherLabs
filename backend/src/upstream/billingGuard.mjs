export class BillingGuardError extends Error {
  constructor(code, message, status = 403) {
    super(message);
    this.name = 'BillingGuardError';
    this.code = code;
    this.status = status;
  }
}

export const FREE_ONLY_FORBIDDEN_SOURCES = new Set(['openai', 'anthropic']);
const FREE_ONLY_KNOWN_SOURCES = new Set(['openrouter', 'groq', 'gemini', 'cloudflare']);
const PAID_MODIFIERS = [':online', ':nitro', ':floor', ':extended', ':thinking'];
const SAFE_MODEL_ID_REGEX = /^[a-zA-Z0-9._:@/-]+$/;

export function looksLikePaidOrBlockedModelId(modelId) {
  if (typeof modelId !== 'string') return false;
  const lower = modelId.trim().toLowerCase();
  if (!lower) return false;
  if (lower === 'openrouter/auto' || lower.startsWith('openrouter/auto:')) return true;
  if (PAID_MODIFIERS.some((modifier) => lower.includes(modifier))) return true;
  if (lower.endsWith(':free')) return false;
  return (
    /^(?:openai|anthropic)::/i.test(lower) ||
    /^anthropic\//i.test(lower) ||
    /(?:^|\/|::)(?:gpt-4|gpt-3\.5|gpt-5|o1(?:-|$)|o3(?:-|$)|o4(?:-|$)|chatgpt-|claude-)/i.test(lower)
  );
}

export function parseStrictZeroPrice(value) {
  if (typeof value === 'number') {
    return Number.isFinite(value) && value === 0 && !Object.is(value, -0);
  }
  if (typeof value === 'string') {
    const trimmed = value.trim();
    return /^0(?:\.0+)?$/.test(trimmed);
  }
  return false;
}

export function isOpenRouterFreeVariantId(modelId, { allowFreeRouter = true } = {}) {
  if (typeof modelId !== 'string') return false;
  const trimmed = modelId.trim();
  if (!trimmed || trimmed.length > 160 || !SAFE_MODEL_ID_REGEX.test(trimmed) || trimmed.includes('..')) {
    return false;
  }
  const lower = trimmed.toLowerCase();
  if (
    lower === 'openrouter/auto' ||
    lower.startsWith('openrouter/auto:') ||
    lower.endsWith('/auto') ||
    lower.includes('/auto:')
  ) {
    return false;
  }
  for (const modifier of PAID_MODIFIERS) {
    if (lower.includes(modifier)) {
      return false;
    }
  }
  if (lower === 'openrouter/free') {
    return Boolean(allowFreeRouter);
  }
  return (
    lower.endsWith(':free') &&
    lower.indexOf(':') > 0 &&
    lower.indexOf(':') === lower.length - 5
  );
}

export function validateOpenRouterFreeModel(rawModel, openrouterConfig) {
  const id = typeof rawModel?.id === 'string' ? rawModel.id.trim() : '';
  if (!isOpenRouterFreeVariantId(id, { allowFreeRouter: openrouterConfig?.allowFreeRouter ?? true })) {
    return {
      eligible: false,
      reason: 'OPENROUTER_PAID_OR_UNVERIFIED_MODEL_ID',
      detail: `Model '${id || '<empty>'}' is not an exact ':free' variant or allowed free router.`,
    };
  }

  const pricing = rawModel?.pricing;
  if (!pricing || typeof pricing !== 'object' || Array.isArray(pricing)) {
    return {
      eligible: false,
      reason: 'OPENROUTER_UNKNOWN_PRICING',
      detail: `Model '${id}' omitted pricing metadata; failing closed in FREE_ONLY mode.`,
    };
  }

  if (!parseStrictZeroPrice(pricing.prompt) || !parseStrictZeroPrice(pricing.completion)) {
    return {
      eligible: false,
      reason: 'OPENROUTER_NON_ZERO_PRICING',
      detail: `Model '${id}' has non-zero or unknown prompt/completion pricing.`,
    };
  }

  for (const [priceKey, priceVal] of Object.entries(pricing)) {
    if (priceVal === undefined || priceVal === null) continue;
    if (!parseStrictZeroPrice(priceVal)) {
      return {
        eligible: false,
        reason: 'OPENROUTER_NON_ZERO_ADDON_PRICING',
        detail: `Model '${id}' has non-zero pricing for '${priceKey}'.`,
      };
    }
  }

  const outputModalities = rawModel?.architecture?.output_modalities;
  if (Array.isArray(outputModalities) && !outputModalities.includes('text')) {
    return {
      eligible: false,
      reason: 'OPENROUTER_NON_TEXT_MODEL',
      detail: `Model '${id}' does not emit text output.`,
    };
  }

  return {
    eligible: true,
    reason: 'VERIFIED_OPENROUTER_FREE',
    billingTier: 'free',
    billingConfidence: 'verified_zero_price',
    billingAssertionNote: 'Verified zero prompt/completion/request pricing from OpenRouter /models.',
  };
}

function hasAnyCloudflarePaidMarker(rawModel) {
  if (!rawModel || typeof rawModel !== 'object') return false;
  if (rawModel.paid_only === true || rawModel.requires_paid === true || rawModel.is_paid === true) {
    return true;
  }
  if (rawModel.pricing && typeof rawModel.pricing === 'object') {
    for (const val of Object.values(rawModel.pricing)) {
      if (val !== undefined && val !== null && !parseStrictZeroPrice(val)) {
        return true;
      }
    }
  }
  if (Array.isArray(rawModel.properties)) {
    for (const prop of rawModel.properties) {
      const pid = String(prop?.property_id ?? '').toLowerCase();
      const pval = prop?.value;
      if ((pid === 'paid' || pid === 'paid_only') && pval !== false && pval !== 'false' && pval !== 0) {
        return true;
      }
    }
  }
  return false;
}

export function evaluateSourceModelEligibility({ sourceId, upstreamModelId, rawModel = null, config }) {
  const billingMode = config?.billingMode ?? 'FREE_ONLY';
  const cleanSource = typeof sourceId === 'string' ? sourceId.trim().toLowerCase() : '';
  const cleanModel = typeof upstreamModelId === 'string' ? upstreamModelId.trim() : '';

  if (!cleanSource || !cleanModel || !SAFE_MODEL_ID_REGEX.test(cleanModel) || cleanModel.includes('..')) {
    return {
      eligible: false,
      reason: 'INVALID_SOURCE_OR_MODEL',
      detail: 'Missing or unsafe upstream source/model identifier.',
    };
  }

  if (billingMode === 'ALLOW_PAID') {
    const sourceCfg = config?.upstream?.[cleanSource];
    if (!sourceCfg) {
      return {
        eligible: false,
        reason: 'SOURCE_NOT_CONFIGURED',
        detail: `Source '${cleanSource}' is not configured.`,
      };
    }
    const openrouterFreeCheck =
      cleanSource === 'openrouter' && rawModel
        ? validateOpenRouterFreeModel(rawModel, sourceCfg)
        : null;
    const isFree = Boolean(openrouterFreeCheck?.eligible);
    return {
      eligible: true,
      reason: isFree ? 'VERIFIED_OPENROUTER_FREE' : 'ALLOW_PAID_MODE_ENABLED',
      billingTier: isFree ? 'free' : 'paid',
      billingConfidence: isFree ? 'verified_zero_price' : 'paid_allowed',
      billingAssertionNote: isFree
        ? openrouterFreeCheck.billingAssertionNote
        : 'Allowed because SYPHER_BILLING_MODE=ALLOW_PAID.',
    };
  }

  // Strict FREE_ONLY mode
  if (FREE_ONLY_FORBIDDEN_SOURCES.has(cleanSource)) {
    return {
      eligible: false,
      reason: 'PAID_PROVIDER_BLOCKED_IN_FREE_ONLY',
      detail: `Provider '${cleanSource}' is strictly disabled when SYPHER_BILLING_MODE=FREE_ONLY.`,
    };
  }
  if (!FREE_ONLY_KNOWN_SOURCES.has(cleanSource)) {
    return {
      eligible: false,
      reason: 'UNKNOWN_OR_UNVERIFIED_SOURCE',
      detail: `Source '${cleanSource}' is not an eligible FREE_ONLY provider.`,
    };
  }

  const sourceCfg = config?.upstream?.[cleanSource];
  if (!sourceCfg) {
    return {
      eligible: false,
      reason: 'SOURCE_DISABLED_OR_UNCONFIGURED',
      detail: `Source '${cleanSource}' is not enabled for FREE_ONLY inference.`,
    };
  }

  if (cleanSource === 'openrouter') {
    return validateOpenRouterFreeModel(rawModel, sourceCfg);
  }

  if (cleanSource === 'groq') {
    if (!sourceCfg.freePlanConfirmed || !(sourceCfg.freeAllowedModels instanceof Set) || sourceCfg.freeAllowedModels.size === 0) {
      return {
        eligible: false,
        reason: 'GROQ_CONFIRMATION_OR_ALLOWLIST_MISSING',
        detail: 'Groq requires SYPHER_GROQ_FREE_PLAN_CONFIRMED=true and SYPHER_GROQ_FREE_MODELS in FREE_ONLY.',
      };
    }
    if (!sourceCfg.freeAllowedModels.has(cleanModel)) {
      return {
        eligible: false,
        reason: 'GROQ_MODEL_NOT_IN_FREE_ALLOWLIST',
        detail: `Model '${cleanModel}' is not in SYPHER_GROQ_FREE_MODELS.`,
      };
    }
    return {
      eligible: true,
      reason: 'OPERATOR_ASSERTED_GROQ_FREE',
      billingTier: 'free',
      billingConfidence: 'operator_asserted_free',
      billingAssertionNote:
        'Operator asserted Free plan via SYPHER_GROQ_FREE_PLAN_CONFIRMED and SYPHER_GROQ_FREE_MODELS (not remotely proven).',
    };
  }

  if (cleanSource === 'gemini') {
    if (!sourceCfg.billingDisabledConfirmed || !(sourceCfg.freeAllowedModels instanceof Set) || sourceCfg.freeAllowedModels.size === 0) {
      return {
        eligible: false,
        reason: 'GEMINI_CONFIRMATION_OR_ALLOWLIST_MISSING',
        detail: 'Gemini requires SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true and SYPHER_GEMINI_FREE_MODELS in FREE_ONLY.',
      };
    }
    if (!sourceCfg.freeAllowedModels.has(cleanModel)) {
      return {
        eligible: false,
        reason: 'GEMINI_MODEL_NOT_IN_FREE_ALLOWLIST',
        detail: `Model '${cleanModel}' is not in SYPHER_GEMINI_FREE_MODELS.`,
      };
    }
    return {
      eligible: true,
      reason: 'OPERATOR_ASSERTED_GEMINI_FREE',
      billingTier: 'free',
      billingConfidence: 'operator_asserted_free',
      billingAssertionNote:
        'Operator asserted unlinked Cloud Billing via SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED and SYPHER_GEMINI_FREE_MODELS (not remotely proven).',
    };
  }

  if (cleanSource === 'cloudflare') {
    if (
      !sourceCfg.freePlanConfirmed ||
      !sourceCfg.overageProtected ||
      !(sourceCfg.freeAllowedModels instanceof Set) ||
      sourceCfg.freeAllowedModels.size === 0
    ) {
      return {
        eligible: false,
        reason: 'CLOUDFLARE_BILLING_SAFETY_UNVERIFIED',
        detail:
          'Cloudflare remains disabled unless Free-plan status, overage protection, and SYPHER_CLOUDFLARE_FREE_MODELS are explicitly confirmed.',
      };
    }
    if (!sourceCfg.freeAllowedModels.has(cleanModel) || hasAnyCloudflarePaidMarker(rawModel)) {
      return {
        eligible: false,
        reason: 'CLOUDFLARE_MODEL_NOT_IN_FREE_ALLOWLIST',
        detail: `Model '${cleanModel}' is excluded from Cloudflare FREE_ONLY allowlist or marked paid.`,
      };
    }
    return {
      eligible: true,
      reason: 'OPERATOR_ASSERTED_CLOUDFLARE_FREE',
      billingTier: 'free',
      billingConfidence: 'operator_asserted_free',
      billingAssertionNote:
        'Operator asserted Cloudflare Workers Free plan, overage protection, and SYPHER_CLOUDFLARE_FREE_MODELS.',
    };
  }

  return {
    eligible: false,
    reason: 'UNKNOWN_OR_UNVERIFIED_SOURCE',
    detail: `Source '${cleanSource}' is not an eligible FREE_ONLY provider.`,
  };
}

export function assertDispatchEligible(candidate, config, dispatchOptions = {}) {
  if (!candidate || typeof candidate !== 'object') {
    throw new BillingGuardError('BILLING_GUARD_BLOCKED', 'Missing upstream candidate for dispatch.');
  }
  if (dispatchOptions.plugins && Array.isArray(dispatchOptions.plugins) && dispatchOptions.plugins.length > 0) {
    throw new BillingGuardError('BILLING_GUARD_BLOCKED', 'Paid upstream plugins are blocked by billing guard.');
  }
  if (dispatchOptions.fallbackModels && Array.isArray(dispatchOptions.fallbackModels) && dispatchOptions.fallbackModels.length > 0) {
    throw new BillingGuardError(
      'BILLING_GUARD_BLOCKED',
      'Upstream server-side fallback model arrays are forbidden; all fallback must be validated locally.',
    );
  }

  const check = evaluateSourceModelEligibility({
    sourceId: candidate.sourceId,
    upstreamModelId: candidate.upstreamModelId ?? candidate.id,
    rawModel: candidate._rawDiscovery ?? null,
    config,
  });

  if (!check.eligible) {
    throw new BillingGuardError('BILLING_GUARD_BLOCKED', check.detail ?? 'Upstream candidate blocked by billing guard.');
  }

  if ((config?.billingMode ?? 'FREE_ONLY') === 'FREE_ONLY' && check.billingTier !== 'free') {
    throw new BillingGuardError(
      'BILLING_GUARD_BLOCKED',
      `Model '${candidate.id}' is not verified free under SYPHER_BILLING_MODE=FREE_ONLY.`,
    );
  }

  return check;
}
