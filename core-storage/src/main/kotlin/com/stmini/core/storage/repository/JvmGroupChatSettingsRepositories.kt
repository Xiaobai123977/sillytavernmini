package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.BlobBatchOperation
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

private object RepositoryClock : Clock {
    override fun nowEpochMs(): Long = System.currentTimeMillis()
}

private fun JsonElement?.isJsTruthy(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonPrimitive -> when {
        isString -> content.isNotEmpty()
        booleanOrNull != null -> booleanOrNull == true
        else -> content.toDoubleOrNull()?.let { it != 0.0 && !it.isNaN() } ?: true
    }
    else -> true
}

private fun immutableList(items: List<String>): List<String> = Collections.unmodifiableList(items.toList())

private fun JsonObject.string(key: String): String =
    (this[key] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("Missing string field $key")

private fun JsonObject.optionalString(key: String): String? {
    val value = this[key] ?: return null
    if (value is JsonNull) return null
    return (value as? JsonPrimitive)?.content ?: throw IllegalArgumentException("Invalid string field $key")
}

private fun JsonObject.long(key: String): Long =
    (this[key] as? JsonPrimitive)?.longOrNull ?: throw IllegalArgumentException("Missing integer field $key")

private fun JsonObject.int(key: String): Int =
    (this[key] as? JsonPrimitive)?.intOrNull ?: throw IllegalArgumentException("Missing integer field $key")

private fun JsonObject.boolean(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: throw IllegalArgumentException("Missing boolean field $key")

private fun JsonObject.stringList(key: String): List<String> {
    val array = this[key] as? JsonArray ?: throw IllegalArgumentException("Missing array field $key")
    return array.map { (it as? JsonPrimitive)?.content ?: throw IllegalArgumentException("Invalid item in $key") }
}

private fun JsonObject.optionalStringList(key: String): List<String> =
    if (this[key] == null) emptyList() else stringList(key)

private fun stringArray(items: Iterable<String>): JsonArray = JsonArray(items.map(::JsonPrimitive))

private fun validation(message: String): DomainResult.Err =
    DomainResult.Err(DomainError.Validation("invalid_repository_input", message))

private fun integrity(operation: String, failure: Throwable): DomainResult.Err =
    DomainResult.Err(DomainError.IntegrityFailed("${operation}_failed", failure.message ?: operation))

private fun strictRevision(kind: String, id: String, expected: Long, current: Long): DomainResult.Err? =
    if (expected == current) null else conflict(kind, id)

private data class GroupRecord(
    val id: String,
    val revision: Long,
    val updatedAtEpochMs: Long,
    val document: RawJsonDocument,
)

private data class GroupFields(
    val name: String,
    val memberIds: List<CharacterId>,
    val strategy: GroupActivationStrategy,
    val disabledMemberIds: Set<CharacterId>,
    val allowSelfResponses: Boolean,
)

private fun groupFields(document: RawJsonDocument): GroupFields {
    val root = document.root as? JsonObject ?: throw IllegalArgumentException("Group document must be an object")
    val members = root.stringList("memberIds").map(::CharacterId)
    val disabled = root.optionalStringList("disabledMemberIds").map(::CharacterId).toLinkedHashSet()
    require(disabled.all(members::contains)) { "Disabled group member is not in the member list" }
    return GroupFields(
        name = root.string("name").also { require(it.isNotBlank()) },
        memberIds = members,
        strategy = GroupActivationStrategy.valueOf(root.string("activationStrategy")),
        disabledMemberIds = disabled,
        allowSelfResponses = root["allowSelfResponses"]?.let {
            (it as? JsonPrimitive)?.booleanOrNull ?: throw IllegalArgumentException("Invalid allowSelfResponses")
        } ?: false,
    )
}

private fun groupSummary(record: GroupRecord): GroupSummary {
    val fields = groupFields(record.document)
    return GroupSummary.of(
        id = GroupId(record.id),
        name = fields.name,
        memberIds = fields.memberIds,
        activationStrategy = fields.strategy,
        revision = record.revision,
        updatedAtEpochMs = record.updatedAtEpochMs,
    )
}

private fun groupDetail(record: GroupRecord): GroupDetail {
    val fields = groupFields(record.document)
    return GroupDetail.of(
        summary = groupSummary(record),
        disabledMemberIds = fields.disabledMemberIds,
        allowSelfResponses = fields.allowSelfResponses,
        rawDocument = record.document,
    )
}

private fun encodeGroups(records: Map<String, GroupRecord>): ByteArray {
    val items = records.values.map { record ->
        buildJsonObject {
            put("id", record.id)
            put("revision", record.revision)
            put("updatedAtEpochMs", record.updatedAtEpochMs)
            put("document", record.document.root)
        }
    }
    return buildJsonObject { put("items", JsonArray(items)) }.toString().toByteArray()
}

private fun decodeGroups(bytes: ByteArray): LinkedHashMap<String, GroupRecord> {
    val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
        ?: throw IllegalArgumentException("Group store root must be an object")
    val items = root["items"] as? JsonArray ?: throw IllegalArgumentException("Group store items are missing")
    val records = LinkedHashMap<String, GroupRecord>()
    items.forEach { element ->
        val item = element as? JsonObject ?: throw IllegalArgumentException("Invalid group record")
        val id = item.string("id")
        require(records.put(id, GroupRecord(id, item.long("revision"), item.long("updatedAtEpochMs"), RawJsonDocument.of(item["document"] ?: error("Missing group document")))) == null) {
            "Duplicate group id"
        }
        groupFields(records.getValue(id).document)
    }
    return records
}

class JvmGroupRepository(
    private val store: RecoverableBlobStore,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val transactionRunner: JvmAssetTransactionRunner? = null,
) : GroupRepository {
    constructor(store: RecoverableBlobStore, idGenerator: IdGenerator) : this(store, RepositoryClock, idGenerator, null)
    constructor(directory: File, clock: Clock, idGenerator: IdGenerator) : this(RecoverableBlobStore(directory, clock), clock, idGenerator, null)
    constructor(directory: File, clock: Clock, idGenerator: IdGenerator, transactionRunner: JvmAssetTransactionRunner) : this(RecoverableBlobStore(directory, clock), clock, idGenerator, transactionRunner)

    private data class TransactionSnapshot(
        val records: LinkedHashMap<String, GroupRecord>,
        val groups: List<GroupSummary>,
        val storeContents: Map<String, ByteArray>,
    )

    private val mutex = Mutex()
    private var records = LinkedHashMap<String, GroupRecord>()
    private var loadError: Throwable? = null
    private val _groups = MutableStateFlow<List<GroupSummary>>(emptyList())
    override val groups: StateFlow<List<GroupSummary>> = _groups

    init {
        runCatching {
            store.recoverOnStartup()
            store.read(KEY)?.let { records = decodeGroups(it) }
            publish()
        }.onFailure { loadError = it }
        transactionRunner?.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = TransactionSnapshot(
                records = LinkedHashMap(records),
                groups = _groups.value.toList(),
                storeContents = store.snapshotContents(setOf(KEY)),
            )

            override fun restore(snapshot: Any) {
                val saved = snapshot as TransactionSnapshot
                store.restoreContents(saved.storeContents, setOf(KEY))
                records = LinkedHashMap(saved.records)
                _groups.value = saved.groups.toList()
            }

            override fun commit() {
                publish()
            }
        })
    }

    override suspend fun listPage(page: PageRequest): DomainResult<PageResult<GroupSummary>> = mutex.withLock {
        loadError?.let { return@withLock integrity("group_load", it) }
        paginate(records.values.map(::groupSummary), page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    }

    override suspend fun get(id: GroupId): DomainResult<GroupDetail> = mutex.withLock {
        loadError?.let { return@withLock integrity("group_load", it) }
        records[id.value]?.let { DomainResult.Ok(groupDetail(it)) } ?: notFound("group", id.value)
    }

    override suspend fun create(
        name: String,
        memberIds: List<CharacterId>,
        strategy: GroupActivationStrategy,
    ): DomainResult<GroupDetail> = mutex.withLock {
        loadError?.let { return@withLock integrity("group_load", it) }
        if (name.isBlank()) return@withLock validation("Group name cannot be blank")
        if (memberIds.size != memberIds.distinct().size) return@withLock validation("Group members must be unique")
        val id = idGenerator.nextId("group")
        if (records.containsKey(id)) return@withLock validation("Generated duplicate group id")
        val document = RawJsonDocument.fromJsonObject(buildJsonObject {
            put("name", name)
            put("memberIds", stringArray(memberIds.map { it.value }))
            put("activationStrategy", strategy.name)
            put("disabledMemberIds", JsonArray(emptyList()))
            put("allowSelfResponses", false)
        })
        val record = GroupRecord(id, 0L, clock.nowEpochMs(), document)
        groupFields(document)
        val next = LinkedHashMap(records).apply { put(id, record) }
        when (val persisted = persist(next)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> DomainResult.Ok(groupDetail(record))
        }
    }

    override suspend fun patch(id: GroupId, patch: FieldPatch): DomainResult<GroupDetail> = mutex.withLock {
        loadError?.let { return@withLock integrity("group_load", it) }
        val current = records[id.value] ?: return@withLock notFound("group", id.value)
        strictRevision("group", id.value, patch.baseRevision, current.revision)?.let { return@withLock it }
        val applied = patch.applyTo(RevisionedDocument(current.revision, current.document), "group", id.value)
        if (applied is DomainResult.Err) return@withLock applied
        val document = (applied as DomainResult.Ok).value.document
        val fields = runCatching { groupFields(document) }.getOrElse { return@withLock validation(it.message ?: "Invalid group document") }
        if (fields.memberIds.size != fields.memberIds.distinct().size) return@withLock validation("Group members must be unique")
        val updated = GroupRecord(id.value, current.revision + 1L, clock.nowEpochMs(), document)
        val next = LinkedHashMap(records).apply { put(id.value, updated) }
        when (val persisted = persist(next)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> DomainResult.Ok(groupDetail(updated))
        }
    }

    override suspend fun setMembers(
        id: GroupId,
        baseRevision: Long,
        memberIds: List<CharacterId>,
        disabledMemberIds: Set<CharacterId>,
    ): DomainResult<GroupDetail> = mutex.withLock {
        loadError?.let { return@withLock integrity("group_load", it) }
        val current = records[id.value] ?: return@withLock notFound("group", id.value)
        strictRevision("group", id.value, baseRevision, current.revision)?.let { return@withLock it }
        if (memberIds.size != memberIds.distinct().size) return@withLock validation("Group members must be unique")
        if (!memberIds.containsAll(disabledMemberIds)) return@withLock validation("Disabled members must belong to the group")
        val root = current.document.root as? JsonObject ?: return@withLock validation("Group document must be an object")
        val document = RawJsonDocument.fromJsonObject(JsonObject(LinkedHashMap(root).apply {
            put("memberIds", stringArray(memberIds.map { it.value }))
            put("disabledMemberIds", stringArray(disabledMemberIds.map { it.value }))
        }))
        val updated = GroupRecord(id.value, current.revision + 1L, clock.nowEpochMs(), document)
        val next = LinkedHashMap(records).apply { put(id.value, updated) }
        when (val persisted = persist(next)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> DomainResult.Ok(groupDetail(updated))
        }
    }

    override suspend fun delete(id: GroupId): DomainResult<Unit> = mutex.withLock {
        loadError?.let { return@withLock integrity("group_load", it) }
        if (!records.containsKey(id.value)) return@withLock notFound("group", id.value)
        val next = LinkedHashMap(records).apply { remove(id.value) }
        persist(next)
    }

    private suspend fun persist(next: LinkedHashMap<String, GroupRecord>): DomainResult<Unit> = try {
        val encoded = encodeGroups(next)
        if (transactionRunner?.stage(store, KEY, encoded) != true) {
            val previous = store.snapshotContents(setOf(KEY))
            try {
                store.put(KEY, encoded)
            } catch (failure: Throwable) {
                store.restoreContents(previous, setOf(KEY))
                throw failure
            }
        }
        records = next
        if (transactionRunner?.hasActiveTransaction() != true) publish()
        DomainResult.Ok(Unit)
    } catch (failure: Throwable) {
        integrity("group_persist", failure)
    }

    private fun publish() {
        _groups.value = records.values.map(::groupSummary)
            .sortedWith(compareByDescending<GroupSummary> { it.updatedAtEpochMs }.thenBy { it.id.value })
            .toList()
    }

    private companion object { const val KEY = "repository.groups" }
}

private data class ChatRecord(val id: String, val snapshot: ChatSessionSnapshot)

private fun chatHeader(snapshot: ChatSessionSnapshot): JsonObject {
    val raw = snapshot.chatMetadata.root as? JsonObject ?: JsonObject(emptyMap())
    val rawMetadata = raw["chat_metadata"] as? JsonObject
    val hasNativeHeader = raw.keys.any { it == "user_name" || it == "character_name" || it == "create_date" }
    val hasInternalMetadata = rawMetadata?.keys?.any { it in setOf("id", "messageCount", "revision", "updatedAtEpochMs", "boundWorldbookIds") } == true
    if (rawMetadata != null) {
        if (hasNativeHeader && !hasInternalMetadata) {
            val header = LinkedHashMap(raw)
            if (!snapshot.integritySlug.isNullOrEmpty()) {
                val metadata = LinkedHashMap(rawMetadata)
                metadata["integrity"] = JsonPrimitive(snapshot.integritySlug)
                header["chat_metadata"] = JsonObject(metadata)
            }
            return JsonObject(header)
        }
        val header = LinkedHashMap(raw)
        val metadata = LinkedHashMap(rawMetadata)
        addInternalChatMetadata(metadata, snapshot)
        header["chat_metadata"] = JsonObject(metadata)
        return JsonObject(header)
    }
    if (hasNativeHeader) return raw
    val metadata = LinkedHashMap<String, JsonElement>()
    metadata.putAll(raw)
    addInternalChatMetadata(metadata, snapshot)
    return JsonObject(linkedMapOf("chat_metadata" to JsonObject(metadata)))
}

private fun addInternalChatMetadata(metadata: MutableMap<String, JsonElement>, snapshot: ChatSessionSnapshot) {
    val summary = snapshot.summary
    metadata["id"] = JsonPrimitive(summary.id.value)
    summary.characterId?.value?.let { metadata["characterId"] = JsonPrimitive(it) } ?: metadata.remove("characterId")
    summary.groupId?.value?.let { metadata["groupId"] = JsonPrimitive(it) } ?: metadata.remove("groupId")
    metadata["title"] = JsonPrimitive(summary.title)
    metadata["messageCount"] = JsonPrimitive(snapshot.messages.size)
    metadata["revision"] = JsonPrimitive(summary.revision)
    metadata["updatedAtEpochMs"] = JsonPrimitive(summary.updatedAtEpochMs)
    snapshot.activePersonaId?.value?.let { metadata["activePersonaId"] = JsonPrimitive(it) } ?: metadata.remove("activePersonaId")
    metadata["boundWorldbookIds"] = stringArray(snapshot.boundWorldbookIds.map { it.value })
    snapshot.integritySlug?.takeIf(String::isNotEmpty)?.let { metadata["integrity"] = JsonPrimitive(it) }
}

private fun chatMessageJson(message: ChatMessage): JsonObject {
    val values = LinkedHashMap<String, JsonElement>()
    (message.extra.root as? JsonObject)?.let { values.putAll(it) }
    values["id"] = JsonPrimitive(message.id.value)
    values["role"] = JsonPrimitive(message.role)
    values["speakerName"] = JsonPrimitive(message.speakerName)
    message.speakerCharacterId?.value?.let { values["speakerCharacterId"] = JsonPrimitive(it) } ?: values.remove("speakerCharacterId")
    values["text"] = JsonPrimitive(message.text)
    values["swipes"] = stringArray(message.swipes)
    values["activeSwipeIndex"] = JsonPrimitive(message.activeSwipeIndex)
    values["isSystem"] = JsonPrimitive(message.isSystem)
    values["createdAtEpochMs"] = JsonPrimitive(message.createdAtEpochMs)
    values["name"] = JsonPrimitive(message.speakerName)
    values["is_user"] = JsonPrimitive(message.role.equals("user", ignoreCase = true))
    values["mes"] = JsonPrimitive(message.text)
    values["swipe_id"] = JsonPrimitive(message.activeSwipeIndex)
    values["is_system"] = JsonPrimitive(message.isSystem)
    values["send_date"] = JsonPrimitive(message.createdAtEpochMs)
    return JsonObject(values)
}

private fun encodeChat(record: ChatRecord): ByteArray {
    val lines = ArrayList<String>()
    lines += chatHeader(record.snapshot).toString()
    record.snapshot.messages.forEach { lines += chatMessageJson(it).toString() }
    return lines.joinToString("\n").toByteArray()
}

private fun encodeChats(records: Map<String, ChatRecord>): ByteArray {
    val lines = ArrayList<String>()
    records.values.forEach { record ->
        lines += chatHeader(record.snapshot).toString()
        record.snapshot.messages.forEach { lines += chatMessageJson(it).toString() }
    }
    return lines.joinToString("\n").toByteArray()
}

private fun chatMessage(element: JsonElement, ordinal: Int): ChatMessage {
    val root = element as? JsonObject ?: throw IllegalArgumentException("Chat message must be an object")
    val known = setOf("id", "role", "speakerName", "speakerCharacterId", "text", "swipes", "activeSwipeIndex", "isSystem", "createdAtEpochMs", "name", "is_user", "mes", "send_date", "swipe_id", "is_system")
    val unknown = LinkedHashMap<String, JsonElement>()
    root.forEach { (key, value) -> if (key !in known) unknown[key] = value }
    val role = root.optionalString("role") ?: if (root["is_user"].isJsTruthy()) "user" else "assistant"
    val speaker = root.optionalString("speakerName") ?: root.optionalString("name") ?: ""
    val text = root.optionalString("text") ?: root.optionalString("mes") ?: ""
    val swipes = if (root["swipes"] == null) emptyList() else root.stringList("swipes")
    val activeSwipeIndex = root["swipe_id"]?.jsonPrimitive?.intOrNull ?: root["activeSwipeIndex"]?.jsonPrimitive?.intOrNull ?: 0
    val sendDate = root["send_date"]?.jsonPrimitive?.let { value ->
        value.longOrNull ?: value.content.toLongOrNull() ?: runCatching { java.time.Instant.parse(value.content).toEpochMilli() }.getOrNull()
    }
    val createdAt = root["createdAtEpochMs"]?.jsonPrimitive?.longOrNull ?: sendDate ?: 0L
    return ChatMessage.of(
        id = MessageId(root.optionalString("id") ?: "message-$ordinal"),
        role = role,
        speakerName = speaker,
        speakerCharacterId = root.optionalString("speakerCharacterId")?.let(::CharacterId),
        text = text,
        swipes = swipes,
        activeSwipeIndex = activeSwipeIndex,
        isSystem = (root["is_system"] ?: root["isSystem"]).isJsTruthy(),
        createdAtEpochMs = createdAt,
        extra = RawJsonDocument.fromJsonObject(JsonObject(unknown)),
    )
}

private fun decodeChats(bytes: ByteArray, fallbackId: String? = null): LinkedHashMap<String, ChatRecord> {
    val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    if (text.isEmpty()) return LinkedHashMap()
    val lines = text.split('\n')
    require(lines.none { it.isBlank() }) { "Blank chat record line" }
    val records = LinkedHashMap<String, ChatRecord>()
    var index = 0
    while (index < lines.size) {
        val header = Json.parseToJsonElement(lines[index]) as? JsonObject
            ?: throw IllegalArgumentException("Chat header must be an object")
        val metadata = header["chat_metadata"] as? JsonObject ?: header
        val id = metadata.optionalString("id")?.takeIf(String::isNotEmpty) ?: fallbackId ?: "chat-$index"
        val declaredCount = metadata["messageCount"]?.jsonPrimitive?.intOrNull
        val count = declaredCount ?: (lines.size - index - 1)
        require(count >= 0 && index + count < lines.size) { "Chat message count is invalid" }
        val messages = (1..count).map { offset -> chatMessage(Json.parseToJsonElement(lines[index + offset]), offset) }
        require(messages.map { it.id.value }.toSet().size == messages.size) { "Duplicate chat message id" }
        val summary = ChatSessionSummary(
            id = ChatId(id),
            characterId = metadata.optionalString("characterId")?.let(::CharacterId),
            groupId = metadata.optionalString("groupId")?.let(::GroupId),
            title = metadata.optionalString("title") ?: header.optionalString("character_name") ?: id,
            messageCount = count,
            revision = metadata["revision"]?.jsonPrimitive?.longOrNull ?: 0L,
            updatedAtEpochMs = metadata["updatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
        )
        require(records.put(id, ChatRecord(id, ChatSessionSnapshot.of(
            summary = summary,
            messages = messages,
            activePersonaId = metadata.optionalString("activePersonaId")?.let(::PersonaId),
            boundWorldbookIds = (metadata["boundWorldbookIds"] as? JsonArray)?.map { WorldbookId(it.jsonPrimitive.content) }.orEmpty(),
            integritySlug = metadata.optionalString("integrity")?.takeIf(String::isNotEmpty),
            chatMetadata = RawJsonDocument.of(header),
        ))) == null) { "Duplicate chat id" }
        index += count + 1
    }
    return records
}

private fun incomingIntegritySlug(snapshot: ChatSessionSnapshot): String? {
    if (!snapshot.integritySlug.isNullOrEmpty()) return snapshot.integritySlug
    val root = snapshot.chatMetadata.root as? JsonObject ?: return null
    val nested = root["chat_metadata"] as? JsonObject
    return (nested ?: root).optionalString("integrity")?.takeIf(String::isNotEmpty)
}

private fun existingChatIntegrityMatches(bytes: ByteArray?, incomingSlug: String): Boolean {
    if (bytes == null || bytes.isEmpty()) return true
    val firstLine = bytes.toString(Charsets.UTF_8).substringBefore('\n').removePrefix("\uFEFF")
    val header = runCatching { Json.parseToJsonElement(firstLine) as? JsonObject }.getOrNull() ?: return false
    val metadata = header["chat_metadata"] as? JsonObject ?: header
    val existingSlug = metadata.optionalString("integrity")
    return existingSlug.isNullOrEmpty() || incomingSlug.isEmpty() || existingSlug == incomingSlug
}

private fun validateChatSnapshot(snapshot: ChatSessionSnapshot): String? {
    val summary = snapshot.summary
    if (summary.title.isBlank()) return "Chat title cannot be blank"
    if (summary.characterId != null && summary.groupId != null) return "Chat cannot belong to both a character and a group"
    if (summary.messageCount != snapshot.messages.size) return "Chat message count does not match messages"
    val ids = snapshot.messages.map { it.id.value }
    if (ids.size != ids.toSet().size) return "Chat message ids must be unique"
    snapshot.messages.forEach { message ->
        if (message.role.isBlank()) return "Chat message role cannot be blank"
        if (message.activeSwipeIndex < 0 || (message.swipes.isEmpty() && message.activeSwipeIndex != 0) || (message.swipes.isNotEmpty() && message.activeSwipeIndex >= message.swipes.size)) {
            return "Chat message active swipe index is invalid"
        }
    }
    return null
}

class JvmChatRepository(
    private val store: RecoverableBlobStore,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val transactionRunner: JvmAssetTransactionRunner? = null,
) : ChatRepository {
    constructor(store: RecoverableBlobStore, idGenerator: IdGenerator) : this(store, RepositoryClock, idGenerator, null)
    constructor(directory: File, clock: Clock, idGenerator: IdGenerator) : this(RecoverableBlobStore(directory, clock), clock, idGenerator, null)
    constructor(directory: File, clock: Clock, idGenerator: IdGenerator, transactionRunner: JvmAssetTransactionRunner) : this(RecoverableBlobStore(directory, clock), clock, idGenerator, transactionRunner)

    private data class TransactionSnapshot(
        val records: LinkedHashMap<String, ChatRecord>,
        val sessions: List<ChatSessionSummary>,
        val storeContents: Map<String, ByteArray>,
    )

    private val mutex = Mutex()
    private var records = LinkedHashMap<String, ChatRecord>()
    private var chatLoadErrors = LinkedHashMap<String, Throwable>()
    private val _sessions = MutableStateFlow<List<ChatSessionSummary>>(emptyList())
    override val sessions: StateFlow<List<ChatSessionSummary>> = _sessions

    init {
        runCatching { store.recoverOnStartup() }
        loadChatsIndependently()
        transactionRunner?.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = TransactionSnapshot(
                records = LinkedHashMap(records),
                sessions = _sessions.value.toList(),
                storeContents = store.snapshotContents(records.keys.map(::chatKey).toSet() + KEY),
            )

            override fun restore(snapshot: Any) {
                val saved = snapshot as TransactionSnapshot
                store.restoreContents(saved.storeContents, saved.storeContents.keys)
                records = LinkedHashMap(saved.records)
                _sessions.value = saved.sessions.toList()
            }

            override fun commit() { publish() }
        })
    }

    private fun loadChatsIndependently() {
        val manifest = runCatching { store.read(KEY) }.getOrElse { failure -> chatLoadErrors["*"] = failure; null }
        val ids = LinkedHashSet<String>()
        if (manifest != null) {
            val text = manifest.toString(Charsets.UTF_8)
            if (text.trimStart().startsWith("[")) {
                runCatching { (Json.parseToJsonElement(text) as JsonArray).map { it.jsonPrimitive.content } }
                    .onSuccess { ids.addAll(it) }
                    .onFailure { chatLoadErrors["*"] = it }
            } else {
                runCatching { records.putAll(decodeChats(manifest)) }.onFailure { chatLoadErrors["legacy"] = it }
            }
        }
        store.listKeys().filter { it.startsWith("$KEY.chat.") }.mapTo(ids) { it.removePrefix("$KEY.chat.") }
        ids.forEach { id ->
            runCatching {
                val bytes = store.read(chatKey(id)) ?: error("Missing chat blob $id")
                val decoded = decodeChats(bytes, id)
                require(decoded.size == 1 && decoded.containsKey(id)) { "Invalid chat blob $id" }
                records.putAll(decoded)
            }.onFailure { chatLoadErrors[id] = it }
        }
        publish()
    }

    override suspend fun listPage(
        page: PageRequest,
        characterId: CharacterId?,
        groupId: GroupId?,
    ): DomainResult<PageResult<ChatSessionSummary>> = mutex.withLock {
        chatLoadErrors["*"]?.let { return@withLock integrity("chat_load", it) }
        val filtered = records.values.asSequence()
            .map { it.snapshot.summary }
            .filter { characterId == null || it.characterId == characterId }
            .filter { groupId == null || it.groupId == groupId }
            .toList()
        paginate(filtered, page) { PageKey(it.updatedAtEpochMs, it.id.value) }
    }

    override suspend fun get(id: ChatId): DomainResult<ChatSessionSnapshot> = mutex.withLock {
        chatLoadErrors[id.value]?.let { return@withLock integrity("chat_load", it) }
        chatLoadErrors["*"]?.let { return@withLock integrity("chat_load", it) }
        records[id.value]?.let { DomainResult.Ok(it.snapshot) } ?: notFound("chat", id.value)
    }

    override suspend fun save(
        snapshot: ChatSessionSnapshot,
        expectedRevision: Long?,
        forceOverwrite: Boolean,
    ): DomainResult<ChatSessionSnapshot> = mutex.withLock {
        val id = snapshot.summary.id.value
        val loadFailure = chatLoadErrors[id]
        if (loadFailure != null && !forceOverwrite) return@withLock integrity("chat_load", loadFailure)
        if (chatLoadErrors["*"] != null && !forceOverwrite) return@withLock integrity("chat_load", chatLoadErrors.getValue("*"))
        val incomingSlug = incomingIntegritySlug(snapshot)
        if (!forceOverwrite && incomingSlug != null) {
            val existing = runCatching { existingChatBytes(id) }.getOrElse { return@withLock integrity("chat_load", it) }
            if (!existingChatIntegrityMatches(existing, incomingSlug)) return@withLock DomainResult.Err(DomainError.IntegrityFailed("chat_integrity", "Chat integrity check failed"))
        }
        validateChatSnapshot(snapshot)?.let { return@withLock validation(it) }
        val current = records[id]
        if (current == null && expectedRevision != null) return@withLock notFound("chat", id)
        if (current != null && expectedRevision == null) return@withLock conflict("chat", id)
        if (current != null) {
            strictRevision("chat", id, expectedRevision!!, current.snapshot.summary.revision)?.let { return@withLock it }
        }
        val nextRevision = current?.snapshot?.summary?.revision?.plus(1L) ?: 0L
        val summary = snapshot.summary.copy(
            messageCount = snapshot.messages.size,
            revision = nextRevision,
            updatedAtEpochMs = clock.nowEpochMs(),
        )
        val normalized = ChatSessionSnapshot.of(
            summary,
            snapshot.messages,
            snapshot.activePersonaId,
            snapshot.boundWorldbookIds,
            snapshot.integritySlug ?: incomingSlug,
            snapshot.chatMetadata,
        )
        val updated = ChatRecord(id, normalized)
        val next = LinkedHashMap(records).apply { put(id, updated) }
        when (val persisted = persist(next, changedChatId = id)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> { chatLoadErrors.remove(id); DomainResult.Ok(normalized) }
        }
    }

    override suspend fun delete(id: ChatId): DomainResult<Unit> = mutex.withLock {
        chatLoadErrors[id.value]?.let { return@withLock integrity("chat_load", it) }
        val next = LinkedHashMap(records).apply { remove(id.value) }
        persist(next, deletedChatId = id.value)
    }

    private fun existingChatBytes(id: String): ByteArray? {
        store.read(chatKey(id))?.let { return it }
        val legacy = store.read(KEY) ?: return null
        return if (legacy.toString(Charsets.UTF_8).startsWith("[")) null else legacy
    }

    private fun chatKey(id: String): String = "$KEY.chat.$id"

    private suspend fun persist(
        next: LinkedHashMap<String, ChatRecord>,
        changedChatId: String? = null,
        deletedChatId: String? = null,
    ): DomainResult<Unit> = try {
        val operations = ArrayList<BlobBatchOperation>(2)
        if (changedChatId != null) {
            val record = next[changedChatId] ?: error("Changed chat $changedChatId is missing")
            operations += BlobBatchOperation.put(chatKey(changedChatId), encodeChat(record))
        }
        if (deletedChatId != null) operations += BlobBatchOperation.delete(chatKey(deletedChatId))
        val manifestIds = (next.keys + chatLoadErrors.keys.filter { it != "*" && it !in next.keys }).toList()
        val manifest = JsonArray(manifestIds.map(::JsonPrimitive)).toString().toByteArray()
        operations += BlobBatchOperation.put(KEY, manifest)
        if (transactionRunner?.hasActiveTransaction() == true) {
            operations.forEach { operation -> transactionRunner.stage(store, operation.key, operation.bytes) }
        } else {
            store.commitBatch(operations)
        }
        records = next
        if (transactionRunner?.hasActiveTransaction() != true) publish()
        DomainResult.Ok(Unit)
    } catch (failure: Throwable) {
        integrity("chat_persist", failure)
    }

    private fun publish() {
        _sessions.value = records.values.map { it.snapshot.summary }
            .sortedWith(compareByDescending<ChatSessionSummary> { it.updatedAtEpochMs }.thenBy { it.id.value })
            .toList()
    }

    private companion object { const val KEY = "repository.chats" }
}

private data class SettingsState(
    val settings: SettingsSnapshot,
    val activeWorldbookState: ActiveWorldbookState,
    val activePresetId: PresetId?,
)

private fun encodeSettings(state: SettingsState): ByteArray {
    val active = state.activeWorldbookState
    val characterBindings = active.characterBindings.entries.map { (id, worldbooks) ->
        buildJsonObject { put("id", id.value); put("worldbookIds", stringArray(worldbooks.map { it.value })) }
    }
    val chatBindings = active.chatBindings.entries.map { (id, worldbooks) ->
        buildJsonObject { put("id", id.value); put("worldbookIds", stringArray(worldbooks.map { it.value })) }
    }
    return buildJsonObject {
        put("settingsRevision", state.settings.revision)
        put("settings", state.settings.rawDocument.root)
        put("activeWorldbookRevision", active.revision)
        put("globalEnabledIds", stringArray(active.globalEnabledIds.map { it.value }))
        put("characterBindings", JsonArray(characterBindings))
        put("chatBindings", JsonArray(chatBindings))
        put("activePresetId", state.activePresetId?.value)
    }.toString().toByteArray()
}

private fun decodeSettings(bytes: ByteArray): SettingsState {
    val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
        ?: throw IllegalArgumentException("Settings store root must be an object")
    fun bindings(key: String, id: (String) -> Any): Map<Any, List<WorldbookId>> {
        val entries = root[key] as? JsonArray ?: throw IllegalArgumentException("Missing settings bindings")
        return entries.associate { element ->
            val item = element as? JsonObject ?: throw IllegalArgumentException("Invalid settings binding")
            id(item.string("id")) to item.stringList("worldbookIds").map(::WorldbookId)
        }
    }
    val characterRaw = bindings("characterBindings", ::CharacterId)
    val chatRaw = bindings("chatBindings", ::ChatId)
    return SettingsState(
        settings = SettingsSnapshot(root.long("settingsRevision"), RawJsonDocument.of(root["settings"] ?: error("Missing settings document"))),
        activeWorldbookState = ActiveWorldbookState.of(
            globalEnabledIds = root.stringList("globalEnabledIds").map(::WorldbookId),
            characterBindings = characterRaw.mapKeys { CharacterId((it.key as CharacterId).value) },
            chatBindings = chatRaw.mapKeys { ChatId((it.key as ChatId).value) },
            revision = root.long("activeWorldbookRevision"),
        ),
        activePresetId = root.optionalString("activePresetId")?.let(::PresetId),
    )
}

class JvmSettingsRepository(
    private val store: RecoverableBlobStore,
    private val transactionRunner: JvmAssetTransactionRunner? = null,
) : SettingsRepository {
    constructor(store: RecoverableBlobStore, clock: Clock) : this(store, null)
    constructor(store: RecoverableBlobStore, clock: Clock, transactionRunner: JvmAssetTransactionRunner) : this(store, transactionRunner)
    constructor(directory: File, clock: Clock = RepositoryClock) : this(RecoverableBlobStore(directory, clock), null)
    constructor(directory: File, clock: Clock, transactionRunner: JvmAssetTransactionRunner) : this(RecoverableBlobStore(directory, clock), transactionRunner)

    private data class TransactionSnapshot(
        val state: SettingsState,
        val settings: SettingsSnapshot,
        val activeWorldbookState: ActiveWorldbookState,
        val activePresetId: PresetId?,
        val storeContents: Map<String, ByteArray>,
    )

    private val mutex = Mutex()
    private var state = SettingsState(SettingsSnapshot(0L, RawJsonDocument.empty()), ActiveWorldbookState.of(revision = 0L), null)
    private var loadError: Throwable? = null
    private val _settings = MutableStateFlow(state.settings)
    private val _activeWorldbookState = MutableStateFlow(state.activeWorldbookState)
    private val _activePresetId = MutableStateFlow(state.activePresetId)
    override val settings: StateFlow<SettingsSnapshot> = _settings
    override val activeWorldbookState: StateFlow<ActiveWorldbookState> = _activeWorldbookState
    override val activePresetId: StateFlow<PresetId?> = _activePresetId

    init {
        runCatching {
            store.recoverOnStartup()
            store.read(KEY)?.let { state = decodeSettings(it) }
            publish()
        }.onFailure { loadError = it }
        transactionRunner?.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = TransactionSnapshot(
                state = state,
                settings = _settings.value,
                activeWorldbookState = _activeWorldbookState.value,
                activePresetId = _activePresetId.value,
                storeContents = store.snapshotContents(setOf(KEY)),
            )

            override fun restore(snapshot: Any) {
                val saved = snapshot as TransactionSnapshot
                store.restoreContents(saved.storeContents, setOf(KEY))
                state = saved.state
                _settings.value = saved.settings
                _activeWorldbookState.value = saved.activeWorldbookState
                _activePresetId.value = saved.activePresetId
            }

            override fun commit() {
                publish()
            }
        })
    }

    override suspend fun patchSettings(patch: FieldPatch): DomainResult<SettingsSnapshot> = mutex.withLock {
        loadError?.let { return@withLock integrity("settings_load", it) }
        strictRevision("settings", "settings", patch.baseRevision, state.settings.revision)?.let { return@withLock it }
        val applied = patch.applyTo(RevisionedDocument(state.settings.revision, state.settings.rawDocument), "settings", "settings")
        if (applied is DomainResult.Err) return@withLock applied
        val nextSettings = SettingsSnapshot((applied as DomainResult.Ok).value.revision, applied.value.document)
        val next = state.copy(settings = nextSettings)
        when (val persisted = persist(next)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> DomainResult.Ok(nextSettings)
        }
    }

    override suspend fun setGlobalWorldbookEnabled(
        id: WorldbookId,
        enabled: Boolean,
        baseRevision: Long,
    ): DomainResult<ActiveWorldbookState> = mutex.withLock {
        updateWorldbooks(baseRevision, "global worldbook state") { current ->
            val ids = current.globalEnabledIds.toMutableList()
            if (enabled && id !in ids) ids += id
            if (!enabled) ids.removeAll { it == id }
            ActiveWorldbookState.of(ids, current.characterBindings, current.chatBindings, current.revision + 1L)
        }
    }

    override suspend fun setCharacterWorldbookBindings(
        characterId: CharacterId,
        worldbookIds: List<WorldbookId>,
        baseRevision: Long,
    ): DomainResult<ActiveWorldbookState> = mutex.withLock {
        updateWorldbooks(baseRevision, "character worldbook state") { current ->
            val bindings = current.characterBindings.toMutableMap()
            bindings[characterId] = worldbookIds.distinct()
            ActiveWorldbookState.of(current.globalEnabledIds, bindings, current.chatBindings, current.revision + 1L)
        }
    }

    override suspend fun setChatWorldbookBindings(
        chatId: ChatId,
        worldbookIds: List<WorldbookId>,
        baseRevision: Long,
    ): DomainResult<ActiveWorldbookState> = mutex.withLock {
        updateWorldbooks(baseRevision, "chat worldbook state") { current ->
            val bindings = current.chatBindings.toMutableMap()
            bindings[chatId] = worldbookIds.distinct()
            ActiveWorldbookState.of(current.globalEnabledIds, current.characterBindings, bindings, current.revision + 1L)
        }
    }

    override suspend fun removeWorldbookReferences(id: WorldbookId): DomainResult<ActiveWorldbookState> = mutex.withLock {
        loadError?.let { return@withLock integrity("settings_load", it) }
        val current = state.activeWorldbookState
        val globals = current.globalEnabledIds.filterNot { it == id }
        val characters = current.characterBindings.mapValues { (_, values) -> values.filterNot { it == id } }
        val chats = current.chatBindings.mapValues { (_, values) -> values.filterNot { it == id } }
        val changed = globals.size != current.globalEnabledIds.size || characters != current.characterBindings || chats != current.chatBindings
        if (!changed) return@withLock DomainResult.Ok(current)
        val nextActive = ActiveWorldbookState.of(globals, characters, chats, current.revision + 1L)
        val next = state.copy(activeWorldbookState = nextActive)
        when (val persisted = persist(next)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> DomainResult.Ok(nextActive)
        }
    }

    override suspend fun removeCharacterReferences(id: CharacterId): DomainResult<Unit> = mutex.withLock {
        loadError?.let { return@withLock integrity("settings_load", it) }
        if (id !in state.activeWorldbookState.characterBindings) return@withLock DomainResult.Ok(Unit)
        val bindings = state.activeWorldbookState.characterBindings.toMutableMap().apply { remove(id) }
        val nextActive = ActiveWorldbookState.of(
            state.activeWorldbookState.globalEnabledIds,
            bindings,
            state.activeWorldbookState.chatBindings,
            state.activeWorldbookState.revision + 1L,
        )
        val next = state.copy(activeWorldbookState = nextActive)
        persist(next)
    }

    override suspend fun setActivePreset(id: PresetId?): DomainResult<Unit> = mutex.withLock {
        loadError?.let { return@withLock integrity("settings_load", it) }
        persist(state.copy(activePresetId = id))
    }

    private suspend fun updateWorldbooks(
        baseRevision: Long,
        kind: String,
        transform: (ActiveWorldbookState) -> ActiveWorldbookState,
    ): DomainResult<ActiveWorldbookState> {
        loadError?.let { return integrity("settings_load", it) }
        val current = state.activeWorldbookState
        strictRevision("settings", kind, baseRevision, current.revision)?.let { return it }
        val nextActive = transform(current)
        val next = state.copy(activeWorldbookState = nextActive)
        return when (val persisted = persist(next)) {
            is DomainResult.Err -> persisted
            is DomainResult.Ok -> DomainResult.Ok(nextActive)
        }
    }

    private suspend fun persist(next: SettingsState): DomainResult<Unit> = try {
        val encoded = encodeSettings(next)
        if (transactionRunner?.stage(store, KEY, encoded) != true) {
            val previous = store.snapshotContents(setOf(KEY))
            try {
                store.put(KEY, encoded)
            } catch (failure: Throwable) {
                store.restoreContents(previous, setOf(KEY))
                throw failure
            }
        }
        state = next
        if (transactionRunner?.hasActiveTransaction() != true) publish()
        DomainResult.Ok(Unit)
    } catch (failure: Throwable) {
        integrity("settings_persist", failure)
    }

    private fun publish() {
        _settings.value = state.settings
        _activeWorldbookState.value = state.activeWorldbookState
        _activePresetId.value = state.activePresetId
    }

    private companion object { const val KEY = "repository.settings" }
}

private fun <T> List<T>.toLinkedHashSet(): LinkedHashSet<T> = LinkedHashSet(this)
