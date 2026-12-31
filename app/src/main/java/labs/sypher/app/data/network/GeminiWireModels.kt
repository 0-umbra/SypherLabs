package labs.sypher.app.data.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import okio.BufferedSource

@Serializable
internal data class GeminiModelsResponse(
    val models: List<GeminiModelItem?>? = null,
    val nextPageToken: String? = null,
    val pageSize: Int? = null,
)

@Serializable
internal data class GeminiModelItem(
    val name: String? = null,
    val displayName: String? = null,
    val description: String? = null,
    val inputTokenLimit: Int? = null,
    val outputTokenLimit: Int? = null,
    val supportedGenerationMethods: List<String>? = null,
)

@Serializable
internal data class GeminiGenerateContentRequestDto(
    val systemInstruction: GeminiContentDto? = null,
    val contents: List<GeminiContentDto>,
    val generationConfig: GeminiGenerationConfigDto? = null,
)

@Serializable
internal data class GeminiContentDto(
    val role: String? = null,
    val parts: List<GeminiPartDto>,
)

@Serializable
internal data class GeminiPartDto(
    val text: String? = null,
    val thought: Boolean? = null,
)

@Serializable
internal data class GeminiGenerationConfigDto(
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
)

@Serializable
internal data class GeminiGenerateContentResponse(
    val candidates: List<GeminiCandidateDto> = emptyList(),
    val promptFeedback: GeminiPromptFeedbackDto? = null,
    val usageMetadata: GeminiUsageMetadataDto? = null,
    val error: GeminiErrorDetail? = null,
)

@Serializable
internal data class GeminiCandidateDto(
    val content: GeminiContentDto? = null,
    val finishReason: String? = null,
)

@Serializable
internal data class GeminiPromptFeedbackDto(
    val blockReason: String? = null,
)

@Serializable
internal data class GeminiUsageMetadataDto(
    val promptTokenCount: Int? = null,
    val candidatesTokenCount: Int? = null,
    val totalTokenCount: Int? = null,
) {
    fun toGatewayUsage(): GatewayUsage? {
        if (promptTokenCount == null && candidatesTokenCount == null && totalTokenCount == null) {
            return null
        }
        return GatewayUsage(
            inputTokens = promptTokenCount,
            outputTokens = candidatesTokenCount,
            totalTokens = totalTokenCount,
        )
    }
}

@Serializable
internal data class GeminiErrorEnvelope(
    val error: GeminiErrorDetail? = null,
    val message: String? = null,
)

@Serializable
internal data class GeminiErrorDetail(
    val code: Int? = null,
    val message: String? = null,
    val status: String? = null,
)

internal object GeminiErrorParser {

    fun parse(statusCode: Int, rawBody: String?): ParsedGeminiError {
        val trimmed = rawBody?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val detail = decodeErrorDetail(trimmed)
            if (detail != null && !detail.message.isNullOrBlank()) {
                return ParsedGeminiError(
                    message = ProviderErrorSanitizer.sanitize(detail.message),
                    status = detail.status,
                    code = detail.code,
                )
            }
            val envelope = runCatching {
                ProviderWireJson.decodeFromString(GeminiErrorEnvelope.serializer(), trimmed)
            }.getOrNull()
            val topMsg = envelope?.message?.takeIf { it.isNotBlank() }
            if (topMsg != null) {
                return ParsedGeminiError(
                    message = ProviderErrorSanitizer.sanitize(topMsg),
                    status = null,
                    code = null,
                )
            }
        }
        return ParsedGeminiError(
            message = defaultMessageForStatus(statusCode),
            status = null,
            code = null,
        )
    }

    internal fun decodeErrorDetail(trimmedBody: String): GeminiErrorDetail? {
        if (trimmedBody.startsWith("[")) {
            val list = runCatching {
                ProviderWireJson.decodeFromString(
                    ListSerializer(GeminiErrorEnvelope.serializer()),
                    trimmedBody,
                )
            }.getOrNull()
            return list?.firstOrNull()?.error
        }
        val envelope = runCatching {
            ProviderWireJson.decodeFromString(GeminiErrorEnvelope.serializer(), trimmedBody)
        }.getOrNull()
        return envelope?.error
    }

    fun mapDetailFailure(detail: GeminiErrorDetail, fallbackStatus: Int = 500): GatewayFailure {
        val statusCode = detail.code ?: fallbackStatus
        val sanitized = detail.message?.takeIf { it.isNotBlank() }
            ?.let(ProviderErrorSanitizer::sanitize)
            ?.ifBlank { null }
            ?: defaultMessageForStatus(statusCode)
        return when {
            statusCode == 401 || statusCode == 403 ||
                detail.status == "UNAUTHENTICATED" ||
                detail.status == "PERMISSION_DENIED" ->
                GatewayFailure.Authentication(
                    httpStatus = if (statusCode == 401 || statusCode == 403) statusCode else 401,
                    userMessage = sanitized,
                )
            statusCode == 429 || detail.status == "RESOURCE_EXHAUSTED" ->
                GatewayFailure.RateLimited(userMessage = sanitized)
            else ->
                GatewayFailure.Http(
                    httpStatus = statusCode,
                    providerCode = detail.status,
                    userMessage = sanitized,
                )
        }
    }

    private fun defaultMessageForStatus(statusCode: Int): String = when (statusCode) {
        400 -> "Gemini rejected the request payload (HTTP 400)."
        401 -> "Gemini authentication failed (HTTP 401). Check your API credential."
        403 -> "Gemini denied access (HTTP 403). Check your API key and permissions."
        404 -> "Gemini model or endpoint not found (HTTP 404). Check your base URL and model."
        429 -> "Gemini rate limit or quota exceeded (HTTP 429). Wait and retry."
        in 500..599 -> "Gemini server error (HTTP $statusCode)."
        else -> "Gemini returned HTTP $statusCode."
    }
}

internal data class ParsedGeminiError(
    val message: String,
    val status: String?,
    val code: Int?,
)

/**
 * Parses Google Gemini `:streamGenerateContent?alt=sse` Server-Sent Events
 * using the shared bounded [SseStreamParser.readFrames] engine.
 */
internal object GeminiSseParser {

    suspend fun parse(
        source: BufferedSource,
        limits: GatewayResponseLimits = GatewayResponseLimits(),
        emit: suspend (GatewayStreamEvent) -> Unit,
    ) {
        var accumulatedDeltaBytes = 0
        var lastFinishReason: String? = null
        var latestUsage: GatewayUsage? = null
        var sawAnyChunk = false
        var terminated = false

        SseStreamParser.readFrames(source, limits) { event ->
            if (terminated) return@readFrames false
            when (event) {
                is SseFrameEvent.Failure -> {
                    terminated = true
                    emit(GatewayStreamEvent.Failed(event.failure))
                    false
                }
                SseFrameEvent.Eof -> {
                    if (!terminated) {
                        if (sawAnyChunk && lastFinishReason != null) {
                            emit(
                                GatewayStreamEvent.Completed(
                                    finishReason = lastFinishReason,
                                    usage = latestUsage,
                                ),
                            )
                        } else {
                            emit(
                                GatewayStreamEvent.Failed(
                                    GatewayFailure.Network(
                                        "Gemini stream ended unexpectedly before completion.",
                                    ),
                                ),
                            )
                        }
                    }
                    false
                }
                is SseFrameEvent.Frame -> {
                    val raw = event.frame.data
                    if (raw == "[DONE]") {
                        terminated = true
                        if (sawAnyChunk) {
                            emit(
                                GatewayStreamEvent.Completed(
                                    finishReason = lastFinishReason,
                                    usage = latestUsage,
                                ),
                            )
                        } else {
                            emit(
                                GatewayStreamEvent.Failed(
                                    GatewayFailure.MalformedResponse(
                                        "Gemini stream terminated without returning any content.",
                                    ),
                                ),
                            )
                        }
                        return@readFrames false
                    }

                    if (raw.startsWith("[")) {
                        val arrayError = GeminiErrorParser.decodeErrorDetail(raw)
                        if (arrayError != null) {
                            terminated = true
                            emit(GatewayStreamEvent.Failed(GeminiErrorParser.mapDetailFailure(arrayError)))
                        } else {
                            terminated = true
                            emit(
                                GatewayStreamEvent.Failed(
                                    GatewayFailure.MalformedResponse("Gemini returned unexpected JSON array payload."),
                                ),
                            )
                        }
                        return@readFrames false
                    }

                    val chunk = runCatching {
                        ProviderWireJson.decodeFromString(
                            GeminiGenerateContentResponse.serializer(),
                            raw,
                        )
                    }.getOrElse {
                        terminated = true
                        emit(
                            GatewayStreamEvent.Failed(
                                GatewayFailure.MalformedResponse(
                                    "Gemini returned malformed SSE JSON chunk.",
                                ),
                            ),
                        )
                        return@readFrames false
                    }

                    chunk.error?.let { err ->
                        terminated = true
                        emit(GatewayStreamEvent.Failed(GeminiErrorParser.mapDetailFailure(err)))
                        return@readFrames false
                    }

                    val blockReason = chunk.promptFeedback?.blockReason?.takeIf { it.isNotBlank() }
                    if (blockReason != null && chunk.candidates.isEmpty()) {
                        terminated = true
                        emit(
                            GatewayStreamEvent.Failed(
                                GatewayFailure.Http(
                                    httpStatus = 400,
                                    providerCode = blockReason,
                                    userMessage = "Gemini blocked this prompt ($blockReason).",
                                ),
                            ),
                        )
                        return@readFrames false
                    }

                    sawAnyChunk = true
                    chunk.usageMetadata?.toGatewayUsage()?.let { usage ->
                        latestUsage = usage
                        emit(GatewayStreamEvent.Usage(usage))
                    }

                    val candidate = chunk.candidates.firstOrNull()
                    if (candidate != null) {
                        val parts = candidate.content?.parts.orEmpty()
                        for (part in parts) {
                            if (part.thought == true) continue
                            val text = part.text
                            if (!text.isNullOrEmpty()) {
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
                                    return@readFrames false
                                }
                                accumulatedDeltaBytes += deltaBytes
                                emit(GatewayStreamEvent.Delta(text))
                            }
                        }
                        candidate.finishReason?.takeIf { it.isNotBlank() }?.let { reason ->
                            lastFinishReason = reason
                        }
                    }
                    true
                }
            }
        }
    }
}
