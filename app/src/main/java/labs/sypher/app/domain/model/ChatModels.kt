package labs.sypher.app.domain.model

enum class ChatRole {
    USER_DRAFT,
    SYSTEM_NOTICE,
}

data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val content: String,
    val statusLabel: String,
    val timestampEpochMs: Long,
)

data class PromptStarter(
    val id: String,
    val label: String,
    val prompt: String,
)

sealed interface ChatProviderAvailability {
    data class Unavailable(
        val headline: String,
        val explanation: String,
        val configuredDraftCount: Int,
    ) : ChatProviderAvailability
}

sealed interface ChatDispatchResult {
    data class ValidationError(val message: String) : ChatDispatchResult
    data class ProviderUnavailable(
        val userDraftMessage: ChatMessage,
        val noticeMessage: ChatMessage,
    ) : ChatDispatchResult
}

data class GatewayChatRequest(
    val requestId: String,
    val prompt: String,
    val systemDirective: String? = null,
)

sealed interface GatewayChatResponse {
    data class Unavailable(val reason: String) : GatewayChatResponse
}
