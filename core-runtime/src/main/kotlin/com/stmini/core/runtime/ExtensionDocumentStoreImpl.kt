package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

private const val SCHEMA_EXTENSION_ID = "__stmini_variable_schemas__"

/** In-memory, namespace-preserving implementation. The raw document is retained verbatim between edits. */
class ExtensionDocumentStoreImpl(private val persistence: RuntimeStatePersistencePort? = null) : ExtensionDocumentStore {
    private data class Key(val extensionId: String, val namespace: String)
    private data class Cell(val epoch: Long, val revision: Long, val document: RawJsonDocument)
    private val mutex = Mutex()
    private val cells = mutableMapOf<Key, Cell>()
    private val epochs = mutableMapOf<Key, Long>()
    private val revokedEpochs = mutableSetOf<Long>()
    private var loaded = false

    private suspend fun ensureLoaded() = mutex.withLock {
        if (loaded) return@withLock
        persistence?.load("extension-documents")?.let { bytes -> runCatching {
            Json.parseToJsonElement(bytes.decodeToString()).jsonArray.forEach { element ->
                val item = element.jsonObject
                val key = Key(item.getValue("extensionId").jsonPrimitive.content, item.getValue("namespace").jsonPrimitive.content)
                cells[key] = Cell(0L, item.getValue("revision").jsonPrimitive.long, RawJsonDocument.of(item.getValue("document")))
            }
        } }
        loaded = true
    }

    private suspend fun persistLocked() {
        val entries = cells.map { (key, cell) -> buildJsonObject {
            put("extensionId", key.extensionId); put("namespace", key.namespace)
            put("revision", cell.revision); put("document", cell.document.root)
        } }
        persistence?.save("extension-documents", JsonArray(entries).toString().toByteArray())
    }

    override suspend fun read(extensionId: String, namespace: String, scopeEpoch: Long): DomainResult<RawJsonDocument?> =
        when (val result = readSnapshot(extensionId, namespace, scopeEpoch)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(result.value.document)
        }

    override suspend fun readSnapshot(extensionId: String, namespace: String, scopeEpoch: Long): DomainResult<ExtensionDocumentSnapshot> {
        ensureLoaded()
        return mutex.withLock {
        val key = Key(extensionId, namespace)
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch was revoked"))
        val epoch = epochs[key] ?: scopeEpoch.also { epochs[key] = it }
        if (scopeEpoch != epoch) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch expired"))
        val cell = cells[key]
        DomainResult.Ok(ExtensionDocumentSnapshot(cell?.document, epoch, cell?.revision ?: 0L))
        }
    }

    override suspend fun write(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long, document: RawJsonDocument): DomainResult<VariableCommitResult> {
        ensureLoaded()
        return mutex.withLock {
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
        persistLocked()
        DomainResult.Ok(VariableCommitResult.Committed(next))
        }
    }

    override suspend fun delete(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long): DomainResult<VariableCommitResult> {
        ensureLoaded()
        return mutex.withLock {
        val key = Key(extensionId, namespace)
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch was revoked"))
        val epoch = epochs[key] ?: scopeEpoch.also { epochs[key] = it }
        if (scopeEpoch != epoch) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", "$extensionId/$namespace", setOf("scopeEpoch"), "Scope epoch expired"))
        val current = cells[key]
        val revision = current?.revision ?: 0L
        val snapshot = VariableSnapshot(ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = extensionId), epoch, revision, current?.document ?: RawJsonDocument.empty())
        if (baseRevision != revision) return@withLock DomainResult.Ok(VariableCommitResult.Conflict(snapshot))
        cells.remove(key)
        persistLocked()
        DomainResult.Ok(VariableCommitResult.Committed(snapshot.copy(revision = revision + 1, data = RawJsonDocument.empty())))
        }
    }

    suspend fun readRaw(extensionId: String, scopeEpoch: Long): DomainResult<RawJsonDocument> {
        ensureLoaded()
        return mutex.withLock {
        val matches = cells.filterKeys { it.extensionId == extensionId }
        if (matches.values.any { it.epoch != 0L && it.epoch != scopeEpoch }) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", extensionId, setOf("scopeEpoch"), "Scope epoch expired"))
        val root = linkedMapOf<String, JsonElement>()
        matches.forEach { (key, value) -> root[key.namespace] = value.document.root }
        DomainResult.Ok(RawJsonDocument.fromJsonObject(JsonObject(root)))
        }
    }

    suspend fun revokeEpoch(scopeEpoch: Long): Int = mutex.withLock {
        revokedEpochs += scopeEpoch
        val keys = (epochs.filterValues { it == scopeEpoch }.keys + cells.filterValues { it.epoch == scopeEpoch }.keys)
            .filterNot(::isSchemaKey).toSet()
        keys.forEach(epochs::remove)
        keys.size
    }

    suspend fun reloadFromStore() {
        mutex.withLock {
            cells.clear()
            epochs.clear()
            loaded = false
        }
        ensureLoaded()
    }

    private fun isSchemaKey(key: Key): Boolean = key.extensionId == SCHEMA_EXTENSION_ID

    private fun mergeObjects(existing: JsonElement?, incoming: JsonElement): JsonElement {
        if (existing !is JsonObject || incoming !is JsonObject) return incoming
        val result = LinkedHashMap(existing)
        incoming.forEach { (key, value) -> result[key] = mergeObjects(existing[key], value) }
        return JsonObject(result)
    }


    // ---- Persisted variable JSON Schema rules (global/preset/character/chat/message) ----

    suspend fun registerVariableSchema(key: VariableSchemaKey, schema: RawJsonDocument, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord> {
        if (schema.root !is JsonObject) {
            return DomainResult.Err(DomainError.Validation("invalid_variable_schema", "Variable schema must be a JSON object"))
        }
        ensureLoaded()
        return mutex.withLock {
            if (scopeEpoch != 0L && scopeEpoch in revokedEpochs) {
                return@withLock DomainResult.Err(DomainError.Conflict.of("variable_schema", key.storageKey(), setOf("scopeEpoch"), "Scope epoch was revoked"))
            }
            val storage = Key(SCHEMA_EXTENSION_ID, key.storageKey())
            val nextRevision = (cells[storage]?.revision ?: 0L) + 1L
            val copy = RawJsonDocument.of(schema.root)
            cells[storage] = Cell(0L, nextRevision, copy)
            persistLocked()
            DomainResult.Ok(VariableSchemaRecord(key, copy, nextRevision))
        }
    }

    suspend fun registerVariableSchema(scope: ScopeKey, schema: RawJsonDocument, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord> {
        val key = VariableSchemaKey.of(scope)
            ?: return DomainResult.Err(DomainError.Validation("unsupported_variable_schema_scope", "Variable schemas support global/preset/character/chat/message scopes"))
        return registerVariableSchema(key, schema, scopeEpoch)
    }

    suspend fun getVariableSchema(key: VariableSchemaKey, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord?> {
        ensureLoaded()
        return mutex.withLock {
            if (scopeEpoch != 0L && scopeEpoch in revokedEpochs) {
                return@withLock DomainResult.Err(DomainError.Conflict.of("variable_schema", key.storageKey(), setOf("scopeEpoch"), "Scope epoch was revoked"))
            }
            val cell = cells[Key(SCHEMA_EXTENSION_ID, key.storageKey())]
                ?: return@withLock DomainResult.Ok(null)
            DomainResult.Ok(VariableSchemaRecord(key, cell.document, cell.revision))
        }
    }

    /** Resolves the most specific persisted rule (exact owner) and falls back to the kind-level rule. */
    suspend fun resolveVariableSchema(key: VariableSchemaKey, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord?> =
        when (val exact = getVariableSchema(key, scopeEpoch)) {
            is DomainResult.Err -> exact
            is DomainResult.Ok -> if (exact.value != null) exact else getVariableSchema(key.fallback(), scopeEpoch)
        }

    suspend fun removeVariableSchema(key: VariableSchemaKey, scopeEpoch: Long = 0L): DomainResult<Boolean> {
        ensureLoaded()
        return mutex.withLock {
            if (scopeEpoch != 0L && scopeEpoch in revokedEpochs) {
                return@withLock DomainResult.Err(DomainError.Conflict.of("variable_schema", key.storageKey(), setOf("scopeEpoch"), "Scope epoch was revoked"))
            }
            val removed = cells.remove(Key(SCHEMA_EXTENSION_ID, key.storageKey())) != null
            if (removed) persistLocked()
            DomainResult.Ok(removed)
        }
    }

    fun validateAgainstSchema(data: RawJsonDocument, schema: RawJsonDocument): VariableSchemaValidation =
        VariableSchemaValidator.validate(data, schema)

    suspend fun writeNamespace(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long, document: RawJsonDocument) = write(extensionId, namespace, scopeEpoch, baseRevision, document)
    suspend fun readNamespace(extensionId: String, namespace: String, scopeEpoch: Long) = read(extensionId, namespace, scopeEpoch)
    suspend fun deleteNamespaceField(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long) = delete(extensionId, namespace, scopeEpoch, baseRevision)
    suspend fun writeRaw(extensionId: String, scopeEpoch: Long, raw: RawJsonDocument): DomainResult<Unit> {
        ensureLoaded()
        return mutex.withLock {
        if (scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", extensionId, setOf("scopeEpoch"), "Scope epoch was revoked"))
        val obj = raw.root as? JsonObject ?: return@withLock DomainResult.Err(DomainError.Validation("invalid_extension_document", "Raw extension document must be an object"))
        val prior = cells.filterKeys { it.extensionId == extensionId }
        if (prior.values.any { it.epoch != 0L && it.epoch != scopeEpoch }) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_document", extensionId, setOf("scopeEpoch"), "Scope epoch expired"))
        prior.keys.forEach(cells::remove)
        obj.forEach { (name, element) ->
            val key = Key(extensionId, name)
            val rev = (epochs[key] ?: scopeEpoch).let { cells[key]?.revision ?: 0L } + 1L
            epochs[key] = scopeEpoch
            cells[key] = Cell(scopeEpoch, rev, RawJsonDocument.of(element))
        }
        persistLocked()
        DomainResult.Ok(Unit)
        }
    }
}
