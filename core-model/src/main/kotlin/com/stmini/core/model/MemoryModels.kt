package com.stmini.core.model

enum class MemoryScopeKind { GLOBAL, CHARACTER, CHAT }
enum class MemoryAccessPolicy { PRIVATE, CHARACTER_SHARED, GLOBAL_READ_ONLY, GLOBAL_READ_WRITE }
enum class RecallKind { FACT, PREFERENCE, EVENT, RELATION }

private fun scopeString(kind: MemoryScopeKind, id: String): String = when (kind) {
    MemoryScopeKind.GLOBAL -> "global"
    MemoryScopeKind.CHARACTER -> "character:$id"
    MemoryScopeKind.CHAT -> "chat:$id"
}

private fun parseScope(scope: String): Pair<MemoryScopeKind, String> = when {
    scope == "global" -> MemoryScopeKind.GLOBAL to "global"
    scope.startsWith("character:") -> MemoryScopeKind.CHARACTER to scope.removePrefix("character:")
    scope.startsWith("chat:") -> MemoryScopeKind.CHAT to scope.removePrefix("chat:")
    else -> MemoryScopeKind.CHAT to scope
}

class RecallAtom private constructor(
    val id: String,
    val scope: String,
    val kind: RecallKind,
    val text: String,
    val triggers: List<String>,
    val locked: Boolean,
    val alwaysOn: Boolean,
    val version: Long,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val extra: RawJsonDocument,
) {
    val scopeKind: MemoryScopeKind get() = parseScope(scope).first
    val scopeId: String get() = parseScope(scope).second

    companion object {
        fun of(id: String, scopeKind: MemoryScopeKind, scopeId: String, kind: RecallKind, text: String,
               triggers: List<String> = emptyList(), locked: Boolean = false, alwaysOn: Boolean = false,
               version: Long = 1, createdAtEpochMs: Long, updatedAtEpochMs: Long,
               extra: RawJsonDocument = RawJsonDocument.empty()): RecallAtom =
            of(id, scopeString(scopeKind, scopeId), kind, text, triggers, locked, alwaysOn, version,
                createdAtEpochMs, updatedAtEpochMs, extra)

        fun of(id: String, scope: String, kind: RecallKind, text: String,
               triggers: List<String> = emptyList(), locked: Boolean = false, alwaysOn: Boolean = false,
               version: Long = 1, createdAtEpochMs: Long, updatedAtEpochMs: Long,
               extra: RawJsonDocument = RawJsonDocument.empty()): RecallAtom {
            require(id.isNotBlank() && scope.isNotEmpty() && text.isNotBlank())
            require(version >= 1)
            return RecallAtom(id, scope, kind, text, freezeList(triggers), locked, alwaysOn,
                version, createdAtEpochMs, updatedAtEpochMs, extra)
        }
    }
}

class RecallProfile private constructor(
    val scope: String,
    val distilledThrough: String?,
    val distilledAtEpochMs: Long?,
    val version: Long,
    val accessPolicy: MemoryAccessPolicy,
    val capacity: Int,
    val distillationEnabled: Boolean,
    val distillationIntervalMessages: Int,
    val core: String,
    val monologue: String,
    val extra: RawJsonDocument,
) {
    val scopeKind: MemoryScopeKind get() = parseScope(scope).first
    val scopeId: String get() = parseScope(scope).second

    companion object {
        fun of(scopeKind: MemoryScopeKind, scopeId: String, distilledThrough: String? = null,
               distilledAtEpochMs: Long? = null, version: Long = 1,
               accessPolicy: MemoryAccessPolicy = MemoryAccessPolicy.PRIVATE, capacity: Int = 256,
               distillationEnabled: Boolean = true, distillationIntervalMessages: Int = 20,
               core: String = "", monologue: String = "", extra: RawJsonDocument = RawJsonDocument.empty()): RecallProfile =
            of(scopeString(scopeKind, scopeId), distilledThrough, distilledAtEpochMs, version, accessPolicy,
                capacity, distillationEnabled, distillationIntervalMessages, core, monologue, extra)

        fun of(scope: String, distilledThrough: String? = null, distilledAtEpochMs: Long? = null,
               version: Long = 1, accessPolicy: MemoryAccessPolicy = MemoryAccessPolicy.PRIVATE,
               capacity: Int = 256, distillationEnabled: Boolean = true, distillationIntervalMessages: Int = 20,
               core: String = "", monologue: String = "", extra: RawJsonDocument = RawJsonDocument.empty()): RecallProfile {
            require(scope.isNotEmpty())
            require(version >= 1 && capacity >= 0 && distillationIntervalMessages >= 0)
            require(scope != "global" || (monologue.isBlank() && distilledThrough == null))
            return RecallProfile(scope, distilledThrough, distilledAtEpochMs, version, accessPolicy, capacity,
                distillationEnabled, distillationIntervalMessages, core, monologue, extra)
        }
    }
}

data class MemoryCheckpoint(
    val chatId: ChatId,
    val summary: String,
    val upToMessageId: String?,
    val upToTimestampEpochMs: Long?,
    val createdAtEpochMs: Long,
    val reasoningDigest: String? = null,
    val valid: Boolean = true,
) {
    fun invalidate() = copy(upToMessageId = null, upToTimestampEpochMs = null, valid = false)
    fun clearHistory() = invalidate()
}

class EmbeddingVector private constructor(private val values: FloatArray) {
    val size: Int get() = values.size
    val dimensions: Int get() = values.size
    fun copyValues(): FloatArray = values.copyOf()
    operator fun get(index: Int): Float = values[index]
    fun validateAgainst(identity: EmbeddingModelIdentity): EmbeddingVector {
        require(dimensions == identity.dimensions) { "Embedding dimensions do not match model identity" }
        return this
    }
    override fun equals(other: Any?): Boolean = other is EmbeddingVector && values.contentEquals(other.values)
    override fun hashCode(): Int = values.contentHashCode()
    companion object {
        fun of(values: FloatArray): EmbeddingVector {
            require(values.isNotEmpty()) { "Embedding vectors cannot be empty" }
            require(values.all { it.isFinite() }) { "Embedding values must be finite" }
            return EmbeddingVector(values.copyOf())
        }
    }
}

data class EmbeddingModelIdentity(val modelTag: String, val generation: Long, val dimensions: Int) {
    init { require(modelTag.isNotBlank() && generation >= 0 && dimensions > 0) }
}

class VectorIndexBatchResult private constructor(
    succeededIds: List<String>, failedItems: Map<String, String>, val retryable: Boolean,
) {
    val succeededIds: List<String> = freezeList(succeededIds)
    val failedItems: Map<String, String> = freezeMap(failedItems)
    companion object {
        fun of(succeededIds: List<String>, failedItems: Map<String, String>, retryable: Boolean) =
            VectorIndexBatchResult(succeededIds, failedItems, retryable)
    }
}

/** Vector state is derived. Item failures do not roll back durable memory commits. */
interface DerivedVectorIndex {
    suspend fun upsert(atom: RecallAtom, vector: EmbeddingVector, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult>
    suspend fun delete(atomId: String, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult>
    suspend fun search(scopeKind: MemoryScopeKind, scopeId: String, query: EmbeddingVector,
                       identity: EmbeddingModelIdentity, limit: Int): DomainResult<List<MemoryRecallHit>>
    suspend fun rebuild(atoms: List<RecallAtom>, identity: EmbeddingModelIdentity,
                        embed: suspend (RecallAtom) -> EmbeddingVector): DomainResult<VectorIndexBatchResult>
}

/** Apply the durable commit first, then process every derived vector item and report partial failures. */
interface MemoryDistillationCoordinator {
    suspend fun commitThenIndex(
        durableCommit: suspend () -> DomainResult<MemoryCheckpoint>,
        indexAtoms: List<RecallAtom>,
        indexAtom: suspend (RecallAtom) -> DomainResult<VectorIndexBatchResult>,
    ): DomainResult<VectorIndexBatchResult>
}

internal suspend fun commitMemoryThenIndex(
    durableCommit: suspend () -> DomainResult<MemoryCheckpoint>,
    indexAtoms: List<RecallAtom>,
    indexAtom: suspend (RecallAtom) -> DomainResult<VectorIndexBatchResult>,
): DomainResult<VectorIndexBatchResult> {
    when (val committed = durableCommit()) {
        is DomainResult.Err -> return committed
        is DomainResult.Ok -> Unit
    }
    val successes = mutableListOf<String>()
    val failures = linkedMapOf<String, String>()
    var retryable = false
    for (atom in indexAtoms) {
        when (val indexed = indexAtom(atom)) {
            is DomainResult.Err -> { failures[atom.id] = indexed.error.message; retryable = true }
            is DomainResult.Ok -> {
                successes += indexed.value.succeededIds
                failures.putAll(indexed.value.failedItems)
                retryable = retryable || indexed.value.retryable
            }
        }
    }
    return DomainResult.Ok(VectorIndexBatchResult.of(successes, failures, retryable))
}

class DefaultMemoryDistillationCoordinator : MemoryDistillationCoordinator {
    override suspend fun commitThenIndex(
        durableCommit: suspend () -> DomainResult<MemoryCheckpoint>,
        indexAtoms: List<RecallAtom>,
        indexAtom: suspend (RecallAtom) -> DomainResult<VectorIndexBatchResult>,
    ) = commitMemoryThenIndex(durableCommit, indexAtoms, indexAtom)
}

/**
 * Memory center advanced configuration. Purely additive with safe defaults so that existing
 * persisted JSON (which lacks these fields) stays backward-compatible.
 */
data class MemoryConfig(
    val rerankConfig: RerankConfig = RerankConfig(),
    val queryRewriteConfig: QueryRewriteConfig = QueryRewriteConfig(),
    val showFloorInlineSummary: Boolean = true,
)
