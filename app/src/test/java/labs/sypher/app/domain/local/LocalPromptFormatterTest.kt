package labs.sypher.app.domain.local

import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.LocalPromptFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPromptFormatterTest {

    @Test
    fun `chatml formatting renders system user assistant markers cleanly`() {
        val formatted = LocalPromptFormatter.formatWithinBudget(
            format = LocalPromptFormat.CHAT_ML,
            systemDirective = "Be concise.",
            messages = listOf(
                GatewayChatMessage(GatewayMessageRole.USER, "Hi"),
                GatewayChatMessage(GatewayMessageRole.ASSISTANT, "Hello!"),
                GatewayChatMessage(GatewayMessageRole.USER, "2+2?"),
            ),
            maxContextTokens = 1280,
        )

        val expected = "<|im_start|>system\nBe concise.<|im_end|>\n" +
            "<|im_start|>user\nHi<|im_end|>\n" +
            "<|im_start|>assistant\nHello!<|im_end|>\n" +
            "<|im_start|>user\n2+2?<|im_end|>\n" +
            "<|im_start|>assistant\n"
        assertEquals(expected, formatted)
    }

    @Test
    fun `gemma and llama3 and raw templates include system prompt and assistant opening`() {
        val turns = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Explain Kotlin flows."))

        val gemma = LocalPromptFormatter.formatWithinBudget(
            format = LocalPromptFormat.GEMMA,
            systemDirective = "Answer in bullets.",
            messages = turns,
            maxContextTokens = 2048,
        )
        assertTrue(gemma.contains("<start_of_turn>user\nAnswer in bullets.\n\nExplain Kotlin flows.<end_of_turn>\n"))
        assertTrue(gemma.endsWith("<start_of_turn>model\n"))

        val llama3 = LocalPromptFormatter.formatWithinBudget(
            format = LocalPromptFormat.LLAMA3,
            systemDirective = "Answer in bullets.",
            messages = turns,
            maxContextTokens = 2048,
        )
        assertTrue(llama3.contains("<|start_header_id|>system<|end_header_id|>\n\nAnswer in bullets.<|eot_id|>"))
        assertTrue(llama3.endsWith("<|start_header_id|>assistant<|end_header_id|>\n\n"))

        val raw = LocalPromptFormatter.formatWithinBudget(
            format = LocalPromptFormat.RAW,
            systemDirective = "Answer in bullets.",
            messages = turns,
            maxContextTokens = 2048,
        )
        assertTrue(raw.contains("System: Answer in bullets."))
        assertTrue(raw.endsWith("Assistant:"))
    }

    @Test
    fun `selectTurnsWithinBudget drops oldest pairs first and keeps system plus latest turn`() {
        val history = listOf(
            GatewayChatMessage(GatewayMessageRole.USER, "OLD_TURN_ONE " + "alpha ".repeat(40)),
            GatewayChatMessage(GatewayMessageRole.ASSISTANT, "OLD_REPLY_ONE " + "beta ".repeat(40)),
            GatewayChatMessage(GatewayMessageRole.USER, "OLD_TURN_TWO " + "gamma ".repeat(40)),
            GatewayChatMessage(GatewayMessageRole.ASSISTANT, "OLD_REPLY_TWO " + "delta ".repeat(40)),
            GatewayChatMessage(GatewayMessageRole.USER, "FINAL_QUESTION"),
        )

        val selected = LocalPromptFormatter.selectTurnsWithinBudget(
            format = LocalPromptFormat.CHAT_ML,
            systemDirective = "SYS_PINNED",
            messages = history,
            maxContextTokens = 320,
            reservedReplyTokens = 160,
            tokenCounter = { it.split(Regex("\\s+")).filter(String::isNotBlank).size },
        )

        assertEquals("SYS_PINNED", selected.effectiveSystemPrompt)
        assertEquals("FINAL_QUESTION", selected.latestUserMessage?.content)
        assertFalse(selected.initialHistory.any { it.content.contains("OLD_TURN_ONE") })
        assertFalse(selected.initialHistory.any { it.content.contains("OLD_REPLY_ONE") })
    }

    @Test
    fun `formatWithinBudget clips oversized single user turn to stay inside budget`() {
        val huge = "word ".repeat(800)
        val formatted = LocalPromptFormatter.formatWithinBudget(
            format = LocalPromptFormat.CHAT_ML,
            systemDirective = "Brief",
            messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, huge)),
            maxContextTokens = 350,
            reservedReplyTokens = 150,
            tokenCounter = { text -> text.length / 4 },
        )

        assertTrue(formatted.length / 4 <= 220)
        assertTrue(formatted.contains("Brief"))
        assertTrue(formatted.endsWith("<|im_start|>assistant\n"))
    }

    @Test
    fun `cleanModelOutput removes leaked stop tokens and hallucinated next turns`() {
        val leaked = "<|im_start|>assistant\n4 is the answer.<|im_end|>\n<|im_start|>user\nWhat next?"
        assertEquals("4 is the answer.", LocalPromptFormatter.cleanModelOutput(leaked))

        val gemmaLeaked = "Done.<end_of_turn>\n<start_of_turn>user\nhi"
        assertEquals("Done.", LocalPromptFormatter.cleanModelOutput(gemmaLeaked))

        val clean = "Regular response with emojis 🚀 and unicode café"
        assertEquals(clean, LocalPromptFormatter.cleanModelOutput(clean))
    }

    @Test
    fun `curated litertlm catalog metadata is commit pinned with realistic ram requirements`() {
        assertEquals(3, CuratedLocalModels.ALL.size)
        val shaRegex = Regex("^[0-9a-f]{64}$")
        val commitUrlRegex = Regex("^https://huggingface\\.co/litert-community/[^/]+/resolve/[0-9a-f]{40}/.+\\.litertlm$")
        CuratedLocalModels.ALL.forEach { spec ->
            assertTrue("Expected commit-pinned https:// URL for ${spec.id}: ${spec.downloadUrl}", commitUrlRegex.matches(spec.downloadUrl))
            assertTrue("Expected .litertlm extension for ${spec.id}", spec.filename.endsWith(".litertlm"))
            assertTrue("Expected 64-char sha256 for ${spec.id}", shaRegex.matches(spec.sha256))
            assertTrue("Expected positive byte size for ${spec.id}", spec.sizeBytes > 100_000_000L)
            assertTrue("Expected valid context for ${spec.id}", spec.contextLengthTokens >= 4096)
            assertTrue("Expected realistic device RAM floor (>= 3584 MB) for ${spec.id}", spec.recommendedMinDeviceRamMb >= 3584)
            assertTrue("Expected realistic estimated RAM (>= 1500 MB) for ${spec.id}", spec.estimatedRamMb >= 1500)
            assertFalse("Summary must not claim 2 GB RAM support for ${spec.id}", spec.summary.contains("2 GB"))
        }
    }
}
