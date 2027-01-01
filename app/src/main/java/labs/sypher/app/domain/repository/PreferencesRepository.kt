package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.Flow
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences

interface PreferencesRepository {
    val preferences: Flow<UserPreferences>

    suspend fun setThemeMode(mode: ThemeMode)

    suspend fun setCompactDensity(enabled: Boolean)

    suspend fun setShowTechnicalDetails(enabled: Boolean)

    suspend fun markStepCompleted(stepId: OnboardingStepId)

    suspend fun toggleStepCompleted(stepId: OnboardingStepId)

    suspend fun setActiveSelection(connectionId: String?, modelId: String?)

    suspend fun resetOnboarding()

    suspend fun setHasChosenAccessMode(chosen: Boolean) = Unit

    suspend fun setCloudEndpointOverride(url: String?) = Unit

    suspend fun setDefaultBillingMode(mode: BillingMode) = Unit
}
