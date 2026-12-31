package labs.sypher.app.data.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import labs.sypher.app.data.network.OpenAiChatCompletionRequestDto
import labs.sypher.app.data.network.OpenAiChatCompletionResponse
import labs.sypher.app.data.network.OpenAiChatMessageDto
import labs.sypher.app.data.network.OpenAiErrorParser
import labs.sypher.app.data.network.OpenAiJson
import labs.sypher.app.data.network.OpenAiModelsResponse
import labs.sypher.app.data.network.ProviderHttpClientFactory
import labs.sypher.app.data.network.SseStreamParser
import labs.sypher.app.data.network.SsrfBlockedException
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.internal.closeQuietly
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownServiceException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class OpenAiCompatibleGateway(
    override val descriptor: ProviderDescriptor,
    private val credentialVault: CredentialVault,
    private val clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderGateway {

    override suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult {
        val startedMs = clock()
        return when (val outcome = fetchModelsInternal(profile)) {
            is ModelsOutcome.ValidationError -> GatewayProbeResult.ValidationFailed(outcome.errors)
            is ModelsOutcome.Failed -> GatewayProbeResult.Failed(
                failure = outcome.failure,
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
            is ModelsOutcome.Success -> {
                val latency = (clock() - startedMs).coerceAtLeast(0L)
                val count = outcome.models.size
                val summary = if (count == 0) {
                    "Verified (${latency} ms) · 0 models listed"
                } else {
                    "Verified (${latency} ms) · $count model${if (count == 1) "" else "s"} discovered"
                }
                val detail = buildString {
                    append("Authenticated GET /models succeeded in ")
                    append(latency)
                    append(" ms.")
                    if (outcome.warnings.isNotEmpty()) {
                        append(' ')
                        append(outcome.warnings.joinToString(" "))
                    }
                }
                GatewayProbeResult.Verified(
                    summary = summary,
                    detail = detail,
                    latencyMs = latency,
                    models = outcome.models,
                )
            }
        }
    }

    override suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState {
        return when (val outcome = fetchModelsInternal(profile)) {
            is ModelsOutcome.ValidationError -> ModelCatalogState.Error(
                outcome.errors.joinToString(" "),
            )
            is ModelsOutcome.Failed -> ModelCatalogState.Error(outcome.failure.userMessage)
            is ModelsOutcome.Success -> {
                if (outcome.models.isEmpty()) {
                    ModelCatalogState.Empty(
                        "Endpoint \"${profile.displayName}\" is verified but returned 0 models from /models.",
                    )
                } else {
                    ModelCatalogState.Ready(outcome.models)
                }
            }
        }
    }

    override fun streamCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): Flow<GatewayStreamEvent> = flow {
        val prepared = when (val prep = prepareEndpoint(profile)) {
            is EndpointPrep.Invalid -> {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.SecurityBlocked(prep.errors.joinToString(" ")),
                    ),
                )
                return@flow
            }
            is EndpointPrep.Blocked -> {
                emit(GatewayStreamEvent.Failed(prep.failure))
                return@flow
            }
            is EndpointPrep.Ready -> prep
        }

        val url = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/chat/completions",
        )
        val payloadJson = serializeChatRequest(request.copy(stream = true))
        val httpRequest = when (
            val built = buildRequest(
                profile = profile,
                expectedHost = prepared.host,
                url = url,
                customHeaderName = prepared.normalizedHeaderName,
                methodPostJson = payloadJson,
                acceptHeader = "text/event-stream, application/json",
            )
        ) {
            is RequestBuildOutcome.Failed -> {
                emit(GatewayStreamEvent.Failed(built.failure))
                return@flow
            }
            is RequestBuildOutcome.Built -> built.request
        }

        val client = clientFactory.clientForEndpoint(
            configuredHost = prepared.host,
            allowPrivateOrLocal = prepared.classification.isPrivateOrLocal,
            callTimeoutSeconds = null,
        )
        val call = client.newCall(httpRequest)
        val jobHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) {
                call.cancel()
            }
        }

        var response: Response? = null
        try {
            response = executeCall(call)
            val statusCode = response.code
            if (response.isRedirect) {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.SecurityBlocked(
                            "Blocked HTTP $statusCode redirect to prevent credential transmission to another host.",
                        ),
                    ),
                )
                return@flow
            }
            if (!response.isSuccessful) {
                val errBody = runCatching { response.body?.string() }.getOrNull()
                emit(
                    GatewayStreamEvent.Failed(
                        mapHttpFailure(
                            statusCode = statusCode,
                            rawBody = errBody,
                            retryAfterHeader = response.header("Retry-After"),
                        ),
                    ),
                )
                return@flow
            }

            val body = response.body
            if (body == null) {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.MalformedResponse("Provider returned an empty response body."),
                    ),
                )
                return@flow
            }

            emit(GatewayStreamEvent.Started(modelId = request.modelId))
            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (contentType.contains("application/json") && !contentType.contains("text/event-stream")) {
                val jsonText = body.string()
                when (val parsed = parseNonStreamingCompletion(jsonText)) {
                    is GatewayChatResponse.Completed -> {
                        if (parsed.content.isNotEmpty()) {
                            emit(GatewayStreamEvent.Delta(parsed.content))
                        }
                        emit(GatewayStreamEvent.Completed(finishReason = parsed.finishReason))
                    }
                    is GatewayChatResponse.Failed -> emit(GatewayStreamEvent.Failed(parsed.failure))
                    is GatewayChatResponse.Unavailable -> emit(
                        GatewayStreamEvent.Failed(GatewayFailure.UnsupportedProvider(parsed.reason)),
                    )
                }
            } else {
                SseStreamParser.parse(body.source()) { event ->
                    emit(event)
                }
            }
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) {
                throw CancellationException("Provider stream cancelled", error)
            }
            emit(GatewayStreamEvent.Failed(mapThrowableFailure(error)))
        } finally {
            jobHandle.dispose()
            response?.closeQuietly()
        }
    }.flowOn(ioDispatcher)

    override suspend fun sendCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): GatewayChatResponse = withContext(ioDispatcher) {
        val prepared = when (val prep = prepareEndpoint(profile)) {
            is EndpointPrep.Invalid -> return@withContext GatewayChatResponse.Failed(
                GatewayFailure.SecurityBlocked(prep.errors.joinToString(" ")),
            )
            is EndpointPrep.Blocked -> return@withContext GatewayChatResponse.Failed(prep.failure)
            is EndpointPrep.Ready -> prep
        }

        val url = ProviderHttpClientFactory.buildEndpointUrl(
            normalizedBaseUrl = prepared.normalizedBaseUrl,
            resourcePath = "/chat/completions",
        )
        val payloadJson = serializeChatRequest(request.copy(stream = false))
        val httpRequest = when (
            val built = buildRequest(
                profile = profile,
                expectedHost = prepared.host,
                url = url,
                customHeaderName = prepared.normalizedHeaderName,
                methodPostJson = payloadJson,
                acceptHeader = "application/json",
            )
        ) {
            is RequestBuildOutcome.Failed -> return@withContext GatewayChatResponse.Failed(built.failure)
            is RequestBuildOutcome.Built -> built.request
        }

        val client = clientFactory.clientForEndpoint(
            configuredHost = prepared.host,
            allowPrivateOrLocal = prepared.classification.isPrivateOrLocal,
            callTimeoutSeconds = 60L,
        )
        val call = client.newCall(httpRequest)
        var response: Response? = null
        try {
            response = executeCall(call)
            if (response.isRedirect) {
                return@withContext GatewayChatResponse.Failed(
                    GatewayFailure.SecurityBlocked(
                        "Blocked HTTP ${response.code} redirect to prevent credential transmission to another host.",
                    ),
                )
            }
            if (!response.isSuccessful) {
                val errBody = runCatching { response.body?.string() }.getOrNull()
                return@withContext GatewayChatResponse.Failed(
                    mapHttpFailure(
                        statusCode = response.code,
                        rawBody = errBody,
                        retryAfterHeader = response.header("Retry-After"),
                    ),
                )
            }
            val rawBody = response.body?.string()
                ?: return@withContext GatewayChatResponse.Failed(
                    GatewayFailure.MalformedResponse("Provider returned an empty completion response."),
                )
            parseNonStreamingCompletion(rawBody)
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            GatewayChatResponse.Failed(mapThrowableFailure(error))
        } finally {
            response?.closeQuietly()
        }
    }

    private suspend fun fetchModelsInternal(profile: ProviderConnectionProfile): ModelsOutcome =
        withContext(ioDispatcher) {
            val prepared = when (val prep = prepareEndpoint(profile)) {
                is EndpointPrep.Invalid -> return@withContext ModelsOutcome.ValidationError(prep.errors)
                is EndpointPrep.Blocked -> return@withContext ModelsOutcome.Failed(prep.failure)
                is EndpointPrep.Ready -> prep
            }

            val url = ProviderHttpClientFactory.buildEndpointUrl(
                normalizedBaseUrl = prepared.normalizedBaseUrl,
                resourcePath = "/models",
            )
            val httpRequest = when (
                val built = buildRequest(
                    profile = profile,
                    expectedHost = prepared.host,
                    url = url,
                    customHeaderName = prepared.normalizedHeaderName,
                    methodPostJson = null,
                    acceptHeader = "application/json",
                )
            ) {
                is RequestBuildOutcome.Failed -> return@withContext ModelsOutcome.Failed(built.failure)
                is RequestBuildOutcome.Built -> built.request
            }

            val client = clientFactory.clientForEndpoint(
                configuredHost = prepared.host,
                allowPrivateOrLocal = prepared.classification.isPrivateOrLocal,
                callTimeoutSeconds = 20L,
            )

            // Idempotent GET /models allows at most one bounded retry on transient network/timeout error.
            var lastFailure: GatewayFailure? = null
            for (attempt in 0..1) {
                val call = client.newCall(httpRequest)
                var response: Response? = null
                try {
                    response = executeCall(call)
                    if (response.isRedirect) {
                        return@withContext ModelsOutcome.Failed(
                            GatewayFailure.SecurityBlocked(
                                "Blocked HTTP ${response.code} redirect to prevent credential leakage to another host.",
                            ),
                        )
                    }
                    if (!response.isSuccessful) {
                        val errBody = runCatching { response.body?.string() }.getOrNull()
                        val failure = mapHttpFailure(
                            statusCode = response.code,
                            rawBody = errBody,
                            retryAfterHeader = response.header("Retry-After"),
                        )
                        if (attempt == 0 && failure is GatewayFailure.Http && failure.httpStatus >= 500) {
                            lastFailure = failure
                            delay(250)
                            continue
                        }
                        return@withContext ModelsOutcome.Failed(failure)
                    }
                    val bodyText = response.body?.string()
                    if (bodyText.isNullOrBlank()) {
                        return@withContext ModelsOutcome.Failed(
                            GatewayFailure.MalformedResponse("Provider returned an empty /models response."),
                        )
                    }
                    val parsed = parseModelsPayload(profile, bodyText)
                    return@withContext when (parsed) {
                        is ModelsOutcome.Success -> parsed.copy(warnings = prepared.warnings)
                        else -> parsed
                    }
                } catch (cancelled: CancellationException) {
                    call.cancel()
                    throw cancelled
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    val failure = mapThrowableFailure(error)
                    lastFailure = failure
                    val retryable = attempt == 0 &&
                        (failure is GatewayFailure.Network || failure is GatewayFailure.Timeout)
                    if (!retryable) {
                        return@withContext ModelsOutcome.Failed(failure)
                    }
                    delay(250)
                } finally {
                    response?.closeQuietly()
                }
            }
            ModelsOutcome.Failed(
                lastFailure ?: GatewayFailure.Network("Failed to reach provider /models endpoint."),
            )
        }

    private fun prepareEndpoint(profile: ProviderConnectionProfile): EndpointPrep {
        if (profile.kind == ProviderKind.LOCAL_INFERENCE) {
            return EndpointPrep.Blocked(
                GatewayFailure.UnsupportedProvider(
                    "On-device local:// inference is scheduled for Phase 4 and cannot execute network probes.",
                ),
            )
        }

        val validation = EndpointValidator.validate(
            ProviderConnectionDraft(
                id = profile.id,
                displayName = profile.displayName,
                kind = profile.kind,
                baseUrl = profile.baseUrl,
                authScheme = profile.authScheme,
                customHeaderName = profile.customHeaderName.orEmpty(),
                notes = profile.notes,
            ),
        )
        return when (validation) {
            is EndpointValidationResult.Invalid -> EndpointPrep.Invalid(validation.errors)
            is EndpointValidationResult.Valid -> {
                val parsed = runCatching { URI(validation.normalizedBaseUrl) }.getOrNull()
                val host = parsed?.host
                if (host.isNullOrBlank()) {
                    EndpointPrep.Invalid(listOf("Base URL must specify a valid host."))
                } else if (validation.classification.isCleartextHttp &&
                    !validation.classification.isLoopback &&
                    profile.authScheme != AuthScheme.NONE_LOCAL
                ) {
                    EndpointPrep.Blocked(
                        GatewayFailure.SecurityBlocked(
                            "Blocked sending authentication credentials over non-loopback HTTP.",
                        ),
                    )
                } else {
                    EndpointPrep.Ready(
                        normalizedBaseUrl = validation.normalizedBaseUrl,
                        normalizedHeaderName = validation.normalizedCustomHeaderName,
                        host = host,
                        classification = validation.classification,
                        warnings = validation.warnings,
                    )
                }
            }
        }
    }

    private suspend fun buildRequest(
        profile: ProviderConnectionProfile,
        expectedHost: String,
        url: String,
        customHeaderName: String?,
        methodPostJson: String?,
        acceptHeader: String,
    ): RequestBuildOutcome {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", acceptHeader)

        val builtUrl = builder.build().url
        if (!builtUrl.host.equals(expectedHost, ignoreCase = true)) {
            return RequestBuildOutcome.Failed(
                GatewayFailure.SecurityBlocked(
                    "Target URL host does not match configured endpoint host.",
                ),
            )
        }

        if (methodPostJson != null) {
            builder.post(methodPostJson.toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }

        if (profile.authScheme == AuthScheme.NONE_LOCAL) {
            return RequestBuildOutcome.Built(builder.build())
        }

        return when (
            val useResult = credentialVault.withCredential(profile.id) { secretChars ->
                val token = String(secretChars)
                when (profile.authScheme) {
                    AuthScheme.BEARER_KEYSTORE -> builder.header("Authorization", "Bearer $token")
                    AuthScheme.CUSTOM_HEADER_KEYSTORE -> {
                        val headerName = customHeaderName?.takeIf { it.isNotBlank() }
                            ?: return@withCredential RequestBuildOutcome.Failed(
                                GatewayFailure.CredentialUnavailable(
                                    "Custom API-key header name is missing.",
                                ),
                            )
                        builder.header(headerName, token)
                    }
                    AuthScheme.NONE_LOCAL -> Unit
                }
                RequestBuildOutcome.Built(builder.build())
            }
        ) {
            is CredentialUseResult.Success -> useResult.value
            CredentialUseResult.Missing -> RequestBuildOutcome.Failed(
                GatewayFailure.CredentialUnavailable(
                    "No API key is stored in Android Keystore for \"${profile.displayName}\". Edit the connection to set your key.",
                ),
            )
            is CredentialUseResult.Invalidated -> RequestBuildOutcome.Failed(
                GatewayFailure.CredentialUnavailable(useResult.reason),
            )
            is CredentialUseResult.Unavailable -> RequestBuildOutcome.Failed(
                GatewayFailure.CredentialUnavailable(useResult.reason),
            )
        }
    }

    private fun serializeChatRequest(request: GatewayChatRequest): String {
        val dtoMessages = buildList {
            if (!request.systemDirective.isNullOrBlank()) {
                add(
                    OpenAiChatMessageDto(
                        role = GatewayMessageRole.SYSTEM.wireValue,
                        content = request.systemDirective.trim(),
                    ),
                )
            }
            request.messages.forEach { msg ->
                add(
                    OpenAiChatMessageDto(
                        role = msg.role.wireValue,
                        content = msg.content,
                    ),
                )
            }
        }
        val dto = OpenAiChatCompletionRequestDto(
            model = request.modelId,
            messages = dtoMessages,
            stream = request.stream,
            temperature = request.temperature,
        )
        return OpenAiJson.encodeToString(OpenAiChatCompletionRequestDto.serializer(), dto)
    }

    private fun parseModelsPayload(
        profile: ProviderConnectionProfile,
        bodyText: String,
    ): ModelsOutcome {
        val parsed = runCatching {
            OpenAiJson.decodeFromString(OpenAiModelsResponse.serializer(), bodyText)
        }.getOrElse {
            return ModelsOutcome.Failed(
                GatewayFailure.MalformedResponse(
                    "Provider /models response was not valid OpenAI JSON.",
                ),
            )
        }

        val rawItems = parsed.data
            ?: return ModelsOutcome.Failed(
                GatewayFailure.MalformedResponse(
                    "Provider /models response is missing the required \"data\" array.",
                ),
            )

        val category = when (profile.kind) {
            ProviderKind.SELF_HOSTED -> DiscoveryCategory.SELF_HOSTED
            ProviderKind.LOCAL_INFERENCE -> DiscoveryCategory.ON_DEVICE
            ProviderKind.OPENAI_COMPATIBLE,
            ProviderKind.CUSTOM_BASE_URL,
            ProviderKind.CLOUD_API -> DiscoveryCategory.CLOUD
        }

        val models = rawItems.mapNotNull { item ->
            val id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val contextWindow = item.contextLength ?: item.contextWindow ?: item.maxContextLength
            ModelDescriptor(
                id = id,
                displayName = item.name?.trim()?.takeIf { it.isNotEmpty() } ?: id,
                sourceConnectionId = profile.id,
                sourceConnectionName = profile.displayName,
                ownedBy = item.ownedBy?.trim()?.takeIf { it.isNotEmpty() },
                category = category,
                contextWindowTokens = contextWindow,
                supportsStreaming = true,
                supportsTools = false,
            )
        }.distinctBy { it.id }

        return ModelsOutcome.Success(models = models, warnings = emptyList())
    }

    private fun parseNonStreamingCompletion(rawBody: String): GatewayChatResponse {
        val decoded = runCatching {
            OpenAiJson.decodeFromString(OpenAiChatCompletionResponse.serializer(), rawBody)
        }.getOrElse {
            return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Provider returned malformed completion JSON."),
            )
        }

        decoded.error?.let { err ->
            val msg = err.message?.takeIf { it.isNotBlank() } ?: "Provider returned an error."
            return GatewayChatResponse.Failed(
                GatewayFailure.Http(
                    httpStatus = 500,
                    providerCode = err.code ?: err.type,
                    userMessage = msg,
                ),
            )
        }

        val firstChoice = decoded.choices.firstOrNull()
            ?: return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Provider completion response contained no choices."),
            )

        val content = firstChoice.message?.content
            ?: return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse("Provider completion choice contained no message content."),
            )

        return GatewayChatResponse.Completed(
            content = content,
            finishReason = firstChoice.finishReason,
        )
    }

    private fun mapHttpFailure(
        statusCode: Int,
        rawBody: String?,
        retryAfterHeader: String?,
    ): GatewayFailure {
        val parsed = OpenAiErrorParser.parse(statusCode, rawBody)
        return when (statusCode) {
            401, 403 -> GatewayFailure.Authentication(
                httpStatus = statusCode,
                userMessage = parsed.message,
            )
            429 -> GatewayFailure.RateLimited(
                retryAfterSeconds = retryAfterHeader?.trim()?.toIntOrNull(),
                userMessage = parsed.message,
            )
            else -> GatewayFailure.Http(
                httpStatus = statusCode,
                providerCode = parsed.code,
                userMessage = parsed.message,
            )
        }
    }

    private fun mapThrowableFailure(error: Throwable): GatewayFailure = when (error) {
        is SsrfBlockedException -> GatewayFailure.SecurityBlocked(
            error.message ?: "Blocked by SSRF network security policy.",
        )
        is UnknownServiceException -> GatewayFailure.SecurityBlocked(
            "Cleartext HTTP traffic to this non-loopback host is blocked by Android network security policy. Use HTTPS or a loopback tunnel (e.g. http://127.0.0.1).",
        )
        is SocketTimeoutException -> GatewayFailure.Timeout(
            "Connection timed out waiting for the provider endpoint.",
        )
        is SSLException -> GatewayFailure.SecurityBlocked(
            "TLS/SSL verification failed while connecting to the provider endpoint.",
        )
        is IOException -> GatewayFailure.Network(
            "Network request failed while communicating with the provider endpoint.",
        )
        else -> GatewayFailure.Network(
            "Unexpected error while communicating with the provider endpoint.",
        )
    }

    private suspend fun executeCall(call: Call): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (continuation.isActive) {
                            continuation.resume(response)
                        } else {
                            response.closeQuietly()
                        }
                    }
                },
            )
        }

    private sealed interface EndpointPrep {
        data class Ready(
            val normalizedBaseUrl: String,
            val normalizedHeaderName: String?,
            val host: String,
            val classification: labs.sypher.app.domain.model.EndpointClassification,
            val warnings: List<String>,
        ) : EndpointPrep

        data class Invalid(val errors: List<String>) : EndpointPrep
        data class Blocked(val failure: GatewayFailure) : EndpointPrep
    }

    private sealed interface RequestBuildOutcome {
        data class Built(val request: Request) : RequestBuildOutcome
        data class Failed(val failure: GatewayFailure) : RequestBuildOutcome
    }

    private sealed interface ModelsOutcome {
        data class Success(
            val models: List<ModelDescriptor>,
            val warnings: List<String>,
        ) : ModelsOutcome

        data class ValidationError(val errors: List<String>) : ModelsOutcome
        data class Failed(val failure: GatewayFailure) : ModelsOutcome
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
