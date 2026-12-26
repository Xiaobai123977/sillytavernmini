package com.stmini.core.runtime.xiaobaix.tasks

import com.stmini.core.model.ChatId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class XiaobaiReplyProgressPhase(val labelZh: String) {
    IDLE("空闲"),
    PREPARING("准备中"),
    THINKING("思考中"),
    STREAMING("正在回复"),
    RENDERING("收尾渲染"),
}

data class XiaobaiReplyProgressSnapshot(
    val chatId: ChatId? = null,
    val requestId: String? = null,
    val active: Boolean = false,
    val phase: XiaobaiReplyProgressPhase = XiaobaiReplyProgressPhase.IDLE,
    val startedAtEpochMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val charCount: Int = 0,
    val thinkingCharCount: Int = 0,
    val estimatedTokens: Int = 0,
    val statusText: String = "",
)

/**
 * Pure-JVM streaming reply progress tracker.
 * Emits throttled snapshots through StateFlow and strictly resets on terminal events or chat switches.
 */
class XiaobaiReplyProgressTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val throttleMs: Long = 120L,
    private val tokenEstimateDivisor: Int = 4,
) {
    init {
        require(throttleMs >= 0L) { "throttleMs must be non-negative" }
        require(tokenEstimateDivisor >= 1) { "tokenEstimateDivisor must be positive" }
    }

    private val lock = Any()
    private val _snapshot = MutableStateFlow(XiaobaiReplyProgressSnapshot())
    val snapshot: StateFlow<XiaobaiReplyProgressSnapshot> = _snapshot.asStateFlow()
    private var lastEmitAt = 0L

    fun start(
        chatId: ChatId,
        phase: XiaobaiReplyProgressPhase = XiaobaiReplyProgressPhase.PREPARING,
        requestId: String? = null,
    ): XiaobaiReplyProgressSnapshot = synchronized(lock) {
        val now = clock()
        val snapshot = XiaobaiReplyProgressSnapshot(
            chatId = chatId,
            requestId = requestId,
            active = phase != XiaobaiReplyProgressPhase.IDLE,
            phase = phase,
            startedAtEpochMs = now,
            elapsedMs = 0L,
            charCount = 0,
            thinkingCharCount = 0,
            estimatedTokens = 0,
            statusText = statusFor(phase, 0, 0),
        )
        lastEmitAt = now
        _snapshot.value = snapshot
        snapshot
    }

    /** Returns true when a snapshot was emitted (false when ignored/throttled). */
    fun onStream(
        chatId: ChatId,
        accumulatedText: String,
        accumulatedThinking: String,
        force: Boolean = false,
        phaseOverride: XiaobaiReplyProgressPhase? = null,
    ): Boolean = synchronized(lock) {
        val current = _snapshot.value
        if (!current.active || current.chatId != chatId) return@synchronized false
        val now = clock()
        val charCount = accumulatedText.length
        val thinkingChars = accumulatedThinking.length
        val nextPhase = phaseOverride ?: when {
            current.phase == XiaobaiReplyProgressPhase.RENDERING -> XiaobaiReplyProgressPhase.RENDERING
            charCount > 0 -> XiaobaiReplyProgressPhase.STREAMING
            thinkingChars > 0 -> XiaobaiReplyProgressPhase.THINKING
            else -> current.phase
        }
        val phaseChanged = nextPhase != current.phase
        val countsChanged = charCount != current.charCount || thinkingChars != current.thinkingCharCount
        val elapsed = (now - current.startedAtEpochMs).coerceAtLeast(0L)
        if (!force && !phaseChanged && !(now - lastEmitAt >= throttleMs)) return@synchronized false
        if (!force && !phaseChanged && !countsChanged && now - lastEmitAt < throttleMs) return@synchronized false
        val tokens = estimateTokens(charCount, thinkingChars)
        val next = current.copy(
            active = true,
            phase = nextPhase,
            elapsedMs = elapsed,
            charCount = charCount,
            thinkingCharCount = thinkingChars,
            estimatedTokens = tokens,
            statusText = statusFor(nextPhase, charCount, thinkingChars),
        )
        lastEmitAt = now
        _snapshot.value = next
        true
    }

    fun markPhase(
        chatId: ChatId,
        phase: XiaobaiReplyProgressPhase,
        statusTextOverride: String? = null,
    ): Boolean = synchronized(lock) {
        val current = _snapshot.value
        if (!current.active || current.chatId != chatId) return@synchronized false
        val now = clock()
        val next = current.copy(
            active = phase != XiaobaiReplyProgressPhase.IDLE,
            phase = phase,
            elapsedMs = (now - current.startedAtEpochMs).coerceAtLeast(0L),
            statusText = statusTextOverride?.takeIf { it.isNotBlank() } ?: statusFor(phase, current.charCount, current.thinkingCharCount),
        )
        lastEmitAt = now
        _snapshot.value = if (phase == XiaobaiReplyProgressPhase.IDLE) XiaobaiReplyProgressSnapshot() else next
        true
    }

    /** Refreshes elapsed time for an active reply without changing phase or counters. */
    fun tick(chatId: ChatId? = null, force: Boolean = false): Boolean = synchronized(lock) {
        val current = _snapshot.value
        if (!current.active) return@synchronized false
        if (chatId != null && current.chatId != chatId) return@synchronized false
        val now = clock()
        if (!force && now - lastEmitAt < minOf(throttleMs, 500L)) return@synchronized false
        val next = current.copy(
            elapsedMs = (now - current.startedAtEpochMs).coerceAtLeast(0L),
            estimatedTokens = estimateTokens(current.charCount, current.thinkingCharCount),
            statusText = statusFor(current.phase, current.charCount, current.thinkingCharCount),
        )
        lastEmitAt = now
        _snapshot.value = next
        true
    }

    fun complete(chatId: ChatId): Boolean = resetIfChat(chatId)

    fun cancel(chatId: ChatId): Boolean = resetIfChat(chatId)

    fun fail(chatId: ChatId, message: String? = null): Boolean = resetIfChat(chatId)

    fun reset(): Boolean = synchronized(lock) {
        val wasActive = _snapshot.value.active || _snapshot.value.phase != XiaobaiReplyProgressPhase.IDLE
        _snapshot.value = XiaobaiReplyProgressSnapshot()
        lastEmitAt = 0L
        wasActive
    }

    /** Strictly resets the tracker whenever the active chat changes. */
    fun resetForChatSwitch(chatId: ChatId?): Boolean = synchronized(lock) {
        val current = _snapshot.value
        val idle = !current.active && current.phase == XiaobaiReplyProgressPhase.IDLE && current.chatId == null
        if (idle) return@synchronized false
        if (current.chatId == chatId && current.active) return@synchronized false
        _snapshot.value = XiaobaiReplyProgressSnapshot()
        lastEmitAt = 0L
        true
    }

    fun isActiveFor(chatId: ChatId): Boolean {
        val current = _snapshot.value
        return current.active && current.chatId == chatId
    }

    private fun resetIfChat(chatId: ChatId): Boolean = synchronized(lock) {
        val current = _snapshot.value
        if (current.chatId != null && current.chatId != chatId) return@synchronized false
        val wasActive = current.active || current.phase != XiaobaiReplyProgressPhase.IDLE
        _snapshot.value = XiaobaiReplyProgressSnapshot()
        lastEmitAt = 0L
        wasActive
    }

    private fun estimateTokens(chars: Int, thinkingChars: Int): Int {
        val total = chars.coerceAtLeast(0) + thinkingChars.coerceAtLeast(0)
        if (total == 0) return 0
        return (total + tokenEstimateDivisor - 1) / tokenEstimateDivisor
    }

    private fun statusFor(phase: XiaobaiReplyProgressPhase, charCount: Int, thinkingChars: Int): String = when (phase) {
        XiaobaiReplyProgressPhase.IDLE -> ""
        XiaobaiReplyProgressPhase.PREPARING -> if (charCount == 0 && thinkingChars == 0) "准备中…" else "准备回复… · 已读取 " + charCount + " 字"
        XiaobaiReplyProgressPhase.THINKING -> if (thinkingChars > 0) "思考中 · 已思考 " + thinkingChars + " 字" else "思考中…"
        XiaobaiReplyProgressPhase.STREAMING -> if (charCount > 0) "正在回复 · 已生成 " + charCount + " 字" else "等待回复…"
        XiaobaiReplyProgressPhase.RENDERING -> "正在整理回复…"
    }
}
