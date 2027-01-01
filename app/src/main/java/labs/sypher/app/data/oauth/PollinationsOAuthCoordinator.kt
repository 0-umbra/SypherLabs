package labs.sypher.app.data.oauth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.ProviderErrorSanitizer
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.network.ProviderWireJson
import labs.sypher.app.data.network.SsrfBlockedException
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultResult
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.FreeProviderPresets
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.ConnectionRepository
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
data class PendingPkceMetadata(
    val state: String,
    val connectionId: String? = null,
    val displayName: String = FreeProviderPresets.POLLINATIONS_BYOP.displayName,
    val inferenceBaseUrl: String = PollinationsOAuthDefaults.INFERENCE_BASE_URL,
    val authorizeEndpoint: String = PollinationsOAuthDefaults.AUTHORIZE_URL,
    val tokenEndpoint: String = PollinationsOAuthDefaults.TOKEN_URL,
    val userinfoEndpoint: String? = PollinationsOAuthDefaults.USERINFO_URL,
    val redirectUri: String = PollinationsOAuthDefaults.REDIRECT_URI,
    val clientId: String? = null,
    val budget: Int? = PollinationsOAuthDefaults.DEFAULT_BUDGET_POLLEN,
    val expiryDays: Int? = PollinationsOAuthDefaults.DEFAULT_EXPIRY_DAYS,
    val scope: String? = PollinationsOAuthDefaults.DEFAULT_SCOPE,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
)

interface OAuthPendingStore {
    suspend fun read(): PendingPkceMetadata?
    suspend fun write(pending: PendingPkceMetadata)
    suspend fun clear()
}

class InMemoryOAuthPendingStore : OAuthPendingStore {
    private var current: PendingPkceMetadata? = null

    override suspend fun read(): PendingPkceMetadata? = current

    override suspend fun write(pending: PendingPkceMetadata) {
        current = pending
    }

    override suspend fun clear() {
        current = null
    }
}

class DataStoreOAuthPendingStore(
    private val dataStore: DataStore<Preferences>,
) : OAuthPendingStore {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override suspend fun read(): PendingPkceMetadata? {
        val prefs = dataStore.data
            .catch { err -> if (err is IOException) emit(emptyPreferences()) else throw err }
            .first()
        val raw = prefs[KEY_PENDING] ?: return null
        return runCatching { json.decodeFromString(PendingPkceMetadata.serializer(), raw) }.getOrNull()
    }

    override suspend fun write(pending: PendingPkceMetadata) {
        dataStore.edit { prefs ->
            prefs[KEY_PENDING] = json.encodeToString(PendingPkceMetadata.serializer(), pending)
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_PENDING)
        }
    }

    private companion object {
        val KEY_PENDING = stringPreferencesKey("pollinations_oauth_pending_v6")
    }
}

@Serializable
internal data class PollinationsTokenResponseDto(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val scope: String? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
)

@Serializable
internal data class PollinationsUserinfoDto(
    val sub: String? = null,
    @SerialName("preferred_username") val preferredUsername: String? = null,
    val name: String? = null,
)

data class PollinationsOAuthConfig(
    val authorizeEndpoint: String = PollinationsOAuthDefaults.AUTHORIZE_URL,
    val tokenEndpoint: String = PollinationsOAuthDefaults.TOKEN_URL,
    val userinfoEndpoint: String? = PollinationsOAuthDefaults.USERINFO_URL,
    val inferenceBaseUrl: String = PollinationsOAuthDefaults.INFERENCE_BASE_URL,
    val redirectUri: String = PollinationsOAuthDefaults.REDIRECT_URI,
    val clientId: String? = null,
    val budget: Int? = PollinationsOAuthDefaults.DEFAULT_BUDGET_POLLEN,
    val expiryDays: Int? = PollinationsOAuthDefaults.DEFAULT_EXPIRY_DAYS,
    val scope: String? = PollinationsOAuthDefaults.DEFAULT_SCOPE,
)

sealed interface OAuthAuthorizationState {
    data object Idle : OAuthAuthorizationState
    data class AwaitingCallback(
        val authorizeUrl: String,
        val displayName: String,
    ) : OAuthAuthorizationState

    data class Exchanging(val displayName: String) : OAuthAuthorizationState
    data class Succeeded(
        val profile: ProviderConnectionProfile,
        val probeResult: GatewayProbeResult?,
    ) : OAuthAuthorizationState

    data class Failed(val message: String) : OAuthAuthorizationState
}

sealed interface OAuthStartOutcome {
    data class Ready(val authorizeUrl: String) : OAuthStartOutcome
    data class Error(val message: String) : OAuthStartOutcome
}

sealed interface OAuthCallbackOutcome {
    data object Ignored : OAuthCallbackOutcome
    data class Connected(
        val profile: ProviderConnectionProfile,
        val probeResult: GatewayProbeResult?,
    ) : OAuthCallbackOutcome

    data class Failed(val message: String) : OAuthCallbackOutcome
}

object PollinationsOAuthDefaults {
    const val PROVIDER_ID = "pollinations"
    const val AUTHORIZE_URL = "https://enter.pollinations.ai/authorize"
    const val TOKEN_URL = "https://enter.pollinations.ai/api/oauth/token"
    const val USERINFO_URL = "https://enter.pollinations.ai/api/oauth/userinfo"
    const val INFERENCE_BASE_URL = "https://gen.pollinations.ai/v1"
    const val REDIRECT_SCHEME = "sypher"
    const val REDIRECT_HOST = "pollinations.sypher.app"
    const val REDIRECT_PATH = "/oauth/callback"
    const val REDIRECT_URI = "$REDIRECT_SCHEME://$REDIRECT_HOST$REDIRECT_PATH"
    const val DEFAULT_BUDGET_POLLEN = 5
    const val MAX_LINK_BUDGET_POLLEN = 10
    const val DEFAULT_EXPIRY_DAYS = 7
    const val DEFAULT_SCOPE = "profile"
    const val PENDING_VERIFIER_ALIAS = "pollinations_oauth_pending_verifier_v6"
    const val PENDING_TTL_MS = 10 * 60 * 1000L
}

/**
 * Hardened OAuth 2.1 Authorization Code + PKCE (S256) coordinator for Pollinations BYOP.
 *
 * Security invariants:
 * - PKCE `code_verifier` (32 SecureRandom bytes -> 43-char unpadded base64url) is sealed in
 *   Android Keystore via [CredentialVault], never persisted in plaintext DataStore.
 * - Constant-time `state` comparison via [MessageDigest.isEqual] prevents cross-site callback spoofing.
 * - Pending verifier + state are strictly single-use and burned immediately upon matching callback,
 *   expiry, or cancellation.
 * - Token exchange enforces [EndpointValidator], [ProviderHttpClientFactory] (modern TLS, SSRF DNS
 *   pinning, redirect blocking), bounded reads, and `CharArray` buffer zeroing.
 * - Pollinations issues opaque `sk_...` access tokens with no refresh token (`supportsRefresh = false`);
 *   expired tokens fail closed and require explicit user re-authorization.
 */
class PollinationsOAuthCoordinator(
    private val credentialVault: CredentialVault,
    private val pendingStore: OAuthPendingStore,
    private val connectionRepository: ConnectionRepository,
    private val clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    private val responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    private val defaultConfig: PollinationsOAuthConfig = PollinationsOAuthConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private val secureRandom = SecureRandom()
    private val stateMutable = MutableStateFlow<OAuthAuthorizationState>(OAuthAuthorizationState.Idle)
    val state: StateFlow<OAuthAuthorizationState> = stateMutable.asStateFlow()

    fun isMatchingRedirectUri(rawUri: String?): Boolean {
        val trimmed = rawUri?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
        return parsed.scheme.equals(PollinationsOAuthDefaults.REDIRECT_SCHEME, ignoreCase = true) &&
            parsed.host.equals(PollinationsOAuthDefaults.REDIRECT_HOST, ignoreCase = true) &&
            parsed.path == PollinationsOAuthDefaults.REDIRECT_PATH
    }

    suspend fun startAuthorization(
        existingConnectionId: String? = null,
        displayName: String = FreeProviderPresets.POLLINATIONS_BYOP.displayName,
        clientIdOverride: String? = null,
        budgetOverride: Int? = null,
        expiryDaysOverride: Int? = null,
        configOverride: PollinationsOAuthConfig? = null,
    ): OAuthStartOutcome = mutex.withLock {
        val cfg = configOverride ?: defaultConfig
        val cleanName = displayName.trim().ifBlank { FreeProviderPresets.POLLINATIONS_BYOP.displayName }
        val cleanClientId = (clientIdOverride ?: cfg.clientId)?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanClientId != null &&
            !(cleanClientId.startsWith("pk_") || cleanClientId.startsWith("https://"))
        ) {
            val msg = "OAuth client_id must be omitted (keyless), start with pk_, or use an https:// URL."
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return@withLock OAuthStartOutcome.Error(msg)
        }

        val authorizeValidation = validateEndpointUrl("Pollinations Authorize", cfg.authorizeEndpoint)
        if (authorizeValidation is EndpointValidationResult.Invalid) {
            val msg = authorizeValidation.errors.joinToString(" ")
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return@withLock OAuthStartOutcome.Error(msg)
        }
        val tokenValidation = validateEndpointUrl("Pollinations Token", cfg.tokenEndpoint)
        if (tokenValidation is EndpointValidationResult.Invalid) {
            val msg = tokenValidation.errors.joinToString(" ")
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return@withLock OAuthStartOutcome.Error(msg)
        }
        val inferenceValidation = validateEndpointUrl(cleanName, cfg.inferenceBaseUrl)
        if (inferenceValidation is EndpointValidationResult.Invalid) {
            val msg = inferenceValidation.errors.joinToString(" ")
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return@withLock OAuthStartOutcome.Error(msg)
        }

        val normalizedAuthorize = (authorizeValidation as EndpointValidationResult.Valid).normalizedBaseUrl
        val normalizedToken = (tokenValidation as EndpointValidationResult.Valid).normalizedBaseUrl
        val normalizedInference = (inferenceValidation as EndpointValidationResult.Valid).normalizedBaseUrl
        val normalizedUserinfo = cfg.userinfoEndpoint?.trim()?.takeIf { it.isNotEmpty() }?.let { rawUi ->
            when (val uiVal = validateEndpointUrl("Pollinations Userinfo", rawUi)) {
                is EndpointValidationResult.Valid -> uiVal.normalizedBaseUrl
                is EndpointValidationResult.Invalid -> {
                    val msg = uiVal.errors.joinToString(" ")
                    stateMutable.value = OAuthAuthorizationState.Failed(msg)
                    return@withLock OAuthStartOutcome.Error(msg)
                }
            }
        }

        val authorizeHttp = normalizedAuthorize.toHttpUrlOrNull()
        if (authorizeHttp == null) {
            val msg = "Invalid Pollinations authorize endpoint URL."
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return@withLock OAuthStartOutcome.Error(msg)
        }

        val verifierBytes = ByteArray(32)
        val stateBytes = ByteArray(24)
        var verifierString = ""
        var verifierChars: CharArray? = null
        try {
            secureRandom.nextBytes(verifierBytes)
            secureRandom.nextBytes(stateBytes)
            verifierString = Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes)
            val stateToken = Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes)
            val challengeBytes = MessageDigest.getInstance("SHA-256")
                .digest(verifierString.toByteArray(StandardCharsets.US_ASCII))
            val codeChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)

            verifierChars = verifierString.toCharArray()
            val sealResult = credentialVault.storeCredential(
                PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS,
                verifierChars,
            )
            if (sealResult !is CredentialVaultResult.Stored) {
                val msg = when (sealResult) {
                    is CredentialVaultResult.Invalidated -> sealResult.reason
                    is CredentialVaultResult.Unavailable -> sealResult.reason
                    else -> "Failed to seal OAuth PKCE verifier in Android Keystore."
                }
                stateMutable.value = OAuthAuthorizationState.Failed(msg)
                return@withLock OAuthStartOutcome.Error(msg)
            }

            val budget = (budgetOverride ?: cfg.budget)?.coerceIn(1, PollinationsOAuthDefaults.MAX_LINK_BUDGET_POLLEN)
            val expiryDays = (expiryDaysOverride ?: cfg.expiryDays)?.coerceIn(1, 365)
            val scope = cfg.scope?.trim()?.takeIf { it.isNotEmpty() }
            val now = clock()
            val pending = PendingPkceMetadata(
                state = stateToken,
                connectionId = existingConnectionId?.takeIf { it.isNotBlank() },
                displayName = cleanName,
                inferenceBaseUrl = normalizedInference,
                authorizeEndpoint = normalizedAuthorize,
                tokenEndpoint = normalizedToken,
                userinfoEndpoint = normalizedUserinfo,
                redirectUri = cfg.redirectUri,
                clientId = cleanClientId,
                budget = budget,
                expiryDays = expiryDays,
                scope = scope,
                createdAtEpochMs = now,
                expiresAtEpochMs = now + PollinationsOAuthDefaults.PENDING_TTL_MS,
            )
            pendingStore.write(pending)

            val urlBuilder = authorizeHttp.newBuilder()
                .addQueryParameter("response_type", "code")
                .addQueryParameter("redirect_uri", pending.redirectUri)
                .addQueryParameter("code_challenge", codeChallenge)
                .addQueryParameter("code_challenge_method", "S256")
                .addQueryParameter("state", stateToken)
            if (cleanClientId != null) {
                urlBuilder.addQueryParameter("client_id", cleanClientId)
            }
            if (budget != null) {
                urlBuilder.addQueryParameter("budget", budget.toString())
            }
            if (expiryDays != null) {
                urlBuilder.addQueryParameter("expiry", expiryDays.toString())
            }
            if (scope != null) {
                urlBuilder.addQueryParameter("scope", scope)
            }

            val authorizeUrl = urlBuilder.build().toString()
            stateMutable.value = OAuthAuthorizationState.AwaitingCallback(
                authorizeUrl = authorizeUrl,
                displayName = cleanName,
            )
            OAuthStartOutcome.Ready(authorizeUrl)
        } finally {
            verifierBytes.fill(0)
            stateBytes.fill(0)
            verifierChars?.fill('\u0000')
        }
    }

    suspend fun handleCallbackUri(rawUri: String?): OAuthCallbackOutcome {
        val trimmed = rawUri?.trim()?.takeIf { it.isNotEmpty() }
            ?: return OAuthCallbackOutcome.Ignored
        if (!isMatchingRedirectUri(trimmed)) {
            return OAuthCallbackOutcome.Ignored
        }

        val parsedUri = runCatching { URI(trimmed) }.getOrNull()
            ?: return failAndReport("Malformed OAuth callback URI.")
        val params = parseQueryParams(parsedUri.rawQuery)

        val pending: PendingPkceMetadata
        var verifierChars: CharArray? = null
        val preflightOutcome: CallbackPreflight = mutex.withLock {
            val stored = pendingStore.read()
                ?: return@withLock CallbackPreflight.Failed(
                    "No active Pollinations authorization session found. Start OAuth from Connections.",
                )

            val now = clock()
            if (now > stored.expiresAtEpochMs) {
                burnPendingStateLocked()
                return@withLock CallbackPreflight.Failed(
                    "Pollinations OAuth authorization expired before completion. Start again.",
                )
            }

            val returnedState = params["state"].orEmpty()
            if (returnedState.isEmpty() || !constantTimeEquals(stored.state, returnedState)) {
                return@withLock CallbackPreflight.Failed(
                    "OAuth callback state verification failed. Rejecting unsolicited callback.",
                )
            }

            // State matched: immediately burn single-use verifier + pending metadata before network I/O
            val loadedVerifier = when (
                val useRes = credentialVault.withCredential(PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS) { chars ->
                    chars.copyOf()
                }
            ) {
                is CredentialUseResult.Success -> useRes.value
                CredentialUseResult.Missing -> null
                is CredentialUseResult.Invalidated -> null
                is CredentialUseResult.Unavailable -> null
            }
            burnPendingStateLocked()

            val oauthError = params["error"]?.takeIf { it.isNotBlank() }
            if (oauthError != null) {
                loadedVerifier?.fill('\u0000')
                val desc = params["error_description"]?.takeIf { it.isNotBlank() }
                val safeMsg = ProviderErrorSanitizer.sanitize(
                    if (desc != null) "Pollinations authorization denied ($oauthError): $desc"
                    else "Pollinations authorization denied ($oauthError).",
                )
                return@withLock CallbackPreflight.Failed(safeMsg)
            }

            val code = params["code"]?.trim()?.takeIf { it.isNotEmpty() }
            if (code == null) {
                loadedVerifier?.fill('\u0000')
                return@withLock CallbackPreflight.Failed(
                    "Pollinations callback did not include an authorization code.",
                )
            }
            if (loadedVerifier == null || loadedVerifier.isEmpty()) {
                return@withLock CallbackPreflight.Failed(
                    "PKCE verifier could not be recovered from Android Keystore. Start OAuth again.",
                )
            }

            CallbackPreflight.Ready(
                pending = stored,
                code = code,
                verifierChars = loadedVerifier,
            )
        }

        when (preflightOutcome) {
            is CallbackPreflight.Failed -> {
                return failAndReport(preflightOutcome.message)
            }
            is CallbackPreflight.Ready -> {
                pending = preflightOutcome.pending
                verifierChars = preflightOutcome.verifierChars
            }
        }

        stateMutable.value = OAuthAuthorizationState.Exchanging(pending.displayName)
        var accessTokenChars: CharArray? = null
        try {
            val tokenExchange = exchangeCodeForToken(
                pending = pending,
                code = preflightOutcome.code,
                verifierChars = verifierChars!!,
            )
            verifierChars.fill('\u0000')

            when (tokenExchange) {
                is TokenExchangeOutcome.Error -> return failAndReport(tokenExchange.message)
                is TokenExchangeOutcome.Success -> {
                    val tokenStr = tokenExchange.accessToken
                    accessTokenChars = tokenStr.toCharArray()
                    val now = clock()
                    val expiresAt = tokenExchange.expiresInSeconds
                        ?.takeIf { it > 0L }
                        ?.let { sec -> now + sec * 1000L }

                    val userinfo = pending.userinfoEndpoint?.let { uiUrl ->
                        fetchOptionalUserinfo(uiUrl, accessTokenChars!!)
                    }

                    val oauthMeta = OAuthConnectionMetadata(
                        providerId = PollinationsOAuthDefaults.PROVIDER_ID,
                        clientId = pending.clientId,
                        subject = userinfo?.sub?.takeIf { it.isNotBlank() },
                        username = userinfo?.preferredUsername?.takeIf { it.isNotBlank() }
                            ?: userinfo?.name?.takeIf { it.isNotBlank() },
                        grantedScope = tokenExchange.scope ?: pending.scope,
                        issuedAtEpochMs = now,
                        expiresAtEpochMs = expiresAt,
                        supportsRefresh = false,
                    )

                    val draft = ProviderConnectionDraft(
                        id = pending.connectionId,
                        displayName = pending.displayName,
                        kind = ProviderKind.OPENAI_COMPATIBLE,
                        baseUrl = pending.inferenceBaseUrl,
                        authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                        presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                        billingMode = BillingMode.FREE_ONLY,
                        billingTier = BillingTier.MIXED,
                        billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
                        oauthMetadata = oauthMeta,
                    )

                    val saveResult = connectionRepository.saveConnection(
                        draft = draft,
                        apiKey = accessTokenChars,
                        clearStoredCredential = false,
                    )
                    accessTokenChars.fill('\u0000')

                    return when (saveResult) {
                        is ConnectionMutationResult.ValidationError ->
                            failAndReport(saveResult.errors.joinToString(" "))
                        is ConnectionMutationResult.Saved -> {
                            val probeResult = connectionRepository.probeConnection(saveResult.profile.id)
                            val latestProfile = connectionRepository.connections.first()
                                .firstOrNull { it.id == saveResult.profile.id }
                                ?: saveResult.profile
                            stateMutable.value = OAuthAuthorizationState.Succeeded(
                                profile = latestProfile,
                                probeResult = probeResult,
                            )
                            OAuthCallbackOutcome.Connected(
                                profile = latestProfile,
                                probeResult = probeResult,
                            )
                        }
                    }
                }
            }
        } finally {
            verifierChars?.fill('\u0000')
            accessTokenChars?.fill('\u0000')
        }
    }

    suspend fun cancelAuthorization() {
        mutex.withLock {
            burnPendingStateLocked()
            stateMutable.value = OAuthAuthorizationState.Idle
        }
    }

    fun dismissState() {
        stateMutable.value = OAuthAuthorizationState.Idle
    }

    private suspend fun burnPendingStateLocked() {
        runCatching { pendingStore.clear() }
        runCatching { credentialVault.revokeCredential(PollinationsOAuthDefaults.PENDING_VERIFIER_ALIAS) }
    }

    private fun failAndReport(message: String): OAuthCallbackOutcome.Failed {
        val safe = ProviderErrorSanitizer.sanitize(message)
        stateMutable.value = OAuthAuthorizationState.Failed(safe)
        return OAuthCallbackOutcome.Failed(safe)
    }

    private fun validateEndpointUrl(name: String, rawUrl: String): EndpointValidationResult =
        EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = name,
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = rawUrl,
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            ),
        )

    private suspend fun exchangeCodeForToken(
        pending: PendingPkceMetadata,
        code: String,
        verifierChars: CharArray,
    ): TokenExchangeOutcome = withContext(ioDispatcher) {
        val tokenVal = validateEndpointUrl("Pollinations Token", pending.tokenEndpoint)
        if (tokenVal !is EndpointValidationResult.Valid) {
            return@withContext TokenExchangeOutcome.Error("Token endpoint failed security validation.")
        }
        val tokenHttpUrl = tokenVal.normalizedBaseUrl.toHttpUrlOrNull()
            ?: return@withContext TokenExchangeOutcome.Error("Token endpoint URL is malformed.")

        val formBuilder = FormBody.Builder(StandardCharsets.UTF_8)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", pending.redirectUri)
            .add("code_verifier", String(verifierChars))
        if (!pending.clientId.isNullOrBlank()) {
            formBuilder.add("client_id", pending.clientId)
        }

        val request = Request.Builder()
            .url(tokenHttpUrl)
            .header("Accept", "application/json")
            .post(formBuilder.build())
            .build()

        val client = clientFactory.clientForEndpoint(
            configuredHost = tokenHttpUrl.host.removeSurrounding("[", "]"),
            allowPrivateOrLocal = tokenVal.classification.isPrivateOrLocal,
            loopbackOnly = tokenVal.classification.isLoopback,
            allowCleartext = tokenVal.classification.isCleartextHttp,
            callTimeoutSeconds = 20L,
        )
        val call = client.newCall(request)
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        var response: Response? = null
        try {
            response = executeCall(call)
            if (response.isRedirect || response.code in 300..399) {
                return@withContext TokenExchangeOutcome.Error(
                    "Blocked HTTP ${response.code} redirect on OAuth token exchange.",
                )
            }
            val rawText = readBoundedUtf8(response.body, responseLimits.maxModelCatalogBytes)
                ?: return@withContext TokenExchangeOutcome.Error("Pollinations token response exceeded safety limit.")
            val dto = runCatching {
                ProviderWireJson.decodeFromString(PollinationsTokenResponseDto.serializer(), rawText)
            }.getOrNull()

            if (!response.isSuccessful) {
                val errMsg = dto?.errorDescription?.takeIf { it.isNotBlank() }
                    ?: dto?.error?.takeIf { it.isNotBlank() }
                    ?: "OAuth token exchange failed (HTTP ${response.code})."
                return@withContext TokenExchangeOutcome.Error(ProviderErrorSanitizer.sanitize(errMsg))
            }

            val accessToken = dto?.accessToken?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext TokenExchangeOutcome.Error(
                    "Pollinations token endpoint did not return an access_token.",
                )

            TokenExchangeOutcome.Success(
                accessToken = accessToken,
                expiresInSeconds = dto.expiresIn,
                scope = dto.scope?.takeIf { it.isNotBlank() },
            )
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) throw CancellationException("OAuth exchange cancelled", err)
            TokenExchangeOutcome.Error(mapTransportError(err))
        } finally {
            handle.dispose()
            runCatching { response?.close() }
        }
    }

    private suspend fun fetchOptionalUserinfo(
        userinfoUrl: String,
        accessTokenChars: CharArray,
    ): PollinationsUserinfoDto? = withContext(ioDispatcher) {
        val uiVal = validateEndpointUrl("Pollinations Userinfo", userinfoUrl) as? EndpointValidationResult.Valid
            ?: return@withContext null
        val uiHttp = uiVal.normalizedBaseUrl.toHttpUrlOrNull() ?: return@withContext null

        val headerChars = CharArray(BEARER_PREFIX.size + accessTokenChars.size)
        val authHeader = try {
            BEARER_PREFIX.copyInto(headerChars)
            accessTokenChars.copyInto(headerChars, destinationOffset = BEARER_PREFIX.size)
            String(headerChars)
        } finally {
            headerChars.fill('\u0000')
        }

        val request = Request.Builder()
            .url(uiHttp)
            .header("Accept", "application/json")
            .header("Authorization", authHeader)
            .get()
            .build()

        val client = clientFactory.clientForEndpoint(
            configuredHost = uiHttp.host.removeSurrounding("[", "]"),
            allowPrivateOrLocal = uiVal.classification.isPrivateOrLocal,
            loopbackOnly = uiVal.classification.isLoopback,
            allowCleartext = uiVal.classification.isCleartextHttp,
            callTimeoutSeconds = 10L,
        )
        val call = client.newCall(request)
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        var response: Response? = null
        try {
            response = executeCall(call)
            if (!response.isSuccessful || response.isRedirect) return@withContext null
            val raw = readBoundedUtf8(response.body, responseLimits.maxErrorBodyBytes) ?: return@withContext null
            runCatching { ProviderWireJson.decodeFromString(PollinationsUserinfoDto.serializer(), raw) }.getOrNull()
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (_: Throwable) {
            null
        } finally {
            handle.dispose()
            runCatching { response?.close() }
        }
    }

    private fun readBoundedUtf8(body: okhttp3.ResponseBody?, maxBytes: Long): String? {
        if (body == null) return ""
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) return null
        val source = body.source()
        val buf = Buffer()
        return try {
            var total = 0L
            while (true) {
                val read = source.read(buf, minOf(8192L, (maxBytes + 1L) - total))
                if (read == -1L) break
                total += read
                if (total > maxBytes) return null
            }
            buf.readUtf8()
        } finally {
            buf.clear()
        }
    }

    private fun mapTransportError(err: Throwable): String = when (err) {
        is SsrfBlockedException -> err.message ?: "Blocked by SSRF network security policy."
        is SocketTimeoutException -> "Pollinations OAuth token exchange timed out."
        is SSLException -> "TLS verification failed during Pollinations OAuth exchange."
        else -> "Network failure during Pollinations OAuth exchange."
    }

    private suspend fun executeCall(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) cont.resume(response) else runCatching { response.close() }
                    }
                },
            )
        }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
            val decodedKey = runCatching {
                URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name())
            }.getOrDefault(rawKey)
            val decodedVal = runCatching {
                URLDecoder.decode(rawVal, StandardCharsets.UTF_8.name())
            }.getOrDefault(rawVal)
            result[decodedKey] = decodedVal
        }
        return result
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8),
        )

    private sealed interface CallbackPreflight {
        data class Ready(
            val pending: PendingPkceMetadata,
            val code: String,
            val verifierChars: CharArray,
        ) : CallbackPreflight

        data class Failed(val message: String) : CallbackPreflight
    }

    private sealed interface TokenExchangeOutcome {
        data class Success(
            val accessToken: String,
            val expiresInSeconds: Long?,
            val scope: String?,
        ) : TokenExchangeOutcome

        data class Error(val message: String) : TokenExchangeOutcome
    }

    private companion object {
        val BEARER_PREFIX = "Bearer ".toCharArray()
    }
}
