package com.stmini.core.engine.chat

import com.stmini.core.model.ChatSessionSnapshot
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

enum class FloorRoleFilter { ALL, USER, ASSISTANT, SYSTEM }

data class FloorDirectoryEntry(
    val floorNumber: Int,
    val messageId: String,
    val messageIndex: Int = floorNumber - 1,
    val role: String,
    val speakerName: String,
    val previewText: String,
    val swipeCount: Int,
    val activeSwipeIndex: Int,
    val isBookmarked: Boolean,
    val hasHtmlCard: Boolean,
    val timestampEpochMs: Long,
)

data class ChatStatistics(
    val totalMessages: Int,
    val userMessages: Int,
    val assistantMessages: Int,
    val systemMessages: Int,
    val totalCharacters: Int,
    val estimatedTokens: Int,
    val totalSwipes: Int,
    val bookmarkedCount: Int,
    val avgAssistantChars: Int,
    val firstMessageEpochMs: Long,
    val lastMessageEpochMs: Long,
)

data class ChatBookmark(
    val id: String,
    val messageId: String,
    val title: String,
    val note: String = "",
    val createdAtEpochMs: Long = 0L,
)

/**
 * Pure-JVM helpers for floor directory, chat statistics and lossless chat metadata
 * (`stmini_pinned`, `stmini_bookmarked_message_ids`, `stmini_chat_bookmarks`).
 */
object ChatProductivityHelpers {
    const val KEY_PINNED: String = "stmini_pinned"
    const val KEY_BOOKMARKED_IDS: String = "stmini_bookmarked_message_ids"
    const val KEY_BOOKMARKS: String = "stmini_chat_bookmarks"
    private const val MAX_BOOKMARKS = 1000
    private const val MAX_PREVIEW_CHARS = 160

    fun floorDirectory(
        snapshot: ChatSessionSnapshot,
        keyword: String = "",
        role: FloorRoleFilter = FloorRoleFilter.ALL,
        bookmarkedOnly: Boolean = false,
        roleString: String? = null,
    ): List<FloorDirectoryEntry> {
        val bookmarked = bookmarkedMessageIds(snapshot.chatMetadata)
        val q = keyword.trim().lowercase()
        val roleFilter = roleString?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "all" }
        val result = ArrayList<FloorDirectoryEntry>()
        snapshot.messages.forEachIndexed { index, message ->
            val floor = index + 1
            val isBookmarked = message.id.value in bookmarked
            if (bookmarkedOnly && !isBookmarked) return@forEachIndexed
            if (!matchesRole(message.role, message.isSystem, role, roleFilter)) return@forEachIndexed
            val text = message.text
            if (q.isNotEmpty() && !text.lowercase().contains(q) && !message.speakerName.lowercase().contains(q) && !floor.toString().contains(q)) {
                return@forEachIndexed
            }
            result += FloorDirectoryEntry(
                floorNumber = floor,
                messageId = message.id.value,
                messageIndex = index,
                role = message.role,
                speakerName = message.speakerName,
                previewText = truncatePreview(text),
                swipeCount = message.swipes.size,
                activeSwipeIndex = message.activeSwipeIndex,
                isBookmarked = isBookmarked,
                hasHtmlCard = hasHtmlCard(text),
                timestampEpochMs = message.createdAtEpochMs,
            )
        }
        return result
    }

    fun statistics(snapshot: ChatSessionSnapshot): ChatStatistics {
        var user = 0
        var assistant = 0
        var system = 0
        var chars = 0
        var tokens = 0
        var swipes = 0
        var assistantChars = 0L
        val bookmarked = bookmarkedMessageIds(snapshot.chatMetadata)
        var bookmarkCount = 0
        for (m in snapshot.messages) {
            when {
                m.role.equals("system", true) || m.isSystem -> system++
                m.role.equals("user", true) -> user++
                m.role.equals("assistant", true) -> assistant++
                else -> system++
            }
            val len = m.text.length
            chars += len
            tokens += estimateTokens(m.text)
            swipes += m.swipes.size.coerceAtLeast(1)
            if (m.role.equals("assistant", true) && !m.isSystem) assistantChars += len
            if (m.id.value in bookmarked) bookmarkCount++
        }
        val total = snapshot.messages.size
        return ChatStatistics(
            totalMessages = total,
            userMessages = user,
            assistantMessages = assistant,
            systemMessages = system,
            totalCharacters = chars,
            estimatedTokens = tokens,
            totalSwipes = swipes,
            bookmarkedCount = bookmarkCount,
            avgAssistantChars = if (assistant > 0) (assistantChars / assistant).toInt() else 0,
            firstMessageEpochMs = snapshot.messages.firstOrNull()?.createdAtEpochMs ?: 0L,
            lastMessageEpochMs = snapshot.messages.lastOrNull()?.createdAtEpochMs ?: 0L,
        )
    }

    fun isPinned(metadata: RawJsonDocument): Boolean =
        (readMetaElement(metadata, KEY_PINNED) as? JsonPrimitive)?.booleanOrNull ?: false

    fun withPinned(metadata: RawJsonDocument, pinned: Boolean): RawJsonDocument =
        writeMetaElement(metadata, KEY_PINNED, JsonPrimitive(pinned))

    fun bookmarkedMessageIds(metadata: RawJsonDocument): Set<String> {
        val arr = readMetaElement(metadata, KEY_BOOKMARKED_IDS) as? JsonArray ?: return emptySet()
        return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }.toSet()
    }

    fun withBookmarkedMessageIds(metadata: RawJsonDocument, ids: Set<String>): RawJsonDocument {
        val cleaned = ids.filter { it.isNotBlank() }.distinct().sorted().take(MAX_BOOKMARKS)
        val value: JsonElement = if (cleaned.isEmpty()) JsonNull else JsonArray(cleaned.map(::JsonPrimitive))
        return writeMetaElement(metadata, KEY_BOOKMARKED_IDS, value)
    }

    fun withToggledBookmark(metadata: RawJsonDocument, messageId: String): RawJsonDocument {
        val current = bookmarkedMessageIds(metadata).toMutableSet()
        if (!current.add(messageId)) current.remove(messageId)
        return withBookmarkedMessageIds(metadata, current)
    }

    fun bookmarks(metadata: RawJsonDocument): List<ChatBookmark> {
        val arr = readMetaElement(metadata, KEY_BOOKMARKS) as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val messageId = (obj["messageId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (id.isBlank() || messageId.isBlank()) return@mapNotNull null
            ChatBookmark(
                id = id,
                messageId = messageId,
                title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                note = (obj["note"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                createdAtEpochMs = (obj["createdAtEpochMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
            )
        }.take(MAX_BOOKMARKS)
    }

    fun withBookmarks(metadata: RawJsonDocument, bookmarks: List<ChatBookmark>): RawJsonDocument {
        val arr = JsonArray(bookmarks.filter { it.id.isNotBlank() && it.messageId.isNotBlank() }.take(MAX_BOOKMARKS).map { b ->
            buildJsonObject {
                put("id", b.id)
                put("messageId", b.messageId)
                put("title", b.title)
                put("note", b.note)
                put("createdAtEpochMs", b.createdAtEpochMs)
            }
        })
        return writeMetaElement(metadata, KEY_BOOKMARKS, arr)
    }

    /** Adds or replaces a bookmark and marks the message id bookmarked, preserving all other metadata keys. */
    fun withAddedBookmark(metadata: RawJsonDocument, bookmark: ChatBookmark): RawJsonDocument {
        val next = bookmarks(metadata).filterNot { it.id == bookmark.id } + bookmark
        val withList = withBookmarks(metadata, next)
        return withBookmarkedMessageIds(withList, bookmarkedMessageIds(metadata) + bookmark.messageId)
    }

    fun withRemovedBookmark(metadata: RawJsonDocument, bookmarkId: String): RawJsonDocument =
        withBookmarks(metadata, bookmarks(metadata).filterNot { it.id == bookmarkId })

    /** Estimates tokens without Android dependencies: CJK ~1 token/char, Latin ~4 chars/token. */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var nonAscii = 0
        var ascii = 0
        for (ch in text) {
            if (ch.code > 127) nonAscii++ else ascii++
        }
        return nonAscii + (ascii + 3) / 4
    }

    fun truncatePreview(text: String, maxChars: Int = MAX_PREVIEW_CHARS): String {
        val compact = text.replace(Regex("\\s+"), " ").trim()
        return if (compact.length <= maxChars) compact else compact.take(maxChars)
    }

    private fun hasHtmlCard(text: String): Boolean {
        val lower = text.lowercase()
        return "<div" in lower || "<section" in lower || "<article" in lower || "<style" in lower || "<html" in lower
    }

    private fun matchesRole(role: String, isSystem: Boolean, filter: FloorRoleFilter, roleString: String?): Boolean {
        val r = role.trim().lowercase()
        if (roleString != null) {
            return if (roleString == "system") r == "system" || isSystem else r == roleString
        }
        return when (filter) {
            FloorRoleFilter.ALL -> true
            FloorRoleFilter.USER -> r == "user" && !isSystem
            FloorRoleFilter.ASSISTANT -> r == "assistant" && !isSystem
            FloorRoleFilter.SYSTEM -> r == "system" || isSystem
        }
    }

    private fun readMetaElement(raw: RawJsonDocument, key: String): JsonElement? {
        val root = raw.root as? JsonObject ?: return null
        val wrapper = root["chat_metadata"] as? JsonObject
        return wrapper?.get(key) ?: root[key]
    }

    /** Mirrors ChatFacadeImpl.updateMetadataValue: preserves wrapper and every unknown key. */
    private fun writeMetaElement(raw: RawJsonDocument, key: String, value: JsonElement): RawJsonDocument {
        val root = raw.root as? JsonObject ?: JsonObject(emptyMap())
        val wrapper = root["chat_metadata"] as? JsonObject
        val nextRoot = LinkedHashMap<String, JsonElement>(root)
        if (wrapper != null) {
            val meta = LinkedHashMap<String, JsonElement>(wrapper)
            meta[key] = value
            nextRoot["chat_metadata"] = JsonObject(meta)
        } else {
            nextRoot[key] = value
        }
        return RawJsonDocument.fromJsonObject(JsonObject(nextRoot))
    }
}
