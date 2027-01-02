package labs.sypher.app.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.BuildConfig
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.AgentRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.domain.repository.SypherCloudRepository

data class SettingsUiState(
    val preferences: UserPreferences = UserPreferences(),
    val connectionDraftCount: Int = 0,
    val verifiedConnectionCount: Int = 0,
    val agentBlueprintCount: Int = 0,
    val localModelCount: Int = 0,
    val localCorruptedCount: Int = 0,
    val localModelsDiskBytes: Long = 0L,
    val localRuntimeBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    val localEngineStatus: LocalEngineStatus = LocalEngineStatus(),
    val localHardwareCapable: Boolean = true,
    val hasLocalModelRuntime: Boolean = false,
    val vaultPosture: CredentialVaultPosture,
    val cloudAuthState: CloudAuthState = CloudAuthState.Guest(),
    val cloudEndpointInfo: CloudEndpointInfo = CloudEndpointInfo(),
    val cloudCatalogState: CloudCatalogState = CloudCatalogState.Unconfigured,
    val appVersionName: String = BuildConfig.VERSION_NAME,
    val appVersionCode: Int = BuildConfig.VERSION_CODE,
    val applicationId: String = BuildConfig.APPLICATION_ID,
    val showSecurityDialog: Boolean = false,
    val showReleaseScopeDialog: Boolean = false,
    val showResetConfirmDialog: Boolean = false,
    val statusNotice: String? = null,
)

class SettingsViewModel(
    private val preferencesRepository: PreferencesRepository,
    connectionRepository: ConnectionRepository,
    agentRepository: AgentRepository,
    credentialVault: CredentialVault,
    private val sypherCloudRepository: SypherCloudRepository? = null,
    private val localModelRepository: LocalModelRepository? = null,
    private val resetWorkspaceAction: suspend () -> Unit,
) : ViewModel() {

    private val vaultPosture = credentialVault.posture()
    private val showSecurityDialog = MutableStateFlow(false)
    private val showReleaseScopeDialog = MutableStateFlow(false)
    private val showResetConfirmDialog = MutableStateFlow(false)
    private val statusNotice = MutableStateFlow<String?>(null)

    private val dialogState = combine(
        showSecurityDialog,
        showReleaseScopeDialog,
        showResetConfirmDialog,
        statusNotice,
    ) { sec, scope, reset, notice ->
        DialogFlags(sec, scope, reset, notice)
    }

    private val cloudTripleFlow = if (sypherCloudRepository == null) {
        flowOf(
            Triple(
                CloudAuthState.Guest() as CloudAuthState,
                CloudEndpointInfo(),
                CloudCatalogState.Unconfigured as CloudCatalogState,
            ),
        )
    } else {
        combine(
            sypherCloudRepository.authState,
            sypherCloudRepository.endpointInfo,
            sypherCloudRepository.cloudCatalogState,
        ) { auth, endpoint, catalog ->
            Triple(auth, endpoint, catalog)
        }
    }

    private val localRuntimePairFlow = if (localModelRepository == null) {
        flowOf(LocalSettingsSnapshot(0, 0, 0L, LocalRuntimeBackend.AUTO, LocalEngineStatus(), true))
    } else {
        combine(
            localModelRepository.installedModels,
            localModelRepository.corruptedModels,
            localModelRepository.runtimeBackend,
            localModelRepository.engineStatus,
        ) { models, corrupted, backend, engineStatus ->
            LocalSettingsSnapshot(
                count = models.size,
                corruptedCount = corrupted.size,
                bytes = models.sumOf { it.sizeBytes },
                backend = backend,
                engineStatus = engineStatus,
                hardwareCapable = localModelRepository.hardwareProfile().isHardwareCapable,
            )
        }
    }

    private val baseWorkspaceFlow = combine(
        preferencesRepository.preferences,
        connectionRepository.connections,
        agentRepository.blueprints,
        dialogState,
    ) { prefs, connections, blueprints, dialogs ->
        BaseSettingsSnapshot(prefs, connections, blueprints, dialogs)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        baseWorkspaceFlow,
        cloudTripleFlow,
        localRuntimePairFlow,
    ) { base, (auth, endpoint, cloudCatalog), local ->
        SettingsUiState(
            preferences = base.prefs,
            connectionDraftCount = base.connections.size,
            verifiedConnectionCount = base.connections.count { it.isVerified },
            agentBlueprintCount = base.blueprints.size,
            localModelCount = local.count,
            localCorruptedCount = local.corruptedCount,
            localModelsDiskBytes = local.bytes,
            localRuntimeBackend = local.backend,
            localEngineStatus = local.engineStatus,
            localHardwareCapable = local.hardwareCapable,
            hasLocalModelRuntime = localModelRepository != null,
            vaultPosture = vaultPosture,
            cloudAuthState = auth,
            cloudEndpointInfo = endpoint,
            cloudCatalogState = cloudCatalog,
            showSecurityDialog = base.dialogs.security,
            showReleaseScopeDialog = base.dialogs.scope,
            showResetConfirmDialog = base.dialogs.reset,
            statusNotice = base.dialogs.notice,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(vaultPosture = vaultPosture),
    )

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun setCompactDensity(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setCompactDensity(enabled)
        }
    }

    fun setShowTechnicalDetails(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setShowTechnicalDetails(enabled)
        }
    }

    fun setDefaultBillingMode(mode: BillingMode) {
        viewModelScope.launch {
            preferencesRepository.setDefaultBillingMode(mode)
        }
    }

    fun openSecurityDialog() {
        showSecurityDialog.value = true
    }

    fun dismissSecurityDialog() {
        showSecurityDialog.value = false
    }

    fun openReleaseScopeDialog() {
        showReleaseScopeDialog.value = true
    }

    fun dismissReleaseScopeDialog() {
        showReleaseScopeDialog.value = false
    }

    fun openResetConfirmDialog() {
        showResetConfirmDialog.value = true
    }

    fun dismissResetConfirmDialog() {
        showResetConfirmDialog.value = false
    }

    fun setLocalRuntimeBackend(backend: LocalRuntimeBackend) {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            repo.setRuntimeBackend(backend)
        }
    }

    fun unloadLocalModel() {
        val repo = localModelRepository ?: return
        viewModelScope.launch {
            repo.unloadActiveModel()
            statusNotice.value = "Unloaded on-device LiteRT-LM engine from memory."
        }
    }

    fun confirmResetWorkspace() {
        showResetConfirmDialog.value = false
        viewModelScope.launch {
            resetWorkspaceAction()
            statusNotice.value = "Workspace session, connections, Keystore credentials, local models, chat cache, blueprints, and checklist cleared."
        }
    }

    fun clearStatusNotice() {
        statusNotice.value = null
    }

    private data class LocalSettingsSnapshot(
        val count: Int,
        val corruptedCount: Int,
        val bytes: Long,
        val backend: LocalRuntimeBackend,
        val engineStatus: LocalEngineStatus,
        val hardwareCapable: Boolean,
    )

    private data class BaseSettingsSnapshot(
        val prefs: UserPreferences,
        val connections: List<labs.sypher.app.domain.model.ProviderConnectionProfile>,
        val blueprints: List<labs.sypher.app.domain.model.AgentBlueprint>,
        val dialogs: DialogFlags,
    )

    private data class DialogFlags(
        val security: Boolean,
        val scope: Boolean,
        val reset: Boolean,
        val notice: String?,
    )
}
