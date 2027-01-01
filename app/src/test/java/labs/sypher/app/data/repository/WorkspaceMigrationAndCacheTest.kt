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
import labs.sypher.app.data.cloud.CloudSessionMetadata
import labs.sypher.app.data.cloud.CloudSessionVault
import labs.sypher.app.data.cloud.DataStoreCloudSessionMetadataStore
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.DataStoreEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.data.preferences.DataStorePreferencesRepository
import labs.sypher.app.data.preferences.WorkspaceDataMigrator
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.CloudAccessMode
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class WorkspaceMigrationAndCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestKeyProvider : KeyMaterialProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }

        override fun getExistingKey(alias: String): SecretKey? = keys[alias]
        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private fun createDataStore(name: String, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { tempFolder.newFile("$name.preferences_pb") },
        )

    @Test
    fun `workspace migrator v4 preserves legacy v3 preferences connections and chat data`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("legacy_v3", dsScope)
            ds.edit { prefs ->
                prefs[stringPreferencesKey("theme_mode")] = "DARK"
                prefs[stringPreferencesKey("active_connection_id")] = "byok-conn-1"
                prefs[stringPreferencesKey("active_model_id")] = "claude-sonnet-4"
                prefs[stringPreferencesKey("chat_session_messages_v1")] = """[{"id":"m1"}]"""
                prefs[stringPreferencesKey("connection_profiles_v1")] = """[{"id":"byok-conn-1"}]"""
                prefs[stringPreferencesKey("agent_blueprints_v1")] = """[{"id":"ag-1"}]"""
            }

            WorkspaceDataMigrator.migrateIfNeeded(ds)
            // Idempotent second invocation
            WorkspaceDataMigrator.migrateIfNeeded(ds)

            val raw = ds.data.first()
            assertEquals(
                WorkspaceDataMigrator.CURRENT_SCHEMA_VERSION,
                raw[intPreferencesKey("workspace_schema_version")],
            )
            assertEquals("""[{"id":"m1"}]""", raw[stringPreferencesKey("chat_session_messages_v1")])
            assertEquals("""[{"id":"byok-conn-1"}]""", raw[stringPreferencesKey("connection_profiles_v1")])
            assertEquals("""[{"id":"ag-1"}]""", raw[stringPreferencesKey("agent_blueprints_v1")])

            val prefsRepo = DataStorePreferencesRepository(ds)
            prefsRepo.setHasChosenAccessMode(true)
            prefsRepo.setCloudEndpointOverride("https://cloud.sypherlabs.example")
            val loaded = prefsRepo.preferences.first()
            assertEquals(ThemeMode.DARK, loaded.themeMode)
            assertEquals("byok-conn-1", loaded.activeConnectionId)
            assertEquals("claude-sonnet-4", loaded.activeModelId)
            assertTrue(loaded.hasChosenAccessMode)
            assertEquals("https://cloud.sypherlabs.example", loaded.cloudEndpointOverride)
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `account scoped chat cache strictly isolates user ids and survives corrupt payloads`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("account_cache", dsScope)
            val cache = DataStoreAccountScopedChatCacheStore(ds)

            val convA = CloudConversationSummary(
                id = "conv-a1",
                title = "Alice Private Chat",
                activeModelId = "gpt-4o-mini",
                messageCount = 1,
                lastMessagePreview = "Secret Alice",
                createdAtEpochMs = 100L,
                updatedAtEpochMs = 200L,
            )
            val msgA = ChatMessage(
                id = "msg-a1",
                role = ChatRole.ASSISTANT,
                content = "Secret Alice",
                status = ChatMessageStatus.COMPLETED,
                statusLabel = "llama · Completed (fallback)",
                timestampEpochMs = 100L,
                sourceId = "groq-free",
                billingTier = BillingTier.FREE,
                upstreamModelId = "llama-3.3-70b-versatile",
                fallbackUsed = true,
            )
            val convB = CloudConversationSummary(
                id = "conv-b1",
                title = "Bob Chat",
                activeModelId = "claude-sonnet-4",
                messageCount = 1,
                lastMessagePreview = "Hello Bob",
                createdAtEpochMs = 300L,
                updatedAtEpochMs = 400L,
            )

            cache.saveConversations("user-alice", listOf(convA), "conv-a1")
            cache.saveConversationMessages("user-alice", "conv-a1", listOf(msgA))
            cache.saveConversations("user-bob", listOf(convB), "conv-b1")

            val snapAlice = cache.loadSnapshot("user-alice")
            val snapBob = cache.loadSnapshot("user-bob")
            assertEquals(listOf("conv-a1"), snapAlice.conversations.map { it.id })
            val restoredMsgA = snapAlice.messagesByConversation["conv-a1"]?.single()
            assertEquals("Secret Alice", restoredMsgA?.content)
            assertEquals("groq-free", restoredMsgA?.sourceId)
            assertEquals(BillingTier.FREE, restoredMsgA?.billingTier)
            assertEquals("llama-3.3-70b-versatile", restoredMsgA?.upstreamModelId)
            assertEquals(true, restoredMsgA?.fallbackUsed)
            assertEquals(listOf("conv-b1"), snapBob.conversations.map { it.id })
            assertNull(snapBob.messagesByConversation["conv-a1"])

            // Clearing Alice leaves Bob intact
            cache.clearUserCache("user-alice")
            assertTrue(cache.loadSnapshot("user-alice").conversations.isEmpty())
            assertEquals(listOf("conv-b1"), cache.loadSnapshot("user-bob").conversations.map { it.id })

            // Corrupt JSON resilience
            ds.edit { it[stringPreferencesKey("account_chat_cache_v4_user-corrupt")] = "{bad-json" }
            assertTrue(cache.loadSnapshot("user-corrupt").conversations.isEmpty())

            cache.clearAll()
            assertTrue(cache.loadSnapshot("user-bob").conversations.isEmpty())
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `cloud session vault seals tokens via keystore without exposing plaintext in datastore`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefsDs = createDataStore("session_meta", dsScope)
            val vaultDs = createDataStore("session_vault", dsScope)
            val vault = AndroidKeystoreCredentialVault(
                keyProvider = TestKeyProvider(),
                encryptedStore = DataStoreEncryptedCredentialStore(vaultDs),
                ioDispatcher = Dispatchers.IO,
            )
            val sessionVault = CloudSessionVault(
                credentialVault = vault,
                metadataStore = DataStoreCloudSessionMetadataStore(prefsDs),
            )

            val ok = sessionVault.saveSessionTokens(
                meta = CloudSessionMetadata(
                    mode = CloudAccessMode.SIGNED_IN,
                    sessionId = "sess-1",
                    userId = "user-1",
                    username = "alice",
                    accessExpiresAtEpochMs = 9999999999999L,
                    refreshExpiresAtEpochMs = 9999999999999L,
                ),
                accessToken = "super_secret_jwt_access_token",
                refreshToken = "sypher_rt_super_secret_refresh_token",
            )
            assertTrue(ok)
            assertTrue(sessionVault.hasSealedRefreshToken())
            assertEquals("super_secret_jwt_access_token", sessionVault.withAccessToken { it })
            assertEquals("sypher_rt_super_secret_refresh_token", sessionVault.withRefreshToken { it })

            // Plaintext tokens MUST NOT appear anywhere inside either DataStore
            val allPrefsText = prefsDs.data.first().asMap().values.joinToString("\n") +
                vaultDs.data.first().asMap().values.joinToString("\n")
            assertFalse(allPrefsText.contains("super_secret_jwt_access_token"))
            assertFalse(allPrefsText.contains("sypher_rt_super_secret_refresh_token"))

            val installId1 = sessionVault.getOrCreateInstallId()
            val installId2 = sessionVault.getOrCreateInstallId()
            assertNotNull(installId1)
            assertEquals(installId1, installId2)

            sessionVault.clearSession()
            assertNull(sessionVault.withAccessToken { it })
            assertNull(sessionVault.withRefreshToken { it })
            assertEquals(CloudAccessMode.GUEST, sessionVault.metadata.first().mode)
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `workspace migrator v5 upgrades v4 datastore non-destructively`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("upgrade_v4_to_v5", dsScope)
            ds.edit { prefs ->
                prefs[intPreferencesKey("workspace_schema_version")] = 4
                prefs[stringPreferencesKey("theme_mode")] = "LIGHT"
                prefs[stringPreferencesKey("active_connection_id")] = "__sypher_cloud__"
                prefs[stringPreferencesKey("active_model_id")] = "gemini-2.5-flash"
                prefs[stringPreferencesKey("cloud_endpoint_override_v4")] = "https://cloud.sypherlabs.example"
                prefs[stringPreferencesKey("connection_profiles_v1")] = """[{"id":"byok-1"}]"""
                prefs[stringPreferencesKey("chat_session_messages_v1")] = """[{"id":"old-1"}]"""
            }

            WorkspaceDataMigrator.migrateIfNeeded(ds)

            val raw = ds.data.first()
            assertEquals(WorkspaceDataMigrator.CURRENT_SCHEMA_VERSION, raw[intPreferencesKey("workspace_schema_version")])
            assertEquals(BillingMode.FREE_ONLY.name, raw[stringPreferencesKey("default_billing_mode_v6")])
            assertEquals("https://cloud.sypherlabs.example", raw[stringPreferencesKey("cloud_endpoint_override_v4")])
            assertEquals("""[{"id":"byok-1"}]""", raw[stringPreferencesKey("connection_profiles_v1")])
            assertEquals("""[{"id":"old-1"}]""", raw[stringPreferencesKey("chat_session_messages_v1")])
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `workspace migrator v6 upgrades v5 datastore non-destructively and defaults billing mode`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("upgrade_v5_to_v6", dsScope)
            ds.edit { prefs ->
                prefs[intPreferencesKey("workspace_schema_version")] = 5
                prefs[stringPreferencesKey("theme_mode")] = "DARK"
                prefs[stringPreferencesKey("active_connection_id")] = "conn-v5"
                prefs[stringPreferencesKey("connection_profiles_v2")] = """[{"id":"conn-v5"}]"""
                prefs[stringPreferencesKey("account_chat_cache_v4_u1")] = """{"userId":"u1"}"""
            }

            WorkspaceDataMigrator.migrateIfNeeded(ds)
            WorkspaceDataMigrator.migrateIfNeeded(ds)

            val raw = ds.data.first()
            assertEquals(WorkspaceDataMigrator.CURRENT_SCHEMA_VERSION, raw[intPreferencesKey("workspace_schema_version")])
            assertEquals(BillingMode.FREE_ONLY.name, raw[stringPreferencesKey("default_billing_mode_v6")])
            assertEquals("""[{"id":"conn-v5"}]""", raw[stringPreferencesKey("connection_profiles_v2")])
            assertEquals("""{"userId":"u1"}""", raw[stringPreferencesKey("account_chat_cache_v4_u1")])

            val prefsRepo = DataStorePreferencesRepository(ds)
            assertEquals(BillingMode.FREE_ONLY, prefsRepo.preferences.first().defaultBillingMode)
            prefsRepo.setDefaultBillingMode(BillingMode.ALLOW_PAID)
            assertEquals(BillingMode.ALLOW_PAID, prefsRepo.preferences.first().defaultBillingMode)
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `workspace migrator v7 upgrades v6 datastore non-destructively and preserves local model state`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore("upgrade_v6_to_v7", dsScope)
            ds.edit { prefs ->
                prefs[intPreferencesKey("workspace_schema_version")] = 6
                prefs[stringPreferencesKey("theme_mode")] = "DARK"
                prefs[stringPreferencesKey("default_billing_mode_v6")] = BillingMode.ALLOW_PAID.name
                prefs[stringPreferencesKey("local_installed_models_v1")] = """[{"id":"smollm-135m-instruct-q8"}]"""
            }

            WorkspaceDataMigrator.migrateIfNeeded(ds)
            WorkspaceDataMigrator.migrateIfNeeded(ds)

            val raw = ds.data.first()
            assertEquals(7, raw[intPreferencesKey("workspace_schema_version")])
            assertEquals(BillingMode.ALLOW_PAID.name, raw[stringPreferencesKey("default_billing_mode_v6")])
            assertEquals("""[{"id":"smollm-135m-instruct-q8"}]""", raw[stringPreferencesKey("local_installed_models_v1")])
            assertEquals("AUTO", raw[stringPreferencesKey("local_runtime_backend_v1")])
        } finally {
            dsScope.cancel()
        }
    }
}
