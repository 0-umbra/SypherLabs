package labs.sypher.app.ui.screens.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelAvailability
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.RoadmapMilestone
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.model.WorkspaceReadiness
import labs.sypher.app.domain.repository.AgentRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.domain.repository.SypherCloudRepository
import labs.sypher.app.ui.state.AsyncState

data class DashboardUiData(
    val readiness: WorkspaceReadiness,
    val preferences: UserPreferences,
    val totalDiscoveredModels: Int,
    val activeModelLabel: String?,
    val roadmap: List<RoadmapMilestone>,
    val cloudAuthState: CloudAuthState = CloudAuthState.Guest(),
    val cloudEndpointInfo: CloudEndpointInfo = CloudEndpointInfo(),
    val cloudModelCount: Int = 0,
    val cloudCatalogState: CloudCatalogState = CloudCatalogState.Unconfigured,
    val localModelCount: Int = 0,
    val runnableLocalModelCount: Int = 0,
    val localAvailability: LocalModelAvailability = LocalModelAvailability.NotInstalled,
    val localEngineStatus: LocalEngineStatus = LocalEngineStatus(),
)

class DashboardViewModel(
    private val preferencesRepository: PreferencesRepository,
    connectionRepository: ConnectionRepository,
    agentRepository: AgentRepository,
    private val sypherCloudRepository: SypherCloudRepository? = null,
    private val localModelRepository: LocalModelRepository? = null,
) : ViewModel() {

    private val roadmapMilestones = listOf(
        RoadmapMilestone(
            phase = "v0.1.0",
            title = "Workspace & Gateway Foundation",
            summary = "Monochrome UI architecture, six core screens, endpoint drafting, and gateway boundaries.",
            statusLabel = "Done",
        ),
        RoadmapMilestone(
            phase = "v0.2.0",
            title = "OpenAI-Compatible Gateway + Keystore Vault",
            summary = "Android Keystore AES-256-GCM credential sealing, GET /models discovery, streaming SSE chat, and network/SSRF hardening.",
            statusLabel = "Done",
        ),
        RoadmapMilestone(
            phase = "v0.3.0",
            title = "Native Multi-Provider AI Support",
            summary = "Native Anthropic Claude (/v1/messages) and Google Gemini (/v1beta/models) gateways with SSE streaming and usage telemetry.",
            statusLabel = "Done",
        ),
        RoadmapMilestone(
            phase = "v0.5.0",
            title = "Sypher Cloud & Account Persistence",
            summary = "Managed server-side AI gateway, session auth (Guest & Signed-In), cross-device saved chats, and BYOK coexistence.",
            statusLabel = "Done",
        ),
        RoadmapMilestone(
            phase = "v0.5.0+",
            title = "On-Device Local AI (LiteRT-LM)",
            summary = "Offline .litertlm model catalog, verified SHA-256 resumable downloads, custom .litertlm import, and YNNPACK/GPU on-device streaming.",
            statusLabel = "Active",
        ),
    )

    private val cloudTripleFlow = if (sypherCloudRepository == null) {
        flowOf(Triple(CloudAuthState.Guest(), CloudEndpointInfo(), CloudCatalogState.Unconfigured as CloudCatalogState))
    } else {
        combine(
            sypherCloudRepository.authState,
            sypherCloudRepository.endpointInfo,
            sypherCloudRepository.cloudCatalogState,
        ) { auth, endpoint, catalog ->
            Triple(auth, endpoint, catalog)
        }
    }

    private val localRuntimeFlow = if (localModelRepository == null) {
        flowOf(
            LocalRuntimeDashboardSnapshot(
                installed = emptyList(),
                corrupted = emptyList(),
                transfers = emptyMap(),
                hardware = DeviceHardwareProfile(),
                backend = LocalRuntimeBackend.AUTO,
                engineStatus = LocalEngineStatus(),
            ),
        )
    } else {
        combine(
            localModelRepository.installedModels,
            localModelRepository.corruptedModels,
            localModelRepository.transferStates,
            localModelRepository.runtimeBackend,
            localModelRepository.engineStatus,
        ) { installed, corrupted, transfers, backend, engineStatus ->
            LocalRuntimeDashboardSnapshot(
                installed = installed,
                corrupted = corrupted,
                transfers = transfers,
                hardware = localModelRepository.hardwareProfile(),
                backend = backend,
                engineStatus = engineStatus,
            )
        }
    }

    private val workspaceCoreFlow = combine(
        preferencesRepository.preferences,
        connectionRepository.connections,
        agentRepository.blueprints,
        cloudTripleFlow,
    ) { prefs, connections, blueprints, cloud ->
        WorkspaceCoreSnapshot(prefs, connections, blueprints, cloud)
    }

    val uiState: StateFlow<AsyncState<DashboardUiData>> = combine(
        workspaceCoreFlow,
        localRuntimeFlow,
    ) { core, local ->
        val prefs = core.prefs
        val connections = core.connections
        val blueprints = core.blueprints
        val (auth, endpoint, cloudCatalog) = core.cloud
        val verified = connections.filter { it.isVerified }
        val cloudModels = (cloudCatalog as? CloudCatalogState.Ready)?.models.orEmpty()
        val byokModelsCount = verified.sumOf { it.discoveredModels.size }
        val totalModels = cloudModels.size + byokModelsCount

        val localAvailability = CuratedLocalModels.resolveAvailability(
            hardware = local.hardware,
            installedModels = local.installed,
            selectedModelId = prefs.activeModelId,
            preferredBackend = local.backend,
            transferStates = local.transfers,
            engineStatus = local.engineStatus,
            corruptedModels = local.corrupted,
        )
        val runnableLocalCount = local.installed.count { model ->
            local.hardware.evaluateRuntimeEligibility(
                modelDisplayName = model.displayName,
                estimatedRamMb = model.estimatedRamMb,
                recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
                minAvailableRamMb = model.minAvailableRamMb,
                requestedBackend = local.backend,
            ).isEligible
        }

        val activeLocalConn = verified.firstOrNull { it.id == prefs.activeConnectionId && it.kind == ProviderKind.LOCAL_INFERENCE }
        val activeModelLabel = when {
            activeLocalConn != null && runnableLocalCount > 0 ->
                (local.installed.firstOrNull { it.id == prefs.activeModelId } ?: local.installed.first()).displayName
            prefs.activeConnectionId == ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID && cloudModels.isNotEmpty() ->
                (cloudModels.firstOrNull { it.id == prefs.activeModelId } ?: cloudModels.first()).id
            prefs.activeConnectionId == null && cloudModels.isNotEmpty() ->
                (cloudModels.firstOrNull { it.id == prefs.activeModelId } ?: cloudModels.first()).id
            else -> {
                val activeConn = verified.firstOrNull { it.id == prefs.activeConnectionId }
                    ?: verified.firstOrNull()
                (activeConn?.discoveredModels?.firstOrNull { it.id == prefs.activeModelId }
                    ?: activeConn?.discoveredModels?.firstOrNull())?.id
                    ?: if (runnableLocalCount > 0) local.installed.firstOrNull()?.displayName else null
            }
        }

        val readiness = WorkspaceReadiness(
            configuredDraftConnections = connections.size,
            activeVerifiedConnections = verified.size,
            catalogStatusLabel = when {
                totalModels > 0 -> "$totalModels"
                verified.isNotEmpty() || endpoint.isConfigured -> "0"
                else -> "Pending"
            },
            gatewayStatusLabel = if (cloudModels.isNotEmpty() || verified.isNotEmpty() || runnableLocalCount > 0) "Active" else "Idle",
            savedAgentBlueprints = blueprints.size,
        )
        AsyncState.Ready(
            DashboardUiData(
                readiness = readiness,
                preferences = prefs,
                totalDiscoveredModels = totalModels,
                activeModelLabel = activeModelLabel,
                roadmap = roadmapMilestones,
                cloudAuthState = auth,
                cloudEndpointInfo = endpoint,
                cloudModelCount = cloudModels.size,
                cloudCatalogState = cloudCatalog,
                localModelCount = local.installed.size,
                runnableLocalModelCount = runnableLocalCount,
                localAvailability = localAvailability,
                localEngineStatus = local.engineStatus,
            ),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AsyncState.Loading,
    )

    private data class LocalRuntimeDashboardSnapshot(
        val installed: List<LocalInstalledModel>,
        val corrupted: List<CorruptedLocalModel>,
        val transfers: Map<String, LocalModelTransferState>,
        val hardware: DeviceHardwareProfile,
        val backend: LocalRuntimeBackend,
        val engineStatus: LocalEngineStatus,
    )

    private data class WorkspaceCoreSnapshot(
        val prefs: UserPreferences,
        val connections: List<labs.sypher.app.domain.model.ProviderConnectionProfile>,
        val blueprints: List<labs.sypher.app.domain.model.AgentBlueprint>,
        val cloud: Triple<CloudAuthState, CloudEndpointInfo, CloudCatalogState>,
    )

    fun toggleStep(stepId: OnboardingStepId) {
        viewModelScope.launch {
            preferencesRepository.toggleStepCompleted(stepId)
        }
    }

    fun markStepCompleted(stepId: OnboardingStepId) {
        viewModelScope.launch {
            preferencesRepository.markStepCompleted(stepId)
        }
    }

    fun resetOnboarding() {
        viewModelScope.launch {
            preferencesRepository.resetOnboarding()
        }
    }

    fun continueAsGuest() {
        viewModelScope.launch {
            if (sypherCloudRepository != null) {
                sypherCloudRepository.continueAsGuest()
            } else {
                preferencesRepository.setHasChosenAccessMode(true)
            }
        }
    }
}
