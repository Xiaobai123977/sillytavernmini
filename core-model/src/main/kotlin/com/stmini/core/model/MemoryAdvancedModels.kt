package com.stmini.core.model

/** Rerank provider wire dialects supported by OkHttpRerankClient. */
enum class RerankProviderPreset { OPENAI_COMPATIBLE, COHERE, JINA, SILICONFLOW }

/** Configuration for the optional cross-encoder rerank stage of memory recall. */
data class RerankConfig(
    val enabled: Boolean = false,
    val preset: RerankProviderPreset = RerankProviderPreset.OPENAI_COMPATIBLE,
    val baseUrl: String = "",
    val model: String = "",
    val secretRef: String = "",
    val topN: Int = 12,
    val blendWeight: Double = 0.65,
    val timeoutMs: Long = 15_000L,
) {
    init {
        require(topN >= 0) { "Rerank topN must be non-negative" }
        require(blendWeight in 0.0..1.0) { "Rerank blendWeight must be within [0, 1]" }
        require(timeoutMs >= 0) { "Rerank timeoutMs must be non-negative" }
    }
}

/** One reranked document result. `index` refers to the position of the document in the request. */
data class RerankScore(val index: Int, val score: Double)

/** Port for a rerank provider. Implementations must never block memory recall on failure. */
interface RerankClient {
    suspend fun rerank(query: String, documents: List<String>, config: RerankConfig): DomainResult<List<RerankScore>>
}

/** Configuration for the optional query rewrite stage of memory recall. */
data class QueryRewriteConfig(
    val enabled: Boolean = false,
    val useLlm: Boolean = false,
    val maxExpandedTerms: Int = 8,
) {
    init { require(maxExpandedTerms >= 0) { "Query rewrite maxExpandedTerms must be non-negative" } }
}

/** Port for rewriting a chat query into recall keywords. Implementations must be fast and fail soft. */
interface MemoryQueryRewriter {
    suspend fun rewrite(query: String, recentContext: String = "", config: QueryRewriteConfig): String
}

/** Per-floor distilled memory summary anchored to one chat message (floor). */
data class FloorInlineSummary(
    val chatId: String,
    val messageId: String,
    val floorIndex: Int,
    val summaryText: String,
    val atomIds: List<String> = emptyList(),
    val entities: List<MemoryStructuredEntity> = emptyList(),
    val updatedAtEpochMs: Long = 0L,
)

/** Structured entity categories extracted from distilled memory atoms. */
enum class MemoryEntityCategory { TIME, ITEM, SCENE, NPC_RELATION }

/** One deduplicated structured entity parsed from memory atoms. */
data class MemoryStructuredEntity(
    val category: MemoryEntityCategory,
    val name: String,
    val detail: String = "",
    val sourceAtomIds: List<String> = emptyList(),
)

/** Request to backfill (or re-distill) floor summaries for a chat in bounded batches. */
data class BatchBackfillRequest(
    val chatId: String,
    val batchSize: Int = 6,
    val forceReDistill: Boolean = false,
) {
    init { require(batchSize in 1..64) { "Batch backfill batchSize must be within 1..64" } }
}

/** Live progress snapshot reported while batch backfill runs. */
data class BatchBackfillProgress(
    val totalBatches: Int,
    val completedBatches: Int,
    val atomsCreated: Int,
    val skippedMessages: Int,
    val failedBatches: Int,
)

/** Final result of a batch backfill run. */
data class BatchBackfillResult(
    val totalBatches: Int,
    val completedBatches: Int,
    val atomsCreated: Int,
    val skippedMessages: Int,
    val failedBatches: Int,
)
