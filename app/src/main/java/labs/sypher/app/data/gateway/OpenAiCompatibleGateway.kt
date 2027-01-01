package labs.sypher.app.data.gateway

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.HardenedProviderTransport
import labs.sypher.app.data.network.OpenAiChatCompletionRequestDto
import labs.sypher.app.data.network.OpenAiChatCompletionResponse
import labs.sypher.app.data.network.OpenAiChatMessageDto
import labs.sypher.app.data.network.OpenAiErrorParser
import labs.sypher.app.data.network.OpenAiJson
import labs.sypher.app.data.network.OpenAiModelsResponse
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.network.SseStreamParser
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.model.BillingMode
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
import labs.sypher.app.domain.model.ProviderKind

class OpenAiCompatibleGateway(
    override val descriptor: ProviderDescriptor,
    credentialVault: CredentialVault,
    clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    private val responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderGateway {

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
                    "Verified (${latency} ms) · 0 models listed"
                } else {
                    "Verified (${latency} ms) · $count model${if (count == 1) "" else "s"} discovered"
                }
                val detail = buildString {
                    append("Authenticated GET /models succeeded in ")
                    append(latency)
                    append(" ms.")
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
                        "Endpoint \"${profile.displayName}\" is verified but returned 0 models from /models.",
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
        val payloadJson = serializeChatRequest(request.copy(stream = true))
        return transport.streamPost(
            profile = profile,
            modelId = request.modelId,
            urlBuilder = { prepared ->
                Result.success(
                    HardenedProviderTransport.PreparedStreamTarget(
                        url = ProviderHttpClientFactory.buildEndpointUrl(
                            normalizedBaseUrl = prepared.normalizedBaseUrl,
                            resourcePath = "/chat/completions",
                        ),
                    ),
                )
            },
            payloadJson = payloadJson,
            mapHttpError = ::mapHttpFailure,
            parseJsonFallback = ::parseNonStreamingCompletion,
            parseSseStream = { source, emit ->
                SseStreamParser.parse(source, responseLimits, emit)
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
            resourcePath = "/chat/completions",
        )
        val payloadJson = serializeChatRequest(request.copy(stream = false))
        return when (
            val outcome = transport.postJson(
                profile = profile,
                prepared = prepared,
                url = url,
                payloadJson = payloadJson,
                maxBytes = responseLimits.maxChatCompletionBytes,
                label = "Chat completion",
                mapHttpError = ::mapHttpFailure,
            )
        ) {
            is HardenedProviderTransport.TransportJsonOutcome.Failed ->
                GatewayChatResponse.Failed(outcome.failure)
            is HardenedProviderTransport.TransportJsonOutcome.Success ->
                parseNonStreamingCompletion(outcome.body)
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

        val url = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/models",
        )

        return when (
            val outcome = transport.getJsonWithRetry(
                profile = profile,
                prepared = prepared,
                url = url,
                maxBytes = responseLimits.maxModelCatalogBytes,
                label = "Model catalogue",
                mapHttpError = ::mapHttpFailure,
            )
        ) {
            is HardenedProviderTransport.TransportJsonOutcome.Failed -> ModelsOutcome.Failed(outcome.failure)
            is HardenedProviderTransport.TransportJsonOutcome.Success -> {
                when (val parsed = parseModelsPayload(profile, outcome.body)) {
                    is ModelsOutcome.Success -> parsed.copy(warnings = prepared.warnings)
                    else -> parsed
                }
            }
        }
    }

    private fun serializeChatRequest(request: GatewayChatRequest): String {
        val dtoMessages = buildList {
            if (!request.systemDirective.isNullOrBlank()) {
                add(
                    OpenAiChatMessageDto(
                        role = GatewayMessageRole.SYSTEM.wireValue,
                        content = request.systemDirective.trim(),
                    ),
                )
            }
            request.messages.forEach { msg ->
                add(
                    OpenAiChatMessageDto(
                        role = msg.role.wireValue,
                        content = msg.content,
                    ),
                )
            }
        }
        val dto = OpenAiChatCompletionRequestDto(
            model = request.modelId,
            messages = dtoMessages,
            stream = request.stream,
            temperature = request.temperature?.takeIf { it.isFinite() },
        )
        return OpenAiJson.encodeToString(OpenAiChatCompletionRequestDto.serializer(), dto)
    }

    private fun parseModelsPayload(
        profile: ProviderConnectionProfile,
        bodyText: String,
    ): ModelsOutcome {
        val parsed = runCatching {
            OpenAiJson.decodeFromString(OpenAiModelsResponse.serializer(), bodyText)
        }.getOrElse {
            return ModelsOutcome.Failed(
                GatewayFailure.MalformedResponse(
                    "Provider /models response was not valid OpenAI JSON.",
                ),
            )
        }

        val rawItems = parsed.data
            ?: return ModelsOutcome.Failed(
                GatewayFailure.MalformedResponse(
                    "Provider /models response is missing the required \"data\" array.",
                ),
            )

        val category = when (profile.kind) {
            ProviderKind.SELF_HOSTED -> DiscoveryCategory.SELF_HOSTED
            ProviderKind.LOCAL_INFERENCE -> DiscoveryCategory.ON_DEVICE
            ProviderKind.OPENAI_COMPATIBLE,
            ProviderKind.ANTHROPIC_CLAUDE,
            ProviderKind.GOOGLE_GEMINI,
            ProviderKind.CUSTOM_BASE_URL,
            ProviderKind.CLOUD_API,
            -> DiscoveryCategory.CLOUD
        }

        val sourceId = FreeBillingPolicy.resolveSourceId(profile)
        val models = rawItems.mapNotNull { item ->
            val id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val eval = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                profile = profile,
                modelId = id,
                pricingFields = item.pricingFieldsMap(),
                outputModalities = item.architecture?.outputModalities,
                paidOnly = item.paidOnly,
                active = item.active,
            )
            if (!eval.eligible && profile.billingMode == BillingMode.FREE_ONLY) {
                return@mapNotNull null
            }
            val contextWindow = item.contextLength
                ?: item.contextWindow
                ?: item.maxContextLength
                ?: item.topProvider?.contextLength
            val supportsText = item.architecture?.outputModalities?.any {
                it.equals("text", ignoreCase = true)
            } ?: true
            ModelDescriptor(
                id = id,
                displayName = item.name?.trim()?.takeIf { it.isNotEmpty() } ?: id,
                sourceConnectionId = profile.id,
                sourceConnectionName = profile.displayName,
                ownedBy = item.ownedBy?.trim()?.takeIf { it.isNotEmpty() },
                category = category,
                contextWindowTokens = contextWindow,
                supportsStreaming = true,
                supportsTools = false,
                sourceId = sourceId,
                upstreamModelId = id,
                billingTier = eval.billingTier,
                billingConfidence = eval.billingConfidence,
                billingAssertionNote = eval.note,
                supportsTextOutput = supportsText,
            )
        }.distinctBy { it.id }

        return ModelsOutcome.Success(models = models, warnings = emptyList())
    }

    private fun parseNonStreamingCompletion(rawBody: String): GatewayChatResponse {
        val decoded = runCatching {
            OpenAiJson.decodeFromString(OpenAiChatCompletionResponse.serializer(), rawBody)
        }.getOrElse {
            return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Provider returned malformed completion JSON."),
            )
        }

        decoded.error?.let { err ->
            val rawMsg = err.message?.takeIf { it.isNotBlank() }
            val msg = if (rawMsg != null) {
                OpenAiErrorParser.sanitizeMessage(rawMsg).ifBlank { "Provider returned an error." }
            } else {
                "Provider returned an error."
            }
            return GatewayChatResponse.Failed(
                GatewayFailure.Http(
                    httpStatus = 500,
                    providerCode = err.code ?: err.type,
                    userMessage = msg,
                ),
            )
        }

        val firstChoice = decoded.choices.firstOrNull()
            ?: return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Provider completion response contained no choices."),
            )

        val content = firstChoice.message?.content
            ?: return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Provider completion choice contained no message content."),
            )

        val usage = decoded.usage?.let { dto ->
            GatewayUsage(
                inputTokens = dto.promptTokens,
                outputTokens = dto.completionTokens,
                totalTokens = dto.totalTokens,
            ).takeIf { it.inputTokens != null || it.outputTokens != null || it.totalTokens != null }
        }

        return GatewayChatResponse.Completed(
            content = content,
            finishReason = firstChoice.finishReason,
            usage = usage,
        )
    }

    private fun mapHttpFailure(
        statusCode: Int,
        rawBody: String?,
        retryAfterHeader: String?,
    ): GatewayFailure {
        val parsed = OpenAiErrorParser.parse(statusCode, rawBody)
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
                providerCode = parsed.code,
                userMessage = parsed.message,
            )
        }
    }

    private sealed interface ModelsOutcome {
        data class Success(
            val models: List<ModelDescriptor>,
            val warnings: List<String>,
        ) : ModelsOutcome

        data class ValidationError(val errors: List<String>) : ModelsOutcome
        data class Failed(val failure: GatewayFailure) : ModelsOutcome
    }
}
