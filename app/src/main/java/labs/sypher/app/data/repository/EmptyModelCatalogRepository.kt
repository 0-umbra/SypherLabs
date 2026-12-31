package labs.sypher.app.data.repository

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import labs.sypher.app.data.gateway.UnlinkedProviderGatewayRegistry
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.ModelCatalogRepository

class EmptyModelCatalogRepository(
    private val connectionRepository: ConnectionRepository,
) : ModelCatalogRepository {

    private val isRefreshing = MutableStateFlow(false)

    override fun observeCatalog(
        query: String,
        category: DiscoveryCategory,
    ): Flow<ModelCatalogState> = combine(
        connectionRepository.connections,
        isRefreshing,
    ) { connections, refreshing ->
        if (refreshing) {
            ModelCatalogState.Loading
        } else {
            val allPlanned = UnlinkedProviderGatewayRegistry.defaultPlannedSources()
            val filteredSources = allPlanned.filter { source ->
                val matchesCategory = category == DiscoveryCategory.ALL || source.category == category
                val q = query.trim()
                val matchesQuery = q.isEmpty() ||
                    source.title.contains(q, ignoreCase = true) ||
                    source.mechanism.contains(q, ignoreCase = true)
                matchesCategory && matchesQuery
            }

            val baseReason = if (connections.isEmpty()) {
                "No model providers are connected yet. Model catalogue discovery activates once Phase 2 live gateway adapters are linked."
            } else {
                val count = connections.size
                "You have $count endpoint draft${if (count == 1) "" else "s"} saved, but live /v1/models indexing is not active in v0.1.0."
            }

            if (query.isNotBlank() && filteredSources.isEmpty()) {
                ModelCatalogState.Empty(
                    reason = "No catalogue items or planned sources match \"${query.trim()}\". Live model discovery arrives in Phase 2.",
                )
            } else {
                ModelCatalogState.Unconfigured(
                    reason = baseReason,
                    plannedSources = filteredSources,
                )
            }
        }
    }

    override suspend fun refreshCatalog() {
        isRefreshing.value = true
        try {
            delay(250)
        } finally {
            isRefreshing.value = false
        }
    }
}
