package labs.sypher.app.ui.screens.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.PreferencesRepository

data class ChatUiState(
    val activeSelection: ActiveChatSelection = ActiveChatSelection.Unavailable(
        headline = "Checking Provider",
        explanation = "Loading configured connections...",
        configuredDraftCount = 0,
        verifiedCount = 0,
    ),
    val verifiedConnections: List<ProviderConnectionProfile> = emptyList(),
    val messages: List<ChatMessage> = emptyList(),
    val composerText: String = "",
    val validationError: String? = null,
    val starters: List<PromptStarter> = emptyList(),
    val isStreaming: Boolean = false,
    val showModelPicker: Boolean = false,
) {
    val canSend: Boolean
        get() = activeSelection is ActiveChatSelection.Ready && !isStreaming
}

class ChatViewModel(
    private val chatRepository: ChatRepository,
    connectionRepository: ConnectionRepository,
    private val preferencesRepository: PreferencesRepository,
) : ViewModel() {

    private val composerText = MutableStateFlow("")
    private val validationError = MutableStateFlow<String?>(null)
    private val showModelPicker = MutableStateFlow(false)
    private val starters = chatRepository.promptStarters()

    private val localUiFlags = combine(
        composerText,
        validationError,
        showModelPicker,
    ) { text, error, picker ->
        Triple(text, error, picker)
    }

    val uiState: StateFlow<ChatUiState> = combine(
        chatRepository.activeSelection,
        connectionRepository.connections,
        chatRepository.messages,
        chatRepository.isStreaming,
        localUiFlags,
    ) { selection, connections, messages, streaming, local ->
        ChatUiState(
            activeSelection = selection,
            verifiedConnections = connections.filter { it.isVerified && it.discoveredModels.isNotEmpty() },
            messages = messages,
            composerText = local.first,
            validationError = local.second,
            starters = starters,
            isStreaming = streaming,
            showModelPicker = local.third,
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
        val currentText = composerText.value
        viewModelScope.launch {
            when (val result = chatRepository.sendMessage(currentText)) {
                is ChatDispatchResult.Started -> {
                    composerText.value = ""
                    validationError.value = null
                }
                is ChatDispatchResult.ValidationError -> {
                    validationError.value = result.message
                }
                is ChatDispatchResult.ProviderUnavailable -> {
                    validationError.value = result.explanation
                }
            }
        }
    }

    fun cancelResponse() {
        viewModelScope.launch {
            chatRepository.cancelActiveResponse()
        }
    }

    fun retryLastTurn() {
        viewModelScope.launch {
            when (val result = chatRepository.retryLastTurn()) {
                is ChatDispatchResult.Started -> validationError.value = null
                is ChatDispatchResult.ValidationError -> validationError.value = result.message
                is ChatDispatchResult.ProviderUnavailable -> validationError.value = result.explanation
            }
        }
    }

    fun clearSession() {
        viewModelScope.launch {
            chatRepository.clearSession()
            validationError.value = null
        }
    }

    fun openModelPicker() {
        showModelPicker.value = true
    }

    fun dismissModelPicker() {
        showModelPicker.value = false
    }

    fun selectConnectionAndModel(connectionId: String, modelId: String) {
        showModelPicker.value = false
        viewModelScope.launch {
            preferencesRepository.setActiveSelection(
                connectionId = connectionId,
                modelId = modelId,
            )
            validationError.value = null
        }
    }
}
