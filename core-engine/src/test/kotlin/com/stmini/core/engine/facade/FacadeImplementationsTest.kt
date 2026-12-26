package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import com.stmini.core.engine.memory.ChatMemoryHook
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

private class TestIds : IdGenerator {
    private val sequence = AtomicInteger()
    override fun nextId(prefix: String): String = "$prefix-${sequence.incrementAndGet()}"
    override fun nextToken(bytes: Int): String = "token"
}

private object TestClock : Clock { override fun nowEpochMs(): Long = 1000L }

private class RecordingTransactionRunner : AssetTransactionRunner {
    var count = 0
    var fail = false
    var rollback: (() -> Unit)? = null
    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T> {
        count++
        val result = block()
        return if (fail) {
            rollback?.invoke()
            DomainResult.Err(DomainError.IntegrityFailed("test_rollback", "forced rollback"))
        } else result
    }
}

private class TestSettings : SettingsRepository {
    private val _settings = MutableStateFlow(SettingsSnapshot(0, RawJsonDocument.empty()))
    private val _worldbooks = MutableStateFlow(ActiveWorldbookState.of(revision = 0))
    private val _preset = MutableStateFlow<PresetId?>(null)
    var removedCharacters = 0
    var removedWorldbooks = 0
    override val settings: StateFlow<SettingsSnapshot> = _settings.asStateFlow()
    override val activeWorldbookState: StateFlow<ActiveWorldbookState> = _worldbooks.asStateFlow()
    override val activePresetId: StateFlow<PresetId?> = _preset.asStateFlow()
    fun configureActivePreset(id: PresetId?) { _preset.value = id }
    override suspend fun patchSettings(patch: FieldPatch) = DomainResult.Ok(_settings.value)
    override suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long) = DomainResult.Ok(_worldbooks.value)
    override suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long) = DomainResult.Ok(_worldbooks.value)
    override suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long) = DomainResult.Ok(_worldbooks.value)
    override suspend fun removeWorldbookReferences(id: WorldbookId): DomainResult<ActiveWorldbookState> { removedWorldbooks++; return DomainResult.Ok(_worldbooks.value) }
    override suspend fun removeCharacterReferences(id: CharacterId): DomainResult<Unit> { removedCharacters++; return DomainResult.Ok(Unit) }
    override suspend fun setActivePreset(id: PresetId?) = DomainResult.Ok(Unit)
}

private class TestCharacterRepository(private var detail: CharacterDetail) : CharacterRepository {
    var deleted = false
    private val _characters = MutableStateFlow(listOf(detail.summary))
    override val characters: StateFlow<List<CharacterSummary>> = _characters.asStateFlow()
    override fun observe(id: CharacterId): Flow<CharacterDetail?> = flowOf(if (id == detail.summary.id) detail else null)
    override suspend fun listPage(page: PageRequest, query: String?) = DomainResult.Ok(PageResult.of(listOf(detail.summary), null, 1))
    override suspend fun get(id: CharacterId): DomainResult<CharacterDetail> = if (id == detail.summary.id) DomainResult.Ok(detail) else DomainResult.Err(DomainError.NotFound("character", id.value, "missing"))
    override suspend fun create(name: String, initialFields: Map<String, JsonElement>) = DomainResult.Ok(detail)
    override suspend fun importBytes(bytes: ByteArray, fileName: String) = DomainResult.Ok(CardImportResult.of(detail))
    override suspend fun importBytes(source: ByteSource, fileName: String) = DomainResult.Ok(CardImportResult.of(detail))
    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat) = DomainResult.Ok(ByteArray(0))
    override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat, sink: ByteSink) = DomainResult.Ok(Unit)
    override suspend fun patch(id: CharacterId, patch: FieldPatch) = DomainResult.Ok(detail)
    override suspend fun delete(id: CharacterId): DomainResult<Unit> { deleted = true; return DomainResult.Ok(Unit) }
}

private class TestWorldbookRepository(private val detail: WorldbookDetail? = null) : WorldbookRepository {
    var deleted = false
    private val _worldbooks = MutableStateFlow<List<WorldbookSummary>>(detail?.let { listOf(it.summary) }.orEmpty())
    override val worldbooks: StateFlow<List<WorldbookSummary>> = _worldbooks.asStateFlow()
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(_worldbooks.value, null, _worldbooks.value.size))
    override suspend fun get(id: WorldbookId) = detail?.takeIf { it.summary.id == id }?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun importJson(rawJson: String, nameHint: String?) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun exportJson(id: WorldbookId) = DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
    override suspend fun patch(id: WorldbookId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
    override suspend fun delete(id: WorldbookId): DomainResult<Unit> { deleted = true; return DomainResult.Ok(Unit) }
}

private class TestChatRepository : ChatRepository {
    private val records = linkedMapOf<ChatId, ChatSessionSnapshot>()
    private val _sessions = MutableStateFlow<List<ChatSessionSummary>>(emptyList())
    override val sessions: StateFlow<List<ChatSessionSummary>> = _sessions.asStateFlow()
    override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) = DomainResult.Ok(PageResult.of(records.values.map { it.summary }, null, records.size))
    override suspend fun get(id: ChatId) = records[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("chat", id.value, "missing"))
    var failNextSave = false
    var throwOnNextSave: Throwable? = null
    var saveEntered: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var blockNextSave: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
        saveEntered?.let { entered ->
            saveEntered = null
            entered.complete(Unit)
        }
        blockNextSave?.let { gate ->
            blockNextSave = null
            gate.await()
        }
        throwOnNextSave?.let { failure ->
            throwOnNextSave = null
            throw failure
        }
        if (failNextSave) {
            failNextSave = false
            return DomainResult.Err(DomainError.IntegrityFailed("save_failed", "forced save failure"))
        }
        val old = records[snapshot.summary.id]
        if (old == null && expectedRevision != null) return DomainResult.Err(DomainError.NotFound("chat", snapshot.summary.id.value, "missing"))
        if (old != null && (expectedRevision == null || expectedRevision != old.summary.revision)) return DomainResult.Err(DomainError.Conflict.of("chat", snapshot.summary.id.value, setOf("revision"), "conflict"))
        val revision = old?.summary?.revision?.plus(1) ?: 0
        val normalized = ChatSessionSnapshot.of(snapshot.summary.copy(messageCount = snapshot.messages.size, revision = revision), snapshot.messages, snapshot.activePersonaId, snapshot.boundWorldbookIds, snapshot.integritySlug, snapshot.chatMetadata)
        records[normalized.summary.id] = normalized
        _sessions.value = records.values.map { it.summary }
        return DomainResult.Ok(normalized)
    }
    override suspend fun delete(id: ChatId): DomainResult<Unit> { records.remove(id); _sessions.value = records.values.map { it.summary }; return DomainResult.Ok(Unit) }
}

private class TestGroupRepository(private val detail: GroupDetail? = null) : GroupRepository {
    private val _groups = MutableStateFlow<List<GroupSummary>>(detail?.let { listOf(it.summary) }.orEmpty())
    override val groups: StateFlow<List<GroupSummary>> = _groups.asStateFlow()
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(_groups.value, null, _groups.value.size))
    override suspend fun get(id: GroupId) = detail?.takeIf { it.summary.id == id }?.let { DomainResult.Ok(it) }
        ?: DomainResult.Err(DomainError.NotFound("group", id.value, "missing"))
    override suspend fun create(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun patch(id: GroupId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("group", id.value, "missing"))
    override suspend fun setMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId>) = DomainResult.Err(DomainError.NotFound("group", id.value, "missing"))
    override suspend fun delete(id: GroupId) = DomainResult.Ok(Unit)
}

private class TestResolver(private val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, private val model: String = "model") : ModelConfigResolver {
    val provider = ProviderId("provider")
    val pool = PoolEntryId("pool")
    override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
        GenerationPlan.of(
            PlanStatus.READY,
            listOf(ResolvedExecutionTarget.of(pool, provider, kind, "https://example.com", if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null, model, emptyMap(), emptySet(), SecretMaterial.of("must-not-leak"), SamplingConfig.of())),
            AiRoutingConfig(),
        ),
    )
}

private class TestLlmClient(private val blockUntilCancelled: Boolean = false) : LlmClient {
    private val count = AtomicInteger()
    @Volatile var lastRequest: LlmRequest? = null
    override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> { lastRequest = request; return if (blockUntilCancelled) kotlinx.coroutines.flow.flow {
        emit(LlmStreamEvent.TextDelta("partial"))
        awaitCancellation()
    } else flowOf(
        LlmStreamEvent.TextDelta("answer-${count.incrementAndGet()}"),
        LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "model", "stop", null),
    ) }
    override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
}

private class TestAiRepository : AiConfigRepository {
    override val providers = MutableStateFlow<List<AiProviderConfig>>(emptyList())
    override val poolEntries = MutableStateFlow<List<AiPoolEntry>>(emptyList())
    override val routingConfig = MutableStateFlow(AiRoutingConfig())
    override suspend fun getProvider(id: ProviderId) = DomainResult.Err(DomainError.NotFound("provider", id.value, "missing"))
    override suspend fun saveProvider(config: AiProviderConfig, secretUpdate: SecretUpdate) = DomainResult.Ok(config)
    override suspend fun deleteProvider(id: ProviderId, forceDetach: Boolean) = DomainResult.Ok(Unit)
    override suspend fun savePoolEntry(entry: AiPoolEntry, overrideSecretUpdate: SecretUpdate) = DomainResult.Ok(entry)
    override suspend fun deletePoolEntry(id: PoolEntryId) = DomainResult.Ok(Unit)
    override suspend fun updateRoutingConfig(config: AiRoutingConfig) = DomainResult.Ok(config)
}

private class TestLogs : RequestLogRepository {
    override val recentLogs = MutableStateFlow<List<RedactedRequestLog>>(emptyList())
    override suspend fun append(log: RedactedRequestLog) = Unit
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<RedactedRequestLog>(), null, 0))
    override suspend fun clear() = DomainResult.Ok(Unit)
}

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

class FacadeImplementationsTest {
    private fun character(): CharacterDetail {
        val id = CharacterId("character-1")
        val summary = CharacterSummary.of(id, "Ada", "creator", emptyList(), CardContainerFormat.JSON, CardSpecVersion.V3, true, false, 0, 0)
        return CharacterDetail.of(summary, "{{char}} knows magic", "curious", "scenario", "Hello", emptyList(), "", "", "", null, RawJsonDocument.fromJsonString("{\"spec\":\"chara_card_v3\",\"data\":{\"name\":\"Ada\",\"description\":\"{{char}} knows magic\",\"first_mes\":\"Hello\"}}"))
    }

    private fun historyPreset(squashSystemMessages: Boolean): PresetDetail {
        val id = PresetId("preset-${if (squashSystemMessages) "squash" else "keep"}")
        val summary = PresetSummary(id, "History preset", PresetKind.OPENAI, true, 0, 0)
        val raw = """{"prompts":[{"identifier":"chatHistory","name":"Chat History","role":"system","content":"","marker":true,"system_prompt":true}],"prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory","enabled":true}]}],"squash_system_messages":$squashSystemMessages}"""
        return PresetDetail(summary, RawJsonDocument.fromJsonString(raw))
    }

    @Test
    fun `active OpenAI preset controls adjacent unnamed system message squashing`() = runBlocking {
        for (squash in listOf(true, false)) {
            val character = character()
            val chats = TestChatRepository()
            val preset = historyPreset(squash)
            val settings = TestSettings().also { it.configureActivePreset(preset.summary.id) }
            val client = TestLlmClient()
            val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(preset), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, settings, TestResolver(), client, TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
            val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
            val first = ChatMessage.of(MessageId("system-first-$squash"), "system", "", null, "First private instruction", listOf("First private instruction"), 0, true, TestClock.nowEpochMs(), RawJsonDocument.empty())
            val second = ChatMessage.of(MessageId("system-second-$squash"), "system", "", null, "Second private instruction", listOf("Second private instruction"), 0, true, TestClock.nowEpochMs(), RawJsonDocument.empty())
            assertTrue(chats.save(ChatSessionSnapshot.of(session.summary, listOf(first, second), null, emptyList()), session.summary.revision) is DomainResult.Ok)
            val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
            assertTrue(facade.sendUserMessage(session.summary.id, "Question", "squash-$squash") is DomainResult.Ok)
            withTimeout(5000) { completed.await() }
            val systemMessages = client.lastRequest!!.messages.filter { it.role == "system" }
            if (squash) {
                assertEquals(1, systemMessages.size)
                assertEquals("First private instruction\nSecond private instruction", systemMessages.single().content)
            } else {
                assertEquals(2, systemMessages.size)
                assertEquals(listOf("First private instruction", "Second private instruction"), systemMessages.map { it.content })
            }
        }
    }

    @Test
    fun `cancelled send during snapshot save releases generation reservation`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        chats.saveEntered = entered
        chats.blockNextSave = kotlinx.coroutines.CompletableDeferred()
        val cancelled = async { facade.sendUserMessage(session.summary.id, "cancelled", "cancelled-save") }
        withTimeout(5000) { entered.await() }
        cancelled.cancelAndJoin()
        val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        val recovered = facade.sendUserMessage(session.summary.id, "recovered", "recovered-save")
        assertTrue(recovered is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
    }

    @Test
    fun `snapshot save exception during regenerate releases generation reservation`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val firstCompleted = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.sendUserMessage(session.summary.id, "first", "first-save") is DomainResult.Ok)
        withTimeout(5000) { firstCompleted.await() }
        val assistant = (chats.get(session.summary.id) as DomainResult.Ok).value.messages.last { it.role == "assistant" }
        chats.throwOnNextSave = IllegalStateException("forced snapshot exception")
        var threw = false
        try {
            facade.regenerate(session.summary.id, assistant.id)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        val secondCompleted = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.regenerate(session.summary.id, assistant.id) is DomainResult.Ok)
        withTimeout(5000) { secondCompleted.await() }
    }

    @Test
    fun `character deletion is transactional and references are cleaned`() = runBlocking {
        val settings = TestSettings()
        val runner = RecordingTransactionRunner()
        val repository = TestCharacterRepository(character())
        val result = CharacterFacadeImpl(repository, settings, runner).deleteCharacter(CharacterId("character-1"))
        assertInstanceOf(DomainResult.Ok::class.java, result)
        assertEquals(1, runner.count)
        assertEquals(1, settings.removedCharacters)
        runner.fail = true
        val failedRepository = TestCharacterRepository(character())
        runner.rollback = { failedRepository.deleted = false }
        val failed = CharacterFacadeImpl(failedRepository, settings, runner).deleteCharacter(CharacterId("character-1"))
        assertTrue(failed is DomainResult.Err)
        assertFalse(failedRepository.deleted)
    }

    @Test
    fun `resource deletion uses one transaction for asset and references`() = runBlocking {
        val settings = TestSettings()
        val runner = RecordingTransactionRunner()
        val worldbooks = TestWorldbookRepository()
        val facade = ResourceFacadeImpl(worldbooks, TestPresetRepository(), TestRegexRepository(), TestQuickReplyRepository(), TestPersonaRepository(), settings, runner)
        val result = facade.deleteWorldbook(WorldbookId("book-1"))
        assertTrue(result is DomainResult.Ok)
        assertEquals(1, runner.count)
        assertEquals(1, settings.removedWorldbooks)
        runner.fail = true
        val failedWorldbooks = TestWorldbookRepository()
        runner.rollback = { failedWorldbooks.deleted = false }
        val failedFacade = ResourceFacadeImpl(failedWorldbooks, TestPresetRepository(), TestRegexRepository(), TestQuickReplyRepository(), TestPersonaRepository(), settings, runner)
        assertTrue(failedFacade.deleteWorldbook(WorldbookId("book-1")) is DomainResult.Err)
        assertFalse(failedWorldbooks.deleted)
    }

    @Test
    fun `ai plan summary contains no secret or resolved plan`() = runBlocking {
        val facade = AiGatewayFacadeImpl(TestAiRepository(), TestLogs(), TestResolver(), TestLlmClient())
        val result = facade.resolvePlanSummary(PlanResolveRequest()) as DomainResult.Ok
        assertEquals(PlanStatus.READY, result.value.status)
        assertFalse(result.value.toString().contains("must-not-leak"))
        assertFalse(result.value.toString().contains("ResolvedExecutionTarget"))
    }

    @Test
    fun `chat creates greeting previews and persists completed stream idempotently`() = runBlocking {
        val character = character()
        val characterRepository = TestCharacterRepository(character)
        val chatRepository = TestChatRepository()
        val facade = ChatFacadeImpl(characterRepository, TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chatRepository, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        assertEquals("Hello", session.messages.single().text)
        val preview = facade.previewPrompt(session.summary.id, "hi") as DomainResult.Ok
        assertTrue(preview.value.conversationMessages.any { it.content.contains("hi") })
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        yield()
        val sent = facade.sendUserMessage(session.summary.id, "hi", "client-1") as DomainResult.Ok
        assertEquals(sent.value, (facade.sendUserMessage(session.summary.id, "hi", "client-1") as DomainResult.Ok).value)
        withTimeout(5000) { completed.await() }
        val stored = (chatRepository.get(session.summary.id) as DomainResult.Ok).value
        assertEquals(3, stored.messages.size)
        val assistant = stored.messages.last()
        assertTrue(facade.swipeMessage(session.summary.id, assistant.id, 0) is DomainResult.Ok)
        val editRevision = (chatRepository.get(session.summary.id) as DomainResult.Ok).value.summary.revision
        assertTrue(facade.editMessage(session.summary.id, sent.value, editRevision, "edited") is DomainResult.Ok)
        assertTrue(facade.editMessage(session.summary.id, sent.value, editRevision, "stale") is DomainResult.Err)
        val regenerated = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        yield()
        assertTrue(facade.regenerate(session.summary.id, assistant.id) is DomainResult.Ok)
        withTimeout(5000) { regenerated.await() }
        val regeneratedSnapshot = (chatRepository.get(session.summary.id) as DomainResult.Ok).value
        val regeneratedAssistant = regeneratedSnapshot.messages.last()
        assertTrue(facade.deleteMessage(session.summary.id, regeneratedAssistant.id) is DomainResult.Ok)
        val fork = facade.forkBranch(session.summary.id, sent.value, "branch")
        assertTrue(fork is DomainResult.Ok)
    }

    @Test
    fun `memory recall is injected and post-turn hook failure does not break completion`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        var recalled = false
        var distilled = false
        val hook = object : ChatMemoryHook {
            override suspend fun recallContext(chatId: ChatId, characterId: CharacterId?, query: String): DomainResult<String> {
                recalled = true
                return DomainResult.Ok("Remember that the user likes tea")
            }
            override suspend fun onTurnCompleted(chatId: ChatId, characterId: CharacterId?, snapshot: ChatSessionSnapshot): DomainResult<Unit> {
                distilled = true
                error("simulated distillation failure")
            }
        }
        val llm = TestLlmClient()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), llm, TestClock, TestIds(), CoroutineScope(Dispatchers.Default), memoryHook = hook)
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        yield()
        assertTrue(facade.sendUserMessage(session.summary.id, "What do I like?", "memory-recall") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        assertTrue(recalled)
        assertTrue(distilled)
        assertTrue(llm.lastRequest!!.messages.any { it.content.contains("Remember that the user likes tea") })
        assertTrue(facade.streamState.value is GenerationStreamState.Completed)
    }

    @Test
    fun `suspended post-turn memory hook does not hold the chat mutex`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        val hookStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseHook = kotlinx.coroutines.CompletableDeferred<Unit>()
        val hook = object : ChatMemoryHook {
            override suspend fun recallContext(chatId: ChatId, characterId: CharacterId?, query: String) = DomainResult.Ok("")
            override suspend fun onTurnCompleted(chatId: ChatId, characterId: CharacterId?, snapshot: ChatSessionSnapshot): DomainResult<Unit> {
                hookStarted.complete(Unit)
                releaseHook.await()
                return DomainResult.Ok(Unit)
            }
        }
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default), memoryHook = hook)
        try {
            val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
            assertTrue(facade.sendUserMessage(session.summary.id, "Hello", "memory-lock") is DomainResult.Ok)
            hookStarted.await()
            val stored = (chats.get(session.summary.id) as DomainResult.Ok).value
            val assistant = stored.messages.last()
            val edit = withTimeout(1_000) { facade.editMessage(session.summary.id, assistant.id, stored.summary.revision, "edited while memory waits") }
            assertTrue(edit is DomainResult.Ok)
        } finally {
            releaseHook.complete(Unit)
        }
    }

    @Test
    fun `post-turn DomainResult Err still emits completed and preserves assistant reply`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        val hook = object : ChatMemoryHook {
            override suspend fun recallContext(chatId: ChatId, characterId: CharacterId?, query: String): DomainResult<String> = DomainResult.Ok("")
            override suspend fun onTurnCompleted(chatId: ChatId, characterId: CharacterId?, snapshot: ChatSessionSnapshot): DomainResult<Unit> =
                DomainResult.Err(DomainError.IntegrityFailed("distillation_failed", "simulated distillation failure"))
        }
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default), memoryHook = hook)
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        yield()
        assertTrue(facade.sendUserMessage(session.summary.id, "Hello", "memory-err") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        val stored = (chats.get(session.summary.id) as DomainResult.Ok).value
        assertEquals("answer-1", stored.messages.last().text)
        assertTrue(stored.messages.last().role == "assistant")
        assertTrue(facade.streamState.value is GenerationStreamState.Completed)
    }

    @Test
    fun `memory recall exceptions leave normal generation uninterrupted`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        val hook = object : ChatMemoryHook {
            override suspend fun recallContext(chatId: ChatId, characterId: CharacterId?, query: String): DomainResult<String> = error("recall unavailable")
            override suspend fun onTurnCompleted(chatId: ChatId, characterId: CharacterId?, snapshot: ChatSessionSnapshot) = DomainResult.Ok(Unit)
        }
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default), memoryHook = hook)
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        yield()
        assertTrue(facade.sendUserMessage(session.summary.id, "Hello", "memory-failure") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        assertTrue(facade.streamState.value is GenerationStreamState.Completed)
    }

    @Test
    fun `group session selects a member for a group turn`() = runBlocking {
        val character = character()
        val summary = GroupSummary.of(GroupId("group-1"), "Group", listOf(character.summary.id), GroupActivationStrategy.LIST, 0, 0)
        val group = GroupDetail.of(summary, emptySet(), false, RawJsonDocument.empty())
        val chatRepository = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(group), chatRepository, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createGroupSession(group.summary.id) as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        yield()
        assertTrue(facade.triggerGroupTurn(session.summary.id, character.summary.id) is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        val stored = (chatRepository.get(session.summary.id) as DomainResult.Ok).value
        assertEquals(character.summary.id, stored.messages.last().speakerCharacterId)
    }
    @Test
    fun `concurrent user send and group turn reserve exactly one generation`() = runBlocking {
        val character = character()
        val group = GroupDetail.of(GroupSummary.of(GroupId("group-race"), "Group", listOf(character.summary.id), GroupActivationStrategy.LIST, 0, 0), emptySet(), false, RawJsonDocument.empty())
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(group), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createGroupSession(group.summary.id) as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        val sent = async { facade.sendUserMessage(session.summary.id, "hello", "race-send") }
        val groupTurn = async { facade.triggerGroupTurn(session.summary.id, character.summary.id) }
        val outcomes = listOf(sent.await(), groupTurn.await())
        assertEquals(1, outcomes.count { it is DomainResult.Ok })
        withTimeout(5000) { completed.await() }
        val stored = (chats.get(session.summary.id) as DomainResult.Ok).value
        assertTrue(stored.messages.count { it.role == "user" } in 0..1)
        assertEquals(1, stored.messages.count { it.role == "assistant" })
    }

    @Test
    fun `background completion persists without replacing the opened session`() = runBlocking {
        val character = character()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val streaming = kotlinx.coroutines.CompletableDeferred<Unit>()
        val client = object : LlmClient {
            override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = kotlinx.coroutines.flow.flow {
                streaming.complete(Unit)
                gate.await()
                emit(LlmStreamEvent.TextDelta("background reply"))
                emit(LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "model", "stop", null))
            }
            override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
            override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
        }
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), client, TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val first = (facade.createSession(character.summary.id, "A") as DomainResult.Ok).value
        val second = (facade.createSession(character.summary.id, "B") as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        facade.sendUserMessage(first.summary.id, "question", "background")
        withTimeout(5000) { streaming.await() }
        facade.openSession(second.summary.id)
        gate.complete(Unit)
        withTimeout(5000) { completed.await() }
        assertEquals(second.summary.id, facade.activeSession.value?.summary?.id)
        val stored = (chats.get(first.summary.id) as DomainResult.Ok).value
        assertEquals("background reply", stored.messages.last().text)
    }

    @Test
    fun `provider request conversion is applied on the generation path`() = runBlocking {
        for (kind in listOf(ProviderKind.ANTHROPIC, ProviderKind.GEMINI)) {
            val character = character()
            val client = TestLlmClient()
            val chats = TestChatRepository()
            val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(kind, "gemini-2.0-flash"), client, TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
            val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
            val systemOne = ChatMessage.of(MessageId("system-one-$kind"), "system", "", null, "First private instruction", listOf("First private instruction"), 0, true, TestClock.nowEpochMs(), RawJsonDocument.empty())
            val userTurn = ChatMessage.of(MessageId("user-turn-$kind"), "user", "You", null, "Question", listOf("Question"), 0, false, TestClock.nowEpochMs(), RawJsonDocument.empty())
            val systemTwo = ChatMessage.of(MessageId("system-two-$kind"), "system", "", null, "Second private instruction", listOf("Second private instruction"), 0, true, TestClock.nowEpochMs(), RawJsonDocument.empty())
            val seeded = ChatSessionSnapshot.of(session.summary, listOf(systemOne, userTurn, systemTwo), session.activePersonaId, session.boundWorldbookIds, session.integritySlug, session.chatMetadata)
            assertTrue(chats.save(seeded, session.summary.revision) is DomainResult.Ok)
            val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
            yield()
            facade.sendUserMessage(session.summary.id, "provider path", "provider-$kind")
            withTimeout(5000) { completed.await() }
            val request = client.lastRequest!!
            val systemText = request.messages.filter { it.role == "system" }.joinToString("\n") { it.content }
            assertTrue(systemText.contains("First private instruction"), "$kind lost first system message")
            assertTrue(systemText.contains("Second private instruction"), "$kind lost mid-prompt system message")
            assertTrue(request.messages.count { it.role == "system" } >= 2, "$kind lost ordered system messages")
        }
    }

    @Test
    fun `world info draft is newest for scan depth`() = runBlocking {
        val base = character()
        val card = CharacterDetail.of(base.summary, base.description, base.personality, base.scenario, base.firstMessage, base.alternateGreetings, base.systemPrompt, base.postHistoryInstructions, base.creatorNotes, base.linkedWorldbookName,
            RawJsonDocument.fromJsonString("""{"entries":{"draft-only":{"key":["luminous-phrase"],"content":"Draft World Info Activated","scan_depth":2}}}"""))
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(card), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(card.summary.id) as DomainResult.Ok).value
        val old = listOf("one", "two", "three", "four").mapIndexed { index, text ->
            ChatMessage.of(MessageId("old-$index"), if (index % 2 == 0) "user" else "assistant", "", null, text, listOf(text), 0, false, TestClock.nowEpochMs(), RawJsonDocument.empty())
        }
        assertTrue(chats.save(ChatSessionSnapshot.of(session.summary, old, null, emptyList()), session.summary.revision) is DomainResult.Ok)
        val preview = (facade.previewPrompt(session.summary.id, "luminous-phrase") as DomainResult.Ok).value
        assertTrue(preview.systemMessages.any { it.content.contains("Draft World Info Activated") })
    }

    @Test
    fun `reasoning regex transforms persisted assistant reasoning`() = runBlocking {
        val character = character()
        val script = RegexScriptDetail(RegexScriptSummary(RegexScriptId("reasoning-script"), "Mask thought", false, 0, 0), RawJsonDocument.fromJsonString("""{"regex":[{"findRegex":"secret","replaceString":"masked","placement":[6]}]}"""))
        val regex = TestRegexRepository(script)
        val client = object : LlmClient {
            override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flowOf(LlmStreamEvent.TextDelta("<think>secret reasoning</think>visible"), LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "model", "stop", null))
            override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
            override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
        }
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), regex, TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), client, TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val completed = async { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        facade.sendUserMessage(session.summary.id, "question", "reasoning-test")
        withTimeout(5000) { completed.await() }
        val assistant = (chats.get(session.summary.id) as DomainResult.Ok).value.messages.last()
        assertEquals("masked reasoning", assistant.extra.root.jsonObject["reasoning"]?.jsonPrimitive?.content)
    }

    @Test
    fun `forced group speaker must be enabled member`() = runBlocking {
        val character = character()
        val member = character.summary.id
        val nonMember = CharacterId("stranger")
        val group = GroupDetail.of(GroupSummary.of(GroupId("validated-group"), "Group", listOf(member), GroupActivationStrategy.LIST, 0, 0), setOf(CharacterId("disabled")), false, RawJsonDocument.empty())
        val chats = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(group), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createGroupSession(group.summary.id) as DomainResult.Ok).value
        val nonMemberResult = facade.triggerGroupTurn(session.summary.id, nonMember)
        assertTrue(nonMemberResult is DomainResult.Err && nonMemberResult.error is DomainError.Validation && nonMemberResult.error.code == "invalid_group_speaker")
        val disabledGroup = GroupDetail.of(group.summary, setOf(member), false, RawJsonDocument.empty())
        val disabledFacade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(disabledGroup), chats, TestSettings(), TestResolver(), TestLlmClient(), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val disabledResult = disabledFacade.triggerGroupTurn(session.summary.id, member)
        assertTrue(disabledResult is DomainResult.Ok)
    }

    @Test
    fun `completion save failure emits failed lifecycle and retains no assistant response`() = runBlocking {
        val character = character()
        val chats = TestChatRepository()
        val streaming = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val client = object : LlmClient {
            override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = kotlinx.coroutines.flow.flow {
                streaming.complete(Unit)
                gate.await()
                emit(LlmStreamEvent.TextDelta("answer"))
                emit(LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "model", "stop", null))
            }
            override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
            override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
        }
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), client, TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val failedEvent = async { facade.events.first { it is ChatUiEvent.GenerationFailed } }
        facade.sendUserMessage(session.summary.id, "question", "save-failure")
        withTimeout(5000) { streaming.await() }
        chats.failNextSave = true
        gate.complete(Unit)
        withTimeout(5000) { failedEvent.await() }
        assertTrue(facade.streamState.value is GenerationStreamState.Failed)
        assertEquals(1, (chats.get(session.summary.id) as DomainResult.Ok).value.messages.count { it.role == "assistant" })
        assertEquals("question", (chats.get(session.summary.id) as DomainResult.Ok).value.messages.last().text)
    }

    @Test
    fun `cancel generation immediately publishes cancelled lifecycle`() = runBlocking {
        val character = character()
        val chatRepository = TestChatRepository()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chatRepository, TestSettings(), TestResolver(), TestLlmClient(true), TestClock, TestIds(), CoroutineScope(Dispatchers.Default))
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val started = kotlinx.coroutines.CompletableDeferred<ChatUiEvent.GenerationStarted>()
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        val completedCount = AtomicInteger()
        val collector = launch {
            facade.events.collect { event ->
                if (event is ChatUiEvent.GenerationStarted) started.complete(event)
                if (event is ChatUiEvent.GenerationCompleted) completedCount.incrementAndGet()
                if (event is ChatUiEvent.GenerationCancelled) cancelled.complete(Unit)
            }
        }
        yield()
        facade.sendUserMessage(session.summary.id, "cancel", "cancel-1")
        val startedEvent = withTimeout(5000) { started.await() }
        assertTrue(facade.cancelGeneration(session.summary.id) is DomainResult.Ok)
        withTimeout(5000) { cancelled.await() }
        collector.cancelAndJoin()
        val state = facade.streamState.value
        assertTrue(state is GenerationStreamState.Cancelled)
        assertEquals(startedEvent.requestId, (state as GenerationStreamState.Cancelled).requestId)
        assertEquals(0, completedCount.get())
        val stored = (chatRepository.get(session.summary.id) as DomainResult.Ok).value
        assertEquals(1, stored.messages.count { it.role.equals("assistant", true) })
    }
}

private class TestPresetRepository(private val detail: PresetDetail? = null) : PresetRepository {
    override val presets = MutableStateFlow<List<PresetSummary>>(detail?.let { listOf(it.summary) }.orEmpty())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(presets.value, null, presets.value.size))
    override suspend fun get(id: PresetId) = detail?.takeIf { it.summary.id == id }?.let { DomainResult.Ok(it) }
        ?: DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
    override suspend fun create(name: String, kind: PresetKind) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun importJson(rawJson: String, kind: PresetKind) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun exportJson(id: PresetId) = DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
    override suspend fun patch(id: PresetId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
    override suspend fun delete(id: PresetId) = DomainResult.Ok(Unit)
}
private class TestRegexRepository(private val detail: RegexScriptDetail? = null) : RegexRepository {
    override val globalScripts = MutableStateFlow<List<RegexScriptSummary>>(detail?.let { listOf(it.summary) }.orEmpty())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(globalScripts.value, null, globalScripts.value.size))
    override suspend fun get(id: RegexScriptId) = detail?.takeIf { it.summary.id == id }?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("regex", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun patch(id: RegexScriptId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("regex", id.value, "missing"))
    override suspend fun delete(id: RegexScriptId) = DomainResult.Ok(Unit)
}
private class TestQuickReplyRepository : QuickReplyRepository {
    override val sets = MutableStateFlow<List<QuickReplySetSummary>>(emptyList())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<QuickReplySetSummary>(), null, 0))
    override suspend fun get(id: QuickReplySetId) = DomainResult.Err(DomainError.NotFound("quick", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun importJson(rawJson: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun exportJson(id: QuickReplySetId) = DomainResult.Err(DomainError.NotFound("quick", id.value, "missing"))
    override suspend fun patch(id: QuickReplySetId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("quick", id.value, "missing"))
    override suspend fun delete(id: QuickReplySetId) = DomainResult.Ok(Unit)
}
private class TestPersonaRepository : PersonaRepository {
    override val personas = MutableStateFlow<List<PersonaSummary>>(emptyList())
    override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<PersonaSummary>(), null, 0))
    override suspend fun get(id: PersonaId) = DomainResult.Err(DomainError.NotFound("persona", id.value, "missing"))
    override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
    override suspend fun patch(id: PersonaId, patch: FieldPatch) = DomainResult.Err(DomainError.NotFound("persona", id.value, "missing"))
    override suspend fun delete(id: PersonaId) = DomainResult.Ok(Unit)
}

private class TestMediaAttachmentStore : MediaAttachmentStore {
    val values = linkedMapOf<String, ByteArray>()
    var gets = 0
    override suspend fun put(attachmentId: String, bytes: ByteArray): DomainResult<Unit> { values[attachmentId] = bytes.copyOf(); return DomainResult.Ok(Unit) }
    override suspend fun get(attachmentId: String): DomainResult<ByteArray?> { gets++; return DomainResult.Ok(values[attachmentId]?.copyOf()) }
    override suspend fun delete(attachmentId: String): DomainResult<Unit> { values.remove(attachmentId); return DomainResult.Ok(Unit) }
}

class ChatAttachmentE2ETest {
    private fun makeCharacter(): CharacterDetail {
        val id = CharacterId("attachment-character")
        val summary = CharacterSummary.of(id, "Ada", "creator", emptyList(), CardContainerFormat.JSON, CardSpecVersion.V3, true, false, 0, 0)
        return CharacterDetail.of(summary, "", "", "", "", emptyList(), "", "", "", null, RawJsonDocument.empty())
    }

    @Test fun `attachments persist references survive reopen regenerate and branch-safe cleanup`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val store = TestMediaAttachmentStore()
        val character = makeCharacter()
        val facade = ChatFacadeImpl(TestCharacterRepository(character), TestWorldbookRepository(), TestPresetRepository(), TestRegexRepository(), TestPersonaRepository(), TestGroupRepository(), chats, TestSettings(), TestResolver(), llm, TestClock, TestIds(), CoroutineScope(Dispatchers.Default), mediaAttachmentStore = store)
        val session = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val pending = listOf(
            PendingUserAttachment.of(AttachmentKind.DOCUMENT_TEXT, "text/plain", "notes.txt", extractedText = "private extracted text"),
            PendingUserAttachment.of(AttachmentKind.IMAGE, "image/jpeg", "image.jpg", byteArrayOf(4, 5), width = 10, height = 20),
            PendingUserAttachment.of(AttachmentKind.PDF, "application/pdf", "doc.pdf", byteArrayOf(37, 80, 68, 70, 45, 1)),
        )
        val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        val sent = facade.sendUserMessage(session.summary.id, "Question", "attach-e2e", pending) as DomainResult.Ok
        withTimeout(5000) { completed.await() }
        val message = (chats.get(session.summary.id) as DomainResult.Ok).value.messages.first { it.id == sent.value }
        assertTrue(message.text.contains("[Attachment: notes.txt]\nprivate extracted text"))
        assertEquals(2, message.extra.root.jsonObject["stmini_attachments"]!!.jsonArray.size)
        assertEquals(2, store.values.size)
        assertEquals(0, store.gets)
        assertTrue(facade.openSession(session.summary.id) is DomainResult.Ok)
        assertTrue(llm.lastRequest!!.messages.any { it.attachments.size == 2 && it.attachments.all { part -> part.attachmentId != null && part.base64Data == null } })
        val assistant = (chats.get(session.summary.id) as DomainResult.Ok).value.messages.last { it.role == "assistant" }
        val regenerated = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.regenerate(session.summary.id, assistant.id) is DomainResult.Ok)
        withTimeout(5000) { regenerated.await() }
        assertTrue(llm.lastRequest!!.messages.any { it.attachments.size == 2 })
        assertEquals(0, store.gets)
        val branch = (facade.forkBranch(session.summary.id, sent.value, "shared") as DomainResult.Ok).value
        assertTrue(facade.deleteMessage(session.summary.id, sent.value) is DomainResult.Ok)
        assertEquals(2, store.values.size)
        assertTrue(facade.deleteSession(branch.summary.id) is DomainResult.Ok)
        assertTrue(store.values.isEmpty())

        val oldUser = ChatMessage.of(MessageId("legacy-user"), "user", "You", null, "old", listOf("old"), 0, false, 0, RawJsonDocument.fromJsonObject(buildJsonObject { put("clientMessageId", JsonPrimitive("legacy-client")); put("futureField", JsonPrimitive("kept")) }))
        val oldAssistant = ChatMessage.of(MessageId("legacy-assistant"), "assistant", "Ada", null, "answer", listOf("answer"), 0, false, 0, RawJsonDocument.empty())
        val legacyId = ChatId("legacy-chat")
        val legacySession = ChatSessionSnapshot.of(session.summary.copy(id = legacyId, messageCount = 2, revision = 0), listOf(oldUser, oldAssistant), null, emptyList())
        assertTrue(chats.save(legacySession, null) is DomainResult.Ok)
        val legacyRegenerated = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.regenerate(legacyId, null) is DomainResult.Ok)
        withTimeout(5000) { legacyRegenerated.await() }
        assertTrue(llm.lastRequest!!.messages.none { it.attachments.isNotEmpty() })
        assertEquals("kept", ((chats.get(legacyId) as DomainResult.Ok).value.messages.first().extra.root as JsonObject)["futureField"]?.jsonPrimitive?.content)
    }

    @Test fun `phase76 respects explicit worldinfo false empty draft force recommended stream and sampling`() = runBlocking {
        val character = makeCharacter()
        val explicitOffBook = WorldbookDetail(
            WorldbookSummary(WorldbookId("wb-off"), "ExplicitOff", 2, 0, 0),
            RawJsonDocument.fromJsonString("""{
                "scan_depth": 1,
                "recursive_scanning": false,
                "entries": {
                    "e1": {"uid": "e1", "key": ["trigger-a"], "content": "Mentions chain-key", "position": 0},
                    "e2": {"uid": "e2", "key": ["chain-key"], "content": "RECURSIVE_HIT", "position": 0}
                }
            }"""),
        )
        val settings = TestSettings()
        val preset = PresetDetail(
            PresetSummary(PresetId("p-samp"), "PresetSamp", PresetKind.OPENAI, true, 0, 0),
            RawJsonDocument.fromJsonString("""{"temperature": 0.42, "openai_max_tokens": 321, "prompts": [{"identifier": "worldInfoBefore", "name": "WI", "role": "system", "content": "", "system_prompt": true}, {"identifier": "chatHistory", "name": "CH", "role": "system", "content": "", "marker": true, "system_prompt": true}], "prompt_order": [{"character_id": 100001, "order": [{"identifier": "worldInfoBefore", "enabled": true}, {"identifier": "chatHistory", "enabled": true}]}]}"""),
        )
        settings.configureActivePreset(preset.summary.id)
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        var lastResolve: PlanResolveRequest? = null
        val capturingResolver = object : ModelConfigResolver {
            override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> {
                lastResolve = request
                return TestResolver().resolvePlan(request)
            }
        }
        var forceRecommended = false
        val prefs = ChatGenPreferences(
            streamEnabled = false,
            maxContextTokens = 4096,
            defaultMaxResponseTokens = 777,
            defaultTemperature = 0.88,
            defaultTopP = 0.91,
            worldInfoRecursive = true,
            worldInfoScanDepth = 4,
            worldInfoMaxRecursionSteps = 4,
        )
        val facade = ChatFacadeImpl(
            TestCharacterRepository(character),
            TestWorldbookRepository(explicitOffBook),
            TestPresetRepository(preset),
            TestRegexRepository(),
            TestPersonaRepository(),
            TestGroupRepository(),
            chats,
            settings,
            capturingResolver,
            llm,
            TestClock,
            TestIds(),
            CoroutineScope(Dispatchers.Default),
            preferencesProvider = { prefs },
            forceRecommendedWorldbookProvider = { forceRecommended },
        )
        val created = (facade.createSession(character.summary.id) as DomainResult.Ok).value
        val bound = (facade.bindSessionResources(created.summary.id, created.summary.revision, OptionalField.Unset, OptionalField.Explicit.ofList(listOf(explicitOffBook.summary.id))) as DomainResult.Ok).value
        val msg = ChatMessage.of(MessageId("u1"), "user", "You", null, "trigger-a", listOf("trigger-a"), 0, false, 1L, RawJsonDocument.empty())
        assertTrue(chats.save(ChatSessionSnapshot.of(bound.summary.copy(messageCount = 1), listOf(msg), null, bound.boundWorldbookIds), bound.summary.revision) is DomainResult.Ok)

        // With explicit recursive_scanning=false and scan_depth=1, empty draft must NOT consume depth slot,
        // and global worldInfoRecursive=true must NOT override explicit false.
        val previewOff = (facade.previewPrompt(created.summary.id, "") as DomainResult.Ok).value
        assertTrue(previewOff.systemMessages.any { it.content.contains("Mentions chain-key") }, "empty draft should not consume scan_depth=1 slot")
        assertFalse(previewOff.systemMessages.any { it.content.contains("RECURSIVE_HIT") }, "explicit recursive_scanning=false must win over global true")

        // forceRecommendedWorldbookProvider overrides recursive & depth >= 4
        forceRecommended = true
        val previewForced = (facade.previewPrompt(created.summary.id, "") as DomainResult.Ok).value
        assertTrue(previewForced.systemMessages.any { it.content.contains("RECURSIVE_HIT") }, "forceRecommended should force recursion on")

        // Generation passes streamEnabled=false, preset sampling, and global default sampling
        val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.sendUserMessage(created.summary.id, "hello", "p76-gen") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        assertFalse(llm.lastRequest!!.stream)
        assertEquals(0.42, lastResolve?.presetSamplingOverride?.temperature)
        assertEquals(321, lastResolve?.presetSamplingOverride?.maxOutputTokens)
        assertEquals(0.88, lastResolve?.globalDefaultSampling?.temperature)
        assertEquals(0.91, lastResolve?.globalDefaultSampling?.topP)
        assertEquals(777, lastResolve?.globalDefaultSampling?.maxOutputTokens)
    }
}

class Batch5FacadeEventsAndInterceptorsTest {
    private val charId = CharacterId("character-1")
    private val worldbookId = WorldbookId("wb-batch5")

    private fun character(): CharacterDetail {
        val summary = CharacterSummary.of(charId, "Ada", "creator", emptyList(), CardContainerFormat.JSON, CardSpecVersion.V3, true, false, 0, 0)
        return CharacterDetail.of(summary, "{{char}} knows magic", "curious", "scenario", "Hello", emptyList(), "", "", "", null, RawJsonDocument.fromJsonString("{\"spec\":\"chara_card_v3\",\"data\":{\"name\":\"Ada\",\"description\":\"{{char}} knows magic\",\"first_mes\":\"Hello\"}}"))
    }

    private fun worldbook(): WorldbookDetail = WorldbookDetail(
        WorldbookSummary(worldbookId, "Lore", 1, 0, 0),
        RawJsonDocument.fromJsonString("""{"entries":[{"uid":"e1","key":["hello"],"content":"Lore content","comment":"Lore Entry"}]}"""),
    )

    private fun createFacade(
        chats: TestChatRepository,
        llm: TestLlmClient,
        eventSink: suspend (TavernEvent) -> Unit = {},
        swipeDeletionHook: suspend (SwipeDeletion) -> Unit = {},
    ): ChatFacadeImpl = ChatFacadeImpl(
        TestCharacterRepository(character()),
        TestWorldbookRepository(worldbook()),
        TestPresetRepository(),
        TestRegexRepository(),
        TestPersonaRepository(),
        TestGroupRepository(),
        chats,
        TestSettings(),
        TestResolver(),
        llm,
        TestClock,
        TestIds(),
        CoroutineScope(Dispatchers.Default),
        eventSink = eventSink,
        swipeDeletionHook = swipeDeletionHook,
    )

    private suspend fun bindLore(facade: ChatFacadeImpl, session: ChatSessionSnapshot): ChatSessionSnapshot {
        val bound = facade.bindSessionResources(
            session.summary.id,
            session.summary.revision,
            OptionalField.Unset,
            OptionalField.Explicit.ofList(listOf(worldbookId)),
        )
        return (bound as DomainResult.Ok).value
    }

    @Test
    fun `generation lifecycle broadcasts events with world info entries prompt ready and chat change`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val recorded = java.util.concurrent.CopyOnWriteArrayList<TavernEvent>()
        val ended = kotlinx.coroutines.CompletableDeferred<Unit>()
        val facade = createFacade(chats, llm, { event ->
            recorded += event
            if (event.type == TavernEventType.GENERATION_ENDED) ended.complete(Unit)
        })
        val created = (facade.createSession(charId) as DomainResult.Ok).value
        val session = bindLore(facade, created)
        val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.sendUserMessage(session.summary.id, "hello", "batch5-send") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        withTimeout(5000) { ended.await() }

        val types = recorded.map { it.type }
        assertTrue(TavernEventType.CHAT_CHANGED in types)
        assertTrue(TavernEventType.GENERATION_STARTED in types)
        assertTrue(TavernEventType.GENERATION_AFTER_COMMANDS in types)
        assertTrue(TavernEventType.WORLD_INFO_ACTIVATED in types)
        assertTrue(TavernEventType.CHAT_COMPLETION_PROMPT_READY in types)
        assertTrue(TavernEventType.MESSAGE_SENT in types)
        assertTrue(TavernEventType.USER_MESSAGE_RENDERED in types)
        assertTrue(TavernEventType.MESSAGE_RECEIVED in types)
        assertTrue(TavernEventType.CHARACTER_MESSAGE_RENDERED in types)
        assertTrue(TavernEventType.GENERATION_ENDED in types)
        assertTrue(types.indexOf(TavernEventType.GENERATION_STARTED) < types.indexOf(TavernEventType.WORLD_INFO_ACTIVATED))
        assertTrue(types.indexOf(TavernEventType.WORLD_INFO_ACTIVATED) < types.indexOf(TavernEventType.CHAT_COMPLETION_PROMPT_READY))
        assertTrue(types.indexOf(TavernEventType.CHAT_COMPLETION_PROMPT_READY) < types.indexOf(TavernEventType.GENERATION_ENDED))
        assertTrue(types.indexOf(TavernEventType.MESSAGE_SENT) < types.indexOf(TavernEventType.CHAT_COMPLETION_PROMPT_READY))

        val worldEvent = recorded.first { it.type == TavernEventType.WORLD_INFO_ACTIVATED }
        assertEquals(session.summary.id, worldEvent.chatId)
        assertTrue(worldEvent.payload["entryIds"].orEmpty().contains("e1"), "world info event should carry activated entry uid")
        assertTrue(worldEvent.payload["worldbookIds"].orEmpty().contains("wb-batch5"))
        val promptEvent = recorded.first { it.type == TavernEventType.CHAT_COMPLETION_PROMPT_READY }
        assertEquals(session.summary.id, promptEvent.chatId)
        assertTrue((promptEvent.payload["messageCount"]?.toIntOrNull() ?: 0) > 0)
        assertTrue(promptEvent.payload["prompt"].orEmpty().contains("hello"))
        val sentEvent = recorded.first { it.type == TavernEventType.MESSAGE_SENT }
        assertTrue(sentEvent.payload["messageId"].orEmpty().isNotBlank())
        val rendered = recorded.first { it.type == TavernEventType.CHARACTER_MESSAGE_RENDERED }
        assertEquals(session.summary.id, rendered.chatId)

        // Opening a session emits CHAT_CHANGED with the previous chat id.
        val reopened = facade.openSession(session.summary.id)
        assertTrue(reopened is DomainResult.Ok)
        val lastChanged = recorded.last { it.type == TavernEventType.CHAT_CHANGED }
        assertEquals("opened", lastChanged.payload["reason"])
        assertEquals(session.summary.id.value, lastChanged.payload["previousChatId"])
    }

    @Test
    fun `generation interceptors rewrite prompt messages and sampling before llm stream`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val facade = createFacade(chats, llm)
        val session = (facade.createSession(charId) as DomainResult.Ok).value
        val off = facade.generationInterceptors.register("rewrite", order = 0) { request ->
            GenerationInterceptorResult.proceed(
                request,
                messages = request.messages.map { it.copy(content = it.content + " [guard]") },
                sampling = SamplingConfig.of(temperature = 0.33, topP = 0.8),
            )
        }
        try {
            val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
            assertTrue(facade.sendUserMessage(session.summary.id, "original question", "batch5-interceptor") is DomainResult.Ok)
            withTimeout(5000) { completed.await() }
            val request = llm.lastRequest
            assertTrue(request != null)
            assertEquals(0.33, request!!.samplingOverride.temperature)
            assertEquals(0.8, request.samplingOverride.topP)
            assertTrue(request.messages.isNotEmpty())
            assertTrue(request.messages.all { it.content.endsWith(" [guard]") })
            assertTrue(request.messages.any { it.content.contains("original question") })
        } finally {
            off.close()
        }
    }

    @Test
    fun `aborting interceptor stops generation before any provider call and emits stopped`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val stopped = kotlinx.coroutines.CompletableDeferred<TavernEvent>()
        val promptReadySeen = java.util.concurrent.atomic.AtomicInteger()
        val facade = createFacade(chats, llm, { event ->
            if (event.type == TavernEventType.CHAT_COMPLETION_PROMPT_READY) promptReadySeen.incrementAndGet()
            if (event.type == TavernEventType.GENERATION_STOPPED) stopped.complete(event)
        })
        val session = (facade.createSession(charId) as DomainResult.Ok).value
        facade.generationInterceptors.register("abort", order = 0) { request ->
            GenerationInterceptorResult.abort(request, "blocked by guard")
        }
        val failed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationFailed } }
        assertTrue(facade.sendUserMessage(session.summary.id, "should not reach llm", "batch5-abort") is DomainResult.Ok)
        val stopEvent = withTimeout(5000) { stopped.await() }
        val failedEvent = withTimeout(5000) { failed.await() } as ChatUiEvent.GenerationFailed
        assertTrue(llm.lastRequest == null)
        assertEquals("interceptor_aborted", stopEvent.payload["reason"])
        assertEquals("interceptor_aborted", failedEvent.error.code)
        assertEquals("blocked by guard", failedEvent.error.message)
        assertEquals(0, promptReadySeen.get()) // prompt-ready must not be emitted on abort
    }

    @Test
    fun `throwing interceptor is isolated and later interceptors still rewrite generation`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val recorded = java.util.concurrent.CopyOnWriteArrayList<TavernEvent>()
        val facade = createFacade(chats, llm, { recorded += it })
        val session = (facade.createSession(charId) as DomainResult.Ok).value
        facade.generationInterceptors.register("boom", order = 0) { _ -> error("boom") }
        facade.generationInterceptors.register("tag", order = 1) { request ->
            GenerationInterceptorResult.proceed(request, messages = request.messages.map { it.copy(content = it.content + "-tagged") })
        }
        val completed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationCompleted } }
        assertTrue(facade.sendUserMessage(session.summary.id, "still works", "batch5-isolate") is DomainResult.Ok)
        withTimeout(5000) { completed.await() }
        val request = llm.lastRequest
        assertTrue(request != null)
        assertTrue(request!!.messages.all { it.content.endsWith("-tagged") })
        val promptEvent = recorded.first { it.type == TavernEventType.CHAT_COMPLETION_PROMPT_READY }
        assertEquals("1", promptEvent.payload["interceptorExecuted"])
        assertEquals("1", promptEvent.payload["interceptorFailures"])
    }

    @Test
    fun `delete swipe notifies hook emits swipe deleted and message edit swipe delete events work`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val events = java.util.concurrent.CopyOnWriteArrayList<TavernEvent>()
        val deletions = java.util.concurrent.CopyOnWriteArrayList<SwipeDeletion>()
        val facade = createFacade(chats, llm, { events += it }, { deletions += it })
        val created = (facade.createSession(charId) as DomainResult.Ok).value
        val swipeData = listOf(
            RawJsonDocument.fromJsonString("{\"swipe\":0}"),
            RawJsonDocument.fromJsonString("{\"swipe\":1}"),
            RawJsonDocument.fromJsonString("{\"swipe\":2}"),
        )
        val message = ChatMessage.of(
            MessageId("m-swipe"), "assistant", "Ada", charId, "one", listOf("one", "two", "three"), 1, false, 5L,
            RawJsonDocument.empty(), swipeData, listOf(RawJsonDocument.empty(), RawJsonDocument.empty(), RawJsonDocument.empty()),
        )
        val current = (chats.get(created.summary.id) as DomainResult.Ok).value
        assertTrue(chats.save(ChatSessionSnapshot.of(current.summary, listOf(message), current.activePersonaId, current.boundWorldbookIds, current.integritySlug, current.chatMetadata), current.summary.revision) is DomainResult.Ok)

        val deleted = facade.deleteSwipe(created.summary.id, message.id, 0)
        assertTrue(deleted is DomainResult.Ok)
        val deletion = deletions.single()
        assertEquals(created.summary.id, deletion.chatId)
        assertEquals(message.id, deletion.messageId)
        assertEquals(0, deletion.swipeIndex)
        assertEquals(3, deletion.previousSwipeCount)
        assertEquals(2, deletion.remainingSwipeCount)
        assertEquals(0, deletion.activeSwipeIndex)
        val deletedEvent = events.last { it.type == TavernEventType.MESSAGE_SWIPE_DELETED }
        assertEquals("0", deletedEvent.payload["swipeIndex"])
        assertEquals("3", deletedEvent.payload["previousSwipeCount"])
        assertEquals("2", deletedEvent.payload["remainingSwipeCount"])
        val afterDelete = (chats.get(created.summary.id) as DomainResult.Ok).value.messages.single()
        assertEquals(listOf("two", "three"), afterDelete.swipes)
        assertEquals(0, afterDelete.activeSwipeIndex)

        // Swipe switch, edit and delete still emit their events.
        assertTrue(facade.swipeMessage(created.summary.id, message.id, 1) is DomainResult.Ok)
        assertTrue(events.last { it.type == TavernEventType.MESSAGE_SWIPED }.payload["swipeIndex"] == "1")
        val revision = (chats.get(created.summary.id) as DomainResult.Ok).value.summary.revision
        assertTrue(facade.editMessage(created.summary.id, message.id, revision, "edited") is DomainResult.Ok)
        assertTrue(events.last { it.type == TavernEventType.MESSAGE_UPDATED }.payload["messageId"] == message.id.value)
        assertTrue(facade.deleteMessage(created.summary.id, message.id) is DomainResult.Ok)
        assertTrue(events.last { it.type == TavernEventType.MESSAGE_DELETED }.payload["messageId"] == message.id.value)
    }

    @Test
    fun `tavern context snapshot exposes realtime chat character model and event types`() = runBlocking {
        val chats = TestChatRepository()
        val llm = TestLlmClient()
        val facade = createFacade(chats, llm)
        val session = (facade.createSession(charId) as DomainResult.Ok).value
        val context = (facade.tavernContextSnapshot(session.summary.id, model = "test-model") as DomainResult.Ok).value
        assertEquals(session.summary.id.value, context.chatId)
        assertEquals(charId.value, context.characterId)
        assertEquals("You", context.name1)
        assertEquals("Ada", context.name2)
        assertEquals("test-model", context.model)
        assertEquals(1, context.chat.size)
        assertEquals("Hello", context.chat.single().message)
        assertTrue(context.eventTypes.containsKey("CHAT_COMPLETION_PROMPT_READY"))
        assertTrue(context.eventTypes.containsKey("WORLD_INFO_ACTIVATED"))
    }
}

