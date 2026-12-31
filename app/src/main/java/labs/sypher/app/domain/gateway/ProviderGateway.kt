package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind

/**
 * Contract for AI inference transport adapters (OpenAI-compatible REST/SSE,
 * custom proxies, cloud providers, self-hosted servers, and local runtimes).
 *
 * Phase 1 (v0.1.0) defines these boundaries without simulating live responses.
 */
interface ProviderGateway {
    val descriptor: ProviderDescriptor

    suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult

    suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState

    suspend fun sendCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): GatewayChatResponse
}

interface ProviderGatewayRegistry {
    fun listDescriptors(): List<ProviderDescriptor>

    fun gatewayFor(kind: ProviderKind): ProviderGateway
}
