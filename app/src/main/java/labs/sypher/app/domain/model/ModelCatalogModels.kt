package labs.sypher.app.domain.model

enum class DiscoveryCategory(val label: String) {
    ALL("All"),
    SYPHER_CLOUD("Sypher Cloud"),
    CLOUD("Cloud APIs"),
    SELF_HOSTED("Self-Hosted"),
    ON_DEVICE("On-Device"),
    MULTIMODAL("Vision & Tools"),
}

data class PlannedCatalogSource(
    val id: String,
    val title: String,
    val mechanism: String,
    val category: DiscoveryCategory,
    val readinessLabel: String,
)

data class ModelDescriptor(
    val id: String,
    val displayName: String,
    val sourceConnectionId: String,
    val sourceConnectionName: String = "",
    val ownedBy: String? = null,
    val category: DiscoveryCategory = DiscoveryCategory.CLOUD,
    val contextWindowTokens: Int? = null,
    val supportsStreaming: Boolean = true,
    val supportsTools: Boolean = false,
    val isManagedCloud: Boolean = false,
    val cloudProviderName: String? = null,
    val sourceId: String? = null,
    val upstreamModelId: String? = null,
    val billingTier: BillingTier = BillingTier.UNKNOWN,
    val billingConfidence: BillingConfidence = BillingConfidence.UNKNOWN,
    val billingAssertionNote: String? = null,
    val availabilityState: AvailabilityState = AvailabilityState.UNKNOWN,
    val cooldownUntilEpochMs: Long? = null,
    val dailyRemainingHint: Int? = null,
    val supportsTextOutput: Boolean? = null,
    val localTrustState: LocalModelTrustState? = null,
) {
    val isSelectableInCatalog: Boolean
        get() = availabilityState == AvailabilityState.AVAILABLE || availabilityState == AvailabilityState.UNKNOWN

    companion object {
        const val SYPHER_CLOUD_CONNECTION_ID = "sypher-cloud-managed"
    }
}

sealed interface ModelCatalogState {
    data object Loading : ModelCatalogState
    data class Unconfigured(
        val reason: String,
        val plannedSources: List<PlannedCatalogSource>,
    ) : ModelCatalogState
    data class Empty(val reason: String) : ModelCatalogState
    data class Ready(val models: List<ModelDescriptor>) : ModelCatalogState
    data class Error(val message: String) : ModelCatalogState
}
