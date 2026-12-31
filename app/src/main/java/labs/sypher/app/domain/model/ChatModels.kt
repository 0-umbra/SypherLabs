package labs.sypher.app.domain.model

enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM_NOTICE,
    ERROR,
}

enum class ChatMessageStatus(val label: String) {
    COMPLETED("Completed"),
    STREAMING("Streaming..."),
    FAILED("Failed"),
    CANCELLED("Cancelled"),
    DRAFT("Draft"),
}

data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val content: String,
    val status: ChatMessageStatus = ChatMessageStatus.COMPLETED,
    val statusLabel: String,
    val timestampEpochMs: Long,
    val modelId: String? = null,
    val connectionId: String? = null,
    val errorDetail: String? = null,
    val retryable: Boolean = false,
)

data class PromptStarter(
    val id: String,
    val label: String,
    val prompt: String,
)

sealed interface ActiveChatSelection {
    data class Ready(
        val connection: ProviderConnectionProfile,
        val model: ModelDescriptor,
    ) : ActiveChatSelection

    data class Unavailable(
        val headline: String,
        val explanation: String,
        val configuredDraftCount: Int,
        val verifiedCount: Int,
    ) : ActiveChatSelection
}

sealed interface ChatDispatchResult {
    data class Started(
        val userMessageId: String,
        val assistantMessageId: String,
    ) : ChatDispatchResult

    data class ValidationError(val message: String) : ChatDispatchResult

    data class ProviderUnavailable(
        val headline: String,
        val explanation: String,
    ) : ChatDispatchResult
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

data class GatewayChatRequest(
    val requestId: String,
    val modelId: String,
    val messages: List<GatewayChatMessage>,
    val systemDirective: String? = null,
    val temperature: Double? = null,
    val stream: Boolean = true,
)

sealed interface GatewayStreamEvent {
    data class Started(val modelId: String) : GatewayStreamEvent
    data class Delta(val text: String) : GatewayStreamEvent
    data class Completed(val finishReason: String? = null) : GatewayStreamEvent
    data class Failed(val failure: GatewayFailure) : GatewayStreamEvent
}

sealed interface GatewayChatResponse {
    data class Completed(
        val content: String,
        val finishReason: String? = null,
    ) : GatewayChatResponse

    data class Failed(val failure: GatewayFailure) : GatewayChatResponse

    data class Unavailable(val reason: String) : GatewayChatResponse
}
