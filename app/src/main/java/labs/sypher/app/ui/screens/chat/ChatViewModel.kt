package labs.sypher.app.ui.screens.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalModelAvailability
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.domain.repository.SypherCloudRepository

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
    val cloudAuthState: CloudAuthState = CloudAuthState.Guest(),
    val cloudCatalogState: CloudCatalogState = CloudCatalogState.Unconfigured,
    val cloudModels: List<ModelDescriptor> = emptyList(),
    val savedConversations: List<CloudConversationSummary> = emptyList(),
    val hasMoreConversations: Boolean = false,
    val activeConversationId: String? = null,
    val activeConversationTitle: String? = null,
    val hasMoreOlderMessages: Boolean = false,
    val isConversationsLoading: Boolean = false,
    val isMessagesLoading: Boolean = false,
    val conversationError: String? = null,
    val showChatsDrawer: Boolean = false,
    val isGuestBannerDismissed: Boolean = false,
    val localAvailability: LocalModelAvailability = LocalModelAvailability.NotInstalled,
) {
    val canSend: Boolean
        get() = (activeSelection is ActiveChatSelection.Ready || activeSelection is ActiveChatSelection.CloudReady) &&
            !isStreaming
}

class ChatViewModel(
    private val chatRepository: ChatRepository,
    connectionRepository: ConnectionRepository,
    private val preferencesRepository: PreferencesRepository,
    private val sypherCloudRepository: SypherCloudRepository? = null,
    private val localModelRepository: LocalModelRepository? = null,
) : ViewModel() {

    private val composerText = MutableStateFlow("")
    private val validationError = MutableStateFlow<String?>(null)
    private val showModelPicker = MutableStateFlow(false)
    private val showChatsDrawer = MutableStateFlow(false)
    private val starters = chatRepository.promptStarters()

    private data class LocalUiFlags(
        val text: String,
        val error: String?,
        val picker: Boolean,
        val drawer: Boolean,
    )

    private data class CloudSnapshot(
        val authState: CloudAuthState = CloudAuthState.Guest(),
        val cloudCatalogState: CloudCatalogState = CloudCatalogState.Unconfigured,
        val cloudModels: List<ModelDescriptor> = emptyList(),
        val savedConversations: List<CloudConversationSummary> = emptyList(),
        val hasMoreConversations: Boolean = false,
        val activeConversationId: String? = null,
        val activeConversationTitle: String? = null,
        val hasMoreOlderMessages: Boolean = false,
        val isConversationsLoading: Boolean = false,
        val isMessagesLoading: Boolean = false,
        val conversationError: String? = null,
        val isGuestBannerDismissed: Boolean = false,
    )

    private val localUiFlags = combine(
        composerText,
        validationError,
        showModelPicker,
        showChatsDrawer,
    ) { text, error, picker, drawer ->
        LocalUiFlags(text, error, picker, drawer)
    }

    private val cloudSnapshotFlow = if (sypherCloudRepository == null) {
        flowOf(CloudSnapshot())
    } else {
        combine(
            combine(
                sypherCloudRepository.authState,
                sypherCloudRepository.cloudCatalogState,
                sypherCloudRepository.savedConversations,
                sypherCloudRepository.hasMoreConversations,
                sypherCloudRepository.activeConversationId,
            ) { auth, catalogState, convs, hasMoreConvs, activeId ->
                CloudSnapshot(
                    authState = auth,
                    cloudCatalogState = catalogState,
                    cloudModels = (catalogState as? CloudCatalogState.Ready)?.models.orEmpty(),
                    savedConversations = convs,
                    hasMoreConversations = hasMoreConvs,
                    activeConversationId = activeId,
                )
            },
            combine(
                sypherCloudRepository.activeConversationTitle,
                sypherCloudRepository.hasMoreOlderMessages,
                sypherCloudRepository.isConversationsLoading,
                sypherCloudRepository.isMessagesLoading,
                combine(
                    sypherCloudRepository.conversationError,
                    sypherCloudRepository.isGuestBannerDismissed,
                ) { err, dismissed -> err to dismissed },
            ) { title, hasMoreMsgs, convLoading, msgLoading, (err, dismissed) ->
                CloudExtraFlags(title, hasMoreMsgs, convLoading, msgLoading, err, dismissed)
            },
        ) { base, extra ->
            base.copy(
                activeConversationTitle = extra.title,
                hasMoreOlderMessages = extra.hasMoreMsgs,
                isConversationsLoading = extra.convLoading,
                isMessagesLoading = extra.msgLoading,
                conversationError = extra.err,
                isGuestBannerDismissed = extra.dismissed,
            )
        }
    }

    private data class CloudExtraFlags(
        val title: String?,
        val hasMoreMsgs: Boolean,
        val convLoading: Boolean,
        val msgLoading: Boolean,
        val err: String?,
        val dismissed: Boolean,
    )

    private val localAvailabilityFlow = if (localModelRepository == null) {
        flowOf<LocalModelAvailability>(LocalModelAvailability.NotInstalled)
    } else {
        combine(
            combine(
                localModelRepository.installedModels,
                localModelRepository.corruptedModels,
                localModelRepository.transferStates,
            ) { installed, corrupted, transfers -> Triple(installed, corrupted, transfers) },
            combine(
                localModelRepository.runtimeBackend,
                localModelRepository.engineStatus,
                preferencesRepository.preferences,
            ) { backend, engineStatus, prefs -> Triple(backend, engineStatus, prefs) },
        ) { (installed, corrupted, transfers), (backend, engineStatus, prefs) ->
            CuratedLocalModels.resolveAvailability(
                hardware = localModelRepository.hardwareProfile(),
                installedModels = installed,
                selectedModelId = prefs.activeModelId,
                preferredBackend = backend,
                transferStates = transfers,
                engineStatus = engineStatus,
                corruptedModels = corrupted,
            )
        }
    }

    val uiState: StateFlow<ChatUiState> = combine(
        chatRepository.activeSelection,
        connectionRepository.connections,
        chatRepository.messages,
        chatRepository.isStreaming,
        combine(localUiFlags, cloudSnapshotFlow, localAvailabilityFlow) { local, cloud, localAvail ->
            Triple(local, cloud, localAvail)
        },
    ) { selection, connections, messages, streaming, (local, cloud, localAvail) ->
        ChatUiState(
            activeSelection = selection,
            verifiedConnections = connections.filter { it.isVerified && it.discoveredModels.isNotEmpty() },
            messages = messages,
            composerText = local.text,
            validationError = local.error,
            starters = starters,
            isStreaming = streaming,
            showModelPicker = local.picker,
            cloudAuthState = cloud.authState,
            cloudCatalogState = cloud.cloudCatalogState,
            cloudModels = cloud.cloudModels,
            savedConversations = cloud.savedConversations,
            hasMoreConversations = cloud.hasMoreConversations,
            activeConversationId = cloud.activeConversationId,
            activeConversationTitle = cloud.activeConversationTitle,
            hasMoreOlderMessages = cloud.hasMoreOlderMessages,
            isConversationsLoading = cloud.isConversationsLoading,
            isMessagesLoading = cloud.isMessagesLoading,
            conversationError = cloud.conversationError,
            showChatsDrawer = local.drawer,
            isGuestBannerDismissed = cloud.isGuestBannerDismissed,
            localAvailability = localAvail,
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

    fun selectCloudModel(modelId: String) {
        showModelPicker.value = false
        viewModelScope.launch {
            if (sypherCloudRepository != null) {
                sypherCloudRepository.selectCloudModel(modelId)
            } else {
                preferencesRepository.setActiveSelection(
                    connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                    modelId = modelId,
                )
            }
            validationError.value = null
        }
    }

    fun openChatsDrawer() {
        showChatsDrawer.value = true
        viewModelScope.launch {
            if (sypherCloudRepository?.authState?.value is CloudAuthState.SignedIn) {
                sypherCloudRepository.loadConversations(refresh = true)
            }
        }
    }

    fun dismissChatsDrawer() {
        showChatsDrawer.value = false
    }

    fun startNewConversation() {
        showChatsDrawer.value = false
        viewModelScope.launch {
            if (sypherCloudRepository != null) {
                sypherCloudRepository.startNewConversation()
            } else {
                chatRepository.clearSession()
            }
            validationError.value = null
        }
    }

    fun openConversation(conversationId: String) {
        showChatsDrawer.value = false
        viewModelScope.launch {
            sypherCloudRepository?.openConversation(conversationId)
            validationError.value = null
        }
    }

    fun loadMoreConversations() {
        viewModelScope.launch {
            sypherCloudRepository?.loadMoreConversations()
        }
    }

    fun loadOlderMessages() {
        viewModelScope.launch {
            sypherCloudRepository?.loadOlderMessages()
        }
    }

    fun renameConversation(conversationId: String, newTitle: String) {
        viewModelScope.launch {
            sypherCloudRepository?.renameConversation(conversationId, newTitle)
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            sypherCloudRepository?.deleteConversation(conversationId)
        }
    }

    fun dismissGuestBanner() {
        sypherCloudRepository?.dismissGuestBanner()
    }

    fun dismissAuthNotice() {
        sypherCloudRepository?.dismissAuthNotice()
    }

    fun dismissConversationError() {
        sypherCloudRepository?.dismissConversationError()
    }

    fun retryCloudCatalog() {
        viewModelScope.launch {
            sypherCloudRepository?.refreshModels(force = true)
        }
    }

    fun warmupLocalModel() {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            val ready = uiState.value.activeSelection as? ActiveChatSelection.Ready
            val targetId = if (ready?.connection?.kind == ProviderKind.LOCAL_INFERENCE) {
                ready.model.id
            } else {
                (uiState.value.localAvailability as? LocalModelAvailability.InitializationFailed)?.model?.id
                    ?: (uiState.value.localAvailability as? LocalModelAvailability.Ready)?.model?.id
            }
            val result = repo.warmupModel(targetId)
            result.onFailure { err ->
                validationError.value = err.message ?: "Failed to initialize local model."
            }.onSuccess {
                validationError.value = null
            }
        }
    }

    fun unloadLocalModel() {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            repo.unloadActiveModel()
        }
    }
}
