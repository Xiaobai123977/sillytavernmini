package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.JsonObject
import kotlin.math.max

/** The JSON-shaped message returned by Tavern Helper's chat_message API. */
data class TavernChatMessage(
    val messageId: Int,
    val id: MessageId,
    val name: String,
    val role: String,
    val isHidden: Boolean,
    val message: String,
    val data: RawJsonDocument,
    val extra: RawJsonDocument,
    val swipeId: Int,
    val swipes: List<String>,
    val swipesData: List<RawJsonDocument>,
    val swipesInfo: List<RawJsonDocument>,
)

data class TavernChatMessageCreate(
    val role: String,
    val message: String,
    val name: String? = null,
    val isHidden: Boolean = false,
    val data: RawJsonDocument = RawJsonDocument.empty(),
    val extra: RawJsonDocument = RawJsonDocument.empty(),
)

class TavernChatMessageService(private val repository: ChatRepository) {
    suspend fun snapshot(chatId: ChatId): DomainResult<ChatSessionSnapshot> = repository.get(chatId)

    suspend fun getChatMessages(chatId: ChatId, range: Int, includeSwipes: Boolean = false): DomainResult<List<TavernChatMessage>> =
        getChatMessages(chatId, range.toString(), includeSwipes)

    suspend fun getChatMessages(chatId: ChatId, range: String, includeSwipes: Boolean = false): DomainResult<List<TavernChatMessage>> {
        val snapshot = when (val result = repository.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val bounds = parseRange(range, snapshot.messages.size) ?: return DomainResult.Ok(emptyList())
        return DomainResult.Ok((bounds.first..bounds.second).mapNotNull { index ->
            snapshot.messages.getOrNull(index)?.toTavern(index, includeSwipes)
        })
    }

    suspend fun setChatMessages(
        chatId: ChatId,
        patches: List<ChatMessagePatch>,
        refreshMode: ChatMessageRefreshMode = ChatMessageRefreshMode.AFFECTED,
        expectedRevision: Long? = null,
    ): DomainResult<ChatSessionSnapshot> {
        if (patches.isEmpty()) return repository.get(chatId)
        val current = when (val result = repository.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val merged = mergePatches(patches)
        val messages = current.messages.toMutableList()
        for (patch in merged) {
            val index = resolveMessageIndex(messages, patch.messageId) ?: continue
            val result = applyPatch(messages[index], patch)
            if (result is DomainResult.Err) return result
            messages[index] = (result as DomainResult.Ok).value
        }
        val next = ChatSessionSnapshot.of(current.summary.copy(
            messageCount = messages.size,
            revision = current.summary.revision + 1,
        ), messages, current.activePersonaId, current.boundWorldbookIds, current.integritySlug, current.chatMetadata)
        // refreshMode is intentionally carried at the protocol boundary. Persistence is one strict save.
        @Suppress("UNUSED_VARIABLE") val ignoredRefreshMode = refreshMode
        return repository.save(next, expectedRevision ?: current.summary.revision)
    }

    suspend fun setChatMessages(
        chatId: ChatId,
        patches: List<ChatMessagePatch>,
        expectedRevision: Long,
        refreshMode: ChatMessageRefreshMode = ChatMessageRefreshMode.AFFECTED,
    ): DomainResult<ChatSessionSnapshot> = setChatMessages(chatId, patches, refreshMode, expectedRevision)

    suspend fun createChatMessages(
        chatId: ChatId,
        messagesToCreate: List<TavernChatMessageCreate>,
        insertBefore: Int? = null,
        expectedRevision: Long? = null,
    ): DomainResult<ChatSessionSnapshot> {
        if (messagesToCreate.isEmpty()) return repository.get(chatId)
        val current = when (val result = repository.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val destination = (insertBefore ?: current.messages.size).let { it.coerceIn(0, current.messages.size) }
        val result = current.messages.toMutableList()
        val created = messagesToCreate.mapIndexed { offset, input ->
            val id = newMessageId(result, current.summary.revision, offset)
            val role = input.role.lowercase()
            val hidden = input.isHidden
            val name = input.name ?: when (role) {
                "system" -> "system"
                "user" -> "user"
                else -> "assistant"
            }
            val info = listOf(input.extra)
            ChatMessage.of(id, role, name, null, input.message, listOf(input.message), 0, role == "system", System.currentTimeMillis(), input.extra, listOf(input.data), info, input.isHidden)
        }
        result.addAll(destination, created)
        val next = current.withMessages(result)
        return repository.save(next, expectedRevision ?: current.summary.revision)
    }

    suspend fun deleteChatMessages(
        chatId: ChatId,
        messageIds: List<Int>,
        expectedRevision: Long? = null,
    ): DomainResult<ChatSessionSnapshot> {
        if (messageIds.isEmpty()) return repository.get(chatId)
        val current = when (val result = repository.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val indices = messageIds.mapNotNull { normalizeIndex(it, current.messages.size) }.toSet()
        if (indices.isEmpty()) return DomainResult.Ok(current)
        val remaining = current.messages.filterIndexed { index, _ -> index !in indices }
        return repository.save(current.withMessages(remaining), expectedRevision ?: current.summary.revision)
    }

    suspend fun deleteMessagesById(
        chatId: ChatId,
        messageIds: List<MessageId>,
        expectedRevision: Long? = null,
    ): DomainResult<ChatSessionSnapshot> {
        val current = when (val result = repository.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val indices = messageIds.mapNotNull { resolveMessageIndex(current.messages, it) }.toSet()
        val remaining = current.messages.filterIndexed { index, _ -> index !in indices }
        return repository.save(current.withMessages(remaining), expectedRevision ?: current.summary.revision)
    }

    suspend fun deleteSwipe(
        chatId: ChatId,
        messageId: MessageId,
        swipeId: Int,
        expectedRevision: Long? = null,
    ): DomainResult<ChatSessionSnapshot> {
        val current = when (val result = repository.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val index = resolveMessageIndex(current.messages, messageId)
            ?: return DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val removed = current.messages[index].withoutSwipe(swipeId)
        if (removed is DomainResult.Err) return removed
        val messages = current.messages.toMutableList().also { it[index] = (removed as DomainResult.Ok).value }
        return repository.save(current.withMessages(messages), expectedRevision ?: current.summary.revision)
    }

    private fun mergePatches(patches: List<ChatMessagePatch>): List<ChatMessagePatch> {
        val merged = LinkedHashMap<String, ChatMessagePatch>()
        patches.forEach { patch ->
            val key = patch.messageId.value
            merged[key] = merged[key]?.mergeDuplicate(patch) ?: patch
        }
        return merged.values.toList()
    }

    private fun applyPatch(current: ChatMessage, patch: ChatMessagePatch): DomainResult<ChatMessage> {
        val hasSwipeFields = patch.swipes != null || patch.swipesData != null || patch.swipesInfo != null
        var swipes = current.swipes.toMutableList()
        var data = current.swipesData.toMutableList()
        var info = current.swipesInfo.toMutableList()
        var active = current.activeSwipeIndex
        var text = current.text
        var hidden = current.isHidden
        if (hasSwipeFields) {
            val patchSwipes = patch.swipes
            val patchData = patch.swipesData
            val patchInfo = patch.swipesInfo
            val requestedLengths = listOfNotNull(patchSwipes?.size, patchData?.size, patchInfo?.size)
            val length = max(1, maxOf(current.swipes.size, requestedLengths.maxOrNull() ?: 0))
            if (patchSwipes != null) swipes = patchSwipes.toMutableList().also { while (it.size < length) it += "" }
            else swipes = current.swipes.toMutableList().also { while (it.size < length) it += "" }
            if (swipes.size > length) swipes = swipes.take(length).toMutableList()
            if (patchData != null) data = patchData.toMutableList()
            if (patchInfo != null) info = patchInfo.toMutableList()
            while (data.size < length) data += RawJsonDocument.empty()
            while (info.size < length) info += RawJsonDocument.empty()
            data = data.take(length).toMutableList()
            info = info.take(length).toMutableList()
            val requestedSwipeId = patch.swipeId ?: active
            active = requestedSwipeId.coerceIn(0, length - 1)
            text = swipes[active]
        } else if (patch.swipeId != null) {
            val requestedSwipeId = patch.swipeId ?: 0
            if (requestedSwipeId !in current.swipes.indices) return DomainResult.Err(DomainError.Validation("swipe_index_out_of_range", "Swipe index is out of range"))
            active = requestedSwipeId
            text = swipes[active]
        }
        val patchText = patch.text
        if (patchText != null) {
            text = patchText
            swipes[active] = patchText
        }
        val patchHidden = patch.isHidden
        if (patchHidden != null) hidden = patchHidden
        val patchExtra = patch.extra
        if (patchExtra != null) {
            info[active] = patchExtra
        }
        if (swipes.isEmpty()) return DomainResult.Err(DomainError.Validation("cannot_delete_last_swipe", "The last swipe cannot be deleted"))
        return DomainResult.Ok(ChatMessage.of(current.id, current.role, current.speakerName, current.speakerCharacterId, text, swipes, active, current.isSystem, current.createdAtEpochMs, info[active], data, info, hidden))
    }

    private fun newMessageId(messages: List<ChatMessage>, revision: Long, offset: Int): MessageId {
        var candidate = "message-${revision + offset + 1}"
        var counter = 0
        while (messages.any { it.id.value == candidate }) candidate = "message-${revision + offset + 1}-${++counter}"
        return MessageId(candidate)
    }

    private fun ChatSessionSnapshot.withMessages(messages: List<ChatMessage>) = ChatSessionSnapshot.of(
        summary.copy(messageCount = messages.size, revision = summary.revision + 1),
        messages, activePersonaId, boundWorldbookIds, integritySlug, chatMetadata,
    )

    @Suppress("UNUSED_PARAMETER")
    private fun ChatMessage.toTavern(index: Int, includeSwipes: Boolean): TavernChatMessage {
        val role = when {
            isSystem -> "system"
            this.role.equals("user", true) -> "user"
            else -> "assistant"
        }
        return TavernChatMessage(index, id, speakerName, role, isHidden, text, swipesData[activeSwipeIndex], swipesInfo[activeSwipeIndex], activeSwipeIndex, swipes, swipesData, swipesInfo)
    }

    private fun parseRange(raw: String, count: Int): Pair<Int, Int>? {
        if (count == 0) return null
        val value = raw.trim().lowercase()
        fun normalize(number: Int): Int = if (number < 0) count + number else number
        val result = when {
            value == "latest" -> count - 1 to count - 1
            else -> {
                val match = Regex("^(-?\\d+)(?:-(-?\\d+))?$").matchEntire(value) ?: return null
                val start = match.groupValues[1].toIntOrNull() ?: return null
                val end = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: start
                normalize(start) to normalize(end)
            }
        }
        val start = result.first.coerceIn(0, count - 1)
        val end = result.second.coerceIn(0, count - 1)
        return minOf(start, end) to maxOf(start, end)
    }

    private fun normalizeIndex(index: Int, size: Int): Int? = (if (index < 0) size + index else index).takeIf { it in 0 until size }
    private fun resolveMessageIndex(messages: List<ChatMessage>, id: MessageId): Int? =
        messages.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: id.value.toIntOrNull()?.let { normalizeIndex(it, messages.size) }
}
