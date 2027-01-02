package labs.sypher.app.ui.screens.connections

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import labs.sypher.app.data.oauth.OAuthAuthorizationState
import labs.sypher.app.data.oauth.OAuthStartOutcome
import labs.sypher.app.data.oauth.PollinationsOAuthCoordinator
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.FreeProviderPreset
import labs.sypher.app.domain.model.FreeProviderPresets
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository

data class ConnectionEditorState(
    val editingId: String? = null,
    val displayName: String = "",
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    val baseUrl: String = "",
    val authScheme: AuthScheme = AuthScheme.BEARER_KEYSTORE,
    val customHeaderName: String = "",
    val apiKeyInput: String = "",
    val hasExistingSealedKey: Boolean = false,
    val clearStoredCredential: Boolean = false,
    val notes: String = "",
    val errors: List<String> = emptyList(),
    val presetId: String? = null,
    val billingMode: BillingMode = BillingMode.UNKNOWN,
    val billingTier: BillingTier = BillingTier.UNKNOWN,
    val billingConfidence: BillingConfidence = BillingConfidence.UNKNOWN,
    val oauthMetadata: OAuthConnectionMetadata? = null,
    val oauthClientIdInput: String = "",
)

data class LocalModelsUiState(
    val isAvailable: Boolean = false,
    val curatedCatalog: List<CuratedLocalModelSpec> = emptyList(),
    val installedModels: List<LocalInstalledModel> = emptyList(),
    val corruptedModels: List<CorruptedLocalModel> = emptyList(),
    val transferStates: Map<String, LocalModelTransferState> = emptyMap(),
    val hardwareProfile: DeviceHardwareProfile = DeviceHardwareProfile(),
    val runtimeBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    val engineStatus: LocalEngineStatus = LocalEngineStatus(),
)

data class ConnectionsUiState(
    val connections: List<ProviderConnectionProfile> = emptyList(),
    val descriptors: List<ProviderDescriptor> = emptyList(),
    val vaultPosture: CredentialVaultPosture,
    val activeConnectionId: String? = null,
    val activeModelId: String? = null,
    val showTechnicalDetails: Boolean = true,
    val probingIds: Set<String> = emptySet(),
    val probeResults: Map<String, GatewayProbeResult> = emptyMap(),
    val editor: ConnectionEditorState? = null,
    val pendingDelete: ProviderConnectionProfile? = null,
    val statusNotice: String? = null,
    val freePresets: List<FreeProviderPreset> = FreeProviderPresets.ALL,
    val oauthState: OAuthAuthorizationState = OAuthAuthorizationState.Idle,
    val localModels: LocalModelsUiState = LocalModelsUiState(),
)

class ConnectionsViewModel(
    private val connectionRepository: ConnectionRepository,
    gatewayRegistry: ProviderGatewayRegistry,
    credentialVault: CredentialVault,
    private val preferencesRepository: PreferencesRepository,
    private val oauthCoordinator: PollinationsOAuthCoordinator? = null,
    private val localModelRepository: LocalModelRepository? = null,
) : ViewModel() {

    private val descriptors = gatewayRegistry.listDescriptors()
    private val vaultPosture = credentialVault.posture()

    private val probingIds = MutableStateFlow<Set<String>>(emptySet())
    private val probeResults = MutableStateFlow<Map<String, GatewayProbeResult>>(emptyMap())
    private val editorState = MutableStateFlow<ConnectionEditorState?>(null)
    private val pendingDelete = MutableStateFlow<ProviderConnectionProfile?>(null)
    private val statusNotice = MutableStateFlow<String?>(null)
    private var isSavingEditor = false

    init {
        viewModelScope.launch {
            oauthCoordinator?.resumePendingIfActive()
        }
    }

    private val modalState = combine(
        editorState,
        pendingDelete,
        statusNotice,
        oauthCoordinator?.state ?: flowOf(OAuthAuthorizationState.Idle),
    ) { editor, deleteTarget, notice, oauth ->
        ModalAndOAuthState(editor, deleteTarget, notice, oauth)
    }

    private val localModelsFlow = if (localModelRepository == null) {
        flowOf(LocalModelsUiState())
    } else {
        combine(
            localModelRepository.installedModels,
            localModelRepository.corruptedModels,
            localModelRepository.transferStates,
            localModelRepository.runtimeBackend,
            localModelRepository.engineStatus,
        ) { installed, corrupted, transfers, backend, engineStatus ->
            LocalModelsUiState(
                isAvailable = true,
                curatedCatalog = localModelRepository.curatedCatalog,
                installedModels = installed,
                corruptedModels = corrupted,
                transferStates = transfers,
                hardwareProfile = localModelRepository.hardwareProfile(),
                runtimeBackend = backend,
                engineStatus = engineStatus,
            )
        }
    }

    private val baseConnectionsFlow = combine(
        connectionRepository.connections,
        preferencesRepository.preferences,
        probingIds,
        probeResults,
    ) { connections, prefs, probing, results ->
        BaseConnectionSnapshot(connections, prefs, probing, results)
    }

    val uiState: StateFlow<ConnectionsUiState> = combine(
        baseConnectionsFlow,
        modalState,
        localModelsFlow,
    ) { base, modals, localModels ->
        ConnectionsUiState(
            connections = base.connections,
            descriptors = descriptors,
            vaultPosture = vaultPosture,
            activeConnectionId = base.prefs.activeConnectionId,
            activeModelId = base.prefs.activeModelId,
            showTechnicalDetails = base.prefs.showTechnicalDetails,
            probingIds = base.probingIds,
            probeResults = base.probeResults,
            editor = modals.editor,
            pendingDelete = modals.deleteTarget,
            statusNotice = modals.notice,
            freePresets = FreeProviderPresets.ALL,
            oauthState = modals.oauth,
            localModels = localModels,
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
        val (defaultAuth, defaultHeader, defaultBaseUrl) = defaultsForKind(kind)
        editorState.value = ConnectionEditorState(
            kind = kind,
            baseUrl = defaultBaseUrl,
            authScheme = defaultAuth,
            customHeaderName = defaultHeader,
            billingMode = if (kind == ProviderKind.ANTHROPIC_CLAUDE) BillingMode.ALLOW_PAID else BillingMode.UNKNOWN,
        )
    }

    fun openFreePreset(preset: FreeProviderPreset) {
        editorState.value = ConnectionEditorState(
            displayName = preset.displayName,
            kind = preset.kind,
            baseUrl = preset.baseUrl,
            authScheme = preset.authScheme,
            customHeaderName = preset.customHeaderName,
            notes = preset.restrictionSummary,
            presetId = preset.id.wireId,
            billingMode = preset.billingMode,
            billingTier = preset.billingTier,
            billingConfidence = preset.billingConfidence,
        )
    }

    private fun defaultsForKind(kind: ProviderKind): Triple<AuthScheme, String, String> = when (kind) {
        ProviderKind.ANTHROPIC_CLAUDE -> Triple(
            AuthScheme.CUSTOM_HEADER_KEYSTORE,
            "x-api-key",
            kind.defaultEndpointExample,
        )
        ProviderKind.GOOGLE_GEMINI -> Triple(
            AuthScheme.CUSTOM_HEADER_KEYSTORE,
            "x-goog-api-key",
            kind.defaultEndpointExample,
        )
        ProviderKind.LOCAL_INFERENCE -> Triple(
            AuthScheme.NONE_LOCAL,
            "",
            kind.defaultEndpointExample,
        )
        else -> Triple(
            AuthScheme.BEARER_KEYSTORE,
            "",
            "",
        )
    }

    fun openEditConnection(profile: ProviderConnectionProfile) {
        // Stored credentials are NEVER retrieved back into UI state after sealing.
        editorState.value = ConnectionEditorState(
            editingId = profile.id,
            displayName = profile.displayName,
            kind = profile.kind,
            baseUrl = profile.baseUrl,
            authScheme = profile.authScheme,
            customHeaderName = profile.customHeaderName.orEmpty(),
            apiKeyInput = "",
            hasExistingSealedKey = profile.credentialState == CredentialStorageState.KEYSTORE_SEALED,
            clearStoredCredential = false,
            notes = profile.notes,
            presetId = profile.presetId,
            billingMode = profile.billingMode,
            billingTier = profile.billingTier,
            billingConfidence = profile.billingConfidence,
            oauthMetadata = profile.oauthMetadata,
            oauthClientIdInput = profile.oauthMetadata?.clientId.orEmpty(),
        )
    }

    fun dismissEditor() {
        editorState.value = null
    }

    fun updateEditor(transform: (ConnectionEditorState) -> ConnectionEditorState) {
        editorState.value = editorState.value?.let(transform)?.let { updated ->
            val clearedSecret = if (updated.authScheme == AuthScheme.NONE_LOCAL ||
                updated.authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE ||
                updated.kind == ProviderKind.LOCAL_INFERENCE
            ) {
                ""
            } else {
                updated.apiKeyInput
            }
            updated.copy(
                apiKeyInput = clearedSecret,
                errors = emptyList(),
            )
        }
    }

    fun selectKindInEditor(kind: ProviderKind) {
        editorState.value = editorState.value?.let { current ->
            val autoFilledUrls = setOf(
                ProviderKind.ANTHROPIC_CLAUDE.defaultEndpointExample,
                ProviderKind.GOOGLE_GEMINI.defaultEndpointExample,
                ProviderKind.LOCAL_INFERENCE.defaultEndpointExample,
            )
            val autoFilledHeaders = setOf("x-api-key", "x-goog-api-key")

            val (defaultAuth, defaultHeader, defaultUrl) = defaultsForKind(kind)

            val adjustedAuth = when {
                kind == ProviderKind.LOCAL_INFERENCE -> AuthScheme.NONE_LOCAL
                kind == ProviderKind.ANTHROPIC_CLAUDE || kind == ProviderKind.GOOGLE_GEMINI -> defaultAuth
                current.kind == ProviderKind.ANTHROPIC_CLAUDE || current.kind == ProviderKind.GOOGLE_GEMINI -> AuthScheme.BEARER_KEYSTORE
                current.authScheme == AuthScheme.NONE_LOCAL && kind == ProviderKind.CLOUD_API -> AuthScheme.BEARER_KEYSTORE
                else -> current.authScheme
            }

            val adjustedHeader = when {
                kind == ProviderKind.ANTHROPIC_CLAUDE -> {
                    if (current.customHeaderName.isBlank() || current.customHeaderName in autoFilledHeaders) {
                        defaultHeader
                    } else {
                        current.customHeaderName
                    }
                }
                kind == ProviderKind.GOOGLE_GEMINI -> {
                    if (current.customHeaderName.isBlank() || current.customHeaderName in autoFilledHeaders) {
                        defaultHeader
                    } else {
                        current.customHeaderName
                    }
                }
                adjustedAuth != AuthScheme.CUSTOM_HEADER_KEYSTORE -> {
                    if (current.customHeaderName in autoFilledHeaders) "" else current.customHeaderName
                }
                else -> current.customHeaderName
            }

            val adjustedUrl = when {
                current.baseUrl.isBlank() || current.baseUrl in autoFilledUrls -> defaultUrl
                else -> current.baseUrl
            }

            val adjustedBilling = if (kind == ProviderKind.ANTHROPIC_CLAUDE && current.billingMode == BillingMode.FREE_ONLY) {
                BillingMode.ALLOW_PAID
            } else {
                current.billingMode
            }

            current.copy(
                kind = kind,
                authScheme = adjustedAuth,
                customHeaderName = adjustedHeader,
                baseUrl = adjustedUrl,
                apiKeyInput = if (adjustedAuth == AuthScheme.NONE_LOCAL || adjustedAuth == AuthScheme.OAUTH_PKCE_KEYSTORE) {
                    ""
                } else {
                    current.apiKeyInput
                },
                billingMode = adjustedBilling,
                presetId = null,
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

    fun startPollinationsOAuth(
        existingProfile: ProviderConnectionProfile? = null,
        onLaunchAuthorizeUrl: (String) -> Unit,
    ) {
        val coordinator = oauthCoordinator ?: run {
            statusNotice.value = "Pollinations OAuth coordinator is unavailable in this configuration."
            return
        }
        val editor = editorState.value
        val targetId = existingProfile?.id ?: editor?.editingId
        val targetName = existingProfile?.displayName
            ?: editor?.displayName?.takeIf { it.isNotBlank() }
            ?: FreeProviderPresets.POLLINATIONS_BYOP.displayName
        val clientId = editor?.oauthClientIdInput?.takeIf { it.isNotBlank() }
            ?: existingProfile?.oauthMetadata?.clientId

        viewModelScope.launch {
            if (existingProfile != null && existingProfile.billingMode == BillingMode.FREE_ONLY) {
                openEditConnection(existingProfile)
                editorState.update {
                    it?.copy(
                        errors = listOf(
                            "Pollinations BYOP cannot enforce Quest-only zero-paid-spend access and is excluded from FREE_ONLY mode. Switch Billing Policy to Allow Paid before authorizing.",
                        ),
                    )
                }
                return@launch
            }

            if (editor != null && editor.billingMode == BillingMode.FREE_ONLY) {
                editorState.update {
                    it?.copy(
                        errors = listOf(
                            "Pollinations BYOP is excluded from FREE_ONLY mode. Switch Billing Policy to Allow Paid before authorizing.",
                        ),
                    )
                }
                return@launch
            }

            if (existingProfile == null && editor == null) {
                val defaultMode = preferencesRepository.preferences.first().defaultBillingMode
                if (defaultMode == BillingMode.FREE_ONLY) {
                    val preset = FreeProviderPresets.POLLINATIONS_BYOP
                    editorState.value = ConnectionEditorState(
                        displayName = preset.displayName,
                        kind = preset.kind,
                        baseUrl = preset.baseUrl,
                        authScheme = preset.authScheme,
                        customHeaderName = preset.customHeaderName,
                        notes = preset.restrictionSummary,
                        presetId = preset.id.wireId,
                        billingMode = BillingMode.FREE_ONLY,
                        billingTier = preset.billingTier,
                        billingConfidence = preset.billingConfidence,
                        errors = listOf(
                            "Free-Only Billing Guard is active. Pollinations BYOP can spend paid Pollen and is excluded from FREE_ONLY mode. Select Allow Paid to continue.",
                        ),
                    )
                    return@launch
                }
            }

            when (
                val outcome = coordinator.startDeviceAuthorization(
                    existingConnectionId = targetId,
                    displayName = targetName,
                    clientIdOverride = clientId,
                )
            ) {
                is OAuthStartOutcome.Ready -> {
                    editorState.value = null
                    onLaunchAuthorizeUrl(outcome.verificationUriComplete)
                }
                is OAuthStartOutcome.Error -> {
                    if (editorState.value != null) {
                        editorState.update { it?.copy(errors = listOf(outcome.message)) }
                    } else {
                        statusNotice.value = outcome.message
                    }
                }
            }
        }
    }

    fun cancelOAuth() {
        val coordinator = oauthCoordinator ?: return
        viewModelScope.launch {
            coordinator.cancelAuthorization()
        }
    }

    fun dismissOAuthState() {
        oauthCoordinator?.dismissState()
    }

    fun saveEditor() {
        if (isSavingEditor) return
        val current = editorState.value ?: return
        isSavingEditor = true
        val secretChars = if (current.apiKeyInput.isNotBlank() &&
            !current.clearStoredCredential &&
            current.authScheme != AuthScheme.NONE_LOCAL &&
            current.authScheme != AuthScheme.OAUTH_PKCE_KEYSTORE &&
            current.kind != ProviderKind.LOCAL_INFERENCE
        ) {
            current.apiKeyInput.toCharArray()
        } else {
            null
        }
        viewModelScope.launch {
            try {
                val result = connectionRepository.saveConnection(
                    draft = ProviderConnectionDraft(
                        id = current.editingId,
                        displayName = current.displayName,
                        kind = current.kind,
                        baseUrl = current.baseUrl,
                        authScheme = current.authScheme,
                        customHeaderName = current.customHeaderName,
                        notes = current.notes,
                        presetId = current.presetId,
                        billingMode = current.billingMode,
                        billingTier = current.billingTier,
                        billingConfidence = current.billingConfidence,
                        oauthMetadata = current.oauthMetadata,
                    ),
                    apiKey = secretChars,
                    clearStoredCredential = current.clearStoredCredential,
                )
                when (result) {
                    is ConnectionMutationResult.Saved -> {
                        editorState.value = null
                        probeResults.update { it - result.profile.id }
                        if (result.warnings.isNotEmpty()) {
                            statusNotice.value = result.warnings.joinToString(" ")
                        } else {
                            statusNotice.value = "Connection \"${result.profile.displayName}\" saved. Run Test Connection to verify."
                        }
                    }
                    is ConnectionMutationResult.ValidationError -> {
                        editorState.update { it?.copy(errors = result.errors) }
                    }
                }
            } finally {
                isSavingEditor = false
                secretChars?.fill('\u0000')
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
                if (result is GatewayProbeResult.Verified) {
                    val prefs = preferencesRepository.preferences.first()
                    if (prefs.activeConnectionId == null || prefs.activeConnectionId == id) {
                        val currentModel = prefs.activeModelId
                        val chosenModel = result.models.firstOrNull { it.id == currentModel }?.id
                            ?: result.models.firstOrNull()?.id
                        preferencesRepository.setActiveSelection(
                            connectionId = id,
                            modelId = chosenModel,
                        )
                    }
                }
            } finally {
                probingIds.update { it - id }
            }
        }
    }

    fun setActiveConnection(profile: ProviderConnectionProfile) {
        if (!profile.isVerified || profile.isAuthExpired()) return
        val probeBlock = FreeBillingPolicy.assertProbeAllowed(profile)
        if (probeBlock != null) {
            statusNotice.value = probeBlock.userMessage
            return
        }
        viewModelScope.launch {
            val prefs = preferencesRepository.preferences.first()
            val chosenModel = profile.discoveredModels.firstOrNull { it.id == prefs.activeModelId }?.id
                ?: profile.discoveredModels.firstOrNull()?.id
            preferencesRepository.setActiveSelection(
                connectionId = profile.id,
                modelId = chosenModel,
            )
            statusNotice.value = if (chosenModel != null) {
                "Active connection set to \"${profile.displayName}\" ($chosenModel)."
            } else {
                "Active connection set to \"${profile.displayName}\"."
            }
        }
    }

    fun clearStoredCredential(id: String) {
        viewModelScope.launch {
            connectionRepository.clearCredential(id)
            probeResults.update { it - id }
            statusNotice.value = "Stored Keystore credential revoked for this connection."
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
            val prefs = preferencesRepository.preferences.first()
            if (prefs.activeConnectionId == target.id) {
                preferencesRepository.setActiveSelection(connectionId = null, modelId = null)
            }
            connectionRepository.deleteConnection(target.id)
            probeResults.update { it - target.id }
        }
    }

    fun dismissNotice() {
        statusNotice.value = null
    }

    fun downloadCuratedLocalModel(spec: CuratedLocalModelSpec) {
        val repo = localModelRepository ?: return
        repo.startDownload(spec)
    }

    fun cancelLocalDownload(modelId: String, discardPartial: Boolean = false) {
        localModelRepository?.cancelDownload(modelId, discardPartial)
    }

    fun importLocalModelUri(
        uri: Uri,
        displayNameOverride: String? = null,
        promptFormat: LocalPromptFormat? = null,
    ) {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            val result = repo.importLocalModelFile(uri, displayNameOverride, promptFormat)
            result.onSuccess { imported ->
                statusNotice.value = "Imported local model \"${imported.displayName}\" (${imported.promptFormat.label} · ${imported.trustState.label})."
            }.onFailure { err ->
                statusNotice.value = err.message ?: "Failed to import .litertlm file."
            }
        }
    }

    fun deleteInstalledLocalModel(modelId: String) {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            repo.deleteInstalledModel(modelId)
            statusNotice.value = "Removed on-device model from local storage."
        }
    }

    fun setLocalRuntimeBackend(backend: LocalRuntimeBackend) {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            repo.setRuntimeBackend(backend)
        }
    }

    fun warmupLocalModel(modelId: String? = null) {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            val result = repo.warmupModel(modelId)
            result.onSuccess {
                statusNotice.value = "On-device LiteRT-LM engine initialized in memory."
            }.onFailure { err ->
                statusNotice.value = err.message ?: "Failed to initialize on-device LiteRT-LM engine."
            }
        }
    }

    fun unloadLocalModel() {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            repo.unloadActiveModel()
            statusNotice.value = "Unloaded on-device LiteRT-LM engine from memory."
        }
    }

    fun useInstalledLocalModelInChat(
        modelId: String,
        onReadyToChat: () -> Unit,
    ) {
        viewModelScope.launch {
            val repo = localModelRepository
            if (repo != null) {
                val installed = repo.installedModels.first().firstOrNull { it.id == modelId }
                val hw = repo.hardwareProfile()
                val blocker = hw.hardwareBlockerSummary()
                if (blocker != null) {
                    statusNotice.value = blocker
                    return@launch
                }
                if (installed != null) {
                    val backend = repo.runtimeBackend.first()
                    val runtimeEligibility = hw.evaluateRuntimeEligibility(
                        modelDisplayName = installed.displayName,
                        estimatedRamMb = installed.estimatedRamMb,
                        recommendedMinDeviceRamMb = installed.recommendedMinDeviceRamMb,
                        minAvailableRamMb = installed.minAvailableRamMb,
                        requestedBackend = backend,
                    )
                    if (!runtimeEligibility.isEligible) {
                        statusNotice.value = runtimeEligibility.primaryReason
                            ?: "This device cannot safely run ${installed.displayName}."
                        return@launch
                    }
                }
            }
            val existing = connectionRepository.connections.first()
                .firstOrNull { it.kind == ProviderKind.LOCAL_INFERENCE }
            val targetId = if (existing != null) {
                if (!existing.isVerified || existing.discoveredModels.none { it.id == modelId }) {
                    connectionRepository.probeConnection(existing.id)
                }
                existing.id
            } else {
                val created = connectionRepository.saveConnection(
                    draft = ProviderConnectionDraft(
                        displayName = "On-Device Local AI",
                        kind = ProviderKind.LOCAL_INFERENCE,
                        baseUrl = ProviderKind.LOCAL_INFERENCE.defaultEndpointExample,
                        authScheme = AuthScheme.NONE_LOCAL,
                        billingMode = BillingMode.FREE_ONLY,
                        notes = "Private offline execution via LiteRT-LM ($0.00 offline).",
                    ),
                )
                if (created is ConnectionMutationResult.Saved) {
                    connectionRepository.probeConnection(created.profile.id)
                    created.profile.id
                } else {
                    null
                }
            }
            if (targetId != null) {
                preferencesRepository.setActiveSelection(
                    connectionId = targetId,
                    modelId = modelId,
                )
                onReadyToChat()
            } else {
                statusNotice.value = "Unable to activate local inference connection."
            }
        }
    }

    private data class BaseConnectionSnapshot(
        val connections: List<ProviderConnectionProfile>,
        val prefs: labs.sypher.app.domain.model.UserPreferences,
        val probingIds: Set<String>,
        val probeResults: Map<String, GatewayProbeResult>,
    )

    private data class ModalAndOAuthState(
        val editor: ConnectionEditorState?,
        val deleteTarget: ProviderConnectionProfile?,
        val notice: String?,
        val oauth: OAuthAuthorizationState,
    )
}
