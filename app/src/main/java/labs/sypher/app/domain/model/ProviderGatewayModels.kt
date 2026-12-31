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
    CUSTOM_BASE_URL(
        displayName = "Custom Base URL",
        shortLabel = "Custom URL",
        description = "Bring-your-own gateway, reverse proxy, or private inference router.",
        defaultEndpointExample = "https://gateway.internal.example/v1",
    ),
    CLOUD_API(
        displayName = "Cloud Provider API",
        shortLabel = "Cloud API",
        description = "Managed cloud inference endpoints over HTTPS with Keystore auth.",
        defaultEndpointExample = "https://inference.example.com/v1",
    ),
    SELF_HOSTED(
        displayName = "Self-Hosted Endpoint",
        shortLabel = "Self-Hosted",
        description = "Private LAN, workstation, or homelab inference servers.",
        defaultEndpointExample = "http://192.168.1.20:8080/v1",
    ),
    LOCAL_INFERENCE(
        displayName = "On-Device Runtime",
        shortLabel = "On-Device",
        description = "Optional local model execution on device hardware (planned).",
        defaultEndpointExample = "local://on-device",
    ),
}

enum class AuthScheme(
    val displayName: String,
    val description: String,
) {
    BEARER_KEYSTORE(
        displayName = "Bearer Token (Keystore)",
        description = "Authorization header backed by Android Keystore (Phase 2).",
    ),
    CUSTOM_HEADER_KEYSTORE(
        displayName = "API Key Header (Keystore)",
        description = "Provider-specific auth header backed by Android Keystore (Phase 2).",
    ),
    NONE_LOCAL(
        displayName = "No Credential",
        description = "For isolated local LAN or on-device runtimes.",
    ),
}

enum class CredentialStorageState(val label: String) {
    NOT_REQUIRED("No credential required"),
    KEYSTORE_PENDING("Keystore pending · Not stored"),
}

enum class ConnectionStatus(val label: String) {
    DRAFT_UNVERIFIED("Draft · Unverified"),
    GATEWAY_PENDING("Gateway Pending"),
    INVALID_CONFIGURATION("Invalid Config"),
}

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
    val credentialState: CredentialStorageState,
    val status: ConnectionStatus,
    val notes: String,
    val createdAtEpochMs: Long,
)

data class ProviderConnectionDraft(
    val id: String? = null,
    val displayName: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val authScheme: AuthScheme,
    val notes: String = "",
)

sealed interface GatewayProbeResult {
    data class ValidationFailed(val reasons: List<String>) : GatewayProbeResult
    data class GatewayUnavailable(val summary: String, val detail: String) : GatewayProbeResult
}
