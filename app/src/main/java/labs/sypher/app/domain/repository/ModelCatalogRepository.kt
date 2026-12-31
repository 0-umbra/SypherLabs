package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.ModelCatalogState

interface ModelCatalogRepository {
    fun observeCatalog(
        query: String,
        category: DiscoveryCategory,
    ): Flow<ModelCatalogState>

    suspend fun refreshCatalog()
}
