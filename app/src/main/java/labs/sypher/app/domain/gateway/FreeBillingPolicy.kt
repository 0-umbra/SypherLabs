package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import java.net.URI

enum class BillingProviderClassification {
    KNOWN_FREE_PROVIDER,
    KNOWN_PAID_OR_EXCLUDED_PROVIDER,
    SELF_HOSTED_OR_LOCAL,
    UNKNOWN_REMOTE_PROVIDER,
}

data class ModelBillingEvaluation(
    val eligible: Boolean,
    val billingTier: BillingTier,
    val billingConfidence: BillingConfidence,
    val note: String? = null,
    val reasonCode: String? = null,
)

/**
 * Pure domain billing guard enforcing strict FREE_ONLY constraints with fail-closed provider
 * classification:
 * - Known supported free providers (`openrouter`, `groq`, `gemini`): apply provider-specific rules.
 * - Explicitly supported self-hosted/local connections (`LOCAL_INFERENCE` with `local://`, or
 *   `SELF_HOSTED` on loopback/private-LAN endpoints): preserved under local-hardware policy.
 * - Known paid/excluded (`anthropic`, `openai`, `pollinations`, OAuth BYOP) and unknown remote
 *   providers (`sourceId == null`): fail closed in `FREE_ONLY` across both probe and dispatch.
 */
object FreeBillingPolicy {

    private val KNOWN_FREE_ONLY_SOURCES = setOf("openrouter", "groq", "gemini")
    private val LOCAL_SOURCE_IDS = setOf("local", "on-device", "local-inference", "on_device", "local_inference")
    private val SAFE_MODEL_ID_REGEX = Regex("^[A-Za-z0-9._:@/-]{1,160}$")
    private val STRICT_ZERO_DECIMAL_REGEX = Regex("^0(?:\\.0+)?$")
    private val PAID_MODIFIERS = listOf(":online", ":nitro", ":floor", ":extended", ":thinking")
    private val EXCLUDED_GROQ_TOKENS = listOf("whisper", "orpheus", "tts", "guard", "safeguard")
    private val EXCLUDED_GEMINI_TOKENS = listOf("embedding", "aqa", "imagen", "image-generation", "-tts", "veo")
    private val PAID_ONLY_GEMINI_TOKENS = listOf("ultra", "veo", "imagen")

    fun parseStrictZeroPrice(rawValue: String?): Boolean {
        val trimmed = rawValue?.trim() ?: return false
        if (trimmed.isEmpty() || trimmed.startsWith("-")) return false
        return STRICT_ZERO_DECIMAL_REGEX.matches(trimmed)
    }

    fun isOpenRouterFreeVariantId(
        modelId: String,
        allowFreeRouter: Boolean = true,
    ): Boolean {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty() || !SAFE_MODEL_ID_REGEX.matches(trimmed) || trimmed.contains("..")) {
            return false
        }
        val lower = trimmed.lowercase()
        if (lower == "openrouter/auto" ||
            lower.startsWith("openrouter/auto:") ||
            lower.endsWith("/auto") ||
            lower.includesAutoModifier()
        ) {
            return false
        }
        if (PAID_MODIFIERS.any { lower.contains(it) }) {
            return false
        }
        if (lower == "openrouter/free") {
            return allowFreeRouter
        }
        val colonIdx = lower.indexOf(':')
        return lower.endsWith(":free") && colonIdx > 0 && colonIdx == lower.length - 5
    }

    private fun String.includesAutoModifier(): Boolean = contains("/auto:")

    fun isGroqChatModelId(modelId: String): Boolean {
        val lower = modelId.trim().lowercase()
        if (lower.isEmpty()) return false
        return EXCLUDED_GROQ_TOKENS.none { lower.contains(it) }
    }

    fun isGeminiChatModelId(modelId: String): Boolean {
        val lower = modelId.trim().lowercase()
        if (lower.isEmpty()) return false
        return EXCLUDED_GEMINI_TOKENS.none { lower.contains(it) }
    }

    fun resolveSourceId(profile: ProviderConnectionProfile): String? {
        val parsedUri = runCatching { URI(profile.baseUrl.trim()) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase().orEmpty()
        val host = parsedUri?.host?.lowercase()?.trimEnd('.').orEmpty()
        val isHttpScheme = scheme == "http" || scheme == "https"
        // Always attribute known paid/excluded hosts regardless of presetId.
        when {
            host == "api.anthropic.com" -> return "anthropic"
            host == "api.openai.com" -> return "openai"
            host == "gen.pollinations.ai" || host.endsWith(".pollinations.ai") -> return "pollinations"
        }

        val preset = FreeProviderPresetId.fromWire(profile.presetId)
        if (preset != null) {
            return when (preset) {
                FreeProviderPresetId.POLLINATIONS_BYOP -> "pollinations"
                FreeProviderPresetId.OPENROUTER_FREE ->
                    if (isHttpScheme &&
                        (host == "openrouter.ai" || host.endsWith(".openrouter.ai") || EndpointValidator.isLoopbackHost(host))
                    ) {
                        "openrouter"
                    } else {
                        null
                    }
                FreeProviderPresetId.GROQ_FREE ->
                    if (isHttpScheme &&
                        (host == "api.groq.com" || host.endsWith(".groq.com") || EndpointValidator.isLoopbackHost(host))
                    ) {
                        "groq"
                    } else {
                        null
                    }
                FreeProviderPresetId.GEMINI_FREE ->
                    if (isHttpScheme &&
                        (host == "generativelanguage.googleapis.com" || EndpointValidator.isLoopbackHost(host))
                    ) {
                        "gemini"
                    } else {
                        null
                    }
            }
        }
        return when {
            isHttpScheme && (host == "openrouter.ai" || host.endsWith(".openrouter.ai")) -> "openrouter"
            isHttpScheme && (host == "api.groq.com" || host.endsWith(".groq.com")) -> "groq"
            isHttpScheme && host == "generativelanguage.googleapis.com" -> "gemini"
            else -> null
        }
    }

    fun classifyProvider(profile: ProviderConnectionProfile): BillingProviderClassification {
        val sourceId = resolveSourceId(profile)
        if (profile.kind == ProviderKind.ANTHROPIC_CLAUDE ||
            profile.authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE ||
            sourceId == "anthropic" ||
            sourceId == "openai" ||
            sourceId == "pollinations" ||
            (sourceId != null && sourceId !in KNOWN_FREE_ONLY_SOURCES)
        ) {
            return BillingProviderClassification.KNOWN_PAID_OR_EXCLUDED_PROVIDER
        }
        if (sourceId in KNOWN_FREE_ONLY_SOURCES) {
            return BillingProviderClassification.KNOWN_FREE_PROVIDER
        }

        val parsedUri = runCatching { URI(profile.baseUrl.trim()) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase()
        val host = parsedUri?.host?.lowercase()
        if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
            return BillingProviderClassification.UNKNOWN_REMOTE_PROVIDER
        }

        val endpointClass = EndpointValidator.classifyEndpoint(scheme = scheme, rawHost = host)
        val isSupportedSelfHostedOrLocal = when (profile.kind) {
            ProviderKind.LOCAL_INFERENCE ->
                endpointClass == EndpointClassification.LOCAL_ON_DEVICE &&
                    parsedUri.rawUserInfo == null &&
                    parsedUri.rawQuery == null &&
                    parsedUri.rawFragment == null
            ProviderKind.SELF_HOSTED ->
                (scheme == "http" || scheme == "https") &&
                    !EndpointValidator.isDisallowedSpecialHost(host) &&
                    (endpointClass == EndpointClassification.HTTP_LOOPBACK ||
                        endpointClass == EndpointClassification.HTTPS_LOOPBACK ||
                        endpointClass == EndpointClassification.HTTPS_LOCAL_OR_LAN)
            else -> false
        }

        return if (isSupportedSelfHostedOrLocal) {
            BillingProviderClassification.SELF_HOSTED_OR_LOCAL
        } else {
            BillingProviderClassification.UNKNOWN_REMOTE_PROVIDER
        }
    }

    fun evaluateOpenAiCompatibleModel(
        profile: ProviderConnectionProfile,
        modelId: String,
        pricingFields: Map<String, String?>?,
        outputModalities: List<String>?,
        paidOnly: Boolean?,
        active: Boolean?,
    ): ModelBillingEvaluation {
        val trimmedId = modelId.trim()
        val sourceId = resolveSourceId(profile)
        val classification = classifyProvider(profile)
        val isFreeOnly = profile.billingMode == BillingMode.FREE_ONLY

        if (active == false) {
            return ModelBillingEvaluation(
                eligible = false,
                billingTier = BillingTier.UNKNOWN,
                billingConfidence = BillingConfidence.UNKNOWN,
                note = "Model reported active=false by upstream catalog.",
                reasonCode = "MODEL_INACTIVE",
            )
        }

        if (isFreeOnly && classification == BillingProviderClassification.KNOWN_PAID_OR_EXCLUDED_PROVIDER) {
            return if (sourceId == "pollinations") {
                evaluatePollinationsModel(
                    pricingFields = pricingFields,
                    paidOnly = paidOnly,
                    strictFreeOnly = true,
                )
            } else {
                ModelBillingEvaluation(
                    eligible = false,
                    billingTier = BillingTier.PAID,
                    billingConfidence = BillingConfidence.PAID_ALLOWED,
                    note = "Paid provider blocked when billingMode=FREE_ONLY.",
                    reasonCode = "PAID_PROVIDER_BLOCKED_IN_FREE_ONLY",
                )
            }
        }

        if (isFreeOnly && classification == BillingProviderClassification.UNKNOWN_REMOTE_PROVIDER) {
            val pricingEval = evaluateGenericPricing(pricingFields, paidOnly)
            return ModelBillingEvaluation(
                eligible = false,
                billingTier = if (pricingEval.billingTier == BillingTier.PAID) BillingTier.PAID else BillingTier.UNKNOWN,
                billingConfidence = if (pricingEval.billingTier == BillingTier.PAID) BillingConfidence.PAID_ALLOWED else BillingConfidence.UNKNOWN,
                note = "Unknown remote provider is blocked under FREE_ONLY mode.",
                reasonCode = "UNKNOWN_REMOTE_PROVIDER_BLOCKED_IN_FREE_ONLY",
            )
        }

        when (sourceId) {
            "openrouter" -> return evaluateOpenRouterModel(
                modelId = trimmedId,
                pricingFields = pricingFields,
                outputModalities = outputModalities,
                strictFreeOnly = isFreeOnly,
            )

            "pollinations" -> return evaluatePollinationsModel(
                pricingFields = pricingFields,
                paidOnly = paidOnly,
                strictFreeOnly = isFreeOnly,
            )

            "groq" -> {
                if (!isGroqChatModelId(trimmedId)) {
                    return ModelBillingEvaluation(
                        eligible = !isFreeOnly,
                        billingTier = BillingTier.UNKNOWN,
                        billingConfidence = BillingConfidence.UNKNOWN,
                        note = "Excluded non-chat audio/TTS/guard Groq model.",
                        reasonCode = "GROQ_NON_CHAT_MODEL",
                    )
                }
                val explicitPaid = hasNonZeroPricing(pricingFields)
                if (explicitPaid) {
                    return ModelBillingEvaluation(
                        eligible = !isFreeOnly,
                        billingTier = BillingTier.PAID,
                        billingConfidence = BillingConfidence.PAID_ALLOWED,
                        note = "Non-zero pricing present on model.",
                        reasonCode = "GROQ_NON_ZERO_PRICING",
                    )
                }
                return if (isFreeOnly) {
                    ModelBillingEvaluation(
                        eligible = true,
                        billingTier = BillingTier.FREE,
                        billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                        note = "Groq free-tier chat model (plan tier cannot be remotely verified via /models).",
                    )
                } else {
                    ModelBillingEvaluation(
                        eligible = true,
                        billingTier = BillingTier.UNKNOWN,
                        billingConfidence = BillingConfidence.UNKNOWN,
                    )
                }
            }

            "gemini" -> return evaluateGeminiModel(profile, trimmedId)
        }

        if (classification == BillingProviderClassification.SELF_HOSTED_OR_LOCAL) {
            val pricingEval = evaluateGenericPricing(pricingFields, paidOnly)
            if (pricingEval.billingTier == BillingTier.PAID) {
                return pricingEval.copy(
                    eligible = !isFreeOnly,
                    reasonCode = if (isFreeOnly) "SELF_HOSTED_PAID_MODEL_IN_FREE_ONLY" else null,
                )
            }
            if (isFreeOnly) {
                return if (pricingEval.billingTier == BillingTier.FREE &&
                    pricingEval.billingConfidence == BillingConfidence.VERIFIED_ZERO_PRICE
                ) {
                    pricingEval.copy(eligible = true)
                } else {
                    ModelBillingEvaluation(
                        eligible = true,
                        billingTier = BillingTier.FREE,
                        billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                        note = "Self-hosted local or private-LAN model (runs on user-operated hardware; billing cannot be remotely verified).",
                    )
                }
            }
            return pricingEval.copy(eligible = true)
        }

        // Custom / BYOK endpoints when billingMode != FREE_ONLY
        return evaluateGenericPricing(pricingFields, paidOnly).copy(eligible = true)
    }

    fun evaluateGeminiModel(
        profile: ProviderConnectionProfile,
        modelId: String,
    ): ModelBillingEvaluation {
        val isFreeOnly = profile.billingMode == BillingMode.FREE_ONLY
        val lower = modelId.trim().lowercase()
        if (!isFreeOnly) {
            return ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.UNKNOWN,
                billingConfidence = BillingConfidence.UNKNOWN,
            )
        }
        if (classifyProvider(profile) != BillingProviderClassification.KNOWN_FREE_PROVIDER) {
            return ModelBillingEvaluation(
                eligible = false,
                billingTier = BillingTier.UNKNOWN,
                billingConfidence = BillingConfidence.UNKNOWN,
                note = "Unknown remote endpoint is blocked under FREE_ONLY mode.",
                reasonCode = "UNKNOWN_REMOTE_PROVIDER_BLOCKED_IN_FREE_ONLY",
            )
        }
        if (!isGeminiChatModelId(modelId) || PAID_ONLY_GEMINI_TOKENS.any { lower.contains(it) }) {
            return ModelBillingEvaluation(
                eligible = false,
                billingTier = BillingTier.PAID,
                billingConfidence = BillingConfidence.UNKNOWN,
                note = "Non-chat or paid-only Gemini model excluded under FREE_ONLY.",
                reasonCode = "GEMINI_EXCLUDED_IN_FREE_ONLY",
            )
        }
        return ModelBillingEvaluation(
            eligible = true,
            billingTier = BillingTier.FREE,
            billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
            note = "Gemini free-tier model when Google Cloud Billing is unlinked (not remotely verified).",
        )
    }

    fun evaluateAnthropicModel(profile: ProviderConnectionProfile): ModelBillingEvaluation {
        return if (profile.billingMode == BillingMode.FREE_ONLY) {
            ModelBillingEvaluation(
                eligible = false,
                billingTier = BillingTier.PAID,
                billingConfidence = BillingConfidence.PAID_ALLOWED,
                note = "Anthropic Claude is a paid provider blocked under FREE_ONLY.",
                reasonCode = "ANTHROPIC_BLOCKED_IN_FREE_ONLY",
            )
        } else {
            ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.UNKNOWN,
                billingConfidence = BillingConfidence.UNKNOWN,
            )
        }
    }

    fun assertOAuthValid(
        profile: ProviderConnectionProfile,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): GatewayFailure.Authentication? {
        if (profile.authScheme != AuthScheme.OAUTH_PKCE_KEYSTORE) return null
        val oauth = profile.oauthMetadata
        val providerName = oauth?.providerId ?: "OAuth provider"
        if (oauth == null || oauth.effectiveExpiryState() == OAuthExpiryState.UNKNOWN) {
            return GatewayFailure.Authentication(
                httpStatus = 401,
                userMessage = "Your $providerName OAuth credential has unknown or invalid expiry and cannot be used. Re-authorize in Connections.",
            )
        }
        if (oauth.isExpired(nowEpochMs)) {
            return GatewayFailure.Authentication(
                httpStatus = 401,
                userMessage = "Your $providerName OAuth credential has expired. Re-authorize in Connections (no refresh token is issued).",
            )
        }
        return null
    }

    fun assertProbeAllowed(
        profile: ProviderConnectionProfile,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): GatewayFailure? {
        assertOAuthValid(profile, nowEpochMs)?.let { return it }
        if (profile.billingMode != BillingMode.FREE_ONLY) {
            return null
        }
        val sourceId = resolveSourceId(profile)
        return when (classifyProvider(profile)) {
            BillingProviderClassification.KNOWN_FREE_PROVIDER,
            BillingProviderClassification.SELF_HOSTED_OR_LOCAL,
            -> null

            BillingProviderClassification.KNOWN_PAID_OR_EXCLUDED_PROVIDER ->
                GatewayFailure.Http(
                    httpStatus = 403,
                    providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                    userMessage = blockedSourceMessage(profile.displayName, sourceId),
                )

            BillingProviderClassification.UNKNOWN_REMOTE_PROVIDER ->
                GatewayFailure.Http(
                    httpStatus = 403,
                    providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                    userMessage = unknownRemoteBlockedMessage(profile.displayName),
                )
        }
    }

    fun assertDispatchEligible(
        profile: ProviderConnectionProfile,
        modelId: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): GatewayFailure? {
        assertOAuthValid(profile, nowEpochMs)?.let { return it }

        if (profile.billingMode != BillingMode.FREE_ONLY) {
            return null
        }

        val trimmedModel = modelId.trim()
        if (trimmedModel.isEmpty()) {
            return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = "Cannot dispatch an empty model ID in FREE_ONLY mode.",
            )
        }

        val sourceId = resolveSourceId(profile)
        val classification = classifyProvider(profile)
        when (classification) {
            BillingProviderClassification.KNOWN_PAID_OR_EXCLUDED_PROVIDER -> {
                return GatewayFailure.Http(
                    httpStatus = 403,
                    providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                    userMessage = blockedSourceMessage(profile.displayName, sourceId),
                )
            }

            BillingProviderClassification.UNKNOWN_REMOTE_PROVIDER -> {
                return GatewayFailure.Http(
                    httpStatus = 403,
                    providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                    userMessage = unknownRemoteBlockedMessage(profile.displayName),
                )
            }

            BillingProviderClassification.SELF_HOSTED_OR_LOCAL -> {
                val isLocalInference = profile.kind == ProviderKind.LOCAL_INFERENCE
                if (isLocalInference &&
                    (profile.availabilityState == AvailabilityState.BILLING_BLOCKED ||
                        profile.billingTier == BillingTier.PAID ||
                        profile.billingTier == BillingTier.BLOCKED ||
                        profile.billingConfidence == BillingConfidence.PAID_ALLOWED ||
                        profile.billingConfidence == BillingConfidence.USER_AUTHORIZED_BYOP)
                ) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Local inference connection \"${profile.displayName}\" (${profile.billingTier.label}, ${profile.billingConfidence.label}) is blocked under FREE_ONLY mode.",
                    )
                }
                if (profile.discoveredModels.isEmpty()) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = if (isLocalInference) {
                            "Local inference connection \"${profile.displayName}\" has no verified local model metadata for \"$trimmedModel\" under FREE_ONLY mode."
                        } else {
                            "Connection \"${profile.displayName}\" has no eligible models discovered under FREE_ONLY mode. Run Test Connection first."
                        },
                    )
                }
                val discovered: ModelDescriptor = profile.discoveredModels.firstOrNull { it.id == trimmedModel }
                    ?: return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = if (isLocalInference) {
                            "Model \"$trimmedModel\" has no verified local model metadata in \"${profile.displayName}\" under FREE_ONLY mode."
                        } else {
                            "Model \"$trimmedModel\" is not in the eligible catalog for \"${profile.displayName}\" under FREE_ONLY mode."
                        },
                    )
                if (isLocalInference && !isGenuinelyLocalModel(discovered)) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Model \"$trimmedModel\" carries remote or managed-cloud metadata and cannot be dispatched as local inference under FREE_ONLY mode.",
                    )
                }
                if (discovered.supportsTextOutput == false) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Model \"$trimmedModel\" does not emit text output and is blocked in FREE_ONLY mode.",
                    )
                }
                if (discovered.availabilityState == AvailabilityState.BILLING_BLOCKED ||
                    discovered.billingTier != BillingTier.FREE ||
                    (discovered.billingConfidence != BillingConfidence.VERIFIED_ZERO_PRICE &&
                        discovered.billingConfidence != BillingConfidence.OPERATOR_ASSERTED_FREE)
                ) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Model \"$trimmedModel\" (${discovered.billingTier.label}, ${discovered.billingConfidence.label}) cannot be dispatched under FREE_ONLY mode.",
                    )
                }
                return null
            }

            BillingProviderClassification.KNOWN_FREE_PROVIDER -> {
                // Continue to verified catalog & provider-specific rules below.
            }
        }

        if (profile.discoveredModels.isEmpty()) {
            return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = "Connection \"${profile.displayName}\" has no verified eligible models discovered under FREE_ONLY mode. Run Test Connection first.",
            )
        }

        val discovered: ModelDescriptor = profile.discoveredModels.firstOrNull { it.id == trimmedModel }
            ?: return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = "Model \"$trimmedModel\" is not in the verified eligible catalog for \"${profile.displayName}\" under FREE_ONLY mode.",
            )

        if (discovered.supportsTextOutput == false) {
            return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = "Model \"$trimmedModel\" does not emit text output and is blocked in FREE_ONLY mode.",
            )
        }

        if (discovered.availabilityState == AvailabilityState.BILLING_BLOCKED ||
            discovered.billingTier != BillingTier.FREE ||
            discovered.billingConfidence == BillingConfidence.UNKNOWN ||
            discovered.billingConfidence == BillingConfidence.PAID_ALLOWED ||
            discovered.billingConfidence == BillingConfidence.USER_AUTHORIZED_BYOP
        ) {
            return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = "Model \"$trimmedModel\" (${discovered.billingTier.label}, ${discovered.billingConfidence.label}) cannot be dispatched under FREE_ONLY mode.",
            )
        }

        when (sourceId) {
            "openrouter" -> {
                if (!isOpenRouterFreeVariantId(trimmedModel) ||
                    discovered.billingConfidence != BillingConfidence.VERIFIED_ZERO_PRICE
                ) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "OpenRouter model \"$trimmedModel\" lacks verified $0.00 pricing and exact ':free' suffix; blocked in FREE_ONLY mode.",
                    )
                }
            }

            "groq" -> {
                if (!isGroqChatModelId(trimmedModel)) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Groq model \"$trimmedModel\" is excluded from FREE_ONLY chat execution.",
                    )
                }
            }

            "gemini" -> {
                val lower = trimmedModel.lowercase()
                if (!isGeminiChatModelId(trimmedModel) || PAID_ONLY_GEMINI_TOKENS.any { lower.contains(it) }) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Gemini model \"$trimmedModel\" is excluded from FREE_ONLY chat execution.",
                    )
                }
            }

            else -> {
                return GatewayFailure.Http(
                    httpStatus = 403,
                    providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                    userMessage = unknownRemoteBlockedMessage(profile.displayName),
                )
            }
        }

        return null
    }

    private fun blockedSourceMessage(displayName: String, sourceId: String?): String = when (sourceId) {
        "pollinations" ->
            "Pollinations BYOP (\"$displayName\") cannot enforce Quest-only zero-paid-spend access or hard spending caps and is excluded from FREE_ONLY mode. Switch the connection to Allow Paid or choose a verified free provider."
        else ->
            "Provider \"$displayName\" is blocked because connection billing mode is FREE_ONLY."
    }

    private fun unknownRemoteBlockedMessage(displayName: String): String =
        "Provider \"$displayName\" is an unverified remote endpoint without a supported FREE_ONLY policy. Switch Billing Policy to Allow Paid or use a verified free provider preset."

    private fun evaluateOpenRouterModel(
        modelId: String,
        pricingFields: Map<String, String?>?,
        outputModalities: List<String>?,
        strictFreeOnly: Boolean,
    ): ModelBillingEvaluation {
        val isFreeId = isOpenRouterFreeVariantId(modelId)
        val hasAllZeroPricing = isStrictlyAllZeroPricing(pricingFields)
        val hasNonZero = hasNonZeroPricing(pricingFields)
        val supportsText = outputModalities == null || outputModalities.any { it.equals("text", ignoreCase = true) }

        if (isFreeId && hasAllZeroPricing && supportsText) {
            return ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.FREE,
                billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                note = "Verified $0.00 prompt, completion, and add-on pricing from OpenRouter /models.",
            )
        }

        val tier = when {
            hasNonZero || PAID_MODIFIERS.any { modelId.lowercase().contains(it) } ||
                modelId.equals("openrouter/auto", ignoreCase = true) -> BillingTier.PAID
            else -> BillingTier.UNKNOWN
        }
        val confidence = if (tier == BillingTier.PAID) {
            BillingConfidence.PAID_ALLOWED
        } else {
            BillingConfidence.UNKNOWN
        }

        return if (strictFreeOnly) {
            ModelBillingEvaluation(
                eligible = false,
                billingTier = tier,
                billingConfidence = confidence,
                note = if (!supportsText) {
                    "OpenRouter model does not output text."
                } else {
                    "OpenRouter model lacks verified $0.00 pricing or exact ':free' suffix; blocked in FREE_ONLY."
                },
                reasonCode = "OPENROUTER_NOT_VERIFIED_FREE",
            )
        } else {
            ModelBillingEvaluation(
                eligible = true,
                billingTier = tier,
                billingConfidence = confidence,
            )
        }
    }

    private fun evaluatePollinationsModel(
        pricingFields: Map<String, String?>?,
        paidOnly: Boolean?,
        strictFreeOnly: Boolean,
    ): ModelBillingEvaluation {
        val tier = if (paidOnly == true) BillingTier.PAID else BillingTier.UNKNOWN
        val confidence = when (paidOnly) {
            true -> BillingConfidence.PAID_ALLOWED
            false -> BillingConfidence.USER_AUTHORIZED_BYOP
            null -> BillingConfidence.UNKNOWN
        }
        if (strictFreeOnly) {
            return ModelBillingEvaluation(
                eligible = false,
                billingTier = tier,
                billingConfidence = confidence,
                note = "Pollinations BYOP cannot guarantee Quest-only zero-paid-spend access and is excluded from FREE_ONLY mode.",
                reasonCode = "POLLINATIONS_EXCLUDED_FROM_FREE_ONLY",
            )
        }
        return when (paidOnly) {
            true -> ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.PAID,
                billingConfidence = BillingConfidence.PAID_ALLOWED,
                note = "Pollinations marked paid_only=true (requires paid Pollen pack balance).",
            )
            false -> {
                val hasZero = isStrictlyAllZeroPricing(pricingFields)
                ModelBillingEvaluation(
                    eligible = true,
                    billingTier = BillingTier.UNKNOWN,
                    billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
                    note = if (hasZero) {
                        "Pollinations paid_only=false with zero unit pricing listed; billing depends on key Quest-only setting."
                    } else {
                        "Pollinations paid_only=false (uses Pollen balance; falls back to paid pack unless Quest-only is manually toggled on key)."
                    },
                )
            }
            null -> ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.UNKNOWN,
                billingConfidence = BillingConfidence.UNKNOWN,
                note = "Pollinations paid_only flag missing; treated as unverified billing tier.",
            )
        }
    }

    private fun evaluateGenericPricing(
        pricingFields: Map<String, String?>?,
        paidOnly: Boolean?,
    ): ModelBillingEvaluation {
        if (paidOnly == true || hasNonZeroPricing(pricingFields)) {
            return ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.PAID,
                billingConfidence = BillingConfidence.PAID_ALLOWED,
                note = "Upstream /models metadata indicates non-zero or paid-only billing.",
            )
        }
        if (paidOnly == false && isStrictlyAllZeroPricing(pricingFields)) {
            return ModelBillingEvaluation(
                eligible = true,
                billingTier = BillingTier.FREE,
                billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                note = "Upstream /models metadata indicates strictly $0.00 pricing.",
            )
        }
        return ModelBillingEvaluation(
            eligible = true,
            billingTier = BillingTier.UNKNOWN,
            billingConfidence = BillingConfidence.UNKNOWN,
        )
    }

    private fun isStrictlyAllZeroPricing(pricingFields: Map<String, String?>?): Boolean {
        if (pricingFields.isNullOrEmpty()) return false
        val prompt = pricingFields["prompt"]
        val completion = pricingFields["completion"]
        if (!parseStrictZeroPrice(prompt) || !parseStrictZeroPrice(completion)) {
            return false
        }
        for ((_, value) in pricingFields) {
            if (value == null) continue
            if (!parseStrictZeroPrice(value)) return false
        }
        return true
    }

    private fun hasNonZeroPricing(pricingFields: Map<String, String?>?): Boolean {
        if (pricingFields.isNullOrEmpty()) return false
        for ((_, value) in pricingFields) {
            if (value == null) continue
            if (!parseStrictZeroPrice(value)) return true
        }
        return false
    }

    private fun isGenuinelyLocalModel(model: ModelDescriptor): Boolean {
        if (model.isManagedCloud) return false
        if (!model.cloudProviderName.isNullOrBlank()) return false
        if (model.category == DiscoveryCategory.SYPHER_CLOUD) return false
        if (model.sourceConnectionId == ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID) return false
        val cleanSourceId = model.sourceId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanSourceId != null && cleanSourceId !in LOCAL_SOURCE_IDS) {
            return false
        }
        return true
    }
}
