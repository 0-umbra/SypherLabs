package labs.sypher.app.data.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import okio.BufferedSource

@Serializable
internal data class AnthropicModelsResponse(
    val data: List<AnthropicModelItem?>? = null,
    @SerialName("has_more") val hasMore: Boolean? = null,
    @SerialName("first_id") val firstId: String? = null,
    @SerialName("last_id") val lastId: String? = null,
)

@Serializable
internal data class AnthropicModelItem(
    val type: String? = null,
    val id: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
internal data class AnthropicMessageRequestDto(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val system: String? = null,
    val messages: List<AnthropicWireMessageDto>,
    val stream: Boolean,
    val temperature: Double? = null,
)

@Serializable
internal data class AnthropicWireMessageDto(
    val role: String,
    val content: String,
)

@Serializable
internal data class AnthropicUsageDto(
    @SerialName("input_tokens") val inputTokens: Int? = null,
    @SerialName("output_tokens") val outputTokens: Int? = null,
)

@Serializable
internal data class AnthropicContentBlockDto(
    val type: String? = null,
    val text: String? = null,
)

@Serializable
internal data class AnthropicMessageResponse(
    val id: String? = null,
    val type: String? = null,
    val role: String? = null,
    val model: String? = null,
    val content: List<AnthropicContentBlockDto> = emptyList(),
    @SerialName("stop_reason") val stopReason: String? = null,
    val usage: AnthropicUsageDto? = null,
    val error: AnthropicErrorDetail? = null,
)

@Serializable
internal data class AnthropicStreamEventPayload(
    val type: String? = null,
    val index: Int? = null,
    val message: AnthropicStreamMessageStartDto? = null,
    @SerialName("content_block") val contentBlock: AnthropicContentBlockDto? = null,
    val delta: AnthropicStreamDeltaDto? = null,
    val usage: AnthropicUsageDto? = null,
    val error: AnthropicErrorDetail? = null,
)

@Serializable
internal data class AnthropicStreamMessageStartDto(
    val id: String? = null,
    val model: String? = null,
    val usage: AnthropicUsageDto? = null,
)

@Serializable
internal data class AnthropicStreamDeltaDto(
    val type: String? = null,
    val text: String? = null,
    @SerialName("stop_reason") val stopReason: String? = null,
)

@Serializable
internal data class AnthropicErrorEnvelope(
    val type: String? = null,
    val error: AnthropicErrorDetail? = null,
    val message: String? = null,
)

@Serializable
internal data class AnthropicErrorDetail(
    val type: String? = null,
    val message: String? = null,
)

internal object AnthropicErrorParser {

    fun parse(statusCode: Int, rawBody: String?): ParsedAnthropicError {
        val trimmed = rawBody?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val decoded = runCatching {
                ProviderWireJson.decodeFromString(AnthropicErrorEnvelope.serializer(), trimmed)
            }.getOrNull()
            val detail = decoded?.error
            val message = detail?.message?.takeIf { it.isNotBlank() }
                ?: decoded?.message?.takeIf { it.isNotBlank() }
            if (message != null) {
                return ParsedAnthropicError(
                    message = ProviderErrorSanitizer.sanitize(message),
                    type = detail?.type,
                )
            }
        }
        return ParsedAnthropicError(
            message = defaultMessageForStatus(statusCode),
            type = null,
        )
    }

    fun mapErrorFailure(
        errorType: String?,
        rawMessage: String?,
        fallbackStatusCode: Int = 500,
    ): GatewayFailure {
        val sanitized = rawMessage?.takeIf { it.isNotBlank() }
            ?.let(ProviderErrorSanitizer::sanitize)
            ?.ifBlank { null }
            ?: defaultMessageForStatus(fallbackStatusCode)

        return when (errorType) {
            "authentication_error" -> GatewayFailure.Authentication(
                httpStatus = 401,
                userMessage = sanitized,
            )
            "permission_error" -> GatewayFailure.Authentication(
                httpStatus = 403,
                userMessage = sanitized,
            )
            "rate_limit_error" -> GatewayFailure.RateLimited(userMessage = sanitized)
            "overloaded_error" -> GatewayFailure.Http(
                httpStatus = 529,
                providerCode = errorType,
                userMessage = sanitized,
            )
            else -> GatewayFailure.Http(
                httpStatus = fallbackStatusCode,
                providerCode = errorType,
                userMessage = sanitized,
            )
        }
    }

    private fun defaultMessageForStatus(statusCode: Int): String = when (statusCode) {
        400 -> "Anthropic rejected the request payload (HTTP 400)."
        401 -> "Anthropic authentication failed (HTTP 401). Check your x-api-key credential."
        403 -> "Anthropic denied access (HTTP 403). Check API key permissions."
        404 -> "Anthropic endpoint or model not found (HTTP 404). Check your base URL and model."
        413 -> "Anthropic request payload exceeded size limits (HTTP 413)."
        429 -> "Anthropic rate limit reached (HTTP 429). Wait and retry."
        529 -> "Anthropic API is temporarily overloaded (HTTP 529). Wait and retry."
        in 500..599 -> "Anthropic server error (HTTP $statusCode)."
        else -> "Anthropic returned HTTP $statusCode."
    }
}

internal data class ParsedAnthropicError(
    val message: String,
    val type: String?,
)

/**
 * Parses Anthropic Messages API Server-Sent Events (`event:` + `data:` JSON frames)
 * using the shared bounded [SseStreamParser.readFrames] engine.
 */
internal object AnthropicSseParser {

    suspend fun parse(
        source: BufferedSource,
        limits: GatewayResponseLimits = GatewayResponseLimits(),
        emit: suspend (GatewayStreamEvent) -> Unit,
    ) {
        var accumulatedDeltaBytes = 0
        var lastStopReason: String? = null
        var currentInputTokens: Int? = null
        var currentOutputTokens: Int? = null
        var sawMessageStop = false
        var terminated = false

        fun buildUsage(): GatewayUsage? {
            if (currentInputTokens == null && currentOutputTokens == null) return null
            val total = if (currentInputTokens != null && currentOutputTokens != null) {
                currentInputTokens!! + currentOutputTokens!!
            } else {
                null
            }
            return GatewayUsage(
                inputTokens = currentInputTokens,
                outputTokens = currentOutputTokens,
                totalTokens = total,
            )
        }

        suspend fun emitTextDelta(text: String): Boolean {
            if (text.isEmpty()) return true
            val deltaBytes = SseStreamParser.utf8ByteLength(text)
            if (accumulatedDeltaBytes + deltaBytes > limits.maxSseAccumulatedBytes) {
                terminated = true
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.ResponseTooLarge(
                            maxBytes = limits.maxSseAccumulatedBytes.toLong(),
                            userMessage = "Accumulated streaming response exceeded the ${limits.maxSseAccumulatedBytes}-byte safety limit.",
                        ),
                    ),
                )
                return false
            }
            accumulatedDeltaBytes += deltaBytes
            emit(GatewayStreamEvent.Delta(text))
            return true
        }

        SseStreamParser.readFrames(source, limits) { event ->
            if (terminated) return@readFrames false
            when (event) {
                is SseFrameEvent.Failure -> {
                    terminated = true
                    emit(GatewayStreamEvent.Failed(event.failure))
                    false
                }
                SseFrameEvent.Eof -> {
                    if (!sawMessageStop && !terminated) {
                        emit(
                            GatewayStreamEvent.Failed(
                                GatewayFailure.Network(
                                    "Anthropic stream ended unexpectedly before completion.",
                                ),
                            ),
                        )
                    }
                    false
                }
                is SseFrameEvent.Frame -> {
                    val payload = runCatching {
                        ProviderWireJson.decodeFromString(
                            AnthropicStreamEventPayload.serializer(),
                            event.frame.data,
                        )
                    }.getOrElse {
                        terminated = true
                        emit(
                            GatewayStreamEvent.Failed(
                                GatewayFailure.MalformedResponse(
                                    "Anthropic returned malformed SSE JSON chunk.",
                                ),
                            ),
                        )
                        return@readFrames false
                    }

                    val eventKind = payload.type ?: event.frame.eventType
                    when (eventKind) {
                        "error" -> {
                            terminated = true
                            emit(
                                GatewayStreamEvent.Failed(
                                    AnthropicErrorParser.mapErrorFailure(
                                        errorType = payload.error?.type,
                                        rawMessage = payload.error?.message,
                                    ),
                                ),
                            )
                            false
                        }
                        "message_start" -> {
                            payload.message?.usage?.let { usage ->
                                usage.inputTokens?.let { currentInputTokens = it }
                                usage.outputTokens?.let { currentOutputTokens = it }
                                buildUsage()?.let { emit(GatewayStreamEvent.Usage(it)) }
                            }
                            true
                        }
                        "content_block_start" -> {
                            val block = payload.contentBlock
                            if (block?.type == "text" && !block.text.isNullOrEmpty()) {
                                emitTextDelta(block.text)
                            } else {
                                true
                            }
                        }
                        "content_block_delta" -> {
                            val delta = payload.delta
                            if (delta?.type == "text_delta" && !delta.text.isNullOrEmpty()) {
                                emitTextDelta(delta.text)
                            } else {
                                true
                            }
                        }
                        "message_delta" -> {
                            payload.delta?.stopReason?.takeIf { it.isNotBlank() }?.let {
                                lastStopReason = it
                            }
                            payload.usage?.let { usage ->
                                usage.inputTokens?.let { currentInputTokens = it }
                                usage.outputTokens?.let { currentOutputTokens = it }
                                buildUsage()?.let { emit(GatewayStreamEvent.Usage(it)) }
                            }
                            true
                        }
                        "message_stop" -> {
                            sawMessageStop = true
                            terminated = true
                            emit(
                                GatewayStreamEvent.Completed(
                                    finishReason = lastStopReason,
                                    usage = buildUsage(),
                                ),
                            )
                            false
                        }
                        "ping",
                        "content_block_stop",
                        -> true
                        else -> {
                            if (payload.error != null) {
                                terminated = true
                                emit(
                                    GatewayStreamEvent.Failed(
                                        AnthropicErrorParser.mapErrorFailure(
                                            errorType = payload.error.type,
                                            rawMessage = payload.error.message,
                                        ),
                                    ),
                                )
                                false
                            } else {
                                true
                            }
                        }
                    }
                }
            }
        }
    }
}
