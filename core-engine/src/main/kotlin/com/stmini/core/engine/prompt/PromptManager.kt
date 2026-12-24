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
    /** Activated World Info entries placed at an exact chat depth (D=0 is after the last message). */
    val worldInfoDepth: List<PromptDepthInjection> = emptyList(),
    val worldInfoAnBefore: List<String> = emptyList(),
    val worldInfoAnAfter: List<String> = emptyList(),
    val worldInfoEmBefore: List<String> = emptyList(),
    val worldInfoEmAfter: List<String> = emptyList(),
)
data class PromptDepthInjection(val depth: Int, val role: String, val content: String)
data class AssembledPrompt(val messages: List<PromptMessage>, val systemPrompt: String, val tokenCount: Int, val trimmedHistoryMessages: Int) {
    fun toLlmMessages(): List<LlmMessage> = messages.map { message ->
        LlmMessage(message.role, if (message.content is JsonPrimitive && message.content.isString) message.content.content else message.content.toString(), message.name, message.attachments)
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
        val beforeSystem = mutableListOf<PromptMessage>()
        val afterSystem = mutableListOf<PromptMessage>()
        val beforeMessages = mutableListOf<PromptMessage>()
        val afterMessages = mutableListOf<PromptMessage>()
        val injections = mutableListOf<OpenAiPrompt>()
        var afterChatHistory = false
        var chatMarkerPresent = false

        fun addSystem(body: String, identifier: String? = null) {
            if (body.isNotEmpty()) {
                val message = PromptMessage("system", JsonPrimitive(body), extra = if (identifier != null) kotlinx.serialization.json.buildJsonObject { put("identifier", JsonPrimitive(identifier)) } else kotlinx.serialization.json.JsonObject(emptyMap()))
                (if (afterChatHistory) afterSystem else beforeSystem) += message
            }
        }
        fun addMessage(message: PromptMessage) {
            (if (afterChatHistory) afterMessages else beforeMessages) += message
        }
        inputs.worldInfoAnBefore.forEach(::addSystem)
        inputs.worldInfoEmBefore.forEach(::addSystem)
        for (prompt in ordered) {
            if (prompt.injectionPosition == 1) {
                if (!prompt.marker && prompt.content.isNotEmpty()) injections += prompt
                continue
            }
            val body = inputs.values[prompt.identifier] ?: prompt.content
            if (!prompt.marker && body.isNotEmpty()) {
                if (prompt.systemPrompt && prompt.role == "system") addSystem(body, prompt.identifier.takeIf { it in setOf("newMainChat", "newChat", "groupNudge") })
                else addMessage(PromptMessage(prompt.role, JsonPrimitive(body)))
            }
            when (prompt.identifier) {
                "worldInfoBefore" -> inputs.worldInfoBefore.forEach(::addSystem)
                "worldInfoAfter" -> inputs.worldInfoAfter.forEach(::addSystem)
                "dialogueExamples" -> inputs.dialogueExamples.forEach { if (it.isNotEmpty()) addMessage(PromptMessage("system", JsonPrimitive(it))) }
                "chatHistory" -> {
                    chatMarkerPresent = true
                    afterChatHistory = true
                }
            }
            if (prompt.identifier == "scenario" && inputs.authorNote.isNotEmpty()) {
                if (inputs.authorNotePosition == 0) addSystem(inputs.authorNote)
                if (inputs.authorNotePosition == 2) {
                    val list = if (afterChatHistory) afterSystem else beforeSystem
                    list.add((list.size - 1).coerceAtLeast(0), PromptMessage("system", JsonPrimitive(inputs.authorNote)))
                }
            }
        }
        if (inputs.authorNote.isNotEmpty() && inputs.authorNotePosition in 0..2 && ordered.none { it.identifier == "scenario" }) {
            if (inputs.authorNotePosition == 0) addSystem(inputs.authorNote)
            else if (inputs.authorNotePosition == 2) beforeSystem.add(0, PromptMessage("system", JsonPrimitive(inputs.authorNote)))
        }
        if (inputs.authorNote.isNotEmpty() && inputs.authorNotePosition == 1) {
            injections += OpenAiPrompt("authorsNote", "Author's Note", inputs.authorNoteRole, inputs.authorNote, true, false, 1, inputs.authorNoteDepth, 100, false, true, kotlinx.serialization.json.JsonObject(emptyMap()))
        }
        inputs.worldInfoDepth.forEachIndexed { index, injection ->
            injections += OpenAiPrompt("worldInfoDepth:$index", "World Info", injection.role, injection.content, true, false, 1, injection.depth, 100, false, true, kotlinx.serialization.json.JsonObject(emptyMap()))
        }
        injections.sortWith(compareBy<OpenAiPrompt> { it.injectionDepth }.thenBy { it.injectionOrder })
        val history = inputs.chatHistory.toMutableList()
        val grouped = injections.groupBy { it.injectionDepth.coerceAtLeast(0) }
        var inserted = 0
        for ((depth, items) in grouped.toSortedMap()) {
            val index = (history.size - depth + inserted).coerceIn(0, history.size)
            items.forEachIndexed { offset, injection ->
                val identifier = injection.identifier.takeIf { it in setOf("newMainChat", "newChat", "groupNudge") }
                val extra = if (identifier != null) kotlinx.serialization.json.buildJsonObject { put("identifier", JsonPrimitive(identifier)) } else kotlinx.serialization.json.JsonObject(emptyMap())
                history.add(index + offset, PromptMessage(injection.role, JsonPrimitive(injection.content), extra = extra))
            }
            inserted += items.size
        }
        val beforeSystemText = beforeSystem.joinToString("\n\n") { it.content.toString().removeSurrounding("\"") }
        val afterSystemText = afterSystem.joinToString("\n\n") { it.content.toString().removeSurrounding("\"") }
        val pinnedText = (beforeSystem + afterSystem).joinToString("\n\n") { if (it.content is JsonPrimitive && it.content.isString) it.content.content else it.content.toString() } + (beforeMessages + afterMessages).joinToString("\n") { if (it.content is JsonPrimitive && it.content.isString) it.content.content else it.content.toString() }
        var keptHistory = history.toMutableList()
        fun renderedTokens(): Int = tokenCounter.count(pinnedText + keptHistory.joinToString("\n") { it.content.toString() })
        while (keptHistory.any { it in inputs.chatHistory } && renderedTokens() > budget) {
            val oldest = keptHistory.indexOfFirst { it in inputs.chatHistory }
            if (oldest < 0) break
            keptHistory.removeAt(oldest)
        }
        val messages = mutableListOf<PromptMessage>()
        if (beforeSystem.isNotEmpty()) messages += beforeSystem
        messages += beforeMessages
        messages += inputs.worldInfoAnAfter.map { PromptMessage("system", JsonPrimitive(it)) }
        messages += inputs.worldInfoEmAfter.map { PromptMessage("system", JsonPrimitive(it)) }
        if (chatMarkerPresent) messages += keptHistory
        if (afterSystem.isNotEmpty()) messages += afterSystem
        messages += afterMessages
        if (!chatMarkerPresent) messages += keptHistory
        val systemText = (beforeSystem + afterSystem).joinToString("\n\n") { it.content.toString().removeSurrounding("\"") }
        val finalTokens = tokenCounter.count(messages.joinToString("\n") { if (it.content is JsonPrimitive) it.content.content else it.content.toString() })
        return AssembledPrompt(messages, systemText, finalTokens, inputs.chatHistory.size - keptHistory.count { it in inputs.chatHistory })
    }
}
