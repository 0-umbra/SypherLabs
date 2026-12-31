package labs.sypher.app.data.network

import kotlinx.coroutines.test.runTest
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayStreamEvent
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SseStreamParserTest {

    private fun oneByteChunkedSource(payload: String): BufferedSource {
        val inner = Buffer().writeUtf8(payload)
        return object : ForwardingSource(inner) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, minOf(byteCount, 1L))
        }.buffer()
    }

    @Test
    fun `parses crlf multi-line data and byte-by-byte chunk boundaries cleanly`() = runTest {
        val payload = listOf(
            ": heartbeat",
            "",
            "data: {\"choices\":[{\"delta\":{\"content\":\"Alpha\"}}",
            "data: ]}",
            "",
            "event: delta",
            "data:{\"choices\":[{\"delta\":{\"content\":\" Beta\"},\"finish_reason\":\"stop\"}]}",
            "",
            "data: [DONE]",
        ).joinToString("\r\n")

        val events = mutableListOf<GatewayStreamEvent>()
        SseStreamParser.parse(oneByteChunkedSource(payload)) { events += it }

        val deltas = events.filterIsInstance<GatewayStreamEvent.Delta>().joinToString("") { it.text }
        assertEquals("Alpha Beta", deltas)
        val completed = events.last() as GatewayStreamEvent.Completed
        assertEquals("stop", completed.finishReason)
    }

    @Test
    fun `rejects oversized sse line without buffering past limit`() = runTest {
        val limits = GatewayResponseLimits(maxSseLineBytes = 64)
        val longLine = "data: " + "a".repeat(80) + "\n\n"
        val events = mutableListOf<GatewayStreamEvent>()

        SseStreamParser.parse(Buffer().writeUtf8(longLine), limits) { events += it }

        val failed = events.single() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.ResponseTooLarge)
        assertEquals(64L, (failed.failure as GatewayFailure.ResponseTooLarge).maxBytes)
    }

    @Test
    fun `rejects oversized multi-line sse event buffer`() = runTest {
        val limits = GatewayResponseLimits(
            maxSseLineBytes = 128,
            maxSseEventBytes = 100,
        )
        val multiLine = buildString {
            append("data: ").append("x".repeat(60)).append('\n')
            append("data: ").append("y".repeat(60)).append("\n\n")
        }
        val events = mutableListOf<GatewayStreamEvent>()

        SseStreamParser.parse(Buffer().writeUtf8(multiLine), limits) { events += it }

        val failed = events.single() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.ResponseTooLarge)
        assertEquals(100L, (failed.failure as GatewayFailure.ResponseTooLarge).maxBytes)
    }

    @Test
    fun `rejects oversized accumulated deltas across multiple events`() = runTest {
        val limits = GatewayResponseLimits(maxSseAccumulatedBytes = 10)
        val sse = listOf(
            """data: {"choices":[{"delta":{"content":"123456"}}]}""",
            "",
            """data: {"choices":[{"delta":{"content":"78901"}}]}""",
            "",
            "data: [DONE]",
            "",
        ).joinToString("\n")
        val events = mutableListOf<GatewayStreamEvent>()

        SseStreamParser.parse(Buffer().writeUtf8(sse), limits) { events += it }

        assertEquals("123456", events.filterIsInstance<GatewayStreamEvent.Delta>().single().text)
        val failed = events.last() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.ResponseTooLarge)
        assertEquals(10L, (failed.failure as GatewayFailure.ResponseTooLarge).maxBytes)
    }

    @Test
    fun `rejects oversized total sse stream bytes including comments`() = runTest {
        val limits = GatewayResponseLimits(maxSseStreamBytes = 80L)
        val sse = ": " + "k".repeat(45) + "\n\n" +
            """data: {"choices":[{"delta":{"content":"Hi"}}]}""" + "\n\n"
        val events = mutableListOf<GatewayStreamEvent>()

        SseStreamParser.parse(Buffer().writeUtf8(sse), limits) { events += it }

        val failed = events.last() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.ResponseTooLarge)
        assertEquals(80L, (failed.failure as GatewayFailure.ResponseTooLarge).maxBytes)
    }

    @Test
    fun `sanitizes mid-stream error message and redacts bearer token`() = runTest {
        val sse = """data: {"error":{"message":"Bad token Bearer sk-secret-123\u0007\nrejected","code":"invalid_api_key"}}""" + "\n\n"
        val events = mutableListOf<GatewayStreamEvent>()

        SseStreamParser.parse(Buffer().writeUtf8(sse)) { events += it }

        val failed = events.single() as GatewayStreamEvent.Failed
        assertTrue(failed.failure is GatewayFailure.Authentication)
        assertFalse(failed.failure.userMessage.contains("sk-secret-123"))
        assertFalse(failed.failure.userMessage.contains("\u0007"))
        assertTrue(failed.failure.userMessage.contains("[REDACTED]"))
    }

    @Test
    fun `captures optional openai stream usage metadata alongside DONE completion`() = runTest {
        val sse = listOf(
            """data: {"choices":[{"delta":{"content":"Hi"}}]}""",
            "",
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":14,"completion_tokens":6,"total_tokens":20}}""",
            "",
            "data: [DONE]",
            "",
        ).joinToString("\n")

        val events = mutableListOf<GatewayStreamEvent>()
        SseStreamParser.parse(Buffer().writeUtf8(sse)) { events += it }

        val completed = events.last() as GatewayStreamEvent.Completed
        assertEquals("stop", completed.finishReason)
        assertEquals(14, completed.usage?.inputTokens)
        assertEquals(6, completed.usage?.outputTokens)
        assertEquals(20, completed.usage?.totalTokens)
    }
}
