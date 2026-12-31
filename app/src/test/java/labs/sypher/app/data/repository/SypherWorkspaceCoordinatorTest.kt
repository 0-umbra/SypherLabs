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
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.CloudAuthResult
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.GuestTransferOutcome
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.ConnectionMutationResult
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

    private fun createCoordinator(buildUrl: String = cloudServer.url("").toString().trimEnd('/')): SypherWorkspaceCoordinator {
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
            connectionRepository = connectionRepo,
            byokChatRepository = byokChatRepo,
            buildCloudBaseUrl = buildUrl,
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
                return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_REQUEST_LINE)
            }
        }
        coordinator.refreshModels(force = true)
        val offlineErr = withTimeout(5_000) {
            coordinator.cloudCatalogState.first { it is CloudCatalogState.Error && it.isOffline } as CloudCatalogState.Error
        }
        assertTrue(offlineErr.isOffline)
    }
}
