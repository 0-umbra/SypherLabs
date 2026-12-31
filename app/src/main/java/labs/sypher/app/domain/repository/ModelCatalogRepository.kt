package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor

interface ModelCatalogRepository {
    fun observeCatalog(
        query: String,
        category: DiscoveryCategory,
    ): Flow<ModelCatalogState>

    fun observeModelsForConnection(connectionId: String): Flow<List<ModelDescriptor>>

    suspend fun refreshCatalog()

    suspend fun refreshConnectionCatalog(connectionId: String): GatewayProbeResult?
}
