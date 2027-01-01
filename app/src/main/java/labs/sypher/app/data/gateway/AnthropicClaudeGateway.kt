package labs.sypher.app.data.gateway

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.data.network.AnthropicErrorParser
import labs.sypher.app.data.network.AnthropicMessageRequestDto
import labs.sypher.app.data.network.AnthropicMessageResponse
import labs.sypher.app.data.network.AnthropicModelsResponse
import labs.sypher.app.data.network.AnthropicSseParser
import labs.sypher.app.data.network.AnthropicWireMessageDto
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.HardenedProviderTransport
import labs.sypher.app.data.network.HardenedProviderTransport.ApprovedQueryParam
import labs.sypher.app.data.network.HardenedProviderTransport.PageParseResult
import labs.sypher.app.data.network.HardenedProviderTransport.PaginatedOutcome
import labs.sypher.app.data.network.HardenedProviderTransport.PaginationNext
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.network.ProviderWireJson
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor

/**
 * Native Anthropic Claude Messages API gateway (`/v1/models` with cursor pagination
 * and `/v1/messages`). Authenticates via Keystore-sealed credentials (`x-api-key` or
 * Bearer) plus required `anthropic-version` header, reusing [HardenedProviderTransport]
 * and bounded SSE framing.
 */
class AnthropicClaudeGateway(
    override val descriptor: ProviderDescriptor,
    credentialVault: CredentialVault,
    clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    private val responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val catalogPageSize: Int? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderGateway {

    init {
        require(catalogPageSize == null || catalogPageSize in 1..HardenedProviderTransport.MAX_APPROVED_PAGE_SIZE) {
            "catalogPageSize must be between 1 and ${HardenedProviderTransport.MAX_APPROVED_PAGE_SIZE}."
        }
    }

    private val transport = HardenedProviderTransport(
        credentialVault = credentialVault,
        clientFactory = clientFactory,
        responseLimits = responseLimits,
        ioDispatcher = ioDispatcher,
        clock = clock,
    )

    override suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult {
        val startedMs = clock()
        return when (val outcome = fetchModelsInternal(profile)) {
            is ModelsOutcome.ValidationError -> GatewayProbeResult.ValidationFailed(outcome.errors)
            is ModelsOutcome.Failed -> GatewayProbeResult.Failed(
                failure = outcome.failure,
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
            is ModelsOutcome.Success -> {
                val latency = (clock() - startedMs).coerceAtLeast(0L)
                val count = outcome.models.size
                val summary = if (count == 0) {
                    "Verified (${latency} ms) · 0 Claude models listed"
                } else {
                    "Verified (${latency} ms) · $count Claude model${if (count == 1) "" else "s"} discovered"
                }
                val detail = buildString {
                    append("Authenticated Anthropic GET /models succeeded in ")
                    append(latency)
                    append(" ms")
                    if (outcome.pagesFetched > 1) {
                        append(" across ")
                        append(outcome.pagesFetched)
                        append(" pages")
                    }
                    append('.')
                    if (outcome.warnings.isNotEmpty()) {
                        append(' ')
                        append(outcome.warnings.joinToString(" "))
                    }
                }
                GatewayProbeResult.Verified(
                    summary = summary,
                    detail = detail,
                    latencyMs = latency,
                    models = outcome.models,
                )
            }
        }
    }

    override suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState {
        return when (val outcome = fetchModelsInternal(profile)) {
            is ModelsOutcome.ValidationError -> ModelCatalogState.Error(
                outcome.errors.joinToString(" "),
            )
            is ModelsOutcome.Failed -> ModelCatalogState.Error(outcome.failure.userMessage)
            is ModelsOutcome.Success -> {
                if (outcome.models.isEmpty()) {
                    ModelCatalogState.Empty(
                        "Anthropic endpoint \"${profile.displayName}\" is verified but returned 0 models.",
                    )
                } else {
                    ModelCatalogState.Ready(outcome.models)
                }
            }
        }
    }

    override fun streamCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): Flow<GatewayStreamEvent> {
        FreeBillingPolicy.assertDispatchEligible(profile, request.modelId, clock())?.let { failure ->
            return flowOf(GatewayStreamEvent.Failed(failure))
        }
        val payloadJson = serializeMessagesRequest(request.copy(stream = true))
        return transport.streamPost(
            profile = profile,
            modelId = request.modelId,
            urlBuilder = { prepared ->
                Result.success(
                    HardenedProviderTransport.PreparedStreamTarget(
                        url = ProviderHttpClientFactory.buildEndpointUrl(
                            normalizedBaseUrl = prepared.normalizedBaseUrl,
                            resourcePath = "/messages",
                            defaultVersionPrefix = "/v1",
                        ),
                    ),
                )
            },
            payloadJson = payloadJson,
            extraHeaders = ANTHROPIC_HEADERS,
            mapHttpError = ::mapHttpFailure,
            parseJsonFallback = ::parseNonStreamingMessage,
            parseSseStream = { source, emit ->
                AnthropicSseParser.parse(source, responseLimits, emit)
            },
        )
    }

    override suspend fun sendCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): GatewayChatResponse {
        FreeBillingPolicy.assertDispatchEligible(profile, request.modelId, clock())?.let { failure ->
            return GatewayChatResponse.Failed(failure)
        }
        val prepared = when (val prep = transport.prepareEndpoint(profile)) {
            is HardenedProviderTransport.EndpointPrep.Invalid -> return GatewayChatResponse.Failed(
                GatewayFailure.SecurityBlocked(prep.errors.joinToString(" ")),
            )
            is HardenedProviderTransport.EndpointPrep.Blocked -> return GatewayChatResponse.Failed(prep.failure)
            is HardenedProviderTransport.EndpointPrep.Ready -> prep
        }

        val url = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/messages",
            defaultVersionPrefix = "/v1",
        )
        val payloadJson = serializeMessagesRequest(request.copy(stream = false))
        return when (
            val outcome = transport.postJson(
                profile = profile,
                prepared = prepared,
                url = url,
                payloadJson = payloadJson,
                maxBytes = responseLimits.maxChatCompletionBytes,
                label = "Anthropic message",
                extraHeaders = ANTHROPIC_HEADERS,
                mapHttpError = ::mapHttpFailure,
            )
        ) {
            is HardenedProviderTransport.TransportJsonOutcome.Failed ->
                GatewayChatResponse.Failed(outcome.failure)
            is HardenedProviderTransport.TransportJsonOutcome.Success ->
                parseNonStreamingMessage(outcome.body)
        }
    }

    private suspend fun fetchModelsInternal(profile: ProviderConnectionProfile): ModelsOutcome {
        FreeBillingPolicy.assertProbeAllowed(profile, clock())?.let { failure ->
            return ModelsOutcome.Failed(failure)
        }
        val prepared = when (val prep = transport.prepareEndpoint(profile)) {
            is HardenedProviderTransport.EndpointPrep.Invalid -> return ModelsOutcome.ValidationError(prep.errors)
            is HardenedProviderTransport.EndpointPrep.Blocked -> return ModelsOutcome.Failed(prep.failure)
            is HardenedProviderTransport.EndpointPrep.Ready -> prep
        }

        val baseModelsUrl = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/models",
            defaultVersionPrefix = "/v1",
        )
        val initialParams = catalogPageSize?.let {
            listOf(ApprovedQueryParam.ANTHROPIC_LIMIT to it.toString())
        }.orEmpty()

        return when (
            val outcome = transport.getPaginatedJson(
                profile = profile,
                prepared = prepared,
                baseResourceUrl = baseModelsUrl,
                allowedQueryParams = ALLOWED_CATALOG_QUERY_PARAMS,
                initialQueryParams = initialParams,
                label = "Anthropic model catalogue",
                extraHeaders = ANTHROPIC_HEADERS,
                mapHttpError = ::mapHttpFailure,
                parsePage = ::parseModelsPage,
                nextCursor = ::resolveNextCursor,
                cursorToQueryParams = { afterId ->
                    buildList {
                        catalogPageSize?.let { add(ApprovedQueryParam.ANTHROPIC_LIMIT to it.toString()) }
                        add(ApprovedQueryParam.ANTHROPIC_AFTER_ID to afterId)
                    }
                },
                collectItems = { page, itemsById ->
                    collectModelsFromPage(profile, page, itemsById)
                },
            )
        ) {
            is PaginatedOutcome.Failed -> ModelsOutcome.Failed(outcome.failure)
            is PaginatedOutcome.Success -> ModelsOutcome.Success(
                models = outcome.items,
                pagesFetched = outcome.pagesFetched,
                warnings = outcome.warnings,
            )
        }
    }

    private fun parseModelsPage(bodyText: String): PageParseResult<AnthropicModelsResponse> {
        val parsed = runCatching {
            ProviderWireJson.decodeFromString(AnthropicModelsResponse.serializer(), bodyText)
        }.getOrElse {
            return PageParseResult.Failed(
                GatewayFailure.MalformedResponse(
                    "Anthropic /models response was not valid JSON.",
                ),
            )
        }
        if (parsed.data == null) {
            return PageParseResult.Failed(
                GatewayFailure.MalformedResponse(
                    "Anthropic /models response is missing the required \"data\" array.",
                ),
            )
        }
        return PageParseResult.Success(parsed)
    }

    private fun collectModelsFromPage(
        profile: ProviderConnectionProfile,
        page: AnthropicModelsResponse,
        itemsById: MutableMap<String, ModelDescriptor>,
    ) {
        val eval = FreeBillingPolicy.evaluateAnthropicModel(profile)
        if (!eval.eligible) return
        for (item in page.data.orEmpty()) {
            if (item == null) continue
            val id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!EndpointValidator.isSafeModelPathSegment(id)) continue
            itemsById.putIfAbsent(
                id,
                ModelDescriptor(
                    id = id,
                    displayName = item.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: id,
                    sourceConnectionId = profile.id,
                    sourceConnectionName = profile.displayName,
                    ownedBy = "Anthropic",
                    category = DiscoveryCategory.CLOUD,
                    contextWindowTokens = null,
                    supportsStreaming = true,
                    supportsTools = false,
                    sourceId = "anthropic",
                    upstreamModelId = id,
                    billingTier = eval.billingTier,
                    billingConfidence = eval.billingConfidence,
                    billingAssertionNote = eval.note,
                ),
            )
        }
    }

    private fun resolveNextCursor(page: AnthropicModelsResponse): PaginationNext {
        return when (page.hasMore) {
            true -> {
                val lastId = page.lastId
                when {
                    lastId == null || lastId.isEmpty() -> PaginationNext.Malformed(
                        "Anthropic /models response set has_more=true without a last_id cursor.",
                    )
                    !HardenedProviderTransport.isValidPaginationCursor(lastId) -> PaginationNext.Malformed(
                        "Anthropic /models response returned an invalid last_id pagination cursor.",
                    )
                    else -> PaginationNext.Cursor(lastId)
                }
            }
            false, null -> PaginationNext.Done
        }
    }

    private fun serializeMessagesRequest(request: GatewayChatRequest): String {
        val systemParts = mutableListOf<String>()
        request.systemDirective?.trim()?.takeIf { it.isNotEmpty() }?.let { systemParts += it }

        val collapsedMessages = mutableListOf<AnthropicWireMessageDto>()
        for (msg in request.messages) {
            val trimmedContent = msg.content.trim()
            if (trimmedContent.isEmpty()) continue
            if (msg.role == GatewayMessageRole.SYSTEM) {
                systemParts += trimmedContent
                continue
            }
            val roleWire = when (msg.role) {
                GatewayMessageRole.USER -> "user"
                GatewayMessageRole.ASSISTANT -> "assistant"
                GatewayMessageRole.SYSTEM -> continue
            }
            val previous = collapsedMessages.lastOrNull()
            if (previous != null && previous.role == roleWire) {
                collapsedMessages[collapsedMessages.lastIndex] = previous.copy(
                    content = "${previous.content}\n\n$trimmedContent",
                )
            } else {
                collapsedMessages += AnthropicWireMessageDto(
                    role = roleWire,
                    content = trimmedContent,
                )
            }
        }

        val combinedSystem = systemParts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
        val maxTokens = (request.maxOutputTokens ?: DEFAULT_MAX_TOKENS).coerceAtLeast(1)

        val dto = AnthropicMessageRequestDto(
            model = request.modelId,
            maxTokens = maxTokens,
            system = combinedSystem,
            messages = collapsedMessages,
            stream = request.stream,
            temperature = request.temperature?.takeIf { it.isFinite() },
        )
        return ProviderWireJson.encodeToString(AnthropicMessageRequestDto.serializer(), dto)
    }

    private fun parseNonStreamingMessage(rawBody: String): GatewayChatResponse {
        val decoded = runCatching {
            ProviderWireJson.decodeFromString(AnthropicMessageResponse.serializer(), rawBody)
        }.getOrElse {
            return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Anthropic returned malformed message JSON."),
            )
        }

        if (decoded.type == "error" || decoded.error != null) {
            return GatewayChatResponse.Failed(
                AnthropicErrorParser.mapErrorFailure(
                    errorType = decoded.error?.type,
                    rawMessage = decoded.error?.message,
                ),
            )
        }

        val textParts = decoded.content
            .filter { it.type == "text" && !it.text.isNullOrEmpty() }
            .joinToString("") { it.text.orEmpty() }

        if (textParts.isEmpty() && decoded.content.isEmpty()) {
            return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Anthropic response contained no content blocks."),
            )
        }

        val usage = decoded.usage?.let { dto ->
            val total = if (dto.inputTokens != null && dto.outputTokens != null) {
                dto.inputTokens + dto.outputTokens
            } else {
                null
            }
            GatewayUsage(
                inputTokens = dto.inputTokens,
                outputTokens = dto.outputTokens,
                totalTokens = total,
            ).takeIf { it.inputTokens != null || it.outputTokens != null }
        }

        return GatewayChatResponse.Completed(
            content = textParts,
            finishReason = decoded.stopReason,
            usage = usage,
        )
    }

    private fun mapHttpFailure(
        statusCode: Int,
        rawBody: String?,
        retryAfterHeader: String?,
    ): GatewayFailure {
        val parsed = AnthropicErrorParser.parse(statusCode, rawBody)
        return when (statusCode) {
            401, 403 -> GatewayFailure.Authentication(
                httpStatus = statusCode,
                userMessage = parsed.message,
            )
            429 -> GatewayFailure.RateLimited(
                retryAfterSeconds = retryAfterHeader?.trim()?.toIntOrNull(),
                userMessage = parsed.message,
            )
            else -> GatewayFailure.Http(
                httpStatus = statusCode,
                providerCode = parsed.type,
                userMessage = parsed.message,
            )
        }
    }

    private sealed interface ModelsOutcome {
        data class Success(
            val models: List<ModelDescriptor>,
            val pagesFetched: Int,
            val warnings: List<String>,
        ) : ModelsOutcome

        data class ValidationError(val errors: List<String>) : ModelsOutcome
        data class Failed(val failure: GatewayFailure) : ModelsOutcome
    }

    companion object {
        const val ANTHROPIC_VERSION = "2023-06-01"
        const val DEFAULT_MAX_TOKENS = 4096
        private val ANTHROPIC_HEADERS = mapOf("anthropic-version" to ANTHROPIC_VERSION)
        private val ALLOWED_CATALOG_QUERY_PARAMS = setOf(
            ApprovedQueryParam.ANTHROPIC_AFTER_ID,
            ApprovedQueryParam.ANTHROPIC_LIMIT,
        )
    }
}
