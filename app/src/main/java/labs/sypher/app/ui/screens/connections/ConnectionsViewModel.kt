package labs.sypher.app.ui.screens.connections

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.PreferencesRepository

data class ConnectionEditorState(
    val editingId: String? = null,
    val displayName: String = "",
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    val baseUrl: String = "",
    val authScheme: AuthScheme = AuthScheme.BEARER_KEYSTORE,
    val notes: String = "",
    val errors: List<String> = emptyList(),
)

data class ConnectionsUiState(
    val connections: List<ProviderConnectionProfile> = emptyList(),
    val descriptors: List<ProviderDescriptor> = emptyList(),
    val vaultPosture: CredentialVaultPosture,
    val showTechnicalDetails: Boolean = true,
    val probingIds: Set<String> = emptySet(),
    val probeResults: Map<String, GatewayProbeResult> = emptyMap(),
    val editor: ConnectionEditorState? = null,
    val pendingDelete: ProviderConnectionProfile? = null,
)

class ConnectionsViewModel(
    private val connectionRepository: ConnectionRepository,
    gatewayRegistry: ProviderGatewayRegistry,
    credentialVault: CredentialVault,
    preferencesRepository: PreferencesRepository,
) : ViewModel() {

    private val descriptors = gatewayRegistry.listDescriptors()
    private val vaultPosture = credentialVault.posture()

    private val probingIds = MutableStateFlow<Set<String>>(emptySet())
    private val probeResults = MutableStateFlow<Map<String, GatewayProbeResult>>(emptyMap())
    private val editorState = MutableStateFlow<ConnectionEditorState?>(null)
    private val pendingDelete = MutableStateFlow<ProviderConnectionProfile?>(null)

    private val modalState = combine(
        editorState,
        pendingDelete,
    ) { editor, deleteTarget ->
        editor to deleteTarget
    }

    val uiState: StateFlow<ConnectionsUiState> = combine(
        connectionRepository.connections,
        preferencesRepository.preferences,
        probingIds,
        probeResults,
        modalState,
    ) { connections, prefs, probing, results, modals ->
        ConnectionsUiState(
            connections = connections,
            descriptors = descriptors,
            vaultPosture = vaultPosture,
            showTechnicalDetails = prefs.showTechnicalDetails,
            probingIds = probing,
            probeResults = results,
            editor = modals.first,
            pendingDelete = modals.second,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ConnectionsUiState(
            descriptors = descriptors,
            vaultPosture = vaultPosture,
        ),
    )

    fun openNewConnection(kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE) {
        val defaultAuth = if (kind == ProviderKind.LOCAL_INFERENCE) {
            AuthScheme.NONE_LOCAL
        } else {
            AuthScheme.BEARER_KEYSTORE
        }
        editorState.value = ConnectionEditorState(
            kind = kind,
            authScheme = defaultAuth,
        )
    }

    fun openEditConnection(profile: ProviderConnectionProfile) {
        editorState.value = ConnectionEditorState(
            editingId = profile.id,
            displayName = profile.displayName,
            kind = profile.kind,
            baseUrl = profile.baseUrl,
            authScheme = profile.authScheme,
            notes = profile.notes,
        )
    }

    fun dismissEditor() {
        editorState.value = null
    }

    fun updateEditor(transform: (ConnectionEditorState) -> ConnectionEditorState) {
        editorState.value = editorState.value?.let(transform)?.copy(errors = emptyList())
    }

    fun selectKindInEditor(kind: ProviderKind) {
        editorState.value = editorState.value?.let { current ->
            val adjustedAuth = if (kind == ProviderKind.LOCAL_INFERENCE) {
                AuthScheme.NONE_LOCAL
            } else if (current.authScheme == AuthScheme.NONE_LOCAL && kind == ProviderKind.CLOUD_API) {
                AuthScheme.BEARER_KEYSTORE
            } else {
                current.authScheme
            }
            val adjustedUrl = if (kind == ProviderKind.LOCAL_INFERENCE && current.baseUrl.isBlank()) {
                kind.defaultEndpointExample
            } else {
                current.baseUrl
            }
            current.copy(
                kind = kind,
                authScheme = adjustedAuth,
                baseUrl = adjustedUrl,
                errors = emptyList(),
            )
        }
    }

    fun fillExampleUrl() {
        editorState.value = editorState.value?.let { current ->
            current.copy(
                baseUrl = current.kind.defaultEndpointExample,
                errors = emptyList(),
            )
        }
    }

    fun saveEditor() {
        val current = editorState.value ?: return
        viewModelScope.launch {
            val result = connectionRepository.saveConnection(
                ProviderConnectionDraft(
                    id = current.editingId,
                    displayName = current.displayName,
                    kind = current.kind,
                    baseUrl = current.baseUrl,
                    authScheme = current.authScheme,
                    notes = current.notes,
                ),
            )
            when (result) {
                is ConnectionMutationResult.Saved -> {
                    editorState.value = null
                    probeResults.update { it - result.profile.id }
                }
                is ConnectionMutationResult.ValidationError -> {
                    editorState.value = current.copy(errors = result.errors)
                }
            }
        }
    }

    fun probeConnection(id: String) {
        if (id in probingIds.value) return
        viewModelScope.launch {
            probingIds.update { it + id }
            try {
                val result = connectionRepository.probeConnection(id)
                probeResults.update { it + (id to result) }
            } finally {
                probingIds.update { it - id }
            }
        }
    }

    fun requestDelete(profile: ProviderConnectionProfile) {
        pendingDelete.value = profile
    }

    fun dismissDelete() {
        pendingDelete.value = null
    }

    fun confirmDelete() {
        val target = pendingDelete.value ?: return
        pendingDelete.value = null
        viewModelScope.launch {
            connectionRepository.deleteConnection(target.id)
            probeResults.update { it - target.id }
        }
    }
}
