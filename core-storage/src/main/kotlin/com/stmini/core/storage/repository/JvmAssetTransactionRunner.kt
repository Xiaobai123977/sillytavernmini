package com.stmini.core.storage.repository

import com.stmini.core.model.AssetTransactionRunner
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.storage.store.BlobBatchOperation
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates repository state and durable store batches under one write lock.
 * Repository participants may stage their next bytes. StateFlow publication is
 * deferred until every staged store has reached its durable COMMITTED_TX record.
 */
class JvmAssetTransactionRunner : AssetTransactionRunner {
    interface Participant {
        fun snapshot(): Any
        fun restore(snapshot: Any)
        fun commit() {}
    }

    private class Context {
        val staged = LinkedHashMap<RecoverableBlobStore, LinkedHashMap<String, ByteArray?>>()
    }

    private val mutex = Mutex()
    private val participants = mutableListOf<Participant>()
    private var activeContext: Context? = null

    fun register(participant: Participant) {
        synchronized(participants) { participants += participant }
    }

    internal fun hasActiveTransaction(): Boolean = synchronized(this) { activeContext != null }

    /** Returns true when the write was staged in the active transaction. */
    internal fun stage(store: RecoverableBlobStore, key: String, bytes: ByteArray?): Boolean {
        val context = synchronized(this) { activeContext } ?: return false
        synchronized(context) {
            context.staged.getOrPut(store) { LinkedHashMap() }[key] = bytes?.copyOf()
        }
        return true
    }

    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T> = mutex.withLock {
        val snapshot = synchronized(participants) { participants.toList().map { it to it.snapshot() } }
        val context = Context()
        synchronized(this) { activeContext = context }

        fun restoreParticipants() {
            snapshot.asReversed().forEach { (participant, state) -> participant.restore(state) }
        }

        try {
            when (val result = block()) {
                is DomainResult.Err -> {
                    restoreParticipants()
                    result
                }
                is DomainResult.Ok -> {
                    try {
                        synchronized(context) {
                            context.staged.forEach { (store, values) ->
                                val operations = values.map { (key, bytes) -> BlobBatchOperation(key, bytes) }
                                if (operations.isNotEmpty()) store.commitBatch(operations)
                            }
                        }
                        snapshot.forEach { (participant, _) -> participant.commit() }
                        result
                    } catch (failure: Throwable) {
                        restoreParticipants()
                        if (failure is CancellationException) throw failure
                        DomainResult.Err(DomainError.IntegrityFailed("transaction_commit_failed", failure.message ?: "Transaction commit failed"))
                    }
                }
            }
        } catch (failure: Throwable) {
            restoreParticipants()
            if (failure is CancellationException) throw failure
            DomainResult.Err(DomainError.IntegrityFailed("transaction_failed", failure.message ?: "Transaction failed"))
        } finally {
            synchronized(this) {
                if (activeContext === context) activeContext = null
            }
        }
    }
}
