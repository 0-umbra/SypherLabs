package labs.sypher.app.domain.local

import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.LocalPromptFormat
import kotlin.math.ceil

data class BudgetedLocalConversation(
    val effectiveSystemPrompt: String,
    val initialHistory: List<GatewayChatMessage>,
    val latestUserMessage: GatewayChatMessage?,
)

object LocalPromptFormatter {

    const val DEFAULT_ON_DEVICE_SYSTEM_PROMPT =
        "You are a helpful, concise AI assistant running privately on-device."

    private val STOP_MARKERS = listOf(
        "<|im_end|>",
        "<|endoftext|>",
        "<end_of_turn>",
        "<|eot_id|>",
        "<|end_of_text|>",
        "[eod]",
    )

    private val LEADING_TURN_ARTIFACTS = listOf(
        "<|im_start|>assistant\n",
        "<|im_start|>assistant",
        "<start_of_turn>model\n",
        "<start_of_turn>model",
        "<|start_header_id|>assistant<|end_header_id|>\n\n",
    )

    fun approximateTokenCount(text: String): Int {
        if (text.isEmpty()) return 0
        return ceil(text.length / 3.5).toInt().coerceAtLeast(1)
    }

    fun selectTurnsWithinBudget(
        format: LocalPromptFormat,
        systemDirective: String?,
        messages: List<GatewayChatMessage>,
        maxContextTokens: Int,
        reservedReplyTokens: Int = (maxContextTokens / 3).coerceIn(192, 1024),
        tokenCounter: (String) -> Int = ::approximateTokenCount,
    ): BudgetedLocalConversation {
        val systemParts = buildList {
            systemDirective?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            messages.filter { it.role == GatewayMessageRole.SYSTEM }
                .map { it.content.trim() }
                .filter { it.isNotEmpty() }
                .forEach { part -> if (part !in this) add(part) }
        }
        val effectiveSystem = if (systemParts.isEmpty()) {
            DEFAULT_ON_DEVICE_SYSTEM_PROMPT
        } else {
            systemParts.joinToString("\n\n")
        }

        val conversationalTurns = messages.filter {
            it.role == GatewayMessageRole.USER || it.role == GatewayMessageRole.ASSISTANT
        }
        if (conversationalTurns.isEmpty()) {
            return BudgetedLocalConversation(
                effectiveSystemPrompt = effectiveSystem,
                initialHistory = emptyList(),
                latestUserMessage = null,
            )
        }

        val promptTokenBudget = (maxContextTokens - reservedReplyTokens).coerceAtLeast(128)
        var kept = conversationalTurns

        while (kept.size > 1) {
            val rendered = render(format, effectiveSystem, kept)
            if (tokenCounter(rendered) <= promptTokenBudget) {
                return BudgetedLocalConversation(
                    effectiveSystemPrompt = effectiveSystem,
                    initialHistory = kept.dropLast(1),
                    latestUserMessage = kept.last(),
                )
            }
            kept = if (kept.size > 2 &&
                kept[0].role == GatewayMessageRole.USER &&
                kept[1].role == GatewayMessageRole.ASSISTANT
            ) {
                kept.drop(2)
            } else {
                kept.drop(1)
            }
        }

        var lastTurn = kept.single()
        var rendered = render(format, effectiveSystem, listOf(lastTurn))
        if (tokenCounter(rendered) > promptTokenBudget && lastTurn.content.length > 160) {
            var targetChars = (lastTurn.content.length * 0.7).toInt().coerceAtLeast(128)
            while (targetChars >= 128) {
                val clipped = lastTurn.content.take(targetChars).trimEnd() + "..."
                val clippedTurn = lastTurn.copy(content = clipped)
                val candidate = render(format, effectiveSystem, listOf(clippedTurn))
                rendered = candidate
                lastTurn = clippedTurn
                if (tokenCounter(candidate) <= promptTokenBudget || targetChars == 128) {
                    break
                }
                targetChars = (targetChars * 0.7).toInt().coerceAtLeast(128)
            }
        }

        return BudgetedLocalConversation(
            effectiveSystemPrompt = effectiveSystem,
            initialHistory = emptyList(),
            latestUserMessage = lastTurn,
        )
    }

    fun formatWithinBudget(
        format: LocalPromptFormat,
        systemDirective: String?,
        messages: List<GatewayChatMessage>,
        maxContextTokens: Int,
        reservedReplyTokens: Int = (maxContextTokens / 3).coerceIn(192, 1024),
        tokenCounter: (String) -> Int = ::approximateTokenCount,
    ): String {
        val selected = selectTurnsWithinBudget(
            format = format,
            systemDirective = systemDirective,
            messages = messages,
            maxContextTokens = maxContextTokens,
            reservedReplyTokens = reservedReplyTokens,
            tokenCounter = tokenCounter,
        )
        val turns = buildList {
            addAll(selected.initialHistory)
            selected.latestUserMessage?.let { add(it) }
        }
        return render(format, selected.effectiveSystemPrompt, turns)
    }

    fun render(
        format: LocalPromptFormat,
        systemPrompt: String,
        turns: List<GatewayChatMessage>,
    ): String = when (format) {
        LocalPromptFormat.CHAT_ML -> buildString {
            if (systemPrompt.isNotBlank()) {
                append("<|im_start|>system\n")
                append(systemPrompt)
                append("<|im_end|>\n")
            }
            turns.forEach { msg ->
                val role = if (msg.role == GatewayMessageRole.ASSISTANT) "assistant" else "user"
                append("<|im_start|>").append(role).append('\n')
                append(msg.content)
                append("<|im_end|>\n")
            }
            append("<|im_start|>assistant\n")
        }

        LocalPromptFormat.GEMMA -> buildString {
            val safeTurns = if (turns.isEmpty()) {
                listOf(GatewayChatMessage(GatewayMessageRole.USER, systemPrompt))
            } else {
                turns
            }
            safeTurns.forEachIndexed { idx, msg ->
                val role = if (msg.role == GatewayMessageRole.ASSISTANT) "model" else "user"
                append("<start_of_turn>").append(role).append('\n')
                if (idx == 0 && msg.role == GatewayMessageRole.USER && systemPrompt.isNotBlank()) {
                    append(systemPrompt).append("\n\n")
                }
                append(msg.content)
                append("<end_of_turn>\n")
            }
            append("<start_of_turn>model\n")
        }

        LocalPromptFormat.LLAMA3 -> buildString {
            if (systemPrompt.isNotBlank()) {
                append("<|start_header_id|>system<|end_header_id|>\n\n")
                append(systemPrompt)
                append("<|eot_id|>")
            }
            turns.forEach { msg ->
                val role = if (msg.role == GatewayMessageRole.ASSISTANT) "assistant" else "user"
                append("<|start_header_id|>").append(role).append("<|end_header_id|>\n\n")
                append(msg.content)
                append("<|eot_id|>")
            }
            append("<|start_header_id|>assistant<|end_header_id|>\n\n")
        }

        LocalPromptFormat.RAW -> buildString {
            if (systemPrompt.isNotBlank()) {
                append("System: ").append(systemPrompt).append("\n\n")
            }
            turns.forEach { msg ->
                val role = if (msg.role == GatewayMessageRole.ASSISTANT) "Assistant" else "User"
                append(role).append(": ").append(msg.content).append('\n')
            }
            append("Assistant:")
        }
    }

    fun cleanModelOutput(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = raw
        for (prefix in LEADING_TURN_ARTIFACTS) {
            if (text.startsWith(prefix)) {
                text = text.removePrefix(prefix)
            }
        }
        var earliestStop = text.length
        for (stop in STOP_MARKERS) {
            val idx = text.indexOf(stop)
            if (idx in 0 until earliestStop) {
                earliestStop = idx
            }
        }
        val startLeakIdx = text.indexOf("<|im_start|>")
        if (startLeakIdx in 0 until earliestStop) {
            earliestStop = startLeakIdx
        }
        return text.substring(0, earliestStop).trim()
    }
}
