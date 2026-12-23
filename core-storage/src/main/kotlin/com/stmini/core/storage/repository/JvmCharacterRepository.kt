package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.codec.CardCodecFacade
import com.stmini.core.storage.codec.DecodedAsset
import com.stmini.core.storage.codec.DecodedCard
import com.stmini.core.storage.codec.parseJsonDocument
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import java.nio.charset.StandardCharsets

/** A decoded card keeps its source container and specification metadata alongside its raw fields. */
data class DecodedCharacterCard(
    val document: RawJsonDocument,
    val containerFormat: CardContainerFormat = CardContainerFormat.JSON,
    val specVersion: CardSpecVersion = CardSpecVersion.V3,
    val warnings: List<ImportWarning> = emptyList(),
    val originalContainer: ByteArray? = null,
    val byafPrimaryCharacterPath: String? = null,
    val resolvedAssets: List<DecodedAsset> = emptyList(),
    val mainAssetPath: String? = null,
    val rawJsonBytes: ByteArray = document.root.toString().toByteArray(StandardCharsets.UTF_8),
    val originalJsonDocument: RawJsonDocument? = null,
)

/** Adapters can supply formats such as PNG, CHARX, and BYAF without changing the repository. */
interface CharacterCardCodecPort {
    fun decode(bytes: ByteArray, fileName: String): DomainResult<DecodedCharacterCard>
    fun encode(document: RawJsonDocument, format: CardContainerFormat): DomainResult<ByteArray>
}

/** The default codec reads and writes plain JSON character documents. */
object JsonCharacterCardCodec : CharacterCardCodecPort {
    override fun decode(bytes: ByteArray, fileName: String): DomainResult<DecodedCharacterCard> = try {
        val document = parseJsonDocument(bytes)
        if (document.root !is JsonObject) {
            DomainResult.Err(DomainError.Validation("invalid_character_card", "Character card JSON must be an object"))
        } else {
            DomainResult.Ok(DecodedCharacterCard(document, rawJsonBytes = bytes.copyOf()))
        }
    } catch (failure: Exception) {
        DomainResult.Err(DomainError.Validation("invalid_character_card", failure.message ?: "Invalid character card JSON"))
    }

    override fun encode(document: RawJsonDocument, format: CardContainerFormat): DomainResult<ByteArray> =
        if (format != CardContainerFormat.JSON) {
            DomainResult.Err(DomainError.Validation("unsupported_card_format", "JSON codec supports JSON cards only"))
        } else {
            DomainResult.Ok(document.root.toString().toByteArray(StandardCharsets.UTF_8))
        }
}

class FacadeCharacterCardCodec(private val facade: CardCodecFacade = CardCodecFacade()) : CharacterCardCodecPort {
    override fun decode(bytes: ByteArray, fileName: String): DomainResult<DecodedCharacterCard> = when (val result = facade.decode(bytes, fileName)) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> result.value.let { card ->
            DomainResult.Ok(DecodedCharacterCard(
                card.rawJson, card.format, card.specVersion, card.warnings, card.originalContainer,
                card.byafPrimaryCharacterPath, card.resolvedAssets, card.mainAssetPath, card.rawJsonBytes, card.originalJsonDocument,
            ))
        }
    }

    override fun encode(document: RawJsonDocument, format: CardContainerFormat): DomainResult<ByteArray> =
        facade.encode(DecodedCard(document, document.root.toString().toByteArray(StandardCharsets.UTF_8), format, CardSpecVersion.V3), format)

    fun encode(card: DecodedCharacterCard, document: RawJsonDocument, format: CardContainerFormat): DomainResult<ByteArray> = facade.encode(
        DecodedCard(document, card.rawJsonBytes, card.containerFormat, card.specVersion,
            originalContainer = card.originalContainer,
            byafPrimaryCharacterPath = card.byafPrimaryCharacterPath,
            resolvedAssets = card.resolvedAssets,
            mainAssetPath = card.mainAssetPath,
            originalJsonDocument = card.originalJsonDocument), format)}

/** JVM character storage with optimistic field patches and a durable repository snapshot. */
class JvmCharacterRepository(
    private val blobs: RecoverableBlobStore,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val codec: CharacterCardCodecPort = FacadeCharacterCardCodec(),
    private val transactionRunner: JvmAssetTransactionRunner? = null,
) : CharacterRepository {
    private data class Record(
        val document: RawJsonDocument,
        val rawJsonBytes: ByteArray = document.root.toString().toByteArray(StandardCharsets.UTF_8),
        val revision: Long,
        val updatedAtEpochMs: Long,
        val containerFormat: CardContainerFormat,
        val specVersion: CardSpecVersion,
        val originalContainer: ByteArray? = null,
        val byafPrimaryCharacterPath: String? = null,
        val resolvedAssets: List<DecodedAsset> = emptyList(),
        val mainAssetPath: String? = null,
        val originalJsonDocument: RawJsonDocument? = null,
    )

    private val lock = Any()
    private val mutex = Mutex()
    private val records = linkedMapOf<CharacterId, Record>()
    private val mutableCharacters = MutableStateFlow<List<CharacterSummary>>(emptyList())
    private val changes = MutableStateFlow(0L)
    override val characters: StateFlow<List<CharacterSummary>> = mutableCharacters.asStateFlow()

    init {
        blobs.recoverOnStartup()
        blobs.read(STORAGE_KEY)?.let(::restore)
        publish()
        transactionRunner?.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = synchronized(lock) {
                Snapshot(records.toMap(), mutableCharacters.value, blobs.snapshotContents(setOf(STORAGE_KEY)))
            }

            override fun restore(snapshot: Any) = synchronized(lock) {
                val saved = snapshot as Snapshot
                blobs.restoreContents(saved.blobContents, setOf(STORAGE_KEY))
                records.clear()
                records.putAll(saved.records)
                mutableCharacters.value = saved.characters
                changes.value++
                Unit
            }
        })
    }

    override fun observe(id: CharacterId): Flow<CharacterDetail?> = changes.map {
        synchronized(lock) { records[id]?.let { record -> detail(id, record) } }
    }

    override suspend fun listPage(page: PageRequest, query: String?): DomainResult<PageResult<CharacterSummary>> = mutex.withLock {
        val normalized = query?.trim()?.takeIf(String::isNotEmpty)?.lowercase()
        val items = records.map { (id, record) -> summary(id, record) }
            .filter { normalized == null || it.name.lowercase().contains(normalized) || it.creator.lowercase().contains(normalized) || it.tags.any { tag -> tag.lowercase().contains(normalized) } }
        paginate(items, page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    }

    override suspend fun get(id: CharacterId): DomainResult<CharacterDetail> = mutex.withLock {
        records[id]?.let { DomainResult.Ok(detail(id, it)) } ?: notFound("character", id.value)
    }

    override suspend fun create(name: String, initialFields: Map<String, JsonElement>): DomainResult<CharacterDetail> = mutex.withLock {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return@withLock DomainResult.Err(DomainError.Validation("invalid_name", "Character name cannot be blank"))
        val id = CharacterId(ids.nextId("character"))
        if (id in records) return@withLock DomainResult.Err(DomainError.Conflict.of("character", id.value, setOf("id"), "Character already exists"))
        val fields = linkedMapOf<String, JsonElement>("name" to JsonPrimitive(cleanName))
        initialFields.forEach { (key, value) -> fields[key] = value }
        val data = JsonObject(fields)
        val document = RawJsonDocument.fromJsonObject(buildJsonObject {
            put("spec", "chara_card_v3")
            put("spec_version", "3.0")
            put("data", data)
        })
        val record = Record(document, document.root.toString().toByteArray(StandardCharsets.UTF_8), 0, clock.nowEpochMs(), CardContainerFormat.JSON, CardSpecVersion.V3)
        saveRecord(id, record)?.let { return@withLock it }
        DomainResult.Ok(detail(id, record))
    }

    override suspend fun importBytes(bytes: ByteArray, fileName: String): DomainResult<CardImportResult> = mutex.withLock {
        when (val decoded = codec.decode(bytes.copyOf(), fileName)) {
            is DomainResult.Err -> decoded
            is DomainResult.Ok -> {
                val document = decoded.value.document
                val root = document.root as? JsonObject
                    ?: return@withLock DomainResult.Err(DomainError.Validation("invalid_character_card", "Character card must contain an object"))
                val version = effectiveSpecVersion(document, decoded.value.specVersion)
                val data = projectedData(document, version)
                val requestedName = data.string("name").trim()
                val fallback = fileName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.', fileName).trim()
                val name = requestedName.ifEmpty { fallback.ifEmpty { "Imported character" } }
                val id = CharacterId(ids.nextId("character"))
                if (id in records) return@withLock DomainResult.Err(DomainError.Conflict.of("character", id.value, setOf("id"), "Character already exists"))
                val namedDocument = if (requestedName.isEmpty()) {
                    val patchPath = if (version == CardSpecVersion.V1) listOf("name") else listOf("data", "name")
                    document.patchAt(patchPath, PatchValue.Set.of(JsonPrimitive(name))).let {
                        (it as? DomainResult.Ok)?.value ?: document
                    }
                } else document
                val record = Record(namedDocument, if (requestedName.isEmpty()) namedDocument.root.toString().toByteArray(StandardCharsets.UTF_8) else decoded.value.rawJsonBytes.copyOf(), 0, clock.nowEpochMs(), decoded.value.containerFormat, version, decoded.value.originalContainer?.copyOf(), decoded.value.byafPrimaryCharacterPath, decoded.value.resolvedAssets, decoded.value.mainAssetPath, decoded.value.originalJsonDocument ?: document)
                saveRecord(id, record)?.let { return@withLock it }
                DomainResult.Ok(CardImportResult.of(detail(id, record), decoded.value.warnings))
            }
        }
    }

    override suspend fun importBytes(source: ByteSource, fileName: String): DomainResult<CardImportResult> =
        importBytes(source.readAll(), fileName)

    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray> = mutex.withLock {
        val record = records[id] ?: return@withLock notFound("character", id.value)
        if (codec is FacadeCharacterCardCodec) codec.encode(DecodedCharacterCard(record.document, record.containerFormat, record.specVersion, originalContainer = record.originalContainer, byafPrimaryCharacterPath = record.byafPrimaryCharacterPath, resolvedAssets = record.resolvedAssets, mainAssetPath = record.mainAssetPath, rawJsonBytes = record.rawJsonBytes, originalJsonDocument = record.originalJsonDocument), record.document, format)
        else codec.encode(record.document, format)
    }

    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat, sink: ByteSink): DomainResult<Unit> =
        when (val result = exportBytes(id, format)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> try {
                sink.write(result.value)
                DomainResult.Ok(Unit)
            } catch (failure: Exception) {
                DomainResult.Err(DomainError.IntegrityFailed("card_export_failed", failure.message ?: "Could not write character card"))
            }
        }

    override suspend fun patch(id: CharacterId, patch: FieldPatch): DomainResult<CharacterDetail> = mutex.withLock {
        val current = records[id] ?: return@withLock notFound("character", id.value)
        when (val result = patch.applyTo(RevisionedDocument(current.revision, current.document), "character", id.value)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                val updated = current.copy(document = result.value.document, rawJsonBytes = byteArrayOf(), revision = result.value.revision, updatedAtEpochMs = clock.nowEpochMs())
                saveRecord(id, updated)?.let { return@withLock it }
                DomainResult.Ok(detail(id, updated))
            }
        }
    }

    override suspend fun delete(id: CharacterId): DomainResult<Unit> = mutex.withLock {
        if (id !in records) return@withLock notFound("character", id.value)
        val previous = records.remove(id)!!
        try {
            persist()
            publish()
            DomainResult.Ok(Unit)
        } catch (failure: Exception) {
            records[id] = previous
            DomainResult.Err(DomainError.IntegrityFailed("character_persistence_failed", failure.message ?: "Could not persist character deletion"))
        }
    }

    private suspend fun saveRecord(id: CharacterId, record: Record): DomainResult.Err? {
        val previous = records.put(id, record)
        return try {
            persist()
            publish()
            null
        } catch (failure: Exception) {
            if (previous == null) records.remove(id) else records[id] = previous
            DomainResult.Err(DomainError.IntegrityFailed("character_persistence_failed", failure.message ?: "Could not persist character"))
        }
    }

    private suspend fun persist() {
        val previous = blobs.snapshotContents(setOf(STORAGE_KEY))
        try {
            persistSnapshot()
        } catch (failure: Throwable) {
            blobs.restoreContents(previous, setOf(STORAGE_KEY))
            throw failure
        }
    }

    private suspend fun persistSnapshot() {
        val entries = records.map { (id, record) ->
            id.value to buildJsonObject {
                put("document", record.document.root)
                put("rawJsonBytes", java.util.Base64.getEncoder().encodeToString(record.rawJsonBytes))
                record.originalJsonDocument?.let { put("originalJsonDocument", it.root) }
                put("revision", record.revision)
                put("updatedAtEpochMs", record.updatedAtEpochMs)
                put("containerFormat", record.containerFormat.name)
                put("specVersion", record.specVersion.name)
                record.originalContainer?.let { put("originalContainer", java.util.Base64.getEncoder().encodeToString(it)) }
                record.byafPrimaryCharacterPath?.let { put("byafPrimaryCharacterPath", it) }
                if (record.resolvedAssets.isNotEmpty()) putJsonArray("resolvedAssets") { record.resolvedAssets.forEach { add(it.zipPath) } }
                record.mainAssetPath?.let { put("mainAssetPath", it) }
            }
        }
        val bytes = JsonObject(entries.toMap()).toString().toByteArray(StandardCharsets.UTF_8)
        if (transactionRunner?.stage(blobs, STORAGE_KEY, bytes) != true) blobs.put(STORAGE_KEY, bytes)
    }

    private fun restore(bytes: ByteArray) = synchronized(lock) {
        val root = Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)).jsonObject
        root.forEach { (rawId, value) ->
            val item = value.jsonObject
            records[CharacterId(rawId)] = Record(
                RawJsonDocument.of(item.getValue("document")),
                item["rawJsonBytes"]?.jsonPrimitive?.content?.let { java.util.Base64.getDecoder().decode(it) } ?: item.getValue("document").toString().toByteArray(StandardCharsets.UTF_8),
                item["revision"]?.jsonPrimitive?.long ?: 0L,
                item.getValue("updatedAtEpochMs").jsonPrimitive.long,
                CardContainerFormat.valueOf(item["containerFormat"]?.jsonPrimitive?.content ?: CardContainerFormat.JSON.name),
                CardSpecVersion.valueOf(item["specVersion"]?.jsonPrimitive?.content ?: CardSpecVersion.V3.name),
                item["originalContainer"]?.jsonPrimitive?.content?.let { java.util.Base64.getDecoder().decode(it) },
                item["byafPrimaryCharacterPath"]?.jsonPrimitive?.contentOrNull,
                emptyList(),
                item["mainAssetPath"]?.jsonPrimitive?.contentOrNull,
                item["originalJsonDocument"]?.let(RawJsonDocument::of),
            )
        }
    }

    private fun publish() {
        mutableCharacters.value = records.map { (id, record) -> summary(id, record) }
            .sortedWith(compareByDescending<CharacterSummary> { it.updatedAtEpochMs }.thenBy { it.id.value })
        changes.value++
    }

    private fun summary(id: CharacterId, record: Record): CharacterSummary {
        val data = projectedData(record.document, record.specVersion)
        val tags = data.stringList("tags")
        val book = data["character_book"]
        val extensions = data["extensions"] as? JsonObject
        val hasWorldbook = (book != null && book !is JsonNull) || (data["worldbook"] != null && data["worldbook"] !is JsonNull) || (extensions?.get("world") != null && extensions["world"] !is JsonNull)
        return CharacterSummary.of(
            id,
            data.string("name").ifEmpty { id.value },
            data.string("creator"),
            tags,
            record.containerFormat,
            record.specVersion,
            hasWorldbook,
            record.mainAssetPath != null || record.resolvedAssets.isNotEmpty() || data.string("avatar").isNotEmpty(),
            record.revision,
            record.updatedAtEpochMs,
        )
    }

    private fun detail(id: CharacterId, record: Record): CharacterDetail {
        val data = projectedData(record.document, record.specVersion)
        val book = data["character_book"] as? JsonObject
        val extensions = data["extensions"] as? JsonObject
        val linkedWorldbook = book?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: extensions?.get("world")?.let { (it as? JsonPrimitive)?.contentOrNull }
        return CharacterDetail.of(
            summary(id, record),
            data.string("description"),
            data.string("personality"),
            data.string("scenario"),
            data.string("first_mes"),
            data.stringList("alternate_greetings"),
            data.string("system_prompt"),
            data.string("post_history_instructions"),
            data.string("creator_notes"),
            linkedWorldbook,
            record.document,
        )
    }

    private fun projectedData(document: RawJsonDocument, version: CardSpecVersion): JsonObject {
        val root = document.root as? JsonObject ?: return JsonObject(emptyMap())
        return when (effectiveSpecVersion(document, version)) {
            CardSpecVersion.V1 -> root
            CardSpecVersion.V2, CardSpecVersion.V3 -> root["data"] as? JsonObject ?: JsonObject(emptyMap())
        }
    }

    private fun effectiveSpecVersion(document: RawJsonDocument, fallback: CardSpecVersion): CardSpecVersion {
        val root = document.root as? JsonObject ?: return fallback
        return when ((root["spec"] as? JsonPrimitive)?.contentOrNull) {
            "chara_card_v2" -> CardSpecVersion.V2
            "chara_card_v3" -> CardSpecVersion.V3
            else -> fallback
        }
    }

    private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.stringList(key: String): List<String> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    private data class Snapshot(
        val records: Map<CharacterId, Record>,
        val characters: List<CharacterSummary>,
        val blobContents: Map<String, ByteArray>,
    )

    companion object { private const val STORAGE_KEY = "character-repository-v1" }
}
