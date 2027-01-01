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
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.OAuthExpiryState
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
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
                deviceCodeEndpoint = server.url("/api/device/code").toString(),
                tokenEndpoint = server.url("/api/oauth/token").toString(),
                userinfoEndpoint = server.url("/api/oauth/userinfo").toString(),
                accountKeyEndpoint = server.url("/api/account/key").toString(),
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
    fun `full rfc8628 device flow polls pending slow_down seals key checks account key and probes models`() = runBlocking {
        val tokenCalls = AtomicInteger(0)
        var capturedDeviceCode = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/device/code" -> {
                        val form = parseForm(request.body.readUtf8())
                        assertEquals("5", form["budget"])
                        assertEquals("7", form["expiry"])
                        assertEquals("profile", form["scope"])
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "device_code": "dev_secret_code_42",
                                  "user_code": "WXYZ-1234",
                                  "verification_uri": "${server.url("/device")}",
                                  "verification_uri_complete": "${server.url("/device?user_code=WXYZ-1234")}",
                                  "expires_in": 1800,
                                  "interval": 5
                                }
                                """.trimIndent(),
                            )
                    }
                    "/api/oauth/token" -> {
                        val form = parseForm(request.body.readUtf8())
                        assertEquals(PollinationsOAuthDefaults.DEVICE_CODE_GRANT_TYPE, form["grant_type"])
                        capturedDeviceCode = form["device_code"].orEmpty()
                        assertEquals("dev_secret_code_42", capturedDeviceCode)
                        when (tokenCalls.incrementAndGet()) {
                            1 -> MockResponse()
                                .setResponseCode(400)
                                .setBody("""{"error":"authorization_pending"}""")
                            2 -> MockResponse()
                                .setResponseCode(400)
                                .setHeader("Retry-After", "12")
                                .setBody("""{"error":"slow_down"}""")
                            else -> MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """{"access_token":"sk_live_pollinations_999","token_type":"Bearer","expires_in":3600,"scope":"profile"}""",
                                )
                        }
                    }
                    "/api/account/key" -> {
                        assertEquals("Bearer sk_live_pollinations_999", request.getHeader("Authorization"))
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """{"id":"k1","valid":true,"type":"secret","expiresIn":3600,"pollenBudget":4.5,"questPollenOnly":false,"userId":"user-42"}""",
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

        val start = coordinator.startDeviceAuthorization(autoStartPolling = false)
        assertTrue(start is OAuthStartOutcome.Ready)
        val ready = start as OAuthStartOutcome.Ready
        assertEquals("WXYZ-1234", ready.userCode)
        assertEquals(5L, ready.pollIntervalSeconds)
        assertTrue(ready.verificationUriComplete.contains("WXYZ-1234"))

        // device_code must be sealed in Keystore, never in plaintext DataStore metadata
        val sealedDeviceCode = (vault.withCredential(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS) {
            String(it)
        } as CredentialUseResult.Success).value
        assertEquals("dev_secret_code_42", sealedDeviceCode)
        assertNotNull(pendingStore.read())

        val delaysSeen = mutableListOf<Long>()
        val outcome = coordinator.awaitDeviceAuthorization(delayFn = { ms -> delaysSeen += ms })
        assertTrue(outcome is DevicePollOutcome.Connected)
        val connected = outcome as DevicePollOutcome.Connected

        // Interval started at 5s -> authorization_pending kept 5s -> slow_down raised to max(5+5, 12)=12s
        assertEquals(listOf(5_000L, 5_000L, 12_000L), delaysSeen)
        assertEquals("dev_secret_code_42", capturedDeviceCode)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS))

        val profile = connected.profile
        assertEquals(ConnectionStatus.VERIFIED, profile.status)
        assertEquals(AuthScheme.OAUTH_PKCE_KEYSTORE, profile.authScheme)
        assertEquals(BillingMode.ALLOW_PAID, profile.billingMode)
        assertEquals(BillingTier.UNKNOWN, profile.billingTier)
        assertEquals(FreeProviderPresetId.POLLINATIONS_BYOP.wireId, profile.presetId)
        assertEquals("pollen_dev", profile.oauthMetadata?.username)
        assertEquals("user-42", profile.oauthMetadata?.subject)
        assertFalse(profile.oauthMetadata!!.supportsRefresh)
        assertEquals(OAuthExpiryState.KNOWN, profile.oauthMetadata?.expiryState)
        assertEquals(nowEpochMs + 3_600_000L, profile.oauthMetadata?.expiresAtEpochMs)
        assertEquals(false, profile.oauthMetadata?.questPollenOnly)
        assertEquals(4.5, profile.oauthMetadata?.pollenBudget ?: 0.0, 0.001)
        assertFalse(profile.isAuthExpired(nowEpochMs))
        assertTrue(connected.probeResult is GatewayProbeResult.Verified)
        assertEquals(listOf("openai", "claude-paid"), profile.discoveredModels.map { it.id })

        val tokenCheck = vault.withCredential(profile.id) { String(it) } as CredentialUseResult.Success
        assertEquals("sk_live_pollinations_999", tokenCheck.value)
        assertTrue(coordinator.state.first() is OAuthAuthorizationState.Succeeded)
    }

    @Test
    fun `resolveOAuthExpiry and token exchange enforce authoritative expiry across missing invalid zero negative expired and valid cases`() = runBlocking {
        val now = 5_000_000L

        // 1. Valid positive expires_in in token response -> KNOWN (ignores requestedExpiryDays)
        val validToken = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = 1800L,
            requestedExpiryDays = 7,
            nowEpochMs = now,
        )
        assertTrue(validToken.isAcceptable)
        assertEquals(OAuthExpiryState.KNOWN, validToken.expiryState)
        assertEquals(now + 1_800_000L, validToken.expiresAtEpochMs)

        // 2. Missing expires_in with authoritative /api/account/key expiresIn -> KNOWN (ignores requestedExpiryDays)
        val validAccountKeyIn = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = null,
            requestedExpiryDays = 7,
            nowEpochMs = now,
            accountKeyExpiresInSeconds = 3600L,
            accountKeyValid = true,
        )
        assertTrue(validAccountKeyIn.isAcceptable)
        assertEquals(OAuthExpiryState.KNOWN, validAccountKeyIn.expiryState)
        assertEquals(now + 3_600_000L, validAccountKeyIn.expiresAtEpochMs)

        // 3. Missing expires_in with authoritative /api/account/key expiresAt ISO -> KNOWN
        val futureIso = "2027-01-01T00:00:00Z"
        val expectedFutureMs = java.time.Instant.parse(futureIso).toEpochMilli()
        val validAccountKeyAt = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = null,
            requestedExpiryDays = 30,
            nowEpochMs = now,
            accountKeyExpiresAtIso = futureIso,
            accountKeyValid = true,
        )
        assertTrue(validAccountKeyAt.isAcceptable)
        assertEquals(OAuthExpiryState.KNOWN, validAccountKeyAt.expiryState)
        assertEquals(expectedFutureMs, validAccountKeyAt.expiresAtEpochMs)

        // 4. Missing expires_in AND missing /api/account/key expiry -> UNKNOWN fail closed (NEVER falls back to requestedExpiryDays)
        val missingWithRequestedDays = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = null,
            requestedExpiryDays = 7,
            nowEpochMs = now,
            accountKeyExpiresInSeconds = null,
            accountKeyExpiresAtIso = null,
            accountKeyValid = true,
        )
        assertFalse(missingWithRequestedDays.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, missingWithRequestedDays.expiryState)
        assertNull(missingWithRequestedDays.expiresAtEpochMs)

        // 5. Invalid / unparseable / overflow expiry -> UNKNOWN fail closed
        val invalidTokenFlag = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = null,
            requestedExpiryDays = 7,
            nowEpochMs = now,
            tokenExpiryInvalid = true,
        )
        assertFalse(invalidTokenFlag.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, invalidTokenFlag.expiryState)

        val invalidAccountKeyIso = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = null,
            requestedExpiryDays = 7,
            nowEpochMs = now,
            accountKeyExpiresAtIso = "not-an-iso-timestamp",
            accountKeyValid = true,
        )
        assertFalse(invalidAccountKeyIso.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, invalidAccountKeyIso.expiryState)

        val overflowExpiry = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = Long.MAX_VALUE,
            requestedExpiryDays = 7,
            nowEpochMs = now,
        )
        assertFalse(overflowExpiry.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, overflowExpiry.expiryState)

        // 6. Zero expires_in -> UNKNOWN
        val zero = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = 0L,
            requestedExpiryDays = 7,
            nowEpochMs = now,
        )
        assertFalse(zero.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, zero.expiryState)
        assertNull(zero.expiresAtEpochMs)

        // 7. Negative expires_in -> UNKNOWN
        val negative = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = -30L,
            requestedExpiryDays = 7,
            nowEpochMs = now,
        )
        assertFalse(negative.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, negative.expiryState)
        assertNull(negative.expiresAtEpochMs)

        // 8. Expired /api/account/key expiresAt -> UNKNOWN
        val expiredKey = PollinationsOAuthCoordinator.resolveOAuthExpiry(
            tokenExpiresInSeconds = null,
            requestedExpiryDays = 7,
            nowEpochMs = now,
            accountKeyExpiresAtIso = "1970-01-01T00:00:00Z",
            accountKeyValid = true,
        )
        assertFalse(expiredKey.isAcceptable)
        assertEquals(OAuthExpiryState.UNKNOWN, expiredKey.expiryState)
        assertNull(expiredKey.expiresAtEpochMs)

        // End-to-end check: missing token expires_in resolved via authoritative /api/account/key expiresAt (ignoring requested expiryDays=7)
        var modelsHit = 0
        val accountKeyIso = java.time.Instant.ofEpochMilli(nowEpochMs + 1_200_000L).toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d1","user_code":"ABCD-1111","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_account_key_exp","token_type":"Bearer"}""",
                )
                "/api/account/key" -> MockResponse().setResponseCode(200).setBody(
                    """{"id":"k1","valid":true,"expiresAt":"$accountKeyIso","expiresIn":null,"questPollenOnly":false}""",
                )
                "/api/oauth/userinfo" -> MockResponse().setResponseCode(200).setBody("""{"sub":"u1"}""")
                "/v1/models" -> {
                    modelsHit += 1
                    MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"openai","paid_only":false}]}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val accountKeyConnected = coordinator.pollDeviceTokenOnce() as DevicePollOutcome.Connected
        assertEquals(OAuthExpiryState.KNOWN, accountKeyConnected.profile.oauthMetadata?.expiryState)
        assertEquals(nowEpochMs + 1_200_000L, accountKeyConnected.profile.oauthMetadata?.expiresAtEpochMs)
        assertEquals(1, modelsHit)

        // End-to-end check: missing expires_in AND missing /api/account/key expiry (even with requested expiryDays=7) REJECTS without sealing Keystore or probing /models
        val accountOrModelsHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d_miss","user_code":"MISS-7777","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_missing_both","token_type":"Bearer"}""",
                )
                "/api/account/key" -> MockResponse().setResponseCode(200).setBody(
                    """{"id":"k1","valid":true,"expiresAt":null,"expiresIn":null,"questPollenOnly":false}""",
                )
                "/v1/models" -> {
                    accountOrModelsHits.incrementAndGet()
                    MockResponse().setResponseCode(200)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val connectionsBeforeReject = connectionRepo.connections.first().size
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val rejectedMissingBoth = coordinator.pollDeviceTokenOnce()
        assertTrue(rejectedMissingBoth is DevicePollOutcome.Failed)
        assertEquals(0, accountOrModelsHits.get())
        assertEquals(connectionsBeforeReject, connectionRepo.connections.first().size)

        // End-to-end check: invalid string/non-integer expires_in rejects token BEFORE /account/key or /models
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d_inv","user_code":"INV-0001","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_bad_str","token_type":"Bearer","expires_in":"invalid"}""",
                )
                else -> {
                    accountOrModelsHits.incrementAndGet()
                    MockResponse().setResponseCode(404)
                }
            }
        }
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val rejectedInvalid = coordinator.pollDeviceTokenOnce()
        assertTrue(rejectedInvalid is DevicePollOutcome.Failed)
        assertEquals(0, accountOrModelsHits.get())

        // End-to-end check: zero expires_in rejects token BEFORE /account/key or /models
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d2","user_code":"EFGH-2222","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_bad_zero","token_type":"Bearer","expires_in":0}""",
                )
                else -> {
                    accountOrModelsHits.incrementAndGet()
                    MockResponse().setResponseCode(404)
                }
            }
        }
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val rejectedZero = coordinator.pollDeviceTokenOnce()
        assertTrue(rejectedZero is DevicePollOutcome.Failed)
        assertEquals(0, accountOrModelsHits.get())
        assertTrue(coordinator.state.first() is OAuthAuthorizationState.Failed)

        // End-to-end check: negative expires_in rejects token BEFORE /account/key or /models
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d3","user_code":"IJKL-3333","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_bad_neg","token_type":"Bearer","expires_in":-15}""",
                )
                else -> {
                    accountOrModelsHits.incrementAndGet()
                    MockResponse().setResponseCode(404)
                }
            }
        }
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val rejectedNeg = coordinator.pollDeviceTokenOnce()
        assertTrue(rejectedNeg is DevicePollOutcome.Failed)
        assertEquals(0, accountOrModelsHits.get())

        // End-to-end check: expired /api/account/key expiresAt (and invalid string expiresAt) reject without probing /models,
        // and re-authorization failure revokes & invalidates the existing connection's metadata to UNKNOWN.
        val pastIso = java.time.Instant.ofEpochMilli(nowEpochMs - 5_000L).toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d4","user_code":"MNOP-4444","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_expired_key","token_type":"Bearer"}""",
                )
                "/api/account/key" -> MockResponse().setResponseCode(200).setBody(
                    """{"id":"k1","valid":true,"expiresAt":"$pastIso","expiresIn":null}""",
                )
                "/v1/models" -> {
                    accountOrModelsHits.incrementAndGet()
                    MockResponse().setResponseCode(200)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertTrue(
            coordinator.startDeviceAuthorization(
                existingConnectionId = accountKeyConnected.profile.id,
                autoStartPolling = false,
            ) is OAuthStartOutcome.Ready,
        )
        val rejectedExpired = coordinator.pollDeviceTokenOnce()
        assertTrue(rejectedExpired is DevicePollOutcome.Failed)
        assertEquals(0, accountOrModelsHits.get())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(accountKeyConnected.profile.id))
        val invalidatedExisting = connectionRepo.connections.first().first { it.id == accountKeyConnected.profile.id }
        assertEquals(OAuthExpiryState.UNKNOWN, invalidatedExisting.oauthMetadata?.effectiveExpiryState())
        assertTrue(invalidatedExisting.isAuthExpired(nowEpochMs))

        // Invalid /api/account/key expiresAt string also rejects fail-closed
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d5","user_code":"QRST-5555","verification_uri":"${server.url("/device")}","expires_in":600,"interval":1}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"sk_bad_ak_iso","token_type":"Bearer"}""",
                )
                "/api/account/key" -> MockResponse().setResponseCode(200).setBody(
                    """{"id":"k1","valid":true,"expiresAt":"not-a-timestamp","expiresIn":null}""",
                )
                "/v1/models" -> {
                    accountOrModelsHits.incrementAndGet()
                    MockResponse().setResponseCode(200)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val rejectedBadAkIso = coordinator.pollDeviceTokenOnce()
        assertTrue(rejectedBadAkIso is DevicePollOutcome.Failed)
        assertEquals(0, accountOrModelsHits.get())
    }

    @Test
    fun `expired device code access_denied cancel and mismatched verification uri fail closed`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                    """{"device_code":"d_exp","user_code":"CODE-9000","verification_uri":"${server.url("/device")}","expires_in":60,"interval":2}""",
                )
                "/api/oauth/token" -> MockResponse().setResponseCode(400).setBody("""{"error":"access_denied"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Local expiry burns device_code before hitting token server
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val requestsBeforeExpire = server.requestCount
        nowEpochMs += 61_000L
        val expiredOutcome = coordinator.pollDeviceTokenOnce()
        assertTrue(expiredOutcome is DevicePollOutcome.Expired)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS))
        assertEquals(requestsBeforeExpire, server.requestCount)

        // access_denied burns pending state + device_code
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        val deniedOutcome = coordinator.pollDeviceTokenOnce()
        assertTrue(deniedOutcome is DevicePollOutcome.Failed)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS))

        // Cancel burns pending state + device_code
        assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
        assertNotNull(pendingStore.read())
        coordinator.cancelAuthorization()
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS))
        assertTrue(coordinator.state.first() is OAuthAuthorizationState.Idle)

        // Verification URI pointing to an unrelated origin is rejected
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"device_code":"d_evil","user_code":"EVIL-0001","verification_uri":"https://phishing.example.com/device","expires_in":600,"interval":5}""",
                )
        }
        val badHost = coordinator.startDeviceAuthorization(autoStartPolling = false)
        assertTrue(badHost is OAuthStartOutcome.Error)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS))

        // verification_uri_complete pointing to an unrelated origin fails closed (never silently downgraded)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"device_code":"d_evil2","user_code":"EVIL-0002","verification_uri":"${server.url("/device")}","verification_uri_complete":"https://phishing.example.com/device?user_code=EVIL-0002","expires_in":600,"interval":5}""",
                )
        }
        val badCompleteHost = coordinator.startDeviceAuthorization(autoStartPolling = false)
        assertTrue(badCompleteHost is OAuthStartOutcome.Error)
        assertNull(pendingStore.read())
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS))
    }

    @Test
    fun `token endpoint redirect is blocked without following redirect target`() = runBlocking {
        val target = MockWebServer().apply { start() }
        try {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/device/code" -> MockResponse().setResponseCode(200).setBody(
                        """{"device_code":"d_redir","user_code":"REDR-0001","verification_uri":"${server.url("/device")}","expires_in":600,"interval":2}""",
                    )
                    "/api/oauth/token" -> MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", target.url("/steal").toString())
                    else -> MockResponse().setResponseCode(404)
                }
            }
            assertTrue(coordinator.startDeviceAuthorization(autoStartPolling = false) is OAuthStartOutcome.Ready)
            val outcome = coordinator.pollDeviceTokenOnce()
            assertTrue(outcome is DevicePollOutcome.Failed)
            assertTrue((outcome as DevicePollOutcome.Failed).message.contains("redirect", ignoreCase = true))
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
