package labs.sypher.app.data.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import okio.BufferedSource

/**
 * Parses OpenAI-compatible Server-Sent Events (`text/event-stream`) from an Okio [BufferedSource]
 * with hard per-line, per-event, accumulated-delta, and total-stream byte limits.
 *
 * Handles:
 * - Standard single-line and multi-line `data:` event blocks (LF, CRLF, or CR line endings)
 * - Partial network chunks and arbitrary packet splits across lines/events
 * - SSE keep-alive comments (`:...`)
 * - `[DONE]` terminal sentinel
 * - Mid-stream provider error JSON payloads (sanitized)
 * - Streams ending with `finish_reason` vs unexpected connection drops (missing `[DONE]` and `finish_reason`)
 * - Malformed JSON payloads and oversized lines/events/streams without unbounded allocation
 */
internal object SseStreamParser {

    suspend fun parse(
        source: BufferedSource,
        limits: GatewayResponseLimits = GatewayResponseLimits(),
        emit: suspend (GatewayStreamEvent) -> Unit,
    ) {
        val dataBuffer = StringBuilder()
        var eventByteCount = 0
        var totalStreamBytes = 0L
        var accumulatedDeltaBytes = 0
        var sawDone = false
        var lastFinishReason: String? = null
        var sawAnyChunk = false

        suspend fun failWith(failure: GatewayFailure) {
            dataBuffer.clear()
            eventByteCount = 0
            emit(GatewayStreamEvent.Failed(failure))
        }

        suspend fun flushEvent(): Boolean {
            if (dataBuffer.isEmpty()) {
                eventByteCount = 0
                return false
            }
            val payload = dataBuffer.toString().trim()
            dataBuffer.clear()
            eventByteCount = 0
            if (payload.isEmpty()) return false

            if (payload == "[DONE]") {
                sawDone = true
                emit(GatewayStreamEvent.Completed(finishReason = lastFinishReason))
                return true
            }

            val chunk = runCatching {
                OpenAiJson.decodeFromString(OpenAiStreamChunk.serializer(), payload)
            }.getOrElse {
                failWith(
                    GatewayFailure.MalformedResponse(
                        "Provider returned malformed SSE JSON chunk.",
                    ),
                )
                return true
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
                failWith(failure)
                return true
            }

            sawAnyChunk = true
            for (choice in chunk.choices) {
                val deltaText = choice.delta?.content
                if (!deltaText.isNullOrEmpty()) {
                    val deltaBytes = utf8ByteLength(deltaText)
                    if (accumulatedDeltaBytes + deltaBytes > limits.maxSseAccumulatedBytes) {
                        failWith(
                            GatewayFailure.ResponseTooLarge(
                                maxBytes = limits.maxSseAccumulatedBytes.toLong(),
                                userMessage = "Accumulated streaming response exceeded the ${limits.maxSseAccumulatedBytes}-byte safety limit.",
                            ),
                        )
                        return true
                    }
                    accumulatedDeltaBytes += deltaBytes
                    emit(GatewayStreamEvent.Delta(deltaText))
                }
                if (!choice.finishReason.isNullOrBlank()) {
                    lastFinishReason = choice.finishReason
                }
            }
            return false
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
                        failWith(
                            GatewayFailure.ResponseTooLarge(
                                maxBytes = limits.maxSseLineBytes.toLong(),
                                userMessage = "SSE line exceeded the ${limits.maxSseLineBytes}-byte line safety limit.",
                            ),
                        )
                        return
                    }
                    SseLineRead.StreamTooLarge -> {
                        failWith(
                            GatewayFailure.ResponseTooLarge(
                                maxBytes = limits.maxSseStreamBytes,
                                userMessage = "Streaming SSE payload exceeded the ${limits.maxSseStreamBytes}-byte stream safety limit.",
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
                        val finished = flushEvent()
                        if (finished) return
                    }
                    line.startsWith(":") -> {
                        // SSE comment / keep-alive line; ignore after enforcing stream & line limits.
                    }
                    line.startsWith("data:") -> {
                        val value = line.removePrefix("data:").let {
                            if (it.startsWith(" ")) it.substring(1) else it
                        }
                        val separatorBytes = if (dataBuffer.isNotEmpty()) 1 else 0
                        val valueBytes = utf8ByteLength(value)
                        if (eventByteCount + separatorBytes + valueBytes > limits.maxSseEventBytes) {
                            failWith(
                                GatewayFailure.ResponseTooLarge(
                                    maxBytes = limits.maxSseEventBytes.toLong(),
                                    userMessage = "SSE event buffer exceeded the ${limits.maxSseEventBytes}-byte event safety limit.",
                                ),
                            )
                            return
                        }
                        if (separatorBytes == 1) dataBuffer.append('\n')
                        dataBuffer.append(value)
                        eventByteCount += separatorBytes + valueBytes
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
                    failWith(
                        GatewayFailure.Network(
                            "Streaming response ended unexpectedly before completion.",
                        ),
                    )
                }
            }
        } finally {
            dataBuffer.clear()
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

    private fun utf8ByteLength(text: CharSequence): Int {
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
