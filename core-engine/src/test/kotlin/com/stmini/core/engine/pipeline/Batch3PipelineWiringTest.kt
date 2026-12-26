package com.stmini.core.engine.pipeline

import com.stmini.core.engine.ejs.EjsTemplateEngine
import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.engine.prompt.PromptConverters
import com.stmini.core.engine.prompt.PromptInputs
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.prompt.PromptNames
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.engine.worldinfo.WorldInfoTimedState
import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

private class B3Ids : IdGenerator {
    private val seq = AtomicInteger()
    override fun nextId(prefix: String) = "$prefix-${seq.incrementAndGet()}"
    override fun nextToken(bytes: Int) = "token"
}
private object B3Clock : Clock { override fun nowEpochMs(): Long = 1000L }

private class B3ChatRepository : ChatRepository {
    private val records = linkedMapOf<ChatId, ChatSessionSnapshot>()
    private val _sessions = MutableStateFlow<List<ChatSessionSummary>>(emptyList())
    override val sessions: StateFlow<List<ChatSessionSummary>> = _sessions.asStateFlow()
    override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) =
        DomainResult.Ok(PageResult.of(records.values.map { it.summary }, null, records.size))
    override suspend fun get(id: ChatId) = records[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("chat", id.value, "missing"))
    override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
        val old = records[snapshot.summary.id]
        if (old == null && expectedRevision != null) return DomainResult.Err(DomainError.NotFound("chat", snapshot.summary.id.value, "missing"))
        if (old != null && (expectedRevision == null || expectedRevision != old.summary.revision)) {
            return DomainResult.Err(DomainError.Conflict.of("chat", snapshot.summary.id.value, setOf("revision"), "conflict"))
        }
        val revision = (old?.summary?.revision ?: -1L) + 1L
        val normalized = ChatSessionSnapshot.of(
            snapshot.summary.copy(messageCount = snapshot.messages.size, revision = revision, updatedAtEpochMs = 1000L + revision),
            snapshot.messages, snapshot.activePersonaId, snapshot.boundWorldbookIds, snapshot.integritySlug, snapshot.chatMetadata,
        )
        records[normalized.summary.id] = normalized
        _sessions.value = records.values.map { it.summary }
        return DomainResult.Ok(normalized)
    }
    override suspend fun delete(id: ChatId): DomainResult<Unit> { records.remove(id); _sessions.value = records.values.map { it.summary }; return DomainResult.Ok(Unit) }
    fun stored(id: ChatId): ChatSessionSnapshot? = records[id]
}

private class B3Settings(private var presetId: PresetId? = null) : SettingsRepository {
    private val _settings = MutableStateFlow(SettingsSnapshot(0, RawJsonDocument.empty()))
    private val _worldbooks = MutableStateFlow(ActiveWorldbookState.of(revision = 0))
    private val _preset = MutableStateFlow<PresetId?>(presetId)
    override val settings: StateFlow<SettingsSnapshot> = _settings.asStateFlow()
    override val activeWorldbookState: StateFlow<ActiveWorldbookState> = _worldbooks.asStateFlow()
    override val activePresetId: StateFlow<PresetId?> = _preset.asStateFlow()
    override suspend fun patchSettings(patch: FieldPatch) = DomainResult.Ok(_settings.value)
    override suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long) = DomainResult.Ok(_worldbooks.value)
    override suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long) = DomainResult.Ok(_worldbooks.value)
    override suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long) = DomainResult.Ok(_worldbooks.value)
    override suspend fun removeWorldbookReferences(id: WorldbookId) = DomainResult.Ok(_worldbooks.value)
    override suspend fun removeCharacterReferences(id: CharacterId) = DomainResult.Ok(Unit)
    override suspend fun setActivePreset(id: PresetId?) = DomainResult.Ok(Unit)
}

private class B3CharacterRepository(private val detail: CharacterDetail) : CharacterRepository {
    private val _characters = MutableStateFlow(listOf(detail.summary))
    override val characters: StateFlow<List<CharacterSummary>> = _characters.asStateFlow()
    override fun observe(id: CharacterId): Flow<CharacterDetail?> = flowOf(if (id == detail.summary.id) detail else null)
    override suspend fun listPage(page: PageRequest, query: String?) = DomainResult.Ok(PageResult.of(listOf(detail.summary), null, 1))
    override suspend fun get(id: CharacterId) = if (id == detail.summary.id) DomainResult.Ok(detail) else DomainResult.Err(DomainError.NotFound("character", id.value, "missing"))
    override suspend fun create(name: String, initialFields: Map<String, JsonElement>) = DomainResult.Ok(detail)
    override suspend fun importBytes(bytes: ByteArray, fileName: String) = DomainResult.Ok(CardImportResult.of(detail))
    override suspend fun importBytes(source: ByteSource, fileName: String) = DomainResult.Ok(CardImportResult.of(detail))
    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat) = DomainResult.Ok(ByteArray(0))
    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat, sink: ByteSink) = DomainResult.Ok(Unit)
    override suspend fun patch(id: CharacterId, patch: FieldPatch) = DomainResult.Ok(detail)
    override suspend fun delete(id: CharacterId) = DomainResult.Ok(Unit)
}

private class B3WorldbookRepository(private val detail: WorldbookDetail?) : WorldbookRepository {
    private val _worldbooks = MutableStateFlow(detail?.let { listOf(it.summary) }.orEmpty())
    override val worldbooks: StateFlow<List<WorldbookSummary>> = _worldbooks.asStateFlow()
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(_worldbooks.value, null, _worldbooks.value.size))
    override suspend fun get(id: WorldbookId) = detail?.takeIf { it.summary.id == id }?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun importJson(rawJson: String, nameHint: String?) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun exportJson(id: WorldbookId) = DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
    override suspend fun patch(id: WorldbookId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
    override suspend fun delete(id: WorldbookId) = DomainResult.Ok(Unit)
}

private class B3PresetRepository(private val detail: PresetDetail) : PresetRepository {
    override val presets = MutableStateFlow<List<PresetSummary>>(listOf(detail.summary))
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(presets.value, null, 1))
    override suspend fun get(id: PresetId) = if (id == detail.summary.id) DomainResult.Ok(detail) else DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
    override suspend fun create(name: String, kind: PresetKind) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun importJson(rawJson: String, kind: PresetKind) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun exportJson(id: PresetId) = DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
    override suspend fun patch(id: PresetId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
    override suspend fun delete(id: PresetId) = DomainResult.Ok(Unit)
}

private class B3RegexRepository : RegexRepository {
    override val globalScripts = MutableStateFlow<List<RegexScriptSummary>>(emptyList())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<RegexScriptSummary>(), null, 0))
    override suspend fun get(id: RegexScriptId) = DomainResult.Err(DomainError.NotFound("regex", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun patch(id: RegexScriptId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("regex", id.value, "missing"))
    override suspend fun delete(id: RegexScriptId) = DomainResult.Ok(Unit)
}

private class B3PersonaRepository : PersonaRepository {
    override val personas = MutableStateFlow<List<PersonaSummary>>(emptyList())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<PersonaSummary>(), null, 0))
    override suspend fun get(id: PersonaId) = DomainResult.Err(DomainError.NotFound("persona", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun patch(id: PersonaId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("persona", id.value, "missing"))
    override suspend fun delete(id: PersonaId) = DomainResult.Ok(Unit)
}

private class B3GroupRepository : GroupRepository {
    override val groups = MutableStateFlow<List<GroupSummary>>(emptyList())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<GroupSummary>(), null, 0))
    override suspend fun get(id: GroupId) = DomainResult.Err(DomainError.NotFound("group", id.value, "missing"))
    override suspend fun create(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun patch(id: GroupId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("group", id.value, "missing"))
    override suspend fun setMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId>) = DomainResult.Err(DomainError.NotFound("group", id.value, "missing"))
    override suspend fun delete(id: GroupId) = DomainResult.Ok(Unit)
}

private class B3Resolver(private val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, private val model: String = "gpt-4o") : ModelConfigResolver {
    override suspend fun resolvePlan(request: PlanResolveRequest) = DomainResult.Ok(
        GenerationPlan.of(
            PlanStatus.READY,
            listOf(ResolvedExecutionTarget.of(
                PoolEntryId("pool"), ProviderId("provider"), kind, "https://example.com",
                if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null,
                model, emptyMap(), emptySet(), SecretMaterial.of("secret"), SamplingConfig.of(),
            )),
            AiRoutingConfig(),
        ),
    )
}

private class B3LlmClient : LlmClient {
    private val count = AtomicInteger()
    @Volatile var lastRequest: LlmRequest? = null
    override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> {
        lastRequest = request
        return flowOf(
            LlmStreamEvent.TextDelta("answer-${count.incrementAndGet()}"),
            LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "model", "stop", null),
        )
    }
    override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
}

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

private fun metadataKey(snapshot: ChatSessionSnapshot, key: String): JsonElement? {
    val root = snapshot.chatMetadata.root as? JsonObject ?: return null
    val inner = root["chat_metadata"] as? JsonObject
    return inner?.get(key) ?: root[key]
}

private fun pipelinePresetRaw(): String = """{"prompts":[
    {"identifier":"system","name":"System","role":"system","content":"You are {{char}}.","system_prompt":true,"marker":false},
    {"identifier":"charDescription","name":"Char Description","role":"system","content":"{{description}}","system_prompt":true,"marker":false},
    {"identifier":"scenario","name":"Scenario","role":"system","content":"{{scenario}}","system_prompt":true,"marker":false},
    {"identifier":"worldInfoBefore","name":"World Info Before","role":"system","content":"","system_prompt":true,"marker":true},
    {"identifier":"chatHistory","name":"Chat History","role":"system","content":"","system_prompt":true,"marker":true}
],"prompt_order":[{"character_id":100001,"order":[
    {"identifier":"system","enabled":true},{"identifier":"charDescription","enabled":true},
    {"identifier":"scenario","enabled":true},{"identifier":"worldInfoBefore","enabled":true},{"identifier":"chatHistory","enabled":true}
]}]}"""

private fun pipelinePreset(): PresetDetail = PresetDetail(
    PresetSummary(PresetId("pipeline-preset"), "Pipeline", PresetKind.OPENAI, true, 0, 0),
    RawJsonDocument.fromJsonString(pipelinePresetRaw()),
)

private fun characterDetail(
    description: String = "{{char}} knows magic",
    scenario: String = "scenario",
    firstMessage: String = "Hello",
    depthPrompt: JsonObject? = null,
): CharacterDetail {
    val id = CharacterId("character-1")
    val summary = CharacterSummary.of(id, "Ada", "creator", listOf("ejs"), CardContainerFormat.JSON, CardSpecVersion.V3, true, false, 0, 0)
    val data = buildJsonObject {
        put("name", JsonPrimitive("Ada"))
        put("description", JsonPrimitive(description))
        put("personality", JsonPrimitive("curious"))
        put("scenario", JsonPrimitive(scenario))
        put("first_mes", JsonPrimitive(firstMessage))
        put("mes_example", JsonPrimitive(""))
        if (depthPrompt != null) put("extensions", buildJsonObject { put("depth_prompt", depthPrompt) })
    }
    val raw = buildJsonObject { put("spec", JsonPrimitive("chara_card_v3")); put("data", data) }
    return CharacterDetail.of(summary, description, "curious", scenario, firstMessage, emptyList(), "", "", "", null, RawJsonDocument.fromJsonObject(raw))
}

private fun worldbookDetail(entries: List<JsonObject>, tokenBudget: Int? = null): WorldbookDetail {
    val entriesObject = buildJsonObject { entries.forEachIndexed { index, obj -> put(index.toString(), obj) } }
    val root = buildJsonObject {
        if (tokenBudget != null) put("token_budget", JsonPrimitive(tokenBudget))
        put("entries", entriesObject)
    }
    return WorldbookDetail(WorldbookSummary(WorldbookId("wb-1"), "Lorebook", entries.size, 0, 0), RawJsonDocument.fromJsonObject(root))
}

private fun wiEntry(
    content: String,
    key: List<String> = emptyList(),
    comment: String = "",
    disabled: Boolean = false,
    constant: Boolean = false,
    sticky: Int? = null,
    cooldown: Int? = null,
): JsonObject = buildJsonObject {
    put("key", JsonArray(key.map(::JsonPrimitive)))
    put("content", JsonPrimitive(content))
    put("comment", JsonPrimitive(comment))
    if (disabled) put("disable", JsonPrimitive(true))
    if (constant) put("constant", JsonPrimitive(true))
    put("position", JsonPrimitive(0))
    put("order", JsonPrimitive(100))
    sticky?.let { put("sticky", JsonPrimitive(it)) }
    cooldown?.let { put("cooldown", JsonPrimitive(it)) }
}

private fun buildFacade(
    character: CharacterDetail,
    chats: B3ChatRepository,
    worldbook: WorldbookDetail? = null,
    resolver: B3Resolver = B3Resolver(),
    llm: B3LlmClient = B3LlmClient(),
    preset: PresetDetail = pipelinePreset(),
    prefs: ChatGenPreferences = ChatGenPreferences(streamEnabled = false),
    globalAuthorsNote: AuthorsNoteConfig? = null,
): ChatFacadeImpl {
    val settings = B3Settings(preset.summary.id)
    return ChatFacadeImpl(
        B3CharacterRepository(character),
        B3WorldbookRepository(worldbook),
        B3PresetRepository(preset),
        B3RegexRepository(),
        B3PersonaRepository(),
        B3GroupRepository(),
        chats, settings, resolver, llm, B3Clock, B3Ids(), CoroutineScope(Dispatchers.Default),
        preferencesProvider = { prefs },
        globalAuthorsNoteProvider = globalAuthorsNote?.let { { it } },
    )
}

private suspend fun ChatFacadeImpl.createBoundSession(character: CharacterDetail, worldbookId: WorldbookId?): ChatSessionSnapshot {
    val session = (createSession(character.summary.id, "test") as DomainResult.Ok).value
    if (worldbookId == null) return session
    return (bindSessionResources(
        session.summary.id, session.summary.revision,
        OptionalField.Unset, OptionalField.Explicit.ofList(listOf(worldbookId)),
    ) as DomainResult.Ok).value
}

private suspend fun CoroutineScope.awaitGeneration(facade: ChatFacadeImpl, block: suspend () -> DomainResult<*>): ChatUiEvent {
    val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
    val result = block()
    assertTrue(result is DomainResult.Ok, "operation failed: $result")
    return withTimeout(5000) { completed.await() }
}

class Batch3PromptCoreUnitTest {
    private fun preset(vararg ids: String): com.stmini.core.engine.prompt.OpenAiPreset {
        val prompts = ids.joinToString(",") { id ->
            if (id == "chatHistory" || id == "worldInfoBefore") """{"identifier":"$id","name":"$id","content":"","role":"system","system_prompt":true,"marker":true}"""
            else """{"identifier":"$id","name":"$id","content":"${id.uppercase()}","role":"system","system_prompt":true,"marker":false}"""
        }
        val order = ids.joinToString(",") { """{"identifier":"$it","enabled":true}""" }
        return OpenAiPresetParser.parse(RawJsonDocument.fromJsonString("""{"prompts":[$prompts],"prompt_order":[{"character_id":100001,"order":[$order]}]}"""))
    }

    @Test fun `tokenizer routes model family and builds itemized breakdown with budget`() {
        val manager = PromptManager()
        val history = listOf(
            PromptMessage("user", JsonPrimitive("first old history message".repeat(4))),
            PromptMessage("assistant", JsonPrimitive("second old history message".repeat(4))),
            PromptMessage("user", JsonPrimitive("newest")),
        )
        val assembled = manager.assemble(
            preset("main", "charDescription", "worldInfoBefore", "chatHistory"),
            PromptInputs(
                worldInfoBefore = listOf("World lore entry"),
                authorNoteConfig = AuthorsNoteConfig("Keep it vivid", AuthorsNotePosition.IN_CHAT, 0, "system", 1, true),
                chatHistory = history,
            ),
            maxContext = 60,
            maxResponse = 10,
            modelId = "claude-3-5-sonnet-20241022",
            providerKind = ProviderKind.ANTHROPIC,
        )
        val breakdown = assembled.breakdown!!
        val expectedFamily = TokenizerEngine().resolveFamily("claude-3-5-sonnet-20241022", ProviderKind.ANTHROPIC)
        assertEquals(expectedFamily, breakdown.tokenizerFamily)
        assertEquals(50, breakdown.availableBudget)
        assertTrue(breakdown.trimmedHistoryMessages > 0)
        assertEquals(assembled.trimmedHistoryMessages, breakdown.trimmedHistoryMessages)
        assertTrue(breakdown.items.any { it.id == "main" && it.category == com.stmini.core.engine.tokenizer.PromptTokenCategory.SYSTEM_PROMPT })
        assertTrue(breakdown.items.any { it.category == com.stmini.core.engine.tokenizer.PromptTokenCategory.WORLD_INFO })
        assertTrue(breakdown.items.any { it.category == com.stmini.core.engine.tokenizer.PromptTokenCategory.AUTHORS_NOTE })
        assertTrue(breakdown.items.any { it.category == com.stmini.core.engine.tokenizer.PromptTokenCategory.CHAT_HISTORY })
        assertTrue(breakdown.framingTokens > 0)
        assertTrue(breakdown.categoryTotals.isNotEmpty())
        assertTrue(breakdown.remainingTokens >= 0 || breakdown.overflowTokens >= 0)
        val gpt = manager.assemble(preset("main"), modelId = "gpt-4o", providerKind = ProviderKind.OPENAI_COMPATIBLE)
        assertEquals(TokenizerEngine().resolveFamily("gpt-4o", ProviderKind.OPENAI_COMPATIBLE), gpt.breakdown!!.tokenizerFamily)
    }

    @Test fun `author note three-layer config overrides legacy scalars and interval semantics`() {
        val manager = PromptManager()
        val note = AuthorsNoteConfig("CONFIG_NOTE", AuthorsNotePosition.IN_CHAT, 1, "user", 1, true)
        val result = manager.assemble(
            preset("chatHistory"),
            PromptInputs(
                authorNote = "LEGACY_IGNORED",
                authorNotePosition = 0,
                chatHistory = listOf(PromptMessage("user", JsonPrimitive("old")), PromptMessage("assistant", JsonPrimitive("new"))),
                authorNoteConfig = note,
            ),
        )
        assertEquals(listOf("old", "CONFIG_NOTE", "new"), result.messages.map { it.content.jsonPrimitive.content })
        assertEquals("user", result.messages.first { it.content.jsonPrimitive.content == "CONFIG_NOTE" }.role)
        val disabled = manager.assemble(
            preset("chatHistory"),
            PromptInputs(authorNoteConfig = note.copy(enabled = false), chatHistory = listOf(PromptMessage("user", JsonPrimitive("old")))),
        )
        assertFalse(disabled.messages.any { it.content.jsonPrimitive.content.contains("CONFIG_NOTE") })
        assertFalse(note.copy(interval = 0).isActiveAt(1))
        assertTrue(note.copy(interval = 1).isActiveAt(0))
        assertTrue(note.copy(interval = 1).isActiveAt(5))
        val periodic = note.copy(interval = 3)
        assertFalse(periodic.isActiveAt(0))
        assertFalse(periodic.isActiveAt(2))
        assertTrue(periodic.isActiveAt(3))
        assertFalse(periodic.isActiveAt(4))
        assertTrue(periodic.isActiveAt(6))
    }

    @Test fun `prompt post-processing modes align with SillyTavern merge semantics`() {
        fun msg(role: String, content: String) = PromptMessage(role, JsonPrimitive(content))
        val names = PromptNames("Bot", "User")
        val base = listOf(msg("system", "S1"), msg("system", "S2"), msg("user", "U1"), msg("assistant", "A1"), msg("assistant", "A2"), msg("user", "U2"))
        assertEquals(base, PromptConverters.postProcessPrompt(base, PromptPostProcessingMode.NONE, names))

        val merged = PromptConverters.postProcessPrompt(base, PromptPostProcessingMode.MERGE, names)
        assertEquals(listOf("system", "user", "assistant", "user"), merged.map { it.role })
        assertEquals("S1\n\nS2", merged[0].content.jsonPrimitive.content)
        assertEquals("A1\n\nA2", merged[2].content.jsonPrimitive.content)

        val strictInput = listOf(msg("system", "S"), msg("assistant", "A"), msg("user", "U"))
        val semi = PromptConverters.postProcessPrompt(strictInput, PromptPostProcessingMode.SEMI_STRICT, names)
        assertEquals(listOf("system", "assistant", "user"), semi.map { it.role })
        assertEquals("S", semi[0].content.jsonPrimitive.content)

        val midSystem = listOf(msg("system", "S"), msg("user", "U0"), msg("system", "S2"), msg("assistant", "A"))
        val semiMerged = PromptConverters.postProcessPrompt(midSystem, PromptPostProcessingMode.SEMI_STRICT, names)
        assertEquals(1, semiMerged.count { it.role == "system" })
        assertTrue(semiMerged.none { it.role == "system" && it.content.jsonPrimitive.content.contains("S2") })
        assertEquals(listOf("system", "user", "assistant"), semiMerged.map { it.role })
        assertEquals("U0\n\nS2", semiMerged[1].content.jsonPrimitive.content)

        val strict = PromptConverters.postProcessPrompt(strictInput, PromptPostProcessingMode.STRICT, names)
        assertEquals(listOf("system", "user", "assistant", "user"), strict.map { it.role })
        assertEquals(PromptConverters.PLACEHOLDER, strict[1].content.jsonPrimitive.content)

        val single = PromptConverters.postProcessPrompt(listOf(msg("system", "S"), msg("user", "Hello"), msg("assistant", "Reply")), PromptPostProcessingMode.SINGLE_USER, names)
        assertEquals(1, single.size)
        assertTrue(single.all { it.role == "user" })
        val singleText = single.single().content.jsonPrimitive.content
        assertTrue(singleText.contains("User: Hello"))
        assertTrue(singleText.contains("Bot: Reply"))

        val toolCall = buildJsonObject { put("id", JsonPrimitive("tc1")); put("function", buildJsonObject { put("name", JsonPrimitive("search")) }) }
        val toolMessages = listOf(
            PromptMessage("assistant", JsonPrimitive("calling"), toolCalls = JsonArray(listOf(toolCall))),
            PromptMessage("tool", JsonPrimitive("result"), toolCallId = "tc1"),
        )
        val withTools = PromptConverters.postProcessPrompt(toolMessages, PromptPostProcessingMode.MERGE_TOOLS, names)
        assertEquals("assistant", withTools[0].role)
        assertNotNull(withTools[0].toolCalls)
        assertEquals("tool", withTools[1].role)
        val noTools = PromptConverters.postProcessPrompt(toolMessages, PromptPostProcessingMode.MERGE, names)
        assertNull(noTools.first { it.role == "assistant" }.toolCalls)
        assertEquals("user", noTools[1].role)

        val manager = PromptManager()
        val processed = manager.assemble(
            preset("main", "chatHistory"),
            PromptInputs(values = mapOf("main" to "SYS"), chatHistory = listOf(msg("user", "U1"), msg("user", "U2"))),
            postProcessingMode = PromptPostProcessingMode.MERGE,
        )
        assertEquals(1, processed.messages.count { it.role == "user" })
        assertEquals("U1\n\nU2", processed.messages.first { it.role == "user" }.content.jsonPrimitive.content)
        assertEquals(PromptPostProcessingMode.MERGE, processed.postProcessingMode)
    }
}

class Batch3FacadeWiringTest {
    @Test fun `ejs initial variables inject prompt and variable persistence work end to end`() = runBlocking {
        val description = "DESC <%= getvar('hero') %> visits=<% setvar('visits', (getvar('visits') || 0) + 1, {scope:'local'}); %><%= getvar('visits') %>"
        val scenario = "<% if (getvar('affection') > 5) { %>CLOSE<% } else { %>DISTANT<% } %>"
        val character = characterDetail(description = description, scenario = scenario, firstMessage = "Greetings")
        val worldbook = worldbookDetail(listOf(
            wiEntry("""{"affection":10,"hero":"Knight"}""", comment = "[InitialVariables]", disabled = true),
            wiEntry("INJECTED: <%= getvar('hero') %> / <%= getvar('affection') + 5 %>", comment = "@INJECT pos=0 role=system", disabled = true),
            wiEntry("LORE(<%= getvar('hero') %>)", key = listOf("dragon"), comment = "dragon lore"),
        ))
        val chats = B3ChatRepository()
        val llm = B3LlmClient()
        val facade = buildFacade(character, chats, worldbook, llm = llm)
        val session = facade.createBoundSession(character, worldbook.summary.id)

        val preview = (facade.previewPrompt(session.summary.id, "dragon") as DomainResult.Ok).value
        val allText = (preview.systemMessages + preview.conversationMessages).joinToString("\n") { it.content }
        assertTrue(allText.contains("DESC Knight visits=1"), allText)
        assertTrue(allText.contains("CLOSE"), allText)
        assertTrue(allText.contains("INJECTED: Knight / 15"), allText)
        assertTrue(allText.contains("LORE(Knight)"), allText)
        assertFalse(allText.contains("<%"), allText)
        assertFalse(allText.contains("@@initial_variables"), allText)
        assertTrue(preview.itemized != null)

        val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.sendUserMessage(session.summary.id, "dragon", "ejs-turn-1") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        val stored = chats.stored(session.summary.id)!!
        val vars = metadataKey(stored, ChatMetadataKeys.EJS_VARIABLES) as? JsonObject
        assertEquals(1.0, vars?.get("local")?.jsonObject?.get("visits")?.jsonPrimitive?.content?.toDouble())

        val second = (facade.previewPrompt(session.summary.id, "") as DomainResult.Ok).value
        val secondText = (second.systemMessages + second.conversationMessages).joinToString("\n") { it.content }
        assertTrue(secondText.contains("DESC Knight visits=2"), secondText)

        val storedNext = chats.stored(session.summary.id)!!
        val richMessage = ChatMessage.of(
            MessageId("render-ejs"), "assistant", "Ada", character.summary.id,
            "Render <%= getvar('hero') %> #<%= 2 + 3 %>", listOf("Render <%= getvar('hero') %> #<%= 2 + 3 %>"),
            0, false, 1000L, RawJsonDocument.empty(),
        )
        facade.openSession(session.summary.id)
        chats.save(ChatSessionSnapshot.of(storedNext.summary, storedNext.messages + richMessage, storedNext.activePersonaId, storedNext.boundWorldbookIds, storedNext.integritySlug, storedNext.chatMetadata), storedNext.summary.revision)
        val rendered = (facade.renderMessagesForDisplay(session.summary.id) as DomainResult.Ok).value
        assertTrue(rendered[richMessage.id]!!.contains("Render Knight #5"), rendered[richMessage.id])
    }

    @Test fun `tokenizer drives itemized preview and world info token budget`() = runBlocking {
        val bigWord = "MARKER" + "a".repeat(300)
        val worldbook = worldbookDetail(listOf(wiEntry(bigWord, key = listOf("dragon"), comment = "big lore")), tokenBudget = 5)
        val character = characterDetail()
        val chats = B3ChatRepository()
        val facade = buildFacade(character, chats, worldbook, resolver = B3Resolver(ProviderKind.ANTHROPIC, "claude-3-5-sonnet-20241022"), prefs = ChatGenPreferences(streamEnabled = false, maxContextTokens = 100, defaultMaxResponseTokens = 10))
        val session = facade.createBoundSession(character, worldbook.summary.id)
        val preview = (facade.previewPrompt(session.summary.id, "dragon") as DomainResult.Ok).value
        assertFalse(preview.systemMessages.any { it.content.contains("MARKER") }, "world info budget must use tokenizer token count")
        val itemized = preview.itemized!!
        assertEquals(TokenizerEngine().resolveFamily("claude-3-5-sonnet-20241022", ProviderKind.ANTHROPIC).displayName, itemized.tokenizerFamily)
        assertTrue(itemized.totalTokens > 0)
        assertTrue(itemized.items.isNotEmpty())
        assertTrue(itemized.categoryTotals.any { it.category.isNotBlank() })

        val seeded = chats.stored(session.summary.id)!!
        val messages = (0 until 12).map { index ->
            ChatMessage.of(
                MessageId("history-$index"), if (index % 2 == 0) "user" else "assistant", if (index % 2 == 0) "You" else "Ada", if (index % 2 == 0) null else character.summary.id,
                "This is history message number $index with plenty of words to consume budget", listOf("This is history message number $index with plenty of words to consume budget"),
                0, false, 1000L, RawJsonDocument.empty(),
            )
        }
        val seededSnapshot = ChatSessionSnapshot.of(seeded.summary.copy(messageCount = messages.size), messages, null, seeded.boundWorldbookIds, null, seeded.chatMetadata)
        assertTrue(chats.save(seededSnapshot, seeded.summary.revision) is DomainResult.Ok)
        val trimmed = (facade.previewPrompt(session.summary.id, "draft") as DomainResult.Ok).value
        val breakdown = trimmed.itemized!!
        assertTrue(breakdown.trimmedHistoryMessages > 0, "expected history trimming, got ${breakdown.trimmedHistoryMessages}")
        assertTrue(breakdown.items.any { it.category.contains("Chat History") })
        assertTrue(breakdown.remainingTokens >= 0 || breakdown.overflowTokens > 0)
        assertEquals(breakdown.totalTokens - breakdown.framingTokens, breakdown.items.sumOf { it.tokenCount })
    }

    @Test fun `timed effects persist across turns and roll back on swipe delete and regenerate`() = runBlocking {
        val worldbook = worldbookDetail(listOf(
            wiEntry("STICKY_LORE", key = listOf("ping"), comment = "sticky lore", sticky = 2, cooldown = 3),
        ))
        val character = characterDetail()
        val chats = B3ChatRepository()
        val facade = buildFacade(character, chats, worldbook)
        val session = facade.createBoundSession(character, worldbook.summary.id)

        awaitGeneration(facade) { facade.sendUserMessage(session.summary.id, "ping", "timed-1") }
        val afterFirst = chats.stored(session.summary.id)!!
        val timedJson = metadataKey(afterFirst, ChatMetadataKeys.WORLD_INFO_TIMED_STATE) as JsonObject
        val state = WorldInfoTimedState.fromJson(timedJson)
        assertTrue(state.stickyUntil.isNotEmpty())
        assertTrue(state.stickyRecords.isNotEmpty())

        val stickyPreview = (facade.previewPrompt(session.summary.id, "nothing") as DomainResult.Ok).value
        assertTrue(stickyPreview.systemMessages.any { it.content.contains("STICKY_LORE") }, "sticky effect must persist across turns")

        val assistant = afterFirst.messages.last()
        assertTrue(facade.swipeMessage(session.summary.id, assistant.id, 0) is DomainResult.Ok)
        val afterSwipe = chats.stored(session.summary.id)!!
        val swipeTimed = WorldInfoTimedState.fromJson(metadataKey(afterSwipe, ChatMetadataKeys.WORLD_INFO_TIMED_STATE) as JsonObject)
        assertTrue(swipeTimed.stickyUntil.isEmpty() && swipeTimed.stickyRecords.isEmpty(), "swipe must roll back effects created at current turn")

        val regenerate = chats.stored(session.summary.id)!!
        val assistantForRegen = regenerate.messages.last()
        val regenCompleted = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.regenerate(session.summary.id, assistantForRegen.id) is DomainResult.Ok)
        withTimeout(5000) { regenCompleted.await() }
        val afterRegen = chats.stored(session.summary.id)!!
        val regenState = WorldInfoTimedState.fromJson(metadataKey(afterRegen, ChatMetadataKeys.WORLD_INFO_TIMED_STATE) as JsonObject)
        assertTrue(regenState.stickyUntil.isNotEmpty())

        val assistantToDelete = afterRegen.messages.last()
        assertTrue(facade.deleteMessage(session.summary.id, assistantToDelete.id) is DomainResult.Ok)
        val afterDelete = chats.stored(session.summary.id)!!
        val deletedTimed = WorldInfoTimedState.fromJson(metadataKey(afterDelete, ChatMetadataKeys.WORLD_INFO_TIMED_STATE) as JsonObject)
        assertTrue(deletedTimed.stickyUntil.isEmpty() && deletedTimed.stickyRecords.isEmpty(), "deleting assistant must roll back its turn effects")
    }

    @Test fun `author note resolution prefers chat override over card depth prompt over global default`() = runBlocking {
        val cardDepth = buildJsonObject {
            put("prompt", JsonPrimitive("CARD_NOTE"))
            put("depth", JsonPrimitive(2))
            put("role", JsonPrimitive("system"))
        }
        val global = AuthorsNoteConfig("GLOBAL_NOTE", AuthorsNotePosition.IN_CHAT, 3, "system", 1, true)
        val withCard = characterDetail(description = "DESC", depthPrompt = cardDepth)
        val chats = B3ChatRepository()
        val facade = buildFacade(withCard, chats, globalAuthorsNote = global)
        val session = (facade.createSession(withCard.summary.id, "an") as DomainResult.Ok).value

        val cardPreview = (facade.previewPrompt(session.summary.id, "draft") as DomainResult.Ok).value
        val cardText = (cardPreview.systemMessages + cardPreview.conversationMessages).joinToString("\n") { it.content }
        assertTrue(cardText.contains("CARD_NOTE"), cardText)
        assertFalse(cardText.contains("GLOBAL_NOTE"), cardText)
        // depth 2 on [greeting, draft] puts the note before the greeting.
        val cardMessages = cardPreview.conversationMessages
        assertTrue(cardMessages.indexOfFirst { it.content.contains("CARD_NOTE") } < cardMessages.indexOfFirst { it.content.contains("Hello") })

        val effective = (facade.getEffectiveAuthorsNote(session.summary.id) as DomainResult.Ok).value
        assertEquals("CARD_NOTE", effective.prompt)
        assertEquals(2, effective.depth)

        val current = chats.stored(session.summary.id)!!
        val conflict = facade.updateAuthorsNote(session.summary.id, current.summary.revision - 1, AuthorsNoteConfig("CHAT_NOTE", AuthorsNotePosition.IN_CHAT, 0, "user", 1, true))
        assertTrue(conflict is DomainResult.Err && conflict.error is DomainError.Conflict)

        val updated = facade.updateAuthorsNote(session.summary.id, current.summary.revision, AuthorsNoteConfig("CHAT_NOTE", AuthorsNotePosition.IN_CHAT, 0, "user", 1, true))
        assertTrue(updated is DomainResult.Ok)
        val chatPreview = (facade.previewPrompt(session.summary.id, "draft") as DomainResult.Ok).value
        val chatText = (chatPreview.systemMessages + chatPreview.conversationMessages).joinToString("\n") { it.content }
        assertTrue(chatText.contains("CHAT_NOTE"), chatText)
        assertFalse(chatText.contains("CARD_NOTE"), chatText)
        val chatNote = chatPreview.conversationMessages.first { it.content.contains("CHAT_NOTE") }
        assertEquals("user", chatNote.role)
        assertEquals("CHAT_NOTE", chatPreview.conversationMessages.last().content)
        val stored = chats.stored(session.summary.id)!!
        assertEquals(JsonPrimitive("CHAT_NOTE"), metadataKey(stored, ChatMetadataKeys.AUTHORS_NOTE)!!.jsonObject["prompt"])

        val clearedRevision = stored.summary.revision
        assertTrue(facade.updateAuthorsNote(session.summary.id, clearedRevision, null) is DomainResult.Ok)
        val clearedEffective = (facade.getEffectiveAuthorsNote(session.summary.id) as DomainResult.Ok).value
        assertEquals("CARD_NOTE", clearedEffective.prompt)

        val plain = characterDetail(description = "DESC")
        val chats2 = B3ChatRepository()
        val facade2 = buildFacade(plain, chats2, globalAuthorsNote = global)
        val session2 = (facade2.createSession(plain.summary.id, "global") as DomainResult.Ok).value
        val globalPreview = (facade2.previewPrompt(session2.summary.id, "draft") as DomainResult.Ok).value
        assertTrue((globalPreview.systemMessages + globalPreview.conversationMessages).any { it.content.contains("GLOBAL_NOTE") })
        val globalEffective = (facade2.getEffectiveAuthorsNote(session2.summary.id) as DomainResult.Ok).value
        assertEquals("GLOBAL_NOTE", globalEffective.prompt)
    }

    @Test fun `author note interval zero disable and periodic frequency are enforced during prompt build`() = runBlocking {
        val cardDepth = buildJsonObject {
            put("prompt", JsonPrimitive("PERIODIC_NOTE"))
            put("depth", JsonPrimitive(0))
            put("role", JsonPrimitive("system"))
            put("interval", JsonPrimitive(2))
            put("enabled", JsonPrimitive(true))
        }
        val character = characterDetail(description = "DESC", depthPrompt = cardDepth)
        val chats = B3ChatRepository()
        val facade = buildFacade(character, chats)
        val session = (facade.createSession(character.summary.id, "interval") as DomainResult.Ok).value
        val base = chats.stored(session.summary.id)!!
        val oneUser = ChatMessage.of(MessageId("u1"), "user", "You", null, "hi", listOf("hi"), 0, false, 1000L, RawJsonDocument.empty())
        val saved1 = (chats.save(ChatSessionSnapshot.of(base.summary.copy(messageCount = base.messages.size + 1), base.messages + oneUser, null, base.boundWorldbookIds), base.summary.revision) as DomainResult.Ok).value
        val preview1 = (facade.previewPrompt(session.summary.id, "") as DomainResult.Ok).value
        assertFalse((preview1.systemMessages + preview1.conversationMessages).any { it.content.contains("PERIODIC_NOTE") })
        val assistant1 = ChatMessage.of(MessageId("a1"), "assistant", "Ada", character.summary.id, "ok", listOf("ok"), 0, false, 1000L, RawJsonDocument.empty())
        val user2 = ChatMessage.of(MessageId("u2"), "user", "You", null, "again", listOf("again"), 0, false, 1000L, RawJsonDocument.empty())
        val saved2 = (chats.save(ChatSessionSnapshot.of(saved1.summary.copy(messageCount = saved1.messages.size + 2), saved1.messages + assistant1 + user2, null, saved1.boundWorldbookIds), saved1.summary.revision) as DomainResult.Ok).value
        val preview2 = (facade.previewPrompt(session.summary.id, "") as DomainResult.Ok).value
        assertTrue((preview2.systemMessages + preview2.conversationMessages).any { it.content.contains("PERIODIC_NOTE") })
        val assertSaved2 = saved2
        val disabledConfig = AuthorsNoteConfig("PERIODIC_NOTE", AuthorsNotePosition.IN_CHAT, 0, "system", 2, false)
        assertTrue(facade.updateAuthorsNote(session.summary.id, assertSaved2.summary.revision, disabledConfig) is DomainResult.Ok)
        val preview3 = (facade.previewPrompt(session.summary.id, "") as DomainResult.Ok).value
        assertFalse((preview3.systemMessages + preview3.conversationMessages).any { it.content.contains("PERIODIC_NOTE") })
    }
}
