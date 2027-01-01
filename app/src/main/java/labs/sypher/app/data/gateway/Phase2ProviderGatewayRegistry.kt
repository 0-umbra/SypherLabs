package labs.sypher.app.data.gateway

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayCapabilities
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.PlannedCatalogSource
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.LocalModelRepository

/**
 * Multi-provider gateway registry supporting OpenAI-compatible endpoints, native Anthropic Claude
 * Messages API, native Google Gemini GenerateContent API, and on-device `local://` MediaPipe
 * Tasks GenAI inference.
 */
class Phase2ProviderGatewayRegistry(
    credentialVault: CredentialVault,
    clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    anthropicCatalogPageSize: Int? = DEFAULT_CATALOG_PAGE_SIZE,
    geminiCatalogPageSize: Int? = DEFAULT_CATALOG_PAGE_SIZE,
    clock: () -> Long = { System.currentTimeMillis() },
    localModelRepository: LocalModelRepository? = null,
    localInferenceEngine: LocalInferenceEngine? = null,
) : ProviderGatewayRegistry {

    private val openAiCompatibleDescriptor = ProviderDescriptor(
        kind = ProviderKind.OPENAI_COMPATIBLE,
        protocolSummary = "Live HTTPS REST + SSE adapter (/models and /chat/completions) with Keystore authentication.",
        requiresTlsForRemote = true,
        plannedCapabilities = GatewayCapabilities(
            supportsStreaming = true,
            supportsCancellation = true,
            supportsModelDiscovery = true,
            supportsToolCalling = false,
            supportsLocalExecution = false,
        ),
        isOperationalInCurrentVersion = true,
    )

    private val anthropicDescriptor = ProviderDescriptor(
        kind = ProviderKind.ANTHROPIC_CLAUDE,
        protocolSummary = "Native Anthropic Messages API (/v1/models and /v1/messages) with SSE streaming and usage metadata.",
        requiresTlsForRemote = true,
        plannedCapabilities = GatewayCapabilities(
            supportsStreaming = true,
            supportsCancellation = true,
            supportsModelDiscovery = true,
            supportsToolCalling = false,
            supportsLocalExecution = false,
        ),
        isOperationalInCurrentVersion = true,
    )

    private val geminiDescriptor = ProviderDescriptor(
        kind = ProviderKind.GOOGLE_GEMINI,
        protocolSummary = "Native Google Gemini API (/v1beta/models and :streamGenerateContent) with SSE streaming and usage metadata.",
        requiresTlsForRemote = true,
        plannedCapabilities = GatewayCapabilities(
            supportsStreaming = true,
            supportsCancellation = true,
            supportsModelDiscovery = true,
            supportsToolCalling = false,
            supportsLocalExecution = false,
        ),
        isOperationalInCurrentVersion = true,
    )

    private val customBaseUrlDescriptor = ProviderDescriptor(
        kind = ProviderKind.CUSTOM_BASE_URL,
        protocolSummary = "OpenAI-compatible REST + SSE for custom routers and reverse proxies with custom header auth.",
        requiresTlsForRemote = true,
        plannedCapabilities = openAiCompatibleDescriptor.plannedCapabilities,
        isOperationalInCurrentVersion = true,
    )

    private val cloudApiDescriptor = ProviderDescriptor(
        kind = ProviderKind.CLOUD_API,
        protocolSummary = "Strict HTTPS OpenAI-compatible cloud inference endpoints with Keystore credential sealing.",
        requiresTlsForRemote = true,
        plannedCapabilities = openAiCompatibleDescriptor.plannedCapabilities,
        isOperationalInCurrentVersion = true,
    )

    private val selfHostedDescriptor = ProviderDescriptor(
        kind = ProviderKind.SELF_HOSTED,
        protocolSummary = "Self-hosted OpenAI-compatible endpoints (Ollama, vLLM, LM Studio) over HTTPS or loopback HTTP.",
        requiresTlsForRemote = true,
        plannedCapabilities = openAiCompatibleDescriptor.plannedCapabilities,
        isOperationalInCurrentVersion = true,
    )

    private val localDescriptor = ProviderDescriptor(
        kind = ProviderKind.LOCAL_INFERENCE,
        protocolSummary = "On-device offline .task model execution via MediaPipe Tasks GenAI (CPU/GPU).",
        requiresTlsForRemote = false,
        plannedCapabilities = GatewayCapabilities(
            supportsStreaming = true,
            supportsCancellation = true,
            supportsModelDiscovery = true,
            supportsToolCalling = false,
            supportsLocalExecution = true,
        ),
        isOperationalInCurrentVersion = true,
    )

    private val openAiGateway = OpenAiCompatibleGateway(
        descriptor = openAiCompatibleDescriptor,
        credentialVault = credentialVault,
        clientFactory = clientFactory,
        responseLimits = responseLimits,
        clock = clock,
    )

    private val anthropicGateway = AnthropicClaudeGateway(
        descriptor = anthropicDescriptor,
        credentialVault = credentialVault,
        clientFactory = clientFactory,
        responseLimits = responseLimits,
        catalogPageSize = anthropicCatalogPageSize,
        clock = clock,
    )

    private val geminiGateway = GoogleGeminiGateway(
        descriptor = geminiDescriptor,
        credentialVault = credentialVault,
        clientFactory = clientFactory,
        responseLimits = responseLimits,
        catalogPageSize = geminiCatalogPageSize,
        clock = clock,
    )

    private val localGateway: ProviderGateway = if (localModelRepository != null && localInferenceEngine != null) {
        LocalInferenceGateway(
            descriptor = localDescriptor,
            localModelRepository = localModelRepository,
            localInferenceEngine = localInferenceEngine,
            clock = clock,
        )
    } else {
        object : ProviderGateway {
            override val descriptor: ProviderDescriptor = localDescriptor

            override suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult =
                GatewayProbeResult.GatewayUnavailable(
                    summary = "Local inference runtime not attached",
                    detail = "No local model repository or inference engine was provided to the gateway registry.",
                )

            override suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState =
                ModelCatalogState.Unconfigured(
                    reason = "No local model repository or inference engine attached.",
                    plannedSources = defaultPlannedSources(),
                )

            override fun streamCompletion(
                profile: ProviderConnectionProfile,
                request: GatewayChatRequest,
            ): Flow<GatewayStreamEvent> {
                FreeBillingPolicy.assertDispatchEligible(profile, request.modelId, clock())?.let { failure ->
                    return flowOf(GatewayStreamEvent.Failed(failure))
                }
                return flowOf(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.UnsupportedProvider(
                            "On-device local inference runtime is not attached in this environment.",
                        ),
                    ),
                )
            }

            override suspend fun sendCompletion(
                profile: ProviderConnectionProfile,
                request: GatewayChatRequest,
            ): GatewayChatResponse {
                FreeBillingPolicy.assertDispatchEligible(profile, request.modelId, clock())?.let { failure ->
                    return GatewayChatResponse.Failed(failure)
                }
                return GatewayChatResponse.Unavailable(
                    "On-device local inference runtime is not attached.",
                )
            }
        }
    }

    private val gatewaysByKind: Map<ProviderKind, ProviderGateway> = mapOf(
        ProviderKind.OPENAI_COMPATIBLE to openAiGateway,
        ProviderKind.ANTHROPIC_CLAUDE to anthropicGateway,
        ProviderKind.GOOGLE_GEMINI to geminiGateway,
        ProviderKind.CUSTOM_BASE_URL to OpenAiCompatibleGateway(
            descriptor = customBaseUrlDescriptor,
            credentialVault = credentialVault,
            clientFactory = clientFactory,
            responseLimits = responseLimits,
            clock = clock,
        ),
        ProviderKind.CLOUD_API to OpenAiCompatibleGateway(
            descriptor = cloudApiDescriptor,
            credentialVault = credentialVault,
            clientFactory = clientFactory,
            responseLimits = responseLimits,
            clock = clock,
        ),
        ProviderKind.SELF_HOSTED to OpenAiCompatibleGateway(
            descriptor = selfHostedDescriptor,
            credentialVault = credentialVault,
            clientFactory = clientFactory,
            responseLimits = responseLimits,
            clock = clock,
        ),
        ProviderKind.LOCAL_INFERENCE to localGateway,
    )

    override fun listDescriptors(): List<ProviderDescriptor> = listOf(
        anthropicDescriptor,
        geminiDescriptor,
        openAiCompatibleDescriptor,
        customBaseUrlDescriptor,
        cloudApiDescriptor,
        selfHostedDescriptor,
        localDescriptor,
    )

    fun descriptorFor(kind: ProviderKind): ProviderDescriptor =
        gatewaysByKind.getValue(kind).descriptor

    override fun gatewayFor(kind: ProviderKind): ProviderGateway =
        gatewaysByKind.getValue(kind)

    companion object {
        const val DEFAULT_CATALOG_PAGE_SIZE = 100

        fun defaultPlannedSources(): List<PlannedCatalogSource> = listOf(
            PlannedCatalogSource(
                id = "src-sypher-cloud",
                title = "Sypher Cloud Managed Gateway",
                mechanism = "Queries GET /v1/models on the managed Sypher Cloud gateway with Guest or Signed-In session auth.",
                category = DiscoveryCategory.SYPHER_CLOUD,
                readinessLabel = "Active · v0.5.0",
            ),
            PlannedCatalogSource(
                id = "src-anthropic",
                title = "Anthropic Claude Messages API",
                mechanism = "Queries GET /v1/models with Keystore-sealed x-api-key and anthropic-version headers.",
                category = DiscoveryCategory.CLOUD,
                readinessLabel = "Active · BYOK",
            ),
            PlannedCatalogSource(
                id = "src-gemini",
                title = "Google Gemini GenerateContent API",
                mechanism = "Queries GET /v1beta/models with Keystore-sealed x-goog-api-key headers and indexes generateContent models.",
                category = DiscoveryCategory.CLOUD,
                readinessLabel = "Active · BYOK",
            ),
            PlannedCatalogSource(
                id = "src-openai-compat",
                title = "OpenAI-Compatible Endpoints",
                mechanism = "Queries GET /v1/models on verified OpenAI-compatible gateways and self-hosted endpoints.",
                category = DiscoveryCategory.CLOUD,
                readinessLabel = "Active · BYOK",
            ),
            PlannedCatalogSource(
                id = "src-local",
                title = "On-Device Inference Runtime",
                mechanism = "Offline .task execution via MediaPipe Tasks GenAI (download catalog or import .task).",
                category = DiscoveryCategory.ON_DEVICE,
                readinessLabel = "Active · Offline",
            ),
        )
    }
}
