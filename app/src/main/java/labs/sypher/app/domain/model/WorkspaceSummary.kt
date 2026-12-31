package labs.sypher.app.domain.model

data class WorkspaceReadiness(
    val configuredDraftConnections: Int,
    val activeVerifiedConnections: Int,
    val catalogStatusLabel: String,
    val gatewayStatusLabel: String,
    val savedAgentBlueprints: Int,
)

data class RoadmapMilestone(
    val phase: String,
    val title: String,
    val summary: String,
    val statusLabel: String,
)
