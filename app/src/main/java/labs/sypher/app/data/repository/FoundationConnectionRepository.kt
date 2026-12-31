package labs.sypher.app.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.ConnectionRepository
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * Storage abstraction holding strictly non-secret provider endpoint configuration metadata.
 * Credentials are never accepted or persisted here.
 */
interface ConnectionProfileStore {
    val profiles: Flow<List<ProviderConnectionProfile>>
    suspend fun upsert(profile: ProviderConnectionProfile)
    suspend fun remove(id: String)
    suspend fun clear()
    suspend fun findById(id: String): ProviderConnectionProfile?
}

class InMemoryConnectionProfileStore : ConnectionProfileStore {
    private val state = MutableStateFlow<List<ProviderConnectionProfile>>(emptyList())
    override val profiles: Flow<List<ProviderConnectionProfile>> = state.asStateFlow()

    override suspend fun upsert(profile: ProviderConnectionProfile) {
        state.update { existing ->
            val index = existing.indexOfFirst { it.id == profile.id }
            if (index >= 0) {
                existing.toMutableList().apply { set(index, profile) }
            } else {
                listOf(profile) + existing
            }
        }
    }

    override suspend fun remove(id: String) {
        state.update { existing -> existing.filterNot { it.id == id } }
    }

    override suspend fun clear() {
        state.value = emptyList()
    }

    override suspend fun findById(id: String): ProviderConnectionProfile? =
        state.value.firstOrNull { it.id == id }
}

class DataStoreConnectionProfileStore(
    private val dataStore: DataStore<Preferences>,
) : ConnectionProfileStore {

    override val profiles: Flow<List<ProviderConnectionProfile>> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs ->
            decodeList(prefs[KEY_CONNECTION_PROFILES].orEmpty())
        }

    override suspend fun upsert(profile: ProviderConnectionProfile) {
        dataStore.edit { prefs ->
            val current = decodeList(prefs[KEY_CONNECTION_PROFILES].orEmpty()).toMutableList()
            val index = current.indexOfFirst { it.id == profile.id }
            if (index >= 0) {
                current[index] = profile
            } else {
                current.add(0, profile)
            }
            prefs[KEY_CONNECTION_PROFILES] = encodeList(current)
        }
    }

    override suspend fun remove(id: String) {
        dataStore.edit { prefs ->
            val current = decodeList(prefs[KEY_CONNECTION_PROFILES].orEmpty())
                .filterNot { it.id == id }
            prefs[KEY_CONNECTION_PROFILES] = encodeList(current)
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_CONNECTION_PROFILES)
        }
    }

    override suspend fun findById(id: String): ProviderConnectionProfile? =
        profiles.first().firstOrNull { it.id == id }

    private fun encodeList(list: List<ProviderConnectionProfile>): String =
        list.joinToString(separator = "\n") { item ->
            listOf(
                encodeField(item.id),
                encodeField(item.displayName),
                encodeField(item.kind.name),
                encodeField(item.baseUrl),
                encodeField(item.authScheme.name),
                encodeField(item.notes),
                encodeField(item.createdAtEpochMs.toString()),
            ).joinToString(separator = "|")
        }

    private fun decodeList(raw: String): List<ProviderConnectionProfile> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching {
                    val parts = line.split('|')
                    if (parts.size < 7) return@mapNotNull null
                    val kind = ProviderKind.valueOf(decodeField(parts[2]))
                    val authScheme = AuthScheme.valueOf(decodeField(parts[4]))
                    ProviderConnectionProfile(
                        id = decodeField(parts[0]),
                        displayName = decodeField(parts[1]),
                        kind = kind,
                        baseUrl = decodeField(parts[3]),
                        authScheme = authScheme,
                        credentialState = if (authScheme == AuthScheme.NONE_LOCAL) {
                            CredentialStorageState.NOT_REQUIRED
                        } else {
                            CredentialStorageState.KEYSTORE_PENDING
                        },
                        status = ConnectionStatus.DRAFT_UNVERIFIED,
                        notes = decodeField(parts[5]),
                        createdAtEpochMs = decodeField(parts[6]).toLong(),
                    )
                }.getOrNull()
            }
            .toList()
    }

    private fun encodeField(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeField(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    private companion object {
        val KEY_CONNECTION_PROFILES = stringPreferencesKey("connection_profiles_v1")
    }
}

class FoundationConnectionRepository(
    private val store: ConnectionProfileStore,
    private val gatewayRegistry: ProviderGatewayRegistry,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ConnectionRepository {

    override val connections: Flow<List<ProviderConnectionProfile>> = store.profiles

    override suspend fun saveConnection(draft: ProviderConnectionDraft): ConnectionMutationResult {
        return when (val validation = EndpointValidator.validate(draft)) {
            is EndpointValidationResult.Invalid -> {
                ConnectionMutationResult.ValidationError(validation.errors)
            }
            is EndpointValidationResult.Valid -> {
                val existing = draft.id?.let { store.findById(it) }
                val effectiveAuth = if (draft.kind == ProviderKind.LOCAL_INFERENCE) {
                    AuthScheme.NONE_LOCAL
                } else {
                    draft.authScheme
                }
                val profile = ProviderConnectionProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    displayName = draft.displayName.trim(),
                    kind = draft.kind,
                    baseUrl = validation.normalizedBaseUrl,
                    authScheme = effectiveAuth,
                    credentialState = if (effectiveAuth == AuthScheme.NONE_LOCAL) {
                        CredentialStorageState.NOT_REQUIRED
                    } else {
                        CredentialStorageState.KEYSTORE_PENDING
                    },
                    status = ConnectionStatus.DRAFT_UNVERIFIED,
                    notes = draft.notes.trim(),
                    createdAtEpochMs = existing?.createdAtEpochMs ?: clock(),
                )
                store.upsert(profile)
                ConnectionMutationResult.Saved(profile)
            }
        }
    }

    override suspend fun deleteConnection(id: String) {
        store.remove(id)
    }

    override suspend fun probeConnection(id: String): GatewayProbeResult {
        val profile = store.findById(id)
            ?: return GatewayProbeResult.ValidationFailed(
                reasons = listOf("Connection configuration could not be found."),
            )
        val gateway = gatewayRegistry.gatewayFor(profile.kind)
        return gateway.probeConnection(profile)
    }

    override suspend fun clearAll() {
        store.clear()
    }
}
