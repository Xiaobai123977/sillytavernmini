package com.stmini.core.engine.image

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ImageGenFacadeTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1234L }
    private class StubIds : IdGenerator {
        private var n = 0
        override fun nextId(prefix: String) = "$prefix-${++n}"
        override fun nextToken(bytes: Int) = "tok"
    }
    private class InMemoryMedia : MediaAttachmentStore {
        val data = linkedMapOf<String, ByteArray>()
        override suspend fun put(attachmentId: String, bytes: ByteArray): DomainResult<Unit> { data[attachmentId] = bytes; return DomainResult.Ok(Unit) }
        override suspend fun get(attachmentId: String): DomainResult<ByteArray?> = DomainResult.Ok(data[attachmentId])
        override suspend fun delete(attachmentId: String): DomainResult<Unit> { data.remove(attachmentId); return DomainResult.Ok(Unit) }
    }
    private class InMemoryImageRepo : ImageGenRepository {
        override val config = MutableStateFlow(ImageGenConfig(autoPlanOnReply = true, autoGenerateImages = false, naiPlans = listOf(NaiPlan("p1", "Main", "official"))))
        override val globalAppearances = MutableStateFlow<List<CharAppearanceEntry>>(emptyList())
        override val floorImages = MutableStateFlow<Map<ChatId, List<FloorImageRecord>>>(emptyMap())
        val chatApps = linkedMapOf<ChatId, List<CharAppearanceEntry>>()
        override suspend fun saveConfig(config: ImageGenConfig): DomainResult<Unit> { this.config.value = config; return DomainResult.Ok(Unit) }
        override suspend fun saveGlobalAppearances(entries: List<CharAppearanceEntry>): DomainResult<Unit> { globalAppearances.value = entries; return DomainResult.Ok(Unit) }
        override suspend fun saveChatAppearances(chatId: ChatId, entries: List<CharAppearanceEntry>): DomainResult<Unit> { chatApps[chatId] = entries; return DomainResult.Ok(Unit) }
        override suspend fun chatAppearances(chatId: ChatId): List<CharAppearanceEntry> = chatApps[chatId].orEmpty()
        override suspend fun saveFloorImages(chatId: ChatId, records: List<FloorImageRecord>): DomainResult<Unit> {
            floorImages.value = LinkedHashMap(floorImages.value).apply { if (records.isEmpty()) remove(chatId) else put(chatId, records) }
            return DomainResult.Ok(Unit)
        }
        override suspend fun deleteChat(chatId: ChatId): DomainResult<Unit> {
            chatApps.remove(chatId)
            floorImages.value = LinkedHashMap(floorImages.value).apply { remove(chatId) }
            return DomainResult.Ok(Unit)
        }
    }
    private class StubResolver : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> {
            val target = ResolvedExecutionTarget.of(PoolEntryId("e1"), ProviderId("p1"), ProviderKind.OPENAI_COMPATIBLE, "https://example.test", OpenAiWireMode.CHAT_COMPLETIONS, "gpt-4o", emptyMap(), emptySet(), SecretMaterial.of("k"), SamplingConfig.of())
            return DomainResult.Ok(GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig()))
        }
    }
    private class StubLlm(private val responses: ArrayDeque<String>) : LlmClient {
        override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
            emit(LlmStreamEvent.TextDelta(responses.removeFirst()))
            emit(LlmStreamEvent.Completed(ProviderId("p1"), PoolEntryId("e1"), "gpt-4o", "stop", null))
        }
        override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
        override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }

    @Test fun `plans updates appearances respects locked globals generates edits rewrites cancels and cleans chat`() = runBlocking {
        val repo = InMemoryImageRepo()
        val media = InMemoryMedia()
        val gate = CompletableDeferred<Unit>()
        var blockNext = false
        val generatedPrompts = mutableListOf<String>()
        val client = object : ImageGenClient {
            override suspend fun generate(request: ImageGenRequest): DomainResult<GeneratedImage> {
                generatedPrompts += request.prompt
                if (blockNext) {
                    blockNext = false
                    gate.await()
                }
                return DomainResult.Ok(GeneratedImage(byteArrayOf(1, 2, 3, 4), "image/png", request.seed))
            }
            override suspend fun encodeVibe(endpoint: NaiEndpoint, model: String, image: ByteArray) = DomainResult.Ok("vibe")
            override suspend fun comfyObjectInfo(server: ComfyServer) = DomainResult.Ok("{}")
        }
        val llm = StubLlm(ArrayDeque(listOf(
            """<think>plan</think>```json
            {"images":[{"tag":"@Alice, @Bob, rooftop sunset","size":"landscape"}],"changes":[{"name":"Alice","fields":{"hair":"pink hair"}},{"name":"Bob","new":true,"fields":{"hair":"short black hair","eyes":"amber eyes"}}]}
            ```""",
            """{"images":[{"tag":"@Bob, neon rain alley"}]}""",
        )))
        repo.saveGlobalAppearances(listOf(CharAppearanceEntry("g1", "Alice", "global", hair = "long silver hair", eyes = "red eyes", locked = true)))
        val facade = ImageGenFacadeImpl(repo, client, StubResolver(), llm, media, StubClock, StubIds(), randomSeed = { 42L })
        val chatId = ChatId("c1")

        val planned = (facade.plan(chatId, MessageId("m1"), "Alice and Bob met on the rooftop.") as DomainResult.Ok).value
        assertEquals(1, planned.size)
        assertEquals(ImageOrientation.LANDSCAPE, planned.single().orientation)
        assertTrue(planned.single().prompt.contains("long silver hair"))
        assertTrue(planned.single().prompt.contains("short black hair"))
        assertEquals("long silver hair", repo.globalAppearances.value.single().hair)
        assertEquals(1, repo.chatAppearances(chatId).size)
        val bob = repo.chatAppearances(chatId).single()
        assertEquals("short black hair", bob.hair)

        // Edit Bob then rollback to previous state
        repo.saveChatAppearances(chatId, listOf(bob.copy(hair = "dyed blue hair", history = bob.history + CharAppearanceChange(2000L, "ai", mapOf("hair" to "short black hair"), mapOf("hair" to "dyed blue hair")))))
        val rolled = (facade.rollbackAppearance(chatId, bob.id, 1) as DomainResult.Ok).value
        assertEquals("short black hair", rolled.hair)

        // Generate, editAndRegenerate, rewritePrompt
        val ready = (facade.generate(planned.single().id) as DomainResult.Ok).value
        assertEquals(ImageRecordStatus.READY, ready.status)
        assertNotNull(ready.mediaId)
        assertTrue(media.data.containsKey(ready.mediaId))

        val edited = (facade.editAndRegenerate(ready.id, "manual edited prompt") as DomainResult.Ok).value
        assertEquals("manual edited prompt", edited.prompt)
        assertEquals(1, media.data.size)

        val rewritten = (facade.rewritePrompt(ready.id) as DomainResult.Ok).value
        assertTrue(rewritten.prompt.contains("short black hair"))
        assertTrue(rewritten.prompt.contains("neon rain alley"))

        // Cancellation
        blockNext = true
        val cancelledError = CompletableDeferred<Throwable?>()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()).async {
            try {
                facade.regenerate(ready.id)
                cancelledError.complete(null)
            } catch (e: CancellationException) {
                cancelledError.complete(e)
                throw e
            }
        }
        while (repo.floorImages.value[chatId]?.single()?.status != ImageRecordStatus.GENERATING) kotlinx.coroutines.yield()
        assertTrue(facade.cancel(ready.id) is DomainResult.Ok)
        job.join()
        assertTrue(cancelledError.await() is CancellationException)
        assertEquals(ImageRecordStatus.CANCELLED, repo.floorImages.value[chatId]?.single()?.status)

        // Chat deletion cleans appearances, floor images, and media attachments
        assertTrue(facade.deleteChat(chatId) is DomainResult.Ok)
        assertTrue(media.data.isEmpty())
        assertTrue(repo.chatAppearances(chatId).isEmpty())
        assertNull(repo.floorImages.value[chatId])
    }

    @Test fun `plan records swipeIndex and deleteFloorImage removes only targeted record`() = runBlocking {
        val repo = InMemoryImageRepo()
        val media = InMemoryMedia()
        val client = object : ImageGenClient {
            override suspend fun generate(request: ImageGenRequest) = DomainResult.Ok(GeneratedImage(byteArrayOf(9, 8, 7), "image/png", 11L))
            override suspend fun encodeVibe(endpoint: NaiEndpoint, model: String, image: ByteArray) = DomainResult.Ok("v")
            override suspend fun comfyObjectInfo(server: ComfyServer) = DomainResult.Ok("{}")
        }
        val llm = StubLlm(ArrayDeque(listOf(
            """{"images":[{"tag":"sunset beach"}]}""",
            """{"images":[{"tag":"rainy street"}]}""",
        )))
        val facade = ImageGenFacadeImpl(repo, client, StubResolver(), llm, media, StubClock, StubIds(), randomSeed = { 7L })
        val chatId = ChatId("c-swipe")
        val r0 = (facade.plan(chatId, MessageId("m1"), "beach", manual = true, swipeIndex = 0) as DomainResult.Ok).value.single()
        val r1 = (facade.plan(chatId, MessageId("m1"), "street", manual = true, swipeIndex = 2) as DomainResult.Ok).value.single()
        assertEquals(0, r0.swipeIndex)
        assertEquals(2, r1.swipeIndex)
        val gen0 = (facade.generate(r0.id) as DomainResult.Ok).value
        val gen1 = (facade.generate(r1.id) as DomainResult.Ok).value
        assertEquals(2, media.data.size)

        assertTrue(facade.deleteFloorImage(chatId, gen0.id) is DomainResult.Ok)
        val remaining = repo.floorImages.value[chatId].orEmpty()
        assertEquals(1, remaining.size)
        assertEquals(gen1.id, remaining.single().id)
        assertFalse(media.data.containsKey(gen0.mediaId))
        assertTrue(media.data.containsKey(gen1.mediaId))
    }
}
