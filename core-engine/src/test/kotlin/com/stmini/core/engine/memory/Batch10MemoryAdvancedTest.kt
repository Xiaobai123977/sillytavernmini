package com.stmini.core.engine.memory

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private fun runBounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000) { block() } }

private fun atom(id: String, text: String, chatId: String = "c", extra: RawJsonDocument = RawJsonDocument.empty(), alwaysOn: Boolean = false) =
    RecallAtom.of(id, "chat:$chatId", RecallKind.FACT, text, alwaysOn = alwaysOn, createdAtEpochMs = 1, updatedAtEpochMs = 1, extra = extra)

class Batch10MemoryAdvancedTest {
    // ===== HeuristicMemoryQueryRewriter =====

    @Test fun rewriterDisabledReturnsQueryUntouched() = runBounded {
        val rewriter = HeuristicMemoryQueryRewriter()
        assertEquals("你喜欢什么茶", rewriter.rewrite("你喜欢什么茶", "", QueryRewriteConfig(enabled = false)))
    }

    @Test fun rewriterExtractsCjkBigramsAndLatinTerms() = runBounded {
        val rewriter = HeuristicMemoryQueryRewriter()
        val rewritten = rewriter.rewrite("还记得红茶与绿茶吗", "", QueryRewriteConfig(enabled = true, maxExpandedTerms = 8))
        assertTrue(rewritten.contains("红茶"))
        assertTrue(rewritten.contains("绿茶"))
        assertTrue(rewritten.split(' ').size <= 8)
    }

    @Test fun rewriterStripsMarkdownHtmlAndTemplates() = runBounded {
        val rewriter = HeuristicMemoryQueryRewriter()
        val rewritten = rewriter.rewrite("<b>喜欢的猫</b>{{char}}相关的记忆", "", QueryRewriteConfig(enabled = true))
        assertFalse(rewritten.contains("{{"))
        assertFalse(rewritten.contains("<b>"))
        assertTrue(rewritten.isNotBlank())
    }

    @Test fun shortQueryEnrichesFromRecentContext() = runBounded {
        val rewriter = HeuristicMemoryQueryRewriter()
        val rewritten = rewriter.rewrite("茶", "之前聊过红茶和茶具的历史", QueryRewriteConfig(enabled = true, maxExpandedTerms = 8))
        assertTrue(rewritten.isNotBlank())
        assertTrue(rewritten.split(' ').size > 1, "short query should gain context terms")
    }

    // ===== RecallScorer.blendWithRerank =====

    @Test fun blendWithRerankPromotesHighRerankScores() {
        val scorer = RecallScorer()
        val low = atom("low", "ordinary background text about weather")
        val high = atom("high", "likes tea very much")
        val ranked = listOf(ScoredRecall(high, 3.0, fusedScore = 3.0), ScoredRecall(low, 1.0, fusedScore = 1.0))
        val blended = scorer.blendWithRerank(ranked, mapOf("low" to 0.98, "high" to 0.01), RerankConfig(enabled = true, blendWeight = 0.9))
        assertEquals("low", blended.first().atom.id)
    }

    @Test fun blendWithRerankAlwaysOnStaysFirst() {
        val scorer = RecallScorer()
        val pinned = atom("pin", "always visible", alwaysOn = true)
        val normal = atom("n", "normal text")
        val ranked = listOf(ScoredRecall(pinned, Double.POSITIVE_INFINITY, fusedScore = Double.POSITIVE_INFINITY), ScoredRecall(normal, 2.0, fusedScore = 2.0))
        val blended = scorer.blendWithRerank(ranked, mapOf("n" to 0.99), RerankConfig(enabled = true, blendWeight = 1.0))
        assertEquals("pin", blended.first().atom.id)
    }

    @Test fun blendWithRerankDisabledOrEmptyFallsBackToOriginalOrder() {
        val scorer = RecallScorer()
        val a = atom("a", "first text")
        val b = atom("b", "second text")
        val ranked = listOf(ScoredRecall(a, 2.0, fusedScore = 2.0), ScoredRecall(b, 1.0, fusedScore = 1.0))
        assertEquals(ranked.map { it.atom.id }, scorer.blendWithRerank(ranked, mapOf("b" to 0.99), RerankConfig(enabled = false, blendWeight = 0.9)).map { it.atom.id })
        assertEquals(ranked.map { it.atom.id }, scorer.blendWithRerank(ranked, emptyMap(), RerankConfig(enabled = true, blendWeight = 0.9)).map { it.atom.id })
    }

    // ===== RecallCoordinator rerank/rewrite integration =====

    @Test fun rerankClientFailureFallsBackToLexicalOrder() = runBounded {
        val store = Batch10StoreStub()
        store.atoms["a"] = RecallAtom.of("a", "chat:c", RecallKind.FACT, "User likes tea", triggers = listOf("tea"), createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val brokenRerank = object : RerankClient {
            override suspend fun rerank(query: String, documents: List<String>, config: RerankConfig): DomainResult<List<RerankScore>> = error("rerank offline")
        }
        val coordinator = RecallCoordinator(store, rerankClient = brokenRerank, rerankConfig = RerankConfig(enabled = true))
        val result = coordinator.recallForTurn("chat:c", "tea") as DomainResult.Ok
        assertEquals(listOf("a"), result.value.map { it.entryId })
    }

    @Test fun rerankResultsBlendIntoRecallOrder() = runBounded {
        val store = Batch10StoreStub()
        store.atoms["lex"] = RecallAtom.of("lex", "chat:c", RecallKind.FACT, "likes tea often and talks about tea daily", triggers = listOf("tea"), createdAtEpochMs = 1, updatedAtEpochMs = 1)
        store.atoms["rerank-favored"] = RecallAtom.of("rerank-favored", "chat:c", RecallKind.FACT, "tea mention in different phrasing daily talks", triggers = listOf("tea"), createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val strongRerank = object : RerankClient {
            override suspend fun rerank(query: String, documents: List<String>, config: RerankConfig): DomainResult<List<RerankScore>> {
                val index = documents.indexOfFirst { it.startsWith("tea mention") }
                return DomainResult.Ok(listOf(RerankScore(index, 0.99)))
            }
        }
        val coordinator = RecallCoordinator(store, rerankClient = strongRerank, rerankConfig = RerankConfig(enabled = true, blendWeight = 0.95))
        val result = coordinator.recallForTurn("chat:c", "tea") as DomainResult.Ok
        assertEquals("rerank-favored", result.value.first().entryId)
    }

    @Test fun queryRewriterIsAppliedWhenEnabled() = runBounded {
        val store = Batch10StoreStub()
        store.atoms["note"] = RecallAtom.of("note", "chat:c", RecallKind.FACT, "tea ceremony memory", createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val rewriter = HeuristicMemoryQueryRewriter()
        val coordinator = RecallCoordinator(store, queryRewriter = rewriter, queryRewriteConfig = QueryRewriteConfig(enabled = true, maxExpandedTerms = 4))
        val result = coordinator.recallForTurn("chat:c", "茶") as DomainResult.Ok
        assertTrue(result is DomainResult.Ok)
    }

    @Test fun rerankDisabledSkipsClientEntirely() = runBounded {
        val store = Batch10StoreStub()
        store.atoms["a"] = RecallAtom.of("a", "chat:c", RecallKind.FACT, "User likes tea", triggers = listOf("tea"), createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val calls = intArrayOf(0)
        val countingClient = object : RerankClient {
            override suspend fun rerank(query: String, documents: List<String>, config: RerankConfig): DomainResult<List<RerankScore>> {
                calls[0]++
                return DomainResult.Ok(emptyList())
            }
        }
        val coordinator = RecallCoordinator(store, rerankClient = countingClient, rerankConfig = RerankConfig(enabled = false))
        coordinator.recallForTurn("chat:c", "tea")
        assertEquals(0, calls[0])
    }

    // ===== FloorSummaryMapper =====

    @Test fun floorSummariesGroupBySourceMessageId() {
        val extra = RawJsonDocument.fromJsonString("""{"sourceMessageId":"msg-7"}""")
        val a = atom("atom-1", "喜欢猫咪", extra = extra)
        val b = atom("atom-2", "怕打雷", extra = extra)
        val summaries = FloorSummaryMapper.buildFloorSummaries("c", listOf(a, b))
        assertEquals(1, summaries.size)
        assertEquals("msg-7", summaries.single().messageId)
        assertEquals(listOf("atom-1", "atom-2"), summaries.single().atomIds)
        assertTrue(summaries.single().summaryText.contains("喜欢猫咪"))
    }

    @Test fun floorSummariesUseFloorMarkerAndIdFallback() {
        val floorExtra = RawJsonDocument.fromJsonString("""{"floor":"msg-9"}""")
        val a = atom("x", "内容一", extra = floorExtra)
        val b = atom("floor-m3", "内容二")
        val summaries = FloorSummaryMapper.buildFloorSummaries("c", listOf(a, b))
        assertEquals(2, summaries.size)
        assertTrue(summaries.any { it.messageId == "msg-9" })
        assertTrue(summaries.any { it.messageId == "m3" })
    }

    @Test fun floorSummariesIgnoreOtherChatScopeAtoms() {
        val other = RecallAtom.of("o", "chat:other", RecallKind.FACT, "别聊内容", createdAtEpochMs = 1, updatedAtEpochMs = 1)
        assertTrue(FloorSummaryMapper.buildFloorSummaries("c", listOf(other)).isEmpty())
    }

    // ===== MemoryEntityExtractor =====

    @Test fun extractParsesExplicitChineseMarkers() {
        val a = atom("e1", "时间：黄昏\n物品：红茶\n场景：书房\nNPC：店主")
        val entities = MemoryEntityExtractor.extract(listOf(a))
        assertEquals("黄昏", entities.getValue(MemoryEntityCategory.TIME).single().name)
        assertEquals("红茶", entities.getValue(MemoryEntityCategory.ITEM).single().name)
        assertEquals("书房", entities.getValue(MemoryEntityCategory.SCENE).single().name)
        assertEquals("店主", entities.getValue(MemoryEntityCategory.NPC_RELATION).single().name)
    }

    @Test fun extractParsesExtraJsonFields() {
        val extra = RawJsonDocument.fromJsonString("""{"time":"深夜","items":["钥匙","地图"]}""")
        val a = atom("e2", "任何文本", extra = extra)
        val entities = MemoryEntityExtractor.extract(listOf(a))
        assertEquals("深夜", entities.getValue(MemoryEntityCategory.TIME).single().name)
        assertEquals(listOf("钥匙", "地图"), entities.getValue(MemoryEntityCategory.ITEM).map { it.name })
    }

    @Test fun extractDeduplicatesAcrossAtomsAndTracksSources() {
        val a = atom("s1", "物品：怀表")
        val b = atom("s2", "物品：怀表")
        val entities = MemoryEntityExtractor.extract(listOf(a, b))
        val item = entities.getValue(MemoryEntityCategory.ITEM).single()
        assertEquals("怀表", item.name)
        assertEquals(listOf("s1", "s2"), item.sourceAtomIds)
    }

    // ===== BatchBackfillEngine =====

    @Test fun backfillProcessesWindowsAndReportsProgress() = runBounded {
        val messages = (1..10).map { "m$it" to "message body $it" }
        val distilledWindows = mutableListOf<List<String>>()
        val engine = BatchBackfillEngine { window, _ -> distilledWindows.add(window.map { it.first }); listOf("atom") }
        val progress = mutableListOf<BatchBackfillProgress>()
        val result = engine.run("c", messages, batchSize = 6, onProgress = { progress.add(it) })
        assertEquals(2, result.totalBatches)
        assertEquals(2, result.completedBatches)
        assertEquals(2, result.atomsCreated)
        assertEquals(0, result.skippedMessages)
        assertEquals(2, distilledWindows.size)
        assertTrue(progress.last().completedBatches == 2)
    }

    @Test fun backfillSkipsAlreadyDistilledMessagesUnlessForced() = runBounded {
        val messages = listOf("m1" to "a", "m2" to "b", "m3" to "c", "m4" to "d")
        val engine = BatchBackfillEngine { _, _ -> listOf("atom") }
        val result = engine.run("c", messages, batchSize = 2, forceReDistill = false, alreadyDistilled = { it == "m1" || it == "m2" })
        assertEquals(1, result.atomsCreated)
        assertEquals(2, result.skippedMessages)
    }

    @Test fun forceReDistillReprocessesAll() = runBounded {
        val messages = listOf("m1" to "a", "m2" to "b")
        var runs = 0
        val engine = BatchBackfillEngine { _, _ -> runs++; listOf("atom") }
        val result = engine.run("c", messages, batchSize = 2, forceReDistill = true, alreadyDistilled = { true })
        assertEquals(1, runs)
        assertEquals(0, result.skippedMessages)
        assertEquals(1, result.atomsCreated)
    }

    @Test fun backfillFailureCountsFailedBatchAndContinues() = runBounded {
        val messages = listOf("m1" to "a", "m2" to "b", "m3" to "c", "m4" to "d")
        var first = true
        val engine = BatchBackfillEngine { _, _ ->
            if (first) { first = false; throw IllegalStateException("distiller offline") }
            listOf("atom")
        }
        val result = engine.run("c", messages, batchSize = 2)
        assertEquals(2, result.totalBatches)
        assertEquals(1, result.failedBatches)
        assertEquals(1, result.completedBatches)
        assertEquals(1, result.atomsCreated)
    }

    @Test fun backfillCancellationPropagates() = runBounded {
        val engine = BatchBackfillEngine { _, _ -> throw CancellationException("cancelled") }
        try {
            engine.run("c", listOf("m1" to "a"))
            fail("Expected cancellation to propagate")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }
}

/** Minimal MemoryStore stub matching the coordinator test shape. */
private class Batch10StoreStub : MemoryStore {
    val atoms = linkedMapOf<String, RecallAtom>()
    override suspend fun list(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest): DomainResult<PageResult<RecallAtom>> {
        val rows = listAtoms(scopeKind, scopeId).value
        return DomainResult.Ok(PageResult.of(rows.take(page.limit), null, rows.size))
    }
    override suspend fun get(atomId: String) = atoms[atomId]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("memory", atomId, "missing"))
    override suspend fun save(atom: RecallAtom, expectedRevision: Long?) = DomainResult.Ok(atom.also { atoms[it.id] = it })
    override suspend fun delete(atomId: String, expectedRevision: Long?): DomainResult<Unit> { atoms.remove(atomId); return DomainResult.Ok(Unit) }
    override suspend fun listAtoms(scopeKind: MemoryScopeKind, scopeId: String) = DomainResult.Ok(atoms.values.filter { it.scopeKind == scopeKind && it.scopeId == scopeId })
    override suspend fun getProfile(scopeKind: MemoryScopeKind, scopeId: String) = DomainResult.Ok(RecallProfile.of(scopeKind, scopeId))
    override suspend fun saveProfile(profile: RecallProfile, expectedRevision: Long?) = DomainResult.Ok(profile)
    override suspend fun getCheckpoint(chatId: ChatId) = DomainResult.Ok(null)
    override suspend fun saveCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?) = DomainResult.Ok(checkpoint)
    override suspend fun commitCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?) = DomainResult.Ok(checkpoint)
    override suspend fun commitDistillation(
        profile: RecallProfile, expectedProfileVersion: Long?, expectedAtoms: List<RecallAtom>, upsertAtoms: List<RecallAtom>,
        deleteAtomIds: List<String>, checkpoint: MemoryCheckpoint, expectedCheckpointRevision: Long?, globalProfile: RecallProfile?,
        expectedGlobalVersion: Long?, globalUpsertAtoms: List<RecallAtom>, globalDeleteAtomIds: Set<String>,
    ): DomainResult<MemoryCheckpoint> {
        deleteAtomIds.forEach(atoms::remove)
        upsertAtoms.forEach { atoms[it.id] = it }
        return DomainResult.Ok(checkpoint)
    }
    override suspend fun clearHistory(chatId: ChatId) = DomainResult.Ok(Unit)
    override suspend fun deleteScope(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<Unit> { atoms.values.removeAll { it.scopeKind == scopeKind && it.scopeId == scopeId }; return DomainResult.Ok(Unit) }
    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>) = block()
}
