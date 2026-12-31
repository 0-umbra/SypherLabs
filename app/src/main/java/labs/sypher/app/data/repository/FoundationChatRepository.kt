package labs.sypher.app.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatProviderAvailability
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import java.util.UUID

class FoundationChatRepository(
    connectionRepository: ConnectionRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ChatRepository {

    private val sessionMessages = MutableStateFlow<List<ChatMessage>>(emptyList())

    override val messages: Flow<List<ChatMessage>> = sessionMessages.asStateFlow()

    override val availability: Flow<ChatProviderAvailability> =
        connectionRepository.connections.map { profiles ->
            val draftCount = profiles.size
            val explanation = if (draftCount == 0) {
                "No AI provider is connected. Configure a provider endpoint draft in Connections; live streaming inference and Keystore credentials arrive in Phase 2."
            } else {
                "$draftCount endpoint draft${if (draftCount == 1) "" else "s"} saved, but live gateway inference is not enabled in v0.1.0."
            }
            ChatProviderAvailability.Unavailable(
                headline = "Provider Unavailable",
                explanation = explanation,
                configuredDraftCount = draftCount,
            )
        }

    override fun promptStarters(): List<PromptStarter> = listOf(
        PromptStarter(
            id = "starter-arch",
            label = "Gateway Checklist",
            prompt = "Outline the security checklist before enabling an OpenAI-compatible provider endpoint.",
        ),
        PromptStarter(
            id = "starter-eval",
            label = "Compare Models",
            prompt = "Define latency, reasoning, and cost criteria for comparing two inference endpoints.",
        ),
        PromptStarter(
            id = "starter-agent",
            label = "Workflow Spec",
            prompt = "Draft a structured specification for a read-only code review agent workflow.",
        ),
    )

    override suspend fun dispatchPrompt(rawPrompt: String): ChatDispatchResult {
        val trimmed = rawPrompt.trim()
        if (trimmed.isEmpty()) {
            return ChatDispatchResult.ValidationError("Enter a prompt message before sending.")
        }
        val now = clock()
        val userDraft = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER_DRAFT,
            content = trimmed,
            statusLabel = "Draft · Not Sent",
            timestampEpochMs = now,
        )
        val systemNotice = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.SYSTEM_NOTICE,
            content = "Dispatch blocked: no verified AI provider is connected. Sypher Labs v0.1.0 does not fabricate responses. Connect a live provider gateway in Phase 2 to execute prompts.",
            statusLabel = "Provider Unavailable",
            timestampEpochMs = now + 1,
        )
        sessionMessages.update { current -> current + userDraft + systemNotice }
        return ChatDispatchResult.ProviderUnavailable(
            userDraftMessage = userDraft,
            noticeMessage = systemNotice,
        )
    }

    override suspend fun clearSession() {
        sessionMessages.value = emptyList()
    }
}
