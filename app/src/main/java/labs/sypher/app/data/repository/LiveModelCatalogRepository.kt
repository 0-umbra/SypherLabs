package labs.sypher.app.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.ModelCatalogRepository

class LiveModelCatalogRepository(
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
            return@combine ModelCatalogState.Loading
        }

        val verifiedConnections = connections.filter { it.isVerified }
        val q = query.trim()

        if (verifiedConnections.isEmpty()) {
            val allPlanned = Phase2ProviderGatewayRegistry.defaultPlannedSources()
            val filteredSources = allPlanned.filter { source ->
                val matchesCategory = category == DiscoveryCategory.ALL || source.category == category
                val matchesQuery = q.isEmpty() ||
                    source.title.contains(q, ignoreCase = true) ||
                    source.mechanism.contains(q, ignoreCase = true)
                matchesCategory && matchesQuery
            }

            val reason = if (connections.isEmpty()) {
                "No AI provider endpoints are configured yet. Add an Anthropic Claude, Google Gemini, or OpenAI-compatible connection and run Test Connection to index live models."
            } else {
                val count = connections.size
                "You have $count connection${if (count == 1) "" else "s"} saved, but none are verified yet. Run Test Connection in Connections to fetch real models."
            }

            if (filteredSources.isEmpty()) {
                ModelCatalogState.Empty(
                    reason = if (q.isNotEmpty()) {
                        "No verified models or planned sources match \"$q\"."
                    } else {
                        "No model sources match the selected filter. Verify a connection to browse live models."
                    },
                )
            } else {
                ModelCatalogState.Unconfigured(
                    reason = reason,
                    plannedSources = filteredSources,
                )
            }
        } else {
            val allModels = verifiedConnections.flatMap { connection ->
                connection.discoveredModels.map { model ->
                    model.copy(
                        sourceConnectionName = model.sourceConnectionName.ifBlank { connection.displayName },
                    )
                }
            }

            if (allModels.isEmpty()) {
                return@combine ModelCatalogState.Empty(
                    reason = "Verified connection(s) returned 0 models from endpoint discovery. Check API permissions or refresh.",
                )
            }

            val filteredModels = allModels.filter { model ->
                val matchesCategory = category == DiscoveryCategory.ALL || model.category == category
                val matchesQuery = q.isEmpty() ||
                    model.id.contains(q, ignoreCase = true) ||
                    model.displayName.contains(q, ignoreCase = true) ||
                    model.sourceConnectionName.contains(q, ignoreCase = true) ||
                    (model.ownedBy?.contains(q, ignoreCase = true) == true)
                matchesCategory && matchesQuery
            }

            if (filteredModels.isEmpty()) {
                ModelCatalogState.Empty(
                    reason = "No discovered models match your current search or category filter.",
                )
            } else {
                ModelCatalogState.Ready(filteredModels)
            }
        }
    }

    override fun observeModelsForConnection(connectionId: String): Flow<List<ModelDescriptor>> =
        connectionRepository.connections.map { list ->
            list.firstOrNull { it.id == connectionId }?.discoveredModels.orEmpty()
        }

    override suspend fun refreshCatalog() {
        isRefreshing.value = true
        try {
            val current = connectionRepository.connections.first()
                .filter { it.kind != ProviderKind.LOCAL_INFERENCE }
            current.forEach { profile ->
                connectionRepository.probeConnection(profile.id)
            }
        } finally {
            isRefreshing.value = false
        }
    }

    override suspend fun refreshConnectionCatalog(connectionId: String): GatewayProbeResult? {
        isRefreshing.value = true
        return try {
            connectionRepository.probeConnection(connectionId)
        } finally {
            isRefreshing.value = false
        }
    }
}
