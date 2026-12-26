package com.stmini.core.engine.stscript

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Prompt injection position matched to SillyTavern extension prompt positions. */
enum class StscriptInjectionPosition(val wire: String) {
    BEFORE("before"),
    AFTER("after"),
    IN_CHAT("chat"),
    NONE("none"),
    ;

    companion object {
        fun parse(raw: String?): StscriptInjectionPosition = when (raw?.trim()?.lowercase()) {
            "before" -> BEFORE
            "chat", "in_chat", "in-chat", "inchat" -> IN_CHAT
            "none", "hidden" -> NONE
            "after", null, "" -> AFTER
            else -> AFTER
        }
    }
}

/**
 * One script-driven prompt injection. Kept in memory per chat so temporary
 * STscript state never corrupts persisted chat documents.
 */
data class StscriptPromptInjection(
    val id: String,
    val value: String,
    val position: StscriptInjectionPosition = StscriptInjectionPosition.AFTER,
    val depth: Int = 4,
    val role: String = "system",
    val scan: Boolean = false,
    val ephemeral: Boolean = false,
    /** Optional closure script that decides whether this injection participates in prompt assembly. */
    val filter: StscriptClosure? = null,
    /** Raw-ish printable description of [filter] for /listinjects output. */
    val filterText: String? = null,
    val order: Long = 0L,
) {
    companion object {
        fun normalizeRole(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "user" -> "user"
            "assistant" -> "assistant"
            else -> "system"
        }
    }
}

/**
 * Bounded, chat-scoped in-memory injection queue used by /inject, /listinjects and /flushinject.
 * Bounds keep a misbehaving script from growing the process heap without limit.
 */
class StscriptPromptInjectionStore(
    private val maxPerChat: Int = DEFAULT_MAX_PER_CHAT,
    private val maxContentChars: Int = DEFAULT_MAX_CONTENT_CHARS,
) {
    private val chats = ConcurrentHashMap<String, LinkedHashMap<String, StscriptPromptInjection>>()
    private val lock = Any()
    private val orderSequence = AtomicLong(0L)

    /** Stores or replaces [injection]; returns null when a bound is exceeded. */
    fun put(chatId: String, injection: StscriptPromptInjection): StscriptPromptInjection? {
        if (chatId.isBlank()) return null
        if (injection.id.isBlank()) return null
        if (injection.value.length > maxContentChars) return null
        synchronized(lock) {
            val entries = chats.getOrPut(chatId) { LinkedHashMap() }
            if (injection.id !in entries && entries.size >= maxPerChat) return null
            val stored = injection.copy(
                role = StscriptPromptInjection.normalizeRole(injection.role),
                depth = injection.depth.coerceIn(0, MAX_DEPTH),
                order = entries[injection.id]?.order ?: orderSequence.incrementAndGet(),
            )
            entries[injection.id] = stored
            return stored
        }
    }

    fun get(chatId: String, id: String): StscriptPromptInjection? = synchronized(lock) { chats[chatId]?.get(id) }

    fun contains(chatId: String, id: String): Boolean = synchronized(lock) { chats[chatId]?.containsKey(id) == true }

    fun list(chatId: String): List<StscriptPromptInjection> = synchronized(lock) {
        chats[chatId]?.values?.sortedBy { it.order }?.toList().orEmpty()
    }

    fun remove(chatId: String, id: String): Boolean = synchronized(lock) {
        val entries = chats[chatId] ?: return false
        val removed = entries.remove(id) != null
        if (entries.isEmpty()) chats.remove(chatId)
        removed
    }

    /** Removes [id] when provided, otherwise every injection for [chatId]. Returns the removed count. */
    fun flush(chatId: String, id: String? = null): Int = synchronized(lock) {
        if (chatId.isBlank()) return 0
        if (!id.isNullOrBlank()) return if (remove(chatId, id)) 1 else 0
        val removed = chats.remove(chatId)?.size ?: 0
        removed
    }

    /** Removes ephemeral injections after a generation finishes. */
    fun removeEphemeral(chatId: String): List<StscriptPromptInjection> = synchronized(lock) {
        val entries = chats[chatId] ?: return emptyList()
        val removed = entries.values.filter { it.ephemeral }
        removed.forEach { entries.remove(it.id) }
        if (entries.isEmpty()) chats.remove(chatId)
        removed
    }

    fun clearAll() = synchronized(lock) { chats.clear() }

    companion object {
        const val DEFAULT_MAX_PER_CHAT = 128
        const val DEFAULT_MAX_CONTENT_CHARS = 200_000
        const val MAX_DEPTH = 10_000

        /** Shared process-wide queue consumed by ChatFacadeImpl and written by AppStscriptHostBridge. */
        val shared: StscriptPromptInjectionStore = StscriptPromptInjectionStore()
    }
}
