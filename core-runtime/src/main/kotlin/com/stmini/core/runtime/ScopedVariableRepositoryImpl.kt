package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

class ScopedVariableRepositoryImpl : ScopedVariableRepository {
    private data class Cell(val epoch: Long, val revision: Long, val data: RawJsonDocument)
    private val stateMutex = Mutex()
    private val cells = mutableMapOf<ScopeKey, Cell>()
    private val epochs = mutableMapOf<ScopeKey, Long>()
    private val locks = mutableMapOf<ScopeKey, Mutex>()

    private suspend fun lockFor(key: ScopeKey): Mutex = stateMutex.withLock { locks.getOrPut(key) { Mutex() } }
    private fun snapshot(key: ScopeKey, epoch: Long, cell: Cell?) = VariableSnapshot(key, epoch, cell?.revision ?: 0L, cell?.data ?: RawJsonDocument.empty())

    override suspend fun read(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<VariableSnapshot> {
        val lock = lockFor(scopeKey)
        return lock.withLock {
            stateMutex.withLock {
                val epoch = epochs[scopeKey] ?: scopeEpoch.also { epochs[scopeKey] = it }
                if (epoch != scopeEpoch) DomainResult.Err(DomainError.Conflict.of("variable_scope", scopeKey.toString(), setOf("scopeEpoch"), "Scope epoch expired"))
                else DomainResult.Ok(snapshot(scopeKey, epoch, cells[scopeKey]))
            }
        }
    }

    override suspend fun write(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, data: RawJsonDocument): DomainResult<VariableCommitResult> {
        val lock = lockFor(scopeKey)
        return lock.withLock {
            stateMutex.withLock {
                val epoch = epochs[scopeKey] ?: scopeEpoch.also { epochs[scopeKey] = it }
                if (epoch != scopeEpoch) return@withLock DomainResult.Err(DomainError.Conflict.of("variable_scope", scopeKey.toString(), setOf("scopeEpoch"), "Scope epoch expired"))
                val current = snapshot(scopeKey, epoch, cells[scopeKey])
                if (baseRevision != current.revision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(current))
                val next = current.copy(revision = current.revision + 1, data = data)
                cells[scopeKey] = Cell(epoch, next.revision, data)
                DomainResult.Ok(VariableCommitResult.Committed(next))
            }
        }
    }

    override suspend fun patch(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, patch: RawJsonDocument): DomainResult<VariableCommitResult> {
        val lock = lockFor(scopeKey)
        return lock.withLock {
            stateMutex.withLock {
                val epoch = epochs[scopeKey] ?: scopeEpoch.also { epochs[scopeKey] = it }
                if (epoch != scopeEpoch) return@withLock DomainResult.Err(DomainError.Conflict.of("variable_scope", scopeKey.toString(), setOf("scopeEpoch"), "Scope epoch expired"))
                val current = snapshot(scopeKey, epoch, cells[scopeKey])
                if (current.revision != baseRevision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(current))
                if (current.data.root !is JsonObject || patch.root !is JsonObject) return@withLock DomainResult.Err(DomainError.Validation("invalid_variable_patch", "Variable patch must be a JSON object"))
                val merged = LinkedHashMap((current.data.root as JsonObject).toMap()).apply { putAll((patch.root as JsonObject).toMap()) }
                val data = RawJsonDocument.fromJsonObject(JsonObject(merged))
                val next = current.copy(revision = current.revision + 1, data = data)
                cells[scopeKey] = Cell(epoch, next.revision, data)
                DomainResult.Ok(VariableCommitResult.Committed(next))
            }
        }
    }

    /** Advances one scope to a new epoch and clears its prior in-memory values. */
    suspend fun bumpScopeEpoch(scopeKey: ScopeKey): Long = stateMutex.withLock {
        val epoch = (epochs[scopeKey] ?: cells[scopeKey]?.epoch ?: 0L) + 1L
        epochs[scopeKey] = epoch
        cells.remove(scopeKey)
        epoch
    }

    /** Invalidates every scope currently using this epoch and advances each beyond it. */
    suspend fun revokeEpoch(scopeEpoch: Long): Int = stateMutex.withLock {
        val keys = (epochs.keys + cells.keys).distinct().filter { (epochs[it] ?: cells[it]?.epoch) == scopeEpoch }
        keys.forEach { key -> epochs[key] = scopeEpoch + 1; cells.remove(key) }
        keys.size
    }
}
