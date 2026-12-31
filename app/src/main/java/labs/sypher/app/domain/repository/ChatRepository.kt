package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatProviderAvailability
import labs.sypher.app.domain.model.PromptStarter

interface ChatRepository {
    val availability: Flow<ChatProviderAvailability>
    val messages: Flow<List<ChatMessage>>

    fun promptStarters(): List<PromptStarter>

    suspend fun dispatchPrompt(rawPrompt: String): ChatDispatchResult

    suspend fun clearSession()
}
