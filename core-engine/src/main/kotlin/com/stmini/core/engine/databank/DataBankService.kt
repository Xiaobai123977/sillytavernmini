package com.stmini.core.engine.databank

import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 通用文档向量资料库服务：文档导入 → 确定性切分 → （可选）向量嵌入 → 混合检索。
 * 无向量客户端时 100% 离线词法检索可用；配置了向量客户端时无缝融合余弦相似度。
 */
class DataBankService(
    private val store: DataBankStorePort,
    private val documentExtractor: DocumentExtractorPort? = null,
    private val embeddingClient: EmbeddingClient? = null,
    private val embeddingIdentityProvider: () -> EmbeddingModelIdentity? = { null },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { "db-" + java.util.UUID.randomUUID().toString().substring(0, 8) },
) {
    companion object {
        const val MAX_DOC_CHARS = 512 * 1024
        const val MAX_CHUNKS_PER_DOC = 200
        const val MAX_TOTAL_DOCUMENTS = 200
        private const val LEXICAL_WEIGHT = 0.3
        private const val VECTOR_WEIGHT = 0.7
    }

    private val idCounter = AtomicLong(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DataBankSnapshot())
    val state: StateFlow<DataBankSnapshot> = _state.asStateFlow()

    /** 启动/备份恢复后从持久层重载快照与向量。 */
    suspend fun restore() {
        val snapshot = runCatching { store.loadSnapshot() }.getOrDefault(DataBankSnapshot())
        _state.value = snapshot
    }

    // ------------------------------------------------------------------ ingestion

    suspend fun addTextDocument(
        title: String,
        text: String,
        scopeKind: DataBankScope,
        scopeId: String? = null,
        fileName: String = "",
        mimeType: String = "text/plain",
    ): DomainResult<DataBankDocument> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return DomainResult.Err(DomainError.Validation("databank_title_blank", "文档标题不能为空"))
        val cleanText = text.trim()
        if (cleanText.isBlank()) return DomainResult.Err(DomainError.Validation("databank_text_blank", "文档内容不能为空"))
        if (scopeKind == DataBankScope.GLOBAL) {
            // GLOBAL 文档不绑定 scopeId
        } else if (scopeId.isNullOrBlank()) {
            return DomainResult.Err(DomainError.Validation("databank_scope_missing", "角色/单聊文档必须指定作用域 ID"))
        }
        val now = clock()
        val snapshot = _state.value
        if (snapshot.documents.size >= MAX_TOTAL_DOCUMENTS) {
            return DomainResult.Err(DomainError.Validation("databank_too_many_documents", "资料库文档数量已达上限 $MAX_TOTAL_DOCUMENTS"))
        }
        val boundedText = if (cleanText.length > MAX_DOC_CHARS) cleanText.take(MAX_DOC_CHARS) else cleanText
        val config = snapshot.config
        val chunks = chunkText(boundedText, config.chunkSizeChars, config.chunkOverlapChars)
        val doc = DataBankDocument(
            id = idGenerator(),
            title = cleanTitle,
            fileName = fileName.ifBlank { "$cleanTitle.txt" },
            mimeType = mimeType,
            scope = scopeKind,
            scopeId = if (scopeKind == DataBankScope.GLOBAL) null else scopeId,
            enabled = true,
            charCount = boundedText.length,
            chunkCount = chunks.size,
            addedAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        val chunkList = chunks.mapIndexed { index, chunkText ->
            DataBankChunk(
                id = doc.id + ":c" + index,
                documentId = doc.id,
                chunkIndex = index,
                text = chunkText,
                charCount = chunkText.length,
            )
        }
        val newSnapshot = snapshot.copy(
            documents = snapshot.documents + doc,
            chunksByDocId = snapshot.chunksByDocId + (doc.id to chunkList),
        )
        persistAtomically(newSnapshot)
        bestEffortEmbed(doc.id, chunkList)
        return DomainResult.Ok(doc)
    }

    /** 从字节导入文档：优先走 DocumentExtractorPort（docx/pdf/epub 等），失败后按纯文本 UTF-8 回落。 */
    suspend fun addDocumentFromBytes(
        fileName: String,
        bytes: ByteArray,
        scopeKind: DataBankScope,
        scopeId: String? = null,
    ): DomainResult<DataBankDocument> {
        if (bytes.isEmpty()) return DomainResult.Err(DomainError.Validation("databank_empty_file", "导入文件为空"))
        val title = fileName.substringBeforeLast('.').trim().ifBlank { "未命名文档" }
        var text: String? = null
        if (documentExtractor != null) {
            val extracted = documentExtractor.extract(ByteArraySource.of(bytes), fileName, maxChars = MAX_DOC_CHARS)
            if (extracted is DomainResult.Ok && extracted.value.text.isNotBlank()) text = extracted.value.text
        }
        if (text == null) {
            text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
                ?: String(bytes, Charsets.ISO_8859_1)
            if (text.isBlank()) {
                return DomainResult.Err(DomainError.Validation("databank_extract_failed", "无法从该文件中提取文本"))
            }
        }
        return addTextDocument(title, text, scopeKind, scopeId, fileName = fileName, mimeType = guessMimeType(fileName))
    }

    suspend fun setDocumentEnabled(documentId: String, enabled: Boolean): DomainResult<Unit> {
        val snapshot = _state.value
        val doc = snapshot.documents.firstOrNull { it.id == documentId }
            ?: return DomainResult.Err(DomainError.NotFound("databank_document", documentId, "资料库文档不存在"))
        val updated = doc.copy(enabled = enabled, updatedAtEpochMs = clock())
        persistAtomically(
            snapshot.copy(
                documents = snapshot.documents.map { if (it.id == documentId) updated else it },
            ),
        )
        return DomainResult.Ok(Unit)
    }

    suspend fun updateConfig(config: DataBankRecallConfig): DomainResult<Unit> {
        val normalized = config.copy(
            topK = config.topK.coerceIn(1, 20),
            minScore = config.minScore.coerceIn(0.0, 1.0),
            chunkSizeChars = config.chunkSizeChars.coerceIn(50, 8000),
            chunkOverlapChars = config.chunkOverlapChars.coerceIn(0, config.chunkSizeChars / 2),
            maxInjectChars = config.maxInjectChars.coerceIn(60, 16384),
            injectTemplate = config.injectTemplate.ifBlank { DataBankRecallConfig().injectTemplate },
        )
        persistAtomically(_state.value.copy(config = normalized))
        return DomainResult.Ok(Unit)
    }

    /** 删除文档及其全部文本块与派生向量。 */
    suspend fun deleteDocument(documentId: String): DomainResult<Unit> {
        val snapshot = _state.value
        if (snapshot.documents.none { it.id == documentId }) {
            return DomainResult.Err(DomainError.NotFound("databank_document", documentId, "资料库文档不存在"))
        }
        val removedChunkIds = snapshot.chunksByDocId[documentId].orEmpty().map { it.id }.toSet()
        val newSnapshot = snapshot.copy(
            documents = snapshot.documents.filterNot { it.id == documentId },
            chunksByDocId = snapshot.chunksByDocId - documentId,
        )
        persistAtomically(newSnapshot)
        if (removedChunkIds.isNotEmpty()) {
            runCatching {
                val vectors = store.loadVectors()
                if (vectors.keys.any { it in removedChunkIds }) {
                    store.saveVectors(vectors.filterKeys { it !in removedChunkIds })
                }
            }
        }
        return DomainResult.Ok(Unit)
    }

    // ------------------------------------------------------------------ retrieval

    fun query(
        queryText: String,
        characterId: String? = null,
        chatId: String? = null,
        topKOverride: Int? = null,
    ): List<DataBankHit> {
        if (queryText.isBlank()) return emptyList()
        val snapshot = _state.value
        val config = snapshot.config
        if (!config.enabled) return emptyList()
        val topK = (topKOverride ?: config.topK).coerceIn(1, 50)

        val eligible = snapshot.documents.filter { doc ->
            doc.enabled && when (doc.scope) {
                DataBankScope.GLOBAL -> true
                DataBankScope.CHARACTER -> characterId != null && doc.scopeId == characterId
                DataBankScope.CHAT -> chatId != null && doc.scopeId == chatId
            }
        }
        if (eligible.isEmpty()) return emptyList()
        val eligibleIds = eligible.map { it.id }.toSet()
        val titleById = eligible.associate { it.id to it.title }

        val queryTokens = tokenize(queryText)
        if (queryTokens.isEmpty()) return emptyList()

        val vectors = if (embeddingClient != null) {
            val loaded = kotlinx.coroutines.runBlocking { loadVectorsSafe() }
            java.util.concurrent.ConcurrentHashMap<String, FloatArray>().also { it.putAll(loaded) }
        } else null

        val queryVector = queryVectorOrNull(queryText, vectors?.values?.firstOrNull()?.size ?: -1)
        val hits = mutableListOf<DataBankHit>()
        for (doc in eligible) {
            val chunks = snapshot.chunksByDocId[doc.id].orEmpty()
            for (chunk in chunks) {
                var lexical = lexicalScore(queryTokens, chunk.text)
                var usedVector = false
                val chunkVector = vectors?.get(chunk.id)
                if (queryVector != null && chunkVector != null && chunkVector.size == queryVector.size) {
                    val cosine = cosineSimilarity(queryVector, chunkVector)
                    lexical = VECTOR_WEIGHT * cosine + LEXICAL_WEIGHT * lexical
                    usedVector = true
                }
                if (lexical >= config.minScore) {
                    hits += DataBankHit(doc.id, titleById[doc.id] ?: doc.title, chunk.chunkIndex, chunk.text, lexical.coerceIn(0.0, 1.0), usedVector)
                }
            }
        }
        return hits.sortedWith(
            compareByDescending<DataBankHit> { it.score }
                .thenBy { it.documentId }
                .thenBy { it.chunkIndex },
        ).take(topK)
    }

    fun buildPromptInjection(queryText: String, characterId: String? = null, chatId: String? = null): String? {
        val config = _state.value.config
        if (!config.enabled) return null
        val hits = query(queryText, characterId, chatId)
        if (hits.isEmpty()) return null
        val builder = StringBuilder()
        var used = 0
        for (hit in hits) {
            val block = config.injectTemplate
                .replace("{{title}}", hit.documentTitle)
                .replace("{{text}}", hit.text)
            if (builder.isNotEmpty()) builder.append("\n\n")
            if (used + block.length > config.maxInjectChars) {
                val remaining = config.maxInjectChars - used
                if (remaining <= 20) break
                builder.append(block.take(remaining))
                used = config.maxInjectChars
                break
            }
            builder.append(block)
            used += block.length
        }
        val out = builder.toString()
        return if (out.isBlank()) null else out.take(config.maxInjectChars)
    }

    // ------------------------------------------------------------------ internals

    private suspend fun persistAtomically(snapshot: DataBankSnapshot) {
        store.saveSnapshot(snapshot)
        _state.value = snapshot
    }

    private suspend fun loadVectorsSafe(): Map<String, FloatArray> = runCatching { store.loadVectors() }.getOrDefault(emptyMap())

    private fun queryVectorOrNull(queryText: String, expectedDim: Int): FloatArray? {
        val client = embeddingClient ?: return null
        val identity = embeddingIdentityProvider() ?: return null
        if (expectedDim <= 0) return null
        return try {
            kotlinx.coroutines.runBlocking {
                val batch = client.embed(listOf(queryText), identity)
                (batch as? DomainResult.Ok)?.value?.vectors?.firstOrNull()?.copyValues()
            }
        } catch (_: Exception) { null }
    }

    private fun bestEffortEmbed(documentId: String, chunks: List<DataBankChunk>) {
        val client = embeddingClient ?: return
        val identity = embeddingIdentityProvider() ?: return
        if (chunks.isEmpty()) return
        scope.launch {
            try {
                val batch = client.embed(chunks.map { it.text }, identity)
                val vectors = (batch as? DomainResult.Ok)?.value?.vectors ?: return@launch
                val existing = loadVectorsSafe().toMutableMap()
                chunks.forEachIndexed { index, chunk ->
                    vectors.getOrNull(index)?.let { existing[chunk.id] = it.copyValues() }
                }
                store.saveVectors(existing)
            } catch (_: Exception) { /* 向量增强失败绝不影响文档入库 */ }
        }
    }

    /** 确定性 O(N) 切分：严格前进的步长（>= 1），无回溯，块数上限 200。 */
    internal fun chunkText(text: String, chunkSizeChars: Int, chunkOverlapChars: Int): List<String> {
        val size = chunkSizeChars.coerceIn(50, MAX_DOC_CHARS)
        val overlap = chunkOverlapChars.coerceIn(0, size / 2)
        val step = (size - overlap).coerceAtLeast(1)
        if (text.length <= size) return listOf(text)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length && chunks.size < MAX_CHUNKS_PER_DOC) {
            val end = minOf(start + size, text.length)
            chunks += text.substring(start, end)
            if (end >= text.length) break
            start += step
        }
        if (chunks.size == MAX_CHUNKS_PER_DOC && start < text.length) {
            // 上限截断时把剩余内容并入最后一块的尾部，避免静默丢文（仍受单块安全上限约束）
            val tail = text.substring(start).take(MAX_DOC_CHARS)
            if (tail.isNotBlank()) {
                val last = chunks.removeAt(chunks.size - 1)
                chunks += (last + "\n" + tail).take(size + MAX_DOC_CHARS / 2)
            }
        }
        return chunks
    }

    /** 词法特征：CJK 双/三元组 + 拉丁词元，返回词频表。 */
    internal fun tokenize(text: String): Map<String, Int> {
        val tokens = LinkedHashMap<String, Int>()
        val chars = text.toCharArray()
        var cjkRun = 0
        val latin = StringBuilder()
        fun flushLatin() { if (latin.isNotEmpty()) { tokens.merge(latin.toString().lowercase(Locale.ROOT), 1, Int::plus); latin.clear() } }
        for (i in chars.indices) {
            val c = chars[i]
            if (isCjk(c)) {
                flushLatin()
                cjkRun++
                if (cjkRun >= 2) tokens.merge(text.substring(i - 1, i + 1), 1, Int::plus)
                if (cjkRun >= 3) tokens.merge(text.substring(i - 2, i + 1), 1, Int::plus)
            } else {
                cjkRun = 0
                if (c.isLetterOrDigit()) latin.append(c) else flushLatin()
            }
        }
        flushLatin()
        return tokens
    }

    private fun isCjk(c: Char): Boolean =
        c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF || c.code in 0xF900..0xFAFF || c.code in 0x3040..0x30FF

    /** 确定性词法得分 0.0..1.0：查询 token 在块内的加权覆盖率。 */
    private fun lexicalScore(queryTokens: Map<String, Int>, chunkText: String): Double {
        if (queryTokens.isEmpty() || chunkText.isBlank()) return 0.0
        val chunkTokens = tokenize(chunkText)
        if (chunkTokens.isEmpty()) return 0.0
        var matched = 0.0
        var total = 0
        for ((token, count) in queryTokens) {
            total += count
            val hit = chunkTokens[token]?.toDouble() ?: 0.0
            matched += minOf(1.0, hit / count)
        }
        if (total == 0) return 0.0
        val coverage = matched / total
        // 轻微惩罚超长块，避免一味命中长文本
        val lengthPenalty = if (chunkText.length > 4000) 0.9 else 1.0
        return (coverage * lengthPenalty).coerceIn(0.0, 1.0)
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i].toDouble()
            na += a[i].toDouble() * a[i].toDouble()
            nb += b[i].toDouble() * b[i].toDouble()
        }
        if (na <= 0.0 || nb <= 0.0) return 0.0
        return (dot / kotlin.math.sqrt(na * nb)).coerceIn(0.0, 1.0)
    }

    private fun guessMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "txt" -> "text/plain"
        "md", "markdown" -> "text/markdown"
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "epub" -> "application/epub+zip"
        else -> "application/octet-stream"
    }

    fun release() { scope.cancel() }
}
