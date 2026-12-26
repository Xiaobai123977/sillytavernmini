package com.stmini.core.engine.worldinfo

import com.stmini.core.engine.prompt.PromptSegmentSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections
import java.util.LinkedHashMap

/** Snapshot of the most recent prompt build's World Info activation trace and segment attribution. */
data class WorldInfoTurnTraceSnapshot(
    val chatId: String,
    val recordedAtEpochMs: Long,
    val worldbookNames: List<String> = emptyList(),
    val trace: WorldInfoActivationTrace? = null,
    val promptSources: List<PromptSegmentSource> = emptyList(),
    val totalTokens: Int = 0,
    val traces: List<WorldInfoActivationTrace> = emptyList(),
) {
    /** Number of distinct World Info entries activated in the last turn. */
    val activeCount: Int get() = traces.size
}

/**
 * Bounded LRU cache of per-chat activation traces. Keyed by native chatId so traces never leak
 * across chats; stores at most [maxChats] chats to keep memory bounded.
 */
class WorldInfoTraceStore(private val maxChats: Int = DEFAULT_MAX_CHATS) {
    init {
        require(maxChats in 1..MAX_ALLOWED_CHATS) { "maxChats must be in 1..$MAX_ALLOWED_CHATS" }
    }

    private val lock = Any()
    private val snapshots = LinkedHashMap<String, WorldInfoTurnTraceSnapshot>(maxChats, 0.75f, true)
    private val flowMutable = MutableStateFlow<Map<String, WorldInfoTurnTraceSnapshot>>(emptyMap())
    val snapshotsFlow: StateFlow<Map<String, WorldInfoTurnTraceSnapshot>> = flowMutable.asStateFlow()

    fun latestFor(chatId: String): WorldInfoTurnTraceSnapshot? = synchronized(lock) {
        snapshots[chatId]
    }

    fun record(
        chatId: String,
        worldbookNames: List<String> = emptyList(),
        trace: WorldInfoActivationTrace? = null,
        promptSources: List<PromptSegmentSource> = emptyList(),
        totalTokens: Int = 0,
        traces: List<WorldInfoActivationTrace> = emptyList(),
        recordedAtEpochMs: Long = System.currentTimeMillis(),
    ): WorldInfoTurnTraceSnapshot {
        val allTraces = if (traces.isNotEmpty()) traces.toList() else listOfNotNull(trace)
        val snapshot = WorldInfoTurnTraceSnapshot(
            chatId = chatId,
            recordedAtEpochMs = recordedAtEpochMs,
            worldbookNames = worldbookNames.toList(),
            trace = trace ?: allTraces.lastOrNull(),
            promptSources = promptSources.toList(),
            totalTokens = totalTokens,
            traces = allTraces,
        )
        synchronized(lock) {
            snapshots[chatId] = snapshot
            while (snapshots.size > maxChats) {
                val oldest = snapshots.keys.firstOrNull() ?: break
                snapshots.remove(oldest)
            }
            flowMutable.value = Collections.unmodifiableMap(LinkedHashMap(snapshots))
        }
        return snapshot
    }

    fun clear(chatId: String): Boolean = synchronized(lock) {
        val removed = snapshots.remove(chatId) != null
        if (removed) flowMutable.value = Collections.unmodifiableMap(LinkedHashMap(snapshots))
        removed
    }

    fun clearAll() = synchronized(lock) {
        if (snapshots.isEmpty()) return@synchronized
        snapshots.clear()
        flowMutable.value = emptyMap()
    }

    companion object {
        const val DEFAULT_MAX_CHATS = 32
        const val MAX_ALLOWED_CHATS = 128
        val shared = WorldInfoTraceStore()
    }
}
