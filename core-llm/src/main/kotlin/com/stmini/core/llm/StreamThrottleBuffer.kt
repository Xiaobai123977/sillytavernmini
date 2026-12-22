package com.stmini.core.llm

import com.stmini.core.model.LlmStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Lossless event coalescing for snapshot-oriented UI consumers. */
class StreamThrottleBuffer(private val windowMs: Long = 24L) {
    init { require(windowMs in 16L..50L) }

    fun coalesce(source: Flow<LlmStreamEvent>): Flow<List<LlmStreamEvent>> = flow {
        val batch = ArrayList<LlmStreamEvent>()
        var lastFlush = System.nanoTime()
        source.collect { event ->
            batch += event
            val elapsedMs = (System.nanoTime() - lastFlush) / 1_000_000L
            if (elapsedMs >= windowMs) {
                emit(batch.toList())
                batch.clear()
                lastFlush = System.nanoTime()
            }
        }
        if (batch.isNotEmpty()) emit(batch.toList())
    }

    fun textSnapshots(source: Flow<LlmStreamEvent>): Flow<String> = flow {
        val text = StringBuilder()
        coalesce(source).collect { batch ->
            batch.forEach { event ->
                if (event is LlmStreamEvent.TextDelta) text.append(event.text)
            }
            emit(text.toString())
        }
    }
}
