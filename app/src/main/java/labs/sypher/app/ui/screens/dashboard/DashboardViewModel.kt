package labs.sypher.app.ui.screens.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.OnboardingStepId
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
    val totalDiscoveredModels: Int,
    val activeModelLabel: String?,
    val roadmap: List<RoadmapMilestone>,
)

class DashboardViewModel(
    private val preferencesRepository: PreferencesRepository,
    connectionRepository: ConnectionRepository,
    agentRepository: AgentRepository,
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
            phase = "Phase 3",
            title = "Native Multi-Provider AI Support",
            summary = "Native Anthropic Claude (/v1/messages) and Google Gemini (/v1beta/models) gateways with SSE streaming, usage telemetry, and OpenAI compatibility.",
            statusLabel = "Active",
        ),
        RoadmapMilestone(
            phase = "Phase 4",
            title = "Agents & Optional On-Device",
            summary = "Multi-step agent execution, tool confirmation, and optional local runtime execution.",
            statusLabel = "Planned",
        ),
    )

    val uiState: StateFlow<AsyncState<DashboardUiData>> = combine(
        preferencesRepository.preferences,
        connectionRepository.connections,
        agentRepository.blueprints,
    ) { prefs, connections, blueprints ->
        val verified = connections.filter { it.isVerified }
        val totalModels = verified.sumOf { it.discoveredModels.size }
        val activeConn = verified.firstOrNull { it.id == prefs.activeConnectionId }
            ?: verified.firstOrNull()
        val activeModel = activeConn?.discoveredModels?.firstOrNull { it.id == prefs.activeModelId }
            ?: activeConn?.discoveredModels?.firstOrNull()

        val readiness = WorkspaceReadiness(
            configuredDraftConnections = connections.size,
            activeVerifiedConnections = verified.size,
            catalogStatusLabel = when {
                totalModels > 0 -> "$totalModels"
                verified.isNotEmpty() -> "0"
                else -> "Pending"
            },
            gatewayStatusLabel = if (verified.isNotEmpty()) "Active" else "Idle",
            savedAgentBlueprints = blueprints.size,
        )
        AsyncState.Ready(
            DashboardUiData(
                readiness = readiness,
                preferences = prefs,
                totalDiscoveredModels = totalModels,
                activeModelLabel = activeModel?.id,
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
