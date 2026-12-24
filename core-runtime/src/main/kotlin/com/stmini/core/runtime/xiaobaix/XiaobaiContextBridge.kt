package com.stmini.core.runtime.xiaobaix

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque

/** Per-frame readiness and bounded FIFO delivery for XiaobaiX iframe context events. */
class XiaobaiContextBridge(
    private val maxPendingPerFrame: Int = 512,
    private val deliver: suspend (frameId: String, event: ContextEvent) -> Unit,
) {
    init { require(maxPendingPerFrame > 0) }

    data class ContextEvent(val name: String, val payload: Map<String, String> = emptyMap(), val sequence: Long = 0, val eventId: String? = null)
    private data class Key(val frameId: String, val epoch: Long)
    private class FrameState(
        var generation: Long,
        var ready: Boolean = false,
        var recreating: Boolean = false,
        var draining: Boolean = false,
        var active: Boolean = true,
        var delivery: (suspend (frameId: String, event: ContextEvent) -> Unit)? = null,
        var deliveryFailure: Exception? = null,
        var job: Job? = null,
        val pending: ArrayDeque<ContextEvent> = ArrayDeque(),
    )
    private val lock = Any()
    private val frames = mutableMapOf<Key, FrameState>()
    private val drainScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var nextSequence = 1L
    private var nextGeneration = 1L

    fun registerFrame(frameId: String, scopeEpoch: Long, recreating: Boolean = false,
                      delivery: (suspend (frameId: String, event: ContextEvent) -> Unit)? = null): Unit {
        val key = Key(frameId, scopeEpoch)
        val old = synchronized(lock) {
            frames.put(key, FrameState(nextGeneration++, recreating = recreating, delivery = delivery))
        }
        old?.let {
            synchronized(lock) { it.active = false }
            it.job?.cancel()
        }
    }

    fun markRecreating(frameId: String, scopeEpoch: Long): Unit {
        val job = synchronized(lock) {
            val state = frames[Key(frameId, scopeEpoch)] ?: return@synchronized null
            state.generation = nextGeneration++
            state.ready = false
            state.recreating = true
            state.job.also { state.job = null; state.draining = false }
        }
        job?.cancel()
    }

    /** Returns false when no frame is registered or the bounded queue is full. */
    suspend fun publish(frameId: String, scopeEpoch: Long, name: String, payload: Map<String, String> = emptyMap(), eventId: String? = null): Boolean {
        require(name.isNotBlank()) { "XiaobaiX context event name cannot be blank" }
        val key = Key(frameId, scopeEpoch)
        val drain = synchronized(lock) {
            val state = frames[key] ?: return false
            if (!state.active) return false
            if (state.pending.size >= maxPendingPerFrame) state.pending.removeFirst()
            state.pending.addLast(ContextEvent(name, LinkedHashMap(payload), nextSequence++, eventId))
            if (!state.ready || state.recreating || state.draining) return@synchronized null
            state to startDrainLocked(key, state)
        }
        drain?.second?.join()
        drain?.let { (state, _) ->
            synchronized(lock) { frames[key]?.takeIf { it === state }?.deliveryFailure }?.let { throw it }
        }
        return true
    }

    suspend fun markReady(frameId: String, scopeEpoch: Long): Int {
        val key = Key(frameId, scopeEpoch)
        val result = synchronized(lock) {
            val state = frames[key] ?: return 0
            if (!state.active) return 0
            state.ready = true
            state.recreating = false
            if (state.draining) return 0
            val count = state.pending.size
            Triple(count, startDrainLocked(key, state), state)
        }
        result.second.join()
        synchronized(lock) { frames[key]?.takeIf { it === result.third }?.deliveryFailure }?.let { throw it }
        return result.first
    }

    private fun startDrainLocked(key: Key, state: FrameState): Job {
        state.draining = true
        state.deliveryFailure = null
        val generation = state.generation
        val job = drainScope.launch(start = CoroutineStart.LAZY) { drain(key, state, generation) }
        state.job = job
        job.start()
        return job
    }

    private suspend fun drain(key: Key, expectedState: FrameState, generation: Long) {
        var deliveryFailed = false
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val event = synchronized(lock) {
                    val state = frames[key]
                    if (state !== expectedState || state.generation != generation || !state.active || !state.ready || state.recreating) return
                    state.pending.peekFirst() ?: run { state.draining = false; state.job = null; return }
                }
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    val state = frames[key]
                    if (state !== expectedState || state.generation != generation || !state.active || !state.ready || state.recreating) return
                }
                try {
                    (expectedState.delivery ?: deliver)(key.frameId, event)
                } catch (failure: Exception) {
                    deliveryFailed = true
                    synchronized(lock) {
                        val state = frames[key]
                        if (state === expectedState && state.generation == generation) state.deliveryFailure = failure
                    }
                    return
                }
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    val state = frames[key]
                    if (state !== expectedState || state.generation != generation || !state.active || !state.ready || state.recreating) return
                    check(state.pending.peekFirst() === event) { "XiaobaiX pending event head changed during delivery" }
                    state.pending.removeFirst()
                }
            }
        } finally {
            val active = currentCoroutineContext().isActive
            val restart = synchronized(lock) {
                val state = frames[key]
                if (state !== expectedState || state.generation != generation) false
                else {
                    state.draining = false
                    state.job = null
                    active && !deliveryFailed && state.active && state.ready && !state.recreating && state.pending.isNotEmpty()
                }
            }
            if (restart) {
                synchronized(lock) {
                    val state = frames[key]
                    if (state === expectedState && state.generation == generation && !state.draining) startDrainLocked(key, state)
                }
            }
        }
    }

    suspend fun publishAll(name: String, payload: Map<String, String> = emptyMap(), eventId: String? = null): Int {
        val targets = synchronized(lock) { frames.keys.toList() }
        var delivered = 0
        targets.forEach { if (publish(it.frameId, it.epoch, name, payload, eventId)) delivered++ }
        return delivered
    }
    fun revokeEpoch(scopeEpoch: Long): Int {
        val removed = synchronized(lock) {
            frames.keys.filter { it.epoch == scopeEpoch }.mapNotNull { key -> frames.remove(key)?.also { it.active = false } }
        }
        removed.forEach { it.job?.cancel() }
        return removed.sumOf { it.pending.size }
    }

    fun unregisterFrame(frameId: String): Int {
        val removed = synchronized(lock) {
            frames.keys.filter { it.frameId == frameId }.mapNotNull { key -> frames.remove(key)?.also { it.active = false } }
        }
        removed.forEach { it.job?.cancel() }
        return removed.sumOf { it.pending.size }
    }

    fun pendingCount(frameId: String, scopeEpoch: Long): Int = synchronized(lock) { frames[Key(frameId, scopeEpoch)]?.pending?.size ?: 0 }

    companion object {
        val EVENT_NAMES = setOf("chat_created", "chat_branched", "chat_deleted", "chat_changed", "message_sent", "message_received", "message_deleted", "message_updated", "message_swiped", "variables_updated")
    }
}
