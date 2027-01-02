package labs.sypher.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import java.io.File
import java.io.IOException

interface LocalModelStore {
    val installedModels: Flow<List<LocalInstalledModel>>
    val corruptedModels: Flow<List<CorruptedLocalModel>>
        get() = flowOf(emptyList())
    val runtimeBackend: Flow<LocalRuntimeBackend>
    suspend fun getPersistedModels(): List<LocalInstalledModel> = installedModels.first()
    suspend fun upsertInstalledModel(model: LocalInstalledModel)
    suspend fun removeInstalledModel(modelId: String)
    suspend fun setRuntimeBackend(backend: LocalRuntimeBackend)
    suspend fun clear()
    fun notifyDiskStateChanged() = Unit
}

class InMemoryLocalModelStore(
    initialModels: List<LocalInstalledModel> = emptyList(),
    initialBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
) : LocalModelStore {
    private val modelsState = MutableStateFlow(initialModels)
    private val backendState = MutableStateFlow(initialBackend)

    override val installedModels: Flow<List<LocalInstalledModel>> = modelsState.asStateFlow()
    override val runtimeBackend: Flow<LocalRuntimeBackend> = backendState.asStateFlow()

    override suspend fun getPersistedModels(): List<LocalInstalledModel> = modelsState.value

    override suspend fun upsertInstalledModel(model: LocalInstalledModel) {
        modelsState.update { existing ->
            listOf(model) + existing.filterNot { it.id == model.id }
        }
    }

    override suspend fun removeInstalledModel(modelId: String) {
        modelsState.update { existing -> existing.filterNot { it.id == modelId } }
    }

    override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) {
        backendState.value = backend
    }

    override suspend fun clear() {
        modelsState.value = emptyList()
        backendState.value = LocalRuntimeBackend.AUTO
    }
}

@Serializable
private data class PersistedLocalModelRecord(
    val id: String,
    val displayName: String,
    val filename: String,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val contextLengthTokens: Int,
    val estimatedRamMb: Int,
    val supportsGpu: Boolean = false,
    val promptFormat: String = LocalPromptFormat.CHAT_ML.wireId,
    val sourceType: String = LocalModelSourceType.CURATED_DOWNLOAD.name,
    val licenseLabel: String? = null,
    val installedAtEpochMs: Long = 0L,
    val recommendedMinDeviceRamMb: Int = LocalInstalledModel.DEFAULT_MIN_DEVICE_RAM_MB,
    val minAvailableRamMb: Int = LocalInstalledModel.DEFAULT_MIN_AVAILABLE_RAM_MB,
    val trustState: String? = null,
)

class DataStoreLocalModelStore(
    private val dataStore: DataStore<Preferences>,
    private val verifyFilesExistOnDisk: Boolean = true,
    private val verifySha256OnLoad: Boolean = false,
) : LocalModelStore {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val diskRevalidationTick = MutableStateFlow(0L)

    override fun notifyDiskStateChanged() {
        diskRevalidationTick.update { it + 1L }
    }

    override val installedModels: Flow<List<LocalInstalledModel>> = combine(
        dataStore.data.catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        },
        diskRevalidationTick,
    ) { prefs, _ ->
        readModels(prefs).filter { model ->
            !verifyFilesExistOnDisk ||
                LocalModelIntegrity.verifyInstalledModelOnDisk(
                    model = model,
                    verifySha256 = verifySha256OnLoad,
                ).isSuccess
        }
    }

    override val corruptedModels: Flow<List<CorruptedLocalModel>> = combine(
        dataStore.data.catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        },
        diskRevalidationTick,
    ) { prefs, _ ->
        if (!verifyFilesExistOnDisk) return@combine emptyList()
        readModels(prefs).mapNotNull { model ->
            val check = LocalModelIntegrity.verifyInstalledModelOnDisk(
                model = model,
                verifySha256 = verifySha256OnLoad,
            )
            if (check.isFailure) {
                CorruptedLocalModel(
                    model = model,
                    reason = check.exceptionOrNull()?.message
                        ?: "Model bundle \"${model.displayName}\" failed on-disk integrity checks.",
                )
            } else {
                null
            }
        }
    }

    override val runtimeBackend: Flow<LocalRuntimeBackend> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs ->
            LocalRuntimeBackend.fromWire(prefs[KEY_RUNTIME_BACKEND])
        }

    override suspend fun getPersistedModels(): List<LocalInstalledModel> {
        val prefs = dataStore.data
            .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
            .first()
        return readModels(prefs)
    }

    override suspend fun upsertInstalledModel(model: LocalInstalledModel) {
        dataStore.edit { prefs ->
            val current = readModels(prefs).filterNot { it.id == model.id }
            val updated = listOf(model) + current
            prefs[KEY_INSTALLED_MODELS] = json.encodeToString(
                ListSerializer(PersistedLocalModelRecord.serializer()),
                updated.map { it.toRecord() },
            )
        }
    }

    override suspend fun removeInstalledModel(modelId: String) {
        dataStore.edit { prefs ->
            val updated = readModels(prefs).filterNot { it.id == modelId }
            if (updated.isEmpty()) {
                prefs.remove(KEY_INSTALLED_MODELS)
            } else {
                prefs[KEY_INSTALLED_MODELS] = json.encodeToString(
                    ListSerializer(PersistedLocalModelRecord.serializer()),
                    updated.map { it.toRecord() },
                )
            }
        }
    }

    override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) {
        dataStore.edit { prefs ->
            prefs[KEY_RUNTIME_BACKEND] = backend.wireName
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_INSTALLED_MODELS)
            prefs.remove(KEY_RUNTIME_BACKEND)
        }
    }

    private fun readModels(prefs: Preferences): List<LocalInstalledModel> {
        val raw = prefs[KEY_INSTALLED_MODELS].orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(
                ListSerializer(PersistedLocalModelRecord.serializer()),
                raw,
            ).mapNotNull { it.toDomainOrNull() }
        }.getOrDefault(emptyList())
    }

    private fun LocalInstalledModel.toRecord(): PersistedLocalModelRecord =
        PersistedLocalModelRecord(
            id = id,
            displayName = displayName,
            filename = filename,
            filePath = filePath,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            contextLengthTokens = contextLengthTokens,
            estimatedRamMb = estimatedRamMb,
            supportsGpu = supportsGpu,
            promptFormat = promptFormat.wireId,
            sourceType = sourceType.name,
            licenseLabel = licenseLabel,
            installedAtEpochMs = installedAtEpochMs,
            recommendedMinDeviceRamMb = recommendedMinDeviceRamMb,
            minAvailableRamMb = minAvailableRamMb,
            trustState = trustState.wireName,
        )

    private fun PersistedLocalModelRecord.toDomainOrNull(): LocalInstalledModel? =
        runCatching {
            val cleanId = id.trim()
            val cleanPath = filePath.trim()
            if (cleanId.isEmpty() || cleanPath.isEmpty()) return@runCatching null
            val parsedSource = LocalModelSourceType.entries.firstOrNull { it.name == sourceType }
                ?: LocalModelSourceType.CURATED_DOWNLOAD
            val resolvedTrust = LocalModelTrustState.fromWire(trustState, parsedSource)
            // Custom imports must never masquerade as verified catalog entries.
            val safeTrust = if (parsedSource == LocalModelSourceType.CUSTOM_IMPORT) {
                LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT
            } else {
                resolvedTrust
            }
            LocalInstalledModel(
                id = cleanId,
                displayName = displayName.ifBlank { cleanId },
                filename = filename.ifBlank { File(cleanPath).name },
                filePath = cleanPath,
                sizeBytes = sizeBytes.coerceAtLeast(0L),
                sha256 = sha256,
                contextLengthTokens = contextLengthTokens.coerceAtLeast(256),
                estimatedRamMb = estimatedRamMb.coerceAtLeast(128),
                supportsGpu = supportsGpu,
                promptFormat = LocalPromptFormat.fromWire(promptFormat),
                sourceType = parsedSource,
                licenseLabel = licenseLabel,
                installedAtEpochMs = installedAtEpochMs,
                recommendedMinDeviceRamMb = recommendedMinDeviceRamMb.coerceAtLeast(1024),
                minAvailableRamMb = minAvailableRamMb.coerceAtLeast(512),
                trustState = safeTrust,
            )
        }.getOrNull()

    private companion object {
        val KEY_INSTALLED_MODELS = stringPreferencesKey("local_installed_models_v1")
        val KEY_RUNTIME_BACKEND = stringPreferencesKey("local_runtime_backend_v1")
    }
}
