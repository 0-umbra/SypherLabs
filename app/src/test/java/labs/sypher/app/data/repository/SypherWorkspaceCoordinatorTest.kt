package labs.sypher.app.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.cloud.CloudSessionVault
import labs.sypher.app.data.cloud.InMemoryCloudSessionMetadataStore
import labs.sypher.app.data.cloud.SypherCloudApiClient
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.InMemoryEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ChatUnavailableReason
import labs.sypher.app.domain.model.CloudAuthResult
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GuestTransferOutcome
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SypherWorkspaceCoordinatorTest {

    private lateinit var cloudServer: MockWebServer
    private lateinit var byokServer: MockWebServer
    private lateinit var vault: AndroidKeystoreCredentialVault
    private lateinit var prefsRepo: InMemoryPreferencesRepository
    private lateinit var connectionRepo: FoundationConnectionRepository
    private lateinit var byokChatRepo: PersistentChatRepository
    private lateinit var accountCache: InMemoryAccountScopedChatCacheStore
    private lateinit var sessionVault: CloudSessionVault
    private lateinit var scope: CoroutineScope
    private lateinit var recordedPaths: CopyOnWriteArrayList<String>

    private class InMemoryPreferencesRepository(initial: UserPreferences = UserPreferences()) : PreferencesRepository {
        private val state = MutableStateFlow(initial)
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
            val cur = state.value.completedSteps
            state.value = state.value.copy(completedSteps = if (stepId in cur) cur - stepId else cur + stepId)
        }

        override suspend fun setActiveSelection(connectionId: String?, modelId: String?) {
            state.value = state.value.copy(activeConnectionId = connectionId, activeModelId = modelId)
        }

        override suspend fun setHasChosenAccessMode(chosen: Boolean) {
            state.value = state.value.copy(hasChosenAccessMode = chosen)
        }

        override suspend fun setCloudEndpointOverride(url: String?) {
            state.value = state.value.copy(cloudEndpointOverride = url)
        }

        override suspend fun resetOnboarding() {
            state.value = state.value.copy(completedSteps = emptySet())
        }
    }

    private class JvmKeyProvider : KeyMaterialProvider {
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
        cloudServer = MockWebServer().apply { start() }
        byokServer = MockWebServer().apply { start() }
        recordedPaths = CopyOnWriteArrayList()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        vault = AndroidKeystoreCredentialVault(
            keyProvider = JvmKeyProvider(),
            encryptedStore = InMemoryEncryptedCredentialStore(),
            ioDispatcher = Dispatchers.IO,
        )
        val clientFactory = ProviderHttpClientFactory(
            baseClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
        val registry = Phase2ProviderGatewayRegistry(vault, clientFactory)
        prefsRepo = InMemoryPreferencesRepository()
        connectionRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = registry,
            credentialVault = vault,
            clock = { 100L },
        )
        byokChatRepo = PersistentChatRepository(
            historyStore = InMemoryChatHistoryStore(),
            connectionRepository = connectionRepo,
            preferencesRepository = prefsRepo,
            gatewayRegistry = registry,
            repositoryScope = scope,
            clock = { 200L },
        )
        accountCache = InMemoryAccountScopedChatCacheStore()
        sessionVault = CloudSessionVault(
            credentialVault = vault,
            metadataStore = InMemoryCloudSessionMetadataStore(),
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        cloudServer.shutdown()
        byokServer.shutdown()
    }

    private fun createCoordinator(
        buildUrl: String = cloudServer.url("").toString().trimEnd('/'),
        connRepo: FoundationConnectionRepository = connectionRepo,
        localModelRepository: LocalModelRepository? = null,
    ): SypherWorkspaceCoordinator {
        val clientFactory = ProviderHttpClientFactory(
            baseClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
        return SypherWorkspaceCoordinator(
            apiClient = SypherCloudApiClient(clientFactory = clientFactory),
            sessionVault = sessionVault,
            accountCacheStore = accountCache,
            preferencesRepository = prefsRepo,
            connectionRepository = connRepo,
            byokChatRepository = byokChatRepo,
            buildCloudBaseUrl = buildUrl,
            localModelRepository = localModelRepository,
            scope = scope,
            clock = { System.currentTimeMillis() },
        )
    }

    @Test
    fun `guest mode discovers enabled cloud models streams chat ephemerally and never persists to account store`() = runBlocking {
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedPaths.add("${request.method} $path")
                return when {
                    path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                        """
                        {
                          "mode":"guest",
                          "sessionId":"g-sess-1",
                          "guestId":"g-1",
                          "accessToken":"guest_tok_1",
                          "accessExpiresAtEpochMs":9999999999999,
                          "refreshToken":"sypher_rt_guest_1",
                          "refreshExpiresAtEpochMs":9999999999999,
                          "quota":{"dayUtc":"2026-12-31","requestsUsedToday":0,"requestsLimitToday":20,"tokensUsedToday":0,"tokensLimitToday":40000,"rpmLimit":6}
                        }
                        """.trimIndent(),
                    )
                    path.startsWith("/v1/models") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "status":"ok",
                          "configuredProviders":["anthropic"],
                          "models":[{"id":"claude-sonnet-4","displayName":"Claude Sonnet 4","provider":"anthropic","supportsStreaming":true}],
                          "quota":{"dayUtc":"2026-12-31","requestsUsedToday":0,"requestsLimitToday":20,"tokensUsedToday":0,"tokensLimitToday":40000,"rpmLimit":6}
                        }
                        """.trimIndent(),
                    )
                    path == "/v1/chat/stream" -> {
                        val authHeader = request.getHeader("Authorization")
                        assertEquals("Bearer guest_tok_1", authHeader)
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "event: start\ndata: {\"requestId\":\"r1\"}\n\n" +
                                    "event: delta\ndata: {\"text\":\"Guest cloud answer\"}\n\n" +
                                    "event: done\ndata: {\"finishReason\":\"stop\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":15}}\n\n",
                            )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = createCoordinator()
        val ready = withTimeout(10_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.CloudReady } as ActiveChatSelection.CloudReady
        }
        assertEquals("claude-sonnet-4", ready.model.id)
        assertTrue(coordinator.authState.value is CloudAuthState.Guest)

        val dispatch = coordinator.sendMessage("Hello guest cloud")
        assertTrue(dispatch is ChatDispatchResult.Started)

        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 2 && it.last().status == ChatMessageStatus.COMPLETED }
        }

        val msgs = coordinator.messages.first()
        assertEquals("Guest cloud answer", msgs.last().content)
        assertEquals(15, msgs.last().totalTokens)

        // Guest mode must NEVER touch /v1/conversations* or store anything in AccountScopedChatCacheStore
        assertFalse(recordedPaths.any { it.contains("/v1/conversations") })
        assertTrue(accountCache.loadSnapshot("g-1").conversations.isEmpty())
    }

    @Test
    fun `unconfigured gateway and zero upstream keys yield honest unavailable and empty states`() = runBlocking {
        val unconfigured = createCoordinator(buildUrl = "")
        val sel = withTimeout(5_000) {
            unconfigured.activeSelection.first { it is ActiveChatSelection.Unavailable } as ActiveChatSelection.Unavailable
        }
        assertEquals("No Active AI Provider", sel.headline)
        assertTrue(unconfigured.cloudCatalogState.value is CloudCatalogState.Unconfigured)

        // Now server IS reachable but has no upstream AI provider keys configured
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                    """{"mode":"guest","sessionId":"g2","guestId":"g2","accessToken":"gt2","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt2","refreshExpiresAtEpochMs":9999999999999}""",
                )
                request.path?.startsWith("/v1/models") == true -> MockResponse().setResponseCode(200).setBody(
                    """{"status":"no_upstream_providers_configured","configuredProviders":[],"models":[],"warnings":["No upstream AI providers configured."]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val setRes = unconfigured.setCloudEndpointOverride(cloudServer.url("").toString().trimEnd('/'))
        assertTrue(setRes.isSuccess)

        val emptyCatalog = withTimeout(10_000) {
            unconfigured.cloudCatalogState.first { it is CloudCatalogState.Empty } as CloudCatalogState.Empty
        }
        assertTrue(emptyCatalog.reason.contains("no upstream AI provider keys"))
    }

    @Test
    fun `guest to signed in transfer retries safely on failure isolates users and refreshes expired access tokens`() = runBlocking {
        var failNextImport = true
        var aliceTokenExpiredOnce = false
        val aliceConvs = mutableListOf<String>()

        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val auth = request.getHeader("Authorization").orEmpty()
                return when {
                    path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                        """{"mode":"guest","sessionId":"gs","guestId":"g1","accessToken":"gtok","accessExpiresAtEpochMs":9999999999999,"refreshToken":"grt","refreshExpiresAtEpochMs":9999999999999}""",
                    )
                    path.startsWith("/v1/models") -> MockResponse().setResponseCode(200).setBody(
                        """{"status":"ok","configuredProviders":["openai"],"models":[{"id":"gpt-4o-mini","provider":"openai"}]}""",
                    )
                    path == "/v1/chat/stream" -> MockResponse().setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "event: delta\ndata: {\"text\":\"Keep me safe\"}\n\n" +
                                "event: done\ndata: {\"finishReason\":\"stop\"}\n\n",
                        )
                    path == "/v1/auth/login" -> {
                        val body = request.body.readUtf8()
                        if (body.contains("\"alice\"")) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"mode":"user","sessionId":"s-a1","user":{"id":"u-alice","username":"alice"},"accessToken":"alice_tok_1","accessExpiresAtEpochMs":9999999999999,"refreshToken":"alice_rt_1","refreshExpiresAtEpochMs":9999999999999}""",
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"mode":"user","sessionId":"s-b1","user":{"id":"u-bob","username":"bob"},"accessToken":"bob_tok_1","accessExpiresAtEpochMs":9999999999999,"refreshToken":"bob_rt_1","refreshExpiresAtEpochMs":9999999999999}""",
                            )
                        }
                    }
                    path == "/v1/auth/refresh" -> {
                        val body = request.body.readUtf8()
                        assertTrue(body.contains("alice_rt_1"))
                        MockResponse().setResponseCode(200).setBody(
                            """{"mode":"user","sessionId":"s-a2","user":{"id":"u-alice","username":"alice"},"accessToken":"alice_tok_2","accessExpiresAtEpochMs":9999999999999,"refreshToken":"alice_rt_2","refreshExpiresAtEpochMs":9999999999999}""",
                        )
                    }
                    path == "/v1/auth/logout" -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    path == "/v1/conversations/import" -> {
                        if (failNextImport) {
                            failNextImport = false
                            MockResponse().setResponseCode(500).setBody("""{"error":{"code":"TEMP_ERR","message":"Temporary database error"}}""")
                        } else {
                            aliceConvs.add("conv-imported")
                            MockResponse().setResponseCode(201).setBody(
                                """{"deduplicated":false,"conversation":{"id":"conv-imported","userId":"u-alice","title":"Guest question","activeModelId":"gpt-4o-mini","messageCount":2,"createdAtEpochMs":1,"updatedAtEpochMs":2}}""",
                            )
                        }
                    }
                    path.startsWith("/v1/conversations?") -> {
                        when (auth) {
                            "Bearer alice_tok_1" -> if (!aliceTokenExpiredOnce) {
                                aliceTokenExpiredOnce = true
                                MockResponse().setResponseCode(401).setBody("""{"error":{"code":"TOKEN_EXPIRED","message":"Expired"}}""")
                            } else {
                                MockResponse().setResponseCode(200).setBody("""{"conversations":[],"hasMore":false}""")
                            }
                            "Bearer alice_tok_2" -> {
                                val listJson = if (aliceConvs.isNotEmpty()) {
                                    """[{"id":"conv-imported","userId":"u-alice","title":"Guest question","activeModelId":"gpt-4o-mini","messageCount":2,"createdAtEpochMs":1,"updatedAtEpochMs":2}]"""
                                } else {
                                    "[]"
                                }
                                MockResponse().setResponseCode(200).setBody("""{"conversations":$listJson,"hasMore":false}""")
                            }
                            "Bearer bob_tok_1" -> MockResponse().setResponseCode(200).setBody("""{"conversations":[],"hasMore":false}""")
                            else -> MockResponse().setResponseCode(401)
                        }
                    }
                    path.startsWith("/v1/conversations/conv-imported/messages") -> {
                        assertEquals("Bearer alice_tok_2", auth)
                        MockResponse().setResponseCode(200).setBody(
                            """{"messages":[{"id":"m1","role":"user","content":"Guest question","status":"COMPLETED","statusLabel":"You","timestampEpochMs":1},{"id":"m2","role":"assistant","content":"Keep me safe","status":"COMPLETED","statusLabel":"gpt-4o-mini · Completed","timestampEpochMs":2}],"hasMore":false}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = createCoordinator()
        withTimeout(10_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.CloudReady }
        }

        // 1. Chat in Guest mode
        coordinator.sendMessage("Guest question")
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 2 }
        }

        // 2. Sign in as Alice -> triggers pendingGuestTransfer AND exercises 401 -> refresh token rotation!
        val aliceRes = coordinator.signIn("alice", "password123")
        assertTrue(aliceRes is CloudAuthResult.Success)
        val offer = coordinator.pendingGuestTransfer.value
        assertNotNull(offer)
        assertEquals(2, offer!!.messages.size)
        assertEquals("alice", offer.targetUsername)
        assertEquals("alice_tok_2", sessionVault.withAccessToken { it })

        // 3. First transfer attempt fails (500) -> pending offer MUST survive!
        val firstOutcome = coordinator.approveGuestTransfer()
        assertTrue(firstOutcome is GuestTransferOutcome.Failed)
        assertNotNull(coordinator.pendingGuestTransfer.value)
        assertNotNull(coordinator.transferError.value)

        // 4. Retry transfer succeeds -> guest offer clears and imported conversation opens cleanly
        val retryOutcome = coordinator.approveGuestTransfer()
        assertTrue(retryOutcome is GuestTransferOutcome.Saved)
        assertNull(coordinator.pendingGuestTransfer.value)
        assertEquals("conv-imported", coordinator.activeConversationId.value)
        withTimeout(10_000) {
            coordinator.savedConversations.first { it.size == 1 }
        }
        assertEquals(1, accountCache.loadSnapshot("u-alice").conversations.size)

        // 5. Sign out -> Alice cache wiped; Sign in as Bob -> ZERO Alice chats leaked
        coordinator.signOut()
        assertTrue(accountCache.loadSnapshot("u-alice").conversations.isEmpty())
        assertTrue(coordinator.savedConversations.value.isEmpty())
        assertTrue(coordinator.messages.first().isEmpty())

        val bobRes = coordinator.signIn("bob", "password123")
        assertTrue(bobRes is CloudAuthResult.Success)
        assertNull(coordinator.pendingGuestTransfer.value)
        assertTrue(coordinator.savedConversations.value.isEmpty())
        assertTrue(coordinator.messages.first().isEmpty())
    }

    @Test
    fun `byok connection coexists cleanly with sypher cloud and blocks unsafe endpoint overrides`() = runBlocking {
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                    """{"mode":"guest","sessionId":"g1","guestId":"g1","accessToken":"gt1","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt1","refreshExpiresAtEpochMs":9999999999999}""",
                )
                request.path?.startsWith("/v1/models") == true -> MockResponse().setResponseCode(200).setBody(
                    """{"status":"ok","configuredProviders":["openai"],"models":[{"id":"cloud-model","provider":"openai"}]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val coordinator = createCoordinator()
        withTimeout(10_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.CloudReady }
        }

        // Unsafe endpoints rejected
        assertTrue(coordinator.setCloudEndpointOverride("http://remote-plaintext.example.com").isFailure)
        assertTrue(coordinator.setCloudEndpointOverride("http://169.254.169.254").isFailure)

        // Configure and verify a BYOK connection -> selecting BYOK routes chat through BYOK PersistentChatRepository
        val savedByok = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Personal BYOK",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = byokServer.url("/v1").toString(),
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
            apiKey = "sk-byok-secret".toCharArray(),
        ) as ConnectionMutationResult.Saved

        byokServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"byok-model-1"}]}"""))
        connectionRepo.probeConnection(savedByok.profile.id)

        prefsRepo.setActiveSelection(savedByok.profile.id, "byok-model-1")
        val byokSel = withTimeout(5_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.Ready } as ActiveChatSelection.Ready
        }
        assertEquals("byok-model-1", byokSel.model.id)

        byokServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    """data: {"choices":[{"delta":{"content":"Direct BYOK reply"}}]}""" + "\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        val dispatch = coordinator.sendMessage("Hello BYOK")
        assertTrue(dispatch is ChatDispatchResult.Started)
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 2 && it.last().content == "Direct BYOK reply" }
        }

        // Switch back to Sypher Cloud model cleanly
        coordinator.selectCloudModel("cloud-model")
        val cloudSel = withTimeout(5_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.CloudReady } as ActiveChatSelection.CloudReady
        }
        assertEquals("cloud-model", cloudSel.model.id)
        assertEquals(ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID, cloudSel.model.sourceConnectionId)
    }

    @Test
    fun `guest session failure preserves upstream and offline errors instead of masking as 401`() = runBlocking {
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"error":{"code":"GATEWAY_STARTING","message":"Sypher Cloud gateway is waking up."}}""")
            }
        }
        val coordinator = createCoordinator()
        val initialErr = withTimeout(5_000) {
            coordinator.cloudCatalogState.first { it is CloudCatalogState.Error } as CloudCatalogState.Error
        }
        assertTrue(initialErr.message.contains("waking up", ignoreCase = true))
        assertFalse(initialErr.isOffline)

        // When the endpoint is unreachable / drops connections, offline status is preserved
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }
        coordinator.refreshModels(force = true)
        val offlineErr = withTimeout(5_000) {
            coordinator.cloudCatalogState.first { it is CloudCatalogState.Error && it.isOffline } as CloudCatalogState.Error
        }
        assertTrue(offlineErr.isOffline)
    }

    @Test
    fun `cloud models and stream parse Phase 7A billing sources fallback metadata and error codes`() = runBlocking {
        var nextStreamMode = "fallback_ok"
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                        """{"mode":"guest","sessionId":"g-7a","guestId":"g-7a","accessToken":"gt-7a","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt-7a","refreshExpiresAtEpochMs":9999999999999}""",
                    )
                    path.startsWith("/v1/models") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "status": "ok",
                          "billingMode": "FREE_ONLY",
                          "configuredProviders": ["openrouter-free", "groq-free"],
                          "refreshedAtEpochMs": 1700000123000,
                          "sources": [
                            {
                              "sourceId": "openrouter-free",
                              "enabled": true,
                              "availabilityState": "available",
                              "billingTier": "free",
                              "billingConfidence": "verified_zero_price"
                            },
                            {
                              "sourceId": "groq-free",
                              "enabled": true,
                              "availabilityState": "cooldown",
                              "cooldownUntilEpochMs": 1700000180000,
                              "cooldownReason": "RATE_LIMITED",
                              "billingTier": "free",
                              "billingConfidence": "operator_asserted_free"
                            }
                          ],
                          "models": [
                            {
                              "id": "meta-llama/llama-3.3-70b-instruct:free",
                              "displayName": "Llama 3.3 70B Free",
                              "provider": "openrouter",
                              "sourceId": "openrouter-free",
                              "upstreamModelId": "meta-llama/llama-3.3-70b-instruct:free",
                              "billingTier": "free",
                              "billingConfidence": "verified_zero_price",
                              "availabilityState": "available"
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/v1/chat/stream" -> {
                        val reqBody = request.body.readUtf8()
                        assertTrue(reqBody.contains(""""allowFallback":true"""))
                        assertFalse(reqBody.contains(""""sourceId":"""))
                        when (nextStreamMode) {
                            "fallback_ok" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "text/event-stream")
                                .setBody(
                                    "event: start\n" +
                                        """data: {"requestId":"r1","modelId":"llama-3.3-70b-versatile","upstreamModelId":"llama-3.3-70b-versatile","provider":"groq","sourceId":"groq-free","billingTier":"free","fallbackUsed":true}""" + "\n\n" +
                                        "event: delta\n" +
                                        """data: {"text":"Fallback reply"}""" + "\n\n" +
                                        "event: done\n" +
                                        """data: {"requestId":"r1","modelId":"llama-3.3-70b-versatile","upstreamModelId":"llama-3.3-70b-versatile","sourceId":"groq-free","billingTier":"free","fallbackUsed":true,"finishReason":"stop"}""" + "\n\n",
                                )
                            "billing_blocked" -> MockResponse()
                                .setResponseCode(403)
                                .setBody("""{"error":{"code":"BILLING_GUARD_BLOCKED","message":"Paid route blocked under FREE_ONLY."}}""")
                            else -> MockResponse()
                                .setResponseCode(429)
                                .addHeader("Retry-After", "45")
                                .setBody("""{"error":{"code":"ALL_FREE_SOURCES_COOLDOWN","message":"All free sources are cooling down.","retryAfterSeconds":45}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = createCoordinator()
        val catalogReady = withTimeout(10_000) {
            coordinator.cloudCatalogState.first { it is CloudCatalogState.Ready } as CloudCatalogState.Ready
        }
        assertEquals(BillingMode.FREE_ONLY, catalogReady.billingMode)
        assertEquals(1700000123000L, catalogReady.refreshedAtEpochMs)
        assertEquals(2, catalogReady.sources.size)
        assertEquals(AvailabilityState.COOLDOWN, catalogReady.sources[1].availabilityState)
        val model = catalogReady.models.single()
        assertEquals("openrouter-free", model.sourceId)
        assertEquals(BillingTier.FREE, model.billingTier)
        assertEquals(BillingConfidence.VERIFIED_ZERO_PRICE, model.billingConfidence)

        // 1. Stream with automatic cross-source fallback -> assistant message captures fallback model & source
        val dispatch1 = coordinator.sendMessage("Test fallback")
        assertTrue(dispatch1 is ChatDispatchResult.Started)
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 2 && it.last().status == ChatMessageStatus.COMPLETED }
        }
        val assistantMsg = coordinator.messages.first().last()
        assertEquals("Fallback reply", assistantMsg.content)
        assertEquals("llama-3.3-70b-versatile", assistantMsg.modelId)
        assertEquals("groq-free", assistantMsg.sourceId)
        assertEquals(BillingTier.FREE, assistantMsg.billingTier)
        assertEquals(true, assistantMsg.fallbackUsed)

        // 2. HTTP 403 BILLING_GUARD_BLOCKED -> FAILED & non-retryable
        nextStreamMode = "billing_blocked"
        coordinator.sendMessage("Test 403")
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 4 && it.last().status == ChatMessageStatus.FAILED }
        }
        val blockedMsg = coordinator.messages.first().last()
        assertFalse(blockedMsg.retryable)
        assertTrue(blockedMsg.content.contains("FREE_ONLY"))

        // 3. HTTP 429 ALL_FREE_SOURCES_COOLDOWN -> FAILED & retryable
        nextStreamMode = "cooldown"
        coordinator.sendMessage("Test 429")
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 6 && it.last().status == ChatMessageStatus.FAILED }
        }
        val cooldownMsg = coordinator.messages.first().last()
        assertTrue(cooldownMsg.retryable)
        assertTrue(cooldownMsg.content.contains("cooling down"))
    }

    @Test
    fun `pinned byok with expired oauth fails closed and never falls back to sypher cloud`() = runBlocking {
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                    """{"mode":"guest","sessionId":"g-pin","guestId":"g-pin","accessToken":"gt-pin","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt-pin","refreshExpiresAtEpochMs":9999999999999}""",
                )
                request.path?.startsWith("/v1/models") == true -> MockResponse().setResponseCode(200).setBody(
                    """{"status":"ok","configuredProviders":["openai"],"models":[{"id":"cloud-model","provider":"openai"}]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }

        var currentClockMs = 1_000L
        val clientFactory = ProviderHttpClientFactory(
            baseClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
        val timedRegistry = Phase2ProviderGatewayRegistry(
            credentialVault = vault,
            clientFactory = clientFactory,
            clock = { currentClockMs },
        )
        val timedConnRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = timedRegistry,
            credentialVault = vault,
            clock = { currentClockMs },
        )
        val timedByokRepo = PersistentChatRepository(
            historyStore = InMemoryChatHistoryStore(),
            connectionRepository = timedConnRepo,
            preferencesRepository = prefsRepo,
            gatewayRegistry = timedRegistry,
            repositoryScope = scope,
            clock = { currentClockMs },
        )
        val coordinator = SypherWorkspaceCoordinator(
            apiClient = SypherCloudApiClient(clientFactory = clientFactory),
            sessionVault = sessionVault,
            accountCacheStore = accountCache,
            preferencesRepository = prefsRepo,
            connectionRepository = timedConnRepo,
            byokChatRepository = timedByokRepo,
            buildCloudBaseUrl = cloudServer.url("").toString().trimEnd('/'),
            scope = scope,
            clock = { currentClockMs },
        )
        withTimeout(10_000) {
            coordinator.cloudCatalogState.first { it is CloudCatalogState.Ready }
        }

        val savedOAuth = timedConnRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Pollinations BYOP",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = byokServer.url("/v1").toString(),
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                billingMode = BillingMode.ALLOW_PAID,
                oauthMetadata = OAuthConnectionMetadata(
                    providerId = "pollinations",
                    issuedAtEpochMs = 1_000L,
                    expiresAtEpochMs = 5_000L,
                    supportsRefresh = false,
                    expiryState = OAuthExpiryState.KNOWN,
                ),
            ),
            apiKey = "sk_live_pollinations_token".toCharArray(),
        ) as ConnectionMutationResult.Saved

        prefsRepo.setActiveSelection(savedOAuth.profile.id, "openai")

        val unverifiedSelection = withTimeout(5_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.Unavailable } as ActiveChatSelection.Unavailable
        }
        assertEquals("Pinned Connection Not Verified", unverifiedSelection.headline)

        // Probe while token is valid (currentClockMs = 1_000L < 5_000L) -> becomes Ready
        byokServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"openai","paid_only":false}]}"""),
        )
        timedConnRepo.probeConnection(savedOAuth.profile.id)

        val readySelection = withTimeout(5_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.Ready } as ActiveChatSelection.Ready
        }
        assertEquals(savedOAuth.profile.id, readySelection.connection.id)

        // Advance clock past expiresAtEpochMs and re-evaluate -> MUST fail closed, never fallback to Sypher Cloud!
        currentClockMs = 6_000L
        prefsRepo.setShowTechnicalDetails(false)

        val expiredSelection = withTimeout(5_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.Unavailable } as ActiveChatSelection.Unavailable
        }
        assertEquals("OAuth Credential Expired", expiredSelection.headline)

        // Attempting to save Pollinations BYOP under FREE_ONLY is rejected by EndpointValidator
        val freeOnlyPollSave = timedConnRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "Pollinations Free Blocked",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = byokServer.url("/v1").toString(),
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                billingMode = BillingMode.FREE_ONLY,
                oauthMetadata = OAuthConnectionMetadata(
                    providerId = "pollinations",
                    issuedAtEpochMs = 1_000L,
                    expiresAtEpochMs = 10_000L,
                    supportsRefresh = false,
                    expiryState = OAuthExpiryState.KNOWN,
                ),
            ),
            apiKey = "sk_live_pollinations_token".toCharArray(),
        )
        assertTrue(freeOnlyPollSave is ConnectionMutationResult.ValidationError)
    }

    @Test
    fun `Phase 9 empty cloud done fails closed retries in place surfaces sync error and surfaces session expiry`() = runBlocking {
        var streamPhase = "empty"
        var upsertStatus = 500
        var sessionShouldExpire = false
        val capturedAssistantIds = CopyOnWriteArrayList<String>()

        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                        """{"mode":"guest","sessionId":"g-p9","guestId":"g-p9","accessToken":"gt-p9","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt-p9","refreshExpiresAtEpochMs":9999999999999}""",
                    )
                    path == "/v1/auth/login" -> MockResponse().setResponseCode(200).setBody(
                        """{"mode":"user","sessionId":"s-p9","user":{"id":"u-p9","username":"alice"},"accessToken":"at-p9","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt-p9-user","refreshExpiresAtEpochMs":9999999999999}""",
                    )
                    path == "/v1/auth/refresh" -> MockResponse().setResponseCode(401).setBody(
                        """{"error":{"code":"REFRESH_REVOKED","message":"Session revoked."}}""",
                    )
                    path.startsWith("/v1/models") -> MockResponse().setResponseCode(200).setBody(
                        """{"status":"ok","configuredProviders":["openrouter"],"models":[{"id":"qwen/qwen3:free","provider":"openrouter","sourceId":"openrouter","billingTier":"free"}]}""",
                    )
                    path == "/v1/conversations" && request.method == "POST" -> MockResponse().setResponseCode(201).setBody(
                        """{"conversation":{"id":"conv-p9","userId":"u-p9","title":"Empty test","activeModelId":"qwen/qwen3:free","messageCount":0,"createdAtEpochMs":1,"updatedAtEpochMs":1}}""",
                    )
                    path.startsWith("/v1/conversations?") -> MockResponse().setResponseCode(200).setBody(
                        """{"conversations":[{"id":"conv-p9","userId":"u-p9","title":"Empty test","activeModelId":"qwen/qwen3:free","messageCount":2,"createdAtEpochMs":1,"updatedAtEpochMs":2}],"hasMore":false}""",
                    )
                    path == "/v1/conversations/conv-p9/messages" && request.method == "POST" -> {
                        if (upsertStatus != 200) {
                            MockResponse().setResponseCode(upsertStatus).setBody(
                                """{"error":{"code":"SYNC_ERR","message":"Cloud database temporarily unavailable."}}""",
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"messages":[]}""")
                        }
                    }
                    path == "/v1/chat/stream" -> {
                        if (sessionShouldExpire) {
                            return MockResponse().setResponseCode(401).setBody(
                                """{"error":{"code":"TOKEN_EXPIRED","message":"Expired"}}""",
                            )
                        }
                        val reqBody = request.body.readUtf8()
                        Regex(""""assistantMessageId":"([^"]+)"""").find(reqBody)?.groupValues?.getOrNull(1)?.let {
                            capturedAssistantIds.add(it)
                        }
                        when (streamPhase) {
                            "empty" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "text/event-stream")
                                .setBody(
                                    "event: start\ndata: {\"requestId\":\"r-empty\"}\n\n" +
                                        "event: done\ndata: {\"finishReason\":\"stop\"}\n\n",
                                )
                            else -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "text/event-stream")
                                .setBody(
                                    "event: start\ndata: {\"requestId\":\"r-ok\"}\n\n" +
                                        "event: delta\ndata: {\"text\":\"Recovered reply\"}\n\n" +
                                        "event: done\ndata: {\"finishReason\":\"stop\"}\n\n",
                                )
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = createCoordinator()
        withTimeout(10_000) {
            coordinator.activeSelection.first { it is ActiveChatSelection.CloudReady }
        }

        // Sign in as Alice cleanly
        val signInRes = coordinator.signIn("alice", "password123")
        assertTrue(signInRes is CloudAuthResult.Success)
        assertTrue(coordinator.authState.value is CloudAuthState.SignedIn)

        // 1. Upstream completes [done] with 0 deltas -> MUST fail closed as retryable Empty Response & surface sync failure!
        val dispatch1 = coordinator.sendMessage("Trigger empty response")
        assertTrue(dispatch1 is ChatDispatchResult.Started)
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 2 && it.last().status == ChatMessageStatus.FAILED }
        }
        val emptyErrMsg = coordinator.messages.first().last()
        assertEquals(ChatRole.ERROR, emptyErrMsg.role)
        assertTrue(emptyErrMsg.retryable)
        assertTrue(emptyErrMsg.statusLabel.contains("Empty Response"))
        assertTrue(coordinator.conversationError.value?.contains("cloud sync failed", ignoreCase = true) == true)

        // 2. Retrying in-place MUST reuse the exact same assistantId & clear conversationError once sync succeeds!
        streamPhase = "ok"
        upsertStatus = 200
        val retryDispatch = coordinator.retryLastTurn()
        assertTrue(retryDispatch is ChatDispatchResult.Started)
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.messages.first { it.size == 2 && it.last().status == ChatMessageStatus.COMPLETED }
        }
        assertEquals(2, capturedAssistantIds.size)
        assertEquals(capturedAssistantIds[0], capturedAssistantIds[1])
        assertEquals("Recovered reply", coordinator.messages.first().last().content)
        assertNull(coordinator.conversationError.value)

        // 3. Session expiration mid-turn downgrades safely without leaking private history AND surfaces statusNotice + error!
        sessionShouldExpire = true
        coordinator.sendMessage("Turn after token revoked")
        withTimeout(10_000) {
            while (coordinator.isStreaming.first()) delay(20)
            coordinator.authState.first { it is CloudAuthState.Guest && it.statusNotice != null }
        }
        val degradedAuth = coordinator.authState.value as CloudAuthState.Guest
        assertTrue(degradedAuth.statusNotice!!.contains("expired", ignoreCase = true))
        val visibleGuestMsgs = coordinator.messages.first()
        assertFalse(visibleGuestMsgs.any { it.content == "Recovered reply" })
        assertTrue(visibleGuestMsgs.any { it.role == ChatRole.ERROR && it.statusLabel.contains("Session Expired") })
    }

    @Test
    fun `Phase 10 endpoint validation rejects unsafe endpoints filters unsafe persisted URLs explains unset state without fake AI and probes recovery`(): Unit = runBlocking {
        // 1. Pre-populated unsafe remote HTTP override & unsafe buildUrl are sanitized to unconfigured
        prefsRepo.setCloudEndpointOverride("http://insecure-remote.example.com")
        val unsafeCoordinator = createCoordinator(buildUrl = "https://169.254.169.254")
        assertFalse(unsafeCoordinator.endpointInfo.value.isConfigured)
        assertNull(unsafeCoordinator.endpointInfo.value.effectiveUrl)

        val unsetSel = withTimeout(5_000) {
            unsafeCoordinator.activeSelection.first { it is ActiveChatSelection.Unavailable } as ActiveChatSelection.Unavailable
        }
        assertEquals("No Active AI Provider", unsetSel.headline)
        assertTrue(unsetSel.explanation.contains("Sypher Cloud", ignoreCase = true))
        val dispatchUnset = unsafeCoordinator.sendMessage("Should never fake AI")
        assertTrue(dispatchUnset is ChatDispatchResult.ProviderUnavailable)
        assertTrue(unsafeCoordinator.messages.first().isEmpty())

        // 2. Reject every unsafe or non-HTTPS remote URL scheme/SSRF/credential/query variant
        for (badUrl in listOf(
            "http://cloud.sypherlabs.example",
            "http://192.168.1.50:8787",
            "https://user:pass@cloud.sypherlabs.example",
            "https://cloud.sypherlabs.example?token=abc",
            "https://169.254.169.254",
            "ftp://cloud.sypherlabs.example",
            "not-a-valid-url",
        )) {
            assertTrue("Expected rejection for $badUrl", unsafeCoordinator.setCloudEndpointOverride(badUrl).isFailure)
        }
        // Valid HTTPS URL is accepted by EndpointValidator
        assertTrue(
            SypherCloudApiClient().validateEndpoint("https://cloud.sypherlabs.example/").getOrNull()?.baseUrl ==
                "https://cloud.sypherlabs.example",
        )

        // 3. Point to unreachable -> Error, then recover backend & re-save same URL -> immediately re-probes to Ready!
        var modelsStatus = 503
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                    """{"mode":"guest","sessionId":"g-p10","guestId":"g-p10","accessToken":"gt-p10","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt-p10","refreshExpiresAtEpochMs":9999999999999}""",
                )
                request.path?.startsWith("/v1/models") == true -> {
                    if (modelsStatus != 200) {
                        MockResponse().setResponseCode(503).setBody("""{"error":{"code":"UNAVAILABLE","message":"Gateway booting"}}""")
                    } else {
                        MockResponse().setResponseCode(200).setBody(
                            """{"status":"ready","billingMode":"FREE_ONLY","configuredProviders":["openrouter"],"models":[{"id":"openrouter/free","provider":"openrouter","sourceId":"openrouter","billingTier":"free"}]}""",
                        )
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val loopbackUrl = cloudServer.url("").toString().trimEnd('/')
        assertTrue(unsafeCoordinator.setCloudEndpointOverride(loopbackUrl).isSuccess)
        assertEquals(loopbackUrl, prefsRepo.preferences.value.cloudEndpointOverride)
        val errCatalog = withTimeout(10_000) {
            unsafeCoordinator.cloudCatalogState.first { it is CloudCatalogState.Error }
        }
        assertTrue(errCatalog is CloudCatalogState.Error)

        modelsStatus = 200
        assertTrue(unsafeCoordinator.setCloudEndpointOverride(loopbackUrl).isSuccess)
        val readyCatalog = withTimeout(10_000) {
            unsafeCoordinator.cloudCatalogState.first { it is CloudCatalogState.Ready } as CloudCatalogState.Ready
        }
        assertEquals(1, readyCatalog.models.size)
        assertEquals("openrouter/free", readyCatalog.models.first().id)

        // Clearing override restores build default (unconfigured in this test)
        assertTrue(unsafeCoordinator.setCloudEndpointOverride(null).isSuccess)
        assertNull(prefsRepo.preferences.value.cloudEndpointOverride)
        withTimeout(5_000) {
            unsafeCoordinator.cloudCatalogState.first { it is CloudCatalogState.Unconfigured }
        }
        Unit
    }

    @Test
    fun `Phase 11 gateway discovery outage status error surfaces Error state and Retry recovers while verified local AI stays independent`(): Unit = runBlocking {
        // Verify local on-device inference stays Ready independently of Sypher Cloud
        val localConnStore = InMemoryConnectionProfileStore()
        localConnStore.upsert(
            ProviderConnectionProfile(
                id = "conn-local-p11",
                displayName = "On-Device Local AI",
                kind = ProviderKind.LOCAL_INFERENCE,
                baseUrl = "local://litert-lm",
                authScheme = AuthScheme.NONE_LOCAL,
                credentialState = CredentialStorageState.NOT_REQUIRED,
                status = ConnectionStatus.VERIFIED,
                notes = "On-device LiteRT-LM execution",
                createdAtEpochMs = 100L,
                billingMode = BillingMode.FREE_ONLY,
                billingTier = BillingTier.FREE,
                billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                availabilityState = AvailabilityState.AVAILABLE,
                discoveredModels = listOf(
                    ModelDescriptor(
                        id = "gemma-local-1b",
                        displayName = "Gemma Local 1B",
                        sourceConnectionId = "conn-local-p11",
                        sourceConnectionName = "On-Device Local AI",
                        ownedBy = "On-Device",
                        category = DiscoveryCategory.ON_DEVICE,
                        billingTier = BillingTier.FREE,
                        billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                        availabilityState = AvailabilityState.AVAILABLE,
                    ),
                ),
            ),
        )
        val localConnRepo = FoundationConnectionRepository(
            store = localConnStore,
            gatewayRegistry = Phase2ProviderGatewayRegistry(vault),
            credentialVault = vault,
            clock = { 100L },
        )
        val localCoordinator = createCoordinator(buildUrl = "", connRepo = localConnRepo)
        val localSelection = withTimeout(5_000) {
            localCoordinator.activeSelection.first { it is ActiveChatSelection.Ready } as ActiveChatSelection.Ready
        }
        assertEquals("gemma-local-1b", localSelection.model.id)

        // Gateway returns HTTP 200 status="error" when upstream providers are down -> Error(isOffline=false), then Retry recovers
        var discoveryOutage = true
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/auth/guest" -> MockResponse().setResponseCode(201).setBody(
                    """{"mode":"guest","sessionId":"g-p11","guestId":"g-p11","accessToken":"gt-p11","accessExpiresAtEpochMs":9999999999999,"refreshToken":"rt-p11","refreshExpiresAtEpochMs":9999999999999}""",
                )
                request.path?.startsWith("/v1/models") == true -> {
                    if (discoveryOutage) {
                        MockResponse().setResponseCode(200).setBody(
                            """{"status":"error","billingMode":"FREE_ONLY","configuredProviders":["openrouter"],"models":[],"warnings":["openrouter: OpenRouter discovery failed with HTTP 503"],"refreshedAtEpochMs":1000}""",
                        )
                    } else {
                        MockResponse().setResponseCode(200).setBody(
                            """{"status":"ready","billingMode":"FREE_ONLY","configuredProviders":["openrouter"],"models":[{"id":"openrouter/free","provider":"openrouter","sourceId":"openrouter","billingTier":"free"}],"warnings":[],"refreshedAtEpochMs":2000}""",
                        )
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val cloudCoordinator = createCoordinator(buildUrl = cloudServer.url("").toString().trimEnd('/'))
        val errCatalog = withTimeout(10_000) {
            cloudCoordinator.cloudCatalogState.first { it is CloudCatalogState.Error } as CloudCatalogState.Error
        }
        assertFalse(errCatalog.isOffline)
        assertTrue(errCatalog.message.contains("OpenRouter discovery failed"))
        val unavailable = withTimeout(5_000) {
            cloudCoordinator.activeSelection.first { it is ActiveChatSelection.Unavailable } as ActiveChatSelection.Unavailable
        }
        assertEquals("Sypher Cloud Unavailable", unavailable.headline)

        discoveryOutage = false
        cloudCoordinator.refreshModels(force = true)
        val recoveredCatalog = withTimeout(10_000) {
            cloudCoordinator.cloudCatalogState.first { it is CloudCatalogState.Ready } as CloudCatalogState.Ready
        }
        assertEquals("openrouter/free", recoveredCatalog.models.first().id)
        val cloudReady = withTimeout(5_000) {
            cloudCoordinator.activeSelection.first { it is ActiveChatSelection.CloudReady } as ActiveChatSelection.CloudReady
        }
        assertEquals("openrouter/free", cloudReady.model.id)
        Unit
    }

    @Test
    fun `Phase 14 coordinator classifies local downloading device ineligible init failed and keeps verified local Ready during init`() = runBlocking {
        val installed = LocalInstalledModel(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            filename = CuratedLocalModels.QWEN3_0_6B_INT4.filename,
            filePath = "/tmp/qwen3.litertlm",
            sizeBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
            sha256 = CuratedLocalModels.QWEN3_0_6B_INT4.sha256,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            licenseLabel = "Apache-2.0",
            installedAtEpochMs = 1L,
        )

        val installedFlow = MutableStateFlow<List<LocalInstalledModel>>(emptyList())
        val corruptedFlow = MutableStateFlow<List<CorruptedLocalModel>>(emptyList())
        val transfersFlow = MutableStateFlow<Map<String, LocalModelTransferState>>(
            mapOf(
                installed.id to LocalModelTransferState(
                    modelId = installed.id,
                    displayName = installed.displayName,
                    status = LocalDownloadStatus.DOWNLOADING,
                    bytesDownloaded = 100L * 1024L * 1024L,
                    totalBytes = installed.sizeBytes,
                ),
            ),
        )
        val backendFlow = MutableStateFlow(LocalRuntimeBackend.AUTO)
        val engineStatusFlow = MutableStateFlow(LocalEngineStatus())
        var hw = DeviceHardwareProfile(
            supportedAbis = listOf("arm64-v8a"),
            isAbiSupported = true,
            totalRamMb = 6144L,
            availableRamMb = 3072L,
            availableDiskBytes = 8L * 1024L * 1024L * 1024L,
        )

        val fakeLocalRepo = object : LocalModelRepository {
            override val curatedCatalog = CuratedLocalModels.ALL
            override val installedModels = installedFlow
            override val corruptedModels = corruptedFlow
            override val transferStates = transfersFlow
            override val runtimeBackend = backendFlow
            override val engineStatus = engineStatusFlow
            override fun hardwareProfile() = hw
            override fun startDownload(spec: CuratedLocalModelSpec) = Unit
            override fun cancelDownload(modelId: String, discardPartial: Boolean) = Unit
            override suspend fun cancelDownloadAndAwait(modelId: String, discardPartial: Boolean) = Unit
            override suspend fun importLocalModelFile(
                uri: android.net.Uri,
                displayNameOverride: String?,
                promptFormat: LocalPromptFormat?,
            ) = Result.failure<LocalInstalledModel>(UnsupportedOperationException())
            override suspend fun deleteInstalledModel(modelId: String) = Unit
            override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) = Unit
            override suspend fun clearAll() = Unit
        }

        val localStore = InMemoryConnectionProfileStore()
        val localConnRepo = FoundationConnectionRepository(
            store = localStore,
            gatewayRegistry = Phase2ProviderGatewayRegistry(vault),
            credentialVault = vault,
            clock = { 100L },
        )
        val coord = createCoordinator(
            buildUrl = "",
            connRepo = localConnRepo,
            localModelRepository = fakeLocalRepo,
        )

        // 1. Active local download with no verified connection -> LOCAL_DOWNLOADING
        val downloadingSel = withTimeout(5_000) {
            coord.activeSelection.first {
                it is ActiveChatSelection.Unavailable && it.reason == ChatUnavailableReason.LOCAL_DOWNLOADING
            } as ActiveChatSelection.Unavailable
        }
        assertNotNull(downloadingSel.transferProgress)
        assertTrue(downloadingSel.headline.contains("Downloading"))

        // 2a. Corrupted bundle with no ready connection -> LOCAL_CORRUPTED (not LOCAL_INIT_FAILED)
        transfersFlow.value = emptyMap()
        corruptedFlow.value = listOf(CorruptedLocalModel(installed, "SHA-256 verification failed"))
        val corruptedSel = withTimeout(5_000) {
            coord.activeSelection.first {
                it is ActiveChatSelection.Unavailable && it.reason == ChatUnavailableReason.LOCAL_CORRUPTED
            } as ActiveChatSelection.Unavailable
        }
        assertTrue(corruptedSel.explanation.contains("SHA-256"))

        // 2b. Runtime init failure with an installed model and no ready connection -> LOCAL_INIT_FAILED
        corruptedFlow.value = emptyList()
        installedFlow.value = listOf(installed)
        engineStatusFlow.value = LocalEngineStatus(
            lifecycleState = LocalEngineLifecycleState.FAILED,
            modelId = installed.id,
            errorMessage = "Native engine failed to load.",
        )
        val initFailedSel = withTimeout(5_000) {
            coord.activeSelection.first {
                it is ActiveChatSelection.Unavailable && it.reason == ChatUnavailableReason.LOCAL_INIT_FAILED
            } as ActiveChatSelection.Unavailable
        }
        assertTrue(initFailedSel.explanation.contains("Native engine"))
        engineStatusFlow.value = LocalEngineStatus()

        // 3. Verified local connection + engineStatus transitioning INITIALIZING -> READY must preserve ActiveChatSelection.Ready
        corruptedFlow.value = emptyList()
        installedFlow.value = listOf(installed)
        localStore.upsert(
            ProviderConnectionProfile(
                id = "conn-local-p14",
                displayName = "On-Device Local AI",
                kind = ProviderKind.LOCAL_INFERENCE,
                baseUrl = "local://litert-lm",
                authScheme = AuthScheme.NONE_LOCAL,
                credentialState = CredentialStorageState.NOT_REQUIRED,
                status = ConnectionStatus.VERIFIED,
                notes = "",
                createdAtEpochMs = 100L,
                billingMode = BillingMode.FREE_ONLY,
                billingTier = BillingTier.FREE,
                billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                availabilityState = AvailabilityState.AVAILABLE,
                discoveredModels = listOf(
                    ModelDescriptor(
                        id = installed.id,
                        displayName = installed.displayName,
                        sourceConnectionId = "conn-local-p14",
                        sourceConnectionName = "On-Device Local AI",
                        category = DiscoveryCategory.ON_DEVICE,
                        billingTier = BillingTier.FREE,
                        billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                    ),
                ),
            ),
        )
        prefsRepo.setActiveSelection("conn-local-p14", installed.id)
        engineStatusFlow.value = LocalEngineStatus(
            lifecycleState = LocalEngineLifecycleState.INITIALIZING,
            modelId = installed.id,
        )
        val readyDuringInit = withTimeout(5_000) {
            coord.activeSelection.first { it is ActiveChatSelection.Ready } as ActiveChatSelection.Ready
        }
        assertEquals(installed.id, readyDuringInit.model.id)

        // 4. Device RAM blocker -> LOCAL_DEVICE_UNAVAILABLE
        hw = DeviceHardwareProfile(
            supportedAbis = listOf("arm64-v8a"),
            isAbiSupported = true,
            totalRamMb = 2048L,
            availableRamMb = 800L,
        )
        installedFlow.value = emptyList()
        localStore.remove("conn-local-p14")
        val deviceBlockedSel = withTimeout(5_000) {
            coord.activeSelection.first {
                it is ActiveChatSelection.Unavailable && it.reason == ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE
            } as ActiveChatSelection.Unavailable
        }
        assertEquals(ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE, deviceBlockedSel.reason)

        // 5. Phase 17: downloaded local model present on unsupported Go device MUST remain blocked from chat execution
        hw = DeviceHardwareProfile(
            supportedAbis = listOf("arm64-v8a"),
            isAbiSupported = true,
            totalRamMb = 2048L,
            availableRamMb = 800L,
            availableDiskBytes = 8L * 1024L * 1024L * 1024L,
            isLowRamDevice = true,
        )
        installedFlow.value = listOf(installed)
        val blockedWithModel = withTimeout(5_000) {
            coord.activeSelection.first {
                it is ActiveChatSelection.Unavailable &&
                    it.reason == ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE &&
                    it.explanation.contains("low-memory", ignoreCase = true)
            } as ActiveChatSelection.Unavailable
        }
        assertEquals("Local AI Unavailable on This Device", blockedWithModel.headline)
    }
}
