package labs.sypher.app.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.ModelCatalogRepository

class LiveModelCatalogRepository(
    private val connectionRepository: ConnectionRepository,
    private val cloudCatalogFlow: StateFlow<CloudCatalogState>? = null,
    private val refreshCloudAction: (suspend () -> Unit)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ModelCatalogRepository {

    private val isRefreshing = MutableStateFlow(false)

    override fun observeCatalog(
        query: String,
        category: DiscoveryCategory,
    ): Flow<ModelCatalogState> = combine(
        connectionRepository.connections,
        cloudCatalogFlow ?: flowOf(CloudCatalogState.Unconfigured),
        isRefreshing,
    ) { connections, cloudState, refreshing ->
        if (refreshing || cloudState is CloudCatalogState.Loading && connections.none { it.isVerified }) {
            return@combine ModelCatalogState.Loading
        }

        val now = clock()
        val cloudModels = (cloudState as? CloudCatalogState.Ready)?.models.orEmpty()
        val verifiedConnections = connections.filter { it.isVerified }
        val byokModels = verifiedConnections.flatMap { connection ->
            val expired = connection.isAuthExpired(now)
            connection.discoveredModels.map { model ->
                val dispatchBlock = if (expired) {
                    null
                } else {
                    FreeBillingPolicy.assertDispatchEligible(connection, model.id, now)
                }
                val resolvedAvailability = when {
                    expired -> AvailabilityState.EXPIRED_AUTH
                    dispatchBlock is GatewayFailure.Authentication -> AvailabilityState.EXPIRED_AUTH
                    dispatchBlock != null -> AvailabilityState.BILLING_BLOCKED
                    else -> model.availabilityState
                }
                model.copy(
                    sourceConnectionName = model.sourceConnectionName.ifBlank { connection.displayName },
                    availabilityState = resolvedAvailability,
                )
            }
        }
        val combinedModels = cloudModels + byokModels
        val q = query.trim()

        if (combinedModels.isEmpty()) {
            if (cloudState is CloudCatalogState.Error && connections.none { it.isVerified }) {
                return@combine ModelCatalogState.Error(cloudState.message)
            }
            if (cloudState is CloudCatalogState.Empty && connections.isEmpty()) {
                return@combine ModelCatalogState.Empty(cloudState.reason)
            }

            val allPlanned = Phase2ProviderGatewayRegistry.defaultPlannedSources()
            val filteredSources = allPlanned.filter { source ->
                val matchesCategory = category == DiscoveryCategory.ALL || source.category == category
                val matchesQuery = q.isEmpty() ||
                    source.title.contains(q, ignoreCase = true) ||
                    source.mechanism.contains(q, ignoreCase = true)
                matchesCategory && matchesQuery
            }

            val reason = when {
                cloudState is CloudCatalogState.Unconfigured && connections.isEmpty() ->
                    "No Sypher Cloud endpoint is configured in this build and no BYOK provider connections exist yet. Configure a Sypher Cloud URL in Account/Settings or add a BYOK API key in Connections."
                connections.isNotEmpty() ->
                    "You have ${connections.size} BYOK connection(s) saved, but none are verified yet. Run Test Connection in Connections to fetch live models."
                else ->
                    "No verified models available right now."
            }

            return@combine if (filteredSources.isEmpty()) {
                ModelCatalogState.Empty(
                    reason = if (q.isNotEmpty()) {
                        "No verified models or planned sources match \"$q\"."
                    } else {
                        "No model sources match the selected filter. Configure Sypher Cloud or verify a BYOK connection."
                    },
                )
            } else {
                ModelCatalogState.Unconfigured(
                    reason = reason,
                    plannedSources = filteredSources,
                )
            }
        }

        val filteredModels = combinedModels.filter { model ->
            val matchesCategory = category == DiscoveryCategory.ALL || model.category == category
            val matchesQuery = q.isEmpty() ||
                model.id.contains(q, ignoreCase = true) ||
                model.displayName.contains(q, ignoreCase = true) ||
                model.sourceConnectionName.contains(q, ignoreCase = true) ||
                (model.ownedBy?.contains(q, ignoreCase = true) == true) ||
                (model.cloudProviderName?.contains(q, ignoreCase = true) == true)
            matchesCategory && matchesQuery
        }

        if (filteredModels.isEmpty()) {
            ModelCatalogState.Empty(
                reason = "No enabled Sypher Cloud or BYOK models match your current search or filter.",
            )
        } else {
            ModelCatalogState.Ready(filteredModels)
        }
    }

    override fun observeModelsForConnection(connectionId: String): Flow<List<ModelDescriptor>> {
        if (connectionId == ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID && cloudCatalogFlow != null) {
            return cloudCatalogFlow.map { state ->
                (state as? CloudCatalogState.Ready)?.models.orEmpty()
            }
        }
        return connectionRepository.connections.map { list ->
            val conn = list.firstOrNull { it.id == connectionId } ?: return@map emptyList()
            val now = clock()
            val expired = conn.isAuthExpired(now)
            conn.discoveredModels.map { model ->
                val dispatchBlock = if (expired) {
                    null
                } else {
                    FreeBillingPolicy.assertDispatchEligible(conn, model.id, now)
                }
                val resolvedAvailability = when {
                    expired -> AvailabilityState.EXPIRED_AUTH
                    dispatchBlock is GatewayFailure.Authentication -> AvailabilityState.EXPIRED_AUTH
                    dispatchBlock != null -> AvailabilityState.BILLING_BLOCKED
                    else -> model.availabilityState
                }
                model.copy(
                    sourceConnectionName = model.sourceConnectionName.ifBlank { conn.displayName },
                    availabilityState = resolvedAvailability,
                )
            }
        }
    }

    override suspend fun refreshCatalog() {
        isRefreshing.value = true
        try {
            refreshCloudAction?.invoke()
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
