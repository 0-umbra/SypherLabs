package labs.sypher.app.domain.model

enum class AgentExecutionMode(
    val displayName: String,
    val description: String,
) {
    SINGLE_TURN(
        displayName = "Single-Turn Assistant",
        description = "Focused response using a fixed system directive.",
    ),
    WORKFLOW_PIPELINE(
        displayName = "Workflow Pipeline",
        description = "Multi-step structured task execution (Phase 2+).",
    ),
    TOOL_ASSISTED(
        displayName = "Tool-Assisted Agent",
        description = "Scoped capability execution with user confirmation (Phase 2+).",
    ),
}

enum class ReasoningPreset(
    val displayName: String,
    val description: String,
) {
    PRECISE("Precise", "Deterministic outputs for analysis and code"),
    BALANCED("Balanced", "General workspace reasoning"),
    EXPLORATORY("Exploratory", "Broader ideation and synthesis"),
}

data class AgentBlueprint(
    val id: String,
    val name: String,
    val roleSummary: String,
    val systemDirective: String,
    val executionMode: AgentExecutionMode,
    val reasoningPreset: ReasoningPreset,
    val updatedAtEpochMs: Long,
)

data class AgentBlueprintDraft(
    val id: String? = null,
    val name: String,
    val roleSummary: String,
    val systemDirective: String,
    val executionMode: AgentExecutionMode,
    val reasoningPreset: ReasoningPreset,
)

sealed interface AgentSaveResult {
    data class Success(val blueprint: AgentBlueprint) : AgentSaveResult
    data class ValidationError(val errors: List<String>) : AgentSaveResult
}
