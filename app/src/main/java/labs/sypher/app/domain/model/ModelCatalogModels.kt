package labs.sypher.app.domain.model

enum class DiscoveryCategory(val label: String) {
    ALL("All"),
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
    val contextWindowTokens: Int?,
    val supportsStreaming: Boolean,
    val supportsTools: Boolean,
)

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
