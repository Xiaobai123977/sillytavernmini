package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.codec.CardCodecFacade
import com.stmini.core.storage.codec.DecodedAsset
import com.stmini.core.storage.codec.DecodedCard
import com.stmini.core.storage.codec.ZipSupport
import com.stmini.core.storage.store.BlobBatchOperation
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/** Read-only snapshot of a persisted character card container for local asset resolution. */
class CharacterContainerSnapshot(
    val id: CharacterId,
    val name: String,
    val revision: Long,
    val updatedAtEpochMs: Long,
    val containerFormat: CardContainerFormat,
    val document: RawJsonDocument,
    val originalContainer: ByteArray?,
    val mainAssetPath: String?,
    val hasCustomAvatar: Boolean,
)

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
        val mainAssetPath: String? = null,
        val originalJsonDocument: RawJsonDocument? = null,
        val hasCustomAvatar: Boolean = false,
    )

    private val mutex = Mutex()
    private val records = ConcurrentHashMap<CharacterId, Record>()
    private val mutableCharacters = MutableStateFlow<List<CharacterSummary>>(emptyList())
    private val changes = MutableStateFlow(0L)
    override val characters: StateFlow<List<CharacterSummary>> = mutableCharacters.asStateFlow()

    init {
        blobs.recoverOnStartup()
        blobs.read(STORAGE_KEY)?.let(::restore)
        publish()
        transactionRunner?.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = Snapshot(records.toMap(), mutableCharacters.value)

            override fun restore(snapshot: Any) {
                val saved = snapshot as Snapshot
                records.clear()
                records.putAll(saved.records)
                mutableCharacters.value = saved.characters
                changes.value++
            }
        })
    }

    override fun observe(id: CharacterId): Flow<CharacterDetail?> = changes.map {
        records[id]?.let { record -> detail(id, record) }
    }

    suspend fun reloadFromStore() = mutex.withLock {
        records.clear()
        blobs.read(STORAGE_KEY)?.let(::restore)
        publish()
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
        if (records.containsKey(id)) return@withLock DomainResult.Err(DomainError.Conflict.of("character", id.value, setOf("id"), "Character already exists"))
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
        when (val decoded = codec.decode(bytes, fileName)) {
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
                if (records.containsKey(id)) return@withLock DomainResult.Err(DomainError.Conflict.of("character", id.value, setOf("id"), "Character already exists"))
                val namedDocument = if (requestedName.isEmpty()) {
                    val patchPath = if (version == CardSpecVersion.V1) listOf("name") else listOf("data", "name")
                    document.patchAt(patchPath, PatchValue.Set.of(JsonPrimitive(name))).let {
                        (it as? DomainResult.Ok)?.value ?: document
                    }
                } else document
                val record = Record(namedDocument, if (requestedName.isEmpty()) namedDocument.root.toString().toByteArray(StandardCharsets.UTF_8) else decoded.value.rawJsonBytes, 0, clock.nowEpochMs(), decoded.value.containerFormat, version, decoded.value.originalContainer, decoded.value.byafPrimaryCharacterPath, decoded.value.mainAssetPath, decoded.value.originalJsonDocument ?: document)
                saveRecord(id, record)?.let { return@withLock it }
                DomainResult.Ok(CardImportResult.of(detail(id, record), decoded.value.warnings))
            }
        }
    }

    override suspend fun importBytes(source: ByteSource, fileName: String): DomainResult<CardImportResult> =
        importBytes(source.readAll(), fileName)

    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray> = mutex.withLock {
        val record = records[id] ?: return@withLock notFound("character", id.value)
        if (codec is FacadeCharacterCardCodec) codec.encode(DecodedCharacterCard(record.document, record.containerFormat, record.specVersion, originalContainer = record.originalContainer, byafPrimaryCharacterPath = record.byafPrimaryCharacterPath, mainAssetPath = record.mainAssetPath, rawJsonBytes = record.rawJsonBytes, originalJsonDocument = record.originalJsonDocument), record.document, format)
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
        when (val result = applyPatchAtCurrentRevision(patch, current.revision, current.document, "character", id.value)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                val updated = current.copy(document = result.value.document, rawJsonBytes = byteArrayOf(), revision = result.value.revision, updatedAtEpochMs = clock.nowEpochMs())
                saveRecord(id, updated)?.let { return@withLock it }
                DomainResult.Ok(detail(id, updated))
            }
        }
    }

    override suspend fun getAvatarBytes(id: CharacterId): DomainResult<ByteArray?> {
        val (hasCustom, format, container, mainPath) = mutex.withLock {
            val record = records[id] ?: return notFound("character", id.value)
            AvatarLookup(record.hasCustomAvatar, record.containerFormat, record.originalContainer, record.mainAssetPath)
        }
        return try {
            val bytes = resolveAvatarBytes(id, hasCustom, format, container, mainPath)
            DomainResult.Ok(bytes)
        } catch (failure: Exception) {
            DomainResult.Err(DomainError.IntegrityFailed("avatar_read_failed", failure.message ?: "Could not read character avatar"))
        }
    }

    /**
     * Thread-safe, lock-free read-only snapshot of a character's card metadata and raw container bytes
     * (PNG / CharX / BYAF / JSON) for synchronous consumers such as WebView local asset resolution.
     */
    fun getContainerSnapshot(id: CharacterId): CharacterContainerSnapshot? {
        val record = records[id] ?: return null
        val data = projectedData(record.document, record.specVersion)
        return CharacterContainerSnapshot(
            id = id,
            name = data.string("name").ifEmpty { id.value },
            revision = record.revision,
            updatedAtEpochMs = record.updatedAtEpochMs,
            containerFormat = record.containerFormat,
            document = record.document,
            originalContainer = record.originalContainer,
            mainAssetPath = record.mainAssetPath,
            hasCustomAvatar = record.hasCustomAvatar,
        )
    }

    /**
     * Synchronous, read-only avatar lookup safe for Chromium's IO thread (`shouldInterceptRequest`).
     */
    fun readAvatarBytesSync(id: CharacterId): ByteArray? {
        val record = records[id] ?: return null
        return runCatching {
            resolveAvatarBytes(id, record.hasCustomAvatar, record.containerFormat, record.originalContainer, record.mainAssetPath)
        }.getOrNull()
    }

    private fun resolveAvatarBytes(
        id: CharacterId,
        hasCustom: Boolean,
        format: CardContainerFormat,
        container: ByteArray?,
        mainPath: String?,
    ): ByteArray? = when {
        hasCustom -> runCatching { blobs.read(avatarBlobKey(id)) }.getOrNull()?.takeIf { it.size <= MAX_AVATAR_BYTES }
        format == CardContainerFormat.PNG && container != null -> container.takeIf { it.size <= MAX_AVATAR_BYTES }
        (format == CardContainerFormat.CHARX || format == CardContainerFormat.BYAF) && container != null ->
            extractZipAvatar(container, mainPath)
        else -> null
    }

    override suspend fun setAvatarBytes(id: CharacterId, bytes: ByteArray?): DomainResult<CharacterDetail> = mutex.withLock {
        val current = records[id] ?: return@withLock notFound("character", id.value)
        if (bytes != null && bytes.size > MAX_AVATAR_BYTES) {
            return@withLock DomainResult.Err(DomainError.Validation("avatar_too_large", "Avatar exceeds 32 MiB limit"))
        }
        val normalized = bytes?.takeIf { it.isNotEmpty() }
        val updated = current.copy(
            hasCustomAvatar = normalized != null,
            updatedAtEpochMs = clock.nowEpochMs(),
        )
        val avatarKey = avatarBlobKey(id)
        records[id] = updated
        try {
            val snapshot = encodeSnapshotBytes()
            val avatarOp = if (normalized != null) {
                BlobBatchOperation.put(avatarKey, normalized)
            } else {
                BlobBatchOperation.delete(avatarKey)
            }
            commitSnapshotWithOps(snapshot, avatarOp)
            publish()
            DomainResult.Ok(detail(id, updated))
        } catch (failure: Exception) {
            records[id] = current
            DomainResult.Err(DomainError.IntegrityFailed("avatar_persistence_failed", failure.message ?: "Could not persist character avatar"))
        }
    }

    override suspend fun delete(id: CharacterId): DomainResult<Unit> = mutex.withLock {
        if (!records.containsKey(id)) return@withLock notFound("character", id.value)
        val previous = records.remove(id)!!
        val avatarKey = avatarBlobKey(id)
        try {
            val snapshot = encodeSnapshotBytes()
            commitSnapshotWithOps(snapshot, BlobBatchOperation.delete(avatarKey))
            publish()
            DomainResult.Ok(Unit)
        } catch (failure: Exception) {
            records[id] = previous
            DomainResult.Err(DomainError.IntegrityFailed("character_persistence_failed", failure.message ?: "Could not persist character deletion"))
        }
    }

    private suspend fun commitSnapshotWithOps(snapshotBytes: ByteArray, vararg extraOps: BlobBatchOperation) {
        if (transactionRunner?.hasActiveTransaction() == true) {
            transactionRunner.stage(blobs, STORAGE_KEY, snapshotBytes)
            extraOps.forEach { op -> transactionRunner.stage(blobs, op.key, op.bytes) }
        } else {
            val ops = ArrayList<BlobBatchOperation>(1 + extraOps.size)
            ops += BlobBatchOperation.put(STORAGE_KEY, snapshotBytes)
            extraOps.forEach { ops += it }
            blobs.commitBatch(ops)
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

    private suspend fun persist() = persistSnapshot()

    private suspend fun persistSnapshot() {
        val bytes = encodeSnapshotBytes()
        if (transactionRunner?.stage(blobs, STORAGE_KEY, bytes) != true) blobs.put(STORAGE_KEY, bytes)
    }

    private fun encodeSnapshotBytes(): ByteArray {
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
                record.mainAssetPath?.let { put("mainAssetPath", it) }
                if (record.hasCustomAvatar) put("hasCustomAvatar", true)
            }
        }
        return JsonObject(entries.toMap()).toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun extractZipAvatar(archiveBytes: ByteArray, mainAssetPath: String?): ByteArray? {
        val normalizedMain = mainAssetPath?.let { runCatching { ZipSupport.normalize(it) }.getOrNull() }
        val zipBytes = ZipSupport.zipStart(archiveBytes)
        var fallbackCandidate: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.isDirectory) {
                    input.closeEntry()
                    continue
                }
                val entryPath = runCatching { ZipSupport.normalize(entry.name) }.getOrNull() ?: run {
                    input.closeEntry()
                    continue
                }
                val matchesMain = normalizedMain != null && entryPath.equals(normalizedMain, ignoreCase = true)
                val matchesFallback = fallbackCandidate == null && isAvatarFallbackCandidate(entryPath)
                if (matchesMain) {
                    val data = readEntryCapped(input, MAX_AVATAR_BYTES)
                    input.closeEntry()
                    return data
                } else if (matchesFallback) {
                    fallbackCandidate = readEntryCapped(input, MAX_AVATAR_BYTES)
                    input.closeEntry()
                    if (normalizedMain == null && fallbackCandidate != null) {
                        return fallbackCandidate
                    }
                } else {
                    input.closeEntry()
                }
            }
        }
        return fallbackCandidate
    }

    private fun isAvatarFallbackCandidate(path: String): Boolean {
        val lower = path.lowercase()
        val extOk = lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".webp") || lower.endsWith(".gif")
        if (!extOk) return false
        val base = lower.substringAfterLast('/').substringBeforeLast('.')
        return base == "icon" || base == "main" || base.startsWith("icon_") || base.startsWith("main_") ||
            lower.contains("/icon/") || lower.contains("/main/")
    }

    private fun readEntryCapped(input: ZipInputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun restore(bytes: ByteArray) {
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
                item["mainAssetPath"]?.jsonPrimitive?.contentOrNull,
                item["originalJsonDocument"]?.let(RawJsonDocument::of),
                item["hasCustomAvatar"]?.jsonPrimitive?.booleanOrNull ?: false,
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
            record.hasCustomAvatar ||
                (record.containerFormat == CardContainerFormat.PNG && record.originalContainer != null) ||
                record.mainAssetPath != null ||
                data.string("avatar").isNotEmpty(),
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

    private data class AvatarLookup(
        val hasCustomAvatar: Boolean,
        val containerFormat: CardContainerFormat,
        val originalContainer: ByteArray?,
        val mainAssetPath: String?,
    )

    private data class Snapshot(
        val records: Map<CharacterId, Record>,
        val characters: List<CharacterSummary>,
    )

    companion object {
        private const val STORAGE_KEY = "character-repository-v1"
        const val AVATAR_KEY_PREFIX = "character_avatar:"
        const val MAX_AVATAR_BYTES = 32 * 1024 * 1024
        fun avatarBlobKey(id: CharacterId): String = "$AVATAR_KEY_PREFIX${id.value}"
    }
}
