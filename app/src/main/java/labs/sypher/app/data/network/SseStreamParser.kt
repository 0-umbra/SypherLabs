package labs.sypher.app.data.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import okio.BufferedSource

internal data class SseFrame(
    val eventType: String?,
    val data: String,
)

internal sealed interface SseFrameEvent {
    data class Frame(val frame: SseFrame) : SseFrameEvent
    data object Eof : SseFrameEvent
    data class Failure(val failure: GatewayFailure) : SseFrameEvent
}

/**
 * Parses bounded Server-Sent Events (`text/event-stream`) from an Okio [BufferedSource]
 * with hard per-line, per-event, accumulated-delta, and total-stream byte limits.
 *
 * Shared framing reader ([readFrames]) serves OpenAI-compatible, Anthropic Messages,
 * and Google Gemini SSE streams without duplicating line/event/stream buffering checks.
 */
internal object SseStreamParser {

    /**
     * Reads complete SSE events from [source] under [limits], invoking [onEvent] with each parsed
     * [SseFrameEvent.Frame], terminating with [SseFrameEvent.Failure] on size violations or
     * [SseFrameEvent.Eof] when the stream finishes cleanly. Returning `false` from [onEvent]
     * halts further reading immediately.
     */
    suspend fun readFrames(
        source: BufferedSource,
        limits: GatewayResponseLimits = GatewayResponseLimits(),
        onEvent: suspend (SseFrameEvent) -> Boolean,
    ) {
        val dataBuffer = StringBuilder()
        var currentEventType: String? = null
        var eventByteCount = 0
        var totalStreamBytes = 0L

        suspend fun flushCurrentFrame(): Boolean {
            val eventType = currentEventType
            currentEventType = null
            if (dataBuffer.isEmpty()) {
                eventByteCount = 0
                return true
            }
            val payload = dataBuffer.toString().trim()
            dataBuffer.clear()
            eventByteCount = 0
            if (payload.isEmpty()) {
                return true
            }
            return onEvent(
                SseFrameEvent.Frame(
                    SseFrame(
                        eventType = eventType,
                        data = payload,
                    ),
                ),
            )
        }

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val remaining = (limits.maxSseStreamBytes - totalStreamBytes).coerceAtLeast(0L)
                val readResult = readBoundedSseLine(
                    source = source,
                    maxLineBytes = limits.maxSseLineBytes,
                    remainingStreamBytes = remaining,
                )

                val line = when (readResult) {
                    SseLineRead.Eof -> break
                    SseLineRead.LineTooLong -> {
                        dataBuffer.clear()
                        eventByteCount = 0
                        onEvent(
                            SseFrameEvent.Failure(
                                GatewayFailure.ResponseTooLarge(
                                    maxBytes = limits.maxSseLineBytes.toLong(),
                                    userMessage = "SSE line exceeded the ${limits.maxSseLineBytes}-byte line safety limit.",
                                ),
                            ),
                        )
                        return
                    }
                    SseLineRead.StreamTooLarge -> {
                        dataBuffer.clear()
                        eventByteCount = 0
                        onEvent(
                            SseFrameEvent.Failure(
                                GatewayFailure.ResponseTooLarge(
                                    maxBytes = limits.maxSseStreamBytes,
                                    userMessage = "Streaming SSE payload exceeded the ${limits.maxSseStreamBytes}-byte stream safety limit.",
                                ),
                            ),
                        )
                        return
                    }
                    is SseLineRead.Line -> {
                        totalStreamBytes += readResult.totalWireBytes
                        readResult.text
                    }
                }

                when {
                    line.isEmpty() -> {
                        val keepReading = flushCurrentFrame()
                        if (!keepReading) return
                    }
                    line.startsWith(":") -> {
                        // SSE comment / keep-alive line; already accounted in totalStreamBytes & line limit.
                    }
                    line.startsWith("event:") -> {
                        val rawEvent = line.removePrefix("event:").let {
                            if (it.startsWith(" ")) it.substring(1) else it
                        }.trim()
                        if (rawEvent.isNotEmpty()) {
                            currentEventType = rawEvent
                        }
                    }
                    line.startsWith("data:") -> {
                        val value = line.removePrefix("data:").let {
                            if (it.startsWith(" ")) it.substring(1) else it
                        }
                        val separatorBytes = if (dataBuffer.isNotEmpty()) 1 else 0
                        val valueBytes = utf8ByteLength(value)
                        if (eventByteCount + separatorBytes + valueBytes > limits.maxSseEventBytes) {
                            dataBuffer.clear()
                            eventByteCount = 0
                            onEvent(
                                SseFrameEvent.Failure(
                                    GatewayFailure.ResponseTooLarge(
                                        maxBytes = limits.maxSseEventBytes.toLong(),
                                        userMessage = "SSE event buffer exceeded the ${limits.maxSseEventBytes}-byte event safety limit.",
                                    ),
                                ),
                            )
                            return
                        }
                        if (separatorBytes == 1) dataBuffer.append('\n')
                        dataBuffer.append(value)
                        eventByteCount += separatorBytes + valueBytes
                    }
                    else -> {
                        // Ignore optional id:/retry: or unrecognized fields safely.
                    }
                }
            }

            if (dataBuffer.isNotEmpty()) {
                val keepReading = flushCurrentFrame()
                if (!keepReading) return
            }

            onEvent(SseFrameEvent.Eof)
        } finally {
            dataBuffer.clear()
        }
    }

    /**
     * Parses OpenAI-compatible SSE stream events from [source] into [GatewayStreamEvent] emissions.
     */
    suspend fun parse(
        source: BufferedSource,
        limits: GatewayResponseLimits = GatewayResponseLimits(),
        emit: suspend (GatewayStreamEvent) -> Unit,
    ) {
        var accumulatedDeltaBytes = 0
        var sawDone = false
        var lastFinishReason: String? = null
        var lastUsage: GatewayUsage? = null
        var sawAnyChunk = false
        var terminated = false

        readFrames(source, limits) { event ->
            if (terminated) return@readFrames false
            when (event) {
                is SseFrameEvent.Failure -> {
                    terminated = true
                    emit(GatewayStreamEvent.Failed(event.failure))
                    false
                }
                SseFrameEvent.Eof -> {
                    if (!sawDone && !terminated) {
                        if (sawAnyChunk && lastFinishReason != null) {
                            emit(GatewayStreamEvent.Completed(finishReason = lastFinishReason, usage = lastUsage))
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
                    false
                }
                is SseFrameEvent.Frame -> {
                    val payload = event.frame.data
                    if (payload == "[DONE]") {
                        sawDone = true
                        terminated = true
                        emit(GatewayStreamEvent.Completed(finishReason = lastFinishReason, usage = lastUsage))
                        return@readFrames false
                    }

                    val chunk = runCatching {
                        OpenAiJson.decodeFromString(OpenAiStreamChunk.serializer(), payload)
                    }.getOrElse {
                        terminated = true
                        emit(
                            GatewayStreamEvent.Failed(
                                GatewayFailure.MalformedResponse(
                                    "Provider returned malformed SSE JSON chunk.",
                                ),
                            ),
                        )
                        return@readFrames false
                    }

                    chunk.error?.let { err ->
                        val rawMessage = err.message?.takeIf { it.isNotBlank() }
                        val message = if (rawMessage != null) {
                            OpenAiErrorParser.sanitizeMessage(rawMessage).ifBlank {
                                "Provider reported an error mid-stream."
                            }
                        } else {
                            "Provider reported an error mid-stream."
                        }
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
                        terminated = true
                        emit(GatewayStreamEvent.Failed(failure))
                        return@readFrames false
                    }

                    sawAnyChunk = true
                    chunk.usage?.let { dto ->
                        val mapped = GatewayUsage(
                            inputTokens = dto.promptTokens,
                            outputTokens = dto.completionTokens,
                            totalTokens = dto.totalTokens,
                        )
                        if (mapped.inputTokens != null || mapped.outputTokens != null || mapped.totalTokens != null) {
                            lastUsage = mapped
                            emit(GatewayStreamEvent.Usage(mapped))
                        }
                    }

                    for (choice in chunk.choices) {
                        val deltaText = choice.delta?.content
                        if (!deltaText.isNullOrEmpty()) {
                            val deltaBytes = utf8ByteLength(deltaText)
                            if (accumulatedDeltaBytes + deltaBytes > limits.maxSseAccumulatedBytes) {
                                terminated = true
                                emit(
                                    GatewayStreamEvent.Failed(
                                        GatewayFailure.ResponseTooLarge(
                                            maxBytes = limits.maxSseAccumulatedBytes.toLong(),
                                            userMessage = "Accumulated streaming response exceeded the ${limits.maxSseAccumulatedBytes}-byte safety limit.",
                                        ),
                                    ),
                                )
                                return@readFrames false
                            }
                            accumulatedDeltaBytes += deltaBytes
                            emit(GatewayStreamEvent.Delta(deltaText))
                        }
                        if (!choice.finishReason.isNullOrBlank()) {
                            lastFinishReason = choice.finishReason
                        }
                    }
                    true
                }
            }
        }
    }

    private suspend fun readBoundedSseLine(
        source: BufferedSource,
        maxLineBytes: Int,
        remainingStreamBytes: Long,
    ): SseLineRead {
        val lineLimit = maxLineBytes.toLong()
        val effectiveCap = minOf(lineLimit, remainingStreamBytes)
        var scanned = 0L

        while (true) {
            currentCoroutineContext().ensureActive()
            val buf = source.buffer
            val searchEnd = minOf(buf.size, effectiveCap + 1L)

            val lfIdx = buf.indexOf('\n'.code.toByte(), scanned, searchEnd)
            val crEnd = if (lfIdx >= 0L) lfIdx else searchEnd
            val crIdx = buf.indexOf('\r'.code.toByte(), scanned, crEnd)
            val eolIdx = when {
                crIdx >= 0L -> crIdx
                lfIdx >= 0L -> lfIdx
                else -> -1L
            }

            if (eolIdx >= 0L) {
                if (eolIdx > lineLimit) {
                    return SseLineRead.LineTooLong
                }
                val line = source.readUtf8(eolIdx)
                val term = source.readByte()
                var termBytes = 1L
                if (term == '\r'.code.toByte() &&
                    source.request(1L) &&
                    source.peek().readByte() == '\n'.code.toByte()
                ) {
                    source.readByte()
                    termBytes = 2L
                }
                val totalWire = eolIdx + termBytes
                if (totalWire > remainingStreamBytes) {
                    return SseLineRead.StreamTooLarge
                }
                return SseLineRead.Line(text = line, totalWireBytes = totalWire)
            }

            if (buf.size > lineLimit) {
                return SseLineRead.LineTooLong
            }
            if (buf.size > remainingStreamBytes) {
                return SseLineRead.StreamTooLarge
            }

            scanned = searchEnd
            val nextTarget = buf.size + 1L
            if (!source.request(nextTarget)) {
                return when {
                    buf.size == 0L -> SseLineRead.Eof
                    buf.size > lineLimit -> SseLineRead.LineTooLong
                    buf.size > remainingStreamBytes -> SseLineRead.StreamTooLarge
                    else -> {
                        val wireLen = buf.size
                        SseLineRead.Line(text = source.readUtf8(), totalWireBytes = wireLen)
                    }
                }
            }
        }
    }

    internal fun utf8ByteLength(text: CharSequence): Int {
        var count = 0
        var i = 0
        val len = text.length
        while (i < len) {
            val c = text[i]
            when {
                c.code < 0x80 -> count += 1
                c.code < 0x800 -> count += 2
                Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(text[i + 1]) -> {
                    count += 4
                    i += 1
                }
                else -> count += 3
            }
            i += 1
        }
        return count
    }

    private sealed interface SseLineRead {
        data class Line(val text: String, val totalWireBytes: Long) : SseLineRead
        data object Eof : SseLineRead
        data object LineTooLong : SseLineRead
        data object StreamTooLarge : SseLineRead
    }
}
