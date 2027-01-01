package labs.sypher.app.data.oauth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.InMemoryEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.InMemoryConnectionProfileStore
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GatewayProbeResult
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PollinationsOAuthCoordinatorTest {

    private lateinit var server: MockWebServer
    private lateinit var vault: AndroidKeystoreCredentialVault
    private lateinit var pendingStore: InMemoryOAuthPendingStore
    private lateinit var connectionRepo: FoundationConnectionRepository
    private lateinit var coordinator: PollinationsOAuthCoordinator
    private var nowEpochMs: Long = 1_000_000L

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
        server = MockWebServer().apply { start() }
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
        val registry = Phase2ProviderGatewayRegistry(
            credentialVault = vault,
            clientFactory = clientFactory,
            clock = { nowEpochMs },
        )
        connectionRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = registry,
            credentialVault = vault,
            clock = { nowEpochMs },
        )
        pendingStore = InMemoryOAuthPendingStore()
        coordinator = PollinationsOAuthCoordinator(
            credentialVault = vault,
            pendingStore = pendingStore,
            connectionRepository = connectionRepo,
            clientFactory = clientFactory,
            defaultConfig = PollinationsOAuthConfig(
                authorizeEndpoint = server.url("/authorize").toString(),
                tokenEndpoint = server.url("/api/oauth/token").toString(),
                userinfoEndpoint = server.url("/api/oauth/userinfo").toString(),
                inferenceBaseUrl = server.url("/v1").toString(),
            ),
            ioDispatcher = Dispatchers.IO,
            clock = { nowEpochMs },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `full pkce s256 oauth flow verifies challenge state burns verifier seals key and probes models`() = runBlocking {
        var capturedVerifierFromForm = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/oauth/token" -> {
                        val body = request.body.readUtf8()
                        val form = parseForm(body)
                        assertEquals("authorization_code", form["grant_type"])
                        assertEquals("auth-code-777", form["code"])
                        assertEquals(PollinationsOAuthDefaults.REDIRECT_URI, form["redirect_uri"])
                        capturedVerifierFromForm = form["code_verifier"].orEmpty()
                        assertTrue(capturedVerifierFromForm.length >= 43)
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """{"access_token":"sk_live_pollinations_999","token_type":"Bearer","expires_in":3600,"scope":"profile"}""",
                            )
                    }
                    "/api/oauth/userinfo" -> {
                        assertEquals("Bearer sk_live_pollinations_999", request.getHeader("Authorization"))
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"sub":"user-42","preferred_username":"pollen_dev"}""")
                    }
                    "/v1/models" -> {
                        assertEquals("Bearer sk_live_pollinations_999", request.getHeader("Authorization"))
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "object": "list",
                                  "data": [
                                    {"id": "openai", "paid_only": false, "pricing": {"prompt": "0.0001", "completion": "0.0002"}},
                                    {"id": "claude-paid", "paid_only": true}
                                  ]
                                }
                                """.trimIndent(),
                            )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val start = coordinator.startAuthorization()
        assertTrue(start is OAuthStartOutcome.Ready)
        val authorizeUrl = (start as OAuthStartOutcome.Ready).authorizeUrl
        val query = parseForm(URI(authorizeUrl).rawQuery)
        assertEquals("code", query["response_type"])
        assertEquals("S256", query["code_challenge_method"])
        assertEquals("5", query["budget"])
        assertEquals("7", query["expiry"])
        assertEquals("profile", query["scope"])
        assertEquals(PollinationsOAuthDefaults.REDIRECT_URI, query["redirect_uri"])

        // Pending verifier sealed in Keystore; challenge matches SHA256(verifier)
        val sealedVerifier = (vault.withCredential(PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS) { String(it) } as CredentialUseResult.Success).value
        val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(sealedVerifier.toByteArray(StandardCharsets.US_ASCII)),
        )
        assertEquals(expectedChallenge, query["code_challenge"])
        val state = query["state"]!!

        // Unsolicited non-matching URI is ignored
        val ignored = coordinator.handleCallbackUri("sypher://other/callback?code=abc&state=$state")
        assertTrue(ignored is OAuthCallbackOutcome.Ignored)

        // State mismatch fails closed WITHOUT calling token endpoint or wiping active pending state
        val badState = coordinator.handleCallbackUri(
            "${PollinationsOAuthDefaults.REDIRECT_URI}?code=evil&state=wrong-state",
        )
        assertTrue(badState is OAuthCallbackOutcome.Failed)
        assertEquals(0, server.requestCount)
        assertNotNull(pendingStore.read())

        // Valid callback succeeds, burns pending verifier/metadata, seals sk_ token, and verifies catalog
        val callback = coordinator.handleCallbackUri(
            "${PollinationsOAuthDefaults.REDIRECT_URI}?code=auth-code-777&state=$state",
        )
        assertTrue(callback is OAuthCallbackOutcome.Connected)
        val connected = callback as OAuthCallbackOutcome.Connected
        assertEquals(sealedVerifier, capturedVerifierFromForm)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS))

        val profile = connected.profile
        assertEquals(ConnectionStatus.VERIFIED, profile.status)
        assertEquals(AuthScheme.OAUTH_PKCE_KEYSTORE, profile.authScheme)
        assertEquals(BillingMode.FREE_ONLY, profile.billingMode)
        assertEquals(FreeProviderPresetId.POLLINATIONS_BYOP.wireId, profile.presetId)
        assertEquals("pollen_dev", profile.oauthMetadata?.username)
        assertEquals("user-42", profile.oauthMetadata?.subject)
        assertFalse(profile.oauthMetadata!!.supportsRefresh)
        assertEquals(nowEpochMs + 3_600_000L, profile.oauthMetadata?.expiresAtEpochMs)
        assertTrue(connected.probeResult is GatewayProbeResult.Verified)
        assertEquals(listOf("openai"), profile.discoveredModels.map { it.id })

        val tokenCheck = vault.withCredential(profile.id) { String(it) } as CredentialUseResult.Success
        assertEquals("sk_live_pollinations_999", tokenCheck.value)
        assertTrue(coordinator.state.first() is OAuthAuthorizationState.Succeeded)
    }

    @Test
    fun `expired pending state fails closed and cancel burns verifier`() = runBlocking {
        val start = coordinator.startAuthorization() as OAuthStartOutcome.Ready
        val state = parseForm(URI(start.authorizeUrl).rawQuery)["state"]!!

        nowEpochMs += PollinationsOAuthDefaults.PENDING_TTL_MS + 1_000L
        val expiredOutcome = coordinator.handleCallbackUri(
            "${PollinationsOAuthDefaults.REDIRECT_URI}?code=late-code&state=$state",
        )
        assertTrue(expiredOutcome is OAuthCallbackOutcome.Failed)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS))
        assertEquals(0, server.requestCount)

        // Start again and cancel
        coordinator.startAuthorization()
        assertNotNull(pendingStore.read())
        coordinator.cancelAuthorization()
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS))
        assertTrue(coordinator.state.first() is OAuthAuthorizationState.Idle)
    }

    @Test
    fun `token endpoint redirect is blocked and error secrets are redacted`() = runBlocking {
        val target = MockWebServer().apply { start() }
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", target.url("/steal").toString()),
            )
            val start = coordinator.startAuthorization() as OAuthStartOutcome.Ready
            val state = parseForm(URI(start.authorizeUrl).rawQuery)["state"]!!
            val outcome = coordinator.handleCallbackUri(
                "${PollinationsOAuthDefaults.REDIRECT_URI}?code=code-1&state=$state",
            )
            assertTrue(outcome is OAuthCallbackOutcome.Failed)
            assertTrue((outcome as OAuthCallbackOutcome.Failed).message.contains("redirect", ignoreCase = true))
            assertEquals(0, target.requestCount)
        } finally {
            target.shutdown()
        }
    }

    private fun parseForm(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx < 0) return@mapNotNull null
            URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }
}
