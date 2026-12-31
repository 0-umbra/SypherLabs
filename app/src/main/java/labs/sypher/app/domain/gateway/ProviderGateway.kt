package labs.sypher.app.domain.gateway

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind

/**
 * Contract for AI inference transport adapters (OpenAI-compatible REST/SSE,
 * custom proxies, cloud providers, self-hosted servers, and planned local runtimes).
 *
 * Implementations MUST:
 * - Never log or persist plaintext credentials or sensitive request headers/bodies.
 * - Validate endpoint targets and prevent redirect credential leakage or SSRF.
 * - Propagate coroutine cancellation immediately to underlying network calls.
 * - Emit honest [GatewayProbeResult], [ModelCatalogState], and [GatewayStreamEvent] results
 *   without fabricating availability or responses.
 */
interface ProviderGateway {
    val descriptor: ProviderDescriptor

    /**
     * Verifies live endpoint connectivity, authentication, and model availability.
     */
    suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult

    /**
     * Fetches the live model catalogue from the configured provider endpoint.
     */
    suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState

    /**
     * Streams a multi-turn chat completion using coroutine [Flow].
     * Cancelling the collecting coroutine cancels the active HTTP/SSE request immediately.
     */
    fun streamCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): Flow<GatewayStreamEvent>

    /**
     * Explicit non-streaming fallback for gateways or endpoints that do not support SSE.
     */
    suspend fun sendCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): GatewayChatResponse
}

interface ProviderGatewayRegistry {
    fun listDescriptors(): List<ProviderDescriptor>

    fun gatewayFor(kind: ProviderKind): ProviderGateway
}
