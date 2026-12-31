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

class GoogleGeminiGatewayTest {

    private lateinit var server: MockWebServer
    private lateinit var fakeVault: InMemoryTestVault
    private lateinit var gateway: GoogleGeminiGateway

    private val testDescriptor = ProviderDescriptor(
        kind = ProviderKind.GOOGLE_GEMINI,
        protocolSummary = "Google Gemini test",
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
        gateway = GoogleGeminiGateway(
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
        id: String = "gemini-1",
        authScheme: AuthScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
        customHeaderName: String? = "x-goog-api-key",
        baseUrl: String = server.url("/").toString().trimEnd('/'),
    ) = ProviderConnectionProfile(
        id = id,
        displayName = "Google Gemini",
        kind = ProviderKind.GOOGLE_GEMINI,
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
    fun `probeConnection fetches generateContent models via x-goog-api-key header without url key query`() = runBlocking {
        fakeVault.storeCredential("gemini-1", "AIzaSyGeminiTestKey123456".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "models": [
                        {
                          "name": "models/gemini-2.5-flash",
                          "displayName": "Gemini 2.5 Flash",
                          "inputTokenLimit": 1048576,
                          "supportedGenerationMethods": ["generateContent", "countTokens"]
                        },
                        {
                          "name": "models/text-embedding-004",
                          "displayName": "Text Embedding 004",
                          "supportedGenerationMethods": ["embedContent"]
                        },
                        {
                          "name": "models/../evil-path",
                          "displayName": "Injected",
                          "supportedGenerationMethods": ["generateContent"]
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val result = gateway.probeConnection(testProfile())
        assertTrue(result is GatewayProbeResult.Verified)
        val verified = result as GatewayProbeResult.Verified
        assertEquals(1, verified.models.size)
        val model = verified.models.single()
        assertEquals("gemini-2.5-flash", model.id)
        assertEquals("Gemini 2.5 Flash", model.displayName)
        assertEquals("Google", model.ownedBy)
        assertEquals(1048576, model.contextWindowTokens)
        assertEquals(DiscoveryCategory.CLOUD, model.category)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1beta/models", recorded.path)
        assertEquals("AIzaSyGeminiTestKey123456", recorded.getHeader("x-goog-api-key"))
        assertNull(recorded.getHeader("Authorization"))
        assertFalse(recorded.path!!.contains("key="))
    }

    @Test
    fun `streamCompletion serializes systemInstruction user-model roles skips thought parts and emits usage`() = runBlocking {
        fakeVault.storeCredential("gemini-1", "AIzaSyStreamKey999999".toCharArray())
        val sseBody = listOf(
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"internal trace","thought":true},{"text":"Hello"}]}}],"usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":1,"totalTokenCount":13}}""",
            "",
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":" Gemini"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":5,"totalTokenCount":17}}""",
            "",
        ).joinToString("\n")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        val request = GatewayChatRequest(
            requestId = "req-gem-1",
            modelId = "gemini-2.5-flash",
            systemDirective = "Answer concisely.",
            messages = listOf(
                GatewayChatMessage(GatewayMessageRole.USER, "Hi"),
                GatewayChatMessage(GatewayMessageRole.ASSISTANT, "Hello!"),
                GatewayChatMessage(GatewayMessageRole.USER, "Greet me"),
            ),
            temperature = 0.2,
            maxOutputTokens = 512,
            stream = true,
        )

        val events = gateway.streamCompletion(testProfile(), request).toList()

        assertTrue(events.first() is GatewayStreamEvent.Started)
        val deltas = events.filterIsInstance<GatewayStreamEvent.Delta>().joinToString("") { it.text }
        assertEquals("Hello Gemini", deltas)
        assertFalse(deltas.contains("internal trace"))

        val completed = events.last() as GatewayStreamEvent.Completed
        assertEquals("STOP", completed.finishReason)
        assertEquals(12, completed.usage?.inputTokens)
        assertEquals(5, completed.usage?.outputTokens)
        assertEquals(17, completed.usage?.totalTokens)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", recorded.path)
        assertEquals("AIzaSyStreamKey999999", recorded.getHeader("x-goog-api-key"))
        assertFalse(recorded.path!!.contains("key="))

        val sentJson = recorded.body.readUtf8()
        assertTrue(sentJson.contains(""""systemInstruction":{"parts":[{"text":"Answer concisely."}]}"""))
        assertTrue(sentJson.contains(""""role":"model","parts":[{"text":"Hello!"}]"""))
        assertTrue(sentJson.contains(""""role":"user","parts":[{"text":"Greet me"}]"""))
        assertTrue(sentJson.contains(""""maxOutputTokens":512"""))
    }

    @Test
    fun `sendCompletion non streaming parses text and usageMetadata`() = runBlocking {
        fakeVault.storeCredential("gemini-1", "AIzaSySyncKey123456".toCharArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "candidates": [
                        {
                          "content": {
                            "role": "model",
                            "parts": [{"text": "Direct Gemini answer"}]
                          },
                          "finishReason": "STOP"
                        }
                      ],
                      "usageMetadata": {
                        "promptTokenCount": 9,
                        "candidatesTokenCount": 3,
                        "totalTokenCount": 12
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val response = gateway.sendCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-gem-sync",
                modelId = "gemini-2.5-flash",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Ping")),
                stream = false,
            ),
        )

        assertTrue(response is GatewayChatResponse.Completed)
        val completed = response as GatewayChatResponse.Completed
        assertEquals("Direct Gemini answer", completed.content)
        assertEquals("STOP", completed.finishReason)
        assertEquals(9, completed.usage?.inputTokens)
        assertEquals(3, completed.usage?.outputTokens)
        assertEquals(12, completed.usage?.totalTokens)

        val recorded = server.takeRequest()
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", recorded.path)
    }

    @Test
    fun `handles safety blocks google error array malformed json redacted keys and model id injection`() = runBlocking {
        fakeVault.storeCredential("gemini-1", "AIzaSySecretKeyToken999".toCharArray())

        // 1. Model ID path injection blocked before network
        val injectedEvents = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-inj",
                modelId = "../../admin?alt=other",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        assertTrue((injectedEvents.single() as GatewayStreamEvent.Failed).failure is GatewayFailure.SecurityBlocked)
        assertEquals(0, server.requestCount)

        // 2. Prompt safety blockReason
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"promptFeedback":{"blockReason":"SAFETY"}}""" + "\n\n"),
        )
        val safetyEvents = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-safety",
                modelId = "gemini-2.5-flash",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Blocked")),
            ),
        ).toList()
        val safetyFail = (safetyEvents.last() as GatewayStreamEvent.Failed).failure as GatewayFailure.Http
        assertEquals("SAFETY", safetyFail.providerCode)

        // 3. Google array error + key redaction on 403
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""[{"error":{"code":403,"message":"API key invalid: AIzaSySecretKeyToken999","status":"PERMISSION_DENIED"}}]"""),
        )
        val authProbe = gateway.probeConnection(testProfile()) as GatewayProbeResult.Failed
        assertTrue(authProbe.failure is GatewayFailure.Authentication)
        assertFalse(authProbe.failure.userMessage.contains("AIzaSySecretKeyToken999"))
        assertTrue(authProbe.failure.userMessage.contains("[REDACTED]"))

        // 4. Unexpected EOF mid-stream without finishReason
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"candidates":[{"content":{"parts":[{"text":"Partial"}]}}]}""" + "\n\n"),
        )
        val dropEvents = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-drop",
                modelId = "gemini-2.5-flash",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        assertEquals("Partial", dropEvents.filterIsInstance<GatewayStreamEvent.Delta>().single().text)
        assertTrue((dropEvents.last() as GatewayStreamEvent.Failed).failure is GatewayFailure.Network)

        // 5. Malformed SSE JSON
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("data: {broken\n\n"),
        )
        val malformed = gateway.streamCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-malformed",
                modelId = "gemini-2.5-flash",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
            ),
        ).toList()
        assertTrue((malformed.last() as GatewayStreamEvent.Failed).failure is GatewayFailure.MalformedResponse)
    }

    @Test
    fun `blocks redirects ssrf dns rebinding response size limits and supports cancellation`() = runBlocking {
        fakeVault.storeCredential("gemini-1", "AIzaSyGuard123456".toCharArray())

        // 1. Redirect blocked
        val targetServer = MockWebServer()
        targetServer.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", targetServer.url("/v1beta/models").toString()),
            )
            val redir = gateway.probeConnection(testProfile()) as GatewayProbeResult.Failed
            assertTrue(redir.failure is GatewayFailure.SecurityBlocked)
            assertEquals(0, targetServer.requestCount)
        } finally {
            targetServer.shutdown()
        }

        // 2. Response size limit enforced
        val tightGateway = GoogleGeminiGateway(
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
            responseLimits = GatewayResponseLimits(maxChatCompletionBytes = 64L),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"candidates":[{"content":{"parts":[{"text":"${"Z".repeat(200)}"}]},"finishReason":"STOP"}]}"""),
        )
        val oversized = tightGateway.sendCompletion(
            testProfile(),
            GatewayChatRequest(
                requestId = "req-big",
                modelId = "gemini-2.5-flash",
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi")),
                stream = false,
            ),
        ) as GatewayChatResponse.Failed
        assertTrue(oversized.failure is GatewayFailure.ResponseTooLarge)

        // 3. SSRF DNS rebinding blocked
        val ssrfGateway = GoogleGeminiGateway(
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
                        listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
                },
            ),
        )
        val ssrfFail = ssrfGateway.probeConnection(
            testProfile(baseUrl = "https://generativelanguage.googleapis.com"),
        ) as GatewayProbeResult.Failed
        assertTrue(ssrfFail.failure is GatewayFailure.SecurityBlocked)

        // 4. Cooperative coroutine cancellation
        val slowBody = Buffer().writeUtf8(
            """data: {"candidates":[{"content":{"parts":[{"text":"First"}]}}]}""" + "\n\n" +
                ": keepalive\n\n".repeat(150) +
                """data: {"candidates":[{"content":{"parts":[{"text":"End"}]},"finishReason":"STOP"}]}""" + "\n\n",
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
                    modelId = "gemini-2.5-flash",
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
}
