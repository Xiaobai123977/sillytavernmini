package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.*

enum class MvuLifecycle { COMMAND_PARSED, BEFORE_MESSAGE_UPDATE, SWIPE_DELETED }
data class MvuCommand(val operation: String, val path: String, val value: JsonElement? = null, val source: String = "")
data class MvuApplyResult(val variables: RawJsonDocument, val snapshot: ChatSessionSnapshot? = null, val commands: List<MvuCommand> = emptyList())
data class MvuBeforeMessageUpdate(val messageId: MessageId, val swipeId: Int, val oldVariables: RawJsonDocument, val newVariables: RawJsonDocument)
data class MvuSwipeDeletion(val chatId: ChatId, val messageId: MessageId, val swipeIndex: Int, val previousSwipeCount: Int, val remainingSwipeCount: Int = (previousSwipeCount - 1).coerceAtLeast(0))

/** A small, deterministic implementation of the MVU command subset used by Tavern Helper cards. */
object MvuService {
    private val listeners = linkedMapOf<MvuLifecycle, MutableList<suspend (Any) -> Unit>>()

    fun on(lifecycle: MvuLifecycle, listener: suspend (Any) -> Unit): () -> Unit {
        val list = listeners.getOrPut(lifecycle) { mutableListOf() }
        list += listener
        return { list.remove(listener) }
    }

    fun addListener(lifecycle: MvuLifecycle, listener: suspend (Any) -> Unit): () -> Unit = on(lifecycle, listener)

    fun parseCommands(message: String): List<MvuCommand> {
        val commands = mutableListOf<MvuCommand>()
        val initStart = Regex("\\[initvar\\]", RegexOption.IGNORE_CASE).find(message)?.range?.last?.plus(1)
        val initObject = initStart?.let { extractJsonObject(message, it) }
        if (initObject != null) {
            val markerStart = initStart
            commands += MvuCommand("initvar", "", parseLooseJson(initObject), message.substring(markerStart, markerStart + initObject.length).trim())
        }
        val pattern = Regex("_\\.(set|insert|remove|unset|assign|add)\\s*\\(", RegexOption.IGNORE_CASE)
        var searchFrom = 0
        while (true) {
            val match = pattern.find(message, searchFrom) ?: break
            val open = match.range.last
            val close = matchingParen(message, open)
            if (close < 0) throw IllegalArgumentException("Unclosed MVU command")
            val args = splitArguments(message.substring(open + 1, close))
            val operation = match.groupValues[1].lowercase()
            val path = args.firstOrNull()?.trim()?.removeSurrounding("'", "'")?.removeSurrounding("\"", "\"") ?: ""
            val value = when {
                operation == "remove" || operation == "unset" -> null
                args.size < 2 -> JsonNull
                else -> parseLooseJson(args[1].trim())
            }
            commands += MvuCommand(operation, path, value, message.substring(match.range.first, close + 1))
            searchFrom = close + 1
        }
        return commands
    }

    suspend fun applyToData(old: RawJsonDocument, message: String): DomainResult<MvuApplyResult> {
        val commands = try {
            parseCommands(message)
        } catch (error: IllegalArgumentException) {
            return DomainResult.Err(DomainError.Validation("invalid_mvu_command", error.message ?: "Invalid MVU command"))
        }
        val init = commands.firstOrNull { it.operation == "initvar" }?.value
        var current = if (init != null && old.root == JsonObject(emptyMap())) RawJsonDocument.of(init) else old
        return try {
            for (command in commands) {
                if (command.operation == "initvar") continue
                val path = pathParts(command.path)
                current = when (command.operation) {
                    "set", "assign" -> RawJsonDocument.of(setJsonPath(current.root, path, command.value ?: JsonNull))
                    "insert" -> {
                        val lookup = lookupJsonPath(current.root, path)
                        RawJsonDocument.of(setJsonPath(current.root, path, if (!lookup.found) command.value ?: JsonNull else deepMerge(lookup.value ?: JsonNull, command.value ?: JsonNull)))
                    }
                    "remove", "unset" -> RawJsonDocument.of(removeJsonPath(current.root, path))
                    "add" -> {
                        val oldNumber = getJsonPath(current.root, path)?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val addNumber = command.value?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val sum = oldNumber + addNumber
                        val value = if (sum % 1.0 == 0.0) JsonPrimitive(sum.toLong()) else JsonPrimitive(sum)
                        RawJsonDocument.of(setJsonPath(current.root, path, value))
                    }
                    else -> return DomainResult.Err(DomainError.Validation("unsupported_mvu_operation", "Unsupported MVU operation: ${command.operation}"))
                }
            }
            val applied = MvuApplyResult(current, commands = commands)
            listeners[MvuLifecycle.COMMAND_PARSED].orEmpty().toList().forEach { it(applied) }
            DomainResult.Ok(applied)
        } catch (error: IllegalArgumentException) {
            DomainResult.Err(DomainError.Validation("invalid_mvu_path", error.message ?: "Invalid MVU path"))
        }
    }

    suspend fun applyMessageUpdate(
        chatId: ChatId,
        chatMessages: TavernChatMessageService,
        messageId: MessageId,
        message: String,
        expectedRevision: Long? = null,
        swipeId: Int? = null,
    ): DomainResult<MvuApplyResult> {
        val snapshot = when (val result = chatMessages.snapshot(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val index = snapshot.messages.indexOfFirst { it.id == messageId }.takeIf { it >= 0 }
            ?: messageId.value.toIntOrNull()?.let { if (it < 0) snapshot.messages.size + it else it }
        if (index == null || index !in snapshot.messages.indices) return DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val existing = snapshot.messages[index]
        val selectedSwipe = (swipeId ?: existing.activeSwipeIndex).coerceIn(0, existing.swipes.lastIndex)
        val old = existing.swipesData[selectedSwipe]
        val applied = when (val result = applyToData(old, message)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val before = MvuBeforeMessageUpdate(existing.id, selectedSwipe, old, applied.variables)
        listeners[MvuLifecycle.BEFORE_MESSAGE_UPDATE].orEmpty().toList().forEach { it(before) }
        val data = existing.swipesData.toMutableList().also { it[selectedSwipe] = applied.variables }
        val saved = chatMessages.setChatMessages(
            chatId, listOf(ChatMessagePatch.of(existing.id, swipeId = selectedSwipe, swipesData = data)),
            expectedRevision = expectedRevision ?: snapshot.summary.revision,
        )
        return when (saved) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> DomainResult.Ok(applied.copy(snapshot = saved.value))
        }
    }

    /**
     * Notifies MVU listeners that a swipe slot was removed. MVU message data lives in
     * ChatMessage.swipesData and is shifted by withoutSwipe; listeners use this hook to
     * drop any mirrored per-swipe indexes.
     */
    suspend fun onSwipeDeleted(
        chatId: ChatId,
        messageId: MessageId,
        swipeIndex: Int,
        previousSwipeCount: Int,
    ): DomainResult<Int> {
        if (previousSwipeCount <= 0 || swipeIndex !in 0 until previousSwipeCount) {
            return DomainResult.Err(DomainError.Validation("invalid_swipe_index", "Swipe index is out of range"))
        }
        val deletion = MvuSwipeDeletion(chatId, messageId, swipeIndex, previousSwipeCount)
        listeners[MvuLifecycle.SWIPE_DELETED].orEmpty().toList().forEach { it(deletion) }
        return DomainResult.Ok(previousSwipeCount - 1)
    }

    fun extractInitVariables(card: RawJsonDocument): RawJsonDocument? {
        val root = card.root as? JsonObject ?: return null
        val data = root["data"] as? JsonObject ?: root
        val book = data["character_book"] as? JsonObject ?: return null
        val entries = book["entries"] as? JsonArray ?: return null
        return entries.asSequence()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it["comment"]?.jsonPrimitive?.contentOrNull?.startsWith("[initvar]", true) == true }
            ?.get("content")?.jsonPrimitive?.contentOrNull
            ?.let { content -> extractJsonObject(content, 0) ?: content }
            ?.let(::parseLooseJson)
            ?.let(RawJsonDocument::of)
    }

    private fun extractJsonObject(text: String, startAt: Int): String? {
        val open = text.indexOf('{', startAt)
        if (open < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (index in open until text.length) {
            val char = text[index]
            if (inString) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '"') inString = false
            } else when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(open, index + 1)
                }
            }
        }
        return null
    }

    private fun matchingParen(text: String, open: Int): Int {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (index in open until text.length) {
            val char = text[index]
            if (quote != null) {
                if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == quote) quote = null
            } else if (char == '\'' || char == '"') quote = char
            else if (char == '(') depth++
            else if (char == ')' && --depth == 0) return index
        }
        return -1
    }

    private fun splitArguments(text: String): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        var depth = 0
        var quote: Char? = null
        var escaped = false
        text.forEachIndexed { index, char ->
            if (quote != null) {
                if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == quote) quote = null
            } else if (char == '\'' || char == '"') quote = char
            else if (char in "[{(") depth++
            else if (char in ")]}") depth--
            else if (char == ',' && depth == 0) {
                result += text.substring(start, index)
                start = index + 1
            }
        }
        result += text.substring(start)
        return result
    }
}
