package labs.sypher.app.domain.model

enum class BillingMode(
    val wireName: String,
    val label: String,
) {
    FREE_ONLY(
        wireName = "FREE_ONLY",
        label = "Free Only",
    ),
    ALLOW_PAID(
        wireName = "ALLOW_PAID",
        label = "Allow Paid",
    ),
    UNKNOWN(
        wireName = "UNKNOWN",
        label = "Unknown",
    );

    companion object {
        fun fromWire(raw: String?): BillingMode {
            val clean = raw?.trim()?.uppercase() ?: return UNKNOWN
            return entries.firstOrNull { it.wireName.equals(clean, ignoreCase = true) || it.name == clean }
                ?: UNKNOWN
        }
    }
}

enum class BillingTier(
    val wireName: String,
    val label: String,
) {
    FREE(wireName = "free", label = "Free"),
    PAID(wireName = "paid", label = "Paid"),
    MIXED(wireName = "mixed", label = "Mixed"),
    BLOCKED(wireName = "blocked", label = "Blocked"),
    UNKNOWN(wireName = "unknown", label = "Unknown");

    companion object {
        fun fromWire(raw: String?): BillingTier {
            val clean = raw?.trim()?.lowercase() ?: return UNKNOWN
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
                ?: UNKNOWN
        }
    }
}

enum class BillingConfidence(
    val wireName: String,
    val label: String,
) {
    VERIFIED_ZERO_PRICE(
        wireName = "verified_zero_price",
        label = "Verified $0 Pricing",
    ),
    OPERATOR_ASSERTED_FREE(
        wireName = "operator_asserted_free",
        label = "Operator-Asserted Free",
    ),
    USER_AUTHORIZED_BYOP(
        wireName = "user_authorized_byop",
        label = "User-Authorized BYOP",
    ),
    PAID_ALLOWED(
        wireName = "paid_allowed",
        label = "Paid Allowed",
    ),
    UNKNOWN(
        wireName = "unknown",
        label = "Unverified",
    );

    companion object {
        fun fromWire(raw: String?): BillingConfidence {
            val clean = raw?.trim()?.lowercase() ?: return UNKNOWN
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
                ?: UNKNOWN
        }
    }
}

enum class AvailabilityState(
    val wireName: String,
    val label: String,
) {
    AVAILABLE(wireName = "available", label = "Available"),
    COOLDOWN(wireName = "cooldown", label = "Cooling Down"),
    DAILY_EXHAUSTED(wireName = "daily_exhausted", label = "Daily Limit"),
    EXPIRED_AUTH(wireName = "expired_auth", label = "Auth Expired"),
    BILLING_BLOCKED(wireName = "billing_blocked", label = "Billing Blocked"),
    UNCONFIGURED(wireName = "unconfigured", label = "Unconfigured"),
    UNKNOWN(wireName = "unknown", label = "Unknown");

    companion object {
        fun fromWire(raw: String?): AvailabilityState {
            val clean = raw?.trim()?.lowercase() ?: return UNKNOWN
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
                ?: UNKNOWN
        }
    }
}

enum class ProviderAuthType(val label: String) {
    CLOUD_SESSION("Sypher Cloud Session"),
    API_KEY_BEARER("API Key (Bearer)"),
    API_KEY_CUSTOM_HEADER("API Key (Custom Header)"),
    OAUTH_PKCE("OAuth 2.1 Device Flow"),
    NONE_LOCAL("No Credential"),
    UNKNOWN("Unknown"),
}

enum class OAuthExpiryState {
    KNOWN,
    @Deprecated("Pre-authoritative requested-expiry fallback; treated as UNKNOWN (unverified) for credential safety.")
    CONSERVATIVE_FALLBACK,
    UNKNOWN,
}

data class OAuthConnectionMetadata(
    val providerId: String,
    val subject: String? = null,
    val username: String? = null,
    val grantedScope: String? = null,
    val issuedAtEpochMs: Long? = null,
    val expiresAtEpochMs: Long? = null,
    val supportsRefresh: Boolean = false,
    val clientId: String? = null,
    val expiryState: OAuthExpiryState = if (expiresAtEpochMs != null) {
        OAuthExpiryState.KNOWN
    } else {
        OAuthExpiryState.UNKNOWN
    },
    val questPollenOnly: Boolean? = null,
    val pollenBudget: Double? = null,
) {
    fun effectiveExpiryState(): OAuthExpiryState = when {
        expiresAtEpochMs == null -> OAuthExpiryState.UNKNOWN
        expiryState != OAuthExpiryState.KNOWN -> OAuthExpiryState.UNKNOWN
        else -> OAuthExpiryState.KNOWN
    }

    fun isExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        effectiveExpiryState() != OAuthExpiryState.KNOWN ||
            expiresAtEpochMs == null ||
            nowEpochMs >= expiresAtEpochMs
}

enum class FreeProviderPresetId(val wireId: String) {
    OPENROUTER_FREE("openrouter-free"),
    GROQ_FREE("groq-free"),
    GEMINI_FREE("gemini-free"),
    POLLINATIONS_BYOP("pollinations-byop");

    companion object {
        fun fromWire(raw: String?): FreeProviderPresetId? =
            entries.firstOrNull { it.wireId.equals(raw?.trim(), ignoreCase = true) }
    }
}

data class FreeProviderPreset(
    val id: FreeProviderPresetId,
    val displayName: String,
    val shortLabel: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val authScheme: AuthScheme,
    val customHeaderName: String = "",
    val billingMode: BillingMode,
    val billingTier: BillingTier,
    val billingConfidence: BillingConfidence,
    val usesOAuthPkce: Boolean = false,
    val restrictionSummary: String,
)

object FreeProviderPresets {
    val OPENROUTER_FREE = FreeProviderPreset(
        id = FreeProviderPresetId.OPENROUTER_FREE,
        displayName = "OpenRouter (Free Only)",
        shortLabel = "OpenRouter Free",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://openrouter.ai/api/v1",
        authScheme = AuthScheme.BEARER_KEYSTORE,
        billingMode = BillingMode.FREE_ONLY,
        billingTier = BillingTier.FREE,
        billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
        restrictionSummary = "Strict FREE_ONLY: only :free variants (or openrouter/free) with verified $0.00 prompt, completion, and add-on pricing are allowed; paid models and :online/:nitro/:floor/:extended/:thinking modifiers are blocked.",
    )

    val GROQ_FREE = FreeProviderPreset(
        id = FreeProviderPresetId.GROQ_FREE,
        displayName = "Groq (Free Tier)",
        shortLabel = "Groq Free",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://api.groq.com/openai/v1",
        authScheme = AuthScheme.BEARER_KEYSTORE,
        billingMode = BillingMode.FREE_ONLY,
        billingTier = BillingTier.UNKNOWN,
        billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
        restrictionSummary = "Free only on Groq Free-tier accounts without paid Developer upgrade. Groq /models does not remotely prove account billing tier; audio/TTS/guard models are excluded.",
    )

    val GEMINI_FREE = FreeProviderPreset(
        id = FreeProviderPresetId.GEMINI_FREE,
        displayName = "Google Gemini (Free Tier)",
        shortLabel = "Gemini Free",
        kind = ProviderKind.GOOGLE_GEMINI,
        baseUrl = "https://generativelanguage.googleapis.com",
        authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
        customHeaderName = "x-goog-api-key",
        billingMode = BillingMode.FREE_ONLY,
        billingTier = BillingTier.UNKNOWN,
        billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
        restrictionSummary = "Free only when Google Cloud Billing is unlinked in AI Studio. Gemini /models cannot remotely verify billing linkage; non-chat/media models are excluded.",
    )

    val POLLINATIONS_BYOP = FreeProviderPreset(
        id = FreeProviderPresetId.POLLINATIONS_BYOP,
        displayName = "Pollinations (OAuth BYOP)",
        shortLabel = "Pollinations OAuth",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://gen.pollinations.ai/v1",
        authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
        billingMode = BillingMode.ALLOW_PAID,
        billingTier = BillingTier.UNKNOWN,
        billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
        usesOAuthPkce = true,
        restrictionSummary = "Uses RFC 8628 Device Flow on enter.pollinations.ai to mint a scoped sk_... key (no refresh tokens). Pollinations cannot enforce Quest-balance-only access during authorization (defaults off on consent) and budget is only a pre-request estimate, not a hard spending cap. Excluded from FREE_ONLY mode; requires Allow Paid.",
    )

    val ALL: List<FreeProviderPreset> = listOf(
        OPENROUTER_FREE,
        GROQ_FREE,
        GEMINI_FREE,
        POLLINATIONS_BYOP,
    )

    fun findById(id: String?): FreeProviderPreset? =
        FreeProviderPresetId.fromWire(id)?.let { enumId ->
            ALL.firstOrNull { it.id == enumId }
        }
}

enum class ProviderKind(
    val displayName: String,
    val shortLabel: String,
    val description: String,
    val defaultEndpointExample: String,
) {
    OPENAI_COMPATIBLE(
        displayName = "OpenAI-Compatible API",
        shortLabel = "OpenAI-Compat",
        description = "Standard /v1/models and /v1/chat/completions REST/SSE contract.",
        defaultEndpointExample = "https://api.example.com/v1",
    ),
    ANTHROPIC_CLAUDE(
        displayName = "Anthropic Claude",
        shortLabel = "Claude",
        description = "Native Anthropic Messages API (/v1/messages) with SSE streaming and usage metadata.",
        defaultEndpointExample = "https://api.anthropic.com",
    ),
    GOOGLE_GEMINI(
        displayName = "Google Gemini",
        shortLabel = "Gemini",
        description = "Native Google Gemini GenerateContent API (/v1beta/models) with SSE streaming and usage metadata.",
        defaultEndpointExample = "https://generativelanguage.googleapis.com",
    ),
    CUSTOM_BASE_URL(
        displayName = "Custom Base URL",
        shortLabel = "Custom URL",
        description = "Bring-your-own OpenAI-compatible gateway, reverse proxy, or router.",
        defaultEndpointExample = "https://gateway.internal.example/v1",
    ),
    CLOUD_API(
        displayName = "Cloud Provider API",
        shortLabel = "Cloud API",
        description = "Managed OpenAI-compatible cloud inference over HTTPS with Keystore auth.",
        defaultEndpointExample = "https://inference.example.com/v1",
    ),
    SELF_HOSTED(
        displayName = "Self-Hosted Endpoint",
        shortLabel = "Self-Hosted",
        description = "Private LAN or loopback OpenAI-compatible servers (Ollama, vLLM, LM Studio).",
        defaultEndpointExample = "http://127.0.0.1:11434/v1",
    ),
    LOCAL_INFERENCE(
        displayName = "On-Device Runtime",
        shortLabel = "On-Device",
        description = "Private offline model execution on device hardware via MediaPipe Tasks GenAI (.task).",
        defaultEndpointExample = "local://on-device",
    ),
}

enum class AuthScheme(
    val displayName: String,
    val description: String,
) {
    BEARER_KEYSTORE(
        displayName = "Bearer Token (Keystore)",
        description = "Authorization: Bearer header backed by Android Keystore.",
    ),
    CUSTOM_HEADER_KEYSTORE(
        displayName = "API Key Header (Keystore)",
        description = "Custom HTTP header (e.g. x-api-key) backed by Android Keystore.",
    ),
    OAUTH_PKCE_KEYSTORE(
        displayName = "OAuth Device Flow (Keystore)",
        description = "RFC 8628 Pollinations Device Flow bearer credential sealed in Android Keystore.",
    ),
    NONE_LOCAL(
        displayName = "No Credential",
        description = "For unauthenticated local loopback or isolated servers.",
    );

    fun toProviderAuthType(): ProviderAuthType = when (this) {
        BEARER_KEYSTORE -> ProviderAuthType.API_KEY_BEARER
        CUSTOM_HEADER_KEYSTORE -> ProviderAuthType.API_KEY_CUSTOM_HEADER
        OAUTH_PKCE_KEYSTORE -> ProviderAuthType.OAUTH_PKCE
        NONE_LOCAL -> ProviderAuthType.NONE_LOCAL
    }
}

enum class CredentialStorageState(val label: String) {
    NOT_REQUIRED("No credential required"),
    KEYSTORE_SEALED("Keystore · Encrypted"),
    KEYSTORE_PENDING("Credential not set"),
    KEYSTORE_INVALIDATED("Keystore key unavailable · Re-enter"),
}

enum class ConnectionStatus(val label: String) {
    DRAFT_UNVERIFIED("Draft · Unverified"),
    VERIFIED("Verified"),
    PROBE_FAILED("Probe Failed"),
    GATEWAY_PENDING("Gateway Pending"),
    INVALID_CONFIGURATION("Invalid Config"),
}

enum class EndpointClassification(
    val isCleartextHttp: Boolean,
    val isLoopback: Boolean,
    val isPrivateOrLocal: Boolean,
) {
    HTTPS_REMOTE(isCleartextHttp = false, isLoopback = false, isPrivateOrLocal = false),
    HTTPS_LOOPBACK(isCleartextHttp = false, isLoopback = true, isPrivateOrLocal = true),
    HTTPS_LOCAL_OR_LAN(isCleartextHttp = false, isLoopback = false, isPrivateOrLocal = true),
    HTTP_LOOPBACK(isCleartextHttp = true, isLoopback = true, isPrivateOrLocal = true),
    HTTP_PRIVATE_LAN(isCleartextHttp = true, isLoopback = false, isPrivateOrLocal = true),
    LOCAL_ON_DEVICE(isCleartextHttp = false, isLoopback = true, isPrivateOrLocal = true),
}

data class LastProbeInfo(
    val probedAtEpochMs: Long,
    val succeeded: Boolean,
    val latencyMs: Long?,
    val discoveredModelCount: Int?,
    val summary: String,
)

data class GatewayCapabilities(
    val supportsStreaming: Boolean,
    val supportsCancellation: Boolean,
    val supportsModelDiscovery: Boolean,
    val supportsToolCalling: Boolean,
    val supportsLocalExecution: Boolean,
)

data class ProviderDescriptor(
    val kind: ProviderKind,
    val protocolSummary: String,
    val requiresTlsForRemote: Boolean,
    val plannedCapabilities: GatewayCapabilities,
    val isOperationalInCurrentVersion: Boolean = false,
)

data class ProviderConnectionProfile(
    val id: String,
    val displayName: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val authScheme: AuthScheme,
    val customHeaderName: String? = null,
    val credentialAlias: String? = null,
    val credentialState: CredentialStorageState,
    val status: ConnectionStatus,
    val notes: String,
    val createdAtEpochMs: Long,
    val lastProbeInfo: LastProbeInfo? = null,
    val discoveredModels: List<ModelDescriptor> = emptyList(),
    val presetId: String? = null,
    val billingMode: BillingMode = BillingMode.UNKNOWN,
    val billingTier: BillingTier = BillingTier.UNKNOWN,
    val billingConfidence: BillingConfidence = BillingConfidence.UNKNOWN,
    val availabilityState: AvailabilityState = AvailabilityState.UNKNOWN,
    val oauthMetadata: OAuthConnectionMetadata? = null,
) {
    val authType: ProviderAuthType
        get() = authScheme.toProviderAuthType()

    val isVerified: Boolean
        get() = status == ConnectionStatus.VERIFIED

    val usesCleartextHttp: Boolean
        get() = baseUrl.startsWith("http://", ignoreCase = true)

    fun isAuthExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE && (oauthMetadata?.isExpired(nowEpochMs) == true)

    fun effectiveAvailability(nowEpochMs: Long = System.currentTimeMillis()): AvailabilityState = when {
        isAuthExpired(nowEpochMs) -> AvailabilityState.EXPIRED_AUTH
        availabilityState != AvailabilityState.UNKNOWN -> availabilityState
        status == ConnectionStatus.VERIFIED -> AvailabilityState.AVAILABLE
        status == ConnectionStatus.DRAFT_UNVERIFIED || status == ConnectionStatus.INVALID_CONFIGURATION ->
            AvailabilityState.UNCONFIGURED
        else -> AvailabilityState.UNKNOWN
    }
}

data class ProviderConnectionDraft(
    val id: String? = null,
    val displayName: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val authScheme: AuthScheme,
    val customHeaderName: String = "",
    val notes: String = "",
    val presetId: String? = null,
    val billingMode: BillingMode = BillingMode.UNKNOWN,
    val billingTier: BillingTier = BillingTier.UNKNOWN,
    val billingConfidence: BillingConfidence = BillingConfidence.UNKNOWN,
    val oauthMetadata: OAuthConnectionMetadata? = null,
)

sealed interface GatewayFailure {
    val userMessage: String
    val isRetryable: Boolean

    data class Authentication(
        val httpStatus: Int,
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = false
    }

    data class Http(
        val httpStatus: Int,
        val providerCode: String? = null,
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = httpStatus >= 500
    }

    data class RateLimited(
        val retryAfterSeconds: Int? = null,
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = true
    }

    data class Network(
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = true
    }

    data class Timeout(
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = true
    }

    data class MalformedResponse(
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = false
    }

    data class ResponseTooLarge(
        val maxBytes: Long? = null,
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = false
    }

    data class SecurityBlocked(
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = false
    }

    data class CredentialUnavailable(
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = false
    }

    data class UnsupportedProvider(
        override val userMessage: String,
    ) : GatewayFailure {
        override val isRetryable: Boolean = false
    }
}

sealed interface GatewayProbeResult {
    data class Verified(
        val summary: String,
        val detail: String,
        val latencyMs: Long,
        val models: List<ModelDescriptor>,
    ) : GatewayProbeResult

    data class Failed(
        val failure: GatewayFailure,
        val latencyMs: Long? = null,
    ) : GatewayProbeResult

    data class ValidationFailed(val reasons: List<String>) : GatewayProbeResult

    data class GatewayUnavailable(val summary: String, val detail: String) : GatewayProbeResult
}
