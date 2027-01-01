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
import labs.sypher.app.data.network.SsrfBlockedException
import labs.sypher.app.data.network.SsrfGuardedDns
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.gateway.CredentialVaultResult
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GatewayCapabilities
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class OpenAiCompatibleGatewayTest {

    private lateinit var server: MockWebServer
    private lateinit var fakeVault: InMemoryTestVault
    private lateinit var gateway: OpenAiCompatibleGateway

    private val testDescriptor = ProviderDescriptor(
        kind = ProviderKind.OPENAI_COMPATIBLE,
        protocolSummary = "OpenAI-compatible test",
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
        var invalidatedId: String? = null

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

        override suspend fun credentialStatus(connectionId: String): CredentialRecordStatus = when {
            connectionId == invalidatedId -> CredentialRecordStatus.INVALIDATED
            secrets.containsKey(connectionId) -> CredentialRecordStatus.SEALED
            else -> CredentialRecordStatus.MISSING
        }

        override suspend fun hasCredential(connectionId: String): Boolean =
            credentialStatus(connectionId) == CredentialRecordStatus.SEALED

        override suspend fun <T> withCredential(
            connectionId: String,
            block: suspend (CharArray) -> T,
        ): CredentialUseResult<T> {
            if (connectionId == invalidatedId) {
                return CredentialUseResult.Invalidated("Keystore key invalidated.")
            }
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
        gateway = OpenAiCompatibleGateway(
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
        id: String = "conn-1",
        authScheme: AuthScheme = AuthScheme.BEARER_KEYSTORE,
        customHeaderName: String? = null,
        baseUrl: String = server.url("/v1").toString().trimEnd('/'),
    ) = ProviderConnectionProfile(
        id = id,
        displayName = "Local Mock Gateway",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = baseUrl,
        authScheme = authScheme,
        customHeaderName = customHeaderName,
        credentialAlias = if (authScheme == AuthScheme.NONE_LOCAL) null else "keystore:$id",
        credentialState = if (authScheme == AuthScheme.NONE_LOCAL) {
            CredentialStorageState.NOT_REQUIRED
        } else {
            CredentialStorageState.KEYSTORE_SEALED
        },
        status = ConnectionStatus.DRAFT_UNVERIFIED,
        notes = "",
        createdAtEpochMs = 1L,
    )

    @Test
    fun `probeConnection fetches models with bearer auth and parses catalog`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-test-token".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "object": "list",
                      "data": [
                        {"id": "gpt-4o-mini", "owned_by": "openai", "context_length": 128000},
                        {"id": "qwen-2.5-72b", "name": "Qwen 2.5 72B", "owned_by": "vllm"},
                        {"id": "   "}
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Verified)
        val verified = result as GatewayProbeResult.Verified
        assertEquals(2, verified.models.size)
        assertEquals("gpt-4o-mini", verified.models[0].id)
        assertEquals(128000, verified.models[0].contextWindowTokens)
        assertEquals("Qwen 2.5 72B", verified.models[1].displayName)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/models", recorded.path)
        assertEquals("Bearer sk-test-token", recorded.getHeader("Authorization"))
    }

    @Test
    fun `custom header auth sends exact header and omits authorization bearer`() = runBlocking {
        fakeVault.storeCredential("conn-custom", "custom-api-key-99".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"object":"list","data":[{"id":"llama-3.3"}]}"""),
        )

        val profile = testProfile(
            id = "conn-custom",
            authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
            customHeaderName = "x-api-key",
        )
        val catalog = gateway.fetchCatalog(profile)
        assertTrue(catalog is ModelCatalogState.Ready)

        val recorded = server.takeRequest()
        assertEquals("custom-api-key-99", recorded.getHeader("x-api-key"))
        assertEquals(null, recorded.getHeader("Authorization"))
    }

    @Test
    fun `probe handles 401 and parses openai json error message`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-bad".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"Incorrect API key provided.","type":"invalid_request_error","code":"invalid_api_key"}}"""),
        )

        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.Authentication)
        assertEquals("Incorrect API key provided.", failure.userMessage)
        assertFalse(failure.userMessage.contains("sk-bad"))
    }

    @Test
    fun `probe handles 429 rate limit with retry after header`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-valid".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "12")
                .setBody("""{"error":{"message":"Rate limit exceeded"}}"""),
        )

        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.RateLimited)
        assertEquals(12, (failure as GatewayFailure.RateLimited).retryAfterSeconds)
    }

    @Test
    fun `blocks http redirects without transmitting credentials to target host`() = runBlocking {
        val targetServer = MockWebServer()
        targetServer.start()
        try {
            fakeVault.storeCredential("conn-1", "sk-super-secret".toCharArray())
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", targetServer.url("/v1/models").toString()),
            )

            val result = gateway.probeConnection(testProfile())
            assertTrue(result is GatewayProbeResult.Failed)
            val failure = (result as GatewayProbeResult.Failed).failure
            assertTrue(failure is GatewayFailure.SecurityBlocked)
            assertEquals(0, targetServer.requestCount)
        } finally {
            targetServer.shutdown()
        }
    }

    @Test(expected = SsrfBlockedException::class)
    fun `ssrf guarded dns blocks remote hostname resolving to loopback or metadata ip`() {
        val dns = SsrfGuardedDns(
            expectedHost = "api.remote.example",
            allowPrivateOrLocal = false,
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress("api.remote.example", byteArrayOf(127, 0, 0, 1)))
            },
        )
        dns.lookup("api.remote.example")
    }

    @Test(expected = SsrfBlockedException::class)
    fun `ssrf guarded dns blocks unexpected host mismatch`() {
        val dns = SsrfGuardedDns(
            expectedHost = "api.remote.example",
            allowPrivateOrLocal = false,
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            },
        )
        dns.lookup("other.attacker.example")
    }

    @Test
    fun `streamCompletion serializes multi turn request and streams sse deltas to completion`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-stream-key".toCharArray())
        val sseBody = listOf(
            ": keepalive",
            "",
            """data: {"id":"1","choices":[{"index":0,"delta":{"role":"assistant","content":"Hello"}}]}""",
            "",
            """data: {"id":"1","choices":[{"index":0,"delta":{"content":" Sypher"},"finish_reason":null}]}""",
            "",
            """data: {"id":"1","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            "",
            "data: [DONE]",
            "",
        ).joinToString("\n")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        val request = GatewayChatRequest(
            requestId = "req-1",
            modelId = "gpt-4o-mini",
            systemDirective = "Be concise.",
            messages = listOf(
                GatewayChatMessage(GatewayMessageRole.USER, "Hi"),
                GatewayChatMessage(GatewayMessageRole.ASSISTANT, "Hello!"),
                GatewayChatMessage(GatewayMessageRole.USER, "Say hello"),
            ),
            stream = true,
        )

        val events = gateway.streamCompletion(testProfile(), request).toList()

        assertTrue(events.first() is GatewayStreamEvent.Started)
        val deltas = events.filterIsInstance<GatewayStreamEvent.Delta>().joinToString("") { it.text }
        assertEquals("Hello Sypher", deltas)
        val completed = events.last() as GatewayStreamEvent.Completed
        assertEquals("stop", completed.finishReason)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer sk-stream-key", recorded.getHeader("Authorization"))
        val sentBody = recorded.body.readUtf8()
        assertTrue(sentBody.contains(""""model":"gpt-4o-mini""""))
        assertTrue(sentBody.contains(""""stream":true"""))
        assertTrue(sentBody.contains(""""role":"system","content":"Be concise.""""))
        assertTrue(sentBody.contains(""""role":"assistant","content":"Hello!""""))
        assertTrue(sentBody.contains(""""role":"user","content":"Say hello""""))
    }

    @Test
    fun `streamCompletion handles malformed sse json cleanly`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-key".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("data: {not-valid-json\n\n"),
        )

        val events = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-bad",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Ping")),
            ),
        ).toList()

        val failed = events.last() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.MalformedResponse)
    }

    @Test
    fun `streamCompletion detects interrupted sse stream missing DONE and finish_reason`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-key".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"choices":[{"delta":{"content":"Partial"}}]}""" + "\n\n"),
        )

        val events = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-cut",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Ping")),
            ),
        ).toList()

        assertEquals("Partial", events.filterIsInstance<GatewayStreamEvent.Delta>().single().text)
        val failed = events.last() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.Network)
    }

    @Test
    fun `streamCompletion falls back to non streaming json when server returns application json`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-key".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"Non-SSE reply"},"finish_reason":"stop"}]}"""),
        )

        val events = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-json",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()

        val deltas = events.filterIsInstance<GatewayStreamEvent.Delta>().joinToString("") { it.text }
        assertEquals("Non-SSE reply", deltas)
        assertTrue(events.last() is GatewayStreamEvent.Completed)
    }

    @Test
    fun `sendCompletion non streaming fallback returns completed content`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-key".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"Direct reply"},"finish_reason":"stop"}]}"""),
        )

        val result = gateway.sendCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-sync",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
                stream = false,
            ),
        )

        assertTrue(result is GatewayChatResponse.Completed)
        assertEquals("Direct reply", (result as GatewayChatResponse.Completed).content)
    }

    @Test
    fun `coroutine cancellation aborts active streaming http call immediately`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-key".toCharArray())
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

        val collected = mutableListOf<GatewayStreamEvent>()
        val firstDelta = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            gateway.streamCompletion(
                testProfile(),
                GatewayChatRequest(
                    requestId = "req-cancel",
                    modelId = "gpt-4o-mini",
                    messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Stream")),
                ),
            ).collect { event ->
                collected += event
                if (event is GatewayStreamEvent.Delta) {
                    firstDelta.complete(Unit)
                }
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
    fun `missing keystore credential fails closed before network call`() = runBlocking {
        val result = gateway.probeConnection(testProfile(id = "missing-conn"))
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.CredentialUnavailable)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `probeConnection rejects oversized model catalog json without unbounded buffering`() = runBlocking {
        val tightGateway = OpenAiCompatibleGateway(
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
            responseLimits = GatewayResponseLimits(maxModelCatalogBytes = 128L),
        )
        fakeVault.storeCredential("conn-1", "sk-limit".toCharArray())
        val models = (1..20).joinToString(",") { """{"id":"model-number-$it"}""" }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"object":"list","data":[$models]}"""),
        )

        val result = tightGateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.ResponseTooLarge)
        assertEquals(128L, (failure as GatewayFailure.ResponseTooLarge).maxBytes)
        assertFalse(failure.isRetryable)
    }

    @Test
    fun `sendCompletion rejects oversized chat completion json response`() = runBlocking {
        val tightGateway = OpenAiCompatibleGateway(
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
            responseLimits = GatewayResponseLimits(maxChatCompletionBytes = 96L),
        )
        fakeVault.storeCredential("conn-1", "sk-limit".toCharArray())
        val largeReply = "x".repeat(256)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"$largeReply"},"finish_reason":"stop"}]}"""),
        )

        val response = tightGateway.sendCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-big",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
                stream = false,
            ),
        )
        assertTrue(response is GatewayChatResponse.Failed)
        val failure = (response as GatewayChatResponse.Failed).failure
        assertTrue(failure is GatewayFailure.ResponseTooLarge)
        assertEquals(96L, (failure as GatewayFailure.ResponseTooLarge).maxBytes)
    }

    @Test
    fun `probeConnection rejects oversized http error body with ResponseTooLarge`() = runBlocking {
        val tightGateway = OpenAiCompatibleGateway(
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
            responseLimits = GatewayResponseLimits(maxErrorBodyBytes = 64L),
        )
        fakeVault.storeCredential("conn-1", "sk-limit".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(502)
                .setBody("<html>" + "error-payload-".repeat(20) + "</html>"),
        )

        val result = tightGateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.ResponseTooLarge)
        assertEquals(64L, (failure as GatewayFailure.ResponseTooLarge).maxBytes)
    }

    @Test
    fun `http error sanitization redacts echoed bearer credentials and control characters`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-top-secret".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"Invalid header Bearer sk-top-secret\u0007 detected"}}"""),
        )

        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.Authentication)
        assertFalse(failure.userMessage.contains("sk-top-secret"))
        assertFalse(failure.userMessage.contains("\u0007"))
        assertTrue(failure.userMessage.contains("[REDACTED]"))
    }

    @Test
    fun `streamCompletion blocks http redirect without transmitting credentials`() = runBlocking {
        val targetServer = MockWebServer()
        targetServer.start()
        try {
            fakeVault.storeCredential("conn-1", "sk-redirect-secret".toCharArray())
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", targetServer.url("/v1/chat/completions").toString()),
            )

            val events = gateway.streamCompletion(
                testProfile(),
                GatewayChatRequest(
                    requestId = "req-redir",
                    modelId = "gpt-4o-mini",
                    messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
                ),
            ).toList()

            val failed = events.single() as GatewayStreamEvent.Failed
            assertTrue(failed.failure is GatewayFailure.SecurityBlocked)
            assertEquals(0, targetServer.requestCount)
        } finally {
            targetServer.shutdown()
        }
    }

    @Test
    fun `streamCompletion rejects oversized sse line through gateway`() = runBlocking {
        val tightGateway = OpenAiCompatibleGateway(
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
            responseLimits = GatewayResponseLimits(maxSseLineBytes = 48),
        )
        fakeVault.storeCredential("conn-1", "sk-stream-limit".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"choices":[{"delta":{"content":"${"A".repeat(80)}"}}]}""" + "\n\n"),
        )

        val events = tightGateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-sse-big",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()

        val failed = events.last() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.ResponseTooLarge)
    }

    @Test(expected = SsrfBlockedException::class)
    fun `ssrf guarded dns in loopbackOnly mode blocks private lan dns rebinding`() {
        val dns = SsrfGuardedDns(
            expectedHost = "localhost",
            allowPrivateOrLocal = true,
            loopbackOnly = true,
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress("localhost", byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
            },
        )
        dns.lookup("localhost")
    }

    @Test
    fun `provider http client factory enforces explicit connection specs and no redirects`() {
        val factory = ProviderHttpClientFactory()
        val tlsClient = factory.clientForEndpoint(
            configuredHost = "api.example.com",
            allowPrivateOrLocal = false,
            loopbackOnly = false,
            allowCleartext = false,
        )
        assertFalse(tlsClient.followRedirects)
        assertFalse(tlsClient.followSslRedirects)
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), tlsClient.connectionSpecs)

        val loopbackClient = factory.clientForEndpoint(
            configuredHost = "127.0.0.1",
            allowPrivateOrLocal = true,
            loopbackOnly = true,
            allowCleartext = true,
        )
        assertFalse(loopbackClient.followRedirects)
        assertFalse(loopbackClient.followSslRedirects)
        assertEquals(listOf(ConnectionSpec.CLEARTEXT), loopbackClient.connectionSpecs)
    }

    @Test
    fun `blocks credential containing newline or control characters before network call`() = runBlocking {
        fakeVault.storeCredential("conn-1", "sk-bad\r\nX-Injected: evil".toCharArray())
        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Failed)
        val failure = (result as GatewayProbeResult.Failed).failure
        assertTrue(failure is GatewayFailure.CredentialUnavailable)
        assertEquals(0, server.requestCount)
    }

    private fun gatewayWithDns(dns: Dns): OpenAiCompatibleGateway = OpenAiCompatibleGateway(
        descriptor = testDescriptor,
        credentialVault = fakeVault,
        clientFactory = ProviderHttpClientFactory(
            baseClient = OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(1, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
            dnsDelegate = dns,
        ),
    )

    private fun allocateClosedLocalhostPort(): Int {
        val socket = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        return socket.use { it.localPort }
    }

    @Test
    fun `https localhost resolving to loopback passes ssrf guard and enforces MODERN_TLS`() = runBlocking {
        val closedPort = allocateClosedLocalhostPort()
        fakeVault.storeCredential("conn-https-local", "sk-local-tls".toCharArray())
        val loopbackIps = listOf(
            InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByName("::1"),
        )
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = loopbackIps
        }
        val tlsGateway = gatewayWithDns(dns)
        val profile = testProfile(
            id = "conn-https-local",
            baseUrl = "https://localhost:$closedPort/v1",
        )

        val factory = ProviderHttpClientFactory(dnsDelegate = dns)
        val client = factory.clientForEndpoint(
            configuredHost = "localhost",
            allowPrivateOrLocal = true,
            loopbackOnly = true,
            allowCleartext = false,
        )
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), client.connectionSpecs)
        assertEquals(loopbackIps, client.dns.lookup("localhost"))

        // Proceeds past DNS SSRF check into socket connect (ConnectException -> Network), never SecurityBlocked
        val probe = tlsGateway.probeConnection(profile)
        assertTrue(probe is GatewayProbeResult.Failed)
        assertTrue((probe as GatewayProbeResult.Failed).failure is GatewayFailure.Network)
    }

    @Test
    fun `https localhost resolving to private lan address is blocked across probe and stream`() = runBlocking {
        fakeVault.storeCredential("conn-https-lan-rebind", "sk-secret".toCharArray())
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress("localhost", byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
        }
        val tlsGateway = gatewayWithDns(dns)
        val profile = testProfile(
            id = "conn-https-lan-rebind",
            baseUrl = "https://localhost:8443/v1",
        )

        val probe = tlsGateway.probeConnection(profile)
        assertTrue(probe is GatewayProbeResult.Failed)
        val probeFailure = (probe as GatewayProbeResult.Failed).failure
        assertTrue(probeFailure is GatewayFailure.SecurityBlocked)
        assertTrue(probeFailure.userMessage.contains("SSRF protection"))

        val events = tlsGateway.streamCompletion(
            profile,
            GatewayChatRequest(
                requestId = "req-rebind-lan",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Ping")),
            ),
        ).toList()
        val streamFailed = events.single() as GatewayStreamEvent.Failed
        assertTrue(streamFailed.failure is GatewayFailure.SecurityBlocked)
    }

    @Test
    fun `https localhost resolving to public address is blocked across probe and completion`() = runBlocking {
        fakeVault.storeCredential("conn-https-pub-rebind", "sk-secret".toCharArray())
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress("localhost", byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        }
        val tlsGateway = gatewayWithDns(dns)
        val profile = testProfile(
            id = "conn-https-pub-rebind",
            baseUrl = "https://localhost:8443/v1",
        )

        val probe = tlsGateway.probeConnection(profile)
        assertTrue(probe is GatewayProbeResult.Failed)
        val probeFailure = (probe as GatewayProbeResult.Failed).failure
        assertTrue(probeFailure is GatewayFailure.SecurityBlocked)
        assertTrue(probeFailure.userMessage.contains("SSRF protection"))

        val response = tlsGateway.sendCompletion(
            profile,
            GatewayChatRequest(
                requestId = "req-rebind-pub",
                modelId = "gpt-4o-mini",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Ping")),
                stream = false,
            ),
        )
        assertTrue(response is GatewayChatResponse.Failed)
        assertTrue((response as GatewayChatResponse.Failed).failure is GatewayFailure.SecurityBlocked)
    }

    @Test
    fun `https 127_0_0_1 enforces loopbackOnly dns pinning and MODERN_TLS`() = runBlocking {
        val closedPort = allocateClosedLocalhostPort()
        fakeVault.storeCredential("conn-https-127", "sk-127".toCharArray())
        val loopbackIp = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))
        val loopbackOnlyDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(loopbackIp)
        }
        val okGateway = gatewayWithDns(loopbackOnlyDns)
        val profile = testProfile(
            id = "conn-https-127",
            baseUrl = "https://127.0.0.1:$closedPort/v1",
        )

        val client = ProviderHttpClientFactory(dnsDelegate = loopbackOnlyDns).clientForEndpoint(
            configuredHost = "127.0.0.1",
            allowPrivateOrLocal = true,
            loopbackOnly = false, // Verify defense-in-depth fallback inside client factory
            allowCleartext = false,
        )
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), client.connectionSpecs)
        assertEquals(listOf(loopbackIp), client.dns.lookup("127.0.0.1"))

        val allowedProbe = okGateway.probeConnection(profile)
        assertTrue(allowedProbe is GatewayProbeResult.Failed)
        assertTrue((allowedProbe as GatewayProbeResult.Failed).failure is GatewayFailure.Network)

        // Direct SsrfGuardedDns lookup must block non-loopback addresses for 127.0.0.1
        for (badIp in listOf(
            InetAddress.getByAddress("127.0.0.1", byteArrayOf(10, 0, 0, 15)),
            InetAddress.getByAddress("127.0.0.1", byteArrayOf(93, 184.toByte(), 216.toByte(), 34)),
        )) {
            val hijackedClient = ProviderHttpClientFactory(
                dnsDelegate = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(badIp)
                },
            ).clientForEndpoint(
                configuredHost = "127.0.0.1",
                allowPrivateOrLocal = true,
                loopbackOnly = false,
                allowCleartext = false,
            )
            var blocked = false
            try {
                hijackedClient.dns.lookup("127.0.0.1")
            } catch (_: SsrfBlockedException) {
                blocked = true
            }
            assertTrue("Expected SsrfBlockedException for $badIp", blocked)
        }
    }

    @Test
    fun `https 10_0_2_2 preserves emulator host bridge and blocks non-bridge addresses`() = runBlocking {
        fakeVault.storeCredential("conn-https-emu", "sk-emu".toCharArray())
        val emuIp = InetAddress.getByAddress("10.0.2.2", byteArrayOf(10, 0, 2, 2))
        val emuDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(emuIp)
        }
        val factory = ProviderHttpClientFactory(dnsDelegate = emuDns)
        val client = factory.clientForEndpoint(
            configuredHost = "10.0.2.2",
            allowPrivateOrLocal = true,
            loopbackOnly = false, // Verify defense-in-depth fallback inside client factory
            allowCleartext = false,
        )
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), client.connectionSpecs)
        assertEquals(listOf(emuIp), client.dns.lookup("10.0.2.2"))

        // Gateway accepts https://10.0.2.2 without validation or SSRF rejection
        val shortTimeoutGateway = OpenAiCompatibleGateway(
            descriptor = testDescriptor,
            credentialVault = fakeVault,
            clientFactory = ProviderHttpClientFactory(
                baseClient = OkHttpClient.Builder()
                    .connectTimeout(200, TimeUnit.MILLISECONDS)
                    .readTimeout(200, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
                dnsDelegate = emuDns,
            ),
        )
        val emuProbe = shortTimeoutGateway.probeConnection(
            testProfile(
                id = "conn-https-emu",
                baseUrl = "https://10.0.2.2:8443/v1",
            ),
        )
        assertTrue(emuProbe is GatewayProbeResult.Failed)
        val emuFailure = (emuProbe as GatewayProbeResult.Failed).failure
        assertTrue(emuFailure is GatewayFailure.Timeout || emuFailure is GatewayFailure.Network)

        // SsrfGuardedDns returning 127.0.0.1, private LAN, or public IP for 10.0.2.2 must be blocked
        for (badIp in listOf(
            InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 10)),
            InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)),
        )) {
            val badClient = ProviderHttpClientFactory(
                dnsDelegate = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(badIp)
                },
            ).clientForEndpoint(
                configuredHost = "10.0.2.2",
                allowPrivateOrLocal = true,
                loopbackOnly = false,
                allowCleartext = false,
            )
            var blocked = false
            try {
                badClient.dns.lookup("10.0.2.2")
            } catch (_: SsrfBlockedException) {
                blocked = true
            }
            assertTrue("Expected SsrfBlockedException for $badIp on 10.0.2.2", blocked)
        }
    }

    @Test
    fun `legitimate https private lan endpoints pass ssrf guard while blocking metadata`() = runBlocking {
        val closedPort = allocateClosedLocalhostPort()
        fakeVault.storeCredential("conn-https-lan", "sk-lan".toCharArray())
        val lanIp = InetAddress.getByAddress("ollama.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 42))
        val lanDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(lanIp)
        }
        val factory = ProviderHttpClientFactory(dnsDelegate = lanDns)
        val mdnsClient = factory.clientForEndpoint(
            configuredHost = "ollama.local",
            allowPrivateOrLocal = true,
            loopbackOnly = false,
            allowCleartext = false,
        )
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), mdnsClient.connectionSpecs)
        assertEquals(listOf(lanIp), mdnsClient.dns.lookup("ollama.local"))

        val literalLanClient = factory.clientForEndpoint(
            configuredHost = "192.168.1.42",
            allowPrivateOrLocal = true,
            loopbackOnly = false,
            allowCleartext = false,
        )
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), literalLanClient.connectionSpecs)
        assertEquals(listOf(lanIp), literalLanClient.dns.lookup("192.168.1.42"))

        // Through OpenAiCompatibleGateway, a private-LAN HTTPS endpoint passes DNS validation
        // (verified using a closed local socket via DNS override so connect proceeds without SSRF block)
        val lanProceedsGateway = gatewayWithDns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            },
        )
        val allowedProbe = lanProceedsGateway.probeConnection(
            testProfile(
                id = "conn-https-lan",
                baseUrl = "https://ollama.local:$closedPort/v1",
            ).copy(kind = ProviderKind.SELF_HOSTED),
        )
        assertTrue(allowedProbe is GatewayProbeResult.Failed)
        assertTrue((allowedProbe as GatewayProbeResult.Failed).failure is GatewayFailure.Network)

        // Link-local metadata remains blocked even for private-LAN HTTPS endpoints
        val metadataGateway = gatewayWithDns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
            },
        )
        val blockedMetadata = metadataGateway.probeConnection(
            testProfile(
                id = "conn-https-lan",
                baseUrl = "https://ollama.local:8443/v1",
            ).copy(kind = ProviderKind.SELF_HOSTED),
        )
        assertTrue(blockedMetadata is GatewayProbeResult.Failed)
        assertTrue((blockedMetadata as GatewayProbeResult.Failed).failure is GatewayFailure.SecurityBlocked)
    }

    @Test
    fun `openrouter free_only filters paid and auto models and blocks paid model dispatch before network call`() = runBlocking {
        fakeVault.storeCredential("conn-or", "sk-or-test".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "object": "list",
                      "data": [
                        {
                          "id": "meta-llama/llama-3.3-70b-instruct:free",
                          "name": "Llama 3.3 70B (free)",
                          "pricing": {"prompt": "0", "completion": "0", "request": "0", "image": "0"},
                          "architecture": {"output_modalities": ["text"]}
                        },
                        {
                          "id": "openrouter/auto",
                          "pricing": {"prompt": "0", "completion": "0"}
                        },
                        {
                          "id": "openai/gpt-4o",
                          "pricing": {"prompt": "0.0000025", "completion": "0.00001"}
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val openRouterProfile = testProfile(
            id = "conn-or",
        ).copy(
            presetId = FreeProviderPresetId.OPENROUTER_FREE.wireId,
            billingMode = BillingMode.FREE_ONLY,
        )

        val probe = gateway.probeConnection(openRouterProfile) as GatewayProbeResult.Verified
        assertEquals(1, probe.models.size)
        assertEquals("meta-llama/llama-3.3-70b-instruct:free", probe.models.single().id)
        assertEquals(BillingTier.FREE, probe.models.single().billingTier)
        assertEquals(BillingConfidence.VERIFIED_ZERO_PRICE, probe.models.single().billingConfidence)
        assertEquals("openrouter", probe.models.single().sourceId)

        // Dispatching a paid model under FREE_ONLY fails closed with HTTP 403 without hitting network
        val beforeCount = server.requestCount
        val blockedEvents = gateway.streamCompletion(
            openRouterProfile.copy(discoveredModels = probe.models),
            GatewayChatRequest(
                requestId = "req-paid-blocked",
                modelId = "openai/gpt-4o",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        val failed = blockedEvents.single() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.Http)
        assertEquals(403, (failed.failure as GatewayFailure.Http).httpStatus)
        assertEquals(beforeCount, server.requestCount)
    }

    @Test
    fun `expired oauth_pkce_keystore credential fails closed pre-dispatch without network call`() = runBlocking {
        fakeVault.storeCredential("conn-oauth", "sk_live_expired".toCharArray())
        val timedGateway = OpenAiCompatibleGateway(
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
            clock = { 5_000L },
        )

        val expiredProfile = testProfile(
            id = "conn-oauth",
            authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
        ).copy(
            presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
            billingMode = BillingMode.ALLOW_PAID,
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = 4_000L,
                supportsRefresh = false,
                expiryState = OAuthExpiryState.KNOWN,
            ),
        )

        val events = timedGateway.streamCompletion(
            expiredProfile,
            GatewayChatRequest(
                requestId = "req-expired",
                modelId = "openai",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        val failed = events.single() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.Authentication)
        assertTrue(failed.failure.userMessage.contains("expired", ignoreCase = true))
        assertEquals(0, server.requestCount)

        // Unknown OAuth expiry fails closed pre-network on both probe and dispatch
        val unknownExpiryProfile = expiredProfile.copy(
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = null,
                supportsRefresh = false,
                expiryState = OAuthExpiryState.UNKNOWN,
            ),
        )
        val unknownProbe = timedGateway.probeConnection(unknownExpiryProfile) as GatewayProbeResult.Failed
        assertTrue(unknownProbe.failure is GatewayFailure.Authentication)
        val unknownDispatch = timedGateway.streamCompletion(
            unknownExpiryProfile,
            GatewayChatRequest(
                requestId = "req-unknown-exp",
                modelId = "openai",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList().single() as GatewayStreamEvent.Failed
        assertTrue(unknownDispatch.failure is GatewayFailure.Authentication)
        assertEquals(0, server.requestCount)

        // Pollinations BYOP under FREE_ONLY fails closed pre-network on both probe and dispatch
        val freeOnlyPollinations = expiredProfile.copy(
            billingMode = BillingMode.FREE_ONLY,
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = 10_000L,
                supportsRefresh = false,
                expiryState = OAuthExpiryState.KNOWN,
            ),
        )
        val pollProbeBlocked = timedGateway.probeConnection(freeOnlyPollinations) as GatewayProbeResult.Failed
        assertTrue(pollProbeBlocked.failure is GatewayFailure.Http)
        assertEquals(403, (pollProbeBlocked.failure as GatewayFailure.Http).httpStatus)
        val pollDispatchBlocked = timedGateway.sendCompletion(
            freeOnlyPollinations,
            GatewayChatRequest(
                requestId = "req-free-poll",
                modelId = "openai",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ) as GatewayChatResponse.Failed
        assertTrue(pollDispatchBlocked.failure is GatewayFailure.Http)
        assertEquals(403, (pollDispatchBlocked.failure as GatewayFailure.Http).httpStatus)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `unknown remote provider with null sourceId fails closed pre-network while local self_hosted remains operational in free_only`() = runBlocking {
        fakeVault.storeCredential("conn-unknown-remote", "sk-unknown".toCharArray())
        val unknownRemote = testProfile(
            id = "conn-unknown-remote",
            baseUrl = "https://api.together.xyz/v1",
        ).copy(
            presetId = null,
            billingMode = BillingMode.FREE_ONLY,
            discoveredModels = listOf(
                ModelDescriptor(
                    id = "meta-llama/Llama-3-70b",
                    displayName = "Llama 3 70B",
                    sourceConnectionId = "conn-unknown-remote",
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                ),
            ),
        )

        val probeBlocked = gateway.probeConnection(unknownRemote) as GatewayProbeResult.Failed
        assertTrue(probeBlocked.failure is GatewayFailure.Http)
        val probeHttp = probeBlocked.failure as GatewayFailure.Http
        assertEquals(403, probeHttp.httpStatus)
        assertEquals("BILLING_MODE_FREE_ONLY_BLOCKED", probeHttp.providerCode)

        val catalogBlocked = gateway.fetchCatalog(unknownRemote)
        assertTrue(catalogBlocked is ModelCatalogState.Error)

        val streamBlocked = gateway.streamCompletion(
            unknownRemote,
            GatewayChatRequest(
                requestId = "req-unknown-stream",
                modelId = "meta-llama/Llama-3-70b",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList().single() as GatewayStreamEvent.Failed
        assertTrue(streamBlocked.failure is GatewayFailure.Http)
        assertEquals(403, (streamBlocked.failure as GatewayFailure.Http).httpStatus)

        val sendBlocked = gateway.sendCompletion(
            unknownRemote,
            GatewayChatRequest(
                requestId = "req-unknown-send",
                modelId = "meta-llama/Llama-3-70b",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ) as GatewayChatResponse.Failed
        assertTrue(sendBlocked.failure is GatewayFailure.Http)
        assertEquals(403, (sendBlocked.failure as GatewayFailure.Http).httpStatus)
        assertEquals(0, server.requestCount)

        // Legitimate SELF_HOSTED loopback connection works under FREE_ONLY without pricing metadata
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "object": "list",
                      "data": [
                        {"id": "llama3.2:latest", "owned_by": "ollama"},
                        {"id": "proxied-paid", "paid_only": true}
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"id\":\"1\",\"choices\":[{\"delta\":{\"content\":\"Local ok\"}}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )

        val localOllama = testProfile(
            id = "conn-local-ollama",
            authScheme = AuthScheme.NONE_LOCAL,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
        ).copy(
            kind = ProviderKind.SELF_HOSTED,
            presetId = null,
            billingMode = BillingMode.FREE_ONLY,
        )

        val probeOk = gateway.probeConnection(localOllama) as GatewayProbeResult.Verified
        assertEquals(listOf("llama3.2:latest"), probeOk.models.map { it.id })
        assertEquals(BillingTier.FREE, probeOk.models.single().billingTier)

        val streamEvents = gateway.streamCompletion(
            localOllama.copy(discoveredModels = probeOk.models),
            GatewayChatRequest(
                requestId = "req-local-ok",
                modelId = "llama3.2:latest",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        assertTrue(streamEvents.any { it is GatewayStreamEvent.Delta && it.text == "Local ok" })
        assertTrue(streamEvents.any { it is GatewayStreamEvent.Completed })
    }
}
