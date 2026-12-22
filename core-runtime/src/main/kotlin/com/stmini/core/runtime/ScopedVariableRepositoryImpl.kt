package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * Stores data by the stable ScopeKey identity. Runtime epochs authorize access to that
 * identity and are revoked independently, so a new host can continue using shared data.
 */
class ScopedVariableRepositoryImpl : ScopedVariableRepository {
    private data class Cell(val revision: Long, val data: RawJsonDocument)
    private val stateMutex = Mutex()
    private val cells = mutableMapOf<ScopeKey, Cell>()
    private val locks = mutableMapOf<ScopeKey, Mutex>()
    private val revokedEpochs = mutableSetOf<Long>()
    private val lastEpochByScope = mutableMapOf<ScopeKey, Long>()

    private suspend fun lockFor(key: ScopeKey): Mutex = stateMutex.withLock { locks.getOrPut(key) { Mutex() } }
    private fun snapshot(key: ScopeKey, epoch: Long, cell: Cell?) = VariableSnapshot(key, epoch, cell?.revision ?: 0L, cell?.data ?: RawJsonDocument.empty())
    private suspend fun isRevoked(epoch: Long): Boolean = stateMutex.withLock { epoch in revokedEpochs }

    override suspend fun read(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<VariableSnapshot> {
        if (isRevoked(scopeEpoch)) return DomainResult.Err(DomainError.Conflict.of("variable_scope", scopeKey.toString(), setOf("scopeEpoch"), "Scope epoch expired"))
        val lock = lockFor(scopeKey)
        return lock.withLock {
            if (isRevoked(scopeEpoch)) return@withLock DomainResult.Err(DomainError.Conflict.of("variable_scope", scopeKey.toString(), setOf("scopeEpoch"), "Scope epoch expired"))
            stateMutex.withLock {
                lastEpochByScope[scopeKey] = maxOf(lastEpochByScope[scopeKey] ?: Long.MIN_VALUE, scopeEpoch)
                DomainResult.Ok(snapshot(scopeKey, scopeEpoch, cells[scopeKey]))
            }
        }
    }

    override suspend fun write(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, data: RawJsonDocument): DomainResult<VariableCommitResult> {
        val lock = lockFor(scopeKey)
        return lock.withLock {
            if (isRevoked(scopeEpoch)) return@withLock DomainResult.Ok(VariableCommitResult.ExpiredEpoch(scopeEpoch))
            stateMutex.withLock {
                lastEpochByScope[scopeKey] = maxOf(lastEpochByScope[scopeKey] ?: Long.MIN_VALUE, scopeEpoch)
                val current = snapshot(scopeKey, scopeEpoch, cells[scopeKey])
                if (baseRevision != current.revision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(current))
                val next = current.copy(revision = current.revision + 1, data = data)
                cells[scopeKey] = Cell(next.revision, data)
                DomainResult.Ok(VariableCommitResult.Committed(next))
            }
        }
    }

    override suspend fun patch(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, patch: RawJsonDocument): DomainResult<VariableCommitResult> {
        val lock = lockFor(scopeKey)
        return lock.withLock {
            if (isRevoked(scopeEpoch)) return@withLock DomainResult.Ok(VariableCommitResult.ExpiredEpoch(scopeEpoch))
            stateMutex.withLock {
                lastEpochByScope[scopeKey] = maxOf(lastEpochByScope[scopeKey] ?: Long.MIN_VALUE, scopeEpoch)
                val current = snapshot(scopeKey, scopeEpoch, cells[scopeKey])
                if (current.revision != baseRevision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(current))
                if (current.data.root !is JsonObject || patch.root !is JsonObject) return@withLock DomainResult.Err(DomainError.Validation("invalid_variable_patch", "Variable patch must be a JSON object"))
                val merged = LinkedHashMap((current.data.root as JsonObject).toMap()).apply { putAll((patch.root as JsonObject).toMap()) }
                val data = RawJsonDocument.fromJsonObject(JsonObject(merged))
                val next = current.copy(revision = current.revision + 1, data = data)
                cells[scopeKey] = Cell(next.revision, data)
                DomainResult.Ok(VariableCommitResult.Committed(next))
            }
        }
    }

    /** Retires the currently issued epoch for one stable scope while preserving its data. */
    suspend fun bumpScopeEpoch(scopeKey: ScopeKey): Long = stateMutex.withLock {
        val current = lastEpochByScope[scopeKey] ?: 0L
        if (current > 0) revokedEpochs += current
        current + 1L
    }

    /** Permanently rejects the epoch for every scope and leaves stable data intact. */
    suspend fun revokeEpoch(scopeEpoch: Long): Int = stateMutex.withLock {
        val alreadyRevoked = scopeEpoch in revokedEpochs
        revokedEpochs += scopeEpoch
        if (alreadyRevoked) 0 else lastEpochByScope.count { it.value == scopeEpoch }
    }
}
