package labs.sypher.app.data.gateway

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.GeminiContentDto
import labs.sypher.app.data.network.GeminiErrorParser
import labs.sypher.app.data.network.GeminiGenerateContentRequestDto
import labs.sypher.app.data.network.GeminiGenerateContentResponse
import labs.sypher.app.data.network.GeminiGenerationConfigDto
import labs.sypher.app.data.network.GeminiModelsResponse
import labs.sypher.app.data.network.GeminiPartDto
import labs.sypher.app.data.network.GeminiSseParser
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
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor

/**
 * Native Google Gemini GenerateContent API gateway (`/v1beta/models` with `pageToken`/
 * `pageSize` pagination, `/v1beta/models/{model}:generateContent`, and
 * `:streamGenerateContent?alt=sse`).
 *
 * Authenticates exclusively via Keystore-protected request headers (`x-goog-api-key`
 * or `Authorization: Bearer`) — never places credentials in URL query strings.
 */
class GoogleGeminiGateway(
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
                    "Verified (${latency} ms) · 0 Gemini chat models listed"
                } else {
                    "Verified (${latency} ms) · $count Gemini model${if (count == 1) "" else "s"} discovered"
                }
                val detail = buildString {
                    append("Authenticated Gemini GET /models succeeded in ")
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
                        "Gemini endpoint \"${profile.displayName}\" is verified but returned 0 generateContent models.",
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
        val payloadJson = serializeGenerateContentRequest(request)
        return transport.streamPost(
            profile = profile,
            modelId = request.modelId,
            urlBuilder = { prepared ->
                val cleanModel = normalizeAndValidateModelId(request.modelId)
                    ?: return@streamPost Result.failure(
                        IllegalArgumentException("Gemini model ID contains unsafe path or query characters."),
                    )
                val baseStreamUrl = ProviderHttpClientFactory.buildEndpointUrl(
                    normalizedBaseUrl = prepared.normalizedBaseUrl,
                    resourcePath = "/models/$cleanModel:streamGenerateContent",
                    defaultVersionPrefix = "/v1beta",
                )
                Result.success(
                    HardenedProviderTransport.PreparedStreamTarget(
                        url = baseStreamUrl,
                        approvedQueryParams = listOf(ApprovedQueryParam.GEMINI_ALT to "sse"),
                        allowedQueryParams = ALLOWED_STREAM_QUERY_PARAMS,
                    ),
                )
            },
            payloadJson = payloadJson,
            mapHttpError = ::mapHttpFailure,
            parseJsonFallback = ::parseNonStreamingResponse,
            parseSseStream = { source, emit ->
                GeminiSseParser.parse(source, responseLimits, emit)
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

        val cleanModel = normalizeAndValidateModelId(request.modelId)
            ?: return GatewayChatResponse.Failed(
                GatewayFailure.SecurityBlocked("Gemini model ID contains unsafe path or query characters."),
            )

        val url = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/models/$cleanModel:generateContent",
            defaultVersionPrefix = "/v1beta",
        )
        val payloadJson = serializeGenerateContentRequest(request)
        return when (
            val outcome = transport.postJson(
                profile = profile,
                prepared = prepared,
                url = url,
                payloadJson = payloadJson,
                maxBytes = responseLimits.maxChatCompletionBytes,
                label = "Gemini generation",
                mapHttpError = ::mapHttpFailure,
            )
        ) {
            is HardenedProviderTransport.TransportJsonOutcome.Failed ->
                GatewayChatResponse.Failed(outcome.failure)
            is HardenedProviderTransport.TransportJsonOutcome.Success ->
                parseNonStreamingResponse(outcome.body)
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
            defaultVersionPrefix = "/v1beta",
        )
        val initialParams = catalogPageSize?.let {
            listOf(ApprovedQueryParam.GEMINI_PAGE_SIZE to it.toString())
        }.orEmpty()

        return when (
            val outcome = transport.getPaginatedJson(
                profile = profile,
                prepared = prepared,
                baseResourceUrl = baseModelsUrl,
                allowedQueryParams = ALLOWED_CATALOG_QUERY_PARAMS,
                initialQueryParams = initialParams,
                label = "Gemini model catalogue",
                mapHttpError = ::mapHttpFailure,
                parsePage = ::parseModelsPage,
                nextCursor = ::resolveNextCursor,
                cursorToQueryParams = { pageToken ->
                    buildList {
                        catalogPageSize?.let { add(ApprovedQueryParam.GEMINI_PAGE_SIZE to it.toString()) }
                        add(ApprovedQueryParam.GEMINI_PAGE_TOKEN to pageToken)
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

    private fun parseModelsPage(bodyText: String): PageParseResult<GeminiModelsResponse> {
        val parsed = runCatching {
            ProviderWireJson.decodeFromString(GeminiModelsResponse.serializer(), bodyText)
        }.getOrElse {
            return PageParseResult.Failed(
                GatewayFailure.MalformedResponse(
                    "Gemini /models response was not valid JSON.",
                ),
            )
        }
        if (parsed.models == null) {
            return PageParseResult.Failed(
                GatewayFailure.MalformedResponse(
                    "Gemini /models response is missing the required \"models\" array.",
                ),
            )
        }
        if (parsed.pageSize != null && parsed.pageSize <= 0) {
            return PageParseResult.Failed(
                GatewayFailure.MalformedResponse(
                    "Gemini /models response returned an invalid non-positive pageSize.",
                ),
            )
        }
        return PageParseResult.Success(parsed)
    }

    private fun collectModelsFromPage(
        profile: ProviderConnectionProfile,
        page: GeminiModelsResponse,
        itemsById: MutableMap<String, ModelDescriptor>,
    ) {
        for (item in page.models.orEmpty()) {
            if (item == null) continue
            val methods = item.supportedGenerationMethods
            // Strictly require explicit "generateContent" capability — never accept missing or empty metadata.
            if (methods.isNullOrEmpty() || "generateContent" !in methods) {
                continue
            }
            val rawName = item.name ?: continue
            val cleanId = normalizeAndValidateModelId(rawName) ?: continue
            val eval = FreeBillingPolicy.evaluateGeminiModel(profile, cleanId)
            if (!eval.eligible) continue
            itemsById.putIfAbsent(
                cleanId,
                ModelDescriptor(
                    id = cleanId,
                    displayName = item.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: cleanId,
                    sourceConnectionId = profile.id,
                    sourceConnectionName = profile.displayName,
                    ownedBy = "Google",
                    category = DiscoveryCategory.CLOUD,
                    contextWindowTokens = item.inputTokenLimit?.takeIf { it > 0 },
                    supportsStreaming = true,
                    supportsTools = false,
                    sourceId = "gemini",
                    upstreamModelId = cleanId,
                    billingTier = eval.billingTier,
                    billingConfidence = eval.billingConfidence,
                    billingAssertionNote = eval.note,
                ),
            )
        }
    }

    private fun resolveNextCursor(page: GeminiModelsResponse): PaginationNext {
        val token = page.nextPageToken
        return when {
            token == null || token.isEmpty() -> PaginationNext.Done
            !HardenedProviderTransport.isValidPaginationCursor(token) -> PaginationNext.Malformed(
                "Gemini /models response returned an invalid nextPageToken.",
            )
            else -> PaginationNext.Cursor(token)
        }
    }

    private fun serializeGenerateContentRequest(request: GatewayChatRequest): String {
        val systemParts = mutableListOf<String>()
        request.systemDirective?.trim()?.takeIf { it.isNotEmpty() }?.let { systemParts += it }

        val contents = mutableListOf<GeminiContentDto>()
        for (msg in request.messages) {
            val trimmed = msg.content.trim()
            if (trimmed.isEmpty()) continue
            if (msg.role == GatewayMessageRole.SYSTEM) {
                systemParts += trimmed
                continue
            }
            val roleWire = when (msg.role) {
                GatewayMessageRole.USER -> "user"
                GatewayMessageRole.ASSISTANT -> "model"
                GatewayMessageRole.SYSTEM -> continue
            }
            val prev = contents.lastOrNull()
            if (prev != null && prev.role == roleWire) {
                contents[contents.lastIndex] = prev.copy(
                    parts = prev.parts + GeminiPartDto(text = trimmed),
                )
            } else {
                contents += GeminiContentDto(
                    role = roleWire,
                    parts = listOf(GeminiPartDto(text = trimmed)),
                )
            }
        }

        val systemInstruction = systemParts.takeIf { it.isNotEmpty() }?.let { parts ->
            GeminiContentDto(
                role = null,
                parts = listOf(GeminiPartDto(text = parts.joinToString("\n\n"))),
            )
        }

        val cleanTemp = request.temperature?.takeIf { it.isFinite() }
        val cleanMaxTokens = request.maxOutputTokens?.takeIf { it > 0 }
        val config = if (cleanTemp != null || cleanMaxTokens != null) {
            GeminiGenerationConfigDto(
                temperature = cleanTemp,
                maxOutputTokens = cleanMaxTokens,
            )
        } else {
            null
        }

        val dto = GeminiGenerateContentRequestDto(
            systemInstruction = systemInstruction,
            contents = contents,
            generationConfig = config,
        )
        return ProviderWireJson.encodeToString(GeminiGenerateContentRequestDto.serializer(), dto)
    }

    private fun parseNonStreamingResponse(rawBody: String): GatewayChatResponse {
        val trimmed = rawBody.trim()
        if (trimmed.startsWith("[")) {
            val arrayError = GeminiErrorParser.decodeErrorDetail(trimmed)
            return if (arrayError != null) {
                GatewayChatResponse.Failed(GeminiErrorParser.mapDetailFailure(arrayError))
            } else {
                GatewayChatResponse.Failed(
                    GatewayFailure.MalformedResponse("Gemini returned unexpected JSON array response."),
                )
            }
        }

        val decoded = runCatching {
            ProviderWireJson.decodeFromString(GeminiGenerateContentResponse.serializer(), trimmed)
        }.getOrElse {
            return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Gemini returned malformed generation JSON."),
            )
        }

        decoded.error?.let { err ->
            return GatewayChatResponse.Failed(GeminiErrorParser.mapDetailFailure(err))
        }

        val blockReason = decoded.promptFeedback?.blockReason?.takeIf { it.isNotBlank() }
        if (blockReason != null && decoded.candidates.isEmpty()) {
            return GatewayChatResponse.Failed(
                GatewayFailure.Http(
                    httpStatus = 400,
                    providerCode = blockReason,
                    userMessage = "Gemini blocked this prompt ($blockReason).",
                ),
            )
        }

        val candidate = decoded.candidates.firstOrNull()
            ?: return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Gemini generation response contained no candidates."),
            )

        val text = candidate.content?.parts.orEmpty()
            .filter { it.thought != true && !it.text.isNullOrEmpty() }
            .joinToString("") { it.text.orEmpty() }

        return GatewayChatResponse.Completed(
            content = text,
            finishReason = candidate.finishReason,
            usage = decoded.usageMetadata?.toGatewayUsage(),
        )
    }

    private fun normalizeAndValidateModelId(rawModelId: String): String? {
        val stripped = rawModelId.trim().removePrefix("models/")
        return stripped.takeIf { EndpointValidator.isSafeModelPathSegment(it) }
    }

    private fun mapHttpFailure(
        statusCode: Int,
        rawBody: String?,
        retryAfterHeader: String?,
    ): GatewayFailure {
        val parsed = GeminiErrorParser.parse(statusCode, rawBody)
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
                providerCode = parsed.status,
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
        private val ALLOWED_CATALOG_QUERY_PARAMS = setOf(
            ApprovedQueryParam.GEMINI_PAGE_TOKEN,
            ApprovedQueryParam.GEMINI_PAGE_SIZE,
        )
        private val ALLOWED_STREAM_QUERY_PARAMS = setOf(
            ApprovedQueryParam.GEMINI_ALT,
        )
    }
}
