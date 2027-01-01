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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.AnthropicClaudeGateway
import labs.sypher.app.data.gateway.GoogleGeminiGateway
import labs.sypher.app.data.gateway.InMemoryEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.data.gateway.OpenAiCompatibleGateway
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.InMemoryChatHistoryStore
import labs.sypher.app.data.repository.InMemoryConnectionProfileStore
import labs.sypher.app.data.repository.LiveModelCatalogRepository
import labs.sypher.app.data.repository.PersistentChatRepository
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.ui.screens.chat.ChatViewModel
import labs.sypher.app.ui.screens.connections.ConnectionsViewModel
import labs.sypher.app.ui.screens.discover.DiscoverViewModel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@OptIn(ExperimentalCoroutinesApi::class)
class Phase3MultiProviderIntegrationTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var claudeServer: MockWebServer
    private lateinit var geminiServer: MockWebServer
    private lateinit var openAiServer: MockWebServer
    private lateinit var vault: AndroidKeystoreCredentialVault
    private lateinit var prefsRepo: InMemoryPreferencesRepository
    private lateinit var registry: Phase2ProviderGatewayRegistry
    private lateinit var connectionRepo: FoundationConnectionRepository
    private lateinit var catalogRepo: LiveModelCatalogRepository
    private lateinit var chatStore: InMemoryChatHistoryStore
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
        claudeServer = MockWebServer().apply { start() }
        geminiServer = MockWebServer().apply { start() }
        openAiServer = MockWebServer().apply { start() }

        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        vault = AndroidKeystoreCredentialVault(
            keyProvider = JvmTestKeyProvider(),
            encryptedStore = InMemoryEncryptedCredentialStore(),
            ioDispatcher = Dispatchers.IO,
        )
        registry = Phase2ProviderGatewayRegistry(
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
            clock = { 10_000L },
        )
        catalogRepo = LiveModelCatalogRepository(connectionRepo)
        chatStore = InMemoryChatHistoryStore()
        chatRepo = PersistentChatRepository(
            historyStore = chatStore,
            connectionRepository = connectionRepo,
            preferencesRepository = prefsRepo,
            gatewayRegistry = registry,
            repositoryScope = repoScope,
            clock = { 20_000L },
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        claudeServer.shutdown()
        geminiServer.shutdown()
        openAiServer.shutdown()
    }

    @Test
    fun `registry assigns distinct native gateways for claude gemini and openai`() {
        assertTrue(registry.gatewayFor(ProviderKind.ANTHROPIC_CLAUDE) is AnthropicClaudeGateway)
        assertTrue(registry.gatewayFor(ProviderKind.GOOGLE_GEMINI) is GoogleGeminiGateway)
        assertTrue(registry.gatewayFor(ProviderKind.OPENAI_COMPATIBLE) is OpenAiCompatibleGateway)
        assertTrue(registry.descriptorFor(ProviderKind.ANTHROPIC_CLAUDE).isOperationalInCurrentVersion)
        assertTrue(registry.descriptorFor(ProviderKind.GOOGLE_GEMINI).isOperationalInCurrentVersion)
    }

    @Test
    fun `connections viewmodel configures sensible defaults for claude and gemini`() = runBlocking {
        val connectionsVm = ConnectionsViewModel(connectionRepo, registry, vault, prefsRepo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            connectionsVm.uiState.collect {}
        }
        try {
            connectionsVm.openNewConnection(ProviderKind.ANTHROPIC_CLAUDE)
            val claudeEditor = withTimeout(5_000) {
                connectionsVm.uiState.first { it.editor?.kind == ProviderKind.ANTHROPIC_CLAUDE }.editor!!
            }
            assertEquals("https://api.anthropic.com", claudeEditor.baseUrl)
            assertEquals(AuthScheme.CUSTOM_HEADER_KEYSTORE, claudeEditor.authScheme)
            assertEquals("x-api-key", claudeEditor.customHeaderName)

            connectionsVm.selectKindInEditor(ProviderKind.GOOGLE_GEMINI)
            val geminiEditor = withTimeout(5_000) {
                connectionsVm.uiState.first { it.editor?.kind == ProviderKind.GOOGLE_GEMINI }.editor!!
            }
            assertEquals("https://generativelanguage.googleapis.com", geminiEditor.baseUrl)
            assertEquals(AuthScheme.CUSTOM_HEADER_KEYSTORE, geminiEditor.authScheme)
            assertEquals("x-goog-api-key", geminiEditor.customHeaderName)

            connectionsVm.selectKindInEditor(ProviderKind.OPENAI_COMPATIBLE)
            val openAiEditor = withTimeout(5_000) {
                connectionsVm.uiState.first { it.editor?.kind == ProviderKind.OPENAI_COMPATIBLE }.editor!!
            }
            assertEquals("", openAiEditor.baseUrl)
            assertEquals(AuthScheme.BEARER_KEYSTORE, openAiEditor.authScheme)
            assertEquals("", openAiEditor.customHeaderName)
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `discovers models across claude gemini and openai and streams chat with usage metadata`() = runBlocking {
        val discoverVm = DiscoverViewModel(catalogRepo, prefsRepo)
        val chatVm = ChatViewModel(chatRepo, connectionRepo, prefsRepo)

        val jobs = listOf(
            launch(start = CoroutineStart.UNDISPATCHED) { discoverVm.uiState.collect {} },
            launch(start = CoroutineStart.UNDISPATCHED) { chatVm.uiState.collect {} },
        )

        try {
            val claudeSave = connectionRepo.saveConnection(
                draft = ProviderConnectionDraft(
                    displayName = "Claude Production",
                    kind = ProviderKind.ANTHROPIC_CLAUDE,
                    baseUrl = claudeServer.url("/").toString(),
                    authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                    customHeaderName = "x-api-key",
                ),
                apiKey = "sk-ant-multi-test".toCharArray(),
            ) as ConnectionMutationResult.Saved

            val geminiSave = connectionRepo.saveConnection(
                draft = ProviderConnectionDraft(
                    displayName = "Gemini Production",
                    kind = ProviderKind.GOOGLE_GEMINI,
                    baseUrl = geminiServer.url("/").toString(),
                    authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                    customHeaderName = "x-goog-api-key",
                ),
                apiKey = "AIzaMultiTest123456".toCharArray(),
            ) as ConnectionMutationResult.Saved

            val openAiSave = connectionRepo.saveConnection(
                draft = ProviderConnectionDraft(
                    displayName = "OpenAI Gateway",
                    kind = ProviderKind.OPENAI_COMPATIBLE,
                    baseUrl = openAiServer.url("/v1").toString(),
                    authScheme = AuthScheme.BEARER_KEYSTORE,
                ),
                apiKey = "sk-openai-multi".toCharArray(),
            ) as ConnectionMutationResult.Saved

            claudeServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[{"id":"claude-sonnet-4-20250514","display_name":"Claude Sonnet 4"}]}""",
                ),
            )
            geminiServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"models":[{"name":"models/gemini-2.5-flash","displayName":"Gemini 2.5 Flash","supportedGenerationMethods":["generateContent"]}]}""",
                ),
            )
            openAiServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[{"id":"gpt-4o-mini"}]}""",
                ),
            )

            connectionRepo.probeConnection(claudeSave.profile.id)
            connectionRepo.probeConnection(geminiSave.profile.id)
            connectionRepo.probeConnection(openAiSave.profile.id)

            val readyCatalog = withTimeout(10_000) {
                discoverVm.uiState.first {
                    val cat = it.catalogState as? ModelCatalogState.Ready
                    cat != null && cat.models.size == 3
                }.catalogState as ModelCatalogState.Ready
            }
            assertEquals(
                setOf("claude-sonnet-4-20250514", "gemini-2.5-flash", "gpt-4o-mini"),
                readyCatalog.models.map { it.id }.toSet(),
            )

            // Select Claude model and verify streaming chat + usage persistence
            chatVm.selectConnectionAndModel(claudeSave.profile.id, "claude-sonnet-4-20250514")
            withTimeout(10_000) {
                chatVm.uiState.first {
                    (it.activeSelection as? ActiveChatSelection.Ready)?.model?.id == "claude-sonnet-4-20250514"
                }
            }

            claudeServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "event: message_start\n" +
                            """data: {"type":"message_start","message":{"usage":{"input_tokens":15,"output_tokens":1}}}""" + "\n\n" +
                            "event: content_block_delta\n" +
                            """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Claude reply"}}""" + "\n\n" +
                            "event: message_delta\n" +
                            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":7}}""" + "\n\n" +
                            "event: message_stop\n" +
                            """data: {"type":"message_stop"}""" + "\n\n",
                    ),
            )
            val claudeDispatch = chatRepo.sendMessage("Test Claude")
            assertTrue(claudeDispatch is ChatDispatchResult.Started)
            withTimeout(10_000) {
                while (chatRepo.isStreaming.first()) delay(20)
            }

            val afterClaude = chatStore.messages.first()
            assertEquals(2, afterClaude.size)
            val claudeReply = afterClaude.last()
            assertEquals(ChatMessageStatus.COMPLETED, claudeReply.status)
            assertEquals("Claude reply", claudeReply.content)
            assertEquals(15, claudeReply.inputTokens)
            assertEquals(7, claudeReply.outputTokens)
            assertEquals(22, claudeReply.totalTokens)

            // Switch to Gemini and verify multi-turn SSE + usage persistence
            chatVm.selectConnectionAndModel(geminiSave.profile.id, "gemini-2.5-flash")
            withTimeout(10_000) {
                chatVm.uiState.first {
                    (it.activeSelection as? ActiveChatSelection.Ready)?.model?.id == "gemini-2.5-flash"
                }
            }

            geminiServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(
                        """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Gemini reply"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":30,"candidatesTokenCount":8,"totalTokenCount":38}}""" + "\n\n",
                    ),
            )
            val geminiDispatch = chatRepo.sendMessage("Test Gemini")
            assertTrue(geminiDispatch is ChatDispatchResult.Started)
            withTimeout(10_000) {
                while (chatRepo.isStreaming.first()) delay(20)
            }

            val afterGemini = chatStore.messages.first()
            assertEquals(4, afterGemini.size)
            val geminiReply = afterGemini.last()
            assertEquals("Gemini reply", geminiReply.content)
            assertEquals(30, geminiReply.inputTokens)
            assertEquals(8, geminiReply.outputTokens)
            assertEquals(38, geminiReply.totalTokens)
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    @Test
    fun `registry multi-page discovery paginates deduplicates and filters capabilities end to end`() = runBlocking {
        val discoverVm = DiscoverViewModel(catalogRepo, prefsRepo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            discoverVm.uiState.collect {}
        }
        try {
            val claudeSave = connectionRepo.saveConnection(
                draft = ProviderConnectionDraft(
                    displayName = "Claude Paged",
                    kind = ProviderKind.ANTHROPIC_CLAUDE,
                    baseUrl = claudeServer.url("/").toString(),
                    authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                    customHeaderName = "x-api-key",
                ),
                apiKey = "sk-ant-paged-e2e".toCharArray(),
            ) as ConnectionMutationResult.Saved

            val geminiSave = connectionRepo.saveConnection(
                draft = ProviderConnectionDraft(
                    displayName = "Gemini Paged",
                    kind = ProviderKind.GOOGLE_GEMINI,
                    baseUrl = geminiServer.url("/").toString(),
                    authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                    customHeaderName = "x-goog-api-key",
                ),
                apiKey = "AIzaPagedE2E123".toCharArray(),
            ) as ConnectionMutationResult.Saved

            claudeServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[{"id":"claude-page-1"}],"has_more":true,"last_id":"cur-1"}""",
                ),
            )
            claudeServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[{"id":"claude-page-1"},{"id":"claude-page-2"}],"has_more":false}""",
                ),
            )

            geminiServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "models": [
                        {"name": "models/gemini-missing-caps"},
                        {"name": "models/gemini-empty-caps", "supportedGenerationMethods": []},
                        {"name": "models/gemini-page-1", "supportedGenerationMethods": ["generateContent"]}
                      ],
                      "nextPageToken": "gem-tok-2"
                    }
                    """.trimIndent(),
                ),
            )
            geminiServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "models": [
                        {"name": "models/gemini-page-1", "supportedGenerationMethods": ["generateContent"]},
                        {"name": "models/gemini-page-2", "supportedGenerationMethods": ["generateContent"]}
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            connectionRepo.probeConnection(claudeSave.profile.id)
            connectionRepo.probeConnection(geminiSave.profile.id)

            val readyCatalog = withTimeout(10_000) {
                discoverVm.uiState.first {
                    val cat = it.catalogState as? ModelCatalogState.Ready
                    cat != null && cat.models.size == 4
                }.catalogState as ModelCatalogState.Ready
            }

            assertEquals(4, readyCatalog.models.size)
            assertEquals(
                listOf("claude-page-1", "claude-page-2"),
                readyCatalog.models.filter { it.sourceConnectionId == claudeSave.profile.id }.map { it.id },
            )
            assertEquals(
                listOf("gemini-page-1", "gemini-page-2"),
                readyCatalog.models.filter { it.sourceConnectionId == geminiSave.profile.id }.map { it.id },
            )
            assertEquals("/v1/models?limit=100", claudeServer.takeRequest().path)
            assertEquals("/v1/models?limit=100&after_id=cur-1", claudeServer.takeRequest().path)

            val gReq1 = geminiServer.takeRequest()
            val gReq2 = geminiServer.takeRequest()
            assertEquals("/v1beta/models?pageSize=100", gReq1.path)
            assertEquals("/v1beta/models?pageSize=100&pageToken=gem-tok-2", gReq2.path)
            assertFalse(gReq1.path!!.contains("key="))
            assertFalse(gReq2.path!!.contains("key="))
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `local inference gateway when unattached returns unavailable while enforcing free_only dispatch checks`() = runBlocking {
        val localSave = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "On-Device Local",
                kind = ProviderKind.LOCAL_INFERENCE,
                baseUrl = "local://on-device",
                authScheme = AuthScheme.NONE_LOCAL,
                billingMode = BillingMode.FREE_ONLY,
            ),
            apiKey = null,
        ) as ConnectionMutationResult.Saved

        val probeResult = connectionRepo.probeConnection(localSave.profile.id)
        assertTrue(probeResult is GatewayProbeResult.GatewayUnavailable)

        val localGateway = registry.gatewayFor(ProviderKind.LOCAL_INFERENCE)
        val paidOrUnknownReq = GatewayChatRequest(
            requestId = "req-local-paid",
            modelId = "gemma-paid",
            messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello")),
        )
        val withPaidModel = localSave.profile.copy(
            discoveredModels = listOf(
                ModelDescriptor(
                    id = "gemma-paid",
                    displayName = "Gemma Paid",
                    sourceConnectionId = localSave.profile.id,
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.PAID,
                    billingConfidence = BillingConfidence.PAID_ALLOWED,
                ),
                ModelDescriptor(
                    id = "gemma-safe",
                    displayName = "Gemma Safe",
                    sourceConnectionId = localSave.profile.id,
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                ),
            ),
        )

        val blockedStream = localGateway.streamCompletion(withPaidModel, paidOrUnknownReq).toList().single() as GatewayStreamEvent.Failed
        assertTrue(blockedStream.failure is GatewayFailure.Http)
        assertEquals(403, (blockedStream.failure as GatewayFailure.Http).httpStatus)

        val blockedSend = localGateway.sendCompletion(withPaidModel, paidOrUnknownReq) as GatewayChatResponse.Failed
        assertTrue(blockedSend.failure is GatewayFailure.Http)
        assertEquals(403, (blockedSend.failure as GatewayFailure.Http).httpStatus)

        val safeReq = paidOrUnknownReq.copy(requestId = "req-local-safe", modelId = "gemma-safe")
        val safeStream = localGateway.streamCompletion(withPaidModel, safeReq).toList().single() as GatewayStreamEvent.Failed
        assertTrue(safeStream.failure is GatewayFailure.UnsupportedProvider)
        assertTrue(localGateway.sendCompletion(withPaidModel, safeReq) is GatewayChatResponse.Unavailable)
    }
}
