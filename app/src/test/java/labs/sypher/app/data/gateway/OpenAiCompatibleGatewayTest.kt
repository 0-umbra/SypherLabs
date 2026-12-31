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
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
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
}
