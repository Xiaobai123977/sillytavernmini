package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

internal fun b5Doc(text: String): RawJsonDocument = RawJsonDocument.fromJsonString(text)

internal fun b5Params(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

internal fun b5Auth(): BridgeAuthContext = BridgeAuthContext.of("proxy", "runtime", "frame", "token", "https://example.test")

internal fun b5Request(
    method: String,
    params: JsonObject = JsonObject(emptyMap()),
    chatId: ChatId? = null,
    baseRevision: Long = 0,
    scopeEpoch: Long = 1,
    requestId: String = "req-" + method,
): BridgeRequestEnvelope = BridgeRequestEnvelope.of(
    requestId = requestId,
    frameId = "frame",
    method = method,
    scopeEpoch = scopeEpoch,
    baseRevision = baseRevision,
    params = RawJsonDocument.of(params),
    runtimeId = "runtime",
    chatId = chatId,
)

internal fun DomainResult<RawJsonDocument>.b5Value(): JsonElement = when (this) {
    is DomainResult.Ok -> value.root
    is DomainResult.Err -> error("Expected Ok but got " + error.code + ": " + error.message)
}

internal fun DomainResult<RawJsonDocument>.b5Error(): DomainError = when (this) {
    is DomainResult.Err -> error
    is DomainResult.Ok -> error("Expected Err but got " + value.root)
}

internal fun b5Message(id: String, role: String, text: String, system: Boolean = false, hidden: Boolean = false): ChatMessage =
    ChatMessage.of(MessageId(id), role, role, null, text, listOf(text), 0, system, 0, RawJsonDocument.empty(), listOf(RawJsonDocument.empty()), listOf(RawJsonDocument.empty()), hidden)

internal fun b5Snapshot(
    chatId: ChatId = ChatId("chat-1"),
    characterId: CharacterId? = CharacterId("char-1"),
    personaId: PersonaId? = PersonaId("persona-1"),
    messages: List<ChatMessage> = emptyList(),
): ChatSessionSnapshot = ChatSessionSnapshot.of(
    ChatSessionSummary(chatId, characterId, null, "chat", messages.size, 1, 0),
    messages,
    personaId,
    emptyList(),
)

internal open class B5FakeChatRepository(initial: List<ChatSessionSnapshot> = emptyList()) : ChatRepository {
    val store = LinkedHashMap<ChatId, ChatSessionSnapshot>().also { map -> initial.forEach { map[it.summary.id] = it } }
    private val _sessions = MutableStateFlow(store.values.map { it.summary })
    override val sessions: StateFlow<List<ChatSessionSummary>> = _sessions.asStateFlow()
    override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?): DomainResult<PageResult<ChatSessionSummary>> =
        DomainResult.Ok(PageResult.of(_sessions.value, null, _sessions.value.size))
    override suspend fun get(id: ChatId): DomainResult<ChatSessionSnapshot> = store[id]?.let { DomainResult.Ok(it) }
        ?: DomainResult.Err(DomainError.NotFound("chat", id.value, "Chat not found"))
    override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
        val current = store[snapshot.summary.id]
        if (expectedRevision != null && current != null && current.summary.revision != expectedRevision) {
            return DomainResult.Err(DomainError.Conflict.of("chat", snapshot.summary.id.value, setOf("revision"), "stale"))
        }
        val saved = ChatSessionSnapshot.of(
            snapshot.summary.copy(revision = (current?.summary?.revision ?: 0L) + 1, messageCount = snapshot.messages.size),
            snapshot.messages, snapshot.activePersonaId, snapshot.boundWorldbookIds, snapshot.integritySlug, snapshot.chatMetadata,
        )
        store[saved.summary.id] = saved
        _sessions.value = store.values.map { it.summary }
        return DomainResult.Ok(saved)
    }
    override suspend fun delete(id: ChatId): DomainResult<Unit> { store.remove(id); _sessions.value = store.values.map { it.summary }; return DomainResult.Ok(Unit) }
}

internal class B5FakeCharacterRepository : CharacterRepository {
    private val store = LinkedHashMap<CharacterId, CharacterDetail>()
    private val _characters = MutableStateFlow<List<CharacterSummary>>(emptyList())
    override val characters: StateFlow<List<CharacterSummary>> = _characters.asStateFlow()

    fun seed(name: String, data: JsonObject = JsonObject(emptyMap()), id: String? = null): CharacterDetail {
        val characterId = CharacterId(id ?: ("char-" + (store.size + 1)))
        val fields = LinkedHashMap<String, JsonElement>().also { it["name"] = JsonPrimitive(name); data.forEach { (k, v) -> it[k] = v } }
        val root = buildJsonObject {
            put("spec", "chara_card_v3"); put("spec_version", "3.0"); put("data", JsonObject(fields))
        }
        val detail = detailOf(characterId, RawJsonDocument.of(root), 0)
        store[characterId] = detail
        publish()
        return detail
    }

    private fun detailOf(id: CharacterId, document: RawJsonDocument, revision: Long): CharacterDetail {
        val root = document.root as? JsonObject ?: JsonObject(emptyMap())
        val data = root["data"] as? JsonObject ?: root
        val name = data.str("name") ?: id.value
        val summary = CharacterSummary.of(id, name, data.str("creator") ?: "", emptyList(), CardContainerFormat.JSON, CardSpecVersion.V3, false, false, revision, 0)
        val alt = (data["alternate_greetings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        return CharacterDetail.of(summary, data.str("description") ?: "", data.str("personality") ?: "", data.str("scenario") ?: "",
            data.str("first_mes") ?: "", alt, data.str("system_prompt") ?: "", data.str("post_history_instructions") ?: "",
            data.str("creator_notes") ?: "", data.str("world"), document)
    }

    private fun publish() { _characters.value = store.values.map { it.summary } }

    override fun observe(id: CharacterId) = MutableStateFlow(store[id]).asStateFlow()
    override suspend fun listPage(page: PageRequest, query: String?): DomainResult<PageResult<CharacterSummary>> =
        DomainResult.Ok(PageResult.of(store.values.map { it.summary }, null, store.size))
    override suspend fun get(id: CharacterId): DomainResult<CharacterDetail> = store[id]?.let { DomainResult.Ok(it) }
        ?: DomainResult.Err(DomainError.NotFound("character", id.value, "Character not found"))
    override suspend fun create(name: String, initialFields: Map<String, JsonElement>): DomainResult<CharacterDetail> {
        val id = CharacterId("char-" + (store.size + 1))
        val fields = LinkedHashMap<String, JsonElement>().also { it["name"] = JsonPrimitive(name); initialFields.forEach { (k, v) -> it[k] = v } }
        val root = buildJsonObject { put("spec", "chara_card_v3"); put("spec_version", "3.0"); put("data", JsonObject(fields)) }
        val detail = detailOf(id, RawJsonDocument.of(root), 0)
        store[id] = detail; publish(); return DomainResult.Ok(detail)
    }
    override suspend fun importBytes(bytes: ByteArray, fileName: String): DomainResult<CardImportResult> {
        val root = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) }.getOrNull() as? JsonObject
            ?: return DomainResult.Err(DomainError.Validation("invalid_character", "invalid"))
        val id = CharacterId("char-" + (store.size + 1))
        val detail = detailOf(id, RawJsonDocument.of(root), 0)
        store[id] = detail; publish(); return DomainResult.Ok(CardImportResult.of(detail))
    }
    override suspend fun importBytes(source: ByteSource, fileName: String): DomainResult<CardImportResult> = importBytes(source.readAll(), fileName)
    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray> =
        store[id]?.rawDocument?.root?.toString()?.toByteArray(Charsets.UTF_8)?.let { DomainResult.Ok(it) }
            ?: DomainResult.Err(DomainError.NotFound("character", id.value, "Character not found"))
    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat, sink: ByteSink): DomainResult<Unit> =
        when (val exported = exportBytes(id, format)) {
            is DomainResult.Err -> exported
            is DomainResult.Ok -> { sink.write(exported.value); DomainResult.Ok(Unit) }
        }
    override suspend fun patch(id: CharacterId, patch: FieldPatch): DomainResult<CharacterDetail> {
        val current = store[id] ?: return DomainResult.Err(DomainError.NotFound("character", id.value, "Character not found"))
        val applied = patch.applyTo(RevisionedDocument(current.summary.revision, current.rawDocument), "character", id.value)
        if (applied is DomainResult.Err) return applied
        val updated = detailOf(id, (applied as DomainResult.Ok).value.document, current.summary.revision + 1)
        store[id] = updated; publish(); return DomainResult.Ok(updated)
    }
    override suspend fun delete(id: CharacterId): DomainResult<Unit> {
        if (store.remove(id) == null) return DomainResult.Err(DomainError.NotFound("character", id.value, "Character not found"))
        publish(); return DomainResult.Ok(Unit)
    }
}

internal open class B5FakePresetRepository : PresetRepository {
    private val store = LinkedHashMap<PresetId, PresetDetail>()
    private val _presets = MutableStateFlow<List<PresetSummary>>(emptyList())
    override val presets: StateFlow<List<PresetSummary>> = _presets.asStateFlow()
    fun seed(name: String, document: JsonObject, id: String? = null): PresetDetail {
        val presetId = PresetId(id ?: ("preset-" + (store.size + 1)))
        val summary = PresetSummary(presetId, name, PresetKind.OPENAI, false, 0, 0)
        val detail = PresetDetail(summary, RawJsonDocument.of(document.withB5("name", JsonPrimitive(name))))
        store[presetId] = detail; publish(); return detail
    }
    private fun publish() { _presets.value = store.values.map { it.summary } }
    override suspend fun listPage(page: PageRequest): DomainResult<PageResult<PresetSummary>> = DomainResult.Ok(PageResult.of(store.values.map { it.summary }, null, store.size))
    override suspend fun get(id: PresetId): DomainResult<PresetDetail> = store[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("preset", id.value, "Preset not found"))
    override suspend fun create(name: String, kind: PresetKind): DomainResult<PresetDetail> {
        val id = PresetId("preset-" + (store.size + 1))
        val detail = PresetDetail(PresetSummary(id, name, kind, false, 0, 0), RawJsonDocument.of(buildJsonObject { put("name", name) }))
        store[id] = detail; publish(); return DomainResult.Ok(detail)
    }
    override suspend fun importJson(rawJson: String, kind: PresetKind): DomainResult<PresetDetail> {
        val root = runCatching { Json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_json", "invalid"))
        return create(root.str("name") ?: "Imported", kind)
    }
    override suspend fun exportJson(id: PresetId): DomainResult<String> = store[id]?.rawDocument?.root?.toString()?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("preset", id.value, "Preset not found"))
    override suspend fun patch(id: PresetId, patch: FieldPatch): DomainResult<PresetDetail> {
        val current = store[id] ?: return DomainResult.Err(DomainError.NotFound("preset", id.value, "Preset not found"))
        val applied = patch.applyTo(RevisionedDocument(current.summary.revision, current.rawDocument), "preset", id.value)
        if (applied is DomainResult.Err) return applied
        val doc = (applied as DomainResult.Ok).value.document
        val name = (doc.root as? JsonObject)?.str("name") ?: current.summary.name
        val updated = current.copy(summary = current.summary.copy(name = name, revision = current.summary.revision + 1), rawDocument = doc)
        store[id] = updated; publish(); return DomainResult.Ok(updated)
    }
    override suspend fun delete(id: PresetId): DomainResult<Unit> {
        if (store.remove(id) == null) return DomainResult.Err(DomainError.NotFound("preset", id.value, "Preset not found"))
        publish(); return DomainResult.Ok(Unit)
    }
}

internal class B5FakePersonaRepository : PersonaRepository {
    private val store = LinkedHashMap<PersonaId, PersonaDetail>()
    private val _personas = MutableStateFlow<List<PersonaSummary>>(emptyList())
    override val personas: StateFlow<List<PersonaSummary>> = _personas.asStateFlow()
    fun seed(name: String, document: JsonObject = JsonObject(emptyMap()), id: String? = null): PersonaDetail {
        val personaId = PersonaId(id ?: ("persona-" + (store.size + 1)))
        val doc = document.withB5("name", JsonPrimitive(name))
        val summary = PersonaSummary(personaId, name, (doc["isDefault"] as? JsonPrimitive)?.booleanOrNull ?: false, 0, 0)
        val detail = PersonaDetail(summary, doc.str("description") ?: "", RawJsonDocument.of(doc))
        store[personaId] = detail; publish(); return detail
    }
    private fun publish() { _personas.value = store.values.map { it.summary } }
    override suspend fun listPage(page: PageRequest): DomainResult<PageResult<PersonaSummary>> = DomainResult.Ok(PageResult.of(store.values.map { it.summary }, null, store.size))
    override suspend fun get(id: PersonaId): DomainResult<PersonaDetail> = store[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("persona", id.value, "Persona not found"))
    override suspend fun create(name: String): DomainResult<PersonaDetail> = DomainResult.Ok(seed(name))
    override suspend fun patch(id: PersonaId, patch: FieldPatch): DomainResult<PersonaDetail> {
        val current = store[id] ?: return DomainResult.Err(DomainError.NotFound("persona", id.value, "Persona not found"))
        val applied = patch.applyTo(RevisionedDocument(current.summary.revision, current.rawDocument), "persona", id.value)
        if (applied is DomainResult.Err) return applied
        val doc = (applied as DomainResult.Ok).value.document
        val obj = doc.root as? JsonObject ?: JsonObject(emptyMap())
        val updated = PersonaDetail(current.summary.copy(name = obj.str("name") ?: current.summary.name, isDefault = (obj["isDefault"] as? JsonPrimitive)?.booleanOrNull ?: current.summary.isDefault, revision = current.summary.revision + 1), obj.str("description") ?: "", doc)
        store[id] = updated; publish(); return DomainResult.Ok(updated)
    }
    override suspend fun delete(id: PersonaId): DomainResult<Unit> {
        if (store.remove(id) == null) return DomainResult.Err(DomainError.NotFound("persona", id.value, "Persona not found"))
        publish(); return DomainResult.Ok(Unit)
    }
}

internal class B5FakeRegexRepository : RegexRepository {
    private val store = LinkedHashMap<RegexScriptId, RegexScriptDetail>()
    private val _scripts = MutableStateFlow<List<RegexScriptSummary>>(emptyList())
    override val globalScripts: StateFlow<List<RegexScriptSummary>> = _scripts.asStateFlow()
    private fun publish() { _scripts.value = store.values.map { it.summary } }
    override suspend fun listPage(page: PageRequest): DomainResult<PageResult<RegexScriptSummary>> = DomainResult.Ok(PageResult.of(store.values.map { it.summary }, null, store.size))
    override suspend fun get(id: RegexScriptId): DomainResult<RegexScriptDetail> = store[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("regex", id.value, "Regex not found"))
    override suspend fun create(name: String): DomainResult<RegexScriptDetail> {
        val id = RegexScriptId("regex-" + (store.size + 1))
        val doc = RawJsonDocument.of(buildJsonObject { put("name", name); put("disabled", false); put("scriptName", name); put("findRegex", ""); put("replaceString", ""); put("placement", JsonArray(emptyList())) })
        val detail = RegexScriptDetail(RegexScriptSummary(id, name, false, 0, 0), doc)
        store[id] = detail; publish(); return DomainResult.Ok(detail)
    }
    override suspend fun patch(id: RegexScriptId, patch: FieldPatch): DomainResult<RegexScriptDetail> {
        val current = store[id] ?: return DomainResult.Err(DomainError.NotFound("regex", id.value, "Regex not found"))
        val applied = patch.applyTo(RevisionedDocument(current.summary.revision, current.rawDocument), "regex", id.value)
        if (applied is DomainResult.Err) return applied
        val doc = (applied as DomainResult.Ok).value.document
        val obj = doc.root as? JsonObject ?: JsonObject(emptyMap())
        val name = obj.str("name") ?: obj.str("scriptName") ?: current.summary.name
        val updated = RegexScriptDetail(current.summary.copy(name = name, revision = current.summary.revision + 1), doc)
        store[id] = updated; publish(); return DomainResult.Ok(updated)
    }
    override suspend fun delete(id: RegexScriptId): DomainResult<Unit> {
        if (store.remove(id) == null) return DomainResult.Err(DomainError.NotFound("regex", id.value, "Regex not found"))
        publish(); return DomainResult.Ok(Unit)
    }
}

internal class B5FakeSettingsRepository : SettingsRepository {
    override val settings = MutableStateFlow(SettingsSnapshot(0, RawJsonDocument.empty()))
    private val _activeWorldbookState = MutableStateFlow(ActiveWorldbookState.of(revision = 0))
    override val activeWorldbookState: StateFlow<ActiveWorldbookState> = _activeWorldbookState.asStateFlow()
    private val _activePresetId = MutableStateFlow<PresetId?>(null)
    override val activePresetId: StateFlow<PresetId?> = _activePresetId.asStateFlow()
    override suspend fun patchSettings(patch: FieldPatch): DomainResult<SettingsSnapshot> = DomainResult.Ok(settings.value)
    override suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val current = _activeWorldbookState.value
        val ids = current.globalEnabledIds.toMutableList()
        if (enabled && id !in ids) ids += id
        if (!enabled) ids.removeAll { it == id }
        val next = ActiveWorldbookState.of(ids, current.characterBindings, current.chatBindings, current.revision + 1)
        _activeWorldbookState.value = next; return DomainResult.Ok(next)
    }
    override suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val current = _activeWorldbookState.value
        val bindings = current.characterBindings.toMutableMap().also { it[characterId] = worldbookIds.distinct() }
        val next = ActiveWorldbookState.of(current.globalEnabledIds, bindings, current.chatBindings, current.revision + 1)
        _activeWorldbookState.value = next; return DomainResult.Ok(next)
    }
    override suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val current = _activeWorldbookState.value
        val bindings = current.chatBindings.toMutableMap().also { it[chatId] = worldbookIds.distinct() }
        val next = ActiveWorldbookState.of(current.globalEnabledIds, current.characterBindings, bindings, current.revision + 1)
        _activeWorldbookState.value = next; return DomainResult.Ok(next)
    }
    override suspend fun removeWorldbookReferences(id: WorldbookId): DomainResult<ActiveWorldbookState> {
        val current = _activeWorldbookState.value
        val next = ActiveWorldbookState.of(
            current.globalEnabledIds.filterNot { it == id },
            current.characterBindings.mapValues { (_, values) -> values.filterNot { it == id } },
            current.chatBindings.mapValues { (_, values) -> values.filterNot { it == id } },
            current.revision + 1,
        )
        _activeWorldbookState.value = next; return DomainResult.Ok(next)
    }
    override suspend fun removeCharacterReferences(id: CharacterId): DomainResult<Unit> {
        val current = _activeWorldbookState.value
        _activeWorldbookState.value = ActiveWorldbookState.of(current.globalEnabledIds, current.characterBindings - id, current.chatBindings, current.revision + 1)
        return DomainResult.Ok(Unit)
    }
    override suspend fun setActivePreset(id: PresetId?): DomainResult<Unit> { _activePresetId.value = id; return DomainResult.Ok(Unit) }
}

internal class B5FakeWorldbookRepository : WorldbookRepository {
    private val store = LinkedHashMap<WorldbookId, WorldbookDetail>()
    private val _worldbooks = MutableStateFlow<List<WorldbookSummary>>(emptyList())
    override val worldbooks: StateFlow<List<WorldbookSummary>> = _worldbooks.asStateFlow()
    fun seed(name: String, root: JsonObject = buildJsonObject { put("entries", JsonObject(emptyMap())) }, id: String? = null): WorldbookDetail {
        val worldbookId = WorldbookId(id ?: ("wb-" + (store.size + 1)))
        val entriesValue = root["entries"]
        val count = when (entriesValue) { is JsonArray -> entriesValue.size; is JsonObject -> entriesValue.size; else -> 0 }
        val summary = WorldbookSummary(worldbookId, name, count, 0, 0)
        val detail = WorldbookDetail(summary, RawJsonDocument.of(root))
        store[worldbookId] = detail; publish(); return detail
    }
    private fun publish() { _worldbooks.value = store.values.map { it.summary } }
    override suspend fun listPage(page: PageRequest): DomainResult<PageResult<WorldbookSummary>> = DomainResult.Ok(PageResult.of(store.values.map { it.summary }, null, store.size))
    override suspend fun get(id: WorldbookId): DomainResult<WorldbookDetail> = store[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("worldbook", id.value, "Worldbook not found"))
    override suspend fun create(name: String): DomainResult<WorldbookDetail> = DomainResult.Ok(seed(name, id = "wb-" + (store.size + 1)))
    override suspend fun importJson(rawJson: String, nameHint: String?): DomainResult<WorldbookDetail> {
        val root = runCatching { Json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_json", "invalid"))
        return DomainResult.Ok(seed(nameHint ?: root.str("name") ?: "Imported", root, id = "wb-" + (store.size + 1)))
    }
    override suspend fun exportJson(id: WorldbookId): DomainResult<String> = store[id]?.rawDocument?.root?.toString()?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("worldbook", id.value, "Worldbook not found"))
    override suspend fun patch(id: WorldbookId, patch: FieldPatch): DomainResult<WorldbookDetail> {
        val current = store[id] ?: return DomainResult.Err(DomainError.NotFound("worldbook", id.value, "Worldbook not found"))
        val applied = patch.applyTo(RevisionedDocument(current.summary.revision, current.rawDocument), "worldbook", id.value)
        if (applied is DomainResult.Err) return applied
        val doc = (applied as DomainResult.Ok).value.document
        val entriesValue = (doc.root as? JsonObject)?.get("entries")
        val count = when (entriesValue) { is JsonArray -> entriesValue.size; is JsonObject -> entriesValue.size; else -> 0 }
        val updated = WorldbookDetail(current.summary.copy(entryCount = count, revision = current.summary.revision + 1), doc)
        store[id] = updated; publish(); return DomainResult.Ok(updated)
    }
    override suspend fun delete(id: WorldbookId): DomainResult<Unit> {
        if (store.remove(id) == null) return DomainResult.Err(DomainError.NotFound("worldbook", id.value, "Worldbook not found"))
        publish(); return DomainResult.Ok(Unit)
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.withB5(key: String, value: JsonElement): JsonObject = JsonObject(LinkedHashMap(this).also { it[key] = value })
