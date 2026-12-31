package labs.sypher.app.ui.screens.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.AgentBlueprint
import labs.sypher.app.domain.model.AgentBlueprintDraft
import labs.sypher.app.domain.model.AgentExecutionMode
import labs.sypher.app.domain.model.AgentSaveResult
import labs.sypher.app.domain.model.ReasoningPreset
import labs.sypher.app.domain.repository.AgentRepository

data class AgentEditorState(
    val editingId: String? = null,
    val name: String = "",
    val roleSummary: String = "",
    val systemDirective: String = "",
    val executionMode: AgentExecutionMode = AgentExecutionMode.SINGLE_TURN,
    val reasoningPreset: ReasoningPreset = ReasoningPreset.PRECISE,
    val errors: List<String> = emptyList(),
)

data class AgentsUiState(
    val blueprints: List<AgentBlueprint> = emptyList(),
    val editor: AgentEditorState? = null,
    val executionBlockedAgent: AgentBlueprint? = null,
    val pendingDeleteAgent: AgentBlueprint? = null,
)

class AgentsViewModel(
    private val agentRepository: AgentRepository,
) : ViewModel() {

    private val editorState = MutableStateFlow<AgentEditorState?>(null)
    private val executionBlockedAgent = MutableStateFlow<AgentBlueprint?>(null)
    private val pendingDeleteAgent = MutableStateFlow<AgentBlueprint?>(null)

    val uiState: StateFlow<AgentsUiState> = combine(
        agentRepository.blueprints,
        editorState,
        executionBlockedAgent,
        pendingDeleteAgent,
    ) { blueprints, editor, blocked, pendingDelete ->
        AgentsUiState(
            blueprints = blueprints,
            editor = editor,
            executionBlockedAgent = blocked,
            pendingDeleteAgent = pendingDelete,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AgentsUiState(),
    )

    fun openNewBlueprint() {
        editorState.value = AgentEditorState()
    }

    fun openEditBlueprint(blueprint: AgentBlueprint) {
        editorState.value = AgentEditorState(
            editingId = blueprint.id,
            name = blueprint.name,
            roleSummary = blueprint.roleSummary,
            systemDirective = blueprint.systemDirective,
            executionMode = blueprint.executionMode,
            reasoningPreset = blueprint.reasoningPreset,
        )
    }

    fun dismissEditor() {
        editorState.value = null
    }

    fun updateEditor(transform: (AgentEditorState) -> AgentEditorState) {
        editorState.value = editorState.value?.let(transform)?.copy(errors = emptyList())
    }

    fun saveEditor() {
        val current = editorState.value ?: return
        viewModelScope.launch {
            val result = agentRepository.saveBlueprint(
                AgentBlueprintDraft(
                    id = current.editingId,
                    name = current.name,
                    roleSummary = current.roleSummary,
                    systemDirective = current.systemDirective,
                    executionMode = current.executionMode,
                    reasoningPreset = current.reasoningPreset,
                ),
            )
            when (result) {
                is AgentSaveResult.Success -> editorState.value = null
                is AgentSaveResult.ValidationError -> {
                    editorState.value = current.copy(errors = result.errors)
                }
            }
        }
    }

    fun duplicateBlueprint(id: String) {
        viewModelScope.launch {
            agentRepository.duplicateBlueprint(id)
        }
    }

    fun requestExecutionInfo(blueprint: AgentBlueprint) {
        executionBlockedAgent.value = blueprint
    }

    fun dismissExecutionInfo() {
        executionBlockedAgent.value = null
    }

    fun requestDelete(blueprint: AgentBlueprint) {
        pendingDeleteAgent.value = blueprint
    }

    fun dismissDelete() {
        pendingDeleteAgent.value = null
    }

    fun confirmDelete() {
        val target = pendingDeleteAgent.value ?: return
        pendingDeleteAgent.value = null
        viewModelScope.launch {
            agentRepository.deleteBlueprint(target.id)
        }
    }
}
