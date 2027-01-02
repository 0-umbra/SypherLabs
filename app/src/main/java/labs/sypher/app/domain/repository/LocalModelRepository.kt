package labs.sypher.app.domain.repository

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend

interface LocalModelRepository {
    val curatedCatalog: List<CuratedLocalModelSpec>
    val installedModels: Flow<List<LocalInstalledModel>>
    val corruptedModels: Flow<List<CorruptedLocalModel>>
        get() = flowOf(emptyList())
    val transferStates: StateFlow<Map<String, LocalModelTransferState>>
    val runtimeBackend: Flow<LocalRuntimeBackend>
    val engineStatus: StateFlow<LocalEngineStatus>
        get() = MutableStateFlow(LocalEngineStatus()).asStateFlow()

    fun hardwareProfile(): DeviceHardwareProfile

    fun refreshHardwareStatus() = Unit

    fun startDownload(spec: CuratedLocalModelSpec)

    fun cancelDownload(modelId: String, discardPartial: Boolean = false)

    suspend fun cancelDownloadAndAwait(modelId: String, discardPartial: Boolean = false)

    suspend fun importLocalModelFile(
        uri: Uri,
        displayNameOverride: String? = null,
        promptFormat: LocalPromptFormat? = null,
    ): Result<LocalInstalledModel>

    suspend fun deleteInstalledModel(modelId: String)

    suspend fun setRuntimeBackend(backend: LocalRuntimeBackend)

    suspend fun warmupModel(modelId: String? = null): Result<Unit> = Result.success(Unit)

    suspend fun unloadActiveModel() = Unit

    suspend fun clearAll()
}

class InMemoryLocalModelRepository(
    initialModels: List<LocalInstalledModel> = emptyList(),
    initialBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    private val hardware: DeviceHardwareProfile = DeviceHardwareProfile(
        supportedAbis = listOf("arm64-v8a"),
        isAbiSupported = true,
        totalRamMb = 6144L,
        availableRamMb = 3072L,
        availableDiskBytes = 8L * 1024L * 1024L * 1024L,
    ),
) : LocalModelRepository {

    override val curatedCatalog: List<CuratedLocalModelSpec> = CuratedLocalModels.ALL

    private val installedFlow = MutableStateFlow(initialModels)
    override val installedModels: Flow<List<LocalInstalledModel>> = installedFlow.asStateFlow()

    private val transfersFlow = MutableStateFlow<Map<String, LocalModelTransferState>>(emptyMap())
    override val transferStates: StateFlow<Map<String, LocalModelTransferState>> = transfersFlow.asStateFlow()

    private val backendFlow = MutableStateFlow(initialBackend)
    override val runtimeBackend: Flow<LocalRuntimeBackend> = backendFlow.asStateFlow()

    override fun hardwareProfile(): DeviceHardwareProfile = hardware

    fun putInstalledModel(model: LocalInstalledModel) {
        installedFlow.update { existing ->
            listOf(model) + existing.filterNot { it.id == model.id }
        }
    }

    override fun startDownload(spec: CuratedLocalModelSpec) = Unit

    override fun cancelDownload(modelId: String, discardPartial: Boolean) {
        transfersFlow.update { it - modelId }
    }

    override suspend fun cancelDownloadAndAwait(modelId: String, discardPartial: Boolean) {
        cancelDownload(modelId, discardPartial)
    }

    override suspend fun importLocalModelFile(
        uri: Uri,
        displayNameOverride: String?,
        promptFormat: LocalPromptFormat?,
    ): Result<LocalInstalledModel> =
        Result.failure(UnsupportedOperationException("URI import requires Android context."))

    override suspend fun deleteInstalledModel(modelId: String) {
        installedFlow.update { existing -> existing.filterNot { it.id == modelId } }
    }

    override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) {
        backendFlow.value = backend
    }

    override suspend fun clearAll() {
        installedFlow.value = emptyList()
        transfersFlow.value = emptyMap()
        backendFlow.value = LocalRuntimeBackend.AUTO
    }
}
