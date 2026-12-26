package com.stmini.core.engine.image

import com.stmini.core.model.*
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BaiBaiImageBatch10Test {
    private object FixedClock : Clock { override fun nowEpochMs() = 99L }
    private class SeqIds : IdGenerator {
        private var n = 0
        override fun nextId(prefix: String) = "$prefix-${++n}"
        override fun nextToken(bytes: Int) = "token"
    }
    private class MemMedia : MediaAttachmentStore {
        val store = linkedMapOf<String, ByteArray>()
        override suspend fun put(attachmentId: String, bytes: ByteArray) = DomainResult.Ok(Unit).also { store[attachmentId] = bytes }
        override suspend fun get(attachmentId: String) = DomainResult.Ok(store[attachmentId])
        override suspend fun delete(attachmentId: String) = DomainResult.Ok(Unit).also { store.remove(attachmentId) }
    }
    private class MemRepo : ImageGenRepository {
        override val config = MutableStateFlow(ImageGenConfig(autoPlanOnReply = true, naiPlans = listOf(NaiPlan("p", "p", "e"))))
        override val globalAppearances = MutableStateFlow<List<CharAppearanceEntry>>(emptyList())
        override val floorImages = MutableStateFlow<Map<ChatId, List<FloorImageRecord>>>(emptyMap())
        val chatApps = mutableMapOf<ChatId, List<CharAppearanceEntry>>()
        override suspend fun saveConfig(config: ImageGenConfig): DomainResult<Unit> { this.config.value = config; return DomainResult.Ok(Unit) }
        override suspend fun saveGlobalAppearances(entries: List<CharAppearanceEntry>): DomainResult<Unit> { globalAppearances.value = entries; return DomainResult.Ok(Unit) }
        override suspend fun saveChatAppearances(chatId: ChatId, entries: List<CharAppearanceEntry>): DomainResult<Unit> { chatApps[chatId] = entries; return DomainResult.Ok(Unit) }
        override suspend fun chatAppearances(chatId: ChatId): List<CharAppearanceEntry> = chatApps[chatId].orEmpty()
        override suspend fun saveFloorImages(chatId: ChatId, records: List<FloorImageRecord>): DomainResult<Unit> {
            floorImages.value = floorImages.value.toMutableMap().apply { put(chatId, records) }
            return DomainResult.Ok(Unit)
        }
        override suspend fun deleteChat(chatId: ChatId): DomainResult<Unit> { floorImages.value = floorImages.value - chatId; return DomainResult.Ok(Unit) }
    }
    private class StubResolver : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> {
            val t = ResolvedExecutionTarget.of(PoolEntryId("e1"), ProviderId("p1"), ProviderKind.OPENAI_COMPATIBLE, "https://x.test", OpenAiWireMode.CHAT_COMPLETIONS, "m", emptyMap(), emptySet(), SecretMaterial.of("k"), SamplingConfig.of())
            return DomainResult.Ok(GenerationPlan.of(PlanStatus.READY, listOf(t), AiRoutingConfig()))
        }
    }
    private class CapturingLlm(private val responses: ArrayDeque<String>) : LlmClient {
        val userPrompts = mutableListOf<String>()
        override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
            userPrompts += request.messages.lastOrNull()?.content.orEmpty()
            emit(LlmStreamEvent.TextDelta(responses.removeFirst()))
            emit(LlmStreamEvent.Completed(ProviderId("p1"), PoolEntryId("e1"), "m", "stop", null))
        }
        override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
        override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }
    private val noopClient = object : ImageGenClient {
        override suspend fun generate(request: ImageGenRequest) = DomainResult.Ok(GeneratedImage(byteArrayOf(9, 9), "image/png", request.seed))
        override suspend fun encodeVibe(endpoint: NaiEndpoint, model: String, image: ByteArray) = DomainResult.Ok("")
        override suspend fun comfyObjectInfo(server: ComfyServer) = DomainResult.Ok("{}")
    }
    private fun rec(id: String, chatId: String, msgId: String, excerpt: String?, offset: Int?, mediaId: String? = null) =
        FloorImageRecord(id, ChatId(chatId), MessageId(msgId), prompt = "p", status = ImageRecordStatus.READY, mediaId = mediaId, anchorExcerpt = excerpt, anchorOffset = offset)

    @Test fun `planFocusedExcerpt focuses user prompt and stores excerpt and offset`() = runBlocking {
        val repo = MemRepo()
        val llm = CapturingLlm(ArrayDeque(listOf("""{"images":[{"tag":"red scarf in rain"}]}""")))
        val facade = ImageGenFacadeImpl(repo, noopClient, StubResolver(), llm, MemMedia(), FixedClock, SeqIds(), randomSeed = { 5L })
        val full = "前情提要：少女撑着黑伞走进旧车站。".repeat(20) + "她解下湿透的红围巾挂在椅背上。" + "后文：远处传来火车的汽笛声。"
        val excerpt = "她解下湿透的红围巾挂在椅背上。"
        val res = facade.planFocusedExcerpt(ChatId("c1"), MessageId("m1"), full, excerpt, "雨夜电影感")
        assertTrue(res is DomainResult.Ok)
        val rec = (res as DomainResult.Ok).value.single()
        assertEquals(excerpt, rec.anchorExcerpt)
        assertEquals(full.indexOf(excerpt), rec.anchorOffset)
        val sent = llm.userPrompts.single()
        assertTrue(sent.contains("Focused illustration excerpt"))
        assertTrue(sent.contains(excerpt))
        assertTrue(sent.contains("雨夜电影感"))
    }

    @Test fun `relocateAnchors tier 1 exact, tier 2 whitespace normalized, tier 3 overlap, and empty safety`() {
        val orig = rec("a", "c1", "m1", "她握紧手中的银色长剑", 10)
        // Tier 1
        val exact = BaiBaiImageParityHelpers.relocateAnchors("新增前言。她握紧手中的银色长剑，然后冲了出去。", listOf(orig))
        assertEquals("新增前言。".length, exact.single().anchorOffset)
        // Tier 2 (spaces/newlines inserted)
        val spaced = BaiBaiImageParityHelpers.relocateAnchors("序言很长。\n\n她 握紧 手中的\n银色长剑！结尾。", listOf(orig))
        assertTrue(spaced.single().anchorOffset != null && spaced.single().anchorOffset!! >= 4, "spaced: $spaced")
        assertTrue(spaced.single().anchorOffset!! > 0)
        // Tier 3 (partial wording changes with shared tokens)
        val changed = BaiBaiImageParityHelpers.relocateAnchors("完全不同的开头。主角紧紧握住那把银色长剑，剑身映出寒光。", listOf(orig.copy(anchorExcerpt = "主角握住银色长剑")))
        assertNotNull(changed.single().anchorOffset)
        // Empty & null safety
        assertTrue(BaiBaiImageParityHelpers.relocateAnchors("", listOf(orig)).single().anchorOffset == null)
        assertTrue(BaiBaiImageParityHelpers.relocateAnchors("x", emptyList()).isEmpty())
        val nullEx = BaiBaiImageParityHelpers.relocateAnchors("abc", listOf(orig.copy(anchorExcerpt = null, anchorOffset = 7)))
        assertEquals(7, nullEx.single().anchorOffset)
    }

    @Test fun `relocateFloorAnchors isolates by chatId and messageId`() = runBlocking {
        val repo = MemRepo()
        val c1 = ChatId("c1")
        val other = ChatId("c2")
        repo.floorImages.value = mapOf(
            c1 to listOf(rec("r1", "c1", "m1", "目标片段文字", 0), rec("r2", "c1", "m2", "另一楼文字", 0)),
            other to listOf(rec("r3", "c2", "m1", "其他会话文字", 0)),
        )
        val facade = ImageGenFacadeImpl(repo, noopClient, StubResolver(), CapturingLlm(ArrayDeque()), MemMedia(), FixedClock, SeqIds())
        val out = facade.relocateFloorAnchors(c1, MessageId("m1"), "开头偏移。目标片段文字在结尾。")
        assertTrue(out is DomainResult.Ok)
        assertEquals(1, (out as DomainResult.Ok).value.size)
        assertEquals(5, out.value.single().anchorOffset)
        assertEquals(0, repo.floorImages.value[c1]!![1].anchorOffset)
        assertEquals(0, repo.floorImages.value[other]!!.single().anchorOffset)
    }

    @Test fun `scanMissingMedia flags missing media and persists flag and report`() = runBlocking {
        val repo = MemRepo()
        val media = MemMedia()
        val chat = ChatId("cm")
        media.store["exists-m"] = byteArrayOf(1, 2)
        val good = rec("ok", "cm", "m1", null, null, mediaId = "exists-m")
        val lost = rec("lost", "cm", "m1", null, null, mediaId = "gone-m")
        val noMedia = rec("empty", "cm", "m1", null, null, mediaId = null)
        repo.floorImages.value = mapOf(chat to listOf(good, lost, noMedia))
        val facade = ImageGenFacadeImpl(repo, noopClient, StubResolver(), CapturingLlm(ArrayDeque()), media, FixedClock, SeqIds())
        val report = facade.scanMissingMedia(chat)
        assertTrue(report is DomainResult.Ok)
        val r = (report as DomainResult.Ok).value
        assertEquals(3, r.checkedCount)
        assertEquals(2, r.missingCount)
        assertTrue(r.missingRecords.map { it.id }.toSet() == setOf("lost", "empty"))
        val persisted = repo.floorImages.value[chat]!!
        assertFalse(persisted[0].missingMedia)
        assertTrue(persisted[1].missingMedia)
        assertTrue(persisted[2].missingMedia)
    }

    @Test fun `memory summary provider injects context when enabled and skips when disabled or throwing`() = runBlocking {
        val repo = MemRepo()
        val llm = CapturingLlm(ArrayDeque(listOf("""{"images":[{"tag":"bandaged arm"}]}""", """{"images":[{"tag":"bandaged arm"}]}""", """{"images":[{"tag":"bandaged arm"}]}""")))
        var fail = false
        val provider: suspend (ChatId) -> String = { cid -> if (fail) throw IllegalStateException("memory boom") else "左臂包扎着绷带，身穿蓝色外套 ($cid)" }
        val facade = ImageGenFacadeImpl(repo, noopClient, StubResolver(), llm, MemMedia(), FixedClock, SeqIds(), memorySummaryProvider = provider)
        assertTrue(facade.plan(ChatId("c1"), MessageId("m1"), "她推开门。", manual = true) is DomainResult.Ok)
        assertTrue(llm.userPrompts[0].contains("Memory & continuity context"))
        assertTrue(llm.userPrompts[0].contains("左臂包扎着绷带"))
        // disabled by config flag
        repo.saveConfig(repo.config.value.copy(includeMemorySummaryInPrompt = false))
        assertTrue(facade.plan(ChatId("c1"), MessageId("m2"), "她又推开门。", manual = true) is DomainResult.Ok)
        assertFalse(llm.userPrompts[1].contains("左臂包扎着绷带"))
        // provider throwing is non-fatal
        repo.saveConfig(repo.config.value.copy(includeMemorySummaryInPrompt = true))
        fail = true
        assertTrue(facade.plan(ChatId("c1"), MessageId("m3"), "她再次推开门。", manual = true) is DomainResult.Ok)
    }

    @Test fun `MOSS grid layout and parse support rows cols prompt caption weight`() {
        val grid = BaiBaiImageParityHelpers.buildMossGridLayout("雨夜追逐", 2, 2, listOf("p1", "p2", "p3", "p4"))
        assertEquals(2, grid.rows); assertEquals(2, grid.cols)
        assertEquals(4, grid.items.size)
        assertEquals(listOf(0, 0, 500, 500), grid.items[0].bbox)
        assertEquals("p4", grid.items[3].prompt)
        val parsed = BaiBaiImageParityHelpers.parseComicLayout(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"summary":"s","rows":2,"cols":2,"items":[{"label":"panel","caption":"c1","prompt":"pp1","weight":1.2}]}""")
        )!!
        assertEquals(2, parsed.rows)
        assertEquals("pp1", parsed.items[0].prompt)
        assertEquals(1.2, parsed.items[0].weight)
        val planner = ImagePromptPlanner()
        val plan = planner.parse("""{"comic":{"summary":"s","rows":2,"cols":2,"items":[{"label":"panel","caption":"x","bbox":[0,0,500,500]}]},"images":[]}""")!!
        assertNotNull(plan.comic)
    }

    @Test fun `importZhihuijiJson parses appearances artists and templates losslessly without mutating inputs`() {
        val json = """
        {
          "characters": [
            {"name": "小绘", "hair": "silver long hair", "outfit": "blue dress", "raw": "silver hair, blue dress"},
            {"char_name": "阿离", "tags": "fox ears, red kimono"}
          ],
          "artistPresets": [
            {"name": "厚涂风", "positive_tags": ["impasto", "oil painting"], "negative_tags": "flat color"},
            "artist:wk, dramatic lighting"
          ],
          "positivePrompt": ["masterpiece", "best quality"],
          "negativePrompt": "lowres, bad anatomy"
        }
        """.trimIndent()
        val res = BaiBaiImageParityHelpers.importZhihuijiJson(json)
        assertEquals(2, res.appearances.size)
        assertEquals("小绘", res.appearances[0].name)
        assertEquals("blue dress", res.appearances[0].outfit)
        assertEquals(2, res.artistPresets.size)
        assertTrue(res.artistPresets.any { it.positiveTags.contains("impasto") && it.negativeTags == "flat color" })
        assertTrue(res.positiveTemplates.contains("best quality"))
        assertTrue(res.negativeTemplates.contains("lowres, bad anatomy"))
        // Malformed JSON does not crash
        assertTrue(BaiBaiImageParityHelpers.importZhihuijiJson("{broken").warnings.isNotEmpty())
        assertTrue(BaiBaiImageParityHelpers.importZhihuijiJson("").warnings.isNotEmpty())
    }

}
