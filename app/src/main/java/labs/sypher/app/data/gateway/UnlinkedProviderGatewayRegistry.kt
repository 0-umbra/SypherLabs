package labs.sypher.app.data.gateway

import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayCapabilities
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.PlannedCatalogSource
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind

class UnlinkedProviderGatewayRegistry : ProviderGatewayRegistry {

    private val gateways: Map<ProviderKind, ProviderGateway> = ProviderKind.entries.associateWith { kind ->
        FoundationProviderGateway(descriptorFor(kind))
    }

    override fun listDescriptors(): List<ProviderDescriptor> =
        ProviderKind.entries.map { descriptorFor(it) }

    override fun gatewayFor(kind: ProviderKind): ProviderGateway =
        gateways.getValue(kind)

    private fun descriptorFor(kind: ProviderKind): ProviderDescriptor = when (kind) {
        ProviderKind.OPENAI_COMPATIBLE -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "HTTP/HTTPS REST + SSE (/v1/models, /v1/chat/completions)",
            requiresTlsForRemote = true,
            plannedCapabilities = GatewayCapabilities(
                supportsStreaming = true,
                supportsCancellation = true,
                supportsModelDiscovery = true,
                supportsToolCalling = true,
                supportsLocalExecution = false,
            ),
            isOperationalInCurrentVersion = false,
        )
        ProviderKind.CUSTOM_BASE_URL -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "Configurable base URL routing with custom header contracts",
            requiresTlsForRemote = true,
            plannedCapabilities = GatewayCapabilities(
                supportsStreaming = true,
                supportsCancellation = true,
                supportsModelDiscovery = true,
                supportsToolCalling = true,
                supportsLocalExecution = false,
            ),
            isOperationalInCurrentVersion = false,
        )
        ProviderKind.CLOUD_API -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "HTTPS managed cloud inference adapters with Keystore credentials",
            requiresTlsForRemote = true,
            plannedCapabilities = GatewayCapabilities(
                supportsStreaming = true,
                supportsCancellation = true,
                supportsModelDiscovery = true,
                supportsToolCalling = true,
                supportsLocalExecution = false,
            ),
            isOperationalInCurrentVersion = false,
        )
        ProviderKind.SELF_HOSTED -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "Private LAN / homelab endpoint transport with optional local HTTP",
            requiresTlsForRemote = true,
            plannedCapabilities = GatewayCapabilities(
                supportsStreaming = true,
                supportsCancellation = true,
                supportsModelDiscovery = true,
                supportsToolCalling = false,
                supportsLocalExecution = false,
            ),
            isOperationalInCurrentVersion = false,
        )
        ProviderKind.LOCAL_INFERENCE -> ProviderDescriptor(
            kind = kind,
            protocolSummary = "Optional on-device inference runtime isolation boundary",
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

    private class FoundationProviderGateway(
        override val descriptor: ProviderDescriptor,
    ) : ProviderGateway {

        override suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult {
            val validation = EndpointValidator.validate(
                ProviderConnectionDraft(
                    id = profile.id,
                    displayName = profile.displayName,
                    kind = profile.kind,
                    baseUrl = profile.baseUrl,
                    authScheme = profile.authScheme,
                    notes = profile.notes,
                ),
            )
            return when (validation) {
                is EndpointValidationResult.Invalid -> GatewayProbeResult.ValidationFailed(
                    reasons = validation.errors,
                )
                is EndpointValidationResult.Valid -> GatewayProbeResult.GatewayUnavailable(
                    summary = "Configuration syntax verified · Live gateway inactive",
                    detail = "${profile.kind.displayName} is validated as a foundation draft (${validation.normalizedBaseUrl}). " +
                        "Live network connection testing, streaming transport, and Keystore authentication arrive in Phase 2.",
                )
            }
        }

        override suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState =
            ModelCatalogState.Unconfigured(
                reason = "Model catalogue introspection is not active in v0.1.0.",
                plannedSources = defaultPlannedSources(),
            )

        override suspend fun sendCompletion(
            profile: ProviderConnectionProfile,
            request: GatewayChatRequest,
        ): GatewayChatResponse = GatewayChatResponse.Unavailable(
            reason = "Live provider inference is unavailable in v0.1.0.",
        )
    }

    companion object {
        fun defaultPlannedSources(): List<PlannedCatalogSource> = listOf(
            PlannedCatalogSource(
                id = "source-cloud",
                title = "Cloud Provider Directories",
                mechanism = "Authenticated HTTPS capability sync via Keystore-backed credentials.",
                category = DiscoveryCategory.CLOUD,
                readinessLabel = "Phase 2",
            ),
            PlannedCatalogSource(
                id = "source-openai-compat",
                title = "OpenAI-Compatible /v1/models",
                mechanism = "Live endpoint introspection for custom base URLs and gateways.",
                category = DiscoveryCategory.SELF_HOSTED,
                readinessLabel = "Phase 2",
            ),
            PlannedCatalogSource(
                id = "source-on-device",
                title = "Imported & On-Device Runtimes",
                mechanism = "Optional local model manifests verified on-device.",
                category = DiscoveryCategory.ON_DEVICE,
                readinessLabel = "Planned",
            ),
            PlannedCatalogSource(
                id = "source-capabilities",
                title = "Modality & Tool Inspection",
                mechanism = "Structured context window, vision, and tool-calling metadata.",
                category = DiscoveryCategory.MULTIMODAL,
                readinessLabel = "Planned",
            ),
        )
    }
}
