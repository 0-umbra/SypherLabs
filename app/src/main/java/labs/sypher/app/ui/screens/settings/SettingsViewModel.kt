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
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.AgentRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.domain.repository.SypherCloudRepository

data class SettingsUiState(
    val preferences: UserPreferences = UserPreferences(),
    val connectionDraftCount: Int = 0,
    val verifiedConnectionCount: Int = 0,
    val agentBlueprintCount: Int = 0,
    val vaultPosture: CredentialVaultPosture,
    val cloudAuthState: CloudAuthState = CloudAuthState.Guest(),
    val cloudEndpointInfo: CloudEndpointInfo = CloudEndpointInfo(),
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

    private val cloudPairFlow = if (sypherCloudRepository == null) {
        flowOf(CloudAuthState.Guest() to CloudEndpointInfo())
    } else {
        combine(
            sypherCloudRepository.authState,
            sypherCloudRepository.endpointInfo,
        ) { auth, endpoint ->
            auth to endpoint
        }
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        preferencesRepository.preferences,
        connectionRepository.connections,
        agentRepository.blueprints,
        dialogState,
        cloudPairFlow,
    ) { prefs, connections, blueprints, dialogs, (auth, endpoint) ->
        SettingsUiState(
            preferences = prefs,
            connectionDraftCount = connections.size,
            verifiedConnectionCount = connections.count { it.isVerified },
            agentBlueprintCount = blueprints.size,
            vaultPosture = vaultPosture,
            cloudAuthState = auth,
            cloudEndpointInfo = endpoint,
            showSecurityDialog = dialogs.security,
            showReleaseScopeDialog = dialogs.scope,
            showResetConfirmDialog = dialogs.reset,
            statusNotice = dialogs.notice,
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

    fun confirmResetWorkspace() {
        showResetConfirmDialog.value = false
        viewModelScope.launch {
            resetWorkspaceAction()
            statusNotice.value = "Workspace session, connections, Keystore credentials, chat cache, blueprints, and checklist cleared."
        }
    }

    fun clearStatusNotice() {
        statusNotice.value = null
    }

    private data class DialogFlags(
        val security: Boolean,
        val scope: Boolean,
        val reset: Boolean,
        val notice: String?,
    )
}
