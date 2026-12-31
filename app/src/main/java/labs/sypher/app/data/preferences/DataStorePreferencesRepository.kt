package labs.sypher.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.PreferencesRepository
import java.io.IOException

class DataStorePreferencesRepository(
    private val dataStore: DataStore<Preferences>,
) : PreferencesRepository {

    override val preferences: Flow<UserPreferences> = dataStore.data
        .catch { error ->
            if (error is IOException) {
                emit(emptyPreferences())
            } else {
                throw error
            }
        }
        .map { prefs ->
            val theme = prefs[KEY_THEME_MODE]
                ?.let { raw -> ThemeMode.entries.firstOrNull { it.name == raw } }
                ?: ThemeMode.SYSTEM

            val compact = prefs[KEY_COMPACT_DENSITY] ?: false
            val showTech = prefs[KEY_SHOW_TECH_DETAILS] ?: true
            val steps = prefs[KEY_COMPLETED_STEPS]
                ?.mapNotNull { raw -> OnboardingStepId.entries.firstOrNull { it.name == raw } }
                ?.toSet()
                ?: emptySet()
            val activeConnectionId = prefs[KEY_ACTIVE_CONNECTION_ID]?.takeIf { it.isNotBlank() }
            val activeModelId = prefs[KEY_ACTIVE_MODEL_ID]?.takeIf { it.isNotBlank() }

            UserPreferences(
                themeMode = theme,
                compactDensity = compact,
                showTechnicalDetails = showTech,
                completedSteps = steps,
                activeConnectionId = activeConnectionId,
                activeModelId = activeModelId,
            )
        }

    override suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = mode.name
        }
    }

    override suspend fun setCompactDensity(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_COMPACT_DENSITY] = enabled
        }
    }

    override suspend fun setShowTechnicalDetails(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_SHOW_TECH_DETAILS] = enabled
        }
    }

    override suspend fun markStepCompleted(stepId: OnboardingStepId) {
        dataStore.edit { prefs ->
            val current = prefs[KEY_COMPLETED_STEPS] ?: emptySet()
            prefs[KEY_COMPLETED_STEPS] = current + stepId.name
        }
    }

    override suspend fun toggleStepCompleted(stepId: OnboardingStepId) {
        dataStore.edit { prefs ->
            val current = prefs[KEY_COMPLETED_STEPS] ?: emptySet()
            prefs[KEY_COMPLETED_STEPS] = if (stepId.name in current) {
                current - stepId.name
            } else {
                current + stepId.name
            }
        }
    }

    override suspend fun setActiveSelection(connectionId: String?, modelId: String?) {
        dataStore.edit { prefs ->
            if (connectionId.isNullOrBlank()) {
                prefs.remove(KEY_ACTIVE_CONNECTION_ID)
            } else {
                prefs[KEY_ACTIVE_CONNECTION_ID] = connectionId
            }
            if (modelId.isNullOrBlank()) {
                prefs.remove(KEY_ACTIVE_MODEL_ID)
            } else {
                prefs[KEY_ACTIVE_MODEL_ID] = modelId
            }
        }
    }

    override suspend fun resetOnboarding() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_COMPLETED_STEPS)
        }
    }

    private companion object {
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_COMPACT_DENSITY = booleanPreferencesKey("compact_density")
        val KEY_SHOW_TECH_DETAILS = booleanPreferencesKey("show_technical_details")
        val KEY_COMPLETED_STEPS = stringSetPreferencesKey("completed_onboarding_steps")
        val KEY_ACTIVE_CONNECTION_ID = stringPreferencesKey("active_connection_id")
        val KEY_ACTIVE_MODEL_ID = stringPreferencesKey("active_model_id")
    }
}
