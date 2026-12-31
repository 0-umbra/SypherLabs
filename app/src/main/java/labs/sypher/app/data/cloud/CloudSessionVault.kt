package labs.sypher.app.data.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultResult
import labs.sypher.app.domain.model.CloudAccessMode
import java.io.IOException
import java.util.UUID

data class CloudSessionMetadata(
    val mode: CloudAccessMode = CloudAccessMode.GUEST,
    val sessionId: String? = null,
    val userId: String? = null,
    val username: String? = null,
    val guestId: String? = null,
    val accessExpiresAtEpochMs: Long = 0L,
    val refreshExpiresAtEpochMs: Long = 0L,
    val clientInstallId: String = "",
)

interface CloudSessionMetadataStore {
    val metadata: Flow<CloudSessionMetadata>
    suspend fun getOrCreateInstallId(): String
    suspend fun saveSession(meta: CloudSessionMetadata)
    suspend fun clearSessionExceptInstallId()
}

class InMemoryCloudSessionMetadataStore : CloudSessionMetadataStore {
    private val installId = UUID.randomUUID().toString()
    private val state = MutableStateFlow(CloudSessionMetadata(clientInstallId = installId))

    override val metadata: Flow<CloudSessionMetadata> = state

    override suspend fun getOrCreateInstallId(): String = installId

    override suspend fun saveSession(meta: CloudSessionMetadata) {
        state.value = meta.copy(clientInstallId = meta.clientInstallId.ifBlank { installId })
    }

    override suspend fun clearSessionExceptInstallId() {
        state.value = CloudSessionMetadata(clientInstallId = installId)
    }
}

class DataStoreCloudSessionMetadataStore(
    private val dataStore: DataStore<Preferences>,
) : CloudSessionMetadataStore {

    override val metadata: Flow<CloudSessionMetadata> = dataStore.data
        .catch { err -> if (err is IOException) emit(emptyPreferences()) else throw err }
        .map { prefs ->
            val mode = prefs[KEY_MODE]?.let { raw ->
                CloudAccessMode.entries.firstOrNull { it.name == raw }
            } ?: CloudAccessMode.GUEST
            CloudSessionMetadata(
                mode = mode,
                sessionId = prefs[KEY_SESSION_ID]?.takeIf { it.isNotBlank() },
                userId = prefs[KEY_USER_ID]?.takeIf { it.isNotBlank() },
                username = prefs[KEY_USERNAME]?.takeIf { it.isNotBlank() },
                guestId = prefs[KEY_GUEST_ID]?.takeIf { it.isNotBlank() },
                accessExpiresAtEpochMs = prefs[KEY_ACCESS_EXP] ?: 0L,
                refreshExpiresAtEpochMs = prefs[KEY_REFRESH_EXP] ?: 0L,
                clientInstallId = prefs[KEY_INSTALL_ID].orEmpty(),
            )
        }

    override suspend fun getOrCreateInstallId(): String {
        val current = metadata.first().clientInstallId
        if (current.isNotBlank()) return current
        val generated = UUID.randomUUID().toString()
        dataStore.edit { prefs ->
            if (prefs[KEY_INSTALL_ID].isNullOrBlank()) {
                prefs[KEY_INSTALL_ID] = generated
            }
        }
        return metadata.first().clientInstallId.ifBlank { generated }
    }

    override suspend fun saveSession(meta: CloudSessionMetadata) {
        dataStore.edit { prefs ->
            prefs[KEY_MODE] = meta.mode.name
            if (meta.sessionId.isNullOrBlank()) prefs.remove(KEY_SESSION_ID) else prefs[KEY_SESSION_ID] = meta.sessionId
            if (meta.userId.isNullOrBlank()) prefs.remove(KEY_USER_ID) else prefs[KEY_USER_ID] = meta.userId
            if (meta.username.isNullOrBlank()) prefs.remove(KEY_USERNAME) else prefs[KEY_USERNAME] = meta.username
            if (meta.guestId.isNullOrBlank()) prefs.remove(KEY_GUEST_ID) else prefs[KEY_GUEST_ID] = meta.guestId
            prefs[KEY_ACCESS_EXP] = meta.accessExpiresAtEpochMs
            prefs[KEY_REFRESH_EXP] = meta.refreshExpiresAtEpochMs
            if (meta.clientInstallId.isNotBlank()) prefs[KEY_INSTALL_ID] = meta.clientInstallId
        }
    }

    override suspend fun clearSessionExceptInstallId() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_MODE)
            prefs.remove(KEY_SESSION_ID)
            prefs.remove(KEY_USER_ID)
            prefs.remove(KEY_USERNAME)
            prefs.remove(KEY_GUEST_ID)
            prefs.remove(KEY_ACCESS_EXP)
            prefs.remove(KEY_REFRESH_EXP)
        }
    }

    private companion object {
        val KEY_MODE = stringPreferencesKey("sypher_cloud_mode_v4")
        val KEY_SESSION_ID = stringPreferencesKey("sypher_cloud_session_id_v4")
        val KEY_USER_ID = stringPreferencesKey("sypher_cloud_user_id_v4")
        val KEY_USERNAME = stringPreferencesKey("sypher_cloud_username_v4")
        val KEY_GUEST_ID = stringPreferencesKey("sypher_cloud_guest_id_v4")
        val KEY_ACCESS_EXP = longPreferencesKey("sypher_cloud_access_exp_v4")
        val KEY_REFRESH_EXP = longPreferencesKey("sypher_cloud_refresh_exp_v4")
        val KEY_INSTALL_ID = stringPreferencesKey("sypher_cloud_install_id_v4")
    }
}

/**
 * Seals Sypher Cloud access and refresh tokens strictly inside the Keystore-backed
 * [CredentialVault] (AES-256-GCM), while storing only non-secret session identity
 * metadata in [CloudSessionMetadataStore].
 */
class CloudSessionVault(
    private val credentialVault: CredentialVault,
    private val metadataStore: CloudSessionMetadataStore,
) {
    val metadata: Flow<CloudSessionMetadata> = metadataStore.metadata

    suspend fun getOrCreateInstallId(): String = metadataStore.getOrCreateInstallId()

    suspend fun saveSessionTokens(
        meta: CloudSessionMetadata,
        accessToken: String,
        refreshToken: String,
    ): Boolean {
        val accessChars = accessToken.toCharArray()
        val refreshChars = refreshToken.toCharArray()
        return try {
            val accessSealed = credentialVault.storeCredential(ALIAS_ACCESS_TOKEN, accessChars)
            val refreshSealed = credentialVault.storeCredential(ALIAS_REFRESH_TOKEN, refreshChars)
            if (accessSealed is CredentialVaultResult.Stored &&
                refreshSealed is CredentialVaultResult.Stored
            ) {
                val installId = metadataStore.getOrCreateInstallId()
                metadataStore.saveSession(meta.copy(clientInstallId = installId))
                true
            } else {
                clearSession()
                false
            }
        } finally {
            accessChars.fill('\u0000')
            refreshChars.fill('\u0000')
        }
    }

    suspend fun <T> withAccessToken(block: suspend (String) -> T): T? {
        val result = credentialVault.withCredential(ALIAS_ACCESS_TOKEN) { chars ->
            block(String(chars))
        }
        return (result as? CredentialUseResult.Success)?.value
    }

    suspend fun <T> withRefreshToken(block: suspend (String) -> T): T? {
        val result = credentialVault.withCredential(ALIAS_REFRESH_TOKEN) { chars ->
            block(String(chars))
        }
        return (result as? CredentialUseResult.Success)?.value
    }

    suspend fun hasSealedRefreshToken(): Boolean =
        credentialVault.hasCredential(ALIAS_REFRESH_TOKEN)

    suspend fun clearSession() {
        runCatching { credentialVault.revokeCredential(ALIAS_ACCESS_TOKEN) }
        runCatching { credentialVault.revokeCredential(ALIAS_REFRESH_TOKEN) }
        metadataStore.clearSessionExceptInstallId()
    }

    companion object {
        const val ALIAS_ACCESS_TOKEN = "sypher_cloud_access_token_v4"
        const val ALIAS_REFRESH_TOKEN = "sypher_cloud_refresh_token_v4"
    }
}
