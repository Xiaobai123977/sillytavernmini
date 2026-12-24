package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.nio.charset.StandardCharsets

private data class StoredAsset(
    val id: String,
    val name: String,
    val revision: Long,
    val updatedAtEpochMs: Long,
    val document: RawJsonDocument,
    val kind: String? = null,
)

private class JvmJsonAssetRepository<S, D>(
    private val store: RecoverableBlobStore,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val key: String,
    private val idPrefix: String,
    private val kind: String,
    private val summaryOf: (StoredAsset) -> S,
    private val detailOf: (StoredAsset) -> D,
    private val transactionRunner: JvmAssetTransactionRunner?,
) {
    private data class RepositorySnapshot<S>(
        val assets: List<StoredAsset>,
        val items: List<S>,
    )

    private val mutex = Mutex()
    private var assets = loadAssets()
    private val _items = MutableStateFlow(sortedSummaries(assets))

    init {
        transactionRunner?.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = RepositorySnapshot(assets.toList(), _items.value.toList())

            override fun restore(snapshot: Any) {
                @Suppress("UNCHECKED_CAST")
                val saved = snapshot as RepositorySnapshot<S>
                assets = saved.assets
                _items.value = saved.items
            }

            override fun commit() {
                _items.value = assets.map(summaryOf)
            }
        })
    }

    val items: StateFlow<List<S>> = _items.asStateFlow()

    suspend fun reloadFromStore() = mutex.withLock {
        assets = loadAssets()
        _items.value = sortedSummaries(assets)
    }

    suspend fun getAsset(id: String): DomainResult<D> = mutex.withLock {
        val asset = assets.firstOrNull { it.id == id } ?: return@withLock notFound(kind, id)
        DomainResult.Ok(detailOf(asset))
    }

    suspend fun listAssets(page: PageRequest, pageKey: (S) -> PageKey): DomainResult<PageResult<S>> = mutex.withLock {
        paginate(_items.value, page, pageKey)
    }

    suspend fun createAsset(name: String, document: RawJsonDocument, assetKind: String? = null): DomainResult<D> {
        val validName = validateName(name) ?: return DomainResult.Err(DomainError.Validation("invalid_name", "Name cannot be blank"))
        return write { current ->
            val id = ids.nextId(idPrefix)
            if (current.any { it.id == id }) {
                return@write DomainResult.Err(DomainError.IntegrityFailed("duplicate_id", "Generated duplicate id $id"))
            }
            val asset = StoredAsset(id, validName, 0L, clock.nowEpochMs(), document, assetKind)
            val updated = current + asset
            persistAndPublish(updated)
            DomainResult.Ok(detailOf(asset))
        }
    }

    suspend fun importAsset(
        rawJson: String,
        nameHint: String?,
        assetKind: String? = null,
        importedName: (RawJsonDocument) -> String? = ::documentName,
    ): DomainResult<D> {
        val document = try {
            RawJsonDocument.fromJsonString(rawJson)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            return DomainResult.Err(DomainError.Validation("invalid_json", "Invalid JSON document"))
        }
        val name = nameHint?.takeIf { it.isNotBlank() } ?: importedName(document) ?: "Imported"
        return createAsset(name, document, assetKind)
    }

    suspend fun exportAsset(id: String): DomainResult<String> = mutex.withLock {
        val asset = assets.firstOrNull { it.id == id } ?: return@withLock notFound(kind, id)
        DomainResult.Ok(Json.encodeToString(JsonElement.serializer(), asset.document.root))
    }

    suspend fun patchAsset(id: String, patch: FieldPatch): DomainResult<D> = write { current ->
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return@write notFound(kind, id)
        val currentAsset = current[index]
        when (val result = applyPatchAtCurrentRevision(patch, currentAsset.revision, currentAsset.document, kind, id)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                val updatedDocument = result.value.document
                val updated = currentAsset.copy(
                    name = documentName(updatedDocument) ?: currentAsset.name,
                    revision = result.value.revision,
                    updatedAtEpochMs = clock.nowEpochMs(),
                    document = updatedDocument,
                )
                val next = current.toMutableList().also { it[index] = updated }
                persistAndPublish(next)
                DomainResult.Ok(detailOf(updated))
            }
        }
    }

    suspend fun deleteAsset(id: String): DomainResult<Unit> = write { current ->
        if (current.none { it.id == id }) return@write notFound(kind, id)
        persistAndPublish(current.filterNot { it.id == id })
        DomainResult.Ok(Unit)
    }

    private suspend fun <T> write(block: suspend (List<StoredAsset>) -> DomainResult<T>): DomainResult<T> = mutex.withLock {
        try {
            block(assets)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            DomainResult.Err(DomainError.IntegrityFailed("storage_write_failed", failure.message ?: "Storage write failed"))
        }
    }

    private suspend fun persistAndPublish(next: List<StoredAsset>) {
        val normalized = next.sortedWith(compareByDescending<StoredAsset> { it.updatedAtEpochMs }.thenBy { it.id })
        val encoded = encodeAssets(normalized).toByteArray(StandardCharsets.UTF_8)
        if (transactionRunner?.stage(store, key, encoded) == true) {
            assets = normalized
            return
        }
        store.put(key, encoded)
        assets = normalized
        _items.value = normalized.map(summaryOf)
    }

    private fun loadAssets(): List<StoredAsset> {
        val bytes = store.read(key) ?: return emptyList()
        val root = try {
            Json.parseToJsonElement(bytes.toString(StandardCharsets.UTF_8)).jsonObject
        } catch (failure: Throwable) {
            throw IllegalStateException("Invalid persisted $kind repository data", failure)
        }
        val records = root["records"]?.jsonArray ?: return emptyList()
        return records.map { element ->
            val record = element.jsonObject
            try {
                StoredAsset(
                    id = record.getString("id"),
                    name = record.getString("name"),
                    revision = record.getLong("revision"),
                    updatedAtEpochMs = record.getLong("updatedAtEpochMs"),
                    document = RawJsonDocument.of(record.getValue("document")),
                    kind = record["kind"]?.let { if (it is JsonNull) null else it.jsonPrimitive.content },
                )
            } catch (failure: Throwable) {
                throw IllegalStateException("Invalid persisted $kind repository record", failure)
            }
        }.sortedWith(compareByDescending<StoredAsset> { it.updatedAtEpochMs }.thenBy { it.id })
    }

    private fun sortedSummaries(items: List<StoredAsset>): List<S> =
        items.sortedWith(compareByDescending<StoredAsset> { it.updatedAtEpochMs }.thenBy { it.id }).map(summaryOf)

    private fun encodeAssets(items: List<StoredAsset>): String = buildJsonObject {
        putJsonArray("records") {
            items.forEach { asset ->
                add(buildJsonObject {
                    put("id", asset.id)
                    put("name", asset.name)
                    put("revision", asset.revision)
                    put("updatedAtEpochMs", asset.updatedAtEpochMs)
                    if (asset.kind == null) put("kind", JsonNull) else put("kind", asset.kind)
                    put("document", asset.document.root)
                })
            }
        }
    }.let { Json.encodeToString(JsonElement.serializer(), it) }

    private fun validateName(name: String): String? = name.trim().takeIf { it.isNotEmpty() }
}

class JvmWorldbookRepository(
    store: RecoverableBlobStore,
    clock: Clock,
    ids: IdGenerator,
    transactionRunner: JvmAssetTransactionRunner? = null,
) : WorldbookRepository {
    private val delegate = JvmJsonAssetRepository<WorldbookSummary, WorldbookDetail>(
        store, clock, ids, "repository.worldbooks", "worldbook", "worldbook",
        summaryOf = { asset ->
            WorldbookSummary(
                WorldbookId(asset.id), asset.name, entryCount(asset.document),
                asset.revision, asset.updatedAtEpochMs,
            )
        },
        detailOf = { asset ->
            WorldbookDetail(
                WorldbookSummary(
                    WorldbookId(asset.id), asset.name, entryCount(asset.document),
                    asset.revision, asset.updatedAtEpochMs,
                ),
                asset.document,
            )
        },
        transactionRunner,
    )

    override val worldbooks: StateFlow<List<WorldbookSummary>> = delegate.items
    override suspend fun listPage(page: PageRequest) = delegate.listAssets(page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    override suspend fun get(id: WorldbookId) = delegate.getAsset(id.value)
    override suspend fun create(name: String) = delegate.createAsset(name, namedDocument(name, "entries", JsonArray(emptyList())))
    override suspend fun importJson(rawJson: String, nameHint: String?) = delegate.importAsset(rawJson, nameHint)
    override suspend fun exportJson(id: WorldbookId) = delegate.exportAsset(id.value)
    override suspend fun patch(id: WorldbookId, patch: FieldPatch) = delegate.patchAsset(id.value, patch)
    override suspend fun delete(id: WorldbookId) = delegate.deleteAsset(id.value)
    suspend fun reloadFromStore() = delegate.reloadFromStore()
}

class JvmPresetRepository(
    store: RecoverableBlobStore,
    clock: Clock,
    ids: IdGenerator,
    transactionRunner: JvmAssetTransactionRunner? = null,
) : PresetRepository {
    private val delegate = JvmJsonAssetRepository<PresetSummary, PresetDetail>(
        store, clock, ids, "repository.presets", "preset", "preset",
        summaryOf = { asset ->
            PresetSummary(
                PresetId(asset.id), asset.name, presetKind(asset.kind), false,
                asset.revision, asset.updatedAtEpochMs,
            )
        },
        detailOf = { asset ->
            PresetDetail(
                PresetSummary(
                    PresetId(asset.id), asset.name, presetKind(asset.kind), false,
                    asset.revision, asset.updatedAtEpochMs,
                ),
                asset.document,
            )
        },
        transactionRunner,
    )

    override val presets: StateFlow<List<PresetSummary>> = delegate.items
    override suspend fun listPage(page: PageRequest) = delegate.listAssets(page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    override suspend fun get(id: PresetId) = delegate.getAsset(id.value)
    override suspend fun create(name: String, kind: PresetKind) = delegate.createAsset(name, namedDocument(name), kind.name)
    override suspend fun importJson(rawJson: String, kind: PresetKind) = delegate.importAsset(rawJson, null, kind.name)
    override suspend fun exportJson(id: PresetId) = delegate.exportAsset(id.value)
    override suspend fun patch(id: PresetId, patch: FieldPatch) = delegate.patchAsset(id.value, patch)
    override suspend fun delete(id: PresetId) = delegate.deleteAsset(id.value)
    suspend fun reloadFromStore() = delegate.reloadFromStore()
}

class JvmRegexRepository(
    store: RecoverableBlobStore,
    clock: Clock,
    ids: IdGenerator,
    transactionRunner: JvmAssetTransactionRunner? = null,
) : RegexRepository {
    private val delegate = JvmJsonAssetRepository<RegexScriptSummary, RegexScriptDetail>(
        store, clock, ids, "repository.regex", "regex", "regex script",
        summaryOf = { asset ->
            RegexScriptSummary(
                RegexScriptId(asset.id), asset.name, disabled(asset.document),
                asset.revision, asset.updatedAtEpochMs,
            )
        },
        detailOf = { asset ->
            RegexScriptDetail(
                RegexScriptSummary(
                    RegexScriptId(asset.id), asset.name, disabled(asset.document),
                    asset.revision, asset.updatedAtEpochMs,
                ),
                asset.document,
            )
        },
        transactionRunner,
    )

    override val globalScripts: StateFlow<List<RegexScriptSummary>> = delegate.items
    override suspend fun listPage(page: PageRequest) = delegate.listAssets(page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    override suspend fun get(id: RegexScriptId) = delegate.getAsset(id.value)
    override suspend fun create(name: String) = delegate.createAsset(name, namedDocument(name, "disabled", JsonPrimitive(false)))
    override suspend fun patch(id: RegexScriptId, patch: FieldPatch) = delegate.patchAsset(id.value, patch)
    override suspend fun delete(id: RegexScriptId) = delegate.deleteAsset(id.value)
    suspend fun reloadFromStore() = delegate.reloadFromStore()
}

class JvmQuickReplyRepository(
    store: RecoverableBlobStore,
    clock: Clock,
    ids: IdGenerator,
    transactionRunner: JvmAssetTransactionRunner? = null,
) : QuickReplyRepository {
    private val delegate = JvmJsonAssetRepository<QuickReplySetSummary, QuickReplySetDetail>(
        store, clock, ids, "repository.quick-reply-sets", "quick-reply-set", "quick reply set",
        summaryOf = { asset ->
            QuickReplySetSummary(
                QuickReplySetId(asset.id), asset.name, quickReplyItemCount(asset.document),
                asset.revision, asset.updatedAtEpochMs,
            )
        },
        detailOf = { asset ->
            QuickReplySetDetail(
                QuickReplySetSummary(
                    QuickReplySetId(asset.id), asset.name, quickReplyItemCount(asset.document),
                    asset.revision, asset.updatedAtEpochMs,
                ),
                asset.document,
            )
        },
        transactionRunner,
    )

    override val sets: StateFlow<List<QuickReplySetSummary>> = delegate.items
    override suspend fun listPage(page: PageRequest) = delegate.listAssets(page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    override suspend fun get(id: QuickReplySetId) = delegate.getAsset(id.value)
    override suspend fun create(name: String) = delegate.createAsset(name, namedDocument(name, "qrList", JsonArray(emptyList())))
    override suspend fun importJson(rawJson: String) = delegate.importAsset(rawJson, null)
    override suspend fun exportJson(id: QuickReplySetId) = delegate.exportAsset(id.value)
    override suspend fun patch(id: QuickReplySetId, patch: FieldPatch) = delegate.patchAsset(id.value, patch)
    override suspend fun delete(id: QuickReplySetId) = delegate.deleteAsset(id.value)
    suspend fun reloadFromStore() = delegate.reloadFromStore()
}

class JvmPersonaRepository(
    store: RecoverableBlobStore,
    clock: Clock,
    ids: IdGenerator,
    transactionRunner: JvmAssetTransactionRunner? = null,
) : PersonaRepository {
    private val delegate = JvmJsonAssetRepository<PersonaSummary, PersonaDetail>(
        store, clock, ids, "repository.personas", "persona", "persona",
        summaryOf = { asset ->
            PersonaSummary(
                PersonaId(asset.id), asset.name, isDefault(asset.document),
                asset.revision, asset.updatedAtEpochMs,
            )
        },
        detailOf = { asset ->
            PersonaDetail(
                PersonaSummary(
                    PersonaId(asset.id), asset.name, isDefault(asset.document),
                    asset.revision, asset.updatedAtEpochMs,
                ),
                description(asset.document), asset.document,
            )
        },
        transactionRunner,
    )

    override val personas: StateFlow<List<PersonaSummary>> = delegate.items
    override suspend fun listPage(page: PageRequest) = delegate.listAssets(page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    override suspend fun get(id: PersonaId) = delegate.getAsset(id.value)
    override suspend fun create(name: String) = delegate.createAsset(name, namedDocument(name, "description", JsonPrimitive("")))
    override suspend fun patch(id: PersonaId, patch: FieldPatch) = delegate.patchAsset(id.value, patch)
    override suspend fun delete(id: PersonaId) = delegate.deleteAsset(id.value)
    suspend fun reloadFromStore() = delegate.reloadFromStore()
}

private fun namedDocument(name: String, field: String? = null, value: JsonElement? = null): RawJsonDocument {
    val entries = LinkedHashMap<String, JsonElement>()
    entries["name"] = JsonPrimitive(name)
    if (field != null && value != null) entries[field] = value
    return RawJsonDocument.fromJsonObject(JsonObject(entries))
}

private fun documentName(document: RawJsonDocument): String? =
    (document.root as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

private fun description(document: RawJsonDocument): String =
    (document.root as? JsonObject)?.get("description")?.jsonPrimitive?.contentOrNull ?: ""

private fun isDefault(document: RawJsonDocument): Boolean =
    (document.root as? JsonObject)?.get("isDefault")?.jsonPrimitive?.booleanOrNull ?: false

private fun disabled(document: RawJsonDocument): Boolean =
    (document.root as? JsonObject)?.get("disabled")?.jsonPrimitive?.booleanOrNull ?: false

private fun entryCount(document: RawJsonDocument): Int {
    val root = document.root
    return when (root) {
        is JsonArray -> root.size
        is JsonObject -> when (val entries = root["entries"] ?: root["worldbookEntries"]) {
            is JsonArray -> entries.size
            is JsonObject -> entries.size
            else -> 0
        }
        else -> 0
    }
}

private fun quickReplyItemCount(document: RawJsonDocument): Int {
    val root = document.root as? JsonObject ?: return 0
    val items = root["qrList"] ?: root["items"] ?: root["quickReplies"]
    return when (items) {
        is JsonArray -> items.size
        is JsonObject -> items.size
        else -> 0
    }
}

private fun presetKind(value: String?): PresetKind =
    value?.let { runCatching { PresetKind.valueOf(it) }.getOrNull() } ?: PresetKind.OPENAI

private fun JsonObject.getValue(key: String): JsonElement =
    this[key] ?: throw IllegalArgumentException("Missing $key")

private fun JsonObject.getString(key: String): String = getValue(key).jsonPrimitive.content

private fun JsonObject.getLong(key: String): Long = getValue(key).jsonPrimitive.long
