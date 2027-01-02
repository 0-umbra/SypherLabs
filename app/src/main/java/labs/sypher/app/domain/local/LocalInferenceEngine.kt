package labs.sypher.app.domain.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelContainerMetadata
import labs.sypher.app.domain.model.LocalRuntimeBackend
import java.io.File

data class LocalInferenceRunRequest(
    val model: LocalInstalledModel,
    val messages: List<GatewayChatMessage>,
    val systemDirective: String? = null,
    val preferredBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val maxOutputTokens: Int? = null,
)

sealed interface LocalInferenceEngineEvent {
    data object Started : LocalInferenceEngineEvent
    data class TokenDelta(val text: String) : LocalInferenceEngineEvent
    data class Completed(
        val fullText: String,
        val inputTokens: Int? = null,
        val outputTokens: Int? = null,
        val finishReason: String = "stop",
    ) : LocalInferenceEngineEvent
    data class Failed(val failure: GatewayFailure) : LocalInferenceEngineEvent
}

interface LocalInferenceEngine {
    val loadedModelId: String?

    val engineStatus: StateFlow<LocalEngineStatus>
        get() = MutableStateFlow(LocalEngineStatus()).asStateFlow()

    fun hardwareProfile(): DeviceHardwareProfile

    fun isNativeRuntimeReady(): Boolean = hardwareProfile().nativeRuntimeAvailable

    suspend fun inspectContainer(modelFile: File): Result<LocalModelContainerMetadata> =
        Result.failure(UnsupportedOperationException("Model container inspection is unavailable in this engine implementation."))

    suspend fun preloadModel(
        model: LocalInstalledModel,
        preferredBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    ): Result<Unit>

    fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent>

    suspend fun unloadModel()

    fun onTrimMemory(level: Int) = Unit
}
