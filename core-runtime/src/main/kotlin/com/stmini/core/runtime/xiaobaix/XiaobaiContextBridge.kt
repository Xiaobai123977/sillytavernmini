package com.stmini.core.runtime.xiaobaix

import java.util.ArrayDeque

/** Per-frame readiness and bounded FIFO delivery for XiaobaiX iframe context events. */
class XiaobaiContextBridge(
    private val maxPendingPerFrame: Int = 128,
    private val deliver: (frameId: String, event: ContextEvent) -> Unit,
) {
    init { require(maxPendingPerFrame > 0) }

    data class ContextEvent(val name: String, val payload: Map<String, String> = emptyMap(), val sequence: Long = 0)
    private data class Key(val frameId: String, val epoch: Long)
    private data class FrameState(var ready: Boolean = false, var recreating: Boolean = false, var draining: Boolean = false, val pending: ArrayDeque<ContextEvent> = ArrayDeque())
    private val lock = Any()
    private val frames = mutableMapOf<Key, FrameState>()
    private var nextSequence = 1L

    fun registerFrame(frameId: String, scopeEpoch: Long, recreating: Boolean = false): Unit = synchronized(lock) {
        frames[Key(frameId, scopeEpoch)] = FrameState(ready = false, recreating = recreating)
        Unit
    }

    fun markRecreating(frameId: String, scopeEpoch: Long): Unit = synchronized(lock) {
        frames.getOrPut(Key(frameId, scopeEpoch)) { FrameState() }.apply { ready = false; recreating = true }
        Unit
    }

    /** Returns false when no frame is registered or the bounded queue is full. */
    fun publish(frameId: String, scopeEpoch: Long, name: String, payload: Map<String, String> = emptyMap()): Boolean {
        require(name in EVENT_NAMES) { "Unsupported XiaobaiX context event '$name'" }
        val key = Key(frameId, scopeEpoch)
        synchronized(lock) {
            val state = frames[key] ?: return false
            val event = ContextEvent(name, LinkedHashMap(payload), nextSequence++)
            if (state.pending.size >= maxPendingPerFrame) return false
            state.pending.addLast(event)
            if (!state.ready || state.recreating || state.draining) return true
            state.draining = true
        }
        drain(key)
        return true
    }

    fun markReady(frameId: String, scopeEpoch: Long): Int {
        val key = Key(frameId, scopeEpoch)
        val count = synchronized(lock) {
            val state = frames[key] ?: return 0
            state.ready = true
            state.recreating = false
            if (state.draining) return 0
            state.draining = true
            state.pending.size
        }
        drain(key)
        return count
    }

    private fun drain(key: Key) {
        try {
            while (true) {
                val event = synchronized(lock) {
                    val state = frames[key] ?: return
                    if (!state.ready || state.recreating) return
                    state.pending.pollFirst() ?: run { state.draining = false; return }
                }
                deliver(key.frameId, event)
            }
        } finally {
            val shouldResume = synchronized(lock) {
                val state = frames[key] ?: return
                state.draining = false
                if (state.ready && !state.recreating && state.pending.isNotEmpty()) { state.draining = true; true } else false
            }
            if (shouldResume) drain(key)
        }
    }

    fun revokeEpoch(scopeEpoch: Long): Int = synchronized(lock) {
        val keys = frames.keys.filter { it.epoch == scopeEpoch }
        keys.sumOf { frames.remove(it)?.pending?.size ?: 0 }
    }

    fun unregisterFrame(frameId: String): Int = synchronized(lock) {
        val keys = frames.keys.filter { it.frameId == frameId }
        keys.sumOf { frames.remove(it)?.pending?.size ?: 0 }
    }

    fun pendingCount(frameId: String, scopeEpoch: Long): Int = synchronized(lock) { frames[Key(frameId, scopeEpoch)]?.pending?.size ?: 0 }

    companion object {
        val EVENT_NAMES = setOf("chat_created", "chat_branched", "chat_deleted", "message_swiped", "message_updated", "variables_updated")
    }
}
