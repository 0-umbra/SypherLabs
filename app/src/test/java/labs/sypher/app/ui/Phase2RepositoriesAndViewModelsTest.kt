package labs.sypher.app.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.InMemoryEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.oauth.InMemoryOAuthPendingStore
import labs.sypher.app.data.oauth.PollinationsOAuthConfig
import labs.sypher.app.data.oauth.PollinationsOAuthCoordinator
import labs.sypher.app.data.repository.FoundationAgentRepository
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.InMemoryAgentBlueprintStore
import labs.sypher.app.data.repository.InMemoryChatHistoryStore
import labs.sypher.app.data.repository.InMemoryConnectionProfileStore
import labs.sypher.app.data.repository.LiveModelCatalogRepository
import labs.sypher.app.data.repository.PersistentChatRepository
import labs.sypher.app.data.repository.ChatHistoryStore
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.ui.screens.agents.AgentsViewModel
import labs.sypher.app.ui.screens.chat.ChatViewModel
import labs.sypher.app.ui.screens.connections.ConnectionsViewModel
import labs.sypher.app.ui.screens.dashboard.DashboardViewModel
import labs.sypher.app.ui.screens.discover.DiscoverViewModel
import labs.sypher.app.ui.screens.settings.SettingsViewModel
import labs.sypher.app.ui.state.AsyncState
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    private val dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

class Phase2RepositoriesAndViewModelsTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private lateinit var vault: AndroidKeystoreCredentialVault
    private lateinit var prefsRepo: InMemoryPreferencesRepository
    private lateinit var connectionRepo: FoundationConnectionRepository
    private lateinit var catalogRepo: LiveModelCatalogRepository
    private lateinit var agentRepo: FoundationAgentRepository
    private lateinit var chatRepo: PersistentChatRepository
    private lateinit var repoScope: CoroutineScope

    private class InMemoryPreferencesRepository : PreferencesRepository {
        private val state = MutableStateFlow(UserPreferences())
        override val preferences = state

        override suspend fun setThemeMode(mode: ThemeMode) {
            state.value = state.value.copy(themeMode = mode)
        }

        override suspend fun setCompactDensity(enabled: Boolean) {
            state.value = state.value.copy(compactDensity = enabled)
        }

        override suspend fun setShowTechnicalDetails(enabled: Boolean) {
            state.value = state.value.copy(showTechnicalDetails = enabled)
        }

        override suspend fun markStepCompleted(stepId: OnboardingStepId) {
            state.value = state.value.copy(completedSteps = state.value.completedSteps + stepId)
        }

        override suspend fun toggleStepCompleted(stepId: OnboardingStepId) {
            val current = state.value.completedSteps
            state.value = state.value.copy(
                completedSteps = if (stepId in current) current - stepId else current + stepId,
            )
        }

        override suspend fun setActiveSelection(connectionId: String?, modelId: String?) {
            state.value = state.value.copy(activeConnectionId = connectionId, activeModelId = modelId)
        }

        override suspend fun setDefaultBillingMode(mode: BillingMode) {
            state.value = state.value.copy(defaultBillingMode = mode)
        }

        override suspend fun resetOnboarding() {
            state.value = state.value.copy(completedSteps = emptySet())
        }
    }

    private class JvmTestKeyProvider : KeyMaterialProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }

        override fun getExistingKey(alias: String): SecretKey? = keys[alias]
        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        vault = AndroidKeystoreCredentialVault(
            keyProvider = JvmTestKeyProvider(),
            encryptedStore = InMemoryEncryptedCredentialStore(),
            ioDispatcher = Dispatchers.IO,
        )
        val registry = Phase2ProviderGatewayRegistry(
            credentialVault = vault,
            clientFactory = ProviderHttpClientFactory(
                baseClient = OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
            ),
        )
        prefsRepo = InMemoryPreferencesRepository()
        connectionRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = registry,
            credentialVault = vault,
            clock = { 1_000L },
        )
        catalogRepo = LiveModelCatalogRepository(connectionRepo)
        agentRepo = FoundationAgentRepository(InMemoryAgentBlueprintStore(), clock = { 2_000L })
        chatRepo = PersistentChatRepository(
            historyStore = InMemoryChatHistoryStore(),
            connectionRepository = connectionRepo,
            preferencesRepository = prefsRepo,
            gatewayRegistry = registry,
            repositoryScope = repoScope,
            clock = { 3_000L },
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        server.shutdown()
    }

    @Test
    fun `chat rejects missing and unverified connections and activates after real probe`() = runBlocking {
        val rejected = chatRepo.sendMessage("Hello before setup")
        assertTrue(rejected is ChatDispatchResult.ProviderUnavailable)

        val secret = "sk-phase2-live".toCharArray()
        val saveResult = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Mock OpenAI",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = server.url("/v1").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
            apiKey = secret,
        )
        assertTrue(saveResult is ConnectionMutationResult.Saved)
        assertTrue(secret.all { it == '\u0000' })
        val savedId = (saveResult as ConnectionMutationResult.Saved).profile.id

        // Still unverified -> rejected!
        val rejectedUnverified = chatRepo.sendMessage("Hello while unverified")
        assertTrue(rejectedUnverified is ChatDispatchResult.ProviderUnavailable)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"object":"list","data":[{"id":"gpt-4o-mini"},{"id":"gpt-4.1"}]}"""),
        )
        val probe = connectionRepo.probeConnection(savedId)
        assertTrue(probe is GatewayProbeResult.Verified)

        val selection = chatRepo.activeSelection.first()
        assertTrue(selection is ActiveChatSelection.Ready)
        val ready = selection as ActiveChatSelection.Ready
        assertEquals("gpt-4o-mini", ready.model.id)

        // Editing the endpoint resets verified status back to draft!
        connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                id = savedId,
                displayName = "Mock OpenAI",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = server.url("/v2").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )
        val updated = connectionRepo.connections.first().single()
        assertEquals(ConnectionStatus.DRAFT_UNVERIFIED, updated.status)
        assertTrue(updated.discoveredModels.isEmpty())
    }

    @Test
    fun `chat streams cancels mid-stream and retries cleanly`() = runBlocking {
        val saveResult = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Stream Host",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = server.url("/v1").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
            apiKey = "sk-stream".toCharArray(),
        ) as ConnectionMutationResult.Saved
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"sypher-model"}]}"""))
        connectionRepo.probeConnection(saveResult.profile.id)

        // 1. Slow stream -> cancel after first delta
        val slowBody = Buffer().writeUtf8(
            """data: {"choices":[{"delta":{"content":"First"}}]}""" + "\n\n" +
                ": keepalive\n\n".repeat(150) +
                """data: {"choices":[{"delta":{"content":"Second"}}]}""" + "\n\n",
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(slowBody)
                .throttleBody(64, 150, TimeUnit.MILLISECONDS),
        )

        val dispatch = chatRepo.sendMessage("Tell me a story")
        assertTrue(dispatch is ChatDispatchResult.Started)

        withTimeout(10_000) {
            chatRepo.messages.first { it.lastOrNull()?.content?.isNotEmpty() == true }
            chatRepo.cancelActiveResponse()
        }

        val afterCancel = chatRepo.messages.first()
        assertEquals(2, afterCancel.size)
        assertEquals(ChatMessageStatus.CANCELLED, afterCancel.last().status)
        assertTrue(afterCancel.last().retryable)

        // 2. Retry succeeds cleanly without duplicating user prompt
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    """data: {"choices":[{"delta":{"content":"Complete answer"}}]}""" + "\n\n" +
                        """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        val retryResult = chatRepo.retryLastTurn()
        assertTrue(retryResult is ChatDispatchResult.Started)

        withTimeout(10_000) {
            while (chatRepo.isStreaming.first()) {
                delay(20)
            }
        }
        val afterRetry = chatRepo.messages.first()
        assertEquals(2, afterRetry.size)
        assertEquals(ChatMessageStatus.COMPLETED, afterRetry.last().status)
        assertEquals("Complete answer", afterRetry.last().content)
    }

    @Test
    fun `all viewmodels coordinate connections discovery chat dashboard agents and settings`() = runBlocking {
        val registry = Phase2ProviderGatewayRegistry(vault)
        val connectionsVm = ConnectionsViewModel(connectionRepo, registry, vault, prefsRepo)
        val discoverVm = DiscoverViewModel(catalogRepo, prefsRepo)
        val chatVm = ChatViewModel(chatRepo, connectionRepo, prefsRepo)
        val dashboardVm = DashboardViewModel(prefsRepo, connectionRepo, agentRepo)
        val agentsVm = AgentsViewModel(agentRepo)
        val settingsVm = SettingsViewModel(prefsRepo, connectionRepo, agentRepo, vault) {
            chatRepo.clearSession()
            connectionRepo.clearAll()
            agentRepo.clearAll()
            prefsRepo.setActiveSelection(null, null)
            prefsRepo.resetOnboarding()
        }

        val collectJobs = listOf(
            launch(start = CoroutineStart.UNDISPATCHED) { connectionsVm.uiState.collect {} },
            launch(start = CoroutineStart.UNDISPATCHED) { discoverVm.uiState.collect {} },
            launch(start = CoroutineStart.UNDISPATCHED) { chatVm.uiState.collect {} },
            launch(start = CoroutineStart.UNDISPATCHED) { dashboardVm.uiState.collect {} },
            launch(start = CoroutineStart.UNDISPATCHED) { agentsVm.uiState.collect {} },
            launch(start = CoroutineStart.UNDISPATCHED) { settingsVm.uiState.collect {} },
        )

        // Initially unconfigured
        withTimeout(10_000) {
            discoverVm.uiState.first { it.catalogState is ModelCatalogState.Unconfigured }
            chatVm.uiState.first { it.activeSelection is ActiveChatSelection.Unavailable }
        }

        // Add & save via ConnectionsViewModel
        connectionsVm.openNewConnection(ProviderKind.OPENAI_COMPATIBLE)
        connectionsVm.updateEditor {
            it.copy(
                displayName = "VM Gateway",
                baseUrl = server.url("/v1").toString(),
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "x-api-key",
                apiKeyInput = "sk-vm-secret",
            )
        }
        connectionsVm.saveEditor()

        val profile = withTimeout(10_000) {
            connectionsVm.uiState.first { it.editor == null && it.connections.size == 1 }.connections.single()
        }

        // Re-opening editor never exposes sealed secret
        connectionsVm.openEditConnection(profile)
        val reopenedEditor = withTimeout(5_000) {
            connectionsVm.uiState.first { it.editor?.editingId == profile.id }.editor!!
        }
        assertEquals("", reopenedEditor.apiKeyInput)
        assertTrue(reopenedEditor.hasExistingSealedKey)
        connectionsVm.dismissEditor()

        // Probe connection -> Discover & Chat become ready
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"alpha-1"},{"id":"beta-2"}]}"""),
        )
        connectionsVm.probeConnection(profile.id)

        withTimeout(10_000) {
            while (connectionsVm.uiState.value.probingIds.isNotEmpty() ||
                connectionsVm.uiState.value.connections.firstOrNull()?.isVerified != true
            ) {
                delay(20)
            }
        }

        val readyCatalog = withTimeout(10_000) {
            discoverVm.uiState.first { it.catalogState is ModelCatalogState.Ready }.catalogState as ModelCatalogState.Ready
        }
        assertEquals(2, readyCatalog.models.size)

        discoverVm.selectModel(readyCatalog.models[1])
        withTimeout(10_000) {
            chatVm.uiState.first {
                (it.activeSelection as? ActiveChatSelection.Ready)?.model?.id == "beta-2"
            }
        }

        discoverVm.onQueryChange("beta")
        discoverVm.onCategorySelected(DiscoveryCategory.CLOUD)
        val filtered = withTimeout(10_000) {
            discoverVm.uiState.first {
                val ready = it.catalogState as? ModelCatalogState.Ready
                ready != null && ready.models.size == 1
            }.catalogState as ModelCatalogState.Ready
        }
        assertEquals("beta-2", filtered.models.single().id)

        val dashReady = withTimeout(10_000) {
            dashboardVm.uiState.first { it is AsyncState.Ready } as AsyncState.Ready
        }
        assertEquals(1, dashReady.data.readiness.activeVerifiedConnections)
        assertEquals("2", dashReady.data.readiness.catalogStatusLabel)

        // Agent draft creation
        agentsVm.openNewBlueprint()
        agentsVm.updateEditor {
            it.copy(
                name = "Reviewer",
                roleSummary = "Checks PRs",
                systemDirective = "Verify correctness and security boundaries carefully.",
            )
        }
        agentsVm.saveEditor()
        withTimeout(10_000) {
            agentsVm.uiState.first { it.blueprints.size == 1 }
        }

        // Reset workspace from SettingsViewModel
        settingsVm.confirmResetWorkspace()
        withTimeout(10_000) {
            connectionsVm.uiState.first { it.connections.isEmpty() }
            agentsVm.uiState.first { it.blueprints.isEmpty() }
            chatVm.uiState.first { it.activeSelection is ActiveChatSelection.Unavailable }
        }

        collectJobs.forEach { it.cancel() }
    }

    @Test
    fun `chat repository persists terminal cancelled message even when store append suspends`() = runBlocking {
        val delegateStore = InMemoryChatHistoryStore()
        val slowAppendStore = object : ChatHistoryStore {
            override val messages = delegateStore.messages
            override suspend fun append(message: ChatMessage) {
                delay(120)
                delegateStore.append(message)
            }
            override suspend fun replaceAll(messages: List<ChatMessage>) = delegateStore.replaceAll(messages)
            override suspend fun clear() = delegateStore.clear()
        }
        val slowChatRepo = PersistentChatRepository(
            historyStore = slowAppendStore,
            connectionRepository = connectionRepo,
            preferencesRepository = prefsRepo,
            gatewayRegistry = Phase2ProviderGatewayRegistry(
                credentialVault = vault,
                clientFactory = ProviderHttpClientFactory(
                    baseClient = OkHttpClient.Builder()
                        .connectTimeout(2, TimeUnit.SECONDS)
                        .readTimeout(2, TimeUnit.SECONDS)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build(),
                ),
            ),
            repositoryScope = repoScope,
            clock = { 4_000L },
        )

        val saveResult = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Slow Store Host",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = server.url("/v1").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
            apiKey = "sk-slow-store".toCharArray(),
        ) as ConnectionMutationResult.Saved
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"gpt-4o"}]}"""))
        connectionRepo.probeConnection(saveResult.profile.id)

        val slowBody = Buffer().writeUtf8(
            """data: {"choices":[{"delta":{"content":"Working"}}]}""" + "\n\n" +
                ": keepalive\n\n".repeat(120),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(slowBody)
                .throttleBody(64, 150, TimeUnit.MILLISECONDS),
        )

        slowChatRepo.sendMessage("Test NonCancellable")
        withTimeout(10_000) {
            slowChatRepo.messages.first { it.lastOrNull()?.content == "Working" }
            slowChatRepo.cancelActiveResponse()
        }

        val persisted = delegateStore.messages.first()
        assertEquals(2, persisted.size)
        assertEquals(ChatMessageStatus.CANCELLED, persisted.last().status)
        assertEquals("Working", persisted.last().content)
    }

    @Test
    fun `chat repository enforces maxAssistantBufferChars safety cap`() = runBlocking {
        val registry = Phase2ProviderGatewayRegistry(
            credentialVault = vault,
            clientFactory = ProviderHttpClientFactory(
                baseClient = OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
            ),
        )
        val cappedChatRepo = PersistentChatRepository(
            historyStore = InMemoryChatHistoryStore(),
            connectionRepository = connectionRepo,
            preferencesRepository = prefsRepo,
            gatewayRegistry = registry,
            repositoryScope = repoScope,
            maxAssistantBufferChars = 10,
            clock = { 5_000L },
        )

        val saveResult = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Capped Stream Host",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = server.url("/v1").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
            apiKey = "sk-cap".toCharArray(),
        ) as ConnectionMutationResult.Saved
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"gpt-cap"}]}"""))
        connectionRepo.probeConnection(saveResult.profile.id)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    """data: {"choices":[{"delta":{"content":"123456"}}]}""" + "\n\n" +
                        """data: {"choices":[{"delta":{"content":"789012"}}]}""" + "\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        cappedChatRepo.sendMessage("Test cap")
        withTimeout(10_000) {
            while (cappedChatRepo.isStreaming.first()) {
                delay(20)
            }
        }
        val persisted = cappedChatRepo.messages.first()
        assertEquals(2, persisted.size)
        assertEquals(ChatMessageStatus.FAILED, persisted.last().status)
        assertEquals(false, persisted.last().retryable)
    }

    @Test
    fun `connection repository rejects invalid header chars in api key and clears input`() = runBlocking {
        val badSecret = "sk-bad\nheader".toCharArray()
        val result = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Bad Secret",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = server.url("/v1").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
            apiKey = badSecret,
        )
        assertTrue(result is ConnectionMutationResult.ValidationError)
        assertTrue(badSecret.all { it == '\u0000' })
    }

    @Test
    fun `connections viewmodel clears apiKeyInput when switching to NONE_LOCAL`() = runBlocking {
        val registry = Phase2ProviderGatewayRegistry(vault)
        val connectionsVm = ConnectionsViewModel(connectionRepo, registry, vault, prefsRepo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            connectionsVm.uiState.collect {}
        }
        try {
            connectionsVm.openNewConnection(ProviderKind.SELF_HOSTED)
            connectionsVm.updateEditor {
                it.copy(
                    authScheme = AuthScheme.BEARER_KEYSTORE,
                    apiKeyInput = "sk-temporary",
                )
            }
            val populated = withTimeout(5_000) {
                connectionsVm.uiState.first { it.editor?.apiKeyInput == "sk-temporary" }
            }
            assertEquals("sk-temporary", populated.editor?.apiKeyInput)

            connectionsVm.updateEditor { it.copy(authScheme = AuthScheme.NONE_LOCAL) }
            val cleared = withTimeout(5_000) {
                connectionsVm.uiState.first { it.editor?.authScheme == AuthScheme.NONE_LOCAL }
            }
            assertEquals("", cleared.editor?.apiKeyInput)
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `connections viewmodel requires explicit allow_paid opt_in before starting pollinations device flow`() = runBlocking {
        val clientFactory = ProviderHttpClientFactory(
            baseClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
        val coordinator = PollinationsOAuthCoordinator(
            credentialVault = vault,
            pendingStore = InMemoryOAuthPendingStore(),
            connectionRepository = connectionRepo,
            clientFactory = clientFactory,
            defaultConfig = PollinationsOAuthConfig(
                deviceCodeEndpoint = server.url("/api/device/code").toString(),
                tokenEndpoint = server.url("/api/oauth/token").toString(),
                userinfoEndpoint = server.url("/api/oauth/userinfo").toString(),
                accountKeyEndpoint = server.url("/api/account/key").toString(),
                inferenceBaseUrl = server.url("/v1").toString(),
            ),
            ioDispatcher = Dispatchers.IO,
        )
        val registry = Phase2ProviderGatewayRegistry(vault)
        val connectionsVm = ConnectionsViewModel(
            connectionRepository = connectionRepo,
            gatewayRegistry = registry,
            credentialVault = vault,
            preferencesRepository = prefsRepo,
            oauthCoordinator = coordinator,
        )
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            connectionsVm.uiState.collect {}
        }
        try {
            // With FREE_ONLY default, tapping Pollinations OAuth opens editor requiring explicit Allow Paid opt-in
            prefsRepo.setDefaultBillingMode(BillingMode.FREE_ONLY)
            val launchedUrls = mutableListOf<String>()
            connectionsVm.startPollinationsOAuth(null) { launchedUrls += it }

            val blockedEditor = withTimeout(5_000) {
                connectionsVm.uiState.first { it.editor != null }
            }.editor!!
            assertEquals(BillingMode.FREE_ONLY, blockedEditor.billingMode)
            assertTrue(blockedEditor.errors.isNotEmpty())
            assertEquals(0, server.requestCount)
            assertTrue(launchedUrls.isEmpty())

            // Switching to Allow Paid permits starting RFC 8628 Device Flow
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d-vm","user_code":"VM00-1234","verification_uri":"${server.url("/device")}","verification_uri_complete":"${server.url("/device?user_code=VM00-1234")}","expires_in":600,"interval":5}""",
                ),
            )
            connectionsVm.updateEditor { it.copy(billingMode = BillingMode.ALLOW_PAID) }
            connectionsVm.startPollinationsOAuth(null) { launchedUrls += it }

            withTimeout(5_000) {
                while (launchedUrls.isEmpty()) delay(20)
            }
            assertEquals(1, server.requestCount)
            assertEquals(server.url("/device?user_code=VM00-1234").toString(), launchedUrls.single())
            coordinator.cancelAuthorization()
        } finally {
            collectJob.cancel()
        }
    }
}
