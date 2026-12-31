package labs.sypher.app.ui.screens.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.RoadmapMilestone
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.model.WorkspaceReadiness
import labs.sypher.app.domain.repository.AgentRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.ui.state.AsyncState

data class DashboardUiData(
    val readiness: WorkspaceReadiness,
    val preferences: UserPreferences,
    val gatewayDescriptors: List<ProviderDescriptor>,
    val roadmap: List<RoadmapMilestone>,
)

class DashboardViewModel(
    private val preferencesRepository: PreferencesRepository,
    connectionRepository: ConnectionRepository,
    agentRepository: AgentRepository,
    gatewayRegistry: ProviderGatewayRegistry,
) : ViewModel() {

    private val descriptors = gatewayRegistry.listDescriptors()

    private val roadmapMilestones = listOf(
        RoadmapMilestone(
            phase = "v0.1.0",
            title = "Workspace & Gateway Foundation",
            summary = "Monochrome UI architecture, six core screens, non-secret endpoint drafting, and gateway contracts.",
            statusLabel = "Active",
        ),
        RoadmapMilestone(
            phase = "Phase 2",
            title = "Live Provider + Keystore Vault",
            summary = "First end-to-end provider with Android Keystore sealing, streaming SSE, request cancellation, and live connection probing.",
            statusLabel = "Next",
        ),
        RoadmapMilestone(
            phase = "Phase 3",
            title = "100+ Models & Battle Mode",
            summary = "Cloud & self-hosted /v1/models discovery, side-by-side model comparison, and imported configurations.",
            statusLabel = "Planned",
        ),
        RoadmapMilestone(
            phase = "Phase 4",
            title = "Agents & Optional On-Device",
            summary = "Multi-step agent workflows, tool orchestration, and optional offline local runtime execution.",
            statusLabel = "Planned",
        ),
    )

    val uiState: StateFlow<AsyncState<DashboardUiData>> = combine(
        preferencesRepository.preferences,
        connectionRepository.connections,
        agentRepository.blueprints,
    ) { prefs, connections, blueprints ->
        val readiness = WorkspaceReadiness(
            configuredDraftConnections = connections.size,
            activeVerifiedConnections = 0,
            catalogStatusLabel = "Pending",
            gatewayStatusLabel = "Idle",
            savedAgentBlueprints = blueprints.size,
        )
        AsyncState.Ready(
            DashboardUiData(
                readiness = readiness,
                preferences = prefs,
                gatewayDescriptors = descriptors,
                roadmap = roadmapMilestones,
            ),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AsyncState.Loading,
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
}
