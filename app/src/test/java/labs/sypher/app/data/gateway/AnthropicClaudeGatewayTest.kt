package labs.sypher.app.data.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.gateway.CredentialVaultResult
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayCapabilities
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class AnthropicClaudeGatewayTest {

    private lateinit var server: MockWebServer
    private lateinit var fakeVault: InMemoryTestVault
    private lateinit var gateway: AnthropicClaudeGateway

    private val testDescriptor = ProviderDescriptor(
        kind = ProviderKind.ANTHROPIC_CLAUDE,
        protocolSummary = "Anthropic Claude test",
        requiresTlsForRemote = true,
        plannedCapabilities = GatewayCapabilities(
            supportsStreaming = true,
            supportsCancellation = true,
            supportsModelDiscovery = true,
            supportsToolCalling = false,
            supportsLocalExecution = false,
        ),
        isOperationalInCurrentVersion = true,
    )

    private class InMemoryTestVault : CredentialVault {
        private val secrets = mutableMapOf<String, String>()

        override fun posture() = CredentialVaultPosture(
            isKeystoreEnabled = true,
            summary = "Test vault",
            guarantees = emptyList(),
        )

        override suspend fun storeCredential(connectionId: String, secret: CharArray): CredentialVaultResult {
            secrets[connectionId] = String(secret)
            secret.fill('\u0000')
            return CredentialVaultResult.Stored
        }

        override suspend fun credentialStatus(connectionId: String): CredentialRecordStatus =
            if (secrets.containsKey(connectionId)) CredentialRecordStatus.SEALED else CredentialRecordStatus.MISSING

        override suspend fun hasCredential(connectionId: String): Boolean =
            secrets.containsKey(connectionId)

        override suspend fun <T> withCredential(
            connectionId: String,
            block: suspend (CharArray) -> T,
        ): CredentialUseResult<T> {
            val secret = secrets[connectionId] ?: return CredentialUseResult.Missing
            val buffer = secret.toCharArray()
            return try {
                CredentialUseResult.Success(block(buffer))
            } finally {
                buffer.fill('\u0000')
            }
        }

        override suspend fun revokeCredential(connectionId: String): CredentialVaultResult {
            secrets.remove(connectionId)
            return CredentialVaultResult.Cleared
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        fakeVault = InMemoryTestVault()
        val fastClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        gateway = AnthropicClaudeGateway(
            descriptor = testDescriptor,
            credentialVault = fakeVault,
            clientFactory = ProviderHttpClientFactory(baseClient = fastClient),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun testProfile(
        id: String = "claude-1",
        authScheme: AuthScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
        customHeaderName: String? = "x-api-key",
        baseUrl: String = server.url("/").toString().trimEnd('/'),
    ) = ProviderConnectionProfile(
        id = id,
        displayName = "Anthropic Claude",
        kind = ProviderKind.ANTHROPIC_CLAUDE,
        baseUrl = baseUrl,
        authScheme = authScheme,
        customHeaderName = customHeaderName,
        credentialAlias = "keystore:$id",
        credentialState = CredentialStorageState.KEYSTORE_SEALED,
        status = ConnectionStatus.DRAFT_UNVERIFIED,
        notes = "",
        createdAtEpochMs = 1L,
    )

    @Test
    fun `probeConnection fetches claude models with x-api-key and anthropic-version headers`() = runBlocking {
        fakeVault.storeCredential("claude-1", "sk-ant-test-key-123".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "data": [
                        {"type": "model", "id": "claude-sonnet-4-20250514", "display_name": "Claude Sonnet 4"},
                        {"type": "model", "id": "claude-3-5-haiku-20241022", "display_name": "Claude 3.5 Haiku"}
                      ],
                      "has_more": false
                    }
                    """.trimIndent(),
                ),
        )

        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Verified)
        val verified = result as GatewayProbeResult.Verified
        assertEquals(2, verified.models.size)
        assertEquals("claude-sonnet-4-20250514", verified.models[0].id)
        assertEquals("Claude Sonnet 4", verified.models[0].displayName)
        assertEquals("Anthropic", verified.models[0].ownedBy)
        assertEquals(DiscoveryCategory.CLOUD, verified.models[0].category)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/models", recorded.path)
        assertEquals("sk-ant-test-key-123", recorded.getHeader("x-api-key"))
        assertEquals(AnthropicClaudeGateway.ANTHROPIC_VERSION, recorded.getHeader("anthropic-version"))
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun `fetchCatalog reports malformed or empty models honestly`() = runBlocking {
        fakeVault.storeCredential("claude-1", "sk-ant-test".toCharArray())
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[]}"""))

        val emptyCatalog = gateway.fetchCatalog(testProfile())
        assertTrue(emptyCatalog is ModelCatalogState.Empty)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"not_data":[]}"""))
        val badCatalog = gateway.fetchCatalog(testProfile())
        assertTrue(badCatalog is ModelCatalogState.Error)
    }

    @Test
    fun `streamCompletion serializes top-level system directive multi-turn messages and merges usage telemetry`() = runBlocking {
        fakeVault.storeCredential("claude-1", "sk-ant-stream-123".toCharArray())
        val sseBody = listOf(
            "event: message_start",
            """data: {"type":"message_start","message":{"id":"msg_1","usage":{"input_tokens":18,"output_tokens":1}}}""",
            "",
            "event: content_block_start",
            """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            "",
            "event: ping",
            """data: {"type":"ping"}""",
            "",
            "event: content_block_delta",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello"}}""",
            "",
            "event: content_block_delta",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":" Claude"}}""",
            "",
            "event: content_block_stop",
            """data: {"type":"content_block_stop","index":0}""",
            "",
            "event: message_delta",
            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":9}}""",
            "",
            "event: message_stop",
            """data: {"type":"message_stop"}""",
            "",
        ).joinToString("\n")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        val request = GatewayChatRequest(
            requestId = "req-claude-1",
            modelId = "claude-sonnet-4-20250514",
            systemDirective = "Be precise.",
            messages = listOf(
                GatewayChatMessage(GatewayMessageRole.USER, "Hello"),
                GatewayChatMessage(GatewayMessageRole.ASSISTANT, "Hi there!"),
                GatewayChatMessage(GatewayMessageRole.USER, "Who are you?"),
            ),
            temperature = 0.3,
            maxOutputTokens = 1024,
            stream = true,
        )

        val events = gateway.streamCompletion(testProfile(), request).toList()

        assertTrue(events.first() is GatewayStreamEvent.Started)
        val deltas = events.filterIsInstance<GatewayStreamEvent.Delta>().joinToString("") { it.text }
        assertEquals("Hello Claude", deltas)

        val completed = events.last() as GatewayStreamEvent.Completed
        assertEquals("end_turn", completed.finishReason)
        assertEquals(18, completed.usage?.inputTokens)
        assertEquals(9, completed.usage?.outputTokens)
        assertEquals(27, completed.usage?.resolvedTotalTokens)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/messages", recorded.path)
        assertEquals("sk-ant-stream-123", recorded.getHeader("x-api-key"))
        assertEquals(AnthropicClaudeGateway.ANTHROPIC_VERSION, recorded.getHeader("anthropic-version"))

        val sentJson = recorded.body.readUtf8()
        assertTrue(sentJson.contains(""""model":"claude-sonnet-4-20250514""""))
        assertTrue(sentJson.contains(""""max_tokens":1024"""))
        assertTrue(sentJson.contains(""""system":"Be precise.""""))
        assertTrue(sentJson.contains(""""stream":true"""))
        assertTrue(sentJson.contains(""""role":"assistant","content":"Hi there!""""))
        assertFalse(sentJson.contains(""""role":"system""""))
    }

    @Test
    fun `sendCompletion non streaming returns text and usage metadata`() = runBlocking {
        fakeVault.storeCredential("claude-1", "sk-ant-sync".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "id": "msg_sync",
                      "type": "message",
                      "role": "assistant",
                      "content": [{"type": "text", "text": "Direct Claude reply"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 11, "output_tokens": 4}
                    }
                    """.trimIndent(),
                ),
        )

        val result = gateway.sendCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-sync",
                modelId = "claude-sonnet-4-20250514",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Ping")),
                stream = false,
            ),
        )

        assertTrue(result is GatewayChatResponse.Completed)
        val completed = result as GatewayChatResponse.Completed
        assertEquals("Direct Claude reply", completed.content)
        assertEquals("end_turn", completed.finishReason)
        assertEquals(11, completed.usage?.inputTokens)
        assertEquals(4, completed.usage?.outputTokens)
        assertEquals(15, completed.usage?.resolvedTotalTokens)
    }

    @Test
    fun `handles anthropic mid-stream error unexpected eof 401 429 and secret redaction`() = runBlocking {
        fakeVault.storeCredential("claude-1", "sk-ant-secretvalue12345".toCharArray())

        // 1. Mid-stream overloaded_error event
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    "event: error\n" +
                        """data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded while using sk-ant-secretvalue12345\u0007"}}""" +
                        "\n\n",
                ),
        )
        val streamErrEvents = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-err",
                modelId = "claude-sonnet-4-20250514",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        val midFailure = (streamErrEvents.last() as GatewayStreamEvent.Failed).failure
        assertTrue(midFailure is GatewayFailure.Http)
        assertEquals(529, (midFailure as GatewayFailure.Http).httpStatus)
        assertTrue(midFailure.isRetryable)
        assertFalse(midFailure.userMessage.contains("sk-ant-secretvalue12345"))
        assertTrue(midFailure.userMessage.contains("[REDACTED]"))

        // 2. Unexpected EOF before message_stop
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    "event: content_block_delta\n" +
                        """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Half"}}""" +
                        "\n\n",
                ),
        )
        val dropEvents = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-drop",
                modelId = "claude-sonnet-4-20250514",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        assertEquals("Half", dropEvents.filterIsInstance<GatewayStreamEvent.Delta>().single().text)
        assertTrue((dropEvents.last() as GatewayStreamEvent.Failed).failure is GatewayFailure.Network)

        // 3. HTTP 401 and HTTP 429 with Retry-After
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"type":"error","error":{"type":"authentication_error","message":"Invalid x-api-key: sk-ant-secretvalue12345"}}"""),
        )
        val authProbe = gateway.probeConnection(testProfile()) as GatewayProbeResult.Failed
        assertTrue(authProbe.failure is GatewayFailure.Authentication)
        assertFalse(authProbe.failure.userMessage.contains("sk-ant-secretvalue12345"))

        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "9")
                .setBody("""{"type":"error","error":{"type":"rate_limit_error","message":"Too many requests"}}"""),
        )
        val rateProbe = gateway.probeConnection(testProfile()) as GatewayProbeResult.Failed
        assertTrue(rateProbe.failure is GatewayFailure.RateLimited)
        assertEquals(9, (rateProbe.failure as GatewayFailure.RateLimited).retryAfterSeconds)
    }

    @Test
    fun `blocks redirects ssrf dns rebinding response size overflows and supports cancellation`() = runBlocking {
        fakeVault.storeCredential("claude-1", "sk-ant-guard".toCharArray())

        // 1. Redirect blocked without leaking x-api-key
        val targetServer = MockWebServer()
        targetServer.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", targetServer.url("/v1/models").toString()),
            )
            val redirResult = gateway.probeConnection(testProfile()) as GatewayProbeResult.Failed
            assertTrue(redirResult.failure is GatewayFailure.SecurityBlocked)
            assertEquals(0, targetServer.requestCount)
        } finally {
            targetServer.shutdown()
        }

        // 2. Response size cap enforced
        val tightGateway = AnthropicClaudeGateway(
            descriptor = testDescriptor,
            credentialVault = fakeVault,
            clientFactory = ProviderHttpClientFactory(
                baseClient = OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
            ),
            responseLimits = GatewayResponseLimits(maxModelCatalogBytes = 64L),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"claude-1"},{"id":"claude-2"},{"id":"claude-3"},{"id":"claude-4"},{"id":"claude-5"}]}"""),
        )
        val tooBig = tightGateway.probeConnection(testProfile()) as GatewayProbeResult.Failed
        assertTrue(tooBig.failure is GatewayFailure.ResponseTooLarge)

        // 3. SSRF DNS rebinding blocked on localhost HTTPS
        val rebindGateway = AnthropicClaudeGateway(
            descriptor = testDescriptor,
            credentialVault = fakeVault,
            clientFactory = ProviderHttpClientFactory(
                baseClient = OkHttpClient.Builder()
                    .connectTimeout(1, TimeUnit.SECONDS)
                    .readTimeout(1, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
                dnsDelegate = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByAddress(hostname, byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                },
            ),
        )
        val ssrfResult = rebindGateway.probeConnection(
            testProfile(baseUrl = "https://api.anthropic.com"),
        ) as GatewayProbeResult.Failed
        assertTrue(ssrfResult.failure is GatewayFailure.SecurityBlocked)

        // 4. Cooperative coroutine cancellation stops stream immediately
        val slowBody = Buffer().writeUtf8(
            "event: content_block_delta\n" +
                """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"First"}}""" + "\n\n" +
                ": keepalive\n\n".repeat(150) +
                "event: message_stop\n" +
                """data: {"type":"message_stop"}""" + "\n\n",
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(slowBody)
                .throttleBody(64, 150, TimeUnit.MILLISECONDS),
        )
        val collected = mutableListOf<GatewayStreamEvent>()
        val firstDelta = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            gateway.streamCompletion(
                testProfile(),
                GatewayChatRequest(
                    requestId = "req-cancel",
                    modelId = "claude-sonnet-4-20250514",
                    messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Stream")),
                ),
            ).collect { event ->
                collected += event
                if (event is GatewayStreamEvent.Delta) firstDelta.complete(Unit)
            }
        }
        withTimeout(10_000) {
            firstDelta.await()
            job.cancelAndJoin()
        }
        assertTrue(collected.any { it is GatewayStreamEvent.Delta })
        assertFalse(collected.any { it is GatewayStreamEvent.Completed })
    }

    @Test
    fun `missing credential fails closed before making network requests`() = runBlocking {
        val result = gateway.probeConnection(testProfile(id = "missing-claude"))
        assertTrue(result is GatewayProbeResult.Failed)
        assertTrue((result as GatewayProbeResult.Failed).failure is GatewayFailure.CredentialUnavailable)
        assertEquals(0, server.requestCount)
    }
}
