package labs.sypher.app.domain.model

enum class ThemeMode(val label: String, val description: String) {
    SYSTEM(
        label = "System",
        description = "Follow device appearance settings",
    ),
    LIGHT(
        label = "Light",
        description = "High-clarity paper monochrome surface",
    ),
    DARK(
        label = "Dark",
        description = "Low-glare carbon monochrome surface",
    ),
}

enum class OnboardingStepId {
    REVIEW_GATEWAY,
    CONFIGURE_CONNECTION,
    REVIEW_SETTINGS,
    INSPECT_WORKSPACE_MODULES,
}

data class UserPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val compactDensity: Boolean = false,
    val showTechnicalDetails: Boolean = true,
    val completedSteps: Set<OnboardingStepId> = emptySet(),
    val activeConnectionId: String? = null,
    val activeModelId: String? = null,
    val hasChosenAccessMode: Boolean = false,
    val cloudEndpointOverride: String? = null,
    val defaultBillingMode: BillingMode = BillingMode.FREE_ONLY,
)
