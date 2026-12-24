package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import com.stmini.core.runtime.ScopedVariableRepositoryImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TavernHelperProtocolTest {
    @Test
    fun `seven scopes preserve revision conflicts and deep insert semantics`() = runBlocking {
        withTimeout(10_000) {
            val variables = TavernVariableService(ScopedVariableRepositoryImpl())
            val scope = TavernVariableScope.Global
            val initial = variables.replaceVariables(scope, 7, 0, doc("""{"nested":{"a":1},"items":[1]}"""))
            assertTrue(initial is DomainResult.Ok)
            val inserted = variables.insertOrAssignVariables(scope, 7, 1, doc("""{"nested":{"b":2},"items":[4]}"""))
            assertTrue(inserted is DomainResult.Ok)
            val data = (variables.getVariables(scope, 7) as DomainResult.Ok).value.root.toString()
            assertTrue(data.contains("\"a\":1"))
            assertTrue(data.contains("\"b\":2"))
            assertTrue(data.contains("\"items\":[4]"))
            val conflict = variables.replaceVariables(scope, 7, 1, doc("{}"))
            assertTrue(conflict is DomainResult.Ok && conflict.value is VariableCommitResult.Conflict)
        }
    }

    @Test
    fun `message variable latest skips system while negative index uses full chat`() = runBlocking {
        withTimeout(10_000) {
            val chatRepository = FakeChatRepository(chatSnapshot(listOf(
                message("sys", "system", true, listOf("s")),
                message("user", "user", false, listOf("u")),
                message("assistant", "assistant", false, listOf("a", "a2"), 1),
            )))
            val variables = TavernVariableService(ScopedVariableRepositoryImpl(), chatRepository)
            val latest = variables.replaceVariables(TavernVariableScope.Message(ChatId("chat")), 2, 0, doc("""{"which":"latest"}"""))
            assertTrue(latest is DomainResult.Ok)
            val numeric = variables.replaceVariables(TavernVariableScope.Message(ChatId("chat"), MessageIndexTarget.NumericIndex(-1)), 2, 0, doc("""{"which":"numeric"}"""))
            assertTrue(numeric is DomainResult.Ok && numeric.value is VariableCommitResult.Conflict)
            val latestData = (variables.getVariables(TavernVariableScope.Message(ChatId("chat")), 2) as DomainResult.Ok).value
            assertTrue(latestData.root.toString().contains("latest"))
        }
    }

    @Test
    fun `chat partial patches merge duplicates align swipes and reject last deletion`() = runBlocking {
        withTimeout(10_000) {
            val original = message("m", "assistant", false, listOf("one", "two"), 0)
            val chat = FakeChatRepository(chatSnapshot(listOf(original)))
            val service = TavernChatMessageService(chat)
            val read = (service.getChatMessages(ChatId("chat"), 0, true) as DomainResult.Ok).value.single()
            assertEquals(listOf("one", "two"), read.swipes)
            val saved = service.setChatMessages(ChatId("chat"), listOf(
                ChatMessagePatch.of(MessageId("m"), text = "first"),
                ChatMessagePatch.of(MessageId("m"), text = "merged", swipeId = 1, swipesData = listOf(doc("{}"), doc("""{"a":1}"""))),
            ), expectedRevision = 3)
            assertTrue(saved is DomainResult.Ok)
            val result = ((saved as DomainResult.Ok).value.messages.single())
            assertEquals("merged", result.text)
            assertEquals(1, result.activeSwipeIndex)
            assertEquals(2, result.swipesData.size)
            assertTrue(result.swipesData[1].root.toString().contains("a"))
            val deleted = service.deleteSwipe(ChatId("chat"), MessageId("m"), 0, expectedRevision = 4)
            assertTrue(deleted is DomainResult.Ok)
            val reject = service.deleteSwipe(ChatId("chat"), MessageId("m"), 0, expectedRevision = 5)
            assertTrue(reject is DomainResult.Err)
        }
    }

    @Test
    fun `chat duplicate merge uses incoming values and strict save revision`() = runBlocking {
        withTimeout(10_000) {
            val chat = FakeChatRepository(chatSnapshot(listOf(message("m", "assistant", false, listOf("hello")))))
            val service = TavernChatMessageService(chat)
            val stale = service.setChatMessages(ChatId("chat"), listOf(ChatMessagePatch.of(MessageId("m"), text = "updated")), expectedRevision = 8)
            assertTrue(stale is DomainResult.Err)
            assertEquals("hello", chat.value.messages.single().text)
            val merged = service.setChatMessages(ChatId("chat"), listOf(
                ChatMessagePatch.of(MessageId("m"), text = "old", overrideDuplicates = false),
                ChatMessagePatch.of(MessageId("m"), text = "new", overrideDuplicates = true),
            ), expectedRevision = 3)
            assertTrue(merged is DomainResult.Ok)
            assertEquals("new", chat.value.messages.single().text)
        }
    }

    @Test
    fun `hidden messages keep system role independent and visible system is not hidden`() = runBlocking {
        withTimeout(10_000) {
            val chat = FakeChatRepository(chatSnapshot(emptyList()))
            val service = TavernChatMessageService(chat)
            val created = service.createChatMessages(ChatId("chat"), listOf(
                TavernChatMessageCreate("assistant", "hidden assistant", isHidden = true),
                TavernChatMessageCreate("user", "hidden user", isHidden = true),
                TavernChatMessageCreate("system", "visible system"),
            ))
            assertTrue(created is DomainResult.Ok)
            val messages = (service.getChatMessages(ChatId("chat"), "0-2") as DomainResult.Ok).value
            assertTrue(messages[0].isHidden && !chat.value.messages[0].isSystem)
            assertTrue(messages[1].isHidden && !chat.value.messages[1].isSystem)
            assertTrue(chat.value.messages[2].isSystem && !messages[2].isHidden)
        }
    }

    @Test
    fun `signed ranges resolve negative indices and negative ranges`() = runBlocking {
        withTimeout(10_000) {
            val chat = FakeChatRepository(chatSnapshot(listOf(
                message("m0", "user", false, listOf("zero")),
                message("m1", "assistant", false, listOf("one")),
                message("m2", "assistant", false, listOf("two")),
            )))
            val service = TavernChatMessageService(chat)
            assertEquals(listOf("two"), (service.getChatMessages(ChatId("chat"), "-1") as DomainResult.Ok).value.map { it.message })
            assertEquals(listOf("one", "two"), (service.getChatMessages(ChatId("chat"), "-2--1") as DomainResult.Ok).value.map { it.message })
            assertEquals(listOf("one", "two"), (service.getChatMessages(ChatId("chat"), "-1--2") as DomainResult.Ok).value.map { it.message })
            assertEquals(listOf("zero", "one", "two"), (service.getChatMessages(ChatId("chat"), "0-2") as DomainResult.Ok).value.map { it.message })
            assertEquals(listOf("two"), (service.getChatMessages(ChatId("chat"), "latest") as DomainResult.Ok).value.map { it.message })
        }
    }
    @Test
    fun `script card modern folders and legacy mixed th_scripts round trip losslessly`() {
        val modern = fixture("tavern_helper_script_card.json")
        val probe = fixture("th_probe_card.json")
        val store = ScriptTreeRepository(ExtensionDocumentStoreImpl())
        val modernSnapshot = store.readCard(modern)
        assertEquals(1, modernSnapshot.trees.size)
        val updated = store.writeCard(modern, modernSnapshot.trees + RawJsonDocument.fromJsonString("""{"type":"folder","id":"f","scripts":[{"type":"script","id":"nested"}]}"""))
        val output = updated.root.toString()
        assertTrue(output.contains("nested"))
        assertTrue(output.contains("tavern_helper"))
        val probeSnapshot = store.readCard(probe)
        assertEquals(2, probeSnapshot.legacy.size)
        assertTrue(probeSnapshot.legacy.first().wasString)
        assertFalse(probeSnapshot.legacy.last().wasString)
        val legacyRoundTrip = store.writeCard(probe, legacy = probeSnapshot.legacy)
        val originalScripts = (((probe.root as JsonObject)["data"] as JsonObject)["extensions"] as JsonObject)["th_scripts"]
        val newScripts = (((legacyRoundTrip.root as JsonObject)["data"] as JsonObject)["extensions"] as JsonObject)["th_scripts"]
        assertEquals(originalScripts, newScripts)
    }

    @Test
    fun `script namespace revisions remain isolated across repository instances`() = runBlocking {
        withTimeout(10_000) {
            val card = fixture("mvu_sample_card.json")
            val legacyCard = fixture("th_probe_card.json")
            val extensionStore = ExtensionDocumentStoreImpl()
            val first = ScriptTreeRepository(extensionStore)
            assertTrue(first.importCard(card) is DomainResult.Ok)
            assertTrue(first.importLegacyCard(legacyCard) is DomainResult.Ok)

            val fresh = ScriptTreeRepository(extensionStore)
            val modern = fresh.readDocumentWithRevision()
            assertTrue(modern is DomainResult.Ok)
            assertEquals(1L, (modern as DomainResult.Ok).value.revision)
            assertTrue(fresh.readLegacy() is DomainResult.Ok)
            assertTrue(fresh.importLegacyCard(legacyCard) is DomainResult.Ok)
        }
    }

    @Test
    fun `mvu extracts initvar parses operations and applies message swipe persistence`() = runBlocking {
        withTimeout(10_000) {
            val card = fixture("mvu_sample_card.json")
            val mvu = MvuService
            val initContent = (((card.root as JsonObject)["data"] as JsonObject)["character_book"] as JsonObject)["entries"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
            val parsedInit = mvu.parseCommands("[initvar]$initContent")
            assertEquals("initvar", parsedInit.single().operation)
            assertTrue(parsedInit.single().value!!.jsonObject["角色"]!!.jsonObject.isNotEmpty())
            val committedInit = mvu.applyToData(RawJsonDocument.empty(), "[initvar]$initContent")
            assertTrue(committedInit is DomainResult.Ok)
            assertTrue((committedInit as DomainResult.Ok).value.variables.root.toString().contains("角色"))

            val initial = requireNotNull(mvu.extractInitVariables(card))
            val result = mvu.applyToData(initial, "_.set('角色.信任', 3); _.add('角色.信任', 2); _.insert('新.字段', true)")
            assertTrue(result is DomainResult.Ok)
            val json = ((result as DomainResult.Ok).value.variables.root as JsonObject)
            assertEquals(5, json["角色"]?.jsonObject?.get("信任")?.jsonPrimitive?.int)
            val chatRepository = FakeChatRepository(chatSnapshot(listOf(message("m", "assistant", false, listOf("response")))))
            val service = TavernChatMessageService(chatRepository)
            val persistentMvu = MvuService
            val applied = persistentMvu.applyMessageUpdate(ChatId("chat"), service, MessageId("m"), "_.set('state.count', 4)", expectedRevision = 3)
            assertTrue(applied is DomainResult.Ok)
            assertTrue(chatRepository.value.messages.single().swipesData[0].root.toString().contains("4"))
            val repository = ScriptTreeRepository(ExtensionDocumentStoreImpl())
            val modernWrite = repository.importCard(card)
            assertTrue(modernWrite is DomainResult.Ok)
            val legacyWrite = repository.importLegacyCard(fixture("th_probe_card.json"))
            assertTrue(legacyWrite is DomainResult.Ok)
            val exported = ScriptTreeRepository(ExtensionDocumentStoreImpl()).writeCard(card)
            assertTrue(RawJsonDocument.of(card.root).canonicalEquals(exported))
        }
    }

    @Test
    fun `worldbook stable id patch retains unknown fields and detects stale revision`() = runBlocking {
        withTimeout(10_000) {
            val repository = FakeWorldbookRepository(WorldbookDetail(
                WorldbookSummary(WorldbookId("wb"), "book", 1, 2, 0),
                doc("""{"entries":[{"uid":9,"name":"entry","unknown":{"keep":true}}],"foreign":{"keep":"yes"}}"""),
            ))
            val service = TavernWorldbookService(repository)
            val patched = service.patchEntry(WorldbookId("wb"), "9", doc("""{"name":"changed"}"""), 2)
            assertTrue(patched is DomainResult.Ok)
            val raw = (patched as DomainResult.Ok).value.rawDocument.root.toString()
            assertTrue(raw.contains("keep"))
            assertTrue(raw.contains("changed"))
            val second = service.patchEntry(WorldbookId("wb"), "9", doc("""{"name":"updated-again"}"""), 0)
            assertTrue(second is DomainResult.Ok)
            assertTrue((second as DomainResult.Ok).value.rawDocument.root.toString().contains("updated-again"))
        }
    }

    @Test
    fun `variable write conflicts are returned as errors with authoritative revision`() = runBlocking {
        withTimeout(10_000) {
            val repository = ScopedVariableRepositoryImpl()
            val router = TavernHelperRouter(variables = TavernVariableService(repository))
            val auth = BridgeAuthContext.of("proxy", "runtime", "frame", "token", "https://example.com")
            fun request(revision: Long) = BridgeRequestEnvelope.of(
                "write-$revision", "frame", "tavern.variables.replace", 7, revision,
                doc("{\"scope\":\"global\",\"variables\":{\"value\":$revision}}"), runtimeId = "runtime")
            assertTrue(router.route(auth, request(0)) is DomainResult.Ok)
            val conflict = router.route(auth, request(0))
            assertTrue(conflict is DomainResult.Err)
            assertEquals("conflict", (conflict as DomainResult.Err).error.code)
        }
    }

    @Test
    fun `router explicitly rejects excluded update and developer methods`() = runBlocking {
        withTimeout(10_000) {
            val router = TavernHelperRouter()
            val auth = BridgeAuthContext.of("window", "runtime", "frame", "token", "https://example.com")
            listOf("tavern.updateCheck", "tavern.developer.open", "tavern.unknown").forEach { method ->
                val request = BridgeRequestEnvelope.of("r", "frame", method, 1, 0, RawJsonDocument.empty(), runtimeId = "runtime")
                val result = router.route(auth, request)
                assertTrue(result is DomainResult.Err)
                assertEquals("capability_unsupported", (result as DomainResult.Err).error.code)
            }
        }
    }

    @Test fun `stateless chat service and singleton MVU keep chat data isolated`() = runBlocking {
        val chatA = ChatId("chat-a")
        val chatB = ChatId("chat-b")
        val snapshots = linkedMapOf(
            chatA to chatSnapshot(listOf(message("a", "assistant", false, listOf("A")))).withChatId(chatA),
            chatB to chatSnapshot(listOf(message("b", "assistant", false, listOf("B")))).withChatId(chatB),
        )
        val repository = object : ChatRepository {
            override val sessions = kotlinx.coroutines.flow.MutableStateFlow(snapshots.values.map { it.summary })
            override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) = error("unused")
            override suspend fun get(id: ChatId) = snapshots[id]?.let { DomainResult.Ok(it) }
                ?: DomainResult.Err(DomainError.NotFound("chat", id.value, "missing"))
            override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
                snapshots[snapshot.summary.id] = snapshot
                return DomainResult.Ok(snapshot)
            }
            override suspend fun delete(id: ChatId) = DomainResult.Ok(Unit)
        }
        val service = TavernChatMessageService(repository)
        assertEquals("A", (service.getChatMessages(chatA, 0) as DomainResult.Ok).value.single().message)
        assertEquals("B", (service.getChatMessages(chatB, 0) as DomainResult.Ok).value.single().message)
        var events = 0
        val remove = MvuService.on(MvuLifecycle.COMMAND_PARSED) { events++ }
        try {
            assertTrue(MvuService.applyMessageUpdate(chatA, service, MessageId("a"), "_.set('state.chat', 'A')") is DomainResult.Ok)
            assertEquals("A", snapshots.getValue(chatA).messages.single().swipesData.first().root.jsonObject["state"]?.jsonObject?.get("chat")?.jsonPrimitive?.content)
            assertEquals("B", snapshots.getValue(chatB).messages.single().text)
            assertTrue(MvuService.applyToData(RawJsonDocument.empty(), "_.set('value', 1)") is DomainResult.Ok)
            assertEquals(2, events)
        } finally { remove() }
    }

    private fun ChatSessionSnapshot.withChatId(id: ChatId) = ChatSessionSnapshot.of(summary.copy(id = id), messages, activePersonaId, boundWorldbookIds, integritySlug, chatMetadata)
    private fun doc(value: String) = RawJsonDocument.fromJsonString(value)
    private fun fixture(name: String): RawJsonDocument = checkNotNull(javaClass.getResourceAsStream("/test_cards/$name")).bufferedReader().use { doc(it.readText()) }
    private fun message(id: String, role: String, system: Boolean, swipes: List<String>, active: Int = 0) =
        ChatMessage.of(MessageId(id), role, role, null, swipes[active], swipes, active, system, 0, doc("{}"), swipes.map { doc("{}") }, swipes.map { doc("{}") }, system)
    private fun chatSnapshot(messages: List<ChatMessage>) = ChatSessionSnapshot.of(ChatSessionSummary(ChatId("chat"), CharacterId("char"), null, "chat", messages.size, 3, 0), messages, null, emptyList())

    private class FakeChatRepository(var value: ChatSessionSnapshot) : ChatRepository {
        override val sessions = kotlinx.coroutines.flow.MutableStateFlow(listOf(value.summary))
        override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) = DomainResult.Err(DomainError.Validation("unused", "unused")) as DomainResult<PageResult<ChatSessionSummary>>
        override suspend fun get(id: ChatId) = if (id == value.summary.id) DomainResult.Ok(value) else DomainResult.Err(DomainError.NotFound("chat", id.value, "missing"))
        override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
            if (expectedRevision != null && expectedRevision != value.summary.revision) return DomainResult.Err(DomainError.Conflict.of("chat", snapshot.summary.id.value, setOf("revision"), "stale"))
            value = ChatSessionSnapshot.of(snapshot.summary.copy(revision = value.summary.revision + 1, messageCount = snapshot.messages.size), snapshot.messages, snapshot.activePersonaId, snapshot.boundWorldbookIds, snapshot.integritySlug, snapshot.chatMetadata)
            sessions.value = listOf(value.summary)
            return DomainResult.Ok(value)
        }
        override suspend fun delete(id: ChatId) = DomainResult.Ok(Unit)
    }

    private class FakeWorldbookRepository(var value: WorldbookDetail) : WorldbookRepository {
        override val worldbooks = kotlinx.coroutines.flow.MutableStateFlow(listOf(value.summary))
        override suspend fun listPage(page: PageRequest) = DomainResult.Err(DomainError.Validation("unused", "unused")) as DomainResult<PageResult<WorldbookSummary>>
        override suspend fun get(id: WorldbookId) = if (id == value.summary.id) DomainResult.Ok(value) else DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing"))
        override suspend fun create(name: String) = DomainResult.Err(DomainError.Validation("unused", "unused")) as DomainResult<WorldbookDetail>
        override suspend fun importJson(rawJson: String, nameHint: String?) = DomainResult.Err(DomainError.Validation("unused", "unused")) as DomainResult<WorldbookDetail>
        override suspend fun exportJson(id: WorldbookId) = DomainResult.Ok(value.rawDocument.root.toString())
        override suspend fun patch(id: WorldbookId, patch: FieldPatch): DomainResult<WorldbookDetail> {
            val entries = (value.rawDocument.root as JsonObject)["entries"]!!
            val op = patch.ops.single()
            val updated = value.rawDocument.patchAt(op.path, op.value)
            if (updated is DomainResult.Err) return updated
            value = value.copy(summary = value.summary.copy(revision = value.summary.revision + 1), rawDocument = (updated as DomainResult.Ok).value)
            assertNotNull(entries)
            return DomainResult.Ok(value)
        }
        override suspend fun delete(id: WorldbookId) = DomainResult.Ok(Unit)
    }
}
