package labs.sypher.app.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import labs.sypher.app.data.gateway.DataStoreEncryptedCredentialStore
import labs.sypher.app.data.gateway.EncryptedCredentialRecord
import labs.sypher.app.data.preferences.DataStorePreferencesRepository
import labs.sypher.app.data.preferences.WorkspaceDataMigrator
import labs.sypher.app.domain.model.AgentBlueprint
import labs.sypher.app.domain.model.AgentExecutionMode
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.LastProbeInfo
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ReasoningPreset
import labs.sypher.app.domain.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataStorePersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDataStore(name: String, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { tempFolder.newFile("$name.preferences_pb") },
        )

    @Test
    fun `preferences repository persists theme active selection and onboarding`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("prefs", dsScope)
            val repo = DataStorePreferencesRepository(ds)

            repo.setThemeMode(ThemeMode.DARK)
            repo.setCompactDensity(true)
            repo.setShowTechnicalDetails(false)
            repo.markStepCompleted(OnboardingStepId.CONFIGURE_CONNECTION)
            repo.setActiveSelection(connectionId = "conn-42", modelId = "gpt-4o-mini")

            val prefs = repo.preferences.first()
            assertEquals(ThemeMode.DARK, prefs.themeMode)
            assertTrue(prefs.compactDensity)
            assertEquals(false, prefs.showTechnicalDetails)
            assertTrue(OnboardingStepId.CONFIGURE_CONNECTION in prefs.completedSteps)
            assertEquals("conn-42", prefs.activeConnectionId)
            assertEquals("gpt-4o-mini", prefs.activeModelId)

            repo.setActiveSelection(null, null)
            val cleared = repo.preferences.first()
            assertNull(cleared.activeConnectionId)
            assertNull(cleared.activeModelId)
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `connection profile store persists status custom header probe info models and special chars`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("connections", dsScope)
            val store = DataStoreConnectionProfileStore(ds)

            val profile = ProviderConnectionProfile(
                id = "conn-1",
                displayName = "Staging | Proxy \"Alpha\"",
                kind = ProviderKind.CUSTOM_BASE_URL,
                baseUrl = "https://proxy.example.com/v1",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "x-sypher-key",
                credentialAlias = "keystore:conn-1",
                credentialState = CredentialStorageState.KEYSTORE_SEALED,
                status = ConnectionStatus.VERIFIED,
                notes = "Line 1\nLine 2 | pipe",
                createdAtEpochMs = 123456L,
                lastProbeInfo = LastProbeInfo(
                    probedAtEpochMs = 200000L,
                    succeeded = true,
                    latencyMs = 42L,
                    discoveredModelCount = 1,
                    summary = "Verified (42 ms) · 1 model discovered",
                ),
                discoveredModels = listOf(
                    ModelDescriptor(
                        id = "deepseek-r1",
                        displayName = "DeepSeek R1",
                        sourceConnectionId = "conn-1",
                        sourceConnectionName = "Staging | Proxy \"Alpha\"",
                        ownedBy = "deepseek",
                        category = DiscoveryCategory.CLOUD,
                        contextWindowTokens = 64000,
                    ),
                ),
            )

            store.upsert(profile)
            val restored = store.findById("conn-1")
            assertNotNull(restored)
            assertEquals(profile.displayName, restored!!.displayName)
            assertEquals(ConnectionStatus.VERIFIED, restored.status)
            assertEquals("x-sypher-key", restored.customHeaderName)
            assertEquals(42L, restored.lastProbeInfo?.latencyMs)
            assertEquals("deepseek-r1", restored.discoveredModels.single().id)
            assertEquals(profile.notes, restored.notes)

            val updated = store.updateIfPresent("conn-1") {
                it.copy(status = ConnectionStatus.PROBE_FAILED)
            }
            assertEquals(ConnectionStatus.PROBE_FAILED, updated?.status)
            assertEquals(ConnectionStatus.PROBE_FAILED, store.findById("conn-1")?.status)
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `agent blueprint and chat history stores survive serialization and corrupt payloads`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("workspace", dsScope)
            val agentStore = DataStoreAgentBlueprintStore(ds)
            val chatStore = DataStoreChatHistoryStore(ds)

            val blueprint = AgentBlueprint(
                id = "agent-1",
                name = "Auditor | v2",
                roleSummary = "Security check",
                systemDirective = "Verify TLS\nand Keystore bounds",
                executionMode = AgentExecutionMode.WORKFLOW_PIPELINE,
                reasoningPreset = ReasoningPreset.PRECISE,
                updatedAtEpochMs = 999L,
            )
            agentStore.upsert(blueprint)
            assertEquals(blueprint, agentStore.findById("agent-1"))

            val userMsg = ChatMessage(
                id = "m-1",
                role = ChatRole.USER,
                content = "Hello\nWorld | Test",
                status = ChatMessageStatus.COMPLETED,
                statusLabel = "You",
                timestampEpochMs = 100L,
                modelId = "gpt-4o-mini",
                connectionId = "conn-1",
            )
            val assistantMsg = ChatMessage(
                id = "m-2",
                role = ChatRole.ASSISTANT,
                content = "Partial output",
                status = ChatMessageStatus.CANCELLED,
                statusLabel = "gpt-4o-mini · Cancelled",
                timestampEpochMs = 101L,
                modelId = "gpt-4o-mini",
                connectionId = "conn-1",
                errorDetail = "Cancelled mid-stream.",
                retryable = true,
                inputTokens = 21,
                outputTokens = 12,
                totalTokens = 33,
            )
            chatStore.append(userMsg)
            chatStore.append(assistantMsg)

            val messages = chatStore.messages.first()
            assertEquals(2, messages.size)
            assertEquals(ChatMessageStatus.CANCELLED, messages[1].status)
            assertTrue(messages[1].retryable)
            assertEquals(21, messages[1].inputTokens)
            assertEquals(12, messages[1].outputTokens)
            assertEquals(33, messages[1].totalTokens)

            // Corrupt JSON resilience
            ds.edit { prefs ->
                prefs[stringPreferencesKey("chat_session_messages_v1")] = "{corrupt"
            }
            assertTrue(chatStore.messages.first().isEmpty())
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `encrypted credential store writes and deletes ciphertext blobs without plaintext`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("vault", dsScope)
            val store = DataStoreEncryptedCredentialStore(ds)

            val record = EncryptedCredentialRecord(ivBase64 = "aXY=", ciphertextBase64 = "Y2lwaGVy")
            store.writeRecord("conn-1", record)
            assertEquals(record, store.readRecord("conn-1"))

            store.removeRecord("conn-1")
            assertNull(store.readRecord("conn-1"))

            // Corrupt JSON in encrypted store yields null safely (treated as unrecoverable)
            ds.edit { prefs ->
                prefs[stringPreferencesKey("vault_entry_conn-corrupt")] = "{not-valid-json"
            }
            assertNull(store.readRecord("conn-corrupt"))
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `oauth expiry metadata persists across datastore reloads and migration while legacy unverified states become unknown`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("oauth_meta", dsScope)
            val store = DataStoreConnectionProfileStore(ds)

            val knownProfile = ProviderConnectionProfile(
                id = "conn-poll-known",
                displayName = "Pollinations Authoritative",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://gen.pollinations.ai/v1",
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                credentialAlias = "keystore:conn-poll-known",
                credentialState = CredentialStorageState.KEYSTORE_SEALED,
                status = ConnectionStatus.VERIFIED,
                notes = "",
                createdAtEpochMs = 1_000L,
                presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                billingMode = BillingMode.ALLOW_PAID,
                oauthMetadata = OAuthConnectionMetadata(
                    providerId = "pollinations",
                    subject = "user-42",
                    username = "pollen_dev",
                    grantedScope = "profile",
                    issuedAtEpochMs = 1_000L,
                    expiresAtEpochMs = 500_000L,
                    supportsRefresh = false,
                    expiryState = OAuthExpiryState.KNOWN,
                    questPollenOnly = false,
                    pollenBudget = 5.0,
                ),
            )
            store.upsert(knownProfile)

            // Simulate v5 -> v6 workspace migration with existing connection_profiles_v2
            ds.edit { prefs ->
                prefs[intPreferencesKey("workspace_schema_version")] = 5
            }
            WorkspaceDataMigrator.migrateIfNeeded(ds)

            // Re-instantiate DataStoreConnectionProfileStore to confirm disk reload + migration preserves fields
            val reloaded = DataStoreConnectionProfileStore(ds).findById("conn-poll-known")!!
            assertEquals(OAuthExpiryState.KNOWN, reloaded.oauthMetadata?.expiryState)
            assertEquals(OAuthExpiryState.KNOWN, reloaded.oauthMetadata?.effectiveExpiryState())
            assertEquals(500_000L, reloaded.oauthMetadata?.expiresAtEpochMs)
            assertEquals(1_000L, reloaded.oauthMetadata?.issuedAtEpochMs)
            assertEquals(false, reloaded.oauthMetadata?.questPollenOnly)
            assertEquals(5.0, reloaded.oauthMetadata?.pollenBudget ?: 0.0, 0.001)
            assertFalse(reloaded.isAuthExpired(nowEpochMs = 100_000L))
            assertTrue(reloaded.isAuthExpired(nowEpochMs = 600_000L))

            // Legacy CONSERVATIVE_FALLBACK, missing expiryState/expiresAt, and corrupt expiryState all resolve to UNKNOWN (fail closed)
            val legacyJson = """
                [
                  {"id":"legacy-oauth-missing","displayName":"Legacy Missing","kind":"OPENAI_COMPATIBLE","baseUrl":"https://gen.pollinations.ai/v1","authScheme":"OAUTH_PKCE_KEYSTORE","credentialState":"KEYSTORE_SEALED","status":"VERIFIED","createdAtEpochMs":1,"oauthMetadata":{"providerId":"pollinations"}},
                  {"id":"legacy-oauth-fallback","displayName":"Legacy Fallback","kind":"OPENAI_COMPATIBLE","baseUrl":"https://gen.pollinations.ai/v1","authScheme":"OAUTH_PKCE_KEYSTORE","credentialState":"KEYSTORE_SEALED","status":"VERIFIED","createdAtEpochMs":1,"oauthMetadata":{"providerId":"pollinations","issuedAtEpochMs":1,"expiresAtEpochMs":999999,"expiryState":"CONSERVATIVE_FALLBACK"}},
                  {"id":"legacy-oauth-bogus","displayName":"Legacy Bogus","kind":"OPENAI_COMPATIBLE","baseUrl":"https://gen.pollinations.ai/v1","authScheme":"OAUTH_PKCE_KEYSTORE","credentialState":"KEYSTORE_SEALED","status":"VERIFIED","createdAtEpochMs":1,"oauthMetadata":{"providerId":"pollinations","issuedAtEpochMs":1,"expiresAtEpochMs":999999,"expiryState":"BOGUS_STATE"}}
                ]
            """.trimIndent()
            ds.edit { prefs ->
                prefs[stringPreferencesKey("connection_profiles_v2")] = legacyJson
            }
            val migratedStore = DataStoreConnectionProfileStore(ds)
            listOf("legacy-oauth-missing", "legacy-oauth-fallback", "legacy-oauth-bogus").forEach { id ->
                val reloadedLegacy = migratedStore.findById(id)!!
                assertEquals(OAuthExpiryState.UNKNOWN, reloadedLegacy.oauthMetadata?.expiryState)
                assertEquals(OAuthExpiryState.UNKNOWN, reloadedLegacy.oauthMetadata?.effectiveExpiryState())
                assertTrue("Expected $id to be treated as expired/invalid", reloadedLegacy.isAuthExpired(nowEpochMs = 2L))
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `live model catalog marks blocked billing models and unknown oauth expiry fail closed`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("catalog_guard", dsScope)
            val store = DataStoreConnectionProfileStore(ds)
            val stubRepo = object : labs.sypher.app.domain.repository.ConnectionRepository {
                override val connections = store.profiles
                override suspend fun saveConnection(
                    draft: labs.sypher.app.domain.model.ProviderConnectionDraft,
                    apiKey: CharArray?,
                    clearStoredCredential: Boolean,
                ) = error("unused")

                override suspend fun probeConnection(id: String) = error("unused")
                override suspend fun clearCredential(id: String) = Unit
                override suspend fun deleteConnection(id: String) = Unit
                override suspend fun clearAll() = Unit
            }

            // Simulate a previously persisted Pollinations FREE_ONLY connection and an UNKNOWN-expiry connection
            store.upsert(
                ProviderConnectionProfile(
                    id = "poll-free-blocked",
                    displayName = "Pollinations Legacy Free",
                    kind = ProviderKind.OPENAI_COMPATIBLE,
                    baseUrl = "https://gen.pollinations.ai/v1",
                    authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                    credentialState = CredentialStorageState.KEYSTORE_SEALED,
                    status = ConnectionStatus.VERIFIED,
                    notes = "",
                    createdAtEpochMs = 1L,
                    presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                    billingMode = BillingMode.FREE_ONLY,
                    oauthMetadata = OAuthConnectionMetadata(
                        providerId = "pollinations",
                        issuedAtEpochMs = 1L,
                        expiresAtEpochMs = 999_999L,
                        expiryState = OAuthExpiryState.KNOWN,
                    ),
                    discoveredModels = listOf(
                        ModelDescriptor(
                            id = "openai",
                            displayName = "openai",
                            sourceConnectionId = "poll-free-blocked",
                            billingTier = BillingTier.UNKNOWN,
                            billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
                            availabilityState = AvailabilityState.AVAILABLE,
                        ),
                    ),
                ),
            )
            store.upsert(
                ProviderConnectionProfile(
                    id = "poll-unknown-exp",
                    displayName = "Pollinations Unknown Expiry",
                    kind = ProviderKind.OPENAI_COMPATIBLE,
                    baseUrl = "https://gen.pollinations.ai/v1",
                    authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                    credentialState = CredentialStorageState.KEYSTORE_SEALED,
                    status = ConnectionStatus.VERIFIED,
                    notes = "",
                    createdAtEpochMs = 1L,
                    presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                    billingMode = BillingMode.ALLOW_PAID,
                    oauthMetadata = OAuthConnectionMetadata(
                        providerId = "pollinations",
                        issuedAtEpochMs = 1L,
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                    ),
                    discoveredModels = listOf(
                        ModelDescriptor(
                            id = "claude",
                            displayName = "claude",
                            sourceConnectionId = "poll-unknown-exp",
                            availabilityState = AvailabilityState.AVAILABLE,
                        ),
                    ),
                ),
            )

            val catalog = LiveModelCatalogRepository(
                connectionRepository = stubRepo,
                clock = { 10_000L },
            )
            val ready = catalog.observeCatalog("", DiscoveryCategory.ALL).first() as ModelCatalogState.Ready
            val blockedModel = ready.models.first { it.sourceConnectionId == "poll-free-blocked" }
            val unknownExpModel = ready.models.first { it.sourceConnectionId == "poll-unknown-exp" }
            assertEquals(AvailabilityState.BILLING_BLOCKED, blockedModel.availabilityState)
            assertEquals(AvailabilityState.EXPIRED_AUTH, unknownExpModel.availabilityState)
            assertFalse(blockedModel.isSelectableInCatalog)
            assertFalse(unknownExpModel.isSelectableInCatalog)
        } finally {
            dsScope.cancel()
        }
    }
}
