package labs.sypher.app.data.cloud

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.data.network.ProviderErrorSanitizer
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.network.ProviderWireJson
import labs.sypher.app.data.network.SseFrameEvent
import labs.sypher.app.data.network.SseStreamParser
import labs.sypher.app.data.network.SsrfBlockedException
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.CloudQuotaStatus
import labs.sypher.app.domain.model.CloudSourceStatus
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal sealed interface CloudApiOutcome<out T> {
    data class Success<T>(val data: T) : CloudApiOutcome<T>
    data class Error(
        val httpStatus: Int,
        val code: String,
        val message: String,
        val isOffline: Boolean = false,
        val isAuthFailure: Boolean = false,
        val retryAfterSeconds: Int? = null,
    ) : CloudApiOutcome<Nothing>
}

internal sealed interface CloudStreamEvent {
    data class GatewayEvent(val event: GatewayStreamEvent) : CloudStreamEvent
    data class QuotaUpdated(val quota: CloudQuotaStatus) : CloudStreamEvent
    data object Unauthorized : CloudStreamEvent
}

internal class SypherCloudApiClient(
    private val clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    private val responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    data class ValidatedEndpoint(
        val baseUrl: String,
        val host: String,
        val classification: EndpointClassification,
    )

    fun validateEndpoint(rawUrl: String): Result<ValidatedEndpoint> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Sypher Cloud endpoint URL is empty."))
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        val kind = if (scheme == "http") ProviderKind.SELF_HOSTED else ProviderKind.CLOUD_API
        val validation = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Sypher Cloud",
                kind = kind,
                baseUrl = trimmed,
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )
        return when (validation) {
            is EndpointValidationResult.Invalid ->
                Result.failure(IllegalArgumentException(validation.errors.joinToString(" ")))
            is EndpointValidationResult.Valid -> {
                val parsed = runCatching { URI(validation.normalizedBaseUrl) }.getOrNull()
                val host = parsed?.host?.removeSurrounding("[", "]")
                    ?: return Result.failure(IllegalArgumentException("Invalid Sypher Cloud host."))
                Result.success(
                    ValidatedEndpoint(
                        baseUrl = validation.normalizedBaseUrl,
                        host = host,
                        classification = validation.classification,
                    ),
                )
            }
        }
    }

    suspend fun createGuestSession(baseUrl: String, clientInstallId: String): CloudApiOutcome<AuthResponseDto> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/auth/guest",
            accessToken = null,
            bodyJson = ProviderWireJson.encodeToString(
                GuestAuthRequestDto.serializer(),
                GuestAuthRequestDto(clientInstallId = clientInstallId),
            ),
        ) { ProviderWireJson.decodeFromString(AuthResponseDto.serializer(), it) }

    suspend fun register(baseUrl: String, username: String, password: String): CloudApiOutcome<AuthResponseDto> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/auth/register",
            accessToken = null,
            bodyJson = ProviderWireJson.encodeToString(
                UserAuthRequestDto.serializer(),
                UserAuthRequestDto(username = username, password = password),
            ),
        ) { ProviderWireJson.decodeFromString(AuthResponseDto.serializer(), it) }

    suspend fun login(baseUrl: String, username: String, password: String): CloudApiOutcome<AuthResponseDto> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/auth/login",
            accessToken = null,
            bodyJson = ProviderWireJson.encodeToString(
                UserAuthRequestDto.serializer(),
                UserAuthRequestDto(username = username, password = password),
            ),
        ) { ProviderWireJson.decodeFromString(AuthResponseDto.serializer(), it) }

    suspend fun refresh(baseUrl: String, refreshToken: String): CloudApiOutcome<AuthResponseDto> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/auth/refresh",
            accessToken = null,
            bodyJson = ProviderWireJson.encodeToString(
                RefreshAuthRequestDto.serializer(),
                RefreshAuthRequestDto(refreshToken = refreshToken),
            ),
        ) { ProviderWireJson.decodeFromString(AuthResponseDto.serializer(), it) }

    suspend fun logout(baseUrl: String, accessToken: String): CloudApiOutcome<Unit> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/auth/logout",
            accessToken = accessToken,
            bodyJson = "{}",
        ) { Unit }

    suspend fun getSessionInfo(baseUrl: String, accessToken: String): CloudApiOutcome<SessionInfoDto> =
        getJson(
            baseUrl = baseUrl,
            path = "/v1/auth/session",
            accessToken = accessToken,
        ) { ProviderWireJson.decodeFromString(SessionInfoDto.serializer(), it) }

    suspend fun fetchModels(
        baseUrl: String,
        accessToken: String,
        forceRefresh: Boolean = false,
    ): CloudApiOutcome<CloudModelsResponseDto> =
        getJson(
            baseUrl = baseUrl,
            path = "/v1/models",
            accessToken = accessToken,
            queryParams = if (forceRefresh) mapOf("refresh" to "true") else emptyMap(),
        ) { ProviderWireJson.decodeFromString(CloudModelsResponseDto.serializer(), it) }

    suspend fun listConversations(
        baseUrl: String,
        accessToken: String,
        limit: Int = 20,
        cursor: String? = null,
    ): CloudApiOutcome<CloudConversationsListDto> =
        getJson(
            baseUrl = baseUrl,
            path = "/v1/conversations",
            accessToken = accessToken,
            queryParams = buildMap {
                put("limit", limit.toString())
                if (!cursor.isNullOrBlank()) put("cursor", cursor)
            },
        ) { ProviderWireJson.decodeFromString(CloudConversationsListDto.serializer(), it) }

    suspend fun createConversation(
        baseUrl: String,
        accessToken: String,
        id: String?,
        title: String?,
        activeModelId: String?,
    ): CloudApiOutcome<CloudConversationDto> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/conversations",
            accessToken = accessToken,
            bodyJson = ProviderWireJson.encodeToString(
                CloudCreateConversationDto.serializer(),
                CloudCreateConversationDto(id = id, title = title, activeModelId = activeModelId),
            ),
        ) {
            ProviderWireJson.decodeFromString(CloudConversationWrapperDto.serializer(), it).conversation
        }

    suspend fun getConversationMessages(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        limit: Int = 50,
        cursor: String? = null,
    ): CloudApiOutcome<CloudMessagesListDto> =
        getJson(
            baseUrl = baseUrl,
            path = "/v1/conversations/${encodeSegment(conversationId)}/messages",
            accessToken = accessToken,
            queryParams = buildMap {
                put("limit", limit.toString())
                if (!cursor.isNullOrBlank()) put("cursor", cursor)
            },
        ) { ProviderWireJson.decodeFromString(CloudMessagesListDto.serializer(), it) }

    suspend fun upsertConversationMessages(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        activeModelId: String?,
        messages: List<ChatMessage>,
    ): CloudApiOutcome<List<ChatMessage>> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/conversations/${encodeSegment(conversationId)}/messages",
            accessToken = accessToken,
            bodyJson = ProviderWireJson.encodeToString(
                CloudUpsertMessagesRequestDto.serializer(),
                CloudUpsertMessagesRequestDto(
                    activeModelId = activeModelId,
                    messages = messages.map { it.toWireDto() },
                ),
            ),
        ) { raw ->
            ProviderWireJson.decodeFromString(CloudUpsertMessagesResponseDto.serializer(), raw)
                .messages
                .map { it.toDomain(conversationId) }
        }

    suspend fun renameConversation(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        title: String,
    ): CloudApiOutcome<CloudConversationDto> =
        sendJson(
            baseUrl = baseUrl,
            method = "PATCH",
            path = "/v1/conversations/${encodeSegment(conversationId)}",
            accessToken = accessToken,
            bodyJson = ProviderWireJson.encodeToString(
                CloudRenameConversationDto.serializer(),
                CloudRenameConversationDto(title = title),
            ),
        ) {
            ProviderWireJson.decodeFromString(CloudConversationWrapperDto.serializer(), it).conversation
        }

    suspend fun deleteConversation(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
    ): CloudApiOutcome<Unit> =
        sendJson(
            baseUrl = baseUrl,
            method = "DELETE",
            path = "/v1/conversations/${encodeSegment(conversationId)}",
            accessToken = accessToken,
            bodyJson = null,
        ) { Unit }

    suspend fun importConversation(
        baseUrl: String,
        accessToken: String,
        importBatchId: String,
        title: String,
        activeModelId: String?,
        messages: List<ChatMessage>,
    ): CloudApiOutcome<CloudImportConversationResponseDto> =
        postJson(
            baseUrl = baseUrl,
            path = "/v1/conversations/import",
            accessToken = accessToken,
            bodyJson = ProviderWireJson.encodeToString(
                CloudImportConversationRequestDto.serializer(),
                CloudImportConversationRequestDto(
                    importBatchId = importBatchId,
                    title = title,
                    activeModelId = activeModelId,
                    messages = messages.map { it.toWireDto() },
                ),
            ),
        ) { ProviderWireJson.decodeFromString(CloudImportConversationResponseDto.serializer(), it) }

    fun streamChat(
        baseUrl: String,
        accessToken: String,
        modelId: String,
        messages: List<GatewayChatMessage>,
        systemDirective: String?,
        conversationId: String?,
        userMessageId: String?,
        assistantMessageId: String?,
        sourceId: String? = null,
        allowFallback: Boolean = true,
    ): Flow<CloudStreamEvent> = flow {
        val validated = validateEndpoint(baseUrl).getOrElse { err ->
            emit(
                CloudStreamEvent.GatewayEvent(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.SecurityBlocked(err.message ?: "Invalid Sypher Cloud endpoint."),
                    ),
                ),
            )
            return@flow
        }

        val httpUrl = "${validated.baseUrl}/v1/chat/stream".toHttpUrlOrNull()
        if (httpUrl == null) {
            emit(
                CloudStreamEvent.GatewayEvent(
                    GatewayStreamEvent.Failed(GatewayFailure.SecurityBlocked("Malformed Sypher Cloud URL.")),
                ),
            )
            return@flow
        }

        val payloadJson = CloudStreamRequestJson.encodeToString(
            CloudChatStreamRequestDto.serializer(),
            CloudChatStreamRequestDto(
                modelId = modelId,
                messages = messages.map { CloudChatMessagePayloadDto(role = it.role.wireValue, content = it.content) },
                systemDirective = systemDirective,
                conversationId = conversationId,
                userMessageId = userMessageId,
                assistantMessageId = assistantMessageId,
                sourceId = sourceId,
                allowFallback = allowFallback,
            ),
        )

        val request = Request.Builder()
            .url(httpUrl)
            .header("Accept", "text/event-stream")
            .header("Authorization", "Bearer $accessToken")
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val client = clientFactory.clientForEndpoint(
            configuredHost = validated.host,
            allowPrivateOrLocal = validated.classification.isPrivateOrLocal,
            loopbackOnly = validated.classification.isLoopback,
            allowCleartext = validated.classification.isCleartextHttp,
            callTimeoutSeconds = null,
        )
        val call = client.newCall(request)
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }

        var response: Response? = null
        try {
            response = executeCall(call)
            if (response.isRedirect || response.code in 300..399) {
                emit(
                    CloudStreamEvent.GatewayEvent(
                        GatewayStreamEvent.Failed(
                            GatewayFailure.SecurityBlocked("Blocked HTTP ${response.code} redirect from Sypher Cloud."),
                        ),
                    ),
                )
                return@flow
            }
            if (response.code == 401) {
                emit(CloudStreamEvent.Unauthorized)
                return@flow
            }
            if (!response.isSuccessful) {
                val errBody = readBoundedText(response.body?.source(), responseLimits.maxErrorBodyBytes)
                val parsedErr = parseErrorEnvelope(response.code, errBody, response.header("Retry-After"))
                val failure = when {
                    response.code == 429 -> GatewayFailure.RateLimited(
                        retryAfterSeconds = parsedErr.retryAfterSeconds,
                        userMessage = parsedErr.message,
                    )
                    response.code >= 500 -> GatewayFailure.Http(response.code, parsedErr.code, parsedErr.message)
                    else -> GatewayFailure.Http(response.code, parsedErr.code, parsedErr.message)
                }
                emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Failed(failure)))
                return@flow
            }

            val body = response.body
            if (body == null) {
                emit(
                    CloudStreamEvent.GatewayEvent(
                        GatewayStreamEvent.Failed(GatewayFailure.MalformedResponse("Empty stream from Sypher Cloud.")),
                    ),
                )
                return@flow
            }

            emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Started(modelId)))
            var sawDone = false
            var latestUsage: GatewayUsage? = null
            var terminated = false
            var lastStartedModelId = modelId
            var resolvedModelId = modelId
            var resolvedUpstreamModelId: String? = null
            var resolvedSourceId: String? = sourceId
            var resolvedBillingTier: BillingTier = BillingTier.UNKNOWN
            var resolvedFallbackUsed = false

            SseStreamParser.readFrames(body.source(), responseLimits) { frameEvent ->
                if (terminated) return@readFrames false
                when (frameEvent) {
                    is SseFrameEvent.Failure -> {
                        terminated = true
                        emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Failed(frameEvent.failure)))
                        false
                    }
                    SseFrameEvent.Eof -> {
                        if (!sawDone && !terminated) {
                            emit(
                                CloudStreamEvent.GatewayEvent(
                                    GatewayStreamEvent.Failed(
                                        GatewayFailure.Network("Sypher Cloud stream ended unexpectedly before completion."),
                                    ),
                                ),
                            )
                        }
                        false
                    }
                    is SseFrameEvent.Frame -> {
                        val eventType = frameEvent.frame.eventType ?: "message"
                        val payload = frameEvent.frame.data
                        when (eventType) {
                            "start" -> {
                                val dto = runCatching {
                                    ProviderWireJson.decodeFromString(CloudSseStartDto.serializer(), payload)
                                }.getOrNull()
                                if (dto != null) {
                                    dto.sourceId?.takeIf { it.isNotBlank() }?.let { resolvedSourceId = it }
                                    dto.upstreamModelId?.takeIf { it.isNotBlank() }?.let { resolvedUpstreamModelId = it }
                                    dto.billingTier?.let { resolvedBillingTier = parseBillingTier(it) }
                                    if (dto.fallbackUsed) resolvedFallbackUsed = true
                                    val startedId = dto.modelId?.takeIf { it.isNotBlank() }
                                    if (startedId != null && startedId != lastStartedModelId) {
                                        resolvedModelId = startedId
                                        lastStartedModelId = startedId
                                        emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Started(startedId)))
                                    }
                                }
                                true
                            }
                            "delta" -> {
                                val dto = runCatching {
                                    ProviderWireJson.decodeFromString(CloudSseDeltaDto.serializer(), payload)
                                }.getOrNull()
                                val text = dto?.text
                                if (!text.isNullOrEmpty()) {
                                    emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Delta(text)))
                                }
                                true
                            }
                            "usage" -> {
                                val dto = runCatching {
                                    ProviderWireJson.decodeFromString(CloudSseUsageDto.serializer(), payload)
                                }.getOrNull()
                                if (dto != null) {
                                    val usage = GatewayUsage(dto.inputTokens, dto.outputTokens, dto.totalTokens)
                                    latestUsage = usage
                                    emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Usage(usage)))
                                }
                                true
                            }
                            "done" -> {
                                sawDone = true
                                terminated = true
                                val dto = runCatching {
                                    ProviderWireJson.decodeFromString(CloudSseDoneDto.serializer(), payload)
                                }.getOrNull()
                                val finalUsage = dto?.usage?.let {
                                    GatewayUsage(it.inputTokens, it.outputTokens, it.totalTokens)
                                } ?: latestUsage
                                if (dto != null) {
                                    dto.sourceId?.takeIf { it.isNotBlank() }?.let { resolvedSourceId = it }
                                    dto.upstreamModelId?.takeIf { it.isNotBlank() }?.let { resolvedUpstreamModelId = it }
                                    dto.billingTier?.let { resolvedBillingTier = parseBillingTier(it) }
                                    if (dto.fallbackUsed) resolvedFallbackUsed = true
                                    dto.modelId?.takeIf { it.isNotBlank() }?.let { resolvedModelId = it }
                                    dto.quota?.toDomain()?.let { emit(CloudStreamEvent.QuotaUpdated(it)) }
                                }
                                if (resolvedModelId != lastStartedModelId) {
                                    lastStartedModelId = resolvedModelId
                                    emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Started(resolvedModelId)))
                                }
                                emit(
                                    CloudStreamEvent.GatewayEvent(
                                        GatewayStreamEvent.Completed(
                                            finishReason = dto?.finishReason,
                                            usage = finalUsage,
                                            sourceId = resolvedSourceId,
                                            billingTier = resolvedBillingTier,
                                            upstreamModelId = resolvedUpstreamModelId,
                                            fallbackUsed = resolvedFallbackUsed,
                                        ),
                                    ),
                                )
                                false
                            }
                            "error" -> {
                                terminated = true
                                val dto = runCatching {
                                    ProviderWireJson.decodeFromString(CloudSseErrorDto.serializer(), payload)
                                }.getOrNull()
                                val safeMsg = ProviderErrorSanitizer.sanitize(
                                    dto?.message ?: "Sypher Cloud returned an upstream streaming error.",
                                )
                                val failure = when (dto?.code) {
                                    "RATE_LIMITED",
                                    "UPSTREAM_RATE_LIMITED",
                                    "ALL_FREE_SOURCES_COOLDOWN",
                                    "DAILY_REQUEST_QUOTA_EXCEEDED",
                                    "DAILY_TOKEN_QUOTA_EXCEEDED",
                                    "GUEST_NETWORK_QUOTA_EXCEEDED",
                                    "GUEST_NETWORK_TOKEN_QUOTA_EXCEEDED",
                                    "GUEST_ISSUANCE_LIMIT_EXCEEDED",
                                    -> GatewayFailure.RateLimited(
                                        retryAfterSeconds = dto.retryAfterSeconds,
                                        userMessage = safeMsg,
                                    )
                                    "BILLING_GUARD_BLOCKED" -> GatewayFailure.Http(403, dto.code, safeMsg)
                                    "UPSTREAM_BILLING_REQUIRED" -> GatewayFailure.Http(503, dto.code, safeMsg)
                                    "UPSTREAM_TIMEOUT" -> GatewayFailure.Timeout(safeMsg)
                                    "UPSTREAM_CONTENT_BLOCKED" -> GatewayFailure.Http(422, dto.code, safeMsg)
                                    else -> GatewayFailure.Http(502, dto?.code, safeMsg)
                                }
                                emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Failed(failure)))
                                false
                            }
                            else -> true
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) throw CancellationException("Sypher Cloud stream cancelled", err)
            emit(CloudStreamEvent.GatewayEvent(GatewayStreamEvent.Failed(mapNetworkFailure(err))))
        } finally {
            handle.dispose()
            runCatching { response?.close() }
        }
    }.flowOn(ioDispatcher)

    private suspend fun <T> getJson(
        baseUrl: String,
        path: String,
        accessToken: String?,
        queryParams: Map<String, String> = emptyMap(),
        decode: (String) -> T,
    ): CloudApiOutcome<T> = sendJson(
        baseUrl = baseUrl,
        method = "GET",
        path = path,
        accessToken = accessToken,
        bodyJson = null,
        queryParams = queryParams,
        decode = decode,
    )

    private suspend fun <T> postJson(
        baseUrl: String,
        path: String,
        accessToken: String?,
        bodyJson: String,
        decode: (String) -> T,
    ): CloudApiOutcome<T> = sendJson(
        baseUrl = baseUrl,
        method = "POST",
        path = path,
        accessToken = accessToken,
        bodyJson = bodyJson,
        decode = decode,
    )

    private suspend fun <T> sendJson(
        baseUrl: String,
        method: String,
        path: String,
        accessToken: String?,
        bodyJson: String?,
        queryParams: Map<String, String> = emptyMap(),
        decode: (String) -> T,
    ): CloudApiOutcome<T> = withContext(ioDispatcher) {
        val validated = validateEndpoint(baseUrl).getOrElse { err ->
            return@withContext CloudApiOutcome.Error(
                httpStatus = 0,
                code = "INVALID_ENDPOINT",
                message = err.message ?: "Sypher Cloud endpoint is invalid.",
            )
        }

        val parsedBase = "${validated.baseUrl}$path".toHttpUrlOrNull()
            ?: return@withContext CloudApiOutcome.Error(0, "INVALID_URL", "Malformed Sypher Cloud URL.")
        val urlBuilder = parsedBase.newBuilder()
        queryParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }

        val reqBuilder = Request.Builder()
            .url(urlBuilder.build())
            .header("Accept", "application/json")
        if (!accessToken.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer $accessToken")
        }

        when (method) {
            "GET" -> reqBuilder.get()
            "DELETE" -> reqBuilder.delete(bodyJson?.toRequestBody(JSON_MEDIA_TYPE))
            "POST" -> reqBuilder.post((bodyJson ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
            "PATCH" -> reqBuilder.patch((bodyJson ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
            else -> reqBuilder.method(method, bodyJson?.toRequestBody(JSON_MEDIA_TYPE))
        }

        val client = clientFactory.clientForEndpoint(
            configuredHost = validated.host,
            allowPrivateOrLocal = validated.classification.isPrivateOrLocal,
            loopbackOnly = validated.classification.isLoopback,
            allowCleartext = validated.classification.isCleartextHttp,
            callTimeoutSeconds = 65L,
        )
        val call = client.newCall(reqBuilder.build())
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        var response: Response? = null
        try {
            response = executeCall(call)
            if (response.isRedirect || response.code in 300..399) {
                return@withContext CloudApiOutcome.Error(
                    httpStatus = response.code,
                    code = "REDIRECT_BLOCKED",
                    message = "Blocked unexpected HTTP redirect from Sypher Cloud.",
                )
            }
            val rawText = readBoundedText(response.body?.source(), responseLimits.maxModelCatalogBytes)
                ?: ""
            if (!response.isSuccessful) {
                return@withContext parseErrorEnvelope(response.code, rawText, response.header("Retry-After"))
            }
            val decoded = runCatching { decode(rawText) }.getOrElse {
                return@withContext CloudApiOutcome.Error(
                    httpStatus = response.code,
                    code = "MALFORMED_RESPONSE",
                    message = "Sypher Cloud returned an unreadable response.",
                )
            }
            CloudApiOutcome.Success(decoded)
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) throw CancellationException("Sypher Cloud request cancelled", err)
            val offline = err is UnknownHostException || err is IOException
            CloudApiOutcome.Error(
                httpStatus = 0,
                code = if (err is SocketTimeoutException) "TIMEOUT" else "NETWORK_ERROR",
                message = mapNetworkFailure(err).userMessage,
                isOffline = offline,
            )
        } finally {
            handle.dispose()
            runCatching { response?.close() }
        }
    }

    private fun parseErrorEnvelope(status: Int, rawText: String?, retryAfterHeader: String?): CloudApiOutcome.Error {
        val dto = rawText?.let {
            runCatching { ProviderWireJson.decodeFromString(CloudErrorEnvelopeDto.serializer(), it) }.getOrNull()
        }
        val code = dto?.error?.code ?: "HTTP_$status"
        val message = ProviderErrorSanitizer.sanitize(
            dto?.error?.message ?: when (status) {
                401 -> "Session expired or invalid."
                403 -> "Access denied for current mode."
                429 -> "Rate or quota limit reached."
                503 -> "Sypher Cloud service temporarily unavailable."
                else -> "Sypher Cloud request failed (HTTP $status)."
            },
        )
        val retryAfter = dto?.error?.retryAfterSeconds ?: retryAfterHeader?.toIntOrNull()
        return CloudApiOutcome.Error(
            httpStatus = status,
            code = code,
            message = message,
            isAuthFailure = status == 401,
            retryAfterSeconds = retryAfter,
        )
    }

    private fun mapNetworkFailure(err: Throwable): GatewayFailure = when (err) {
        is SsrfBlockedException -> GatewayFailure.SecurityBlocked(err.message ?: "Blocked by network policy.")
        is SocketTimeoutException -> GatewayFailure.Timeout("Sypher Cloud timed out waiting for a response.")
        is SSLException -> GatewayFailure.SecurityBlocked("TLS verification failed while connecting to Sypher Cloud.")
        is UnknownHostException -> GatewayFailure.Network("Unable to reach Sypher Cloud. Check your connection.")
        else -> GatewayFailure.Network("Network communication with Sypher Cloud failed.")
    }

    private fun readBoundedText(source: okio.BufferedSource?, maxBytes: Long): String? {
        if (source == null) return null
        val buf = Buffer()
        return try {
            var total = 0L
            while (true) {
                val read = source.read(buf, minOf(8192L, (maxBytes + 1L) - total))
                if (read == -1L) break
                total += read
                if (total > maxBytes) break
            }
            buf.readUtf8()
        } finally {
            buf.clear()
        }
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

    private fun encodeSegment(segment: String): String =
        java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val CloudStreamRequestJson = Json(ProviderWireJson) {
            encodeDefaults = true
        }
    }
}

internal fun CloudQuotaDto.toDomain(): CloudQuotaStatus = CloudQuotaStatus(
    dayUtc = dayUtc,
    requestsUsedToday = requestsUsedToday,
    requestsLimitToday = requestsLimitToday,
    tokensUsedToday = tokensUsedToday,
    tokensLimitToday = tokensLimitToday,
    rpmLimit = rpmLimit,
)

internal fun CloudSourceStatusDto.toDomain(): CloudSourceStatus = CloudSourceStatus(
    sourceId = sourceId,
    enabled = enabled,
    availabilityState = parseAvailabilityState(availabilityState),
    cooldownUntilEpochMs = cooldownUntilEpochMs,
    cooldownReason = cooldownReason,
    dailyRemainingHint = dailyRemainingHint,
    billingTier = parseBillingTier(billingTier),
    billingConfidence = parseBillingConfidence(billingConfidence),
)

internal fun CloudModelDto.toDomain(): ModelDescriptor = ModelDescriptor(
    id = id,
    displayName = displayName?.takeIf { it.isNotBlank() } ?: id,
    sourceConnectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
    sourceConnectionName = "Sypher Cloud",
    ownedBy = ownedBy ?: provider,
    category = DiscoveryCategory.SYPHER_CLOUD,
    contextWindowTokens = contextWindowTokens,
    supportsStreaming = supportsStreaming,
    isManagedCloud = true,
    cloudProviderName = provider,
    sourceId = sourceId ?: provider,
    upstreamModelId = upstreamModelId ?: id,
    billingTier = parseBillingTier(billingTier),
    billingConfidence = parseBillingConfidence(billingConfidence),
    billingAssertionNote = billingAssertionNote,
    availabilityState = parseAvailabilityState(availabilityState),
    cooldownUntilEpochMs = cooldownUntilEpochMs,
    dailyRemainingHint = dailyRemainingHint,
)

internal fun CloudConversationDto.toDomain(): CloudConversationSummary = CloudConversationSummary(
    id = id,
    title = title,
    activeModelId = activeModelId,
    messageCount = messageCount,
    lastMessagePreview = lastMessagePreview,
    createdAtEpochMs = createdAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
)

internal fun ChatMessage.toWireDto(): CloudMessageDto = CloudMessageDto(
    id = id,
    role = when (role) {
        ChatRole.USER -> "user"
        ChatRole.ASSISTANT -> "assistant"
        ChatRole.SYSTEM_NOTICE -> "system"
        ChatRole.ERROR -> "error"
    },
    content = content,
    status = status.name,
    statusLabel = statusLabel,
    modelId = modelId,
    providerId = connectionId,
    sourceId = sourceId,
    billingTier = billingTier.name,
    upstreamModelId = upstreamModelId,
    fallbackUsed = fallbackUsed,
    errorDetail = errorDetail,
    retryable = retryable,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    totalTokens = totalTokens,
    timestampEpochMs = timestampEpochMs,
)

internal fun CloudMessageDto.toDomain(conversationId: String): ChatMessage = ChatMessage(
    id = id,
    role = when (role.lowercase()) {
        "user" -> ChatRole.USER
        "assistant" -> ChatRole.ASSISTANT
        "error" -> ChatRole.ERROR
        else -> ChatRole.SYSTEM_NOTICE
    },
    content = content,
    status = ChatMessageStatus.entries.firstOrNull { it.name == status.uppercase() }
        ?: ChatMessageStatus.COMPLETED,
    statusLabel = statusLabel.ifBlank { if (role == "user") "You" else "${modelId ?: "Sypher Cloud"} · Completed" },
    timestampEpochMs = timestampEpochMs,
    modelId = modelId,
    connectionId = providerId ?: conversationId,
    errorDetail = errorDetail,
    retryable = retryable,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    totalTokens = totalTokens,
    sourceId = sourceId,
    billingTier = parseBillingTier(billingTier),
    upstreamModelId = upstreamModelId,
    fallbackUsed = fallbackUsed,
)

internal fun parseBillingMode(raw: String?): BillingMode = when (raw?.trim()?.uppercase()) {
    "FREE_ONLY" -> BillingMode.FREE_ONLY
    "ALLOW_PAID" -> BillingMode.ALLOW_PAID
    else -> BillingMode.UNKNOWN
}

internal fun parseBillingTier(raw: String?): BillingTier = when (raw?.trim()?.lowercase()) {
    "free" -> BillingTier.FREE
    "paid" -> BillingTier.PAID
    "mixed" -> BillingTier.MIXED
    "blocked" -> BillingTier.BLOCKED
    else -> BillingTier.UNKNOWN
}

internal fun parseBillingConfidence(raw: String?): BillingConfidence = when (raw?.trim()?.lowercase()) {
    "verified_zero_price" -> BillingConfidence.VERIFIED_ZERO_PRICE
    "operator_asserted_free" -> BillingConfidence.OPERATOR_ASSERTED_FREE
    "user_authorized_byop" -> BillingConfidence.USER_AUTHORIZED_BYOP
    "paid_allowed" -> BillingConfidence.PAID_ALLOWED
    else -> BillingConfidence.UNKNOWN
}

internal fun parseAvailabilityState(raw: String?): AvailabilityState = when (raw?.trim()?.lowercase()) {
    "available" -> AvailabilityState.AVAILABLE
    "cooldown" -> AvailabilityState.COOLDOWN
    "daily_exhausted" -> AvailabilityState.DAILY_EXHAUSTED
    "billing_blocked" -> AvailabilityState.BILLING_BLOCKED
    "expired_auth" -> AvailabilityState.EXPIRED_AUTH
    "unconfigured" -> AvailabilityState.UNCONFIGURED
    else -> AvailabilityState.UNKNOWN
}
