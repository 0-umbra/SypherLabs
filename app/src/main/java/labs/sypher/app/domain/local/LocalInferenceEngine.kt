package labs.sypher.app.domain.local

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalRuntimeBackend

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
    ) : LocalInferenceEngineEvent
    data class Failed(val failure: GatewayFailure) : LocalInferenceEngineEvent
}

interface LocalInferenceEngine {
    val loadedModelId: String?

    fun hardwareProfile(): DeviceHardwareProfile

    suspend fun preloadModel(
        model: LocalInstalledModel,
        preferredBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    ): Result<Unit>

    fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent>

    suspend fun unloadModel()

    fun onTrimMemory(level: Int) = Unit
}
