package labs.sypher.app.data.network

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
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownServiceException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared hardened HTTP/SSE execution layer for provider gateways.
 * Enforces endpoint validation, Keystore credential header injection & buffer wiping,
 * scheme/host/port pinning, redirect blocking, SSRF DNS pinning, bounded body reads,
 * and cooperative coroutine socket cancellation without duplicating transport code across providers.
 */
internal class HardenedProviderTransport(
    private val credentialVault: CredentialVault,
    private val clientFactory: ProviderHttpClientFactory = ProviderHttpClientFactory(),
    val responseLimits: GatewayResponseLimits = GatewayResponseLimits(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    fun prepareEndpoint(profile: ProviderConnectionProfile): EndpointPrep {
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
                val scheme = parsed?.scheme?.lowercase()
                val host = parsed?.host?.removeSurrounding("[", "]")
                val port = parsed?.let { uri ->
                    if (uri.port != -1) {
                        uri.port
                    } else if (scheme == "https") {
                        443
                    } else {
                        80
                    }
                }
                if (scheme.isNullOrBlank() || host.isNullOrBlank() || port == null) {
                    EndpointPrep.Invalid(listOf("Base URL must specify a valid scheme and host."))
                } else if (validation.classification.isCleartextHttp &&
                    (!validation.classification.isLoopback || !EndpointValidator.isCleartextPermittedLoopbackHost(host))
                ) {
                    EndpointPrep.Blocked(
                        GatewayFailure.SecurityBlocked(
                            "Blocked plaintext HTTP traffic outside Android-permitted loopback hosts.",
                        ),
                    )
                } else {
                    EndpointPrep.Ready(
                        normalizedBaseUrl = validation.normalizedBaseUrl,
                        normalizedHeaderName = validation.normalizedCustomHeaderName,
                        scheme = scheme,
                        host = host,
                        port = port,
                        classification = validation.classification,
                        warnings = validation.warnings,
                    )
                }
            }
        }
    }

    suspend fun getJsonWithRetry(
        profile: ProviderConnectionProfile,
        prepared: EndpointPrep.Ready,
        url: String,
        maxBytes: Long,
        label: String,
        extraHeaders: Map<String, String> = emptyMap(),
        mapHttpError: (statusCode: Int, rawBody: String?, retryAfterHeader: String?) -> GatewayFailure,
    ): TransportJsonOutcome = withContext(ioDispatcher) {
        val httpRequest = when (
            val built = buildRequest(
                profile = profile,
                prepared = prepared,
                url = url,
                methodPostJson = null,
                acceptHeader = "application/json",
                extraHeaders = extraHeaders,
            )
        ) {
            is RequestBuildOutcome.Failed -> return@withContext TransportJsonOutcome.Failed(built.failure)
            is RequestBuildOutcome.Built -> built.request
        }

        val client = clientFactory.clientForEndpoint(
            configuredHost = prepared.host,
            allowPrivateOrLocal = prepared.classification.isPrivateOrLocal,
            loopbackOnly = prepared.classification.isLoopback,
            allowCleartext = prepared.classification.isCleartextHttp,
            callTimeoutSeconds = 20L,
        )

        var lastFailure: GatewayFailure? = null
        for (attempt in 0..1) {
            val call = client.newCall(httpRequest)
            val jobHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
                if (cause != null) {
                    call.cancel()
                }
            }
            var response: Response? = null
            try {
                response = executeCall(call)
                if (response.isRedirect || response.code in 300..399) {
                    return@withContext TransportJsonOutcome.Failed(
                        GatewayFailure.SecurityBlocked(
                            "Blocked HTTP ${response.code} redirect to prevent credential leakage to another host.",
                        ),
                    )
                }
                if (!response.isSuccessful) {
                    val failure = when (
                        val errRead = readErrorBodyBounded(
                            body = response.body,
                            statusCode = response.code,
                        )
                    ) {
                        is BoundedErrorRead.TooLarge -> errRead.failure
                        is BoundedErrorRead.Body -> mapHttpError(
                            response.code,
                            errRead.text,
                            response.header("Retry-After"),
                        )
                    }
                    if (attempt == 0 && failure is GatewayFailure.Http && failure.httpStatus >= 500) {
                        lastFailure = failure
                        delay(250)
                        continue
                    }
                    return@withContext TransportJsonOutcome.Failed(failure)
                }
                val body = response.body
                    ?: return@withContext TransportJsonOutcome.Failed(
                        GatewayFailure.MalformedResponse("Provider returned an empty $label response."),
                    )
                return@withContext when (
                    val bounded = readBoundedBody(
                        body = body,
                        maxBytes = maxBytes,
                        label = label,
                    )
                ) {
                    is BoundedBodyRead.TooLarge -> TransportJsonOutcome.Failed(
                        GatewayFailure.ResponseTooLarge(
                            maxBytes = maxBytes,
                            userMessage = bounded.reason,
                        ),
                    )
                    is BoundedBodyRead.Content -> {
                        if (bounded.text.isBlank()) {
                            TransportJsonOutcome.Failed(
                                GatewayFailure.MalformedResponse("Provider returned an empty $label response."),
                            )
                        } else {
                            TransportJsonOutcome.Success(bounded.text)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                call.cancel()
                throw cancelled
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (call.isCanceled()) {
                    throw CancellationException("Provider probe cancelled", error)
                }
                val failure = mapThrowableFailure(error)
                lastFailure = failure
                val retryable = attempt == 0 &&
                    (failure is GatewayFailure.Network || failure is GatewayFailure.Timeout)
                if (!retryable) {
                    return@withContext TransportJsonOutcome.Failed(failure)
                }
                delay(250)
            } finally {
                jobHandle.dispose()
                runCatching { response?.close() }
            }
        }
        TransportJsonOutcome.Failed(
            lastFailure ?: GatewayFailure.Network("Failed to reach provider $label endpoint."),
        )
    }

    suspend fun postJson(
        profile: ProviderConnectionProfile,
        prepared: EndpointPrep.Ready,
        url: String,
        payloadJson: String,
        maxBytes: Long,
        label: String,
        extraHeaders: Map<String, String> = emptyMap(),
        mapHttpError: (statusCode: Int, rawBody: String?, retryAfterHeader: String?) -> GatewayFailure,
    ): TransportJsonOutcome = withContext(ioDispatcher) {
        val httpRequest = when (
            val built = buildRequest(
                profile = profile,
                prepared = prepared,
                url = url,
                methodPostJson = payloadJson,
                acceptHeader = "application/json",
                extraHeaders = extraHeaders,
            )
        ) {
            is RequestBuildOutcome.Failed -> return@withContext TransportJsonOutcome.Failed(built.failure)
            is RequestBuildOutcome.Built -> built.request
        }

        val client = clientFactory.clientForEndpoint(
            configuredHost = prepared.host,
            allowPrivateOrLocal = prepared.classification.isPrivateOrLocal,
            loopbackOnly = prepared.classification.isLoopback,
            allowCleartext = prepared.classification.isCleartextHttp,
            callTimeoutSeconds = 60L,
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
            if (response.isRedirect || response.code in 300..399) {
                return@withContext TransportJsonOutcome.Failed(
                    GatewayFailure.SecurityBlocked(
                        "Blocked HTTP ${response.code} redirect to prevent credential transmission to another host.",
                    ),
                )
            }
            if (!response.isSuccessful) {
                return@withContext when (
                    val errRead = readErrorBodyBounded(
                        body = response.body,
                        statusCode = response.code,
                    )
                ) {
                    is BoundedErrorRead.TooLarge -> TransportJsonOutcome.Failed(errRead.failure)
                    is BoundedErrorRead.Body -> TransportJsonOutcome.Failed(
                        mapHttpError(
                            response.code,
                            errRead.text,
                            response.header("Retry-After"),
                        ),
                    )
                }
            }
            val body = response.body
                ?: return@withContext TransportJsonOutcome.Failed(
                    GatewayFailure.MalformedResponse("Provider returned an empty completion response."),
                )
            when (
                val bounded = readBoundedBody(
                    body = body,
                    maxBytes = maxBytes,
                    label = label,
                )
            ) {
                is BoundedBodyRead.TooLarge -> TransportJsonOutcome.Failed(
                    GatewayFailure.ResponseTooLarge(
                        maxBytes = maxBytes,
                        userMessage = bounded.reason,
                    ),
                )
                is BoundedBodyRead.Content -> TransportJsonOutcome.Success(bounded.text)
            }
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            if (call.isCanceled()) {
                throw CancellationException("Provider completion cancelled", error)
            }
            TransportJsonOutcome.Failed(mapThrowableFailure(error))
        } finally {
            jobHandle.dispose()
            runCatching { response?.close() }
        }
    }

    fun streamPost(
        profile: ProviderConnectionProfile,
        modelId: String,
        urlBuilder: (EndpointPrep.Ready) -> Result<PreparedStreamTarget>,
        payloadJson: String,
        extraHeaders: Map<String, String> = emptyMap(),
        mapHttpError: (statusCode: Int, rawBody: String?, retryAfterHeader: String?) -> GatewayFailure,
        parseJsonFallback: (String) -> GatewayChatResponse,
        parseSseStream: suspend (BufferedSource, suspend (GatewayStreamEvent) -> Unit) -> Unit,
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

        val target = urlBuilder(prepared).getOrElse { err ->
            emit(
                GatewayStreamEvent.Failed(
                    GatewayFailure.SecurityBlocked(
                        err.message ?: "Target stream URL failed endpoint validation.",
                    ),
                ),
            )
            return@flow
        }

        val httpRequest = when (
            val built = buildRequest(
                profile = profile,
                prepared = prepared,
                url = target.url,
                methodPostJson = payloadJson,
                acceptHeader = "text/event-stream, application/json",
                extraHeaders = extraHeaders,
                allowedQuery = target.allowedQuery,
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
            loopbackOnly = prepared.classification.isLoopback,
            allowCleartext = prepared.classification.isCleartextHttp,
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
            if (response.isRedirect || statusCode in 300..399) {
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
                when (
                    val errRead = readErrorBodyBounded(
                        body = response.body,
                        statusCode = statusCode,
                    )
                ) {
                    is BoundedErrorRead.TooLarge -> emit(GatewayStreamEvent.Failed(errRead.failure))
                    is BoundedErrorRead.Body -> emit(
                        GatewayStreamEvent.Failed(
                            mapHttpError(
                                statusCode,
                                errRead.text,
                                response.header("Retry-After"),
                            ),
                        ),
                    )
                }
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

            emit(GatewayStreamEvent.Started(modelId = modelId))
            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (contentType.contains("application/json") && !contentType.contains("text/event-stream")) {
                when (
                    val boundedJson = readBoundedBody(
                        body = body,
                        maxBytes = responseLimits.maxChatCompletionBytes,
                        label = "Chat completion",
                    )
                ) {
                    is BoundedBodyRead.TooLarge -> emit(
                        GatewayStreamEvent.Failed(
                            GatewayFailure.ResponseTooLarge(
                                maxBytes = responseLimits.maxChatCompletionBytes,
                                userMessage = boundedJson.reason,
                            ),
                        ),
                    )
                    is BoundedBodyRead.Content -> {
                        when (val parsed = parseJsonFallback(boundedJson.text)) {
                            is GatewayChatResponse.Completed -> {
                                parsed.usage?.let { emit(GatewayStreamEvent.Usage(it)) }
                                if (parsed.content.isNotEmpty()) {
                                    emit(GatewayStreamEvent.Delta(parsed.content))
                                }
                                emit(
                                    GatewayStreamEvent.Completed(
                                        finishReason = parsed.finishReason,
                                        usage = parsed.usage,
                                    ),
                                )
                            }
                            is GatewayChatResponse.Failed -> emit(GatewayStreamEvent.Failed(parsed.failure))
                            is GatewayChatResponse.Unavailable -> emit(
                                GatewayStreamEvent.Failed(GatewayFailure.UnsupportedProvider(parsed.reason)),
                            )
                        }
                    }
                }
            } else {
                val contentLength = body.contentLength()
                if (contentLength > responseLimits.maxSseStreamBytes) {
                    emit(
                        GatewayStreamEvent.Failed(
                            GatewayFailure.ResponseTooLarge(
                                maxBytes = responseLimits.maxSseStreamBytes,
                                userMessage = "Streaming SSE response ($contentLength bytes) exceeded the ${responseLimits.maxSseStreamBytes}-byte stream safety limit.",
                            ),
                        ),
                    )
                    return@flow
                }
                parseSseStream(body.source()) { event ->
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
            runCatching { response?.close() }
        }
    }.flowOn(ioDispatcher)

    private suspend fun buildRequest(
        profile: ProviderConnectionProfile,
        prepared: EndpointPrep.Ready,
        url: String,
        methodPostJson: String?,
        acceptHeader: String,
        extraHeaders: Map<String, String>,
        allowedQuery: String? = null,
    ): RequestBuildOutcome {
        val parsedHttpUrl = url.toHttpUrlOrNull()
            ?: return RequestBuildOutcome.Failed(
                GatewayFailure.SecurityBlocked(
                    "Target endpoint URL could not be safely parsed.",
                ),
            )

        val builtHost = parsedHttpUrl.host.removeSurrounding("[", "]")
        if (!parsedHttpUrl.scheme.equals(prepared.scheme, ignoreCase = true) ||
            !builtHost.equals(prepared.host, ignoreCase = true) ||
            parsedHttpUrl.port != prepared.port ||
            parsedHttpUrl.username.isNotEmpty() ||
            parsedHttpUrl.password.isNotEmpty() ||
            parsedHttpUrl.query != allowedQuery ||
            parsedHttpUrl.fragment != null
        ) {
            return RequestBuildOutcome.Failed(
                GatewayFailure.SecurityBlocked(
                    "Target URL does not match configured endpoint scheme, host, or port.",
                ),
            )
        }

        val builder = Request.Builder()
            .url(parsedHttpUrl)
            .header("Accept", acceptHeader)

        extraHeaders.forEach { (name, value) ->
            builder.header(name, value)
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
                if (!isValidHeaderValueChars(secretChars)) {
                    return@withCredential RequestBuildOutcome.Failed(
                        GatewayFailure.CredentialUnavailable(
                            "Stored API credential contains invalid HTTP header characters. Re-enter your credential.",
                        ),
                    )
                }
                when (profile.authScheme) {
                    AuthScheme.BEARER_KEYSTORE -> {
                        // OkHttp Headers require an immutable String; construct exactly one
                        // "Bearer <secret>" String from a wiped temporary CharArray.
                        val headerChars = CharArray(BEARER_PREFIX.size + secretChars.size)
                        try {
                            BEARER_PREFIX.copyInto(headerChars)
                            secretChars.copyInto(headerChars, destinationOffset = BEARER_PREFIX.size)
                            builder.header("Authorization", String(headerChars))
                        } catch (_: IllegalArgumentException) {
                            return@withCredential RequestBuildOutcome.Failed(
                                GatewayFailure.CredentialUnavailable(
                                    "Stored API credential could not be encoded as an Authorization header.",
                                ),
                            )
                        } finally {
                            headerChars.fill('\u0000')
                        }
                    }
                    AuthScheme.CUSTOM_HEADER_KEYSTORE -> {
                        val headerName = prepared.normalizedHeaderName?.takeIf { it.isNotBlank() }
                            ?: return@withCredential RequestBuildOutcome.Failed(
                                GatewayFailure.CredentialUnavailable(
                                    "Custom API-key header name is missing.",
                                ),
                            )
                        try {
                            // Single unavoidable String allocation required by OkHttp Headers API.
                            builder.header(headerName, String(secretChars))
                        } catch (_: IllegalArgumentException) {
                            return@withCredential RequestBuildOutcome.Failed(
                                GatewayFailure.CredentialUnavailable(
                                    "Stored API credential or header name is invalid for HTTP headers.",
                                ),
                            )
                        }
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

    private fun isValidHeaderValueChars(chars: CharArray): Boolean {
        if (chars.isEmpty()) return false
        for (c in chars) {
            if (c != '\t' && c !in '\u0020'..'\u007e') {
                return false
            }
        }
        return true
    }

    private suspend fun readErrorBodyBounded(
        body: ResponseBody?,
        statusCode: Int,
    ): BoundedErrorRead {
        if (body == null) return BoundedErrorRead.Body(null)
        return when (
            val bounded = readBoundedBody(
                body = body,
                maxBytes = responseLimits.maxErrorBodyBytes,
                label = "HTTP $statusCode error",
            )
        ) {
            is BoundedBodyRead.TooLarge -> BoundedErrorRead.TooLarge(
                GatewayFailure.ResponseTooLarge(
                    maxBytes = responseLimits.maxErrorBodyBytes,
                    userMessage = bounded.reason,
                ),
            )
            is BoundedBodyRead.Content -> BoundedErrorRead.Body(bounded.text)
        }
    }

    private suspend fun readBoundedBody(
        body: ResponseBody,
        maxBytes: Long,
        label: String,
    ): BoundedBodyRead {
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            return BoundedBodyRead.TooLarge(
                "$label response ($contentLength bytes) exceeded the $maxBytes-byte safety limit.",
            )
        }
        val source = body.source()
        val buffer = Buffer()
        try {
            var totalRead = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val toRead = minOf(READ_CHUNK_BYTES, (maxBytes + 1L) - totalRead)
                val read = source.read(buffer, toRead)
                if (read == -1L) break
                totalRead += read
                if (totalRead > maxBytes) {
                    return BoundedBodyRead.TooLarge(
                        "$label response exceeded the $maxBytes-byte safety limit.",
                    )
                }
            }
            return BoundedBodyRead.Content(buffer.readUtf8())
        } finally {
            buffer.clear()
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
                            runCatching { response.close() }
                        }
                    }
                },
            )
        }

    sealed interface EndpointPrep {
        data class Ready(
            val normalizedBaseUrl: String,
            val normalizedHeaderName: String?,
            val scheme: String,
            val host: String,
            val port: Int,
            val classification: EndpointClassification,
            val warnings: List<String>,
        ) : EndpointPrep

        data class Invalid(val errors: List<String>) : EndpointPrep
        data class Blocked(val failure: GatewayFailure) : EndpointPrep
    }

    data class PreparedStreamTarget(
        val url: String,
        val allowedQuery: String? = null,
    )

    sealed interface TransportJsonOutcome {
        data class Success(val body: String) : TransportJsonOutcome
        data class Failed(val failure: GatewayFailure) : TransportJsonOutcome
    }

    private sealed interface RequestBuildOutcome {
        data class Built(val request: Request) : RequestBuildOutcome
        data class Failed(val failure: GatewayFailure) : RequestBuildOutcome
    }

    private sealed interface BoundedBodyRead {
        data class Content(val text: String) : BoundedBodyRead
        data class TooLarge(val reason: String) : BoundedBodyRead
    }

    private sealed interface BoundedErrorRead {
        data class Body(val text: String?) : BoundedErrorRead
        data class TooLarge(val failure: GatewayFailure.ResponseTooLarge) : BoundedErrorRead
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val BEARER_PREFIX = "Bearer ".toCharArray()
        const val READ_CHUNK_BYTES = 8192L
    }
}
