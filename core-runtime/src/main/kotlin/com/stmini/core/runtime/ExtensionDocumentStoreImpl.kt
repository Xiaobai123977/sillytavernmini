package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** In-memory, namespace-preserving implementation. The raw document is retained verbatim between edits. */
class ExtensionDocumentStoreImpl : ExtensionDocumentStore {
    private data class Key(val extensionId: String, val namespace: String)
    private data class Cell(val epoch: Long, val revision: Long, val document: RawJsonDocument)
    private val mutex = Mutex()
    private val cells = mutableMapOf<Key, Cell>()
    private val epochs = mutableMapOf<Key, Long>()
    private val revokedEpochs = mutableSetOf<Long>()

    override suspend fun read(extensionId: String, namespace: String, scopeEpoch: Long): DomainResult<RawJsonDocument?> =
        when (val result = readSnapshot(extensionId, namespace, scopeEpoch)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(result.value.document)
        }

    override suspend fun readSnapshot(extensionId: String, namespace: String, scopeEpoch: Long): DomainResult<ExtensionDocumentSnapshot> = mutex.withLock {
        val key = Key(extensionId, namespace)
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch was revoked"))
        val epoch = epochs[key] ?: scopeEpoch.also { epochs[key] = it }
        if (scopeEpoch != epoch) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch expired"))
        val cell = cells[key]
        DomainResult.Ok(ExtensionDocumentSnapshot(cell?.document, epoch, cell?.revision ?: 0L))
    }

    override suspend fun write(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long, document: RawJsonDocument): DomainResult<VariableCommitResult> = mutex.withLock {
        val key = Key(extensionId, namespace)
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch was revoked"))
        val epoch = epochs[key] ?: scopeEpoch.also { epochs[key] = it }
        if (scopeEpoch != epoch) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch expired"))
        val current = cells[key]
        val revision = current?.revision ?: 0L
        val snapshot = VariableSnapshot(ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = extensionId), epoch, revision, current?.document ?: RawJsonDocument.empty())
        if (baseRevision != revision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(snapshot))
        val merged = mergeObjects(current?.document?.root, document.root)
        val nextDocument = RawJsonDocument.of(merged)
        val next = VariableSnapshot(snapshot.scopeKey, epoch, revision + 1, nextDocument)
        cells[key] = Cell(epoch, next.revision, nextDocument)
        DomainResult.Ok(VariableCommitResult.Committed(next))
    }

    override suspend fun delete(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long): DomainResult<VariableCommitResult> = mutex.withLock {
        val key = Key(extensionId, namespace)
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch was revoked"))
        val epoch = epochs[key] ?: scopeEpoch.also { epochs[key] = it }
        if (scopeEpoch != epoch) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch expired"))
        val current = cells[key]
        val revision = current?.revision ?: 0L
        val snapshot = VariableSnapshot(ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = extensionId), epoch, revision, current?.document ?: RawJsonDocument.empty())
        if (baseRevision != revision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(snapshot))
        cells.remove(key)
        DomainResult.Ok(VariableCommitResult.Committed(snapshot.copy(revision = revision + 1, data = RawJsonDocument.empty())))
    }

    suspend fun readRaw(extensionId: String, scopeEpoch: Long): DomainResult<RawJsonDocument> = mutex.withLock {
        val matches = cells.filterKeys { it.extensionId == extensionId }
        if (matches.values.any { it.epoch != scopeEpoch }) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", extensionId, setOf("scopeEpoch"), "Scope epoch expired"))
        val root = linkedMapOf<String, JsonElement>()
        matches.forEach { (key, value) -> root[key.namespace] = value.document.root }
        DomainResult.Ok(RawJsonDocument.fromJsonObject(JsonObject(root)))
    }

    suspend fun revokeEpoch(scopeEpoch: Long): Int = mutex.withLock {
        revokedEpochs += scopeEpoch
        val keys = (epochs.filterValues { it == scopeEpoch }.keys + cells.filterValues { it.epoch == scopeEpoch }.keys).toSet()
        keys.forEach { key -> cells.remove(key); epochs.remove(key) }
        keys.size
    }

    private fun mergeObjects(existing: JsonElement?, incoming: JsonElement): JsonElement {
        if (existing !is JsonObject || incoming !is JsonObject) return incoming
        val result = LinkedHashMap(existing)
        incoming.forEach { (key, value) -> result[key] = mergeObjects(existing[key], value) }
        return JsonObject(result)
    }

    suspend fun writeNamespace(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long, document: RawJsonDocument) = write(extensionId, namespace, scopeEpoch, baseRevision, document)
    suspend fun readNamespace(extensionId: String, namespace: String, scopeEpoch: Long) = read(extensionId, namespace, scopeEpoch)
    suspend fun deleteNamespaceField(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long) = delete(extensionId, namespace, scopeEpoch, baseRevision)
    suspend fun writeRaw(extensionId: String, scopeEpoch: Long, raw: RawJsonDocument): DomainResult<Unit> = mutex.withLock {
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", extensionId, setOf("scopeEpoch"), "Scope epoch was revoked"))
        val obj = raw.root as? JsonObject ?: return@withLock DomainResult.Err(DomainError.Validation("invalid_extension_document", "Raw extension document must be an object"))
        val prior = cells.filterKeys { it.extensionId == extensionId }
        if (prior.values.any { it.epoch != scopeEpoch }) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", extensionId, setOf("scopeEpoch"), "Scope epoch expired"))
        prior.keys.forEach(cells::remove)
        obj.forEach { (name, element) ->
            val key = Key(extensionId, name)
            val rev = (epochs[key] ?: scopeEpoch).let { cells[key]?.revision ?: 0L } + 1L
            epochs[key] = scopeEpoch
            cells[key] = Cell(scopeEpoch, rev, RawJsonDocument.of(element))
        }
        DomainResult.Ok(Unit)
    }
}
