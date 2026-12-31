package labs.sypher.app.data.gateway

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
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

class Phase2ProviderGatewayRegistry(
    credentialVault: CredentialVault,
    clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
) : ProviderGatewayRegistry {

    private val gateways: Map<ProviderKind, ProviderGateway> = ProviderKind.entries.associateWith { kind ->
        val descriptor = descriptorFor(kind)
        if (kind == ProviderKind.LOCAL_INFERENCE) {
            LocalInferencePlannedGateway(descriptor)
        } else {
            OpenAiCompatibleGateway(
                descriptor = descriptor,
                credentialVault = credentialVault,
                clientFactory = clientFactory,
                responseLimits = responseLimits,
            )
        }
    }

    override fun listDescriptors(): List<ProviderDescriptor> =
        ProviderKind.entries.map { descriptorFor(it) }

    override fun gatewayFor(kind: ProviderKind): ProviderGateway =
        gateways.getValue(kind)

    private fun descriptorFor(kind: ProviderKind): ProviderDescriptor = when (kind) {
        ProviderKind.OPENAI_COMPATIBLE -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "OpenAI-compatible REST + SSE (/v1/models, /v1/chat/completions)",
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
        ProviderKind.CUSTOM_BASE_URL -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "Configurable OpenAI-compatible base URL with custom auth headers",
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
        ProviderKind.CLOUD_API -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "HTTPS OpenAI-compatible cloud providers with Keystore sealing",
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
        ProviderKind.SELF_HOSTED -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "Self-hosted OpenAI-compatible servers (HTTPS or loopback HTTP)",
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
        ProviderKind.LOCAL_INFERENCE -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "Optional on-device inference runtime isolation boundary (Phase 4)",
            requiresTlsForRemote = false,
            plannedCapabilities = GatewayCapabilities(
                supportsStreaming = true,
                supportsCancellation = true,
                supportsModelDiscovery = false,
                supportsToolCalling = false,
                supportsLocalExecution = true,
            ),
            isOperationalInCurrentVersion = false,
        )
    }

    private class LocalInferencePlannedGateway(
        override val descriptor: ProviderDescriptor,
    ) : ProviderGateway {

        override suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult =
            GatewayProbeResult.GatewayUnavailable(
                summary = "On-device runtime not active yet",
                detail = "Optional on-device local:// inference arrives in Phase 4. Configure an OpenAI-compatible remote or loopback server in Phase 2.",
            )

        override suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState =
            ModelCatalogState.Unconfigured(
                reason = "On-device model runtime is scheduled for Phase 4.",
                plannedSources = defaultPlannedSources(),
            )

        override fun streamCompletion(
            profile: ProviderConnectionProfile,
            request: GatewayChatRequest,
        ): Flow<GatewayStreamEvent> = flowOf(
            GatewayStreamEvent.Failed(
                GatewayFailure.UnsupportedProvider(
                    "On-device local:// execution is scheduled for Phase 4.",
                ),
            ),
        )

        override suspend fun sendCompletion(
            profile: ProviderConnectionProfile,
            request: GatewayChatRequest,
        ): GatewayChatResponse = GatewayChatResponse.Unavailable(
            reason = "On-device local:// execution is scheduled for Phase 4.",
        )
    }

    companion object {
        fun defaultPlannedSources(): List<PlannedCatalogSource> = listOf(
            PlannedCatalogSource(
                id = "source-openai-compat",
                title = "OpenAI-Compatible /v1/models",
                mechanism = "Live endpoint introspection across verified cloud, custom, and loopback servers.",
                category = DiscoveryCategory.SELF_HOSTED,
                readinessLabel = "Active · Verify Connection",
            ),
            PlannedCatalogSource(
                id = "source-on-device",
                title = "Imported & On-Device Runtimes",
                mechanism = "Optional local model manifests verified on-device.",
                category = DiscoveryCategory.ON_DEVICE,
                readinessLabel = "Phase 4",
            ),
            PlannedCatalogSource(
                id = "source-capabilities",
                title = "Extended Tool & Modality Metadata",
                mechanism = "Structured multi-provider capability indexing beyond OpenAI-compatible adapters.",
                category = DiscoveryCategory.MULTIMODAL,
                readinessLabel = "Phase 3",
            ),
        )
    }
}
