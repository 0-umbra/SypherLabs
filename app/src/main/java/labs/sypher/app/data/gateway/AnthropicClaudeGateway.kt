package labs.sypher.app.data.gateway

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import labs.sypher.app.data.network.AnthropicErrorParser
import labs.sypher.app.data.network.AnthropicMessageRequestDto
import labs.sypher.app.data.network.AnthropicMessageResponse
import labs.sypher.app.data.network.AnthropicModelsResponse
import labs.sypher.app.data.network.AnthropicSseParser
import labs.sypher.app.data.network.AnthropicWireMessageDto
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.HardenedProviderTransport
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.network.ProviderWireJson
import labs.sypher.app.domain.gateway.CredentialVault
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
 * Native Anthropic Claude Messages API gateway (`/v1/models` and `/v1/messages`).
 * Authenticates via Keystore-sealed credentials (`x-api-key` or Bearer) plus
 * required `anthropic-version` header, reusing [HardenedProviderTransport] and bounded SSE framing.
 */
class AnthropicClaudeGateway(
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
        val prepared = when (val prep = transport.prepareEndpoint(profile)) {
            is HardenedProviderTransport.EndpointPrep.Invalid -> return ModelsOutcome.ValidationError(prep.errors)
            is HardenedProviderTransport.EndpointPrep.Blocked -> return ModelsOutcome.Failed(prep.failure)
            is HardenedProviderTransport.EndpointPrep.Ready -> prep
        }

        val url = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/models",
            defaultVersionPrefix = "/v1",
        )

        return when (
            val outcome = transport.getJsonWithRetry(
                profile = profile,
                prepared = prepared,
                url = url,
                maxBytes = responseLimits.maxModelCatalogBytes,
                label = "Anthropic model catalogue",
                extraHeaders = ANTHROPIC_HEADERS,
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

    private fun parseModelsPayload(
        profile: ProviderConnectionProfile,
        bodyText: String,
    ): ModelsOutcome {
        val parsed = runCatching {
            ProviderWireJson.decodeFromString(AnthropicModelsResponse.serializer(), bodyText)
        }.getOrElse {
            return ModelsOutcome.Failed(
                GatewayFailure.MalformedResponse(
                    "Anthropic /models response was not valid JSON.",
                ),
            )
        }

        val rawItems = parsed.data
            ?: return ModelsOutcome.Failed(
                GatewayFailure.MalformedResponse(
                    "Anthropic /models response is missing the required \"data\" array.",
                ),
            )

        val models = rawItems.mapNotNull { item ->
            val id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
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
            )
        }.distinctBy { it.id }

        return ModelsOutcome.Success(models = models, warnings = emptyList())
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
            val warnings: List<String>,
        ) : ModelsOutcome

        data class ValidationError(val errors: List<String>) : ModelsOutcome
        data class Failed(val failure: GatewayFailure) : ModelsOutcome
    }

    companion object {
        const val ANTHROPIC_VERSION = "2023-06-01"
        const val DEFAULT_MAX_TOKENS = 4096
        private val ANTHROPIC_HEADERS = mapOf("anthropic-version" to ANTHROPIC_VERSION)
    }
}
