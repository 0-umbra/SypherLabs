package labs.sypher.app.ui.screens.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatProviderAvailability
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.repository.ChatRepository

data class ChatUiState(
    val availability: ChatProviderAvailability = ChatProviderAvailability.Unavailable(
        headline = "Provider Unavailable",
        explanation = "Checking provider status...",
        configuredDraftCount = 0,
    ),
    val messages: List<ChatMessage> = emptyList(),
    val composerText: String = "",
    val validationError: String? = null,
    val starters: List<PromptStarter> = emptyList(),
    val isSending: Boolean = false,
)

class ChatViewModel(
    private val chatRepository: ChatRepository,
) : ViewModel() {

    private val composerText = MutableStateFlow("")
    private val validationError = MutableStateFlow<String?>(null)
    private val isSending = MutableStateFlow(false)
    private val starters = chatRepository.promptStarters()

    val uiState: StateFlow<ChatUiState> = combine(
        chatRepository.availability,
        chatRepository.messages,
        composerText,
        validationError,
        isSending,
    ) { availability, messages, text, error, sending ->
        ChatUiState(
            availability = availability,
            messages = messages,
            composerText = text,
            validationError = error,
            starters = starters,
            isSending = sending,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ChatUiState(starters = starters),
    )

    fun onComposerTextChange(text: String) {
        composerText.value = text
        if (validationError.value != null && text.isNotBlank()) {
            validationError.value = null
        }
    }

    fun applyStarter(starter: PromptStarter) {
        composerText.value = starter.prompt
        validationError.value = null
    }

    fun sendPrompt() {
        if (isSending.value) return
        val currentText = composerText.value
        viewModelScope.launch {
            isSending.value = true
            try {
                when (val result = chatRepository.dispatchPrompt(currentText)) {
                    is ChatDispatchResult.ValidationError -> {
                        validationError.value = result.message
                    }
                    is ChatDispatchResult.ProviderUnavailable -> {
                        composerText.value = ""
                        validationError.value = null
                    }
                }
            } finally {
                isSending.value = false
            }
        }
    }

    fun clearSession() {
        viewModelScope.launch {
            chatRepository.clearSession()
            validationError.value = null
        }
    }
}
