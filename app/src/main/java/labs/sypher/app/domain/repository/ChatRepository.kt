package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.PromptStarter

interface ChatRepository {
    val activeSelection: Flow<ActiveChatSelection>
    val messages: Flow<List<ChatMessage>>
    val isStreaming: Flow<Boolean>

    fun promptStarters(): List<PromptStarter>

    suspend fun sendMessage(
        rawPrompt: String,
        systemDirective: String? = null,
    ): ChatDispatchResult

    suspend fun cancelActiveResponse()

    suspend fun retryLastTurn(): ChatDispatchResult

    suspend fun clearSession()
}
