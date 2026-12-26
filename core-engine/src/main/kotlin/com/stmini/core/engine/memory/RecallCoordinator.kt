package com.stmini.core.engine.memory

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException

class RecallCoordinator(
    private val store: MemoryStore,
    private val embeddings: EmbeddingClient? = null,
    private val vectorIndex: DerivedVectorIndex? = null,
    private val identity: EmbeddingModelIdentity? = null,
    private val scorer: RecallScorer = RecallScorer(),
    private val gardener: MemoryGardener? = null,
    private val identityProvider: (() -> EmbeddingModelIdentity?)? = null,
    private val rerankClient: RerankClient? = null,
    private val queryRewriter: MemoryQueryRewriter? = null,
    private val rerankConfig: RerankConfig = RerankConfig(),
    private val queryRewriteConfig: QueryRewriteConfig = QueryRewriteConfig(),
    private val rerankConfigProvider: (() -> RerankConfig)? = null,
    private val queryRewriteConfigProvider: (() -> QueryRewriteConfig)? = null,
) {
    suspend fun recallForTurn(scope: String, query: String, topK: Int = 8, budgetChars: Int = 4000, includeGlobal: Boolean = true): DomainResult<List<MemoryRecallHit>> {
        if (query.isBlank() || topK <= 0) return DomainResult.Ok(emptyList())
        val kind = scopeKind(scope)
        val id = scopeId(scope)
        val atoms = mutableListOf<RecallAtom>()
        when (val role = store.listAtoms(kind, id)) {
            is DomainResult.Err -> return role
            is DomainResult.Ok -> atoms += role.value
        }
        if (includeGlobal && scope != "global") when (val global = store.listAtoms(MemoryScopeKind.GLOBAL, "global")) {
            is DomainResult.Err -> Unit
            is DomainResult.Ok -> atoms += global.value
        }
        val model = identityProvider?.invoke() ?: identity
        val vectorScores = linkedMapOf<String, Double>()
        if (embeddings != null && vectorIndex != null && model != null) {
            try {
                val batch = embeddings.embed(listOf(query), model)
                if (batch is DomainResult.Ok && batch.value.vectors.isNotEmpty()) {
                    for ((atomKind, atomId) in listOf(kind to id) + if (includeGlobal && scope != "global") listOf(MemoryScopeKind.GLOBAL to "global") else emptyList()) {
                        when (val hits = vectorIndex.search(atomKind, atomId, batch.value.vectors.first(), model, topK * 4)) {
                            is DomainResult.Ok -> hits.value.forEach { hit -> vectorScores[hit.entryId] = hit.score }
                            is DomainResult.Err -> Unit
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { /* lexical fallback */ }
        }
        val activeRewriteConfig = queryRewriteConfigProvider?.invoke() ?: queryRewriteConfig
        val activeRerankConfig = rerankConfigProvider?.invoke() ?: rerankConfig
        val effectiveQuery = applyQueryRewrite(query, atoms, activeRewriteConfig)
        val rerankActive = rerankClient != null && activeRerankConfig.enabled
        val candidateTopK = if (rerankActive) maxOf(topK * 2, activeRerankConfig.topN) else topK
        val candidateBudget = if (rerankActive) maxOf(budgetChars, budgetChars * 2) else budgetChars
        val ranked = scorer.rank(effectiveQuery, atoms, vectorScores, candidateTopK, candidateBudget)
        val blended = applyRerank(effectiveQuery, ranked, atoms, activeRerankConfig, topK, budgetChars)
        return DomainResult.Ok(blended.map { MemoryRecallHit(it.atom.id, it.fusedScore, it.atom.text) })
    }

    private suspend fun applyQueryRewrite(query: String, atoms: List<RecallAtom>, activeConfig: QueryRewriteConfig): String {
        val rewriter = queryRewriter ?: return query
        if (!activeConfig.enabled) return query
        return try {
            val context = atoms.takeLast(4).joinToString(" ") { it.text }
            val rewritten = rewriter.rewrite(query, context, activeConfig)
            rewritten.ifBlank { query }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            query
        }
    }

    private suspend fun applyRerank(
        query: String,
        ranked: List<ScoredRecall>,
        atoms: List<RecallAtom>,
        activeConfig: RerankConfig,
        topK: Int,
        budgetChars: Int,
    ): List<ScoredRecall> {
        val client = rerankClient ?: return trimToFinalBudget(ranked, topK, budgetChars)
        if (!activeConfig.enabled || ranked.isEmpty()) return trimToFinalBudget(ranked, topK, budgetChars)
        return try {
            val candidateIds = ranked.map { it.atom.id }.toSet()
            val pool = atoms.filter { it.id in candidateIds }
            val documents = pool.map { it.text }
            when (val result = client.rerank(query, documents, activeConfig)) {
                is DomainResult.Err -> trimToFinalBudget(ranked, topK, budgetChars)
                is DomainResult.Ok -> {
                    if (result.value.isEmpty()) return trimToFinalBudget(ranked, topK, budgetChars)
                    val scoresById = buildMap {
                        for (score in result.value) {
                            if (score.index in pool.indices) put(pool[score.index].id, score.score)
                        }
                    }
                    if (scoresById.isEmpty()) trimToFinalBudget(ranked, topK, budgetChars)
                    else scorer.blendWithRerank(ranked, scoresById, activeConfig, topK, budgetChars)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            trimToFinalBudget(ranked, topK, budgetChars)
        }
    }

    private fun trimToFinalBudget(ranked: List<ScoredRecall>, topK: Int, budgetChars: Int): List<ScoredRecall> {
        if (ranked.size <= topK && ranked.sumOf { it.atom.text.length } <= budgetChars) return ranked
        val out = mutableListOf<ScoredRecall>()
        var usedChars = 0
        for (item in ranked) {
            if (out.size >= topK) break
            val len = item.atom.text.length
            if (out.isNotEmpty() && usedChars + len > budgetChars) continue
            out += item
            usedChars += len
        }
        return out
    }

    suspend fun distillAndCommit(
        scope: String,
        responseJson: String,
        transcript: String,
        checkpoint: MemoryCheckpoint,
        expectedCheckpointRevision: Long?,
        allowGlobal: Boolean = false,
        expectedProfile: RecallProfile? = null,
        expectedAtomsSnapshot: List<RecallAtom>? = null,
    ): DomainResult<MemoryCheckpoint> {
        val gardenerImpl = gardener ?: return DomainResult.Err(DomainError.Validation("gardener_unavailable", "Memory gardener is unavailable"))
        val kind = scopeKind(scope)
        val id = scopeId(scope)
        val profile = expectedProfile ?: when (val result = store.getProfile(kind, id)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        if (expectedProfile == null) when (val initialized = store.saveProfile(profile, null)) {
            is DomainResult.Ok -> Unit
            is DomainResult.Err -> if (initialized.error !is DomainError.Conflict) return initialized
        }
        val atoms = expectedAtomsSnapshot ?: when (val result = store.listAtoms(kind, id)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val globalProfile = if (allowGlobal) when (val result = store.getProfile(MemoryScopeKind.GLOBAL, "global")) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } else null
        if (globalProfile != null) when (val initialized = store.saveProfile(globalProfile, null)) {
            is DomainResult.Ok -> Unit
            is DomainResult.Err -> if (initialized.error !is DomainError.Conflict) return initialized
        }
        val globalAtoms = if (allowGlobal) when (val result = store.listAtoms(MemoryScopeKind.GLOBAL, "global")) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } else emptyList()
        val parsed = when (val result = gardenerImpl.parse(responseJson, scope, profile, atoms, checkpoint, globalProfile, globalAtoms, allowGlobal, transcript)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val committed = try {
            store.commitDistillation(parsed.profile, profile.version, atoms + globalAtoms, parsed.upsertAtoms, parsed.deleteAtomIds, checkpoint,
                expectedCheckpointRevision, parsed.globalProfile, globalProfile?.version, parsed.globalUpsertAtoms, parsed.globalDeleteAtomIds)
        } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) {
            return DomainResult.Err(DomainError.IntegrityFailed("memory_commit_failed", failure.message ?: "Memory commit failed"))
        }
        if (committed is DomainResult.Err) return committed
        val affected = parsed.upsertAtoms + parsed.globalUpsertAtoms
        val deleted = parsed.deleteAtomIds + parsed.globalDeleteAtomIds
        val model = identityProvider?.invoke() ?: identity
        if (model != null && vectorIndex != null) {
            for (atomId in deleted) safeIndex { vectorIndex.delete(atomId, model) }
            for (atom in affected.filterNot { it.alwaysOn }) {
                if (embeddings == null) continue
                safeIndex {
                    when (val batch = embeddings.embed(listOf(atom.text), model)) {
                        is DomainResult.Err -> batch
                        is DomainResult.Ok -> if (batch.value.vectors.isEmpty()) DomainResult.Err(DomainError.IntegrityFailed("empty_embedding", "Embedding returned no vector"))
                            else vectorIndex.upsert(atom, batch.value.vectors.first(), model)
                    }
                }
            }
        }
        return committed
    }

    suspend fun rebuildVectorIndex(scope: String, identity: EmbeddingModelIdentity? = this.identity): DomainResult<VectorIndexBatchResult> {
        val index = vectorIndex ?: return DomainResult.Err(DomainError.Validation("vector_index_unavailable", "Vector index is unavailable"))
        val embedder = embeddings ?: return DomainResult.Err(DomainError.Validation("embedding_client_unavailable", "Embedding client is unavailable"))
        val modelIdentity = identity ?: return DomainResult.Err(DomainError.Validation("embedding_identity_missing", "Embedding model identity is required"))
        val atoms = when (val result = store.listAtoms(scopeKind(scope), scopeId(scope))) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        return try {
            index.rebuild(atoms, modelIdentity) { atom ->
                when (val batch = embedder.embed(listOf(atom.text), modelIdentity)) {
                    is DomainResult.Err -> throw IllegalStateException(batch.error.message)
                    is DomainResult.Ok -> batch.value.vectors.firstOrNull() ?: throw IllegalStateException("Embedding returned no vector")
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Throwable) {
            DomainResult.Ok(VectorIndexBatchResult.of(emptyList(), mapOf("*" to (failure.message ?: "Vector rebuild failed")), true))
        }
    }

    private suspend fun safeIndex(block: suspend () -> DomainResult<VectorIndexBatchResult>) {
        try { block() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { /* durable commit remains authoritative */ }
    }
    private fun scopeKind(scope: String) = when { scope == "global" -> MemoryScopeKind.GLOBAL; scope.startsWith("character:") -> MemoryScopeKind.CHARACTER; else -> MemoryScopeKind.CHAT }
    private fun scopeId(scope: String) = when { scope == "global" -> "global"; scope.startsWith("character:") -> scope.removePrefix("character:"); scope.startsWith("chat:") -> scope.removePrefix("chat:"); else -> scope }
}
