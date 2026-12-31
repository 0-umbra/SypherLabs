package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile

sealed interface ConnectionMutationResult {
    data class Saved(
        val profile: ProviderConnectionProfile,
        val warnings: List<String> = emptyList(),
    ) : ConnectionMutationResult

    data class ValidationError(val errors: List<String>) : ConnectionMutationResult
}

interface ConnectionRepository {
    val connections: Flow<List<ProviderConnectionProfile>>

    suspend fun saveConnection(
        draft: ProviderConnectionDraft,
        apiKey: CharArray? = null,
        clearStoredCredential: Boolean = false,
    ): ConnectionMutationResult

    suspend fun deleteConnection(id: String)

    suspend fun clearCredential(id: String)

    suspend fun probeConnection(id: String): GatewayProbeResult

    suspend fun clearAll()
}
