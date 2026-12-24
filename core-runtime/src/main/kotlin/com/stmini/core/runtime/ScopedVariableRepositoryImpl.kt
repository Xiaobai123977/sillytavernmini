package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Stores data by the stable ScopeKey identity. Runtime epochs authorize access to that
 * identity and are revoked independently, so a new host can continue using shared data.
 */
class ScopedVariableRepositoryImpl(private val persistence: RuntimeStatePersistencePort? = null) : ScopedVariableRepository {
    private data class Cell(val revision: Long, val data: RawJsonDocument)
    private val stateMutex = Mutex()
    private val cells = mutableMapOf<ScopeKey, Cell>()
    private val locks = mutableMapOf<ScopeKey, Mutex>()
    private val revokedEpochs = mutableSetOf<Long>()
    private val lastEpochByScope = mutableMapOf<ScopeKey, Long>()
    private val loadedScopes = mutableSetOf<ScopeKey>()

    private fun storageKey(key: ScopeKey): String {
        val identity = buildString {
            append(key.kind.name).append('|').append(key.chatId?.value).append('|').append(key.messageId?.value)
            append('|').append(key.swipeId).append('|').append(key.characterId?.value).append('|').append(key.presetId?.value)
            append('|').append(key.scriptId).append('|').append(key.extensionId).append('|').append(key.scopeId)
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "variable-$digest"
    }

    private suspend fun ensureScopeLoaded(key: ScopeKey) = stateMutex.withLock {
        if (key in loadedScopes) return@withLock
        persistence?.load(storageKey(key))?.let { bytes -> runCatching {
            val item = kotlinx.serialization.json.Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val revision = item.getValue("revision").jsonPrimitive.long
            val data = RawJsonDocument.of(item.getValue("data"))
            cells[key] = Cell(revision, data)
        } }
        loadedScopes += key
    }

    private suspend fun persistScope(key: ScopeKey, cell: Cell) {
        val bytes = kotlinx.serialization.json.buildJsonObject {
            put("revision", kotlinx.serialization.json.JsonPrimitive(cell.revision))
            put("data", cell.data.root)
        }.toString().toByteArray()
        persistence?.save(storageKey(key), bytes)
    }

    private suspend fun lockFor(key: ScopeKey): Mutex = stateMutex.withLock { locks.getOrPut(key) { Mutex() } }
    private fun snapshot(key: ScopeKey, epoch: Long, cell: Cell?) = VariableSnapshot(key, epoch, cell?.revision ?: 0L, cell?.data ?: RawJsonDocument.empty())
    private suspend fun isRevoked(epoch: Long): Boolean = stateMutex.withLock { epoch in revokedEpochs }

    override suspend fun read(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<VariableSnapshot> {
        ensureScopeLoaded(scopeKey)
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
        ensureScopeLoaded(scopeKey)
        val lock = lockFor(scopeKey)
        return lock.withLock {
            if (isRevoked(scopeEpoch)) return@withLock DomainResult.Ok(VariableCommitResult.ExpiredEpoch(scopeEpoch))
            stateMutex.withLock {
                lastEpochByScope[scopeKey] = maxOf(lastEpochByScope[scopeKey] ?: Long.MIN_VALUE, scopeEpoch)
                val current = snapshot(scopeKey, scopeEpoch, cells[scopeKey])
                if (baseRevision != current.revision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(current))
                val next = current.copy(revision = current.revision + 1, data = data)
                val cell = Cell(next.revision, data)
                cells[scopeKey] = cell
                persistScope(scopeKey, cell)
                DomainResult.Ok(VariableCommitResult.Committed(next))
            }
        }
    }

    override suspend fun patch(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, patch: RawJsonDocument): DomainResult<VariableCommitResult> {
        ensureScopeLoaded(scopeKey)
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
                val cell = Cell(next.revision, data)
                cells[scopeKey] = cell
                persistScope(scopeKey, cell)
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

    /** Returns a non-revoked epoch suitable for native host UI reads/writes without mutating revocation state. */
    suspend fun activeEpochFor(scopeKey: ScopeKey): Long = stateMutex.withLock {
        val last = lastEpochByScope[scopeKey]
        if (last != null && last !in revokedEpochs) last
        else (maxOf(last ?: 0L, revokedEpochs.maxOrNull() ?: 0L)) + 1L
    }

    suspend fun reloadFromStore() = stateMutex.withLock {
        cells.clear()
        loadedScopes.clear()
    }
}
