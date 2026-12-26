package com.stmini.core.engine.chat

import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

private class MemChatRepo : ChatRepository {
    private val records = linkedMapOf<ChatId, ChatSessionSnapshot>()
    private val _sessions = MutableStateFlow<List<ChatSessionSummary>>(emptyList())
    override val sessions: StateFlow<List<ChatSessionSummary>> = _sessions
    override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) =
        DomainResult.Ok(PageResult.of(sessions.value, null, sessions.value.size))
    override suspend fun get(id: ChatId): DomainResult<ChatSessionSnapshot> =
        records[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("chat", id.value, "missing"))
    override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
        val old = records[snapshot.summary.id]
        if (old != null && expectedRevision != null && old.summary.revision != expectedRevision) {
            return DomainResult.Err(DomainError.Conflict.of("chat", snapshot.summary.id.value, setOf("revision"), "conflict"))
        }
        val rev = old?.summary?.revision?.plus(1) ?: 0L
        val next = ChatSessionSnapshot.of(
            snapshot.summary.copy(messageCount = snapshot.messages.size, revision = rev),
            snapshot.messages, snapshot.activePersonaId, snapshot.boundWorldbookIds, snapshot.integritySlug, snapshot.chatMetadata,
        )
        records[next.summary.id] = next
        _sessions.value = records.values.map { it.summary }
        return DomainResult.Ok(next)
    }
    override suspend fun delete(id: ChatId): DomainResult<Unit> {
        records.remove(id)
        _sessions.value = records.values.map { it.summary }
        return DomainResult.Ok(Unit)
    }
}

private class SeqIds : IdGenerator {
    private val n = AtomicInteger()
    override fun nextId(prefix: String): String = "$prefix-${n.incrementAndGet()}"
    override fun nextToken(bytes: Int): String = "tok"
}

private object FixedClock : Clock { override fun nowEpochMs(): Long = 1_700_000_000_000L }

private class FixedResolver : ModelConfigResolver {
    override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
        GenerationPlan.of(
            PlanStatus.READY,
            listOf(ResolvedExecutionTarget.of(PoolEntryId("pool"), ProviderId("prov"), ProviderKind.OPENAI_COMPATIBLE, "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, "model", emptyMap(), emptySet(), SecretMaterial.of("key"), SamplingConfig.of())),
            AiRoutingConfig(),
        ),
    )
}

private class ScriptLlm(private val scripts: MutableList<List<LlmStreamEvent>>) : LlmClient {
    val calls = AtomicInteger()
    override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> {
        val index = calls.getAndIncrement()
        val script = scripts.getOrElse(index) { scripts.last() }
        return flow { script.forEach { emit(it) } }
    }
    override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
}

class Batch8ChatProductivityAndRetryTest {

    private fun msg(id: String, role: String, text: String, ts: Long = 1000L, speaker: String = role, swipes: List<String> = listOf(text)) =
        ChatMessage.of(MessageId(id), role, speaker, null, text, swipes, 0, role == "system", ts, RawJsonDocument.empty())

    private fun snapshot(messages: List<ChatMessage>, metadata: RawJsonDocument = RawJsonDocument.empty(), chatId: String = "c1") =
        ChatSessionSnapshot.of(ChatSessionSummary(ChatId(chatId), CharacterId("char1"), null, "测试会话", messages.size, 0L, 2000L), messages, null, emptyList(), chatMetadata = metadata)

    @Test fun `floor directory filters by keyword role bookmarks and truncates previews`() {
        val longText = "长".repeat(200)
        val snap = snapshot(listOf(
            msg("m1", "user", "你好世界", ts = 10L),
            msg("m2", "assistant", longText, ts = 20L, speaker = "Ada", swipes = listOf("a", "b", "c")),
            msg("m3", "system", "系统提示：世界书触发", ts = 30L),
        ), ChatProductivityHelpers.withBookmarkedMessageIds(RawJsonDocument.empty(), setOf("m2")))

        val all = ChatProductivityHelpers.floorDirectory(snap)
        assertEquals(3, all.size)
        assertEquals(1, all[0].floorNumber)
        assertEquals(3, all[1].swipeCount)
        assertEquals(160, all[1].previewText.length)
        assertTrue(all[1].isBookmarked)

        assertEquals(listOf("m1"), ChatProductivityHelpers.floorDirectory(snap, keyword = "你好").map { it.messageId })
        assertEquals(listOf("m3"), ChatProductivityHelpers.floorDirectory(snap, role = FloorRoleFilter.SYSTEM).map { it.messageId })
        assertEquals(listOf("m2"), ChatProductivityHelpers.floorDirectory(snap, bookmarkedOnly = true).map { it.messageId })
    }

    @Test fun `statistics computes counts characters swipes and bookmarks`() {
        val snap = snapshot(listOf(
            msg("a", "user", "12345"),
            msg("b", "assistant", "1234567890", swipes = listOf("x", "y")),
            msg("c", "system", "12345"),
        ), ChatProductivityHelpers.withBookmarkedMessageIds(RawJsonDocument.empty(), setOf("b")))
        val s = ChatProductivityHelpers.statistics(snap)
        assertEquals(3, s.totalMessages)
        assertEquals(1, s.userMessages)
        assertEquals(1, s.assistantMessages)
        assertEquals(1, s.systemMessages)
        assertEquals(20, s.totalCharacters)
        assertTrue(s.estimatedTokens > 0)
        assertEquals(4, s.totalSwipes)
        assertEquals(1, s.bookmarkedCount)
        assertEquals(10, s.avgAssistantChars)
        assertEquals(1000L, s.firstMessageEpochMs)
        assertEquals(1000L, s.lastMessageEpochMs)
    }

    @Test fun `metadata helpers preserve unknown keys and chat_metadata wrapper`() {
        val raw = RawJsonDocument.fromJsonObject(buildJsonObject {
            put("chat_metadata", buildJsonObject {
                put("timedEffects", "sticky-value")
                put("authorsNote", "remember this")
                put("ejsVariables", buildJsonObject { put("x", JsonPrimitive(1)) })
            })
            put("outerUnknown", "keep-me")
        })
        val pinned = ChatProductivityHelpers.withPinned(raw, true)
        val marked = ChatProductivityHelpers.withToggledBookmark(pinned, "m2")
        val withBm = ChatProductivityHelpers.withAddedBookmark(marked, ChatBookmark("b1", "m2", "重点", "详情", 99L))

        assertTrue(ChatProductivityHelpers.isPinned(withBm))
        assertEquals(setOf("m2"), ChatProductivityHelpers.bookmarkedMessageIds(withBm))
        assertEquals(1, ChatProductivityHelpers.bookmarks(withBm).size)
        assertEquals("详情", ChatProductivityHelpers.bookmarks(withBm).first().note)

        val root = withBm.root.jsonObject
        assertEquals(JsonPrimitive("keep-me"), root["outerUnknown"])
        val inner = root["chat_metadata"]!!.jsonObject
        assertEquals(JsonPrimitive("sticky-value"), inner["timedEffects"])
        assertEquals(JsonPrimitive("remember this"), inner["authorsNote"])
        assertNotNull(inner["ejsVariables"])

        val unpinned = ChatProductivityHelpers.withPinned(withBm, false)
        assertFalse(ChatProductivityHelpers.isPinned(unpinned))
    }

    private fun buildFacade(
        chats: MemChatRepo,
        characters: MutableMap<CharacterId, CharacterDetail>,
        groupsParam: MutableMap<GroupId, GroupDetail> = mutableMapOf(),
        llm: LlmClient = ScriptLlm(mutableListOf(listOf(LlmStreamEvent.TextDelta("ok"), LlmStreamEvent.Completed(ProviderId("prov"), PoolEntryId("pool"), "model", "stop", null)))),
        prefs: ChatGenPreferences = ChatGenPreferences(),
    ): ChatFacadeImpl {
        val charactersMap = characters
        val groupsMap = groupsParam
        val settings = object : SettingsRepository {
            override val settings: StateFlow<SettingsSnapshot> = MutableStateFlow(SettingsSnapshot(0, RawJsonDocument.empty()))
            override val activeWorldbookState: StateFlow<ActiveWorldbookState> = MutableStateFlow(ActiveWorldbookState.of(revision = 0))
            override val activePresetId: StateFlow<PresetId?> = MutableStateFlow(null)
            override suspend fun patchSettings(patch: FieldPatch) = DomainResult.Ok(settings.value)
            override suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long) = DomainResult.Ok(activeWorldbookState.value)
            override suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long) = DomainResult.Ok(activeWorldbookState.value)
            override suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long) = DomainResult.Ok(activeWorldbookState.value)
            override suspend fun removeWorldbookReferences(id: WorldbookId) = DomainResult.Ok(activeWorldbookState.value)
            override suspend fun removeCharacterReferences(id: CharacterId) = DomainResult.Ok(Unit)
            override suspend fun setActivePreset(id: PresetId?) = DomainResult.Ok(Unit)
        }
        val charRepo = object : CharacterRepository {
            override val characters: StateFlow<List<CharacterSummary>> = MutableStateFlow(charactersMap.values.map { it.summary })
            override fun observe(id: CharacterId): Flow<CharacterDetail?> = flowOf(charactersMap[id])
            override suspend fun listPage(page: PageRequest, query: String?): DomainResult<PageResult<CharacterSummary>> = DomainResult.Ok(PageResult.of(charactersMap.values.map { it.summary }, null, charactersMap.size))
            override suspend fun get(id: CharacterId) = charactersMap[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("char", id.value, "missing"))
            override suspend fun create(name: String, initialFields: Map<String, kotlinx.serialization.json.JsonElement>) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun importBytes(bytes: ByteArray, fileName: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun importBytes(source: ByteSource, fileName: String) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun exportBytes(id: CharacterId, format: CardContainerFormat, sink: ByteSink) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun patch(id: CharacterId, patch: FieldPatch) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun delete(id: CharacterId) = DomainResult.Ok(Unit)
        }
        val groupRepo = object : GroupRepository {
            override val groups: StateFlow<List<GroupSummary>> = MutableStateFlow(groupsMap.values.map { it.summary })
            override suspend fun listPage(page: PageRequest): DomainResult<PageResult<GroupSummary>> = DomainResult.Ok(PageResult.of(groupsMap.values.map { it.summary }, null, groupsMap.size))
            override suspend fun get(id: GroupId) = groupsMap[id]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("grp", id.value, "missing"))
            override suspend fun create(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun patch(id: GroupId, patch: FieldPatch) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun setMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId>) = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun delete(id: GroupId) = DomainResult.Ok(Unit)
        }
        val emptyPreset = object : PresetRepository {
            override val presets: StateFlow<List<PresetSummary>> = MutableStateFlow(emptyList())
            override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<PresetSummary>(), null, 0))
            override suspend fun get(id: PresetId): DomainResult<PresetDetail> = DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
            override suspend fun create(name: String, kind: PresetKind): DomainResult<PresetDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun importJson(rawJson: String, kind: PresetKind): DomainResult<PresetDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun exportJson(id: PresetId) = DomainResult.Err(DomainError.NotFound("preset", id.value, "missing"))
            override suspend fun patch(id: PresetId, patch: FieldPatch): DomainResult<PresetDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun delete(id: PresetId) = DomainResult.Ok(Unit)
        }
        val regexRepo = object : RegexRepository {
            override val globalScripts: StateFlow<List<RegexScriptSummary>> = MutableStateFlow(emptyList())
            override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<RegexScriptSummary>(), null, 0))
            override suspend fun get(id: RegexScriptId): DomainResult<RegexScriptDetail> = DomainResult.Err(DomainError.NotFound("re", id.value, "missing"))
            override suspend fun create(name: String): DomainResult<RegexScriptDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun patch(id: RegexScriptId, patch: FieldPatch): DomainResult<RegexScriptDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun delete(id: RegexScriptId) = DomainResult.Ok(Unit)
        }
        val personaRepo = object : PersonaRepository {
            override val personas: StateFlow<List<PersonaSummary>> = MutableStateFlow(emptyList())
            override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<PersonaSummary>(), null, 0))
            override suspend fun get(id: PersonaId): DomainResult<PersonaDetail> = DomainResult.Err(DomainError.NotFound("p", id.value, "missing"))
            override suspend fun create(name: String): DomainResult<PersonaDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun patch(id: PersonaId, patch: FieldPatch): DomainResult<PersonaDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun delete(id: PersonaId) = DomainResult.Ok(Unit)
        }
        val wbRepo = object : WorldbookRepository {
            override val worldbooks: StateFlow<List<WorldbookSummary>> = MutableStateFlow(emptyList())
            override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(emptyList<WorldbookSummary>(), null, 0))
            override suspend fun get(id: WorldbookId): DomainResult<WorldbookDetail> = DomainResult.Err(DomainError.NotFound("wb", id.value, "missing"))
            override suspend fun create(name: String): DomainResult<WorldbookDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun importJson(rawJson: String, nameHint: String?): DomainResult<WorldbookDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun exportJson(id: WorldbookId) = DomainResult.Err(DomainError.NotFound("wb", id.value, "missing"))
            override suspend fun patch(id: WorldbookId, patch: FieldPatch): DomainResult<WorldbookDetail> = DomainResult.Err(DomainError.Validation("unused", "unused"))
            override suspend fun delete(id: WorldbookId) = DomainResult.Ok(Unit)
        }
        return ChatFacadeImpl(
            charRepo, wbRepo, emptyPreset, regexRepo, personaRepo, groupRepo, chats, settings,
            FixedResolver(), llm, FixedClock, SeqIds(), CoroutineScope(Dispatchers.Default),
            preferencesProvider = { prefs },
        )
    }

    private fun character(id: String, name: String, firstMes: String = "你好，我是$name"): CharacterDetail {
        val summary = CharacterSummary.of(CharacterId(id), name, "c", emptyList(), CardContainerFormat.JSON, CardSpecVersion.V3, false, false, 0, 0)
        return CharacterDetail.of(summary, "desc", "p", "s", firstMes, emptyList(), "", "", "", null,
            RawJsonDocument.fromJsonString("{\"spec\":\"chara_card_v3\",\"data\":{\"name\":\"$name\",\"description\":\"desc\",\"first_mes\":\"$firstMes\"}}"))
    }

    private suspend fun awaitCompleted(facade: ChatFacadeImpl, chatId: ChatId) {
        withTimeout(5000) {
            var done = false
            while (!done) {
                val st = facade.streamState.value
                if (st is GenerationStreamState.Completed && st.chatId == chatId) {
                    kotlinx.coroutines.delay(80L)
                    if (!facade.isGenerationActive(chatId)) done = true
                } else if (st is GenerationStreamState.Failed && st.chatId == chatId) {
                    throw AssertionError("Generation failed: " + st.error)
                }
                if (!done) kotlinx.coroutines.delay(30L)
            }
        }
    }

    @Test fun `facade pin bookmark branch and template preserve bindings and unknown metadata`() = runBlocking {
        val char = character("ch1", "小明")
        val chats = MemChatRepo()
        val facade = buildFacade(chats, mutableMapOf(char.summary.id to char))
        val created = (facade.createSession(char.summary.id, "源会话") as DomainResult.Ok).value
        facade.sendUserMessage(created.summary.id, "你好", "req-1")
        awaitCompleted(facade, created.summary.id)
        val snap = (chats.get(created.summary.id) as DomainResult.Ok).value
        assertEquals(3, snap.messages.size)
        val userMsg = snap.messages.first { it.role == "user" }

        assertTrue(facade.setChatPinned(created.summary.id, true) is DomainResult.Ok)
        assertTrue(facade.isChatPinned(created.summary.id))
        assertTrue(created.summary.id in facade.pinnedChatIds())

        val toggled = facade.toggleMessageBookmark(created.summary.id, userMsg.id)
        assertEquals(true, (toggled as DomainResult.Ok).value)
        val bookmark = (facade.addChatBookmark(created.summary.id, userMsg.id, "开场", "重要") as DomainResult.Ok).value
        assertEquals(1, facade.listChatBookmarks(created.summary.id).size)

        val updatedMeta = withTimedMetadata((chats.get(created.summary.id) as DomainResult.Ok).value.chatMetadata)
        val reloaded = (chats.get(created.summary.id) as DomainResult.Ok).value
        val withCustomMeta = ChatSessionSnapshot.of(reloaded.summary, reloaded.messages, PersonaId("persona-1"), listOf(WorldbookId("wb-1")), reloaded.integritySlug, updatedMeta)
        chats.save(withCustomMeta, reloaded.summary.revision)

        val branch = (facade.createBookmarkBranch(created.summary.id, userMsg.id, "书签分支") as DomainResult.Ok).value
        assertEquals(2, branch.messages.size)
        assertEquals(userMsg.id, branch.messages.last().id)

        val templated = (facade.createChatFromTemplate(created.summary.id, "模板新会话") as DomainResult.Ok).value
        assertNotEquals(created.summary.id, templated.summary.id)
        assertEquals(char.summary.id, templated.summary.characterId)
        assertEquals(PersonaId("persona-1"), templated.activePersonaId)
        assertEquals(listOf(WorldbookId("wb-1")), templated.boundWorldbookIds)
        // Template keeps ONLY opening greeting (not mid-conversation history)
        assertEquals(1, templated.messages.size)
        assertEquals("assistant", templated.messages.first().role)
        assertEquals("你好，我是小明", templated.messages.first().text)

        assertTrue(facade.removeChatBookmark(created.summary.id, bookmark.id) is DomainResult.Ok)
        assertTrue(facade.listChatBookmarks(created.summary.id).isEmpty())
    }

    private fun withTimedMetadata(meta: RawJsonDocument): RawJsonDocument {
        val obj = (meta.root as JsonObject).toMutableMap()
        val inner = (obj["chat_metadata"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        inner["authorsNote"] = JsonPrimitive("note-keep")
        inner["timedEffects"] = JsonPrimitive("sticky")
        obj["chat_metadata"] = JsonObject(inner)
        return RawJsonDocument.fromJsonObject(JsonObject(obj))
    }

    @Test fun `auto retry succeeds after transient failure without duplicate assistant messages`() = runBlocking {
        val rateLimit = LlmStreamEvent.Failed(DomainError.LlmFailure(LlmErrorCode.RATE_LIMITED, httpStatus = 429, retryable = true, allowCredentialFailover = false, message = "429"))
        val llm = ScriptLlm(mutableListOf(
            listOf(LlmStreamEvent.TextDelta("partial-failed"), rateLimit),
            listOf(LlmStreamEvent.TextDelta("最终回复"), LlmStreamEvent.Completed(ProviderId("prov"), PoolEntryId("pool"), "model", "stop", null)),
        ))
        val chats = MemChatRepo()
        val char = character("ch1", "Ada")
        val facade = buildFacade(chats, mutableMapOf(char.summary.id to char), llm = llm, prefs = ChatGenPreferences(autoRetryEnabled = true, autoRetryMaxAttempts = 2, autoRetryDelayMs = 200))
        val session = (facade.createSession(char.summary.id) as DomainResult.Ok).value
        val before = (chats.get(session.summary.id) as DomainResult.Ok).value.messages.size
        facade.sendUserMessage(session.summary.id, "你好", "r1")
        awaitCompleted(facade, session.summary.id)
        assertEquals(2, llm.calls.get())
        val after = (chats.get(session.summary.id) as DomainResult.Ok).value
        assertEquals(before + 2, after.messages.size)
        assertEquals("最终回复", after.messages.last().text)
    }

    @Test fun `auto retry does NOT retry authOrConfig or cancelled or validation`() = runBlocking {
        val authFail = LlmStreamEvent.Failed(DomainError.LlmFailure(LlmErrorCode.AUTH_FAILED, httpStatus = 401, retryable = false, allowCredentialFailover = true, message = "401 auth"))
        val llm = ScriptLlm(mutableListOf(listOf(authFail)))
        val chats = MemChatRepo()
        val char = character("ch1", "Ada")
        val facade = buildFacade(chats, mutableMapOf(char.summary.id to char), llm = llm, prefs = ChatGenPreferences(autoRetryEnabled = true, autoRetryMaxAttempts = 3, autoRetryDelayMs = 200))
        val session = (facade.createSession(char.summary.id) as DomainResult.Ok).value
        val failed = async(start = CoroutineStart.UNDISPATCHED) { facade.events.first { it is ChatUiEvent.GenerationFailed } }
        facade.sendUserMessage(session.summary.id, "你好", "r-auth")
        val err = withTimeout(5000) { failed.await() } as ChatUiEvent.GenerationFailed
        assertEquals("auth_failed", err.error.code)
        assertEquals(1, llm.calls.get())

        // Cancelled LlmFailure code must also never be retried
        val cancelLlm = ScriptLlm(mutableListOf(listOf(LlmStreamEvent.Failed(DomainError.LlmFailure(LlmErrorCode.CANCELLED, retryable = false, allowCredentialFailover = false, message = "cancelled")))))
        val facade2 = buildFacade(MemChatRepo(), mutableMapOf(char.summary.id to char), llm = cancelLlm, prefs = ChatGenPreferences(autoRetryEnabled = true, autoRetryMaxAttempts = 3, autoRetryDelayMs = 200))
        val s2 = (facade2.createSession(char.summary.id) as DomainResult.Ok).value
        val failed2 = async(start = CoroutineStart.UNDISPATCHED) { facade2.events.first { it is ChatUiEvent.GenerationFailed } }
        facade2.sendUserMessage(s2.summary.id, "你好", "r-cancel")
        withTimeout(5000) { failed2.await() }
        assertEquals(1, cancelLlm.calls.get())
    }

    @Test fun `network timeout and rate limit codes are retryable`() = runBlocking {
        for (code in listOf(LlmErrorCode.TIMEOUT, LlmErrorCode.RATE_LIMITED, LlmErrorCode.DNS_FAILED, LlmErrorCode.PROVIDER_ERROR)) {
            val llm = ScriptLlm(mutableListOf(
                listOf(LlmStreamEvent.Failed(DomainError.LlmFailure(code, httpStatus = 503, retryable = true, allowCredentialFailover = false, message = "transient"))),
                listOf(LlmStreamEvent.TextDelta("ok-$code"), LlmStreamEvent.Completed(ProviderId("prov"), PoolEntryId("pool"), "model", "stop", null)),
            ))
            val char = character("ch1", "Ada")
            val facade = buildFacade(MemChatRepo(), mutableMapOf(char.summary.id to char), llm = llm, prefs = ChatGenPreferences(autoRetryEnabled = true, autoRetryMaxAttempts = 2, autoRetryDelayMs = 200))
            val s = (facade.createSession(char.summary.id) as DomainResult.Ok).value
            facade.sendUserMessage(s.summary.id, "hi", "req-$code")
            awaitCompleted(facade, s.summary.id)
            assertEquals(2, llm.calls.get(), "expected retry for $code")
        }
    }
}
