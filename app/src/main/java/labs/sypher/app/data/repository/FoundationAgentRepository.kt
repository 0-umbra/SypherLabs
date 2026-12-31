package labs.sypher.app.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import labs.sypher.app.domain.model.AgentBlueprint
import labs.sypher.app.domain.model.AgentBlueprintDraft
import labs.sypher.app.domain.model.AgentExecutionMode
import labs.sypher.app.domain.model.AgentSaveResult
import labs.sypher.app.domain.model.ReasoningPreset
import labs.sypher.app.domain.repository.AgentRepository
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

interface AgentBlueprintStore {
    val blueprints: Flow<List<AgentBlueprint>>
    suspend fun upsert(blueprint: AgentBlueprint)
    suspend fun findById(id: String): AgentBlueprint?
    suspend fun remove(id: String)
    suspend fun clear()
}

class InMemoryAgentBlueprintStore : AgentBlueprintStore {
    private val state = MutableStateFlow<List<AgentBlueprint>>(emptyList())
    override val blueprints: Flow<List<AgentBlueprint>> = state.asStateFlow()

    override suspend fun upsert(blueprint: AgentBlueprint) {
        state.update { existing ->
            val index = existing.indexOfFirst { it.id == blueprint.id }
            if (index >= 0) {
                existing.toMutableList().apply { set(index, blueprint) }
            } else {
                listOf(blueprint) + existing
            }
        }
    }

    override suspend fun findById(id: String): AgentBlueprint? =
        state.value.firstOrNull { it.id == id }

    override suspend fun remove(id: String) {
        state.update { existing -> existing.filterNot { it.id == id } }
    }

    override suspend fun clear() {
        state.value = emptyList()
    }
}

class DataStoreAgentBlueprintStore(
    private val dataStore: DataStore<Preferences>,
) : AgentBlueprintStore {

    override val blueprints: Flow<List<AgentBlueprint>> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs -> decodeList(prefs[KEY_AGENT_BLUEPRINTS].orEmpty()) }

    override suspend fun upsert(blueprint: AgentBlueprint) {
        dataStore.edit { prefs ->
            val current = decodeList(prefs[KEY_AGENT_BLUEPRINTS].orEmpty()).toMutableList()
            val index = current.indexOfFirst { it.id == blueprint.id }
            if (index >= 0) {
                current[index] = blueprint
            } else {
                current.add(0, blueprint)
            }
            prefs[KEY_AGENT_BLUEPRINTS] = encodeList(current)
        }
    }

    override suspend fun findById(id: String): AgentBlueprint? =
        blueprints.first().firstOrNull { it.id == id }

    override suspend fun remove(id: String) {
        dataStore.edit { prefs ->
            val filtered = decodeList(prefs[KEY_AGENT_BLUEPRINTS].orEmpty())
                .filterNot { it.id == id }
            prefs[KEY_AGENT_BLUEPRINTS] = encodeList(filtered)
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs -> prefs.remove(KEY_AGENT_BLUEPRINTS) }
    }

    private fun encodeList(items: List<AgentBlueprint>): String =
        items.joinToString(separator = "\n") { item ->
            listOf(
                encodeField(item.id),
                encodeField(item.name),
                encodeField(item.roleSummary),
                encodeField(item.systemDirective),
                encodeField(item.executionMode.name),
                encodeField(item.reasoningPreset.name),
                encodeField(item.updatedAtEpochMs.toString()),
            ).joinToString(separator = "|")
        }

    private fun decodeList(raw: String): List<AgentBlueprint> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching {
                    val parts = line.split('|')
                    if (parts.size < 7) return@mapNotNull null
                    AgentBlueprint(
                        id = decodeField(parts[0]),
                        name = decodeField(parts[1]),
                        roleSummary = decodeField(parts[2]),
                        systemDirective = decodeField(parts[3]),
                        executionMode = AgentExecutionMode.valueOf(decodeField(parts[4])),
                        reasoningPreset = ReasoningPreset.valueOf(decodeField(parts[5])),
                        updatedAtEpochMs = decodeField(parts[6]).toLong(),
                    )
                }.getOrNull()
            }
            .toList()
    }

    private fun encodeField(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeField(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    private companion object {
        val KEY_AGENT_BLUEPRINTS = stringPreferencesKey("agent_blueprints_v1")
    }
}

class FoundationAgentRepository(
    private val store: AgentBlueprintStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : AgentRepository {

    override val blueprints: Flow<List<AgentBlueprint>> = store.blueprints

    override suspend fun saveBlueprint(draft: AgentBlueprintDraft): AgentSaveResult {
        val errors = mutableListOf<String>()
        val trimmedName = draft.name.trim()
        val trimmedRole = draft.roleSummary.trim()
        val trimmedDirective = draft.systemDirective.trim()

        if (trimmedName.length < 2) {
            errors += "Agent name must be at least 2 characters."
        } else if (trimmedName.length > 50) {
            errors += "Agent name cannot exceed 50 characters."
        }
        if (trimmedRole.isEmpty()) {
            errors += "Role summary is required."
        }
        if (trimmedDirective.length < 8) {
            errors += "System directive must be at least 8 characters."
        }

        if (errors.isNotEmpty()) {
            return AgentSaveResult.ValidationError(errors)
        }

        val blueprint = AgentBlueprint(
            id = draft.id ?: UUID.randomUUID().toString(),
            name = trimmedName,
            roleSummary = trimmedRole,
            systemDirective = trimmedDirective,
            executionMode = draft.executionMode,
            reasoningPreset = draft.reasoningPreset,
            updatedAtEpochMs = clock(),
        )
        store.upsert(blueprint)
        return AgentSaveResult.Success(blueprint)
    }

    override suspend fun duplicateBlueprint(id: String) {
        val original = store.findById(id) ?: return
        val copy = original.copy(
            id = UUID.randomUUID().toString(),
            name = "${original.name} Copy".take(50),
            updatedAtEpochMs = clock(),
        )
        store.upsert(copy)
    }

    override suspend fun deleteBlueprint(id: String) {
        store.remove(id)
    }

    override suspend fun clearAll() {
        store.clear()
    }
}
