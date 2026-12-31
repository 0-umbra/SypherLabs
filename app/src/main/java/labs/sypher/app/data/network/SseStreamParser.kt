package labs.sypher.app.data.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import okio.BufferedSource

/**
 * Parses OpenAI-compatible Server-Sent Events (`text/event-stream`) from an Okio [BufferedSource].
 *
 * Handles:
 * - Standard single-line and multi-line `data:` event blocks
 * - SSE keep-alive comments (`:...`)
 * - `[DONE]` terminal sentinel
 * - Mid-stream provider error JSON payloads
 * - Streams ending with `finish_reason` vs unexpected connection drops (missing `[DONE]` and `finish_reason`)
 * - Malformed JSON payloads without throwing uncaught exceptions
 */
internal object SseStreamParser {

    suspend fun parse(
        source: BufferedSource,
        emit: suspend (GatewayStreamEvent) -> Unit,
    ) {
        val dataBuffer = StringBuilder()
        var sawDone = false
        var lastFinishReason: String? = null
        var sawAnyChunk = false

        suspend fun flushEvent(): Boolean {
            if (dataBuffer.isEmpty()) return false
            val payload = dataBuffer.toString().trim()
            dataBuffer.clear()
            if (payload.isEmpty()) return false

            if (payload == "[DONE]") {
                sawDone = true
                emit(GatewayStreamEvent.Completed(finishReason = lastFinishReason))
                return true
            }

            val chunk = runCatching {
                OpenAiJson.decodeFromString(OpenAiStreamChunk.serializer(), payload)
            }.getOrElse {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.MalformedResponse(
                            "Provider returned malformed SSE JSON chunk.",
                        ),
                    ),
                )
                return true
            }

            chunk.error?.let { err ->
                val message = err.message?.takeIf { it.isNotBlank() }
                    ?: "Provider reported an error mid-stream."
                val failure = when (err.code) {
                    "rate_limit_exceeded" -> GatewayFailure.RateLimited(userMessage = message)
                    "invalid_api_key", "authentication_error" -> GatewayFailure.Authentication(
                        httpStatus = 401,
                        userMessage = message,
                    )
                    else -> GatewayFailure.Http(
                        httpStatus = 500,
                        providerCode = err.code ?: err.type,
                        userMessage = message,
                    )
                }
                emit(GatewayStreamEvent.Failed(failure))
                return true
            }

            sawAnyChunk = true
            chunk.choices.forEach { choice ->
                val deltaText = choice.delta?.content
                if (!deltaText.isNullOrEmpty()) {
                    emit(GatewayStreamEvent.Delta(deltaText))
                }
                if (!choice.finishReason.isNullOrBlank()) {
                    lastFinishReason = choice.finishReason
                }
            }
            return false
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val line = source.readUtf8Line() ?: break

            when {
                line.isEmpty() -> {
                    val finished = flushEvent()
                    if (finished) return
                }
                line.startsWith(":") -> {
                    // SSE comment / keep-alive line; ignore.
                }
                line.startsWith("data:") -> {
                    val value = line.removePrefix("data:").let {
                        if (it.startsWith(" ")) it.substring(1) else it
                    }
                    if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                    dataBuffer.append(value)
                }
                else -> {
                    // Other SSE fields (event:, id:, retry:) do not alter OpenAI chunk decoding.
                }
            }
        }

        // Flush any trailing buffered event at EOF without a final blank line.
        if (dataBuffer.isNotEmpty()) {
            val finished = flushEvent()
            if (finished) return
        }

        if (!sawDone) {
            if (sawAnyChunk && lastFinishReason != null) {
                emit(GatewayStreamEvent.Completed(finishReason = lastFinishReason))
            } else {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.Network(
                            "Streaming response ended unexpectedly before completion.",
                        ),
                    ),
                )
            }
        }
    }
}
