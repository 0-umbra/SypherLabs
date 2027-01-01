package labs.sypher.app.data.oauth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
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
import labs.sypher.app.domain.model.OAuthExpiryState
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
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
data class PendingDeviceAuthMetadata(
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String,
    val connectionId: String? = null,
    val displayName: String = FreeProviderPresets.POLLINATIONS_BYOP.displayName,
    val inferenceBaseUrl: String = PollinationsOAuthDefaults.INFERENCE_BASE_URL,
    val deviceCodeEndpoint: String = PollinationsOAuthDefaults.DEVICE_CODE_URL,
    val tokenEndpoint: String = PollinationsOAuthDefaults.TOKEN_URL,
    val userinfoEndpoint: String? = PollinationsOAuthDefaults.USERINFO_URL,
    val accountKeyEndpoint: String? = PollinationsOAuthDefaults.ACCOUNT_KEY_URL,
    val clientId: String? = null,
    val budget: Int? = PollinationsOAuthDefaults.DEFAULT_BUDGET_POLLEN,
    val expiryDays: Int? = PollinationsOAuthDefaults.DEFAULT_EXPIRY_DAYS,
    val scope: String? = PollinationsOAuthDefaults.DEFAULT_SCOPE,
    val pollIntervalSeconds: Long = PollinationsOAuthDefaults.DEFAULT_POLL_INTERVAL_SECONDS,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
)

interface OAuthPendingStore {
    suspend fun read(): PendingDeviceAuthMetadata?
    suspend fun write(pending: PendingDeviceAuthMetadata)
    suspend fun clear()
}

class InMemoryOAuthPendingStore : OAuthPendingStore {
    private var current: PendingDeviceAuthMetadata? = null

    override suspend fun read(): PendingDeviceAuthMetadata? = current

    override suspend fun write(pending: PendingDeviceAuthMetadata) {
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

    override suspend fun read(): PendingDeviceAuthMetadata? {
        val prefs = dataStore.data
            .catch { err -> if (err is IOException) emit(emptyPreferences()) else throw err }
            .first()
        val raw = prefs[KEY_PENDING] ?: return null
        return runCatching { json.decodeFromString(PendingDeviceAuthMetadata.serializer(), raw) }.getOrNull()
    }

    override suspend fun write(pending: PendingDeviceAuthMetadata) {
        dataStore.edit { prefs ->
            prefs[KEY_PENDING] = json.encodeToString(PendingDeviceAuthMetadata.serializer(), pending)
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_PENDING)
        }
    }

    private companion object {
        val KEY_PENDING = stringPreferencesKey("pollinations_oauth_device_pending_v7")
    }
}

@Serializable
internal data class PollinationsDeviceCodeResponseDto(
    @SerialName("device_code") val deviceCode: String? = null,
    @SerialName("user_code") val userCode: String? = null,
    @SerialName("verification_uri") val verificationUri: String? = null,
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val interval: Long? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
)

@Serializable
internal data class PollinationsTokenResponseDto(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: JsonElement? = null,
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

@Serializable
internal data class PollinationsAccountKeyDto(
    val valid: Boolean? = null,
    val expiresAt: JsonElement? = null,
    val expiresIn: JsonElement? = null,
    val pollenBudget: Double? = null,
    val questPollenOnly: Boolean? = null,
    val userId: String? = null,
)

data class ResolvedOAuthExpiry(
    val expiresAtEpochMs: Long?,
    val expiryState: OAuthExpiryState,
    val isAcceptable: Boolean,
    val rejectionReason: String? = null,
)

data class PollinationsOAuthConfig(
    val deviceCodeEndpoint: String = PollinationsOAuthDefaults.DEVICE_CODE_URL,
    val tokenEndpoint: String = PollinationsOAuthDefaults.TOKEN_URL,
    val userinfoEndpoint: String? = PollinationsOAuthDefaults.USERINFO_URL,
    val accountKeyEndpoint: String? = PollinationsOAuthDefaults.ACCOUNT_KEY_URL,
    val inferenceBaseUrl: String = PollinationsOAuthDefaults.INFERENCE_BASE_URL,
    val clientId: String? = null,
    val budget: Int? = PollinationsOAuthDefaults.DEFAULT_BUDGET_POLLEN,
    val expiryDays: Int? = PollinationsOAuthDefaults.DEFAULT_EXPIRY_DAYS,
    val scope: String? = PollinationsOAuthDefaults.DEFAULT_SCOPE,
)

sealed interface OAuthAuthorizationState {
    data object Idle : OAuthAuthorizationState
    data object RequestingCode : OAuthAuthorizationState
    data class AwaitingDeviceApproval(
        val userCode: String,
        val verificationUri: String,
        val verificationUriComplete: String,
        val displayName: String,
        val pollIntervalSeconds: Long,
        val expiresAtEpochMs: Long,
    ) : OAuthAuthorizationState

    data class Exchanging(val displayName: String) : OAuthAuthorizationState
    data class Succeeded(
        val profile: ProviderConnectionProfile,
        val probeResult: GatewayProbeResult?,
    ) : OAuthAuthorizationState

    data class Failed(val message: String) : OAuthAuthorizationState
}

sealed interface OAuthStartOutcome {
    data class Ready(
        val userCode: String,
        val verificationUri: String,
        val verificationUriComplete: String,
        val pollIntervalSeconds: Long,
        val expiresAtEpochMs: Long,
    ) : OAuthStartOutcome

    data class Error(val message: String) : OAuthStartOutcome
}

sealed interface DevicePollOutcome {
    data class Pending(val nextIntervalSeconds: Long) : DevicePollOutcome
    data class Connected(
        val profile: ProviderConnectionProfile,
        val probeResult: GatewayProbeResult?,
    ) : DevicePollOutcome

    data class Failed(val message: String) : DevicePollOutcome
    data object Expired : DevicePollOutcome
    data object Cancelled : DevicePollOutcome
}

object PollinationsOAuthDefaults {
    const val PROVIDER_ID = "pollinations"
    const val DEVICE_CODE_URL = "https://enter.pollinations.ai/api/device/code"
    const val TOKEN_URL = "https://enter.pollinations.ai/api/oauth/token"
    const val USERINFO_URL = "https://enter.pollinations.ai/api/oauth/userinfo"
    const val ACCOUNT_KEY_URL = "https://enter.pollinations.ai/api/account/key"
    const val INFERENCE_BASE_URL = "https://gen.pollinations.ai/v1"
    const val DEVICE_CODE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
    const val DEFAULT_BUDGET_POLLEN = 5
    const val MAX_LINK_BUDGET_POLLEN = 10
    const val DEFAULT_EXPIRY_DAYS = 7
    const val MAX_EXPIRY_DAYS = 365
    const val DEFAULT_SCOPE = "profile"
    const val DEFAULT_POLL_INTERVAL_SECONDS = 10L
    const val MIN_POLL_INTERVAL_SECONDS = 1L
    const val MAX_POLL_INTERVAL_SECONDS = 60L
    const val SLOW_DOWN_INCREMENT_SECONDS = 5L
    const val DEFAULT_DEVICE_TTL_SECONDS = 1800L
    const val MAX_DEVICE_TTL_SECONDS = 3600L
    const val PENDING_DEVICE_CODE_ALIAS = "pollinations_oauth_pending_device_code_v7"
    const val MS_PER_DAY = 86_400_000L
}

/**
 * Hardened RFC 8628 Device Authorization Grant coordinator for Pollinations BYOP.
 *
 * Security & lifecycle invariants:
 * - No custom URI scheme deep-link callback is registered or trusted (`sypher://` removed);
 *   authorization runs via `POST /api/device/code` + browser approval at `verification_uri_complete`
 *   + background polling at `POST /api/oauth/token`.
 * - `device_code` is sealed in Android Keystore via [CredentialVault], never written to DataStore.
 * - `verification_uri` and `verification_uri_complete` are validated via [EndpointValidator] and
 *   must share scheme and host with the configured `deviceCodeEndpoint`.
 * - `sk_...` credentials have no refresh tokens (`supportsRefresh = false`) and strict authoritative expiry:
 *   - Requested `expiryDays` can be modified by the user during consent and is NEVER trusted as proof of expiry.
 *   - `expires_in > 0` in the token response -> [OAuthExpiryState.KNOWN]
 *   - `expires_in` invalid or `<= 0` -> [OAuthExpiryState.UNKNOWN] (rejected immediately without calling `/api/account/key` or `/models`)
 *   - `expires_in` absent -> uses authoritative `expiresIn > 0` or future `expiresAt` from `/api/account/key` -> [OAuthExpiryState.KNOWN];
 *     if neither provides a verifiable future expiry, sets [OAuthExpiryState.UNKNOWN] and rejects credential use without probing `/models`.
 */
class PollinationsOAuthCoordinator(
    private val credentialVault: CredentialVault,
    private val pendingStore: OAuthPendingStore,
    private val connectionRepository: ConnectionRepository,
    private val clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    private val responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    private val defaultConfig: PollinationsOAuthConfig = PollinationsOAuthConfig(),
    private val coroutineScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private val pollJobLock = Any()
    private var activePollJob: Job? = null
    private val stateMutable = MutableStateFlow<OAuthAuthorizationState>(OAuthAuthorizationState.Idle)
    val state: StateFlow<OAuthAuthorizationState> = stateMutable.asStateFlow()

    suspend fun resumePendingIfActive() {
        val resumed = mutex.withLock {
            if (stateMutable.value !is OAuthAuthorizationState.Idle) return@withLock false
            val stored = pendingStore.read() ?: return@withLock false
            if (clock() > stored.expiresAtEpochMs) {
                burnPendingStateLocked()
                return@withLock false
            }
            val hasDeviceCode = when (
                val res = credentialVault.withCredential(
                    PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS,
                ) { chars -> chars.isNotEmpty() }
            ) {
                is CredentialUseResult.Success -> res.value
                else -> false
            }
            if (!hasDeviceCode) {
                burnPendingStateLocked()
                return@withLock false
            }
            stateMutable.value = OAuthAuthorizationState.AwaitingDeviceApproval(
                userCode = stored.userCode,
                verificationUri = stored.verificationUri,
                verificationUriComplete = stored.verificationUriComplete,
                displayName = stored.displayName,
                pollIntervalSeconds = stored.pollIntervalSeconds,
                expiresAtEpochMs = stored.expiresAtEpochMs,
            )
            true
        }
        if (resumed && coroutineScope != null) {
            launchBackgroundPolling()
        }
    }

    suspend fun startDeviceAuthorization(
        existingConnectionId: String? = null,
        displayName: String = FreeProviderPresets.POLLINATIONS_BYOP.displayName,
        clientIdOverride: String? = null,
        budgetOverride: Int? = null,
        expiryDaysOverride: Int? = null,
        configOverride: PollinationsOAuthConfig? = null,
        autoStartPolling: Boolean = coroutineScope != null,
    ): OAuthStartOutcome {
        cancelBackgroundPolling()

        val cfg = configOverride ?: defaultConfig
        val cleanName = displayName.trim().ifBlank { FreeProviderPresets.POLLINATIONS_BYOP.displayName }
        val cleanClientId = (clientIdOverride ?: cfg.clientId)?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanClientId != null && !cleanClientId.startsWith("pk_")) {
            val msg = "Pollinations Device Flow client_id must be omitted (keyless) or start with pk_."
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }

        val deviceVal = validateEndpointUrl("Pollinations Device Code", cfg.deviceCodeEndpoint)
        if (deviceVal is EndpointValidationResult.Invalid) {
            val msg = deviceVal.errors.joinToString(" ")
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }
        val tokenVal = validateEndpointUrl("Pollinations Token", cfg.tokenEndpoint)
        if (tokenVal is EndpointValidationResult.Invalid) {
            val msg = tokenVal.errors.joinToString(" ")
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }
        val inferenceVal = validateEndpointUrl(cleanName, cfg.inferenceBaseUrl)
        if (inferenceVal is EndpointValidationResult.Invalid) {
            val msg = inferenceVal.errors.joinToString(" ")
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }

        val normalizedDevice = (deviceVal as EndpointValidationResult.Valid).normalizedBaseUrl
        val normalizedToken = (tokenVal as EndpointValidationResult.Valid).normalizedBaseUrl
        val normalizedInference = (inferenceVal as EndpointValidationResult.Valid).normalizedBaseUrl
        val normalizedUserinfo = cfg.userinfoEndpoint?.trim()?.takeIf { it.isNotEmpty() }?.let { rawUi ->
            when (val uiVal = validateEndpointUrl("Pollinations Userinfo", rawUi)) {
                is EndpointValidationResult.Valid -> uiVal.normalizedBaseUrl
                is EndpointValidationResult.Invalid -> {
                    val msg = uiVal.errors.joinToString(" ")
                    stateMutable.value = OAuthAuthorizationState.Failed(msg)
                    return OAuthStartOutcome.Error(msg)
                }
            }
        }
        val normalizedAccountKey = cfg.accountKeyEndpoint?.trim()?.takeIf { it.isNotEmpty() }?.let { rawAk ->
            when (val akVal = validateEndpointUrl("Pollinations Account Key", rawAk)) {
                is EndpointValidationResult.Valid -> akVal.normalizedBaseUrl
                is EndpointValidationResult.Invalid -> {
                    val msg = akVal.errors.joinToString(" ")
                    stateMutable.value = OAuthAuthorizationState.Failed(msg)
                    return OAuthStartOutcome.Error(msg)
                }
            }
        }

        val budget = (budgetOverride ?: cfg.budget)?.coerceIn(1, PollinationsOAuthDefaults.MAX_LINK_BUDGET_POLLEN)
        val rawExpiryDays = expiryDaysOverride ?: cfg.expiryDays
        val expiryDays = rawExpiryDays?.takeIf { it in 1..PollinationsOAuthDefaults.MAX_EXPIRY_DAYS }
        if (rawExpiryDays != null && expiryDays == null) {
            val msg = "Pollinations key expiry must be between 1 and ${PollinationsOAuthDefaults.MAX_EXPIRY_DAYS} days."
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }
        val scope = cfg.scope?.trim()?.takeIf { it.isNotEmpty() }

        stateMutable.value = OAuthAuthorizationState.RequestingCode
        val deviceCodeResult = requestDeviceCode(
            deviceVal = deviceVal,
            deviceEndpointUrl = normalizedDevice,
            clientId = cleanClientId,
            scope = scope,
            budget = budget,
            expiryDays = expiryDays,
        )

        if (deviceCodeResult is DeviceCodeRequestOutcome.Error) {
            stateMutable.value = OAuthAuthorizationState.Failed(deviceCodeResult.message)
            return OAuthStartOutcome.Error(deviceCodeResult.message)
        }

        val issued = deviceCodeResult as DeviceCodeRequestOutcome.Issued
        if (issued.expiresInSeconds != null && issued.expiresInSeconds <= 0L) {
            issued.deviceCodeChars.fill('\u0000')
            val msg = "Pollinations returned an already-expired device_code."
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }
        val expectedDeviceUri = runCatching { URI(normalizedDevice) }.getOrNull()
        val verifiedUri = validateVerificationUrl(
            rawUrl = issued.verificationUri,
            expectedOriginUri = expectedDeviceUri,
            allowQuery = false,
        )
        val verifiedCompleteUri = if (issued.verificationUriComplete != null) {
            validateVerificationUrl(
                rawUrl = issued.verificationUriComplete,
                expectedOriginUri = expectedDeviceUri,
                allowQuery = true,
            )
        } else {
            verifiedUri
        }

        if (verifiedUri == null || verifiedCompleteUri == null) {
            issued.deviceCodeChars.fill('\u0000')
            val msg = "Pollinations returned an unsafe or mismatched device verification URL."
            stateMutable.value = OAuthAuthorizationState.Failed(msg)
            return OAuthStartOutcome.Error(msg)
        }

        val now = clock()
        val ttlSeconds = issued.expiresInSeconds
            ?.takeIf { it > 0L }
            ?.coerceAtMost(PollinationsOAuthDefaults.MAX_DEVICE_TTL_SECONDS)
            ?: PollinationsOAuthDefaults.DEFAULT_DEVICE_TTL_SECONDS
        val pollInterval = (issued.intervalSeconds ?: PollinationsOAuthDefaults.DEFAULT_POLL_INTERVAL_SECONDS)
            .coerceIn(
                PollinationsOAuthDefaults.MIN_POLL_INTERVAL_SECONDS,
                PollinationsOAuthDefaults.MAX_POLL_INTERVAL_SECONDS,
            )

        val pending = PendingDeviceAuthMetadata(
            userCode = issued.userCode,
            verificationUri = verifiedUri,
            verificationUriComplete = verifiedCompleteUri,
            connectionId = existingConnectionId?.takeIf { it.isNotBlank() },
            displayName = cleanName,
            inferenceBaseUrl = normalizedInference,
            deviceCodeEndpoint = normalizedDevice,
            tokenEndpoint = normalizedToken,
            userinfoEndpoint = normalizedUserinfo,
            accountKeyEndpoint = normalizedAccountKey,
            clientId = cleanClientId,
            budget = budget,
            expiryDays = expiryDays,
            scope = scope,
            pollIntervalSeconds = pollInterval,
            createdAtEpochMs = now,
            expiresAtEpochMs = now + ttlSeconds * 1000L,
        )

        val sealed = mutex.withLock {
            try {
                val storeRes = credentialVault.storeCredential(
                    PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS,
                    issued.deviceCodeChars,
                )
                if (storeRes !is CredentialVaultResult.Stored) {
                    val msg = when (storeRes) {
                        is CredentialVaultResult.Invalidated -> storeRes.reason
                        is CredentialVaultResult.Unavailable -> storeRes.reason
                        else -> "Failed to seal OAuth device_code in Android Keystore."
                    }
                    burnPendingStateLocked()
                    stateMutable.value = OAuthAuthorizationState.Failed(msg)
                    return@withLock msg
                }
                pendingStore.write(pending)
                stateMutable.value = OAuthAuthorizationState.AwaitingDeviceApproval(
                    userCode = pending.userCode,
                    verificationUri = pending.verificationUri,
                    verificationUriComplete = pending.verificationUriComplete,
                    displayName = pending.displayName,
                    pollIntervalSeconds = pending.pollIntervalSeconds,
                    expiresAtEpochMs = pending.expiresAtEpochMs,
                )
                null
            } finally {
                issued.deviceCodeChars.fill('\u0000')
            }
        }

        if (sealed != null) {
            return OAuthStartOutcome.Error(sealed)
        }

        if (autoStartPolling) {
            launchBackgroundPolling()
        }

        return OAuthStartOutcome.Ready(
            userCode = pending.userCode,
            verificationUri = pending.verificationUri,
            verificationUriComplete = pending.verificationUriComplete,
            pollIntervalSeconds = pending.pollIntervalSeconds,
            expiresAtEpochMs = pending.expiresAtEpochMs,
        )
    }

    fun launchBackgroundPolling(scopeOverride: CoroutineScope? = null): Job? {
        val targetScope = scopeOverride ?: coroutineScope ?: return null
        return synchronized(pollJobLock) {
            activePollJob?.cancel()
            val job = targetScope.launch {
                awaitDeviceAuthorization(delayFn = { ms -> delay(ms) })
            }
            activePollJob = job
            job
        }
    }

    suspend fun awaitDeviceAuthorization(
        delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    ): DevicePollOutcome {
        while (true) {
            currentCoroutineContext().ensureActive()
            val pending = mutex.withLock { pendingStore.read() }
                ?: return DevicePollOutcome.Cancelled
            val intervalMs = pending.pollIntervalSeconds
                .coerceIn(
                    PollinationsOAuthDefaults.MIN_POLL_INTERVAL_SECONDS,
                    PollinationsOAuthDefaults.MAX_POLL_INTERVAL_SECONDS,
                ) * 1000L
            delayFn(intervalMs)
            when (val outcome = pollDeviceTokenOnce()) {
                is DevicePollOutcome.Pending -> continue
                is DevicePollOutcome.Connected,
                is DevicePollOutcome.Failed,
                is DevicePollOutcome.Expired,
                is DevicePollOutcome.Cancelled,
                -> return outcome
            }
        }
    }

    suspend fun pollDeviceTokenOnce(): DevicePollOutcome {
        var deviceCodeChars: CharArray? = null
        val pending: PendingDeviceAuthMetadata
        val preflight: PollPreflight = mutex.withLock {
            val stored = pendingStore.read()
                ?: return@withLock PollPreflight.Cancelled
            val now = clock()
            if (now > stored.expiresAtEpochMs) {
                burnPendingStateLocked()
                return@withLock PollPreflight.Expired
            }
            val loadedDeviceCode = when (
                val useRes = credentialVault.withCredential(
                    PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS,
                ) { chars -> chars.copyOf() }
            ) {
                is CredentialUseResult.Success -> useRes.value
                CredentialUseResult.Missing,
                is CredentialUseResult.Invalidated,
                is CredentialUseResult.Unavailable,
                -> null
            }
            if (loadedDeviceCode == null || loadedDeviceCode.isEmpty()) {
                burnPendingStateLocked()
                return@withLock PollPreflight.Failed(
                    "OAuth device code could not be recovered from Android Keystore. Start authorization again.",
                )
            }
            PollPreflight.Ready(pending = stored, deviceCodeChars = loadedDeviceCode)
        }

        when (preflight) {
            PollPreflight.Cancelled -> return DevicePollOutcome.Cancelled
            PollPreflight.Expired -> {
                val msg = "Pollinations device authorization code expired before approval. Start again."
                stateMutable.value = OAuthAuthorizationState.Failed(msg)
                return DevicePollOutcome.Expired
            }
            is PollPreflight.Failed -> {
                stateMutable.value = OAuthAuthorizationState.Failed(preflight.message)
                return DevicePollOutcome.Failed(preflight.message)
            }
            is PollPreflight.Ready -> {
                pending = preflight.pending
                deviceCodeChars = preflight.deviceCodeChars
            }
        }

        val tokenOutcome = try {
            exchangeDeviceCodeForToken(
                pending = pending,
                deviceCodeChars = deviceCodeChars!!,
            )
        } finally {
            deviceCodeChars?.fill('\u0000')
        }

        return when (tokenOutcome) {
            is DeviceTokenPollResult.AuthorizationPending -> {
                mutex.withLock {
                    val latest = pendingStore.read() ?: return@withLock DevicePollOutcome.Cancelled
                    if (latest.userCode != pending.userCode) return@withLock DevicePollOutcome.Cancelled
                    DevicePollOutcome.Pending(latest.pollIntervalSeconds)
                }
            }

            is DeviceTokenPollResult.SlowDown -> {
                mutex.withLock {
                    val latest = pendingStore.read() ?: return@withLock DevicePollOutcome.Cancelled
                    if (latest.userCode != pending.userCode) return@withLock DevicePollOutcome.Cancelled
                    val nextInterval = maxOf(
                        latest.pollIntervalSeconds + PollinationsOAuthDefaults.SLOW_DOWN_INCREMENT_SECONDS,
                        tokenOutcome.retryAfterSeconds ?: 0L,
                    ).coerceAtMost(PollinationsOAuthDefaults.MAX_POLL_INTERVAL_SECONDS)
                    val updated = latest.copy(pollIntervalSeconds = nextInterval)
                    pendingStore.write(updated)
                    stateMutable.value = OAuthAuthorizationState.AwaitingDeviceApproval(
                        userCode = updated.userCode,
                        verificationUri = updated.verificationUri,
                        verificationUriComplete = updated.verificationUriComplete,
                        displayName = updated.displayName,
                        pollIntervalSeconds = updated.pollIntervalSeconds,
                        expiresAtEpochMs = updated.expiresAtEpochMs,
                    )
                    DevicePollOutcome.Pending(nextInterval)
                }
            }

            is DeviceTokenPollResult.FatalError -> {
                mutex.withLock {
                    val latest = pendingStore.read()
                    if (latest?.userCode == pending.userCode) {
                        burnPendingStateLocked()
                    }
                }
                val safe = ProviderErrorSanitizer.sanitize(tokenOutcome.message)
                stateMutable.value = OAuthAuthorizationState.Failed(safe)
                if (tokenOutcome.isExpired) DevicePollOutcome.Expired else DevicePollOutcome.Failed(safe)
            }

            is DeviceTokenPollResult.TransientNetworkError -> {
                mutex.withLock {
                    val latest = pendingStore.read() ?: return@withLock DevicePollOutcome.Cancelled
                    if (latest.userCode != pending.userCode) return@withLock DevicePollOutcome.Cancelled
                    if (clock() > latest.expiresAtEpochMs) {
                        burnPendingStateLocked()
                        val msg = "Pollinations device authorization expired before reaching token server."
                        stateMutable.value = OAuthAuthorizationState.Failed(msg)
                        return@withLock DevicePollOutcome.Expired
                    }
                    DevicePollOutcome.Pending(latest.pollIntervalSeconds)
                }
            }

            is DeviceTokenPollResult.Approved -> {
                val stillActive = mutex.withLock {
                    val latest = pendingStore.read()
                    val matched = latest != null && latest.userCode == pending.userCode
                    if (matched) {
                        burnPendingStateLocked()
                    }
                    matched
                }
                if (!stillActive) {
                    return DevicePollOutcome.Cancelled
                }

                stateMutable.value = OAuthAuthorizationState.Exchanging(pending.displayName)
                finalizeApprovedToken(pending = pending, approved = tokenOutcome)
            }
        }
    }

    private suspend fun finalizeApprovedToken(
        pending: PendingDeviceAuthMetadata,
        approved: DeviceTokenPollResult.Approved,
    ): DevicePollOutcome {
        val accessTokenChars = approved.accessToken.toCharArray()
        try {
            val now = clock()
            // Fail closed immediately on invalid or non-positive token expires_in before any follow-up call
            val immediateExpiry = resolveOAuthExpiry(
                tokenExpiresInSeconds = approved.expiresInSeconds,
                requestedExpiryDays = pending.expiryDays,
                nowEpochMs = now,
                tokenExpiryInvalid = approved.expiresInInvalid,
            )
            if (approved.expiresInInvalid || (approved.expiresInSeconds != null && !immediateExpiry.isAcceptable)) {
                revokeConnectionIfExisting(pending.connectionId)
                val msg = immediateExpiry.rejectionReason
                    ?: "Pollinations returned an invalid OAuth token expiry."
                stateMutable.value = OAuthAuthorizationState.Failed(msg)
                return DevicePollOutcome.Failed(msg)
            }

            // Check /api/account/key for authoritative expiry when token omitted expires_in,
            // plus key validity and questPollenOnly / pollenBudget metadata. Never called when token expires_in <= 0 or invalid.
            val accountKeyInfo = pending.accountKeyEndpoint?.let { akUrl ->
                fetchOptionalAccountKey(akUrl, accessTokenChars)
            }

            val parsedAccountKeyExpiresIn = parseExpirySecondsElement(accountKeyInfo?.expiresIn)
            val parsedAccountKeyExpiresAt = parseIsoTimestampElement(accountKeyInfo?.expiresAt)
            val accountKeyInvalid =
                parsedAccountKeyExpiresIn is ParsedExpirySeconds.Invalid ||
                    parsedAccountKeyExpiresAt is ParsedIsoTimestamp.Invalid

            val resolvedExpiry = resolveOAuthExpiry(
                tokenExpiresInSeconds = approved.expiresInSeconds,
                requestedExpiryDays = pending.expiryDays,
                nowEpochMs = now,
                accountKeyExpiresInSeconds = (parsedAccountKeyExpiresIn as? ParsedExpirySeconds.Present)?.seconds,
                accountKeyExpiresAtIso = (parsedAccountKeyExpiresAt as? ParsedIsoTimestamp.Present)?.rawIso,
                accountKeyValid = accountKeyInfo?.valid,
                tokenExpiryInvalid = approved.expiresInInvalid,
                accountKeyExpiryInvalid = accountKeyInvalid,
            )

            if (!resolvedExpiry.isAcceptable ||
                resolvedExpiry.expiryState != OAuthExpiryState.KNOWN ||
                resolvedExpiry.expiresAtEpochMs == null
            ) {
                revokeConnectionIfExisting(pending.connectionId)
                val msg = resolvedExpiry.rejectionReason
                    ?: "Pollinations OAuth token expiry could not be verified and cannot be used safely. Re-authorize in Connections."
                stateMutable.value = OAuthAuthorizationState.Failed(msg)
                return DevicePollOutcome.Failed(msg)
            }

            val userinfo = pending.userinfoEndpoint?.let { uiUrl ->
                fetchOptionalUserinfo(uiUrl, accessTokenChars)
            }

            val oauthMeta = OAuthConnectionMetadata(
                providerId = PollinationsOAuthDefaults.PROVIDER_ID,
                clientId = pending.clientId,
                subject = userinfo?.sub?.takeIf { it.isNotBlank() }
                    ?: accountKeyInfo?.userId?.takeIf { it.isNotBlank() },
                username = userinfo?.preferredUsername?.takeIf { it.isNotBlank() }
                    ?: userinfo?.name?.takeIf { it.isNotBlank() },
                grantedScope = approved.scope ?: pending.scope,
                issuedAtEpochMs = now,
                expiresAtEpochMs = resolvedExpiry.expiresAtEpochMs,
                supportsRefresh = false,
                expiryState = resolvedExpiry.expiryState,
                questPollenOnly = accountKeyInfo?.questPollenOnly,
                pollenBudget = accountKeyInfo?.pollenBudget ?: pending.budget?.toDouble(),
            )

            val draft = ProviderConnectionDraft(
                id = pending.connectionId,
                displayName = pending.displayName,
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = pending.inferenceBaseUrl,
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
                billingMode = BillingMode.ALLOW_PAID,
                billingTier = BillingTier.UNKNOWN,
                billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
                oauthMetadata = oauthMeta,
            )

            val saveResult = connectionRepository.saveConnection(
                draft = draft,
                apiKey = accessTokenChars,
                clearStoredCredential = false,
            )

            return when (saveResult) {
                is ConnectionMutationResult.ValidationError -> {
                    val safe = ProviderErrorSanitizer.sanitize(saveResult.errors.joinToString(" "))
                    stateMutable.value = OAuthAuthorizationState.Failed(safe)
                    DevicePollOutcome.Failed(safe)
                }

                is ConnectionMutationResult.Saved -> {
                    val probeResult = connectionRepository.probeConnection(saveResult.profile.id)
                    val latestProfile = connectionRepository.connections.first()
                        .firstOrNull { it.id == saveResult.profile.id }
                        ?: saveResult.profile
                    stateMutable.value = OAuthAuthorizationState.Succeeded(
                        profile = latestProfile,
                        probeResult = probeResult,
                    )
                    DevicePollOutcome.Connected(
                        profile = latestProfile,
                        probeResult = probeResult,
                    )
                }
            }
        } finally {
            accessTokenChars.fill('\u0000')
        }
    }

    private suspend fun revokeConnectionIfExisting(connectionId: String?) {
        val cleanId = connectionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        runCatching { credentialVault.revokeCredential(cleanId) }
        val existing = runCatching {
            connectionRepository.connections.first().firstOrNull { it.id == cleanId }
        }.getOrNull() ?: return
        val invalidatedMeta = (
            existing.oauthMetadata ?: OAuthConnectionMetadata(providerId = PollinationsOAuthDefaults.PROVIDER_ID)
            ).copy(
            expiresAtEpochMs = null,
            expiryState = OAuthExpiryState.UNKNOWN,
        )
        runCatching {
            connectionRepository.saveConnection(
                draft = ProviderConnectionDraft(
                    id = existing.id,
                    displayName = existing.displayName,
                    kind = existing.kind,
                    baseUrl = existing.baseUrl,
                    authScheme = existing.authScheme,
                    customHeaderName = existing.customHeaderName.orEmpty(),
                    notes = existing.notes,
                    presetId = existing.presetId,
                    billingMode = existing.billingMode,
                    billingTier = existing.billingTier,
                    billingConfidence = existing.billingConfidence,
                    oauthMetadata = invalidatedMeta,
                ),
                apiKey = null,
                clearStoredCredential = true,
            )
        }
    }

    suspend fun cancelAuthorization() {
        cancelBackgroundPolling()
        mutex.withLock {
            burnPendingStateLocked()
            stateMutable.value = OAuthAuthorizationState.Idle
        }
    }

    fun dismissState() {
        stateMutable.value = OAuthAuthorizationState.Idle
    }

    private fun cancelBackgroundPolling() {
        synchronized(pollJobLock) {
            activePollJob?.cancel()
            activePollJob = null
        }
    }

    private suspend fun burnPendingStateLocked() {
        runCatching { pendingStore.clear() }
        runCatching {
            credentialVault.revokeCredential(PollinationsOAuthDefaults.PENDING_DEVICE_CODE_ALIAS)
        }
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

    private fun validateVerificationUrl(
        rawUrl: String?,
        expectedOriginUri: URI?,
        allowQuery: Boolean,
    ): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() } || trimmed.contains('\\')) {
            return null
        }
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (parsed.rawUserInfo != null || parsed.rawFragment != null) return null
        if (!allowQuery && parsed.rawQuery != null) return null

        val basePart = if (parsed.rawQuery != null) trimmed.substringBefore('?') else trimmed
        val validation = validateEndpointUrl("Pollinations Verification", basePart)
        if (validation !is EndpointValidationResult.Valid) return null

        val validatedHttp = validation.normalizedBaseUrl.toHttpUrlOrNull() ?: return null
        if (expectedOriginUri != null) {
            val expectedHttp = expectedOriginUri.toString().toHttpUrlOrNull() ?: return null
            if (!validatedHttp.scheme.equals(expectedHttp.scheme, ignoreCase = true) ||
                !validatedHttp.host.equals(expectedHttp.host, ignoreCase = true) ||
                validatedHttp.port != expectedHttp.port
            ) {
                return null
            }
        }

        return if (parsed.rawQuery != null) {
            val fullHttp = "${validation.normalizedBaseUrl}?${parsed.rawQuery}".toHttpUrlOrNull()
                ?: return null
            fullHttp.toString()
        } else {
            validation.normalizedBaseUrl
        }
    }

    private suspend fun requestDeviceCode(
        deviceVal: EndpointValidationResult.Valid,
        deviceEndpointUrl: String,
        clientId: String?,
        scope: String?,
        budget: Int?,
        expiryDays: Int?,
    ): DeviceCodeRequestOutcome = withContext(ioDispatcher) {
        val httpUrl = deviceEndpointUrl.toHttpUrlOrNull()
            ?: return@withContext DeviceCodeRequestOutcome.Error("Device authorization endpoint URL is malformed.")

        val formBuilder = FormBody.Builder(StandardCharsets.UTF_8)
        if (!clientId.isNullOrBlank()) {
            formBuilder.add("client_id", clientId)
        }
        if (!scope.isNullOrBlank()) {
            formBuilder.add("scope", scope)
        }
        if (budget != null) {
            formBuilder.add("budget", budget.toString())
        }
        if (expiryDays != null) {
            formBuilder.add("expiry", expiryDays.toString())
        }

        val request = Request.Builder()
            .url(httpUrl)
            .header("Accept", "application/json")
            .post(formBuilder.build())
            .build()

        val client = clientFactory.clientForEndpoint(
            configuredHost = httpUrl.host.removeSurrounding("[", "]"),
            allowPrivateOrLocal = deviceVal.classification.isPrivateOrLocal,
            loopbackOnly = deviceVal.classification.isLoopback,
            allowCleartext = deviceVal.classification.isCleartextHttp,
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
                return@withContext DeviceCodeRequestOutcome.Error(
                    "Blocked HTTP ${response.code} redirect on Pollinations device code request.",
                )
            }
            val rawText = readBoundedUtf8(response.body, responseLimits.maxModelCatalogBytes)
                ?: return@withContext DeviceCodeRequestOutcome.Error(
                    "Pollinations device code response exceeded safety limit.",
                )
            val dto = runCatching {
                ProviderWireJson.decodeFromString(PollinationsDeviceCodeResponseDto.serializer(), rawText)
            }.getOrNull()

            if (!response.isSuccessful) {
                val errMsg = dto?.errorDescription?.takeIf { it.isNotBlank() }
                    ?: dto?.error?.takeIf { it.isNotBlank() }
                    ?: "Pollinations device authorization failed (HTTP ${response.code})."
                return@withContext DeviceCodeRequestOutcome.Error(ProviderErrorSanitizer.sanitize(errMsg))
            }

            val deviceCode = dto?.deviceCode?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext DeviceCodeRequestOutcome.Error(
                    "Pollinations device endpoint did not return device_code.",
                )
            val userCode = dto.userCode?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext DeviceCodeRequestOutcome.Error(
                    "Pollinations device endpoint did not return user_code.",
                )
            val verificationUri = dto.verificationUri?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext DeviceCodeRequestOutcome.Error(
                    "Pollinations device endpoint did not return verification_uri.",
                )

            DeviceCodeRequestOutcome.Issued(
                deviceCodeChars = deviceCode.toCharArray(),
                userCode = userCode,
                verificationUri = verificationUri,
                verificationUriComplete = dto.verificationUriComplete?.trim()?.takeIf { it.isNotEmpty() },
                expiresInSeconds = dto.expiresIn,
                intervalSeconds = dto.interval,
            )
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) throw CancellationException("Device code request cancelled", err)
            DeviceCodeRequestOutcome.Error(mapTransportError(err))
        } finally {
            handle.dispose()
            runCatching { response?.close() }
        }
    }

    private suspend fun exchangeDeviceCodeForToken(
        pending: PendingDeviceAuthMetadata,
        deviceCodeChars: CharArray,
    ): DeviceTokenPollResult = withContext(ioDispatcher) {
        val tokenVal = validateEndpointUrl("Pollinations Token", pending.tokenEndpoint)
        if (tokenVal !is EndpointValidationResult.Valid) {
            return@withContext DeviceTokenPollResult.FatalError("Token endpoint failed security validation.")
        }
        val tokenHttpUrl = tokenVal.normalizedBaseUrl.toHttpUrlOrNull()
            ?: return@withContext DeviceTokenPollResult.FatalError("Token endpoint URL is malformed.")

        val formBuilder = FormBody.Builder(StandardCharsets.UTF_8)
            .add("grant_type", PollinationsOAuthDefaults.DEVICE_CODE_GRANT_TYPE)
            .add("device_code", String(deviceCodeChars))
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
                return@withContext DeviceTokenPollResult.FatalError(
                    "Blocked HTTP ${response.code} redirect on OAuth device token poll.",
                )
            }
            val rawText = readBoundedUtf8(response.body, responseLimits.maxModelCatalogBytes)
                ?: return@withContext DeviceTokenPollResult.FatalError(
                    "Pollinations token response exceeded safety limit.",
                )
            val dto = runCatching {
                ProviderWireJson.decodeFromString(PollinationsTokenResponseDto.serializer(), rawText)
            }.getOrNull()

            if (!response.isSuccessful) {
                val errCode = dto?.error?.trim()?.lowercase()
                return@withContext when (errCode) {
                    "authorization_pending" -> DeviceTokenPollResult.AuthorizationPending
                    "slow_down" -> DeviceTokenPollResult.SlowDown(
                        retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull(),
                    )
                    "access_denied" -> DeviceTokenPollResult.FatalError(
                        "Pollinations device authorization was denied.",
                    )
                    "expired_token" -> DeviceTokenPollResult.FatalError(
                        "Pollinations device authorization code expired. Start again.",
                        isExpired = true,
                    )
                    "invalid_grant", "invalid_client", "invalid_request", "unsupported_grant_type" -> {
                        val desc = dto?.errorDescription?.takeIf { it.isNotBlank() } ?: errCode
                        DeviceTokenPollResult.FatalError(
                            "Pollinations OAuth token exchange rejected ($errCode): $desc",
                        )
                    }
                    else -> {
                        val errMsg = dto?.errorDescription?.takeIf { it.isNotBlank() }
                            ?: errCode?.takeIf { it.isNotBlank() }
                            ?: "OAuth device token exchange failed (HTTP ${response.code})."
                        if (response.code >= 500) {
                            DeviceTokenPollResult.TransientNetworkError
                        } else {
                            DeviceTokenPollResult.FatalError(errMsg)
                        }
                    }
                }
            }

            val accessToken = dto?.accessToken?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext DeviceTokenPollResult.FatalError(
                    "Pollinations token endpoint did not return an access_token.",
                )

            val parsedExpiresIn = parseExpirySecondsElement(dto.expiresIn)
            DeviceTokenPollResult.Approved(
                accessToken = accessToken,
                expiresInSeconds = (parsedExpiresIn as? ParsedExpirySeconds.Present)?.seconds,
                expiresInInvalid = parsedExpiresIn is ParsedExpirySeconds.Invalid,
                scope = dto.scope?.takeIf { it.isNotBlank() },
            )
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) throw CancellationException("OAuth device poll cancelled", err)
            when (err) {
                is SsrfBlockedException,
                is SSLException,
                -> DeviceTokenPollResult.FatalError(mapTransportError(err))
                else -> DeviceTokenPollResult.TransientNetworkError
            }
        } finally {
            handle.dispose()
            runCatching { response?.close() }
        }
    }

    private suspend fun fetchOptionalUserinfo(
        userinfoUrl: String,
        accessTokenChars: CharArray,
    ): PollinationsUserinfoDto? = fetchAuthedJson(
        label = "Pollinations Userinfo",
        rawUrl = userinfoUrl,
        accessTokenChars = accessTokenChars,
    ) { raw ->
        runCatching { ProviderWireJson.decodeFromString(PollinationsUserinfoDto.serializer(), raw) }.getOrNull()
    }

    private suspend fun fetchOptionalAccountKey(
        accountKeyUrl: String,
        accessTokenChars: CharArray,
    ): PollinationsAccountKeyDto? = fetchAuthedJson(
        label = "Pollinations Account Key",
        rawUrl = accountKeyUrl,
        accessTokenChars = accessTokenChars,
    ) { raw ->
        runCatching { ProviderWireJson.decodeFromString(PollinationsAccountKeyDto.serializer(), raw) }.getOrNull()
    }

    private suspend fun <T> fetchAuthedJson(
        label: String,
        rawUrl: String,
        accessTokenChars: CharArray,
        decode: (String) -> T?,
    ): T? = withContext(ioDispatcher) {
        val urlVal = validateEndpointUrl(label, rawUrl) as? EndpointValidationResult.Valid
            ?: return@withContext null
        val httpUrl = urlVal.normalizedBaseUrl.toHttpUrlOrNull() ?: return@withContext null

        val headerChars = CharArray(BEARER_PREFIX.size + accessTokenChars.size)
        val authHeader = try {
            BEARER_PREFIX.copyInto(headerChars)
            accessTokenChars.copyInto(headerChars, destinationOffset = BEARER_PREFIX.size)
            String(headerChars)
        } finally {
            headerChars.fill('\u0000')
        }

        val request = Request.Builder()
            .url(httpUrl)
            .header("Accept", "application/json")
            .header("Authorization", authHeader)
            .get()
            .build()

        val client = clientFactory.clientForEndpoint(
            configuredHost = httpUrl.host.removeSurrounding("[", "]"),
            allowPrivateOrLocal = urlVal.classification.isPrivateOrLocal,
            loopbackOnly = urlVal.classification.isLoopback,
            allowCleartext = urlVal.classification.isCleartextHttp,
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
            decode(raw)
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
        is SocketTimeoutException -> "Pollinations OAuth request timed out."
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

    private sealed interface DeviceCodeRequestOutcome {
        data class Issued(
            val deviceCodeChars: CharArray,
            val userCode: String,
            val verificationUri: String,
            val verificationUriComplete: String?,
            val expiresInSeconds: Long?,
            val intervalSeconds: Long?,
        ) : DeviceCodeRequestOutcome

        data class Error(val message: String) : DeviceCodeRequestOutcome
    }

    private sealed interface PollPreflight {
        data object Cancelled : PollPreflight
        data object Expired : PollPreflight
        data class Failed(val message: String) : PollPreflight
        data class Ready(
            val pending: PendingDeviceAuthMetadata,
            val deviceCodeChars: CharArray,
        ) : PollPreflight
    }

    private sealed interface ParsedExpirySeconds {
        data object Missing : ParsedExpirySeconds
        data class Present(val seconds: Long) : ParsedExpirySeconds
        data object Invalid : ParsedExpirySeconds
    }

    private sealed interface ParsedIsoTimestamp {
        data object Missing : ParsedIsoTimestamp
        data class Present(val rawIso: String) : ParsedIsoTimestamp
        data object Invalid : ParsedIsoTimestamp
    }

    private sealed interface DeviceTokenPollResult {
        data object AuthorizationPending : DeviceTokenPollResult
        data class SlowDown(val retryAfterSeconds: Long?) : DeviceTokenPollResult
        data object TransientNetworkError : DeviceTokenPollResult
        data class Approved(
            val accessToken: String,
            val expiresInSeconds: Long?,
            val expiresInInvalid: Boolean = false,
            val scope: String?,
        ) : DeviceTokenPollResult

        data class FatalError(
            val message: String,
            val isExpired: Boolean = false,
        ) : DeviceTokenPollResult
    }

    companion object {
        private val BEARER_PREFIX = "Bearer ".toCharArray()

        private fun parseExpirySecondsElement(element: JsonElement?): ParsedExpirySeconds {
            if (element == null || element is JsonNull) return ParsedExpirySeconds.Missing
            val prim = element as? JsonPrimitive ?: return ParsedExpirySeconds.Invalid
            if (prim.isString) return ParsedExpirySeconds.Invalid
            val parsed = prim.content.toLongOrNull() ?: return ParsedExpirySeconds.Invalid
            return ParsedExpirySeconds.Present(parsed)
        }

        private fun parseIsoTimestampElement(element: JsonElement?): ParsedIsoTimestamp {
            if (element == null || element is JsonNull) return ParsedIsoTimestamp.Missing
            val prim = element as? JsonPrimitive ?: return ParsedIsoTimestamp.Invalid
            if (!prim.isString) return ParsedIsoTimestamp.Invalid
            val trimmed = prim.content.trim()
            if (trimmed.isEmpty()) return ParsedIsoTimestamp.Invalid
            return ParsedIsoTimestamp.Present(trimmed)
        }

        private fun parseIsoInstantEpochMs(raw: String): Long? =
            runCatching { Instant.parse(raw).toEpochMilli() }
                .getOrElse {
                    runCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }.getOrNull()
                }

        private fun addSecondsSafely(nowEpochMs: Long, seconds: Long): Long? =
            runCatching { Math.addExact(nowEpochMs, Math.multiplyExact(seconds, 1000L)) }.getOrNull()

        fun resolveOAuthExpiry(
            tokenExpiresInSeconds: Long?,
            @Suppress("UNUSED_PARAMETER") requestedExpiryDays: Int? = null,
            nowEpochMs: Long,
            accountKeyExpiresInSeconds: Long? = null,
            accountKeyExpiresAtIso: String? = null,
            accountKeyValid: Boolean? = null,
            tokenExpiryInvalid: Boolean = false,
            accountKeyExpiryInvalid: Boolean = false,
        ): ResolvedOAuthExpiry {
            // requestedExpiryDays is intentionally ignored: consent parameters may be altered by the user and are never authoritative proof of expiry.
            if (tokenExpiryInvalid) {
                return ResolvedOAuthExpiry(
                    expiresAtEpochMs = null,
                    expiryState = OAuthExpiryState.UNKNOWN,
                    isAcceptable = false,
                    rejectionReason = "Pollinations returned an invalid OAuth token expires_in value. Credential rejected.",
                )
            }

            if (tokenExpiresInSeconds != null && tokenExpiresInSeconds <= 0L) {
                return ResolvedOAuthExpiry(
                    expiresAtEpochMs = null,
                    expiryState = OAuthExpiryState.UNKNOWN,
                    isAcceptable = false,
                    rejectionReason = "Pollinations returned non-positive OAuth token expiry ($tokenExpiresInSeconds s). Credential rejected.",
                )
            }

            if (accountKeyValid == false) {
                return ResolvedOAuthExpiry(
                    expiresAtEpochMs = null,
                    expiryState = OAuthExpiryState.UNKNOWN,
                    isAcceptable = false,
                    rejectionReason = "Pollinations account key endpoint reported this OAuth credential invalid.",
                )
            }

            if (accountKeyExpiryInvalid) {
                return ResolvedOAuthExpiry(
                    expiresAtEpochMs = null,
                    expiryState = OAuthExpiryState.UNKNOWN,
                    isAcceptable = false,
                    rejectionReason = "Pollinations account key returned an invalid expiry value. Credential rejected.",
                )
            }

            var resolvedFromAccountKeyMs: Long? = null

            if (accountKeyExpiresInSeconds != null) {
                if (accountKeyExpiresInSeconds <= 0L) {
                    return ResolvedOAuthExpiry(
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                        isAcceptable = false,
                        rejectionReason = "Pollinations account key reported non-positive expiry ($accountKeyExpiresInSeconds s). Credential rejected.",
                    )
                }
                resolvedFromAccountKeyMs = addSecondsSafely(nowEpochMs, accountKeyExpiresInSeconds)
                    ?: return ResolvedOAuthExpiry(
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                        isAcceptable = false,
                        rejectionReason = "Pollinations account key reported an out-of-range expiry. Credential rejected.",
                    )
            }

            if (accountKeyExpiresAtIso != null) {
                val trimmedIso = accountKeyExpiresAtIso.trim()
                if (trimmedIso.isEmpty()) {
                    return ResolvedOAuthExpiry(
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                        isAcceptable = false,
                        rejectionReason = "Pollinations account key returned an empty expiresAt timestamp. Credential rejected.",
                    )
                }
                val parsedMs = parseIsoInstantEpochMs(trimmedIso)
                    ?: return ResolvedOAuthExpiry(
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                        isAcceptable = false,
                        rejectionReason = "Pollinations account key returned an invalid expiresAt timestamp. Credential rejected.",
                    )
                if (parsedMs <= nowEpochMs) {
                    return ResolvedOAuthExpiry(
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                        isAcceptable = false,
                        rejectionReason = "Pollinations account key is already expired.",
                    )
                }
                resolvedFromAccountKeyMs = resolvedFromAccountKeyMs?.let { minOf(it, parsedMs) } ?: parsedMs
            }

            if (tokenExpiresInSeconds != null) {
                val computedMs = addSecondsSafely(nowEpochMs, tokenExpiresInSeconds)
                    ?: return ResolvedOAuthExpiry(
                        expiresAtEpochMs = null,
                        expiryState = OAuthExpiryState.UNKNOWN,
                        isAcceptable = false,
                        rejectionReason = "Pollinations returned an out-of-range OAuth token expiry. Credential rejected.",
                    )
                return ResolvedOAuthExpiry(
                    expiresAtEpochMs = computedMs,
                    expiryState = OAuthExpiryState.KNOWN,
                    isAcceptable = true,
                )
            }

            if (resolvedFromAccountKeyMs != null) {
                return ResolvedOAuthExpiry(
                    expiresAtEpochMs = resolvedFromAccountKeyMs,
                    expiryState = OAuthExpiryState.KNOWN,
                    isAcceptable = true,
                )
            }

            return ResolvedOAuthExpiry(
                expiresAtEpochMs = null,
                expiryState = OAuthExpiryState.UNKNOWN,
                isAcceptable = false,
                rejectionReason = "Pollinations OAuth credential lacked an authoritative expiry from token expires_in or /api/account/key. Credential rejected.",
            )
        }
    }
}
