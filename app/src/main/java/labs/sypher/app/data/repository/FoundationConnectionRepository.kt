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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultResult
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.FreeProviderPresets
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.LastProbeInfo
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.OAuthExpiryState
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
 * Storage abstraction holding strictly non-secret provider endpoint configuration metadata,
 * verification status, probe summaries, and discovered model descriptors.
 * Raw API credentials are NEVER accepted or persisted here.
 */
interface ConnectionProfileStore {
    val profiles: Flow<List<ProviderConnectionProfile>>
    suspend fun upsert(profile: ProviderConnectionProfile)
    suspend fun updateIfPresent(
        id: String,
        transform: (ProviderConnectionProfile) -> ProviderConnectionProfile,
    ): ProviderConnectionProfile?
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

    override suspend fun updateIfPresent(
        id: String,
        transform: (ProviderConnectionProfile) -> ProviderConnectionProfile,
    ): ProviderConnectionProfile? {
        var updatedProfile: ProviderConnectionProfile? = null
        state.update { existing ->
            val index = existing.indexOfFirst { it.id == id }
            if (index < 0) {
                existing
            } else {
                val updated = transform(existing[index])
                updatedProfile = updated
                existing.toMutableList().apply { set(index, updated) }
            }
        }
        return updatedProfile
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

@Serializable
private data class PersistedOAuthMetadataRecord(
    val providerId: String,
    val clientId: String? = null,
    val accountSubject: String? = null,
    val accountLabel: String? = null,
    val grantedScope: String? = null,
    val issuedAtEpochMs: Long? = null,
    val expiresAtEpochMs: Long? = null,
    val supportsRefresh: Boolean = false,
    val expiryState: String? = null,
    val questPollenOnly: Boolean? = null,
    val pollenBudget: Double? = null,
)

@Serializable
private data class PersistedConnectionRecord(
    val id: String,
    val displayName: String,
    val kind: String,
    val baseUrl: String,
    val authScheme: String,
    val customHeaderName: String? = null,
    val credentialAlias: String? = null,
    val credentialState: String,
    val status: String,
    val notes: String = "",
    val createdAtEpochMs: Long,
    val lastProbeInfo: PersistedLastProbeRecord? = null,
    val discoveredModels: List<PersistedModelRecord> = emptyList(),
    val presetId: String? = null,
    val billingMode: String? = null,
    val billingTier: String? = null,
    val billingConfidence: String? = null,
    val availabilityState: String? = null,
    val oauthMetadata: PersistedOAuthMetadataRecord? = null,
)

@Serializable
private data class PersistedLastProbeRecord(
    val probedAtEpochMs: Long,
    val succeeded: Boolean,
    val latencyMs: Long? = null,
    val discoveredModelCount: Int? = null,
    val summary: String,
)

@Serializable
private data class PersistedModelRecord(
    val id: String,
    val displayName: String,
    val sourceConnectionId: String,
    val sourceConnectionName: String = "",
    val ownedBy: String? = null,
    val category: String = DiscoveryCategory.CLOUD.name,
    val contextWindowTokens: Int? = null,
    val supportsStreaming: Boolean = true,
    val supportsTools: Boolean = false,
    val sourceId: String? = null,
    val upstreamModelId: String? = null,
    val billingTier: String? = null,
    val billingConfidence: String? = null,
    val billingAssertionNote: String? = null,
    val availabilityState: String? = null,
    val cooldownUntilEpochMs: Long? = null,
    val dailyRemainingHint: Int? = null,
    val supportsTextOutput: Boolean? = null,
    val localTrustState: String? = null,
)

class DataStoreConnectionProfileStore(
    private val dataStore: DataStore<Preferences>,
) : ConnectionProfileStore {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override val profiles: Flow<List<ProviderConnectionProfile>> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs -> readFromPreferences(prefs) }

    override suspend fun upsert(profile: ProviderConnectionProfile) {
        dataStore.edit { prefs ->
            val current = readFromPreferences(prefs).toMutableList()
            val index = current.indexOfFirst { it.id == profile.id }
            if (index >= 0) {
                current[index] = profile
            } else {
                current.add(0, profile)
            }
            writeToPreferences(prefs, current)
        }
    }

    override suspend fun updateIfPresent(
        id: String,
        transform: (ProviderConnectionProfile) -> ProviderConnectionProfile,
    ): ProviderConnectionProfile? {
        var updatedProfile: ProviderConnectionProfile? = null
        dataStore.edit { prefs ->
            val current = readFromPreferences(prefs).toMutableList()
            val index = current.indexOfFirst { it.id == id }
            if (index >= 0) {
                val updated = transform(current[index])
                updatedProfile = updated
                current[index] = updated
                writeToPreferences(prefs, current)
            }
        }
        return updatedProfile
    }

    override suspend fun remove(id: String) {
        dataStore.edit { prefs ->
            val current = readFromPreferences(prefs).filterNot { it.id == id }
            writeToPreferences(prefs, current)
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_CONNECTION_PROFILES_V2)
            prefs.remove(KEY_CONNECTION_PROFILES_V1)
        }
    }

    override suspend fun findById(id: String): ProviderConnectionProfile? =
        profiles.first().firstOrNull { it.id == id }

    private fun readFromPreferences(prefs: Preferences): List<ProviderConnectionProfile> {
        val rawV2 = prefs[KEY_CONNECTION_PROFILES_V2]
        if (!rawV2.isNullOrBlank()) {
            return decodeJsonList(rawV2)
        }
        val legacyV1 = prefs[KEY_CONNECTION_PROFILES_V1]
        if (!legacyV1.isNullOrBlank()) {
            return decodeLegacyV1List(legacyV1)
        }
        return emptyList()
    }

    private fun writeToPreferences(
        prefs: androidx.datastore.preferences.core.MutablePreferences,
        items: List<ProviderConnectionProfile>,
    ) {
        val encoded = json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(PersistedConnectionRecord.serializer()),
            items.map { it.toRecord() },
        )
        prefs[KEY_CONNECTION_PROFILES_V2] = encoded
        prefs.remove(KEY_CONNECTION_PROFILES_V1)
    }

    private fun decodeJsonList(raw: String): List<ProviderConnectionProfile> =
        runCatching {
            json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(PersistedConnectionRecord.serializer()),
                raw,
            ).mapNotNull { it.toDomainOrNull() }
        }.getOrDefault(emptyList())

    private fun decodeLegacyV1List(raw: String): List<ProviderConnectionProfile> {
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching {
                    val parts = line.split('|')
                    if (parts.size < 7) return@mapNotNull null
                    val kind = ProviderKind.valueOf(decodeBase64(parts[2]))
                    val authScheme = AuthScheme.valueOf(decodeBase64(parts[4]))
                    ProviderConnectionProfile(
                        id = decodeBase64(parts[0]),
                        displayName = decodeBase64(parts[1]),
                        kind = kind,
                        baseUrl = decodeBase64(parts[3]),
                        authScheme = authScheme,
                        customHeaderName = null,
                        credentialAlias = null,
                        credentialState = if (authScheme == AuthScheme.NONE_LOCAL) {
                            CredentialStorageState.NOT_REQUIRED
                        } else {
                            CredentialStorageState.KEYSTORE_PENDING
                        },
                        status = ConnectionStatus.DRAFT_UNVERIFIED,
                        notes = decodeBase64(parts[5]),
                        createdAtEpochMs = decodeBase64(parts[6]).toLong(),
                    )
                }.getOrNull()
            }
            .toList()
    }

    private fun ProviderConnectionProfile.toRecord(): PersistedConnectionRecord =
        PersistedConnectionRecord(
            id = id,
            displayName = displayName,
            kind = kind.name,
            baseUrl = baseUrl,
            authScheme = authScheme.name,
            customHeaderName = customHeaderName,
            credentialAlias = credentialAlias,
            credentialState = credentialState.name,
            status = status.name,
            notes = notes,
            createdAtEpochMs = createdAtEpochMs,
            lastProbeInfo = lastProbeInfo?.let {
                PersistedLastProbeRecord(
                    probedAtEpochMs = it.probedAtEpochMs,
                    succeeded = it.succeeded,
                    latencyMs = it.latencyMs,
                    discoveredModelCount = it.discoveredModelCount,
                    summary = it.summary,
                )
            },
            discoveredModels = discoveredModels.map { model ->
                PersistedModelRecord(
                    id = model.id,
                    displayName = model.displayName,
                    sourceConnectionId = model.sourceConnectionId,
                    sourceConnectionName = model.sourceConnectionName,
                    ownedBy = model.ownedBy,
                    category = model.category.name,
                    contextWindowTokens = model.contextWindowTokens,
                    supportsStreaming = model.supportsStreaming,
                    supportsTools = model.supportsTools,
                    sourceId = model.sourceId,
                    upstreamModelId = model.upstreamModelId,
                    billingTier = model.billingTier.name,
                    billingConfidence = model.billingConfidence.name,
                    billingAssertionNote = model.billingAssertionNote,
                    availabilityState = model.availabilityState.name,
                    cooldownUntilEpochMs = model.cooldownUntilEpochMs,
                    dailyRemainingHint = model.dailyRemainingHint,
                    supportsTextOutput = model.supportsTextOutput,
                    localTrustState = model.localTrustState?.wireName,
                )
            },
            presetId = presetId,
            billingMode = billingMode.name,
            billingTier = billingTier.name,
            billingConfidence = billingConfidence.name,
            availabilityState = availabilityState.name,
            oauthMetadata = oauthMetadata?.let {
                PersistedOAuthMetadataRecord(
                    providerId = it.providerId,
                    clientId = it.clientId,
                    accountSubject = it.subject,
                    accountLabel = it.username,
                    grantedScope = it.grantedScope,
                    issuedAtEpochMs = it.issuedAtEpochMs,
                    expiresAtEpochMs = it.expiresAtEpochMs,
                    supportsRefresh = it.supportsRefresh,
                    expiryState = it.effectiveExpiryState().name,
                    questPollenOnly = it.questPollenOnly,
                    pollenBudget = it.pollenBudget,
                )
            },
        )

    private fun PersistedConnectionRecord.toDomainOrNull(): ProviderConnectionProfile? =
        runCatching {
            val parsedKind = ProviderKind.valueOf(kind)
            val parsedAuth = AuthScheme.valueOf(authScheme)
            val parsedCredState = CredentialStorageState.entries.firstOrNull { it.name == credentialState }
                ?: if (parsedAuth == AuthScheme.NONE_LOCAL) {
                    CredentialStorageState.NOT_REQUIRED
                } else {
                    CredentialStorageState.KEYSTORE_PENDING
                }
            val parsedStatus = ConnectionStatus.entries.firstOrNull { it.name == status }
                ?: ConnectionStatus.DRAFT_UNVERIFIED

            ProviderConnectionProfile(
                id = id,
                displayName = displayName,
                kind = parsedKind,
                baseUrl = baseUrl,
                authScheme = parsedAuth,
                customHeaderName = customHeaderName,
                credentialAlias = credentialAlias,
                credentialState = parsedCredState,
                status = parsedStatus,
                notes = notes,
                createdAtEpochMs = createdAtEpochMs,
                lastProbeInfo = lastProbeInfo?.let {
                    LastProbeInfo(
                        probedAtEpochMs = it.probedAtEpochMs,
                        succeeded = it.succeeded,
                        latencyMs = it.latencyMs,
                        discoveredModelCount = it.discoveredModelCount,
                        summary = it.summary,
                    )
                },
                discoveredModels = discoveredModels.map { model ->
                    ModelDescriptor(
                        id = model.id,
                        displayName = model.displayName,
                        sourceConnectionId = model.sourceConnectionId,
                        sourceConnectionName = model.sourceConnectionName.ifBlank { displayName },
                        ownedBy = model.ownedBy,
                        category = DiscoveryCategory.entries.firstOrNull { it.name == model.category }
                            ?: DiscoveryCategory.CLOUD,
                        contextWindowTokens = model.contextWindowTokens,
                        supportsStreaming = model.supportsStreaming,
                        supportsTools = model.supportsTools,
                        sourceId = model.sourceId,
                        upstreamModelId = model.upstreamModelId,
                        billingTier = BillingTier.fromWire(model.billingTier),
                        billingConfidence = BillingConfidence.fromWire(model.billingConfidence),
                        billingAssertionNote = model.billingAssertionNote,
                        availabilityState = AvailabilityState.fromWire(model.availabilityState),
                        cooldownUntilEpochMs = model.cooldownUntilEpochMs,
                        dailyRemainingHint = model.dailyRemainingHint,
                        supportsTextOutput = model.supportsTextOutput,
                        localTrustState = model.localTrustState?.let { rawTrust ->
                            labs.sypher.app.domain.model.LocalModelTrustState.entries.firstOrNull {
                                it.wireName == rawTrust || it.name == rawTrust
                            }
                        },
                    )
                },
                presetId = presetId,
                billingMode = BillingMode.fromWire(billingMode),
                billingTier = BillingTier.fromWire(billingTier),
                billingConfidence = BillingConfidence.fromWire(billingConfidence),
                availabilityState = AvailabilityState.fromWire(availabilityState),
                oauthMetadata = oauthMetadata?.let {
                    val parsedExpiryState = when (it.expiryState?.trim()?.uppercase()) {
                        null -> if (it.expiresAtEpochMs != null) {
                            OAuthExpiryState.KNOWN
                        } else {
                            OAuthExpiryState.UNKNOWN
                        }
                        "KNOWN" -> if (it.expiresAtEpochMs != null) {
                            OAuthExpiryState.KNOWN
                        } else {
                            OAuthExpiryState.UNKNOWN
                        }
                        else -> OAuthExpiryState.UNKNOWN
                    }
                    OAuthConnectionMetadata(
                        providerId = it.providerId,
                        clientId = it.clientId,
                        subject = it.accountSubject,
                        username = it.accountLabel,
                        grantedScope = it.grantedScope,
                        issuedAtEpochMs = it.issuedAtEpochMs,
                        expiresAtEpochMs = it.expiresAtEpochMs,
                        supportsRefresh = it.supportsRefresh,
                        expiryState = parsedExpiryState,
                        questPollenOnly = it.questPollenOnly,
                        pollenBudget = it.pollenBudget,
                    )
                },
            )
        }.getOrNull()

    private fun decodeBase64(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    private companion object {
        val KEY_CONNECTION_PROFILES_V1 = stringPreferencesKey("connection_profiles_v1")
        val KEY_CONNECTION_PROFILES_V2 = stringPreferencesKey("connection_profiles_v2")
    }
}

class FoundationConnectionRepository(
    private val store: ConnectionProfileStore,
    private val gatewayRegistry: ProviderGatewayRegistry,
    private val credentialVault: CredentialVault,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ConnectionRepository {

    override val connections: Flow<List<ProviderConnectionProfile>> = store.profiles

    override suspend fun saveConnection(
        draft: ProviderConnectionDraft,
        apiKey: CharArray?,
        clearStoredCredential: Boolean,
    ): ConnectionMutationResult {
        try {
            val validation = EndpointValidator.validate(draft)
            if (validation is EndpointValidationResult.Invalid) {
                return ConnectionMutationResult.ValidationError(validation.errors)
            }
            val valid = validation as EndpointValidationResult.Valid

            val existing = draft.id?.let { store.findById(it) }
            val targetId = existing?.id ?: UUID.randomUUID().toString()
            val effectiveAuth = if (draft.kind == ProviderKind.LOCAL_INFERENCE) {
                AuthScheme.NONE_LOCAL
            } else {
                draft.authScheme
            }

            val hasNonBlankKeyInput = apiKey != null && apiKey.isNotEmpty() && apiKey.any { !it.isWhitespace() }
            if (hasNonBlankKeyInput && effectiveAuth != AuthScheme.NONE_LOCAL && !clearStoredCredential) {
                val invalidHeaderChar = apiKey!!.any { ch -> ch != '\t' && ch !in '\u0020'..'\u007e' }
                if (invalidHeaderChar) {
                    return ConnectionMutationResult.ValidationError(
                        listOf("API key contains unsupported control, newline, or non-ASCII characters."),
                    )
                }
            }

            var resolvedAlias: String? = null
            val resolvedCredState: CredentialStorageState = when {
                effectiveAuth == AuthScheme.NONE_LOCAL -> {
                    credentialVault.revokeCredential(targetId)
                    CredentialStorageState.NOT_REQUIRED
                }
                clearStoredCredential -> {
                    credentialVault.revokeCredential(targetId)
                    CredentialStorageState.KEYSTORE_PENDING
                }
                hasNonBlankKeyInput -> {
                    when (val storeResult = credentialVault.storeCredential(targetId, apiKey!!)) {
                        CredentialVaultResult.Stored -> {
                            resolvedAlias = "keystore:$targetId"
                            CredentialStorageState.KEYSTORE_SEALED
                        }
                        is CredentialVaultResult.Invalidated -> {
                            return ConnectionMutationResult.ValidationError(listOf(storeResult.reason))
                        }
                        is CredentialVaultResult.Unavailable -> {
                            return ConnectionMutationResult.ValidationError(listOf(storeResult.reason))
                        }
                        CredentialVaultResult.Cleared -> CredentialStorageState.KEYSTORE_PENDING
                    }
                }
                else -> {
                    when (credentialVault.credentialStatus(targetId)) {
                        CredentialRecordStatus.SEALED -> {
                            resolvedAlias = "keystore:$targetId"
                            CredentialStorageState.KEYSTORE_SEALED
                        }
                        CredentialRecordStatus.INVALIDATED -> CredentialStorageState.KEYSTORE_INVALIDATED
                        CredentialRecordStatus.MISSING -> CredentialStorageState.KEYSTORE_PENDING
                    }
                }
            }

            val preset = FreeProviderPresets.findById(draft.presetId)
            val resolvedPresetId = preset?.id?.wireId ?: draft.presetId?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedBillingMode = when {
                draft.billingMode != BillingMode.UNKNOWN -> draft.billingMode
                preset != null -> preset.billingMode
                existing != null -> existing.billingMode
                else -> BillingMode.UNKNOWN
            }
            val resolvedBillingTier = when {
                draft.billingTier != BillingTier.UNKNOWN -> draft.billingTier
                draft.kind == ProviderKind.LOCAL_INFERENCE -> BillingTier.FREE
                preset != null -> preset.billingTier
                existing != null -> existing.billingTier
                else -> BillingTier.UNKNOWN
            }
            val resolvedBillingConfidence = when {
                draft.billingConfidence != BillingConfidence.UNKNOWN -> draft.billingConfidence
                draft.kind == ProviderKind.LOCAL_INFERENCE -> BillingConfidence.VERIFIED_ZERO_PRICE
                preset != null -> preset.billingConfidence
                existing != null -> existing.billingConfidence
                else -> BillingConfidence.UNKNOWN
            }
            val resolvedOauthMetadata = when {
                effectiveAuth != AuthScheme.OAUTH_PKCE_KEYSTORE -> null
                draft.oauthMetadata != null -> draft.oauthMetadata
                else -> existing?.oauthMetadata
            }

            val endpointConfigChanged = existing == null ||
                existing.kind != draft.kind ||
                existing.baseUrl != valid.normalizedBaseUrl ||
                existing.authScheme != effectiveAuth ||
                existing.customHeaderName != valid.normalizedCustomHeaderName ||
                existing.presetId != resolvedPresetId ||
                existing.billingMode != resolvedBillingMode ||
                existing.oauthMetadata != resolvedOauthMetadata ||
                hasNonBlankKeyInput ||
                clearStoredCredential

            val resolvedStatus = when {
                endpointConfigChanged -> ConnectionStatus.DRAFT_UNVERIFIED
                else -> existing!!.status
            }

            val resolvedAvailability = when {
                endpointConfigChanged -> AvailabilityState.UNCONFIGURED
                existing?.isAuthExpired(clock()) == true -> AvailabilityState.EXPIRED_AUTH
                else -> existing?.availabilityState ?: AvailabilityState.UNCONFIGURED
            }

            val profile = ProviderConnectionProfile(
                id = targetId,
                displayName = draft.displayName.trim(),
                kind = draft.kind,
                baseUrl = valid.normalizedBaseUrl,
                authScheme = effectiveAuth,
                customHeaderName = valid.normalizedCustomHeaderName,
                credentialAlias = resolvedAlias,
                credentialState = resolvedCredState,
                status = resolvedStatus,
                notes = draft.notes.trim(),
                createdAtEpochMs = existing?.createdAtEpochMs ?: clock(),
                lastProbeInfo = if (endpointConfigChanged) null else existing?.lastProbeInfo,
                discoveredModels = if (endpointConfigChanged) emptyList() else existing?.discoveredModels.orEmpty(),
                presetId = resolvedPresetId,
                billingMode = resolvedBillingMode,
                billingTier = resolvedBillingTier,
                billingConfidence = resolvedBillingConfidence,
                availabilityState = resolvedAvailability,
                oauthMetadata = resolvedOauthMetadata,
            )
            store.upsert(profile)
            return ConnectionMutationResult.Saved(
                profile = profile,
                warnings = valid.warnings,
            )
        } finally {
            apiKey?.fill('\u0000')
        }
    }

    override suspend fun deleteConnection(id: String) {
        credentialVault.revokeCredential(id)
        store.remove(id)
    }

    override suspend fun clearCredential(id: String) {
        credentialVault.revokeCredential(id)
        store.updateIfPresent(id) { current ->
            current.copy(
                credentialAlias = null,
                credentialState = if (current.authScheme == AuthScheme.NONE_LOCAL) {
                    CredentialStorageState.NOT_REQUIRED
                } else {
                    CredentialStorageState.KEYSTORE_PENDING
                },
                status = ConnectionStatus.DRAFT_UNVERIFIED,
                lastProbeInfo = null,
                discoveredModels = emptyList(),
            )
        }
    }

    override suspend fun probeConnection(id: String): GatewayProbeResult {
        val current = store.findById(id)
            ?: return GatewayProbeResult.ValidationFailed(
                reasons = listOf("Connection configuration could not be found."),
            )

        val currentCredState = if (current.authScheme == AuthScheme.NONE_LOCAL) {
            CredentialStorageState.NOT_REQUIRED
        } else {
            when (credentialVault.credentialStatus(current.id)) {
                CredentialRecordStatus.SEALED -> CredentialStorageState.KEYSTORE_SEALED
                CredentialRecordStatus.INVALIDATED -> CredentialStorageState.KEYSTORE_INVALIDATED
                CredentialRecordStatus.MISSING -> CredentialStorageState.KEYSTORE_PENDING
            }
        }
        val profileForProbe = current.copy(credentialState = currentCredState)
        val gateway = gatewayRegistry.gatewayFor(profileForProbe.kind)
        val probeResult = gateway.probeConnection(profileForProbe)
        val now = clock()

        val refreshedCredState = if (
            probeResult is GatewayProbeResult.Failed &&
            probeResult.failure is GatewayFailure.CredentialUnavailable &&
            profileForProbe.authScheme != AuthScheme.NONE_LOCAL
        ) {
            when (credentialVault.credentialStatus(profileForProbe.id)) {
                CredentialRecordStatus.SEALED -> CredentialStorageState.KEYSTORE_SEALED
                CredentialRecordStatus.INVALIDATED -> CredentialStorageState.KEYSTORE_INVALIDATED
                CredentialRecordStatus.MISSING -> CredentialStorageState.KEYSTORE_PENDING
            }
        } else {
            currentCredState
        }

        store.updateIfPresent(id) { latest ->
            when (probeResult) {
                is GatewayProbeResult.Verified -> {
                    val models = probeResult.models.map { model ->
                        model.copy(sourceConnectionName = latest.displayName)
                    }
                    latest.copy(
                        credentialState = currentCredState,
                        status = ConnectionStatus.VERIFIED,
                        availabilityState = if (latest.isAuthExpired(now)) {
                            AvailabilityState.EXPIRED_AUTH
                        } else {
                            AvailabilityState.AVAILABLE
                        },
                        billingTier = when {
                            models.isNotEmpty() && models.all {
                                it.billingTier == BillingTier.FREE &&
                                    it.billingConfidence == BillingConfidence.VERIFIED_ZERO_PRICE
                            } -> BillingTier.FREE
                            models.any { it.billingTier == BillingTier.PAID } &&
                                models.any { it.billingTier == BillingTier.FREE } -> BillingTier.MIXED
                            models.isNotEmpty() && models.all { it.billingTier == BillingTier.PAID } ->
                                BillingTier.PAID
                            else -> latest.billingTier
                        },
                        lastProbeInfo = LastProbeInfo(
                            probedAtEpochMs = now,
                            succeeded = true,
                            latencyMs = probeResult.latencyMs,
                            discoveredModelCount = probeResult.models.size,
                            summary = probeResult.summary,
                        ),
                        discoveredModels = models,
                    )
                }
                is GatewayProbeResult.Failed -> latest.copy(
                    credentialState = refreshedCredState,
                    status = ConnectionStatus.PROBE_FAILED,
                    availabilityState = when {
                        latest.isAuthExpired(now) -> AvailabilityState.EXPIRED_AUTH
                        probeResult.failure is GatewayFailure.RateLimited -> AvailabilityState.COOLDOWN
                        probeResult.failure is GatewayFailure.Http &&
                            probeResult.failure.providerCode == "BILLING_MODE_FREE_ONLY_BLOCKED" ->
                            AvailabilityState.BILLING_BLOCKED
                        else -> AvailabilityState.UNKNOWN
                    },
                    lastProbeInfo = LastProbeInfo(
                        probedAtEpochMs = now,
                        succeeded = false,
                        latencyMs = probeResult.latencyMs,
                        discoveredModelCount = null,
                        summary = probeResult.failure.userMessage,
                    ),
                    discoveredModels = emptyList(),
                )
                is GatewayProbeResult.ValidationFailed -> latest.copy(
                    credentialState = currentCredState,
                    status = ConnectionStatus.INVALID_CONFIGURATION,
                    availabilityState = AvailabilityState.UNCONFIGURED,
                    lastProbeInfo = LastProbeInfo(
                        probedAtEpochMs = now,
                        succeeded = false,
                        latencyMs = null,
                        discoveredModelCount = null,
                        summary = probeResult.reasons.firstOrNull() ?: "Invalid configuration",
                    ),
                    discoveredModels = emptyList(),
                )
                is GatewayProbeResult.GatewayUnavailable -> latest.copy(
                    credentialState = currentCredState,
                    status = ConnectionStatus.GATEWAY_PENDING,
                    availabilityState = AvailabilityState.UNCONFIGURED,
                    lastProbeInfo = LastProbeInfo(
                        probedAtEpochMs = now,
                        succeeded = false,
                        latencyMs = null,
                        discoveredModelCount = null,
                        summary = probeResult.summary,
                    ),
                    discoveredModels = emptyList(),
                )
            }
        }

        return probeResult
    }

    override suspend fun clearAll() {
        val current = store.profiles.first()
        current.forEach { credentialVault.revokeCredential(it.id) }
        store.clear()
    }
}
