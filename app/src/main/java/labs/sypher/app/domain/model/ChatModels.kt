package labs.sypher.app.domain.model

enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM_NOTICE,
    ERROR,
}

enum class ChatMessageStatus {
    STREAMING,
    COMPLETED,
    CANCELLED,
    FAILED,
}

enum class GatewayMessageRole(val wireValue: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

data class GatewayChatMessage(
    val role: GatewayMessageRole,
    val content: String,
)

data class GatewayUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
) {
    val resolvedTotalTokens: Int?
        get() = totalTokens ?: if (inputTokens != null && outputTokens != null) {
            inputTokens + outputTokens
        } else {
            null
        }
}

data class GatewayChatRequest(
    val requestId: String,
    val modelId: String,
    val messages: List<GatewayChatMessage>,
    val systemDirective: String? = null,
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    val stream: Boolean = true,
)

sealed interface GatewayStreamEvent {
    data class Started(val modelId: String) : GatewayStreamEvent
    data class Delta(val text: String) : GatewayStreamEvent
    data class Usage(val usage: GatewayUsage) : GatewayStreamEvent
    data class Completed(
        val finishReason: String? = null,
        val usage: GatewayUsage? = null,
        val sourceId: String? = null,
        val billingTier: BillingTier = BillingTier.UNKNOWN,
        val upstreamModelId: String? = null,
        val fallbackUsed: Boolean = false,
        val finalText: String? = null,
    ) : GatewayStreamEvent

    data class Failed(val failure: GatewayFailure) : GatewayStreamEvent
}

sealed interface GatewayChatResponse {
    data class Completed(
        val content: String,
        val finishReason: String? = null,
        val usage: GatewayUsage? = null,
    ) : GatewayChatResponse

    data class Failed(val failure: GatewayFailure) : GatewayChatResponse

    data class Unavailable(val reason: String) : GatewayChatResponse
}

data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val content: String,
    val status: ChatMessageStatus,
    val statusLabel: String,
    val timestampEpochMs: Long,
    val modelId: String? = null,
    val connectionId: String? = null,
    val errorDetail: String? = null,
    val retryable: Boolean = false,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val sourceId: String? = null,
    val billingTier: BillingTier = BillingTier.UNKNOWN,
    val upstreamModelId: String? = null,
    val fallbackUsed: Boolean = false,
) {
    val hasUsageMetadata: Boolean
        get() = inputTokens != null || outputTokens != null || totalTokens != null

    fun formattedUsageSummary(): String? {
        if (!hasUsageMetadata) return null
        val parts = buildList {
            inputTokens?.let { add("$it in") }
            outputTokens?.let { add("$it out") }
            val total = totalTokens ?: if (inputTokens != null && outputTokens != null) {
                inputTokens + outputTokens
            } else {
                null
            }
            total?.let { add("$it tok") }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}

data class PromptStarter(
    val id: String,
    val label: String,
    val prompt: String,
)

enum class ChatUnavailableReason {
    UNSPECIFIED,
    LOCAL_DOWNLOADING,
    LOCAL_INITIALIZING,
    LOCAL_INIT_FAILED,
    LOCAL_CORRUPTED,
    LOCAL_DEVICE_UNAVAILABLE,
    CLOUD_UNAVAILABLE,
    NO_ACTIVE_PROVIDER,
}

sealed interface ActiveChatSelection {
    data class Ready(
        val connection: ProviderConnectionProfile,
        val model: ModelDescriptor,
    ) : ActiveChatSelection

    data class CloudReady(
        val model: ModelDescriptor,
        val modeLabel: String,
    ) : ActiveChatSelection

    data class Unavailable(
        val headline: String,
        val explanation: String,
        val configuredDraftCount: Int,
        val verifiedCount: Int,
        val reason: ChatUnavailableReason = ChatUnavailableReason.UNSPECIFIED,
        val transferProgress: LocalModelTransferState? = null,
    ) : ActiveChatSelection
}

sealed interface ChatDispatchResult {
    data class Started(
        val userMessageId: String,
        val assistantMessageId: String,
    ) : ChatDispatchResult

    data class ProviderUnavailable(
        val headline: String,
        val explanation: String,
    ) : ChatDispatchResult

    data class ValidationError(val message: String) : ChatDispatchResult
}
