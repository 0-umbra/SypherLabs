package labs.sypher.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import labs.sypher.app.domain.model.BillingMode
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
            val hasChosenAccess = prefs[KEY_HAS_CHOSEN_ACCESS] ?: false
            val cloudEndpointOverride = prefs[KEY_CLOUD_ENDPOINT_OVERRIDE]?.takeIf { it.isNotBlank() }
            val defaultBillingMode = prefs[KEY_DEFAULT_BILLING_MODE]
                ?.let { raw -> BillingMode.fromWire(raw).takeIf { it != BillingMode.UNKNOWN } }
                ?: BillingMode.FREE_ONLY

            UserPreferences(
                themeMode = theme,
                compactDensity = compact,
                showTechnicalDetails = showTech,
                completedSteps = steps,
                activeConnectionId = activeConnectionId,
                activeModelId = activeModelId,
                hasChosenAccessMode = hasChosenAccess,
                cloudEndpointOverride = cloudEndpointOverride,
                defaultBillingMode = defaultBillingMode,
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

    override suspend fun setHasChosenAccessMode(chosen: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_HAS_CHOSEN_ACCESS] = chosen
        }
    }

    override suspend fun setCloudEndpointOverride(url: String?) {
        dataStore.edit { prefs ->
            val clean = url?.trim()?.trimEnd('/')
            if (clean.isNullOrBlank()) {
                prefs.remove(KEY_CLOUD_ENDPOINT_OVERRIDE)
            } else {
                prefs[KEY_CLOUD_ENDPOINT_OVERRIDE] = clean
            }
        }
    }

    override suspend fun setDefaultBillingMode(mode: BillingMode) {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_BILLING_MODE] = mode.name
        }
    }

    private companion object {
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_COMPACT_DENSITY = booleanPreferencesKey("compact_density")
        val KEY_SHOW_TECH_DETAILS = booleanPreferencesKey("show_technical_details")
        val KEY_COMPLETED_STEPS = stringSetPreferencesKey("completed_onboarding_steps")
        val KEY_ACTIVE_CONNECTION_ID = stringPreferencesKey("active_connection_id")
        val KEY_ACTIVE_MODEL_ID = stringPreferencesKey("active_model_id")
        val KEY_HAS_CHOSEN_ACCESS = booleanPreferencesKey("has_chosen_access_mode_v4")
        val KEY_CLOUD_ENDPOINT_OVERRIDE = stringPreferencesKey("cloud_endpoint_override_v4")
        val KEY_DEFAULT_BILLING_MODE = stringPreferencesKey("default_billing_mode_v6")
    }
}

/**
 * Performs non-destructive, idempotent workspace migrations across schema versions
 * (`v1..v6 -> v7`) while preserving all existing connections, preferences,
 * Keystore vault references, agent blueprints, cloud preferences, local model records,
 * and local BYOK chat history.
 */
object WorkspaceDataMigrator {
    const val CURRENT_SCHEMA_VERSION = 7

    private val KEY_SCHEMA_VERSION = intPreferencesKey("workspace_schema_version")
    private val KEY_LEGACY_CHAT_HISTORY = stringPreferencesKey("chat_session_messages_v1")
    private val KEY_ACTIVE_CONNECTION_ID = stringPreferencesKey("active_connection_id")
    private val KEY_DEFAULT_BILLING_MODE = stringPreferencesKey("default_billing_mode_v6")
    private val KEY_LOCAL_RUNTIME_BACKEND = stringPreferencesKey("local_runtime_backend_v1")

    suspend fun migrateIfNeeded(dataStore: DataStore<Preferences>) {
        dataStore.edit { prefs ->
            val currentVersion = prefs[KEY_SCHEMA_VERSION] ?: 0
            if (currentVersion >= CURRENT_SCHEMA_VERSION) {
                return@edit
            }

            // Preserve all legacy v0.1.0–v0.6.0 keys untouched:
            // - theme_mode, compact_density, show_technical_details
            // - completed_onboarding_steps, active_connection_id, active_model_id
            // - has_chosen_access_mode_v4, cloud_endpoint_override_v4
            // - connection_profiles_v1 / connection_profiles_v2
            // - agent_blueprints_v1
            // - chat_session_messages_v1
            // - account_chat_cache_v4_* and sypher_cloud_*_v4
            // - local_installed_models_v1
            val hasLegacyChat = !prefs[KEY_LEGACY_CHAT_HISTORY].isNullOrBlank()
            val hasActiveByok = !prefs[KEY_ACTIVE_CONNECTION_ID].isNullOrBlank()
            if (hasLegacyChat && !hasActiveByok) {
                // Keep existing local BYOK history separate from Guest Cloud state without deleting it.
            }

            if (prefs[KEY_DEFAULT_BILLING_MODE].isNullOrBlank()) {
                prefs[KEY_DEFAULT_BILLING_MODE] = BillingMode.FREE_ONLY.name
            }

            if (prefs[KEY_LOCAL_RUNTIME_BACKEND].isNullOrBlank()) {
                prefs[KEY_LOCAL_RUNTIME_BACKEND] = "AUTO"
            }

            prefs[KEY_SCHEMA_VERSION] = CURRENT_SCHEMA_VERSION
        }
    }
}
