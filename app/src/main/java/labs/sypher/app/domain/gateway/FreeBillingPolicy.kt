package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import java.net.URI

data class ModelBillingEvaluation(
    val eligible: Boolean,
    val billingTier: BillingTier,
    val billingConfidence: BillingConfidence,
    val note: String? = null,
    val reasonCode: String? = null,
)

/**
 * Pure domain billing guard enforcing strict FREE_ONLY constraints on free-provider presets
 * and OAuth BYOP / token-expiry boundaries while preserving existing BYOK & self-hosted endpoints.
 */
object FreeBillingPolicy {

    private val KNOWN_FREE_ONLY_SOURCES = setOf("openrouter", "groq", "gemini")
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
        val preset = FreeProviderPresetId.fromWire(profile.presetId)
        if (preset != null) {
            return when (preset) {
                FreeProviderPresetId.OPENROUTER_FREE -> "openrouter"
                FreeProviderPresetId.GROQ_FREE -> "groq"
                FreeProviderPresetId.GEMINI_FREE -> "gemini"
                FreeProviderPresetId.POLLINATIONS_BYOP -> "pollinations"
            }
        }
        val host = extractHostLower(profile.baseUrl)
        return when {
            host == "openrouter.ai" || host.endsWith(".openrouter.ai") -> "openrouter"
            host == "api.groq.com" || host.endsWith(".groq.com") -> "groq"
            host == "gen.pollinations.ai" || host.endsWith(".pollinations.ai") -> "pollinations"
            host == "generativelanguage.googleapis.com" -> "gemini"
            host == "api.anthropic.com" -> "anthropic"
            host == "api.openai.com" -> "openai"
            else -> null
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

        if (isFreeOnly && (profile.kind == ProviderKind.ANTHROPIC_CLAUDE || sourceId == "openai" || sourceId == "anthropic")) {
            return ModelBillingEvaluation(
                eligible = false,
                billingTier = BillingTier.PAID,
                billingConfidence = BillingConfidence.PAID_ALLOWED,
                note = "Paid provider blocked when billingMode=FREE_ONLY.",
                reasonCode = "PAID_PROVIDER_BLOCKED_IN_FREE_ONLY",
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
        }

        // Standard BYOK / Self-Hosted / Custom OpenAI-compatible endpoints
        val pricingEval = evaluateGenericPricing(pricingFields, paidOnly)
        if (isFreeOnly && pricingEval.billingTier != BillingTier.FREE) {
            return pricingEval.copy(
                eligible = false,
                reasonCode = "UNVERIFIED_OR_PAID_IN_FREE_ONLY",
            )
        }
        return pricingEval.copy(eligible = true)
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
        if (profile.kind == ProviderKind.ANTHROPIC_CLAUDE ||
            sourceId == "anthropic" ||
            sourceId == "openai" ||
            sourceId == "pollinations" ||
            (sourceId != null && sourceId !in KNOWN_FREE_ONLY_SOURCES)
        ) {
            return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = blockedSourceMessage(profile.displayName, sourceId),
            )
        }
        return null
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
        if (profile.kind == ProviderKind.ANTHROPIC_CLAUDE ||
            sourceId == "anthropic" ||
            sourceId == "openai" ||
            sourceId == "pollinations" ||
            (sourceId != null && sourceId !in KNOWN_FREE_ONLY_SOURCES)
        ) {
            return GatewayFailure.Http(
                httpStatus = 403,
                providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                userMessage = blockedSourceMessage(profile.displayName, sourceId),
            )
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
                if (discovered.billingConfidence != BillingConfidence.VERIFIED_ZERO_PRICE) {
                    return GatewayFailure.Http(
                        httpStatus = 403,
                        providerCode = "BILLING_MODE_FREE_ONLY_BLOCKED",
                        userMessage = "Model \"$trimmedModel\" on custom endpoint lacks verified $0.00 pricing for FREE_ONLY mode.",
                    )
                }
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

    private fun extractHostLower(rawUrl: String): String =
        runCatching { URI(rawUrl.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
}
