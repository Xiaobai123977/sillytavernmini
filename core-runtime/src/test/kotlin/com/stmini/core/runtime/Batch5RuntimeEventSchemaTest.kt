package com.stmini.core.runtime

import com.stmini.core.model.*
import com.stmini.core.runtime.tavernhelper.MvuLifecycle
import com.stmini.core.runtime.tavernhelper.MvuService
import com.stmini.core.runtime.tavernhelper.MvuSwipeDeletion
import com.stmini.core.runtime.tavernhelper.TavernVariableScope
import com.stmini.core.runtime.tavernhelper.TavernVariableService
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class MemoryRuntimePersistence : RuntimeStatePersistencePort {
    val values = linkedMapOf<String, ByteArray>()
    override suspend fun load(key: String): ByteArray? = values[key]?.copyOf()
    override suspend fun save(key: String, bytes: ByteArray) { values[key] = bytes.copyOf() }
    override suspend fun delete(key: String) { values.remove(key) }
}

private class Batch5ChatRepository(var snapshot: ChatSessionSnapshot) : ChatRepository {
    private val _sessions = MutableStateFlow(listOf(snapshot.summary))
    override val sessions: StateFlow<List<ChatSessionSummary>> = _sessions.asStateFlow()
    override suspend fun listPage(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) = DomainResult.Ok(PageResult.of(_sessions.value, null, _sessions.value.size))
    override suspend fun get(id: ChatId) = if (id == snapshot.summary.id) DomainResult.Ok(snapshot) else DomainResult.Err(DomainError.NotFound("chat", id.value, "missing"))
    override suspend fun save(snapshot: ChatSessionSnapshot, expectedRevision: Long?, forceOverwrite: Boolean): DomainResult<ChatSessionSnapshot> {
        val previous = this.snapshot.summary.revision
        this.snapshot = ChatSessionSnapshot.of(snapshot.summary.copy(revision = previous + 1, messageCount = snapshot.messages.size), snapshot.messages, snapshot.activePersonaId, snapshot.boundWorldbookIds, snapshot.integritySlug, snapshot.chatMetadata)
        _sessions.value = listOf(this.snapshot.summary)
        return DomainResult.Ok(this.snapshot)
    }
    override suspend fun delete(id: ChatId) = DomainResult.Ok(Unit)
}

class Batch5RuntimeEventSchemaTest {
    private fun doc(value: String) = RawJsonDocument.fromJsonString(value)

    @Test
    fun `variable schema persists across stores validates saves and fills defaults`() = runBlocking {
        withTimeout(10_000) {
            val persistence = MemoryRuntimePersistence()
            val events = mutableListOf<TavernEvent>()
            val chats = Batch5ChatRepository(ChatSessionSnapshot.of(ChatSessionSummary(ChatId("chat"), CharacterId("char"), null, "chat", 1, 1, 0), emptyList(), null, emptyList()))
            val service = TavernVariableService(ScopedVariableRepositoryImpl(persistence), chats, ExtensionDocumentStoreImpl(persistence)) { events += it }
            val schema = doc("""
                {
                  "type": "object",
                  "required": ["name"],
                  "properties": {
                    "name": {"type": "string", "minLength": 2},
                    "level": {"type": "integer", "default": 1, "minimum": 0},
                    "nested": {"type": "object", "properties": {"flag": {"type": "boolean", "default": true}}}
                  },
                  "additionalProperties": false
                }
            """.trimIndent())
            val registered = service.registerVariableSchema(TavernVariableScope.Global, schema)
            assertTrue(registered is DomainResult.Ok)
            assertEquals(1L, (registered as DomainResult.Ok).value.revision)

            // A fresh store/service instance loads the persisted schema from the same persistence port.
            val reloaded = TavernVariableService(ScopedVariableRepositoryImpl(persistence), chats, ExtensionDocumentStoreImpl(persistence))
            val loaded = reloaded.getVariableSchema(TavernVariableScope.Global)
            assertTrue(loaded is DomainResult.Ok)
            assertNotNull((loaded as DomainResult.Ok).value)
            assertTrue(loaded.value!!.root.toString().contains("required"))

            // Invalid save is rejected and leaves authoritative variables untouched.
            val rejected = service.replaceVariables(TavernVariableScope.Global, 3, 0, doc("""{"level":"high","extra":true}"""), validateSchema = true)
            assertTrue(rejected is DomainResult.Err)
            assertEquals("variable_schema_violation", (rejected as DomainResult.Err).error.code)
            val afterReject = service.getVariables(TavernVariableScope.Global, 3)
            assertTrue(afterReject is DomainResult.Ok)
            assertEquals(JsonObject(emptyMap()), (afterReject as DomainResult.Ok).value.root)

            // Valid save applies nested defaults before committing.
            val committed = service.replaceVariables(TavernVariableScope.Global, 3, 0, doc("""{"name":"Ada","nested":{}}"""), validateSchema = true)
            assertTrue(committed is DomainResult.Ok && committed.value is VariableCommitResult.Committed)
            val saved = (service.getVariables(TavernVariableScope.Global, 3) as DomainResult.Ok).value.root
            assertTrue(saved.toString().contains("\"level\":1"))
            assertTrue(saved.toString().contains("\"flag\":true"))
            assertTrue(events.any { it.type == TavernEventType.VARIABLE_UPDATED })

            // insertOrAssignVariants validates the merged object too.
            val mergedInvalid = service.insertOrAssignVariables(TavernVariableScope.Global, 3, 1, doc("""{"name":"x"}"""), validateSchema = true)
            assertTrue(mergedInvalid is DomainResult.Err)
            val mergedValid = service.insertOrAssignVariables(TavernVariableScope.Global, 3, 1, doc("""{"level":5}"""), validateSchema = true)
            assertTrue(mergedValid is DomainResult.Ok && mergedValid.value is VariableCommitResult.Committed)
            val mergedData = (service.getVariables(TavernVariableScope.Global, 3) as DomainResult.Ok).value.root
            assertTrue(mergedData.toString().contains("\"level\":5"))
            assertTrue(mergedData.toString().contains("\"name\":\"Ada\""))

            // Scope-specific rules stay isolated across presets/characters/chats/messages.
            val preset1Schema = doc("""{"type":"object","required":["a"],"properties":{"a":{"type":"string"}}}""")
            val preset2Schema = doc("""{"type":"object","required":["b"],"properties":{"b":{"type":"string"}}}""")
            assertTrue(service.registerVariableSchema(TavernVariableScope.Preset(PresetId("p1")), preset1Schema) is DomainResult.Ok)
            assertTrue(service.registerVariableSchema(TavernVariableScope.Preset(PresetId("p2")), preset2Schema) is DomainResult.Ok)
            assertTrue(service.replaceVariables(TavernVariableScope.Preset(PresetId("p1")), 3, 0, doc("""{"a":"ok"}"""), validateSchema = true) is DomainResult.Ok)
            assertTrue(service.replaceVariables(TavernVariableScope.Preset(PresetId("p1")), 3, 0, doc("""{"b":"wrong"}"""), validateSchema = true) is DomainResult.Err)
            assertTrue(service.replaceVariables(TavernVariableScope.Preset(PresetId("p2")), 3, 0, doc("""{"b":"ok"}"""), validateSchema = true) is DomainResult.Ok)
            assertTrue(service.registerVariableSchema(TavernVariableScope.Character(CharacterId("char")), doc("""{"type":"object","required":["c"]}""")) is DomainResult.Ok)
            assertTrue(service.replaceVariables(TavernVariableScope.Character(CharacterId("char")), 3, 0, doc("""{}"""), validateSchema = true) is DomainResult.Err)
            assertTrue(service.registerVariableSchema(TavernVariableScope.Chat(ChatId("chat")), doc("""{"type":"object","required":["d"]}""")) is DomainResult.Ok)
            assertTrue(service.replaceVariables(TavernVariableScope.Chat(ChatId("chat")), 3, 0, doc("""{}"""), validateSchema = true) is DomainResult.Err)

            val messageKey = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = ChatId("chat"), messageId = MessageId("m"), swipeId = "0")
            assertTrue(service.registerVariableSchema(messageKey, doc("""{"type":"object","required":["hp"],"properties":{"hp":{"type":"integer","default":10}}}""")) is DomainResult.Ok)
            assertTrue(service.replaceVariables(messageKey, 3, 0, doc("""{"hp":"bad"}"""), validateSchema = true) is DomainResult.Err)
            val msgCommitted = service.replaceVariables(messageKey, 3, 0, doc("""{}"""), validateSchema = true)
            assertTrue(msgCommitted is DomainResult.Ok && msgCommitted.value is VariableCommitResult.Committed)
            val msgData = (service.getVariables(messageKey, 3) as DomainResult.Ok).value.root
            assertTrue(msgData.toString().contains("\"hp\":10"))

            val validation = service.validateAgainstSchema(messageKey, doc("""{"hp":"bad"}"""))
            assertTrue(!validation.valid)
            assertEquals("type_mismatch", validation.issues.first().code)

            assertTrue((service.removeVariableSchema(TavernVariableScope.Global) as DomainResult.Ok).value)
            assertNull((service.getVariableSchema(TavernVariableScope.Global) as DomainResult.Ok).value)
        }
    }

    @Test
    fun `swipe deletion clears slot and shifts later message variable indexes`() = runBlocking {
        withTimeout(10_000) {
            val service = TavernVariableService(ScopedVariableRepositoryImpl())
            val chatId = ChatId("chat-swipe")
            val messageId = MessageId("message-swipe")
            fun key(index: Int) = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = chatId, messageId = messageId, swipeId = index.toString())
            for (index in 0..2) {
                val written = service.replaceVariables(key(index), 4, 0, doc("""{"slot":$index}"""))
                assertTrue(written is DomainResult.Ok && written.value is VariableCommitResult.Committed)
            }
            val synced = service.syncSwipeDeletion(chatId, messageId, 0, 3, scopeEpoch = 4)
            assertTrue(synced is DomainResult.Ok)
            assertTrue((synced as DomainResult.Ok).value >= 2)
            val slot0 = (service.getVariables(key(0), 4) as DomainResult.Ok).value.root
            val slot1 = (service.getVariables(key(1), 4) as DomainResult.Ok).value.root
            val slot2 = (service.getVariables(key(2), 4) as DomainResult.Ok).value.root
            assertTrue(slot0.toString().contains("\"slot\":1"))
            assertTrue(slot1.toString().contains("\"slot\":2"))
            assertEquals(JsonObject(emptyMap()), slot2)

            // Middle deletion keeps the earlier slot and shifts only later slots.
            val chat2 = ChatId("chat-swipe-2")
            val message2 = MessageId("message-swipe-2")
            fun key2(index: Int) = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = chat2, messageId = message2, swipeId = index.toString())
            for (index in 0..2) assertTrue(service.replaceVariables(key2(index), 5, 0, doc("""{"slot":$index}""")) is DomainResult.Ok)
            assertTrue(service.syncSwipeDeletion(chat2, message2, 1, 3, scopeEpoch = 5) is DomainResult.Ok)
            assertTrue((service.getVariables(key2(0), 5) as DomainResult.Ok).value.root.toString().contains("\"slot\":0"))
            assertTrue((service.getVariables(key2(1), 5) as DomainResult.Ok).value.root.toString().contains("\"slot\":2"))
            assertEquals(JsonObject(emptyMap()), (service.getVariables(key2(2), 5) as DomainResult.Ok).value.root)

            // Last swipe deletion only clears that slot; invalid indexes are rejected.
            val chat3 = ChatId("chat-swipe-3")
            val message3 = MessageId("message-swipe-3")
            fun key3(index: Int) = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = chat3, messageId = message3, swipeId = index.toString())
            assertTrue(service.replaceVariables(key3(0), 6, 0, doc("""{"slot":0}""")) is DomainResult.Ok)
            assertTrue(service.replaceVariables(key3(1), 6, 0, doc("""{"slot":1}""")) is DomainResult.Ok)
            assertTrue(service.syncSwipeDeletion(chat3, message3, 1, 2, scopeEpoch = 6) is DomainResult.Ok)
            assertTrue((service.getVariables(key3(0), 6) as DomainResult.Ok).value.root.toString().contains("\"slot\":0"))
            assertEquals(JsonObject(emptyMap()), (service.getVariables(key3(1), 6) as DomainResult.Ok).value.root)
            assertTrue(service.syncSwipeDeletion(chat3, message3, 5, 2) is DomainResult.Err)
            assertTrue(service.syncSwipeDeletion(chat3, message3, -1, 2) is DomainResult.Err)
        }
    }

    @Test
    fun `mvu swipe deletion hook notifies listeners and validates index`() = runBlocking {
        withTimeout(10_000) {
            val received = mutableListOf<Any>()
            val off = MvuService.on(MvuLifecycle.SWIPE_DELETED) { received += it }
            try {
                val result = MvuService.onSwipeDeleted(ChatId("chat"), MessageId("m"), 1, 3)
                assertTrue(result is DomainResult.Ok)
                assertEquals(2, (result as DomainResult.Ok).value)
                val deletion = received.single() as MvuSwipeDeletion
                assertEquals(1, deletion.swipeIndex)
                assertEquals(3, deletion.previousSwipeCount)
                assertEquals(2, deletion.remainingSwipeCount)
                assertTrue(MvuService.onSwipeDeleted(ChatId("chat"), MessageId("m"), 3, 3) is DomainResult.Err)
                assertEquals(1, received.size)
            } finally {
                off()
            }
        }
    }

    @Test
    fun `context bridge filters events by chat queues before ready and isolates snapshots`() = runBlocking {
        withTimeout(10_000) {
            val delivered = mutableListOf<Pair<String, XiaobaiContextBridge.ContextEvent>>()
            val bridge = XiaobaiContextBridge(maxPendingPerFrame = 2) { frameId, event -> delivered += frameId to event }
            bridge.registerFrame("a", 9, chatId = ChatId("chat-a"))
            bridge.registerFrame("b", 9, chatId = ChatId("chat-b"))
            bridge.registerFrame("host", 9)

            // Event for chat-a is queued only for the chat-a frame; chat-agnostic event only for unbound frames.
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_SENT, ChatId("chat-a"), mapOf("messageId" to "m1"))))
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_RECEIVED, ChatId("chat-b"), mapOf("messageId" to "m2"))))
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.CHAT_CHANGED, null, mapOf("reason" to "global"))))
            assertEquals(1, bridge.pendingCount("a", 9))
            assertEquals(1, bridge.pendingCount("b", 9))
            assertEquals(1, bridge.pendingCount("host", 9))
            assertTrue(delivered.isEmpty())

            // Bounded queue: overflow drops the oldest pending event.
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_UPDATED, ChatId("chat-a"), mapOf("messageId" to "m3"))))
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_DELETED, ChatId("chat-a"), mapOf("messageId" to "m4"))))
            assertEquals(2, bridge.pendingCount("a", 9))
            assertEquals(0, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_SENT, ChatId("chat-c"))))

            // Ready drains only this frame's chat events in order.
            assertEquals(2, bridge.markReady("a", 9))
            assertEquals(listOf("a", "a"), delivered.map { it.first })
            assertEquals(listOf(TavernEventType.MESSAGE_UPDATED, TavernEventType.MESSAGE_DELETED), delivered.map { it.second.name })
            assertTrue(delivered[0].second.sequence < delivered[1].second.sequence)
            assertEquals(1, bridge.markReady("b", 9))
            assertEquals(TavernEventType.MESSAGE_RECEIVED, delivered.last().second.name)
            assertEquals("b", delivered.last().first)
            assertEquals(1, bridge.markReady("host", 9))
            assertEquals(TavernEventType.CHAT_CHANGED, delivered.last().second.name)

            // Realtime getContext snapshot isolation.
            val snapA = TavernContextSnapshot.of(chatId = "chat-a", characterId = "char-a", name1 = "You", name2 = "Ada", model = "model-a")
            val snapB = TavernContextSnapshot.of(chatId = "chat-b", characterId = "char-b", name1 = "You", name2 = "Bob", model = "model-b")
            bridge.updateContext(snapA, 9)
            bridge.updateContext(snapB, 9)
            assertEquals("chat-a", bridge.contextSnapshot("a", 9)?.chatId)
            assertEquals("chat-b", bridge.contextSnapshot("b", 9)?.chatId)
            assertNull(bridge.contextSnapshot("a", 9, "chat-b"))
            assertNull(bridge.contextSnapshot("b", 9, "chat-a"))
            assertEquals("model-a", bridge.contextJson("a", 9)?.get("model")?.jsonPrimitive?.content)
            assertEquals("Ada", bridge.contextJson("a", 9)?.get("name2")?.jsonPrimitive?.content)
            // A frame from another epoch cannot observe snapshots of epoch 9.
            assertNull(bridge.contextSnapshot("a", 10))
            bridge.revokeEpoch(9)
            assertNull(bridge.contextSnapshot("a", 9))
            assertTrue(TavernEventType.ALL.all { it in XiaobaiContextBridge.EVENT_NAMES })
        }
    }

    @Test
    fun `webview bridge dispatch and context snapshot enforce frame chat binding`() = runBlocking {
        withTimeout(10_000) {
            val origin = "https://appassets.androidplatform.net"
            val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl())
            val context = XiaobaiContextBridge(maxPendingPerFrame = 8) { _, _ -> }
            bridge.attachContextBridge(context)
            val frameA = (bridge.registerFrame(FrameRegistration.of("frame-a", FrameKind.MESSAGE_FRAME, origin, 5, chatId = ChatId("chat-a"))) as DomainResult.Ok).value
            val frameB = (bridge.registerFrame(FrameRegistration.of("frame-b", FrameKind.MESSAGE_FRAME, origin, 5, chatId = ChatId("chat-b"))) as DomainResult.Ok).value
            assertEquals(ChatId("chat-a"), bridge.frameRegistration("frame-a")?.chatId)
            assertEquals("frame-a", frameA.frameId)
            context.registerFrame("frame-a", 5, chatId = ChatId("chat-a"))
            context.registerFrame("frame-b", 5, chatId = ChatId("chat-b"))

            assertEquals(listOf("frame-a"), bridge.activeFrameIdsForChat(ChatId("chat-a")))
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_SENT, ChatId("chat-a"), mapOf("messageId" to "m1"))))
            assertEquals(1, context.pendingCount("frame-a", 5))
            assertEquals(0, context.pendingCount("frame-b", 5))
            assertEquals(1, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_RECEIVED, ChatId("chat-b"))))
            assertEquals(1, context.pendingCount("frame-b", 5))
            assertEquals(0, bridge.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_SENT, ChatId("chat-unknown"))))

            val snapA = TavernContextSnapshot.of(chatId = "chat-a", name2 = "Ada", model = "model-a")
            val snapB = TavernContextSnapshot.of(chatId = "chat-b", name2 = "Bob", model = "model-b")
            context.updateContext(snapA, 5)
            context.updateContext(snapB, 5)
            assertEquals("chat-a", bridge.contextSnapshot("frame-a")?.chatId)
            assertEquals("chat-b", bridge.contextSnapshot("frame-b")?.chatId)
            assertNull(bridge.contextSnapshot("frame-a", requestedChatId = "chat-b"))
            assertNull(bridge.contextSnapshot("frame-b", requestedChatId = "chat-a"))
            assertEquals("Ada", bridge.contextJson("frame-a")?.get("name2")?.jsonPrimitive?.content)
            assertTrue(frameB.scopeEpoch == 5L)
        }
    }
}
