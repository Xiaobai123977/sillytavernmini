package com.stmini.core.storage.repository

import com.stmini.core.model.AssetTransactionRunner
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.storage.store.BlobBatchOperation
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Coordinates repository state and one durable blob-store batch. */
class JvmAssetTransactionRunner : AssetTransactionRunner {
    interface Participant {
        fun snapshot(): Any
        fun restore(snapshot: Any)
        fun commit() {}
    }

    private class Context {
        val staged = LinkedHashMap<RecoverableBlobStore, LinkedHashMap<String, ByteArray?>>()
        var mixedStore: Boolean = false
    }

    private class TransactionElement(
        val runner: JvmAssetTransactionRunner,
        val context: Context,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TransactionElement>
    }

    private val mutex = Mutex()
    private val participants = mutableListOf<Participant>()

    fun register(participant: Participant) {
        synchronized(participants) { participants += participant }
    }

    internal suspend fun hasActiveTransaction(): Boolean =
        currentCoroutineContext()[TransactionElement]?.runner === this

    /** Returns true when the write was staged in the current transaction. */
    internal suspend fun stage(store: RecoverableBlobStore, key: String, bytes: ByteArray?): Boolean {
        val element = currentCoroutineContext()[TransactionElement] ?: return false
        if (element.runner !== this) return false
        val context = element.context
        synchronized(context) {
            if (context.staged.keys.any { it !== store }) context.mixedStore = true
            context.staged.getOrPut(store) { LinkedHashMap() }[key] = bytes?.copyOf()
        }
        return true
    }

    internal suspend fun <T> withWriteLock(block: suspend () -> T): T =
        if (hasActiveTransaction()) block() else mutex.withLock { block() }

    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T> = mutex.withLock {
        val snapshot = synchronized(participants) { participants.toList().map { it to it.snapshot() } }
        val context = Context()

        suspend fun restoreParticipants() {
            snapshot.asReversed().forEach { (participant, state) -> participant.restore(state) }
        }

        withContext(TransactionElement(this, context)) {
            try {
                val result = block()
                if (context.mixedStore) {
                    restoreParticipants()
                    return@withContext DomainResult.Err(
                        DomainError.Validation(
                            "mixed_transaction_stores",
                            "A transaction may stage writes in only one RecoverableBlobStore",
                        ),
                    )
                }
                when (result) {
                    is DomainResult.Err -> {
                        restoreParticipants()
                        result
                    }
                    is DomainResult.Ok -> {
                        try {
                            synchronized(context) {
                                context.staged.entries.singleOrNull()?.let { (store, values) ->
                                    val operations = values.map { (key, bytes) -> BlobBatchOperation(key, bytes) }
                                    if (operations.isNotEmpty()) store.commitBatch(operations)
                                }
                            }
                            snapshot.forEach { (participant, _) -> participant.commit() }
                            result
                        } catch (failure: Throwable) {
                            if (failure is CancellationException) throw failure
                            if (durablyMatchesStaged(context)) {
                                snapshot.forEach { (participant, _) -> participant.commit() }
                                result
                            } else {
                                restoreParticipants()
                                DomainResult.Err(DomainError.IntegrityFailed("transaction_commit_failed", failure.message ?: "Transaction commit failed"))
                            }
                        }
                    }
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                runCatching { restoreParticipants() }
                DomainResult.Err(DomainError.IntegrityFailed("transaction_failed", failure.message ?: "Transaction failed"))
            }
        }
    }

    private fun durablyMatchesStaged(context: Context): Boolean = runCatching {
        val entry = synchronized(context) { context.staged.entries.singleOrNull() } ?: return@runCatching true
        val (store, values) = entry
        store.recoverOnStartup()
        values.all { (key, expected) ->
            val actual = store.read(key)
            expected == null && actual == null || expected != null && actual?.contentEquals(expected) == true
        }
    }.getOrDefault(false)
}
