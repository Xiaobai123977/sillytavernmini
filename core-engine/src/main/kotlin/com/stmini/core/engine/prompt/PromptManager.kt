package com.stmini.core.engine.prompt

import com.stmini.core.model.LlmMessage
import kotlinx.serialization.json.JsonPrimitive

fun interface TokenCounter { fun count(text: String): Int }

data class PromptInputs(
    val values: Map<String, String> = emptyMap(),
    val chatHistory: List<PromptMessage> = emptyList(),
    val worldInfoBefore: List<String> = emptyList(),
    val worldInfoAfter: List<String> = emptyList(),
    val dialogueExamples: List<String> = emptyList(),
    val authorNote: String = "",
    /** SillyTavern Author's Note positions 0=after scenario, 1=in-chat, 2=before scenario. */
    val authorNotePosition: Int = 1,
    val authorNoteDepth: Int = 4,
    val authorNoteRole: String = "system",
)
data class AssembledPrompt(val messages: List<PromptMessage>, val systemPrompt: String, val tokenCount: Int, val trimmedHistoryMessages: Int) {
    fun toLlmMessages(): List<LlmMessage> = messages.map { message ->
        LlmMessage(message.role, if (message.content is JsonPrimitive && message.content.isString) message.content.content else message.content.toString(), message.name)
    }
}

/** Ordered assembler for SillyTavern's Chat Completion PromptManager. */
class PromptManager(private val tokenCounter: TokenCounter = TokenCounter { if (it.isBlank()) 0 else it.trim().split(Regex("\\s+")).size }) {
    fun assemble(preset: OpenAiPreset, inputs: PromptInputs = PromptInputs(), maxContext: Int = Int.MAX_VALUE,
                 maxResponse: Int = 0): AssembledPrompt {
        val budget = (maxContext - maxResponse).coerceAtLeast(0)
        val byId = preset.prompts.associateBy { it.identifier }
        val order = if (preset.promptOrder.isNotEmpty()) preset.promptOrder else preset.prompts.map { OpenAiPromptOrderEntry(it.identifier, it.enabled) }
        val ordered = order.mapNotNull { entry -> byId[entry.identifier]?.takeIf { entry.enabled } }
        val systemParts = mutableListOf<String>()
        val leadingMessages = mutableListOf<PromptMessage>()
        val inChat = mutableListOf<OpenAiPrompt>()
        var chatMarkerPresent = false
        for (prompt in ordered) {
            if (prompt.injectionPosition == 1) {
                if (!prompt.marker && prompt.content.isNotEmpty()) inChat += prompt
                continue
            }
            val supplied = inputs.values[prompt.identifier]
            val body = supplied ?: prompt.content
            if (!prompt.marker && body.isNotEmpty()) {
                if (prompt.systemPrompt && prompt.role == "system") systemParts += body
                else leadingMessages += PromptMessage(prompt.role, JsonPrimitive(body))
            }
            when (prompt.identifier) {
                "worldInfoBefore" -> inputs.worldInfoBefore.forEach { if (it.isNotEmpty()) systemParts.add((systemParts.size - 1).coerceAtLeast(0), it) }
                "worldInfoAfter" -> inputs.worldInfoAfter.forEach { if (it.isNotEmpty()) systemParts += it }
                "dialogueExamples" -> inputs.dialogueExamples.forEach { if (it.isNotEmpty()) leadingMessages += PromptMessage("system", JsonPrimitive(it)) }
                "chatHistory" -> chatMarkerPresent = true
            }
            if (prompt.identifier == "scenario" && inputs.authorNote.isNotEmpty() && inputs.authorNotePosition == 0) systemParts += inputs.authorNote
            if (prompt.identifier == "scenario" && inputs.authorNote.isNotEmpty() && inputs.authorNotePosition == 2) systemParts.add((systemParts.size - 1).coerceAtLeast(0), inputs.authorNote)
        }
        if (inputs.authorNote.isNotEmpty() && inputs.authorNotePosition in 0..2 && ordered.none { it.identifier == "scenario" }) {
            if (inputs.authorNotePosition == 1) Unit else if (inputs.authorNotePosition == 0) systemParts += inputs.authorNote else systemParts.add(0, inputs.authorNote)
        }
        if (!chatMarkerPresent) {
            // Presets may omit the marker. Explicit chat input still remains available to the caller.
        }
        if (inputs.authorNote.isNotEmpty() && inputs.authorNotePosition == 1) {
            inChat += OpenAiPrompt("authorsNote", "Author's Note", inputs.authorNoteRole, inputs.authorNote, true, false, 1, inputs.authorNoteDepth, 100, false, true, kotlinx.serialization.json.JsonObject(emptyMap()))
        }
        inChat.sortWith(compareBy<OpenAiPrompt> { it.injectionDepth }.thenBy { it.injectionOrder })
        val historyWithInjections = inputs.chatHistory.toMutableList()
        val grouped = inChat.groupBy { it.injectionDepth.coerceAtLeast(0) }
        var inserted = 0
        for ((depth, injections) in grouped.toSortedMap()) {
            val index = (inputs.chatHistory.size - depth + inserted).coerceIn(0, historyWithInjections.size)
            injections.forEachIndexed { offset, injection -> historyWithInjections.add(index + offset, PromptMessage(injection.role, JsonPrimitive(injection.content))) }
            inserted += injections.size
        }
        val pinnedText = systemParts.joinToString("\n\n") + leadingMessages.joinToString("\n") { it.content.toString() }
        var keptHistory = historyWithInjections.toMutableList()
        fun renderedTokens(): Int = tokenCounter.count(pinnedText + keptHistory.joinToString("\n") { it.content.toString() })
        while (keptHistory.any { it in inputs.chatHistory } && renderedTokens() > budget) {
            val oldest = keptHistory.indexOfFirst { it in inputs.chatHistory }
            if (oldest < 0) break
            keptHistory.removeAt(oldest)
        }
        val messages = mutableListOf<PromptMessage>()
        if (systemParts.isNotEmpty()) messages += PromptMessage("system", JsonPrimitive(systemParts.joinToString("\n\n")))
        messages += leadingMessages
        messages += keptHistory
        val finalTokens = tokenCounter.count(messages.joinToString("\n") { if (it.content is JsonPrimitive) it.content.content else it.content.toString() })
        return AssembledPrompt(messages, systemParts.joinToString("\n\n"), finalTokens, inputs.chatHistory.size - keptHistory.count { it in inputs.chatHistory })
    }
}
