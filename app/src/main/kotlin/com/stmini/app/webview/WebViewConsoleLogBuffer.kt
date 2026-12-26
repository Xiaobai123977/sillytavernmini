package com.stmini.app.webview

import com.stmini.core.model.ChatId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Console severity levels forwarded from card iframes. */
enum class ConsoleLogLevel {
    DEBUG,
    LOG,
    INFO,
    WARN,
    ERROR,
    ;

    companion object {
        fun fromWire(raw: String?): ConsoleLogLevel = when (raw?.trim()?.lowercase()) {
            "debug" -> DEBUG
            "info" -> INFO
            "warn", "warning" -> WARN
            "error" -> ERROR
            else -> LOG
        }
    }
}

/** One captured console or uncaught error record from a card iframe. */
data class WebViewConsoleLogEntry(
    val id: Long,
    val frameId: String,
    val floorId: String,
    val chatId: ChatId?,
    val level: ConsoleLogLevel,
    val message: String,
    val source: String? = null,
    val line: Int? = null,
    val column: Int? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Bounded ring buffer (default 500 entries) capturing card iframe console output and uncaught errors.
 * Prevents unbounded memory growth while allowing inspection and cleanup by frame or chat.
 */
class WebViewConsoleLogBuffer(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxMessageLength: Int = DEFAULT_MAX_MESSAGE_LENGTH,
) {
    init {
        require(maxEntries in 1..MAX_ALLOWED_ENTRIES) { "maxEntries must be in 1..$MAX_ALLOWED_ENTRIES" }
        require(maxMessageLength in 64..65536) { "maxMessageLength must be in 64..65536" }
    }

    private val buffer = ArrayDeque<WebViewConsoleLogEntry>(maxEntries.coerceAtMost(64))
    private var nextId = 1L
    private val entriesMutable = MutableStateFlow<List<WebViewConsoleLogEntry>>(emptyList())
    val entries: StateFlow<List<WebViewConsoleLogEntry>> = entriesMutable.asStateFlow()

    val size: Int
        @Synchronized get() = buffer.size

    @Synchronized
    fun append(
        frameId: String,
        floorId: String,
        chatId: ChatId?,
        level: ConsoleLogLevel,
        message: String,
        source: String? = null,
        line: Int? = null,
        column: Int? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ): WebViewConsoleLogEntry {
        val safeMessage = truncate(message, maxMessageLength)
        val safeSource = source?.takeIf { it.isNotBlank() }?.let { truncate(it, 512) }
        val entry = WebViewConsoleLogEntry(
            id = nextId++,
            frameId = frameId,
            floorId = floorId,
            chatId = chatId,
            level = level,
            message = safeMessage,
            source = safeSource,
            line = line?.takeIf { it >= 0 },
            column = column?.takeIf { it >= 0 },
            timestampMs = timestampMs,
        )
        if (buffer.size >= maxEntries) {
            buffer.removeFirst()
        }
        buffer.addLast(entry)
        entriesMutable.value = buffer.toList()
        return entry
    }

    @Synchronized
    internal fun appendEntry(entry: WebViewConsoleLogEntry): WebViewConsoleLogEntry = append(
        frameId = entry.frameId,
        floorId = entry.floorId,
        chatId = entry.chatId,
        level = entry.level,
        message = entry.message,
        source = entry.source,
        line = entry.line,
        column = entry.column,
        timestampMs = entry.timestampMs,
    )

    @Synchronized
    fun entriesForFrame(frameId: String): List<WebViewConsoleLogEntry> =
        buffer.filter { it.frameId == frameId }

    @Synchronized
    fun entriesForFloor(floorId: String): List<WebViewConsoleLogEntry> =
        buffer.filter { it.floorId == floorId }

    @Synchronized
    fun entriesForChat(chatId: ChatId): List<WebViewConsoleLogEntry> =
        buffer.filter { it.chatId == chatId }

    @Synchronized
    fun clearFrame(frameId: String): Int = removeMatching { it.frameId == frameId }

    @Synchronized
    fun clearFloor(floorId: String): Int = removeMatching { it.floorId == floorId }

    @Synchronized
    fun clearChat(chatId: ChatId): Int = removeMatching { it.chatId == chatId }

    @Synchronized
    fun clearAll() {
        if (buffer.isEmpty()) return
        buffer.clear()
        entriesMutable.value = emptyList()
    }

    private fun removeMatching(predicate: (WebViewConsoleLogEntry) -> Boolean): Int {
        if (buffer.isEmpty()) return 0
        val before = buffer.size
        val iterator = buffer.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next())) iterator.remove()
        }
        val removed = before - buffer.size
        if (removed > 0) {
            entriesMutable.value = buffer.toList()
        }
        return removed
    }

    private fun truncate(value: String, limit: Int): String =
        if (value.length <= limit) value else value.substring(0, limit - 1) + "…"

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
        const val MAX_ALLOWED_ENTRIES = 5000
        const val DEFAULT_MAX_MESSAGE_LENGTH = 4096
    }
}
