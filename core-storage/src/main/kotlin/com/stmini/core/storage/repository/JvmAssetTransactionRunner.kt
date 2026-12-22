package com.stmini.core.storage.repository

import com.stmini.core.model.AssetTransactionRunner
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException

/** Coordinates repository state snapshots under one write lock. Repositories register reversible snapshots. */
class JvmAssetTransactionRunner : AssetTransactionRunner {
    interface Participant {
        fun snapshot(): Any
        fun restore(snapshot: Any)
    }

    private val mutex = Mutex()
    private val participants = mutableListOf<Participant>()

    fun register(participant: Participant) {
        synchronized(participants) { participants += participant }
    }

    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T> = mutex.withLock {
        val snapshot = synchronized(participants) { participants.toList().map { it to it.snapshot() } }
        try {
            when (val result = block()) {
                is DomainResult.Ok -> result
                is DomainResult.Err -> {
                    snapshot.asReversed().forEach { (participant, state) -> participant.restore(state) }
                    result
                }
            }
        } catch (failure: Throwable) {
            snapshot.asReversed().forEach { (participant, state) -> participant.restore(state) }
            if (failure is CancellationException) throw failure
            DomainResult.Err(DomainError.IntegrityFailed("transaction_failed", failure.message ?: "Transaction failed"))
        }
    }
}
