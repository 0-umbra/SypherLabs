package labs.sypher.app.data.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val OpenAiJson: Json = ProviderWireJson

@Serializable
internal data class OpenAiModelsResponse(
    val `object`: String? = null,
    val data: List<OpenAiModelItem>? = null,
)

@Serializable
internal data class OpenAiModelArchitectureDto(
    @SerialName("input_modalities") val inputModalities: List<String>? = null,
    @SerialName("output_modalities") val outputModalities: List<String>? = null,
)

@Serializable
internal data class OpenAiTopProviderDto(
    @SerialName("context_length") val contextLength: Int? = null,
    @SerialName("is_moderated") val isModerated: Boolean? = null,
)

@Serializable
internal data class OpenAiModelItem(
    val id: String? = null,
    val name: String? = null,
    @SerialName("owned_by") val ownedBy: String? = null,
    @SerialName("context_length") val contextLength: Int? = null,
    @SerialName("context_window") val contextWindow: Int? = null,
    @SerialName("max_context_length") val maxContextLength: Int? = null,
    @SerialName("top_provider") val topProvider: OpenAiTopProviderDto? = null,
    val pricing: JsonObject? = null,
    val architecture: OpenAiModelArchitectureDto? = null,
    @SerialName("paid_only") val paidOnly: Boolean? = null,
    val active: Boolean? = null,
) {
    fun pricingFieldsMap(): Map<String, String?>? {
        val raw = pricing ?: return null
        val mapped = LinkedHashMap<String, String?>(raw.size)
        for ((k, element) in raw) {
            when (element) {
                is JsonPrimitive -> {
                    val content = if (element.isString) element.content else element.toString()
                    mapped[k] = if (content == "null") null else content
                }
                else -> return null // Fail closed if pricing contains unexpected nested object/array
            }
        }
        return mapped
    }
}

@Serializable
internal data class OpenAiChatCompletionRequestDto(
    val model: String,
    val messages: List<OpenAiChatMessageDto>,
    val stream: Boolean,
    val temperature: Double? = null,
)

@Serializable
internal data class OpenAiChatMessageDto(
    val role: String,
    val content: String,
)

@Serializable
internal data class OpenAiUsageDto(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
    @SerialName("total_tokens") val totalTokens: Int? = null,
)

@Serializable
internal data class OpenAiChatCompletionResponse(
    val id: String? = null,
    val model: String? = null,
    val choices: List<OpenAiCompletionChoice> = emptyList(),
    val usage: OpenAiUsageDto? = null,
    val error: OpenAiErrorDetail? = null,
)

@Serializable
internal data class OpenAiCompletionChoice(
    val index: Int = 0,
    val message: OpenAiAssistantMessageDto? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
internal data class OpenAiAssistantMessageDto(
    val role: String? = null,
    val content: String? = null,
)

@Serializable
internal data class OpenAiStreamChunk(
    val id: String? = null,
    val model: String? = null,
    val choices: List<OpenAiStreamChoice> = emptyList(),
    val usage: OpenAiUsageDto? = null,
    val error: OpenAiErrorDetail? = null,
)

@Serializable
internal data class OpenAiStreamChoice(
    val index: Int = 0,
    val delta: OpenAiStreamDelta? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
internal data class OpenAiStreamDelta(
    val role: String? = null,
    val content: String? = null,
)

@Serializable
internal data class OpenAiErrorEnvelope(
    val error: OpenAiErrorDetail? = null,
    val message: String? = null,
    val detail: String? = null,
)

@Serializable
internal data class OpenAiErrorDetail(
    val message: String? = null,
    val type: String? = null,
    val code: String? = null,
)

internal object OpenAiErrorParser {

    fun parse(statusCode: Int, rawBody: String?): ParsedOpenAiError {
        val trimmed = rawBody?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val decoded = runCatching {
                OpenAiJson.decodeFromString(OpenAiErrorEnvelope.serializer(), trimmed)
            }.getOrNull()
            val errorDetail = decoded?.error
            val message = errorDetail?.message?.takeIf { it.isNotBlank() }
                ?: decoded?.message?.takeIf { it.isNotBlank() }
                ?: decoded?.detail?.takeIf { it.isNotBlank() }
            if (message != null) {
                return ParsedOpenAiError(
                    message = sanitizeMessage(message),
                    code = errorDetail?.code ?: errorDetail?.type,
                )
            }
        }
        return ParsedOpenAiError(
            message = defaultMessageForStatus(statusCode),
            code = null,
        )
    }

    internal fun sanitizeMessage(message: String): String =
        ProviderErrorSanitizer.sanitize(message)

    private fun defaultMessageForStatus(statusCode: Int): String = when (statusCode) {
        400 -> "Provider rejected the request parameters (HTTP 400)."
        401 -> "Authentication failed (HTTP 401). Check your API credential."
        403 -> "Access denied by provider (HTTP 403). Check credential permissions."
        404 -> "OpenAI-compatible endpoint path not found (HTTP 404). Check your base URL."
        408 -> "Provider request timed out (HTTP 408)."
        422 -> "Provider rejected request payload format (HTTP 422)."
        429 -> "Rate limit reached (HTTP 429). Wait and retry."
        in 500..599 -> "Provider server error (HTTP $statusCode)."
        else -> "Provider returned HTTP $statusCode."
    }
}

internal data class ParsedOpenAiError(
    val message: String,
    val code: String?,
)
