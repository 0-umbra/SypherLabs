package labs.sypher.app.domain.model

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
        description = "Optional local model execution on device hardware (Phase 4).",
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
    NONE_LOCAL(
        displayName = "No Credential",
        description = "For unauthenticated local loopback or isolated servers.",
    ),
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
) {
    val isVerified: Boolean
        get() = status == ConnectionStatus.VERIFIED

    val usesCleartextHttp: Boolean
        get() = baseUrl.startsWith("http://", ignoreCase = true)
}

data class ProviderConnectionDraft(
    val id: String? = null,
    val displayName: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val authScheme: AuthScheme,
    val customHeaderName: String = "",
    val notes: String = "",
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
