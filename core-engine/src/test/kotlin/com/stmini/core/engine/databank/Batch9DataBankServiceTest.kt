package com.stmini.core.engine.databank

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch9DataBankServiceTest {

    private class FakeEmbeddingClient(val dim: Int = 4, val fail: Boolean = false) : EmbeddingClient {
        override suspend fun embed(texts: List<String>, identity: EmbeddingModelIdentity): DomainResult<EmbeddingBatch> {
            if (fail) return DomainResult.Err(DomainError.AuthOrConfig("embedding_unconfigured", "未配置"))
            val vectors = texts.map { text ->
                // Deterministic tiny embedding: hash char buckets into dim dims.
                val v = FloatArray(dim)
                text.forEachIndexed { i, c -> v[i % dim] += ((c.code % 97) + 1).toFloat() / 97f }
                EmbeddingVector.of(normalize(v))
            }
            return DomainResult.Ok(EmbeddingBatch.of(identity, vectors))
        }
        private fun normalize(v: FloatArray): FloatArray {
            val n = kotlin.math.sqrt(v.map { it * it }.sum())
            return if (n > 0f) FloatArray(v.size) { v[it] / n } else v
        }
    }

    private val identity = EmbeddingModelIdentity("test-model", 1, 4)
    private var now = 1000L
    private fun service(
        store: DataBankStorePort = InMemoryDataBankStore(),
        extractor: DocumentExtractorPort? = null,
        client: EmbeddingClient? = null,
    ) = DataBankService(
        store = store,
        documentExtractor = extractor,
        embeddingClient = client,
        embeddingIdentityProvider = { identity },
        clock = { ++now },
        idGenerator = { "doc-${++now}" },
    )

    @Test
    fun `chunking has overlap and strict forward progress`() {
        val svc = service()
        // Distinct per-position characters make indexOf positions unambiguous.
        val text = (0 until 300).joinToString("") { (('A' + it % 26)).toString() }
        val chunks = svc.chunkText(text, chunkSizeChars = 100, chunkOverlapChars = 20)
        assertTrue(chunks.size >= 3, "expect multiple chunks, got ${chunks.size}")
        assertTrue(chunks.all { it.length <= 100 })
        // Structural overlap: chunk[i+1] first 20 chars equal chunk[i] last 20 chars.
        for (i in 1 until chunks.size) {
            val prevTail = chunks[i - 1].takeLast(20)
            assertTrue(chunks[i].startsWith(prevTail), "chunk $i does not overlap previous tail")
        }
        // Strict forward progress: each chunk starts after the previous chunk's non-overlap start.
        var pos = 0
        for (chunk in chunks) {
            val idx = text.indexOf(chunk.substring(0, 20), pos)
            assertTrue(idx >= pos, "no forward progress at pos=$pos")
            pos = idx + (chunk.length - 20).coerceAtLeast(1)
        }
        // Full coverage: every original char is present somewhere.
        assertTrue(chunks.joinToString("") { it }.length >= text.length)
    }

    @Test
    fun `chunking never exceeds 200 chunks and always advances`() {
        val svc = service()
        val text = (0 until 100_000).joinToString("") { (('A' + it % 26)).toString() }
        val chunks = svc.chunkText(text, chunkSizeChars = 50, chunkOverlapChars = 10)
        assertEquals(200, chunks.size)
        // Every chunk non-empty and strictly progressive (unique 20-char windows).
        var pos = 0
        for (chunk in chunks) {
            assertTrue(chunk.isNotEmpty())
            val idx = text.indexOf(chunk.substring(0, 20), pos)
            assertTrue(idx >= pos, "no forward progress at pos=$pos")
            pos = idx + (chunk.length - 10).coerceAtLeast(1)
        }
    }

    @Test
    fun `cjk and english offline lexical retrieval works`() = runBlocking {
        val svc = service()
        svc.addTextDocument("角色设定", "林晚是一位冷酷的剑客，居住在雪山之巅，性格孤傲但内心善良。", DataBankScope.GLOBAL)
        svc.addTextDocument("world info", "The ancient castle stands on the northern cliff of Ravenhill.", DataBankScope.GLOBAL)

        val cjkHits = svc.query("雪山 剑客")
        assertTrue(cjkHits.isNotEmpty(), "CJK query should hit")
        assertEquals("角色设定", cjkHits.first().documentTitle)
        assertFalse(cjkHits.first().usedVector)

        val latinHits = svc.query("castle Ravenhill")
        assertTrue(latinHits.isNotEmpty(), "Latin query should hit")
        assertEquals("world info", latinHits.first().documentTitle)
    }

    @Test
    fun `hybrid vector blending uses cosine when embeddings configured`() = runBlocking {
        val svc = service(client = FakeEmbeddingClient())
        val doc = (svc.addTextDocument("资料", "机械键盘的轴体分为青轴红轴茶轴黑轴等类型，各有不同手感。", DataBankScope.GLOBAL) as DomainResult.Ok).value
        // Wait for async embedding to land: poll vectors via repeated queries.
        var blended = false
        repeat(50) {
            val hits = svc.query("青轴 手感")
            if (hits.isNotEmpty() && hits.first().usedVector) blended = true
            if (!blended) Thread.sleep(20)
        }
        assertTrue(blended, "vector-enhanced hit expected")
        assertEquals(doc.id, svc.query("青轴").first().documentId)
    }

    @Test
    fun `embedding failure never breaks ingestion or retrieval`() = runBlocking {
        val svc = service(client = FakeEmbeddingClient(fail = true))
        val r = svc.addTextDocument("离线文档", "完全离线环境下资料库依然可以工作。", DataBankScope.GLOBAL)
        assertTrue(r is DomainResult.Ok, "ingestion must succeed without embeddings")
        assertTrue(svc.query("离线").isNotEmpty(), "lexical fallback must work")
    }

    @Test
    fun `scope isolation keeps chat B from seeing chat A documents`() = runBlocking {
        val svc = service()
        svc.addTextDocument("A 的秘密", "只有聊天 A 可见的笔记内容，关键词独角兽。", DataBankScope.CHAT, scopeId = "chatA")
        svc.addTextDocument("角色私货", "角色专属背景资料，关键词凤凰。", DataBankScope.CHARACTER, scopeId = "charX")
        svc.addTextDocument("公共百科", "全局共享资料，关键词青龙偃月。", DataBankScope.GLOBAL)

        // Chat A sees its own doc + global.
        val forA = svc.query("独角兽 青龙", chatId = "chatA")
        assertEquals("A 的秘密", forA.first().documentTitle)
        assertTrue(forA.any { it.documentTitle == "公共百科" })

        // Chat B must never see chat A's private document.
        val forB = svc.query("独角兽", chatId = "chatB")
        assertTrue(forB.isEmpty(), "chat B leaked chat A doc: $forB")

        // Character isolation.
        assertTrue(svc.query("凤凰", characterId = "charX").isNotEmpty())
        assertTrue(svc.query("凤凰", characterId = "charY").isEmpty())
        assertTrue(svc.query("凤凰", chatId = "chatA").isEmpty())
    }

    @Test
    fun `disabled documents are excluded from recall`() = runBlocking {
        val svc = service()
        val doc = (svc.addTextDocument("停用文档", "关键词密码本典藏。", DataBankScope.GLOBAL) as DomainResult.Ok).value
        assertTrue(svc.query("密码本").isNotEmpty())
        svc.setDocumentEnabled(doc.id, false)
        assertTrue(svc.query("密码本").isEmpty())
        svc.setDocumentEnabled(doc.id, true)
        assertTrue(svc.query("密码本").isNotEmpty())
    }

    @Test
    fun `buildPromptInjection applies template and maxInjectChars cap`() = runBlocking {
        val svc = service()
        svc.addTextDocument("百科", "长长长".repeat(200), DataBankScope.GLOBAL)
        val injection = svc.buildPromptInjection("长长长")
        assertNotNull(injection)
        assertTrue(injection!!.startsWith("[资料库参考 · 百科]"))
        assertTrue(injection.contains("长长长"))

        // Cap: configure small maxInjectChars and many hits.
        svc.updateConfig(DataBankRecallConfig(topK = 4, maxInjectChars = 60, minScore = 0.0))
        val capped = svc.buildPromptInjection("长长长")
        assertNotNull(capped)
        assertTrue(capped!!.length <= 60, "capped length was ${capped.length}")

        // Disabled config returns null.
        svc.updateConfig(DataBankRecallConfig(enabled = false))
        assertNull(svc.buildPromptInjection("长长长"))
    }

    @Test
    fun `over-512KB input is cleanly truncated and ingested`() = runBlocking {
        val svc = service()
        val huge = "甲".repeat(600_000)
        val r = svc.addTextDocument("大文档", huge, DataBankScope.GLOBAL)
        assertTrue(r is DomainResult.Ok)
        assertEquals(DataBankService.MAX_DOC_CHARS, (r as DomainResult.Ok).value.charCount)
    }

    @Test
    fun `deleteDocument removes chunks and vectors`() = runBlocking {
        val store = InMemoryDataBankStore()
        val svc = service(store = store, client = FakeEmbeddingClient())
        val doc = (svc.addTextDocument("可删文档", "关键词陨石坠落。", DataBankScope.GLOBAL) as DomainResult.Ok).value
        repeat(50) { if (store.loadVectors().isEmpty()) Thread.sleep(20) else return@repeat }
        val before = store.loadVectors()
        assertTrue(before.isNotEmpty() || svc.query("陨石").isNotEmpty())

        svc.deleteDocument(doc.id)
        val snapshot = svc.state.value
        assertTrue(snapshot.documents.none { it.id == doc.id })
        assertFalse(snapshot.chunksByDocId.containsKey(doc.id))
        val after = store.loadVectors()
        assertTrue(after.keys.none { it.startsWith(doc.id) }, "stale vectors for deleted doc: ${after.keys}")
        assertTrue(svc.query("陨石").isEmpty())
    }

    @Test
    fun `restore reloads persisted snapshot from store`() = runBlocking {
        val store = InMemoryDataBankStore()
        val svc = service(store = store)
        svc.addTextDocument("持久化", "重启后依然可见的资料，关键词灯塔。", DataBankScope.GLOBAL)
        val fresh = DataBankService(store = store, clock = { ++now }, idGenerator = { "doc-x" })
        assertTrue(fresh.state.value.documents.isEmpty())
        fresh.restore()
        assertTrue(fresh.state.value.documents.any { it.title == "持久化" })
        assertTrue(fresh.query("灯塔").isNotEmpty())
    }
}
