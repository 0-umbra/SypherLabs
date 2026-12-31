package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.AgentBlueprint
import labs.sypher.app.domain.model.AgentBlueprintDraft
import labs.sypher.app.domain.model.AgentSaveResult

interface AgentRepository {
    val blueprints: Flow<List<AgentBlueprint>>

    suspend fun saveBlueprint(draft: AgentBlueprintDraft): AgentSaveResult

    suspend fun duplicateBlueprint(id: String)

    suspend fun deleteBlueprint(id: String)

    suspend fun clearAll()
}
